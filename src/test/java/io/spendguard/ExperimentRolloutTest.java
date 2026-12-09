package io.spendguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ExperimentRolloutTest {
    private static ExperimentRolloutEngine.ExperimentConfig sampleConfig(int rolloutBps) {
        return new ExperimentRolloutEngine.ExperimentConfig(
                "checkout-v2-flow",
                rolloutBps,
                Set.of("SG", "MY"),
                List.of(
                        new ExperimentRolloutEngine.Variant("control", 50),
                        new ExperimentRolloutEngine.Variant("treatment", 50)),
                Map.of("qa-user-1", "treatment"),
                0.02,
                250.0);
    }

    @Test
    void normalCaseConsistentBucketingAndTargeting() {
        var engine = new ExperimentRolloutEngine();
        var cfg = sampleConfig(10_000);

        var first = engine.evaluateAssignment(cfg, new ExperimentRolloutEngine.EvaluationContext("u-101", "SG"));
        var second = engine.evaluateAssignment(cfg, new ExperimentRolloutEngine.EvaluationContext("u-101", "SG"));
        assertEquals(first.variant(), second.variant());
        assertEquals(first.bucket(), second.bucket());
        assertTrue(first.enrolled());

        var override = engine.evaluateAssignment(cfg, new ExperimentRolloutEngine.EvaluationContext("qa-user-1", "SG"));
        assertEquals("treatment", override.variant());
        assertTrue(override.enrolled());

        var outsideRegion = engine.evaluateAssignment(cfg, new ExperimentRolloutEngine.EvaluationContext("u-101", "DE"));
        assertEquals("control", outsideRegion.variant());
        assertFalse(outsideRegion.enrolled());
    }

    @Test
    void emptyInputRejected() {
        var engine = new ExperimentRolloutEngine();
        assertThrows(
                IllegalArgumentException.class,
                () -> new ExperimentRolloutEngine.ExperimentConfig(
                        "   ", 5000, Set.of("SG"), List.of(new ExperimentRolloutEngine.Variant("control", 1)), Map.of(), 0.02, 200));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ExperimentRolloutEngine.ExperimentConfig(
                        "exp-1", 5000, Set.of(), List.of(), Map.of(), 0.02, 200));
        assertThrows(
                IllegalArgumentException.class,
                () -> engine.evaluateAssignment(sampleConfig(5000), new ExperimentRolloutEngine.EvaluationContext("", "SG")));
        assertThrows(
                IllegalArgumentException.class,
                () -> engine.evaluateHealth(sampleConfig(5000), new ExperimentRolloutEngine.RolloutMetricsSnapshot(0, 0, 10.0), () -> true, false));
    }

    @Test
    void malformedInputRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> sampleConfig(10_001));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ExperimentRolloutEngine.ExperimentConfig(
                        "exp-bad", 5000, Set.of("SG"), List.of(new ExperimentRolloutEngine.Variant("a", 0)), Map.of(), 0.02, 200));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ExperimentRolloutEngine.RolloutMetricsSnapshot(100, -1, 10.0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ExperimentRolloutEngine.ExperimentConfig(
                        "exp-lat", 5000, Set.of("SG"), List.of(new ExperimentRolloutEngine.Variant("a", 1)), Map.of(), 1.5, 200));
    }

    @Test
    void boundaryValueExactBucketAndLatencyCeiling() {
        var engine = new ExperimentRolloutEngine();
        var zeroRollout = engine.evaluateAssignment(sampleConfig(0), new ExperimentRolloutEngine.EvaluationContext("u-99", "SG"));
        assertFalse(zeroRollout.enrolled());
        assertEquals("control", zeroRollout.variant());

        var cfg = sampleConfig(5000);
        var atSla = engine.evaluateHealth(cfg, new ExperimentRolloutEngine.RolloutMetricsSnapshot(1000, 20, 250.0), () -> true, false);
        assertEquals("PROMOTE", atSla.status());
        assertEquals(5000, atSla.effectiveRolloutBps());

        var overSla = engine.evaluateHealth(cfg, new ExperimentRolloutEngine.RolloutMetricsSnapshot(1000, 20, 250.01), () -> true, false);
        assertEquals("AUTO_ROLLBACK", overSla.status());
        assertEquals(0, overSla.effectiveRolloutBps());
    }

    @Test
    void dependencyFailureContainmentAndStrictMode() {
        var engine = new ExperimentRolloutEngine();
        var cfg = sampleConfig(5000);
        var okMetrics = new ExperimentRolloutEngine.RolloutMetricsSnapshot(100, 0, 45.0);

        var held = engine.evaluateHealth(cfg, okMetrics, () -> {
            throw new IllegalStateException("metrics collector timed out");
        }, false);
        assertEquals("HOLD", held.status());
        assertTrue(held.reason().contains("timed out"));

        assertThrows(
                ExperimentRolloutEngine.ExperimentDependencyException.class,
                () -> engine.evaluateHealth(cfg, okMetrics, () -> false, true));
    }

    @Test
    void propertyInvariantsAndBenchmark() {
        var engine = new ExperimentRolloutEngine();
        var cfg = sampleConfig(10_000);
        for (int i = 0; i < 200; i++) {
            var d = engine.evaluateAssignment(cfg, new ExperimentRolloutEngine.EvaluationContext("user-" + i, "SG"));
            assertTrue(d.bucket() >= 0 && d.bucket() < 10_000);
            assertTrue("control".equals(d.variant()) || "treatment".equals(d.variant()));
        }

        var bench = ExperimentRolloutEngine.benchmarkRolloutEngine();
        assertEquals(12, bench.totalCases());
        assertEquals(12, bench.guardedPassed());
        assertTrue(bench.guardedAccuracy() > bench.baselineAccuracy());
    }
}
