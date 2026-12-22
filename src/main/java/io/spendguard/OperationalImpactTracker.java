package io.spendguard;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Unit-explicit operational solution impact evaluator with idempotent minor-unit ROI posting.
 * Refuses ambiguous or mismatched units rather than guessing, and records verified financial
 * deltas in {@link DoubleEntryLedger} so SUM(balances) == 0 always holds.
 */
public final class OperationalImpactTracker {
    public enum MetricUnit {
        MS,
        BPS,
        MINOR_CENTS,
        COUNT,
        SECONDS
    }

    public enum ImprovementDirection {
        LOWER_IS_BETTER,
        HIGHER_IS_BETTER
    }

    public enum OutcomeVerdict {
        IMPROVED,
        NEUTRAL,
        REGRESSED
    }

    public static final class ImpactDependencyException extends RuntimeException {
        public ImpactDependencyException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record MetricReading(long value, MetricUnit unit) {
        public MetricReading {
            if (unit == null) {
                throw new IllegalArgumentException("Metric unit is required and must be explicit");
            }
            if (value < 0L) {
                throw new IllegalArgumentException("Metric reading cannot be negative: " + value);
            }
        }
    }

    public record SolutionImpactSpec(
            String solutionId,
            String idempotencyKey,
            MetricReading baseline,
            MetricReading observed,
            ImprovementDirection direction,
            long minDeltaBpsForWin,
            long verifiedSavingsMinor,
            String currency) {}

    public record ImpactReport(
            String solutionId,
            MetricUnit unit,
            long delta,
            long shiftBps,
            OutcomeVerdict verdict,
            boolean ledgerPosted,
            long netSystemSum) {}

    private final DoubleEntryLedger ledger;
    private final IdempotencyStore<ImpactReport> idempotencyStore;

    public OperationalImpactTracker(DoubleEntryLedger ledger, IdempotencyStore<ImpactReport> idempotencyStore) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.idempotencyStore = Objects.requireNonNull(idempotencyStore, "idempotencyStore");
    }

    public synchronized ImpactReport evaluateAndRecord(
            SolutionImpactSpec spec,
            Supplier<MetricReading> telemetrySource) {
        if (spec == null) {
            throw new IllegalArgumentException("SolutionImpactSpec cannot be null");
        }
        if (spec.solutionId() == null || spec.solutionId().isBlank()) {
            throw new IllegalArgumentException("solutionId cannot be blank");
        }
        if (spec.idempotencyKey() == null || spec.idempotencyKey().isBlank()) {
            throw new IllegalArgumentException("idempotencyKey cannot be blank");
        }
        if (spec.baseline() == null) {
            throw new IllegalArgumentException("baseline reading with explicit unit is required");
        }
        if (spec.direction() == null) {
            throw new IllegalArgumentException("ImprovementDirection is required");
        }
        if (spec.minDeltaBpsForWin() < 0L || spec.minDeltaBpsForWin() > 10_000L) {
            throw new IllegalArgumentException("minDeltaBpsForWin must be within 0..10000 bps");
        }
        if (spec.verifiedSavingsMinor() < 0L) {
            throw new IllegalArgumentException("verifiedSavingsMinor cannot be negative");
        }
        if (spec.currency() == null || spec.currency().length() != 3 || !spec.currency().equals(spec.currency().toUpperCase())) {
            throw new IllegalArgumentException("currency must be an uppercase 3-letter ISO code");
        }

        MetricReading observed = spec.observed();
        if (telemetrySource != null) {
            try {
                observed = telemetrySource.get();
            } catch (RuntimeException exc) {
                throw new ImpactDependencyException("Failed to fetch observed impact telemetry: " + exc.getMessage(), exc);
            }
        }
        if (observed == null) {
            throw new IllegalArgumentException("observed reading with explicit unit is required");
        }
        if (spec.baseline().unit() != observed.unit()) {
            throw new IllegalArgumentException(
                    "Unit mismatch between baseline (" + spec.baseline().unit() + ") and observed (" + observed.unit() + ")");
        }

        long delta = Math.subtractExact(observed.value(), spec.baseline().value());
        long gain = spec.direction() == ImprovementDirection.LOWER_IS_BETTER ? -delta : delta;
        long shiftBps = spec.baseline().value() == 0L
                ? (gain > 0L ? 10_000L : (gain < 0L ? -10_000L : 0L))
                : Math.multiplyExact(gain, 10_000L) / spec.baseline().value();

        OutcomeVerdict verdict;
        if (shiftBps >= spec.minDeltaBpsForWin() && gain > 0L) {
            verdict = OutcomeVerdict.IMPROVED;
        } else if (shiftBps <= -spec.minDeltaBpsForWin() && gain < 0L) {
            verdict = OutcomeVerdict.REGRESSED;
        } else {
            verdict = OutcomeVerdict.NEUTRAL;
        }

        MetricReading finalObserved = observed;
        String canonicalPayload = String.join(
                "|",
                spec.solutionId(),
                spec.baseline().value() + ":" + spec.baseline().unit(),
                finalObserved.value() + ":" + finalObserved.unit(),
                spec.direction().name(),
                Long.toString(spec.verifiedSavingsMinor()),
                spec.currency());

        return idempotencyStore.execute(
                "impact",
                spec.idempotencyKey(),
                canonicalPayload,
                Instant.now(),
                () -> {
                    boolean ledgerPosted = false;
                    if (verdict == OutcomeVerdict.IMPROVED && spec.verifiedSavingsMinor() > 0L) {
                        ledger.post(
                                spec.idempotencyKey(),
                                "ops_budget:" + spec.currency(),
                                "ops_savings:" + spec.solutionId(),
                                spec.verifiedSavingsMinor(),
                                spec.currency());
                        ledgerPosted = true;
                    }
                    return new ImpactReport(
                            spec.solutionId(),
                            spec.baseline().unit(),
                            delta,
                            shiftBps,
                            verdict,
                            ledgerPosted,
                            ledger.netSystemSum());
                }).value();
    }

    public static Map<String, Integer> evaluateInputValidationSuite(List<Supplier<ImpactReport>> badInputProbes) {
        if (badInputProbes == null || badInputProbes.isEmpty()) {
            throw new IllegalArgumentException("badInputProbes must be non-empty");
        }
        int refused = 0;
        for (Supplier<ImpactReport> probe : badInputProbes) {
            try {
                probe.get();
            } catch (IllegalArgumentException | ImpactDependencyException | IdempotencyConflictException expected) {
                refused += 1;
            }
        }
        return Map.of("total", badInputProbes.size(), "refused", refused);
    }

    public static void main(String[] args) {
        var tracker = new OperationalImpactTracker(
                new DoubleEntryLedger(), new IdempotencyStore<>(Duration.ofHours(24)));
        var sample = new SolutionImpactSpec(
                "kitchen-prep-scheduler",
                "idem-kps-001",
                new MetricReading(800L, MetricUnit.MS),
                new MetricReading(520L, MetricUnit.MS),
                ImprovementDirection.LOWER_IS_BETTER,
                500L,
                125_000L,
                "SGD");
        var report = tracker.evaluateAndRecord(sample, null);
        System.out.println("sample_verdict=" + report.verdict()
                + " shift_bps=" + report.shiftBps()
                + " ledger_posted=" + report.ledgerPosted()
                + " net_sum=" + report.netSystemSum());
    }
}
