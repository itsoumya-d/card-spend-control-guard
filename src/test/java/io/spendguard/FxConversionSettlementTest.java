package io.spendguard;

import static org.junit.jupiter.api.Assertions.*;

import io.spendguard.FxConversionSettlementEngine.*;
import java.math.BigInteger;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

final class FxConversionSettlementTest {
    private static final Instant NOW = Instant.parse("2026-12-28T09:00:00Z");
    private static final Path PACKS = Path.of("packs");

    private static Map<String, CountryPolicy> packs() {
        return Map.of(
                "IN", CountryPolicy.loadStrict("IN", PACKS),
                "US", CountryPolicy.loadStrict("default", PACKS),
                "GB", CountryPolicy.loadStrict("GB", PACKS),
                "SG", CountryPolicy.loadStrict("SG", PACKS));
    }

    private static FxConversionSettlementEngine newEngine(DoubleEntryLedger ledger, Function<QuoteRequest, FxQuote> provider) {
        return new FxConversionSettlementEngine(ledger, new IdempotencyStore<>(Duration.ofHours(24)), packs(), 500, Duration.ofSeconds(60), provider);
    }

    private static FxQuote q(String id, String src, String dst, long ratePpm, int feeBps, Instant exp) {
        return new FxQuote(id, src, dst, ratePpm, feeBps, exp);
    }

    @Test
    void normalConversionPostsBalancedDualCurrencyLegsAndFee() {
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        var engine = newEngine(ledger, r -> q("q-1", "INR", "USD", 85_000_000L, 100, NOW.plusSeconds(30)));
        var res = engine.convert(new ConversionRequest("idem-fx-1", "inv-42", "IN", "US", 100_000L), NOW);

        assertFalse(res.replayed());
        assertEquals("INR", res.sourceCurrency());
        assertEquals("USD", res.destinationCurrency());
        assertEquals(1_000L, res.feeMinor());
        assertEquals(1_164L, res.destinationAmountMinor()); // floor(99_000 * 1e6 / 85e6)
        assertEquals(-100_000L, ledger.balanceOf("investor:inv-42:INR"));
        assertEquals(99_000L, ledger.balanceOf("fx_clearing:INR"));
        assertEquals(1_000L, ledger.balanceOf("fx_fee_revenue:INR"));
        assertEquals(-1_164L, ledger.balanceOf("fx_clearing:USD"));
        assertEquals(1_164L, ledger.balanceOf("investor:inv-42:USD"));
        assertEquals(0L, ledger.netSystemSum());
    }

    @Test
    void emptyAndBlankInputsAreRejectedBeforeProviderCall() {
        int[] calls = {0};
        var engine = newEngine(new DoubleEntryLedger(), r -> { calls[0]++; return q("q-1", "INR", "USD", 85_000_000L, 50, NOW.plusSeconds(30)); });
        assertThrows(IllegalArgumentException.class, () -> engine.convert(null, NOW));
        assertThrows(IllegalArgumentException.class, () -> engine.convert(new ConversionRequest(" ", "inv-1", "IN", "US", 10_000L), NOW));
        assertThrows(IllegalArgumentException.class, () -> engine.convert(new ConversionRequest("k-1", "", "IN", "US", 10_000L), NOW));
        assertThrows(IllegalArgumentException.class, () -> engine.convert(new ConversionRequest("k-1", "inv-1", " ", "US", 10_000L), NOW));
        assertEquals(0, calls[0]);
    }

    @Test
    void malformedRequestsAndCurrencyMismatchesAreRejected() {
        var engine = newEngine(new DoubleEntryLedger(), r -> q("q-bad", "EUR", "USD", 920_000L, 50, NOW.plusSeconds(30)));
        assertThrows(IllegalArgumentException.class, () -> engine.convert(new ConversionRequest("k-1", "inv-1", "IN", "IN", 10_000L), NOW));
        assertThrows(IllegalArgumentException.class, () -> engine.convert(new ConversionRequest("k-2", "inv-1", "IN", "US", 0L), NOW));
        assertThrows(IllegalArgumentException.class, () -> engine.convert(new ConversionRequest("k-3", "inv-1", "IN", "US", -500L), NOW));
        assertThrows(IllegalArgumentException.class, () -> engine.convert(new ConversionRequest("k-4", "inv-1", "ZZ", "US", 10_000L), NOW));
        assertThrows(IllegalArgumentException.class, () -> engine.convert(new ConversionRequest("k-5", "inv-1", "IN", "US", 10_000L), NOW));
    }

