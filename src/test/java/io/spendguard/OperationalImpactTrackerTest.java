package io.spendguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.spendguard.OperationalImpactTracker.ImpactDependencyException;
import io.spendguard.OperationalImpactTracker.ImprovementDirection;
import io.spendguard.OperationalImpactTracker.MetricReading;
import io.spendguard.OperationalImpactTracker.MetricUnit;
import io.spendguard.OperationalImpactTracker.OutcomeVerdict;
import io.spendguard.OperationalImpactTracker.SolutionImpactSpec;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class OperationalImpactTrackerTest {
    private static SolutionImpactSpec validSpec(String key, long observedMs, long savingsMinor) {
        return new SolutionImpactSpec(
                "venue-order-router",
                key,
                new MetricReading(1000L, MetricUnit.MS),
                new MetricReading(observedMs, MetricUnit.MS),
                ImprovementDirection.LOWER_IS_BETTER,
                500L,
                savingsMinor,
                "SGD");
    }

    @Test
    void normalImprovedSolutionPostsIdempotentlyWithZeroNetSum() {
        var ledger = new DoubleEntryLedger();
        var tracker = new OperationalImpactTracker(ledger, new IdempotencyStore<>(Duration.ofHours(24)));

        var first = tracker.evaluateAndRecord(validSpec("idem-01", 650L, 45_000L), null);
        assertEquals(OutcomeVerdict.IMPROVED, first.verdict());
        assertEquals(-350L, first.delta());
        assertEquals(3500L, first.shiftBps());
        assertTrue(first.ledgerPosted());
        assertEquals(0L, first.netSystemSum());
        assertEquals(1, ledger.postings().size());

        var replay = tracker.evaluateAndRecord(validSpec("idem-01", 650L, 45_000L), null);
        assertEquals(OutcomeVerdict.IMPROVED, replay.verdict());
        assertEquals(1, ledger.postings().size());
        assertEquals(0L, ledger.netSystemSum());
    }

    @Test
    void emptyInputsRejectedWithClearError() {
        var tracker = new OperationalImpactTracker(new DoubleEntryLedger(), new IdempotencyStore<>(Duration.ofHours(24)));
        assertThrows(IllegalArgumentException.class, () -> tracker.evaluateAndRecord(null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> tracker.evaluateAndRecord(
                        new SolutionImpactSpec(
                                "   ",
                                "idem-empty",
                                new MetricReading(10L, MetricUnit.COUNT),
                                new MetricReading(5L, MetricUnit.COUNT),
                                ImprovementDirection.LOWER_IS_BETTER,
                                100L,
                                0L,
                                "SGD"),
                        null));
        assertThrows(
                IllegalArgumentException.class,
                () -> tracker.evaluateAndRecord(
                        new SolutionImpactSpec(
                                "sol-1",
                                "idem-no-obs",
                                new MetricReading(10L, MetricUnit.COUNT),
                                null,
                                ImprovementDirection.LOWER_IS_BETTER,
                                100L,
                                0L,
                                "SGD"),
                        null));
    }

    @Test
    void malformedAndUnitMismatchedInputsRefused() {
        var tracker = new OperationalImpactTracker(new DoubleEntryLedger(), new IdempotencyStore<>(Duration.ofHours(24)));
        assertThrows(IllegalArgumentException.class, () -> new MetricReading(100L, null));
        assertThrows(IllegalArgumentException.class, () -> new MetricReading(-1L, MetricUnit.MS));

        var unitMismatch = new SolutionImpactSpec(
                "sol-mismatch",
                "idem-mm",
                new MetricReading(500L, MetricUnit.MS),
                new MetricReading(2L, MetricUnit.SECONDS),
                ImprovementDirection.LOWER_IS_BETTER,
                100L,
                0L,
                "SGD");
        assertThrows(IllegalArgumentException.class, () -> tracker.evaluateAndRecord(unitMismatch, null));

        tracker.evaluateAndRecord(validSpec("idem-dup", 700L, 1000L), null);
        assertThrows(
                IdempotencyConflictException.class,
                () -> tracker.evaluateAndRecord(validSpec("idem-dup", 600L, 1000L), null));
    }

    @Test
    void boundaryShift499Vs500BpsDeterminesVerdict() {
        var tracker = new OperationalImpactTracker(new DoubleEntryLedger(), new IdempotencyStore<>(Duration.ofHours(24)));
        var belowThreshold = tracker.evaluateAndRecord(validSpec("idem-499", 951L, 10_000L), null);
        assertEquals(490L, belowThreshold.shiftBps());
        assertEquals(OutcomeVerdict.NEUTRAL, belowThreshold.verdict());
        assertFalse(belowThreshold.ledgerPosted());

        var atThreshold = tracker.evaluateAndRecord(validSpec("idem-500", 950L, 10_000L), null);
        assertEquals(500L, atThreshold.shiftBps());
        assertEquals(OutcomeVerdict.IMPROVED, atThreshold.verdict());
        assertTrue(atThreshold.ledgerPosted());
    }

    @Test
    void failingTelemetryDependencyRaisesImpactDependencyException() {
        var tracker = new OperationalImpactTracker(new DoubleEntryLedger(), new IdempotencyStore<>(Duration.ofHours(24)));
        Supplier<MetricReading> timeoutSource = () -> {
            throw new IllegalStateException("telemetry collector timed out after 2000ms");
        };
        assertThrows(
                ImpactDependencyException.class,
                () -> tracker.evaluateAndRecord(validSpec("idem-timeout", 800L, 0L), timeoutSource));
    }

    @Test
    void zeroSumInvariantHoldsAnd12BadInputsRefused() {
        var ledger = new DoubleEntryLedger();
        var tracker = new OperationalImpactTracker(ledger, new IdempotencyStore<>(Duration.ofHours(24)));

        for (int i = 1; i <= 10; i++) {
            tracker.evaluateAndRecord(validSpec("idem-prop-" + i, 500L, 5000L * i), null);
            assertEquals(0L, ledger.netSystemSum());
        }

        List<Supplier<OperationalImpactTracker.ImpactReport>> badProbes = List.of(
                () -> tracker.evaluateAndRecord(null, null),
                () -> tracker.evaluateAndRecord(new SolutionImpactSpec("", "k1", new MetricReading(10, MetricUnit.MS), new MetricReading(5, MetricUnit.MS), ImprovementDirection.LOWER_IS_BETTER, 100, 0, "SGD"), null),
                () -> tracker.evaluateAndRecord(new SolutionImpactSpec("s1", "  ", new MetricReading(10, MetricUnit.MS), new MetricReading(5, MetricUnit.MS), ImprovementDirection.LOWER_IS_BETTER, 100, 0, "SGD"), null),
                () -> tracker.evaluateAndRecord(new SolutionImpactSpec("s1", "k2", null, new MetricReading(5, MetricUnit.MS), ImprovementDirection.LOWER_IS_BETTER, 100, 0, "SGD"), null),
                () -> tracker.evaluateAndRecord(new SolutionImpactSpec("s1", "k3", new MetricReading(10, MetricUnit.MS), null, ImprovementDirection.LOWER_IS_BETTER, 100, 0, "SGD"), null),
                () -> tracker.evaluateAndRecord(new SolutionImpactSpec("s1", "k4", new MetricReading(10, null), new MetricReading(5, MetricUnit.MS), ImprovementDirection.LOWER_IS_BETTER, 100, 0, "SGD"), null),
                () -> tracker.evaluateAndRecord(new SolutionImpactSpec("s1", "k5", new MetricReading(-5, MetricUnit.MS), new MetricReading(5, MetricUnit.MS), ImprovementDirection.LOWER_IS_BETTER, 100, 0, "SGD"), null),
                () -> tracker.evaluateAndRecord(new SolutionImpactSpec("s1", "k6", new MetricReading(10, MetricUnit.MS), new MetricReading(5, MetricUnit.SECONDS), ImprovementDirection.LOWER_IS_BETTER, 100, 0, "SGD"), null),
                () -> tracker.evaluateAndRecord(new SolutionImpactSpec("s1", "k7", new MetricReading(10, MetricUnit.MS), new MetricReading(5, MetricUnit.MS), null, 100, 0, "SGD"), null),
                () -> tracker.evaluateAndRecord(new SolutionImpactSpec("s1", "k8", new MetricReading(10, MetricUnit.MS), new MetricReading(5, MetricUnit.MS), ImprovementDirection.LOWER_IS_BETTER, 10_001, 0, "SGD"), null),
                () -> tracker.evaluateAndRecord(new SolutionImpactSpec("s1", "k9", new MetricReading(10, MetricUnit.MS), new MetricReading(5, MetricUnit.MS), ImprovementDirection.LOWER_IS_BETTER, 100, 0, "sg"), null),
                () -> tracker.evaluateAndRecord(validSpec("k10", 500, 0), () -> { throw new IllegalStateException("downstream down"); }));

        var stats = OperationalImpactTracker.evaluateInputValidationSuite(badProbes);
        assertEquals(12, stats.get("total"));
        assertEquals(12, stats.get("refused"));
    }
}
