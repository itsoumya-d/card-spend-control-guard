package io.spendguard;

import static org.junit.jupiter.api.Assertions.*;

import io.spendguard.ProductMarketApiGuard.*;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

final class ProductMarketApiGuardTest {
    private static final Instant T0 = Instant.parse("2026-12-31T08:00:00Z");

    private static ProductMarketConfig indiaBrokerage(boolean enabled, int maxReq, long maxDaily) {
        return new ProductMarketConfig("brokerage", CountryPolicy.loadStrict("IN", Path.of("packs")),
                enabled, maxReq, 60L, 10_000L, maxDaily, Set.of("orders:write"), "clearing:brokerage:IN");
    }

    private static ProductApiRequest req(String key, String tenant, String product, String cc,
            String cur, String scope, long amt, Instant at) {
        return new ProductApiRequest("req-" + key, key, tenant, product, cc, cur, scope, amt, at);
    }

    @Test
    void normalAllowedRequestPostsOnceAndReplaysIdempotently() {
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        ProductMarketApiGuard guard = new ProductMarketApiGuard(
                List.of(indiaBrokerage(true, 5, 1_000_000L)), ledger, Duration.ofHours(24), r -> true);
        ProductApiRequest first = req("k-1", "u-1", "brokerage", "IN", "INR", "orders:write", 50_000L, T0);
        ApiDecision d1 = guard.handle(first);
        ApiDecision d2 = guard.handle(first);
        assertTrue(d1.allowed() && !d1.replayed() && d2.replayed());
        assertEquals(DecisionCode.ALLOWED, d1.code());
        assertEquals(d1.postingId(), d2.postingId());
        assertEquals(1, ledger.postings().size());
        assertEquals(-50_000L, ledger.balanceOf("tenant:u-1"));
        assertEquals(50_000L, ledger.balanceOf("clearing:brokerage:IN"));
        assertEquals(0L, ledger.netSystemSum());
    }

    @Test
    void emptyInputsFailValidationAndEmptyRegistryRejectsUnknownMarket() {
        ProductMarketApiGuard emptyGuard = new ProductMarketApiGuard(
                List.of(), new DoubleEntryLedger(), Duration.ofHours(1), r -> true);
        assertEquals(DecisionCode.REJECTED_UNKNOWN_PRODUCT_MARKET,
                emptyGuard.handle(req("k-u", "u-1", "brokerage", "IN", "INR", "orders:write", 10_000L, T0)).code());
        assertThrows(IllegalArgumentException.class, () -> emptyGuard.handle(req(" ", "u-1", "brokerage", "IN", "INR", "orders:write", 10_000L, T0)));
        assertThrows(IllegalArgumentException.class, () -> emptyGuard.handle(req("k-e", " ", "brokerage", "IN", "INR", "orders:write", 10_000L, T0)));
        assertThrows(IllegalArgumentException.class, () -> emptyGuard.handle(req("k-p", "u-1", "", "IN", "INR", "orders:write", 10_000L, T0)));
        assertThrows(IllegalArgumentException.class, () -> emptyGuard.handle(req("k-s", "u-1", "brokerage", "IN", "INR", " ", 10_000L, T0)));
    }

    @Test
    void malformedInputsAndMutatedIdempotencyReplayFailClosed() {
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        ProductMarketApiGuard guard = new ProductMarketApiGuard(
                List.of(indiaBrokerage(true, 5, 1_000_000L)), ledger, Duration.ofHours(1), r -> true);
        assertThrows(IllegalArgumentException.class, () -> guard.handle(req("k-z", "u-1", "brokerage", "IN", "INR", "orders:write", 0L, T0)));
        assertThrows(IllegalArgumentException.class, () -> guard.handle(req("k-n", "u-1", "brokerage", "IN", "INR", "orders:write", -500L, T0)));
        assertThrows(IllegalArgumentException.class, () -> guard.handle(req("k-c", "u-1", "brokerage", "IN", "inr", "orders:write", 10_000L, T0)));
        guard.handle(req("k-dup", "u-1", "brokerage", "IN", "INR", "orders:write", 20_000L, T0));
        assertThrows(IdempotencyConflictException.class, () -> guard.handle(req("k-dup", "u-1", "brokerage", "IN", "INR", "orders:write", 25_000L, T0)));
        assertEquals(1, ledger.postings().size());
    }

