package io.spendguard;

import io.spendguard.SettlementCapacityPlanner.CapacityBenchmarkSummary;
import io.spendguard.SettlementCapacityPlanner.CapacityEstimatePlan;
import io.spendguard.SettlementCapacityPlanner.CapacityEstimateRequest;
import io.spendguard.SettlementCapacityPlanner.ClusterTelemetry;
import io.spendguard.SettlementCapacityPlanner.DependencyUnavailableException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

final class SettlementCapacityPlannerTest {
    private static final Path PACKS = Path.of("packs");

    @Test
    void normalCasePlansShardsReservesAndBalancesLedger() {
        SettlementCapacityPlanner planner = new SettlementCapacityPlanner(PACKS);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        IdempotencyStore<CapacityEstimatePlan> store = new IdempotencyStore<>(Duration.ofHours(24));
        CapacityEstimateRequest req = new CapacityEstimateRequest(
                "sg-checkout-v1", "SG", 500, 150, 2000, 10, 2500L, 120, true);

        CapacityEstimatePlan plan = planner.planCapacity(req, ledger, store, c -> new ClusterTelemetry(40, true));

        assertEquals("SG", plan.country());
        assertEquals("SGD", plan.currency());
        assertEquals(600, plan.effectiveTxnPerSecond());
        assertEquals(5, plan.requiredShards());
        assertEquals(15_000_000L, plan.reserveAllocationMinor());
        assertTrue(plan.policyCapCompliant());
        assertTrue(plan.slaHealthy());
        assertFalse(plan.replayed());
        assertEquals(0L, ledger.netSystemSum());
    }

    @Test
    void emptyAndMalformedInputsAreRejected() {
        SettlementCapacityPlanner planner = new SettlementCapacityPlanner(PACKS);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        IdempotencyStore<CapacityEstimatePlan> store = new IdempotencyStore<>(Duration.ofHours(24));

        assertThrows(IllegalArgumentException.class, () ->
                new CapacityEstimateRequest(" ", "SG", 100, 50, 1000, 10, 1000L, 100, true));
        assertThrows(IllegalArgumentException.class, () ->
                new CapacityEstimateRequest("p1", "SG", 0, 50, 1000, 10, 1000L, 100, true));
        assertThrows(IllegalArgumentException.class, () ->
                new CapacityEstimateRequest("p2", "SG", 100, 50, 12000, 10, 1000L, 100, true));
        assertThrows(IllegalArgumentException.class, () ->
                planner.planCapacity(
                        new CapacityEstimateRequest("p3", "ZZ", 100, 50, 1000, 10, 1000L, 100, true),
                        ledger,
                        store,
                        null));
    }

    @Test
    void boundarySingleTxnCapAndP99BudgetAreEnforcedAtExactThreshold() {
        SettlementCapacityPlanner planner = new SettlementCapacityPlanner(PACKS);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        IdempotencyStore<CapacityEstimatePlan> store = new IdempotencyStore<>(Duration.ofHours(24));

        CapacityEstimatePlan exactBoundary = planner.planCapacity(
                new CapacityEstimateRequest("sg-exact", "SG", 100, 100, 0, 1, 500_000L, 100, false),
                ledger,
                store,
                c -> new ClusterTelemetry(100, true));
        assertTrue(exactBoundary.policyCapCompliant());
        assertTrue(exactBoundary.slaHealthy());

        CapacityEstimatePlan overCap = planner.planCapacity(
                new CapacityEstimateRequest("sg-over", "SG", 100, 100, 0, 1, 500_001L, 100, false),
                ledger,
                store,
                c -> new ClusterTelemetry(100, true));
        assertFalse(overCap.policyCapCompliant());
        assertFalse(overCap.slaHealthy());
        assertTrue(overCap.reason().startsWith("POLICY_CAP_EXCEEDED"));
    }

    @Test
    void failingDependencyProbeRaisesClearException() {
        SettlementCapacityPlanner planner = new SettlementCapacityPlanner(PACKS);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        IdempotencyStore<CapacityEstimatePlan> store = new IdempotencyStore<>(Duration.ofHours(24));
        CapacityEstimateRequest req = new CapacityEstimateRequest(
                "probe-fail", "GB", 200, 100, 1000, 5, 1000L, 100, true);

        assertThrows(DependencyUnavailableException.class, () ->
                planner.planCapacity(req, ledger, store, c -> {
                    throw new java.util.concurrent.TimeoutException("metrics scrape timed out");
                }));
        assertThrows(DependencyUnavailableException.class, () ->
                planner.planCapacity(req, ledger, store, c -> new ClusterTelemetry(20, false)));
    }

    @Test
    void idempotencyReplayHasSingleEffectAndConflictThrows() {
        SettlementCapacityPlanner planner = new SettlementCapacityPlanner(PACKS);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        IdempotencyStore<CapacityEstimatePlan> store = new IdempotencyStore<>(Duration.ofHours(24));
        CapacityEstimateRequest req = new CapacityEstimateRequest(
                "idem-plan", "SG", 200, 100, 1000, 5, 1000L, 100, true);

        CapacityEstimatePlan first = planner.planCapacity(req, ledger, store, null);
        CapacityEstimatePlan replay = planner.planCapacity(req, ledger, store, null);
        assertFalse(first.replayed());
        assertTrue(replay.replayed());
        assertEquals(1, ledger.postings().size());
        assertEquals(0L, ledger.netSystemSum());

        CapacityEstimateRequest mutated = new CapacityEstimateRequest(
                "idem-plan", "SG", 250, 100, 1000, 5, 1000L, 100, true);
        assertThrows(IdempotencyConflictException.class, () ->
                planner.planCapacity(mutated, ledger, store, null));
    }

    @Test
    void propertyInvariantLedgerSumsToZeroAcross100RandomPlansAndSuitePasses12Of12() {
        SettlementCapacityPlanner planner = new SettlementCapacityPlanner(PACKS);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        IdempotencyStore<CapacityEstimatePlan> store = new IdempotencyStore<>(Duration.ofHours(24));
        String[] countries = {"SG", "GB", "NZ", "DE"};
        Random rng = new Random(42L);

        for (int i = 0; i < 100; i++) {
            String cc = countries[i % countries.length];
            CapacityEstimateRequest req = new CapacityEstimateRequest(
                    "prop-" + i,
                    cc,
                    100 + rng.nextInt(900),
                    50 + rng.nextInt(150),
                    1000 + rng.nextInt(2000),
                    5 + rng.nextInt(10),
                    500L + rng.nextInt(3000),
                    120,
                    true);
            assertFalse(planner.planCapacity(req, ledger, store, null).replayed());
            assertTrue(planner.planCapacity(req, ledger, store, null).replayed());
            assertEquals(0L, ledger.netSystemSum());
        }
        assertEquals(100, ledger.postings().size());

        CapacityBenchmarkSummary bench = planner.evaluateCapacitySuite();
        assertEquals(12, bench.totalCases());
        assertTrue(bench.baselineSafe() < bench.guardedSafe());
        assertEquals(12, bench.guardedSafe());
        assertEquals(0L, bench.simulationNetSum());
    }
}
