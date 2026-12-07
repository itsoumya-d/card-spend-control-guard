package io.spendguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CardSpendGuardTest {

    private static final Path PACKS_DIR = Path.of("packs");

    @Test
    void authorizesAndCapturesMinorUnitsWithZeroDoubleEntrySum() {
        CountryPolicy sg = CountryPolicy.load("SG", PACKS_DIR);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(
                sg, ledger, Clock.fixed(Instant.parse("2026-12-05T08:00:00Z"), ZoneOffset.UTC));

        CardAccount card = engine.issueCard("card-001", "funding-sg-001", 200_000L, EnumSet.allOf(SpendChannel.class));
        AuthorizationDecision decision = engine.authorize(
                new AuthorizationRequest(
                        "uuid-auth-1",
                        "card-001",
                        "merchant-sg-grab",
                        4_550L,
                        "SGD",
                        SpendChannel.ECOM,
                        "4121",
                        "SG"));

        assertTrue(decision.approved());
        assertFalse(decision.replayed());
        assertEquals(195_450L, ledger.balanceOf("funding-sg-001"));
        assertEquals(4_550L, ledger.balanceOf("pending:card-001"));
        assertEquals(0L, ledger.netSystemSum());
    }

    @Test
    void rejectsEmptyOrMalformedInputsWithoutMutatingLedger() {
        CountryPolicy sg = CountryPolicy.load("SG", PACKS_DIR);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(sg, ledger, Clock.systemUTC());
        engine.issueCard("card-002", "funding-sg-002", 100_000L, EnumSet.allOf(SpendChannel.class));

        assertThrows(IllegalArgumentException.class, () ->
                engine.authorize(new AuthorizationRequest("", "card-002", "m1", 1000L, "SGD", SpendChannel.ECOM, "5411", "SG")));
        assertThrows(IllegalArgumentException.class, () ->
                engine.authorize(new AuthorizationRequest("uuid-neg", "card-002", "m1", -50L, "SGD", SpendChannel.ECOM, "5411", "SG")));
        assertThrows(IllegalArgumentException.class, () ->
                engine.authorize(new AuthorizationRequest("uuid-zero", "card-002", "m1", 0L, "SGD", SpendChannel.ECOM, "5411", "SG")));
        assertEquals(0L, ledger.netSystemSum());
        assertEquals(100_000L, ledger.balanceOf("funding-sg-002"));
    }

    @Test
    void replaysExactMatchRetryAndRejectsPayloadMismatchOnReusedKey() {
        CountryPolicy sg = CountryPolicy.load("SG", PACKS_DIR);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(sg, ledger, Clock.systemUTC());
        engine.issueCard("card-003", "funding-sg-003", 100_000L, EnumSet.allOf(SpendChannel.class));

        AuthorizationRequest req = new AuthorizationRequest(
                "uuid-retry-1", "card-003", "m-001", 25_000L, "SGD", SpendChannel.POS_CONTACTLESS, "5812", "SG");
        AuthorizationDecision first = engine.authorize(req);
        AuthorizationDecision replay = engine.authorize(req);

        assertTrue(first.approved());
        assertFalse(first.replayed());
        assertTrue(replay.approved());
        assertTrue(replay.replayed());
        assertEquals(first.event().payloadSha256(), replay.event().payloadSha256());
        assertEquals(75_000L, ledger.balanceOf("funding-sg-003"));

        AuthorizationRequest tamperedRetry = new AuthorizationRequest(
                "uuid-retry-1", "card-003", "m-001", 30_000L, "SGD", SpendChannel.POS_CONTACTLESS, "5812", "SG");
        assertThrows(IdempotencyConflictException.class, () -> engine.authorize(tamperedRetry));
        assertEquals(75_000L, ledger.balanceOf("funding-sg-003"));
        assertEquals(0L, ledger.netSystemSum());
    }

    @Test
    void enforcesExactSingaporeStockAndFlowBoundaries() {
        CountryPolicy sg = CountryPolicy.load("SG", PACKS_DIR);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(sg, ledger, Clock.systemUTC());
        engine.issueCard("card-004", "funding-sg-004", 500_000L, EnumSet.allOf(SpendChannel.class));

        AuthorizationDecision atBoundary = engine.authorize(
                new AuthorizationRequest("uuid-cap-ok", "card-004", "m-002", 500_000L, "SGD", SpendChannel.ECOM, "5999", "SG"));
        assertTrue(atBoundary.approved());

        AuthorizationDecision oneMinorOver = engine.authorize(
                new AuthorizationRequest("uuid-cap-over", "card-004", "m-002", 1L, "SGD", SpendChannel.ECOM, "5999", "SG"));
        assertFalse(oneMinorOver.approved());
        assertEquals("INSUFFICIENT_FUNDS", oneMinorOver.reasonCode());

        assertThrows(IllegalArgumentException.class, () ->
                engine.issueCard("card-cap-bad", "funding-over-cap", 500_001L, EnumSet.allOf(SpendChannel.class)));
        assertEquals(0L, ledger.netSystemSum());
    }

    @Test
    void handlesMissingPackFallbackAndMissingDefaultPackFailure() {
        CountryPolicy fallback = CountryPolicy.load("JP", PACKS_DIR);
        assertEquals("DEFAULT", fallback.country());
        assertEquals("USD", fallback.currency());

        assertThrows(IllegalStateException.class, () -> CountryPolicy.load("SG", Path.of("nonexistent-packs-dir")));
    }

    @Test
    void blocksDisabledChannelsFrozenCardsBlockedMccsAndPurgesExpiredIdempotency() {
        Instant start = Instant.parse("2026-12-05T00:00:00Z");
        MutableClock clock = new MutableClock(start);
        CountryPolicy sg = CountryPolicy.load("SG", PACKS_DIR);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(sg, ledger, clock);

        CardAccount card = engine.issueCard("card-005", "funding-sg-005", 100_000L, EnumSet.of(SpendChannel.ECOM));

        AuthorizationDecision blockedChannel = engine.authorize(
                new AuthorizationRequest("uuid-ch", "card-005", "m1", 1_000L, "SGD", SpendChannel.ATM_WITHDRAWAL, "6011", "SG"));
        assertFalse(blockedChannel.approved());
        assertEquals("CHANNEL_DISABLED", blockedChannel.reasonCode());

        AuthorizationDecision blockedMcc = engine.authorize(
                new AuthorizationRequest("uuid-mcc", "card-005", "m1", 1_000L, "SGD", SpendChannel.ECOM, "7995", "SG"));
        assertFalse(blockedMcc.approved());
        assertEquals("MCC_BLOCKED", blockedMcc.reasonCode());

        card.freeze();
        AuthorizationDecision frozenDecision = engine.authorize(
                new AuthorizationRequest("uuid-frozen", "card-005", "m1", 1_000L, "SGD", SpendChannel.ECOM, "5411", "SG"));
        assertFalse(frozenDecision.approved());
        assertEquals("CARD_NOT_ACTIVE", frozenDecision.reasonCode());

        clock.advanceSeconds(73 * 3600L);
        int purged = engine.purgeExpiredIdempotency();
        assertTrue(purged >= 3);
        assertEquals(0L, ledger.netSystemSum());
    }

    @Test
    void randomizedTenThousandOperationPropertyMaintainsZeroSumAndDeterministicKafkaEvents() {
        CountryPolicy sg = CountryPolicy.load("SG", PACKS_DIR);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(sg, ledger, Clock.systemUTC());

        for (int c = 0; c < 10; c++) {
            engine.issueCard("card-r-" + c, "fund-r-" + c, 400_000L, EnumSet.allOf(SpendChannel.class));
        }

        Random rng = new Random(42L);
        String[] lastKeys = new String[10];
        AuthorizationRequest[] lastReqs = new AuthorizationRequest[10];

        for (int i = 0; i < 10_000; i++) {
            int idx = rng.nextInt(10);
            if (lastReqs[idx] != null && rng.nextInt(4) == 0) {
                AuthorizationDecision replay = engine.authorize(lastReqs[idx]);
                assertTrue(replay.replayed());
                assertTrue(replay.event().toKafkaJson().contains("\"topic\":\"card.spend.decisions\""));
            } else {
                String key = UUID.nameUUIDFromBytes(("op-" + i).getBytes()).toString();
                long amt = 100L + rng.nextInt(5_000);
                AuthorizationRequest req = new AuthorizationRequest(
                        key, "card-r-" + idx, "merch-" + idx, amt, "SGD", SpendChannel.ECOM, "5411", "SG");
                AuthorizationDecision d = engine.authorize(req);
                lastKeys[idx] = key;
                lastReqs[idx] = req;
                if (d.approved() && rng.nextBoolean()) {
                    engine.capture("cap-" + key, d.postingId(), "settlement-clearing", amt);
                }
            }
        }

        assertEquals(0L, ledger.netSystemSum());
        BenchmarkRunner.Result res = BenchmarkRunner.runSuite(PACKS_DIR);
        assertEquals(0L, res.ledgerResidualMinor());
        assertEquals(12, res.guardedPassed());
        assertEquals(12, res.guardedTotal());
    }

    @Test
    void rejectsUnknownOrBlankCountryWithoutSilentGuess() {
        // Explicit country selection rejects unknown or missing codes rather than silently falling back.
        IllegalArgumentException unknown = assertThrows(
                IllegalArgumentException.class, () -> CountryPolicy.loadStrict("XX", PACKS_DIR));
        assertTrue(unknown.getMessage().contains("Unknown country rule pack"));
        assertThrows(IllegalArgumentException.class, () -> CountryPolicy.loadStrict("", PACKS_DIR));
        assertThrows(IllegalArgumentException.class, () -> CountryPolicy.loadStrict(null, PACKS_DIR));
        assertEquals("DEFAULT", CountryPolicy.load("JP", PACKS_DIR).country());
    }

    @Test
    void enforcesGermanySimplifiedEMoneyStockAndRemoteTxnLimits() {
        // Source: https://www.gesetze-im-internet.de/kredwg/__25i.html (KWG § 25i Abs. 2 Nr. 1, 2, 6: 150 EUR cap, 50 EUR remote txn)
        CountryPolicy de = CountryPolicy.loadStrict("DE", PACKS_DIR);
        assertEquals("DE", de.country());
        assertEquals("EUR", de.currency());
        assertEquals(2, de.minorUnitExponent());

        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(
                de, ledger, Clock.fixed(Instant.parse("2026-12-07T09:00:00Z"), ZoneOffset.UTC));

        engine.issueCard("de-card-max", "de-fund-max", 15_000L, EnumSet.allOf(SpendChannel.class));
        assertThrows(IllegalArgumentException.class, () ->
                engine.issueCard("de-card-over", "de-fund-over", 15_001L, EnumSet.allOf(SpendChannel.class)));

        AuthorizationDecision remoteOk = engine.authorize(
                new AuthorizationRequest("de-auth-50", "de-card-max", "m-de-1", 5_000L, "EUR", SpendChannel.ECOM, "5411", "DE"));
        assertTrue(remoteOk.approved());

        AuthorizationDecision remoteOver = engine.authorize(
                new AuthorizationRequest("de-auth-over", "de-card-max", "m-de-1", 5_001L, "EUR", SpendChannel.ECOM, "5411", "DE"));
        assertFalse(remoteOver.approved());
        assertEquals("SINGLE_TXN_CAP_EXCEEDED", remoteOver.reasonCode());

        assertTrue(engine.authorize(
                new AuthorizationRequest("de-auth-50b", "de-card-max", "m-de-1", 5_000L, "EUR", SpendChannel.ECOM, "5411", "DE")).approved());
        assertTrue(engine.authorize(
                new AuthorizationRequest("de-auth-50c", "de-card-max", "m-de-1", 5_000L, "EUR", SpendChannel.ECOM, "5411", "DE")).approved());
        AuthorizationDecision flowExhausted = engine.authorize(
                new AuthorizationRequest("de-auth-flow-over", "de-card-max", "m-de-1", 1L, "EUR", SpendChannel.ECOM, "5411", "DE"));
        assertFalse(flowExhausted.approved());
        assertEquals("ANNUAL_FLOW_CAP_EXCEEDED", flowExhausted.reasonCode());
        assertEquals(0L, ledger.netSystemSum());
    }

    @Test
    void enforcesGermanyAmlEnhancedAndBreachSlaThresholds() {
        // Sources:
        // - https://www.gesetze-im-internet.de/gwg_2017/__10.html (§ 10 Abs. 3 Nr. 2 GwG: 1,000 EUR transfer / 15,000 EUR CDD)
        // - https://www.gesetze-im-internet.de/bdsg_2018/__65.html (§ 65 Abs. 1 BDSG: 72 hours / 3 days breach notify SLA)
        // - https://www.gesetze-im-internet.de/ustdv_1980/__33.html (§ 33 UStDV: 250 EUR small-value invoice)
        CountryPolicy de = CountryPolicy.loadStrict("DE", PACKS_DIR);
        assertEquals(15_000L, de.defaultStockCapMinor());
        assertEquals(100_000L, de.enhancedStockCapMinor());
        assertEquals(1_500_000L, de.enhancedFlowCapMinor());
        assertEquals(5_000L, de.singleTxnCapMinor());
        assertEquals(25_000L, de.smallInvoiceCapMinor());
        assertEquals(3, de.pdpcBreachNotifyDays());
        assertEquals(72, de.idempotencyRetentionHours());
    }

    @Test
    void exposesGermanyDeclarativeRuleMetadataWithCheckedUrls() {
        // Source: https://www.six-group.com/dam/download/financial-information/data-center/iso-currrency/lists/list-one.xml
        CountryPolicy de = CountryPolicy.loadStrict("de", PACKS_DIR);
        assertTrue(de.rules().size() >= 4);
        assertTrue(de.rules().stream().allMatch(rule ->
                rule.id() != null && !rule.id().isBlank()
                        && rule.decides() != null && !rule.decides().isBlank()
                        && rule.values() != null && !rule.values().isEmpty()
                        && rule.sourceUrl().startsWith("https://")
                        && "2026-12-07".equals(rule.checkedOn())));
        assertTrue(de.rules().stream().anyMatch(r ->
                "https://www.gesetze-im-internet.de/kredwg/__25i.html".equals(r.sourceUrl())));
        assertTrue(de.rules().stream().anyMatch(r ->
                "https://www.gesetze-im-internet.de/bdsg_2018/__65.html".equals(r.sourceUrl())));
    }

    @Test
    void rejectsCurrencyMismatchAndTamperedReplayUnderGermanyPolicy() {
        // Source: https://www.gesetze-im-internet.de/ustdv_1980/__33.html
        CountryPolicy de = CountryPolicy.loadStrict("DE", PACKS_DIR);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(de, ledger, Clock.systemUTC());
        engine.issueCard("de-card-cur", "de-fund-cur", 10_000L, EnumSet.of(SpendChannel.ECOM));

        AuthorizationDecision usdRejected = engine.authorize(
                new AuthorizationRequest("de-usd-1", "de-card-cur", "m-de-2", 1_000L, "USD", SpendChannel.ECOM, "5411", "DE"));
        assertFalse(usdRejected.approved());
        assertEquals("CURRENCY_MISMATCH", usdRejected.reasonCode());

        AuthorizationRequest valid = new AuthorizationRequest(
                "de-idem-1", "de-card-cur", "m-de-2", 2_500L, "EUR", SpendChannel.ECOM, "5411", "DE");
        assertTrue(engine.authorize(valid).approved());
        assertThrows(IdempotencyConflictException.class, () -> engine.authorize(
                new AuthorizationRequest("de-idem-1", "de-card-cur", "m-de-2", 3_000L, "EUR", SpendChannel.ECOM, "5411", "DE")));
        assertEquals(0L, ledger.netSystemSum());
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void advanceSeconds(long seconds) {
            this.current = this.current.plusSeconds(seconds);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
