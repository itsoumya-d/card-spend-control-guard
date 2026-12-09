package io.spendguard;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Deterministic rollout bucketing and automated guardrail evaluator for internal experimentation. */
public final class ExperimentRolloutEngine {
    public static final class ExperimentDependencyException extends RuntimeException {
        public ExperimentDependencyException(String message, Throwable cause) {
            super(message, cause);
        }

        public ExperimentDependencyException(String message) {
            super(message);
        }
    }

    public record Variant(String name, int weight) {
        public Variant {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Variant name must be non-blank");
            }
            if (weight <= 0) {
                throw new IllegalArgumentException("Variant weight must be positive");
            }
        }
    }

    public record ExperimentConfig(
            String experimentKey,
            int rolloutBps,
            Set<String> allowedCountries,
            List<Variant> variants,
            Map<String, String> forcedVariantUsers,
            double maxErrorRate,
            double maxP95LatencyMs) {
        public ExperimentConfig {
            if (experimentKey == null || experimentKey.isBlank()) {
                throw new IllegalArgumentException("experimentKey must be non-blank");
            }
            if (rolloutBps < 0 || rolloutBps > 10_000) {
                throw new IllegalArgumentException("rolloutBps must lie within [0, 10000]");
            }
            if (allowedCountries == null || allowedCountries.isEmpty() || variants == null || variants.isEmpty()) {
                throw new IllegalArgumentException("allowedCountries and variants must be non-empty");
            }
            if (Double.isNaN(maxErrorRate) || maxErrorRate < 0.0 || maxErrorRate > 1.0) {
                throw new IllegalArgumentException("maxErrorRate must lie within [0.0, 1.0]");
            }
            if (Double.isNaN(maxP95LatencyMs) || maxP95LatencyMs <= 0.0) {
                throw new IllegalArgumentException("maxP95LatencyMs must be positive");
            }
        }
    }

    public record EvaluationContext(String userId, String countryCode) {
        public EvaluationContext {
            if (userId == null || userId.isBlank() || countryCode == null || countryCode.isBlank()) {
                throw new IllegalArgumentException("userId and countryCode must be non-blank");
            }
        }
    }

    public record RolloutMetricsSnapshot(long totalRequests, long errorCount, double p95LatencyMs) {
        public RolloutMetricsSnapshot {
            if (totalRequests <= 0L) {
                throw new IllegalArgumentException("totalRequests must be positive");
            }
            if (errorCount < 0L || errorCount > totalRequests) {
                throw new IllegalArgumentException("errorCount must lie within [0, totalRequests]");
            }
            if (Double.isNaN(p95LatencyMs) || p95LatencyMs < 0.0) {
                throw new IllegalArgumentException("p95LatencyMs must be non-negative");
            }
        }
    }

    public record RolloutDecision(boolean enrolled, String variant, int bucket, String reason) {}

    public record RolloutHealthVerdict(String status, int effectiveRolloutBps, String reason) {}

    public record RolloutBenchmarkSummary(
            int totalCases, int baselinePassed, int guardedPassed, double baselineAccuracy, double guardedAccuracy) {}

    public RolloutDecision evaluateAssignment(ExperimentConfig cfg, EvaluationContext ctx) {
        String defaultVariant = cfg.variants().get(0).name();
        if (cfg.forcedVariantUsers() != null) {
            String forced = cfg.forcedVariantUsers().get(ctx.userId());
            if (forced != null) {
                return new RolloutDecision(true, forced, 0, "forced_override");
            }
        }
        if (!cfg.allowedCountries().contains(ctx.countryCode())) {
            return new RolloutDecision(false, defaultVariant, 0, "country_excluded");
        }
        String digest = IdempotencyStore.sha256Hex(cfg.experimentKey() + ":" + ctx.userId());
        long hashVal = Long.parseUnsignedLong(digest.substring(0, 8), 16);
        int bucket = (int) (hashVal % 10_000L);
        if (bucket >= cfg.rolloutBps()) {
            return new RolloutDecision(false, defaultVariant, bucket, "outside_rollout");
        }
        int totalWeight = cfg.variants().stream().mapToInt(Variant::weight).sum();
        long varHash = Long.parseUnsignedLong(digest.substring(8, 16), 16);
        int cursor = (int) (varHash % totalWeight);
        int running = 0;
        for (Variant v : cfg.variants()) {
            running += v.weight();
            if (cursor < running) {
                return new RolloutDecision(true, v.name(), bucket, "enrolled");
            }
        }
        return new RolloutDecision(true, defaultVariant, bucket, "enrolled");
    }

    public RolloutHealthVerdict evaluateHealth(
            ExperimentConfig cfg,
            RolloutMetricsSnapshot metrics,
            BooleanSupplier telemetryProbe,
            boolean failFast) {
        if (metrics == null || cfg == null) {
            throw new IllegalArgumentException("cfg and metrics are required");
        }
        if (telemetryProbe != null) {
            boolean healthy;
            try {
                healthy = telemetryProbe.getAsBoolean();
            } catch (RuntimeException ex) {
                if (failFast) {
                    throw new ExperimentDependencyException("Telemetry probe threw: " + ex.getMessage(), ex);
                }
                return new RolloutHealthVerdict("HOLD", cfg.rolloutBps(), "probe_error: " + ex.getMessage());
            }
            if (!healthy) {
                if (failFast) {
                    throw new ExperimentDependencyException("Telemetry probe returned false");
                }
                return new RolloutHealthVerdict("HOLD", cfg.rolloutBps(), "probe_unhealthy");
            }
        }
        double errRate = (double) metrics.errorCount() / metrics.totalRequests();
        if (errRate > cfg.maxErrorRate() || metrics.p95LatencyMs() > cfg.maxP95LatencyMs()) {
            return new RolloutHealthVerdict(
                    "AUTO_ROLLBACK", 0, String.format("err=%.4f p95=%.2fms", errRate, metrics.p95LatencyMs()));
        }
        return new RolloutHealthVerdict("PROMOTE", cfg.rolloutBps(), "within_slo");
    }

    public static RolloutBenchmarkSummary benchmarkRolloutEngine() {
        var engine = new ExperimentRolloutEngine();
        var cfg = new ExperimentConfig(
                "exp-bench", 5000, Set.of("SG", "MY"),
                List.of(new Variant("control", 50), new Variant("treatment", 50)),
                Map.of("vip-user", "treatment"), 0.02, 200.0);
        int baseOk = 0;
        int guardOk = 0;
        record Case(String country, String uid, int bps, long errs, double p95, boolean probeOk, String expected) {}
        var cases = List.of(
                new Case("SG", "u1", 10_000, 1, 80.0, true, "PROMOTE"),
                new Case("DE", "u1", 10_000, 1, 80.0, true, "EXCLUDED"),
                new Case("SG", "vip-user", 0, 0, 50.0, true, "FORCED"),
                new Case("SG", "u2", 0, 0, 50.0, true, "HOLDOUT"),
                new Case("SG", "u3", 10_000, 30, 80.0, true, "AUTO_ROLLBACK"),
                new Case("SG", "u4", 10_000, 1, 250.0, true, "AUTO_ROLLBACK"),
                new Case("SG", "u5", 10_000, 1, 200.0, true, "PROMOTE"),
                new Case("MY", "u6", 10_000, 2, 120.0, true, "PROMOTE"),
                new Case("ID", "u6", 10_000, 2, 120.0, true, "EXCLUDED"),
                new Case("SG", "u7", 10_000, 1, 90.0, false, "HOLD"),
                new Case("SG", "u8", 10_000, 5, 199.0, true, "PROMOTE"),
                new Case("SG", "u9", 10_000, 25, 205.0, true, "AUTO_ROLLBACK"));

        for (Case c : cases) {
            var localCfg = new ExperimentConfig(
                    cfg.experimentKey(), c.bps(), cfg.allowedCountries(), cfg.variants(), cfg.forcedVariantUsers(), cfg.maxErrorRate(), cfg.maxP95LatencyMs());
            String baseVerdict = "PROMOTE";
            if (baseVerdict.equals(c.expected())) {
                baseOk++;
            }
            var dec = engine.evaluateAssignment(localCfg, new EvaluationContext(c.uid(), c.country()));
            String actual;
            if ("forced_override".equals(dec.reason())) {
                actual = "FORCED";
            } else if ("country_excluded".equals(dec.reason())) {
                actual = "EXCLUDED";
            } else if ("outside_rollout".equals(dec.reason())) {
                actual = "HOLDOUT";
            } else {
                actual = engine.evaluateHealth(localCfg, new RolloutMetricsSnapshot(1000, c.errs(), c.p95()), c::probeOk, false).status();
            }
            if (actual.equals(c.expected())) {
                guardOk++;
            }
        }
        return new RolloutBenchmarkSummary(cases.size(), baseOk, guardOk, baseOk / 12.0, guardOk / 12.0);
    }
}