    @Test
    void boundaryChecksEnforceMinTxnDailyAndRateWindowLimits() {
        ProductMarketConfig cfg = indiaBrokerage(true, 2, 510_000L);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        ProductMarketApiGuard guard = new ProductMarketApiGuard(List.of(cfg), ledger, Duration.ofHours(1), r -> true);
        long maxTxn = cfg.policy().singleTxnCapMinor();
        assertEquals(DecisionCode.REJECTED_BELOW_MIN_AMOUNT, guard.handle(req("b-1", "u-1", "brokerage", "IN", "INR", "orders:write", 9_999L, T0)).code());
        assertEquals(DecisionCode.REJECTED_OVER_TXN_CAP, guard.handle(req("b-2", "u-1", "brokerage", "IN", "INR", "orders:write", maxTxn + 1L, T0)).code());
        assertTrue(guard.handle(req("b-3", "u-1", "brokerage", "IN", "INR", "orders:write", 10_000L, T0)).allowed());
        assertTrue(guard.handle(req("b-4", "u-1", "brokerage", "IN", "INR", "orders:write", maxTxn, T0)).allowed());
        assertEquals(DecisionCode.REJECTED_RATE_LIMITED, guard.handle(req("b-5", "u-1", "brokerage", "IN", "INR", "orders:write", 10_000L, T0.plusSeconds(10))).code());
        assertEquals(DecisionCode.REJECTED_DAILY_VOLUME_CAP, guard.handle(req("b-6", "u-1", "brokerage", "IN", "INR", "orders:write", 10_000L, T0.plusSeconds(61))).code());
        assertEquals(0L, ledger.netSystemSum());
    }

    @Test
    void complianceDependencyFailureThrowsWithoutMutatingLedgerOrQuotas() {
        boolean[] fail = {true};
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        Function<ProductApiRequest, Boolean> check = r -> { if (fail[0]) throw new RuntimeException("sanctions timeout"); return Boolean.FALSE; };
        ProductMarketApiGuard guard = new ProductMarketApiGuard(List.of(indiaBrokerage(true, 1, 500_000L)), ledger, Duration.ofHours(1), check);
        ProductApiRequest r1 = req("d-1", "u-1", "brokerage", "IN", "INR", "orders:write", 20_000L, T0);
        assertThrows(ApiGuardDependencyException.class, () -> guard.handle(r1));
        assertEquals(0, ledger.postings().size());
        fail[0] = false;
        ApiDecision denied = guard.handle(r1);
        assertFalse(denied.allowed());
        assertEquals(DecisionCode.REJECTED_COMPLIANCE, denied.code());
        assertEquals(0, ledger.postings().size());
    }

    @Test
    void randomMultiMarketPropertyInvariantAndControlSuiteHold() {
        CountryPolicy inPolicy = CountryPolicy.loadStrict("IN", Path.of("packs"));
        CountryPolicy gbPolicy = CountryPolicy.loadStrict("GB", Path.of("packs"));
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        ProductMarketApiGuard guard = new ProductMarketApiGuard(
                List.of(
                        new ProductMarketConfig("brokerage", inPolicy, true, 50, 60L, 1_000L, 10_000_000L, Set.of("orders:write"), "clearing:brokerage:IN"),
                        new ProductMarketConfig("savings", gbPolicy, true, 50, 60L, 100L, 500_000L, Set.of("deposits:write"), "clearing:savings:GB")),
                ledger, Duration.ofHours(1), r -> true);
        Random rng = new Random(42L);
        int expectedUniqueAllowed = 0;
        for (int i = 0; i < 100; i++) {
            boolean isIn = rng.nextBoolean();
            String cc = isIn ? "IN" : "GB";
            long amt = isIn ? 1_000L + rng.nextInt(50_000) : 100L + rng.nextInt(4_000);
            ProductApiRequest r = req("prop-" + i, "t-" + (i % 5), isIn ? "brokerage" : "savings",
                    cc, isIn ? "INR" : "GBP", isIn ? "orders:write" : "deposits:write", amt, T0.plusSeconds(i));
            ApiDecision d1 = guard.handle(r);
            ApiDecision d2 = guard.handle(r);
            assertEquals(d1.code(), d2.code());
            assertTrue(d2.replayed());
            if (d1.allowed()) expectedUniqueAllowed++;
        }
        assertEquals(expectedUniqueAllowed, ledger.postings().size());
        assertEquals(0L, ledger.netSystemSum());
        SuiteResult suite = ProductMarketApiGuard.evaluateControlSuite(Path.of("packs"));
        assertEquals(0, suite.baselineBlocked());
        assertEquals(12, suite.guardedBlocked());
        assertEquals(12, suite.totalCases());
    }
}