    @Test
    void boundaryValuesEnforceCapsQuoteTtlAndZeroDestinationFloor() {
        var engine = newEngine(new DoubleEntryLedger(), r -> q("q-b", "INR", "USD", 85_000_000L, 0, NOW.plusSeconds(60)));
        assertEquals(5_882L, engine.convert(new ConversionRequest("k-cap", "inv-1", "IN", "US", 500_000L), NOW).destinationAmountMinor());
        assertThrows(IllegalArgumentException.class, () -> engine.convert(new ConversionRequest("k-over", "inv-1", "IN", "US", 500_001L), NOW));
        var expired = newEngine(new DoubleEntryLedger(), r -> q("q-exp", "INR", "USD", 85_000_000L, 50, NOW));
        assertThrows(IllegalStateException.class, () -> expired.convert(new ConversionRequest("k-exp", "inv-1", "IN", "US", 10_000L), NOW));
        var dust = newEngine(new DoubleEntryLedger(), r -> q("q-dust", "INR", "USD", 85_000_000L, 50, NOW.plusSeconds(20)));
        assertThrows(IllegalArgumentException.class, () -> dust.convert(new ConversionRequest("k-dust", "inv-1", "IN", "US", 50L), NOW));
    }

    @Test
    void failingOrNullQuoteProviderThrowsExplicitErrorWithoutPosting() {
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        var throwing = newEngine(ledger, r -> { throw new RuntimeException("FX feed timeout"); });
        var ex = assertThrows(FxQuoteProviderException.class, () -> throwing.convert(new ConversionRequest("k-f1", "inv-1", "IN", "US", 10_000L), NOW));
        assertTrue(ex.getMessage().contains("FX quote provider failed"));
        assertTrue(ledger.postings().isEmpty());
        var returningNull = newEngine(ledger, r -> null);
        assertThrows(FxQuoteProviderException.class, () -> returningNull.convert(new ConversionRequest("k-f2", "inv-1", "IN", "US", 10_000L), NOW));
    }

    @Test
    void idempotentReplayAndTamperedPayloadConflictAreEnforced() {
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        var engine = newEngine(ledger, r -> q("q-id", "INR", "USD", 85_000_000L, 50, NOW.plusSeconds(30)));
        var first = engine.convert(new ConversionRequest("idem-1", "inv-9", "IN", "US", 200_000L), NOW);
        var replay = engine.convert(new ConversionRequest("idem-1", "inv-9", "IN", "US", 200_000L), NOW);
        assertFalse(first.replayed());
        assertTrue(replay.replayed());
        assertEquals(first.destinationAmountMinor(), replay.destinationAmountMinor());
        assertEquals(3, ledger.postings().size());
        assertThrows(IdempotencyConflictException.class, () -> engine.convert(new ConversionRequest("idem-1", "inv-9", "IN", "US", 250_000L), NOW));
    }

    @Test
    void propertyPerCurrencyZeroSumAndTwelveCaseEvalPass() {
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        Random rng = new Random(20261228L);
        var engine = newEngine(ledger, r -> q("q-" + r.sourceCurrency() + r.destinationCurrency(), r.sourceCurrency(), r.destinationCurrency(), 1_300_000L, 75, NOW.plusSeconds(30)));
        for (int i = 0; i < 100; i++) {
            long amt = 1_000L + rng.nextInt(4_000);
            var res = engine.convert(new ConversionRequest("k-p-" + i, "inv-" + (i % 5), "GB", "US", amt), NOW);
            long expected = BigInteger.valueOf(amt - res.feeMinor()).multiply(BigInteger.valueOf(1_000_000L)).divide(BigInteger.valueOf(1_300_000L)).longValueExact();
            assertEquals(expected, res.destinationAmountMinor());
        }
        Map<String, Long> perAccount = new HashMap<>();
        Map<String, String> accountCurrency = new HashMap<>();
        for (DoubleEntryLedger.Posting p : ledger.postings()) {
            perAccount.merge(p.debitAccount(), -p.amountMinor(), Math::addExact);
            perAccount.merge(p.creditAccount(), p.amountMinor(), Math::addExact);
            accountCurrency.put(p.debitAccount(), p.currency());
            accountCurrency.put(p.creditAccount(), p.currency());
        }
        Map<String, Long> perCurrency = new HashMap<>();
        for (var e : perAccount.entrySet()) perCurrency.merge(accountCurrency.get(e.getKey()), e.getValue(), Math::addExact);
        assertEquals(2, perCurrency.size());
        assertTrue(perCurrency.values().stream().allMatch(v -> v == 0L));
        assertEquals(0L, ledger.netSystemSum());

        var eval = FxConversionSettlementEngine.evaluateControlSuite();
        assertEquals(12, eval.totalCases());
        assertEquals(0, eval.baselinePassed());
        assertEquals(12, eval.guardedPassed());
    }
}
