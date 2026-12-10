package io.spendguard;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic capacity planner and minor-unit reserve estimator for multi-currency
 * settlement workers, parameterized by strict declarative {@link CountryPolicy} packs.
 */
public final class SettlementCapacityPlanner {
    public static final class DependencyUnavailableException extends RuntimeException {
        public DependencyUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }

        public DependencyUnavailableException(String message) {
            super(message);
        }
    }

    @FunctionalInterface
    public interface CapacityTelemetryProbe {
        ClusterTelemetry sample(String countryCode) throws Exception;
    }

    public record ClusterTelemetry(int observedP99LatencyMs, boolean healthy) {
        public ClusterTelemetry {
            if (observedP99LatencyMs < 0) {
                throw new IllegalArgumentException("observedP99LatencyMs must be non-negative");
            }
        }
    }

    public record CapacityEstimateRequest(
            String planId,
            String countryCode,
            int peakTxnPerSecond,
            int workerThroughputPerSecond,
            int retryHeadroomBps,
            int settlementWindowSeconds,
            long avgTicketMinor,
            int maxP99LatencyMs,
            boolean highAvailabilitySpare) {
        public CapacityEstimateRequest {
            if (planId == null || planId.isBlank()) {
                throw new IllegalArgumentException("planId must be non-blank");
            }
            if (countryCode == null || countryCode.isBlank()) {
                throw new IllegalArgumentException("countryCode must be non-blank");
            }
            if (peakTxnPerSecond <= 0 || workerThroughputPerSecond <= 0) {
                throw new IllegalArgumentException("peakTxnPerSecond and workerThroughputPerSecond must be positive");
            }
            if (retryHeadroomBps < 0 || retryHeadroomBps > 10_000) {
                throw new IllegalArgumentException("retryHeadroomBps must lie within [0, 10000]");
            }
            if (settlementWindowSeconds <= 0 || avgTicketMinor <= 0L || maxP99LatencyMs <= 0) {
                throw new IllegalArgumentException("settlementWindowSeconds, avgTicketMinor, and maxP99LatencyMs must be positive");
            }
        }
    }

    public record CapacityEstimatePlan(
            String planId,
            String country,
            String currency,
            int effectiveTxnPerSecond,
            int requiredShards,
            long reserveAllocationMinor,
            boolean policyCapCompliant,
            boolean slaHealthy,
            boolean replayed,
            long ledgerNetSum,
            String reason) {}

    public record CapacityBenchmarkSummary(
            int totalCases,
            int baselineSafe,
            int guardedSafe,
            double baselineAccuracy,
            double guardedAccuracy,
            long simulationNetSum) {}

    private final Path packsDir;

    public SettlementCapacityPlanner(Path packsDir) {
        this.packsDir = Objects.requireNonNull(packsDir, "packsDir cannot be null");
    }

    /** Estimates worker shards and reserves a balanced minor-unit escrow allocation idempotently. */
    public CapacityEstimatePlan planCapacity(
            CapacityEstimateRequest req,
            DoubleEntryLedger ledger,
            IdempotencyStore<CapacityEstimatePlan> idempotencyStore,
            CapacityTelemetryProbe probe) {
        Objects.requireNonNull(req, "request cannot be null");
        Objects.requireNonNull(ledger, "ledger cannot be null");
        Objects.requireNonNull(idempotencyStore, "idempotencyStore cannot be null");

        CountryPolicy policy = CountryPolicy.loadStrict(req.countryCode(), packsDir);

        int retryBurst = ceilDiv(Math.multiplyExact(req.peakTxnPerSecond(), req.retryHeadroomBps()), 10_000);
        int effectiveTps = Math.addExact(req.peakTxnPerSecond(), retryBurst);
        int baseShards = ceilDiv(effectiveTps, req.workerThroughputPerSecond());
        int requiredShards = req.highAvailabilitySpare() ? Math.addExact(baseShards, 1) : baseShards;

        long totalTxns = Math.multiplyExact((long) effectiveTps, req.settlementWindowSeconds());
        long reserveMinor = Math.multiplyExact(totalTxns, req.avgTicketMinor());
        boolean capCompliant = policy.singleTxnCapMinor() <= 0L || req.avgTicketMinor() <= policy.singleTxnCapMinor();

        boolean slaHealthy = true;
        String slaReason = "OK";
        if (probe != null) {
            ClusterTelemetry telemetry;
            try {
                telemetry = probe.sample(policy.country());
            } catch (Exception ex) {
                throw new DependencyUnavailableException(
                        "Telemetry probe failed for " + policy.country() + ": " + ex.getMessage(), ex);
            }
            if (telemetry == null || !telemetry.healthy()) {
                throw new DependencyUnavailableException("Cluster telemetry unavailable or unhealthy for " + policy.country());
            }
            if (telemetry.observedP99LatencyMs() > req.maxP99LatencyMs()) {
                slaHealthy = false;
                slaReason = "SLA_BREACH: p99 " + telemetry.observedP99LatencyMs() + "ms > " + req.maxP99LatencyMs() + "ms";
            }
        }

        if (!capCompliant) {
            return new CapacityEstimatePlan(
                    req.planId(),
                    policy.country(),
                    policy.currency(),
                    effectiveTps,
                    requiredShards,
                    reserveMinor,
                    false,
                    false,
                    false,
                    ledger.netSystemSum(),
                    "POLICY_CAP_EXCEEDED: ticket " + req.avgTicketMinor() + " > " + policy.singleTxnCapMinor());
        }

        String canonicalPayload = policy.country() + "|" + effectiveTps + "|" + requiredShards + "|"
                + reserveMinor + "|" + policy.currency() + "|" + slaHealthy + "|" + slaReason;
        final boolean finalSlaHealthy = slaHealthy;
        final String finalSlaReason = slaReason;
        IdempotencyStore.Outcome<CapacityEstimatePlan> outcome = idempotencyStore.execute(
                "capacity-plan",
                req.planId().trim(),
                canonicalPayload,
                Instant.now(),
                () -> {
                    ledger.post(
                            "plan:" + req.planId().trim(),
                            "treasury_" + policy.currency(),
                            "settlement_reserve_" + policy.country(),
                            reserveMinor,
                            policy.currency());
                    return new CapacityEstimatePlan(
                            req.planId(),
                            policy.country(),
                            policy.currency(),
                            effectiveTps,
                            requiredShards,
                            reserveMinor,
                            true,
                            finalSlaHealthy,
                            false,
                            ledger.netSystemSum(),
                            finalSlaReason);
                });

        CapacityEstimatePlan settled = outcome.value();
        if (outcome.replayed()) {
            return new CapacityEstimatePlan(
                    settled.planId(),
                    settled.country(),
                    settled.currency(),
                    settled.effectiveTxnPerSecond(),
                    settled.requiredShards(),
                    settled.reserveAllocationMinor(),
                    settled.policyCapCompliant(),
                    settled.slaHealthy(),
                    true,
                    ledger.netSystemSum(),
                    settled.reason());
        }
        return settled;
    }

    /** Evaluates 12 deterministic planning scenarios: unbuffered naive baseline vs guarded planner. */
    public CapacityBenchmarkSummary evaluateCapacitySuite() {
        List<CapacityEstimateRequest> cases = List.of(
                new CapacityEstimateRequest("p1", "SG", 400, 100, 2000, 10, 2500L, 120, true),
                new CapacityEstimateRequest("p2", "SG", 800, 150, 2500, 10, 5000L, 120, true),
                new CapacityEstimateRequest("p3", "GB", 300, 100, 1500, 5, 1000L, 100, true),
                new CapacityEstimateRequest("p4", "NZ", 200, 50, 2000, 5, 5000L, 100, true),
                new CapacityEstimateRequest("p5", "DE", 500, 120, 1000, 5, 2000L, 150, true),
                new CapacityEstimateRequest("p6", "SG", 1000, 200, 3000, 10, 10000L, 120, true),
                new CapacityEstimateRequest("p7", "GB", 600, 100, 2000, 5, 4000L, 120, true),
                new CapacityEstimateRequest("p8", "NZ", 750, 250, 2500, 10, 15000L, 120, true),
                new CapacityEstimateRequest("p9", "DE", 900, 300, 1500, 5, 4500L, 150, true),
                new CapacityEstimateRequest("p10", "IN", 650, 150, 2000, 10, 25000L, 120, true),
                new CapacityEstimateRequest("p11", "SG", 1200, 300, 2500, 5, 5000L, 120, true),
                new CapacityEstimateRequest("p12", "GB", 250, 100, 2000, 10, 3000L, 100, true));

        DoubleEntryLedger ledger = new DoubleEntryLedger();
        IdempotencyStore<CapacityEstimatePlan> store = new IdempotencyStore<>(Duration.ofHours(24));
        int baselineSafe = 0;
        int guardedSafe = 0;

        for (CapacityEstimateRequest req : cases) {
            int naiveShards = Math.max(1, req.peakTxnPerSecond() / req.workerThroughputPerSecond());
            CapacityEstimatePlan plan = planCapacity(req, ledger, store, c -> new ClusterTelemetry(45, true));
            if (naiveShards >= plan.requiredShards()) {
                baselineSafe++;
            }
            if (plan.requiredShards() * req.workerThroughputPerSecond() >= plan.effectiveTxnPerSecond()
                    && plan.ledgerNetSum() == 0L) {
                guardedSafe++;
            }
        }
        return new CapacityBenchmarkSummary(
                cases.size(),
                baselineSafe,
                guardedSafe,
                baselineSafe / (double) cases.size(),
                guardedSafe / (double) cases.size(),
                ledger.netSystemSum());
    }

    private static int ceilDiv(int num, int den) {
        return (num + den - 1) / den;
    }
}
