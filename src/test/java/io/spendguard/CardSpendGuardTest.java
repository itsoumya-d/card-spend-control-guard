package io.spendguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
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

    @Test
    void enforcesIndiaSmallPpiStockAndContactlessLimitsInPaise() {
        // Sources:
        // - https://www.rbi.org.in/Scripts/BS_ViewMasDirections.aspx?id=12156 (Para 9.1: Rs. 10,000 Small PPI cap = 1,000,000 paise)
        // - https://www.rbi.org.in/Scripts/NotificationUser.aspx?Id=11999&Mode=0 (Rs. 5,000 contactless PoS AFA cap = 500,000 paise)
        CountryPolicy in = CountryPolicy.loadStrict("IN", PACKS_DIR);
        assertEquals("IN", in.country());
        assertEquals("INR", in.currency());
        assertEquals(2, in.minorUnitExponent());

        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(
                in, ledger, Clock.fixed(Instant.parse("2026-12-07T09:00:00Z"), ZoneOffset.UTC));

        engine.issueCard("in-card-max", "in-fund-max", 1_000_000L, EnumSet.allOf(SpendChannel.class));
        assertThrows(IllegalArgumentException.class, () ->
                engine.issueCard("in-card-over", "in-fund-over", 1_000_001L, EnumSet.allOf(SpendChannel.class)));

        AuthorizationDecision tapOk = engine.authorize(new AuthorizationRequest(
                "in-tap-5k", "in-card-max", "m-in-1", 500_000L, "INR", SpendChannel.POS_CONTACTLESS, "5411", "IN"));
        assertTrue(tapOk.approved());

        AuthorizationDecision tapOver = engine.authorize(new AuthorizationRequest(
                "in-tap-over", "in-card-max", "m-in-1", 500_001L, "INR", SpendChannel.POS_CONTACTLESS, "5411", "IN"));
        assertFalse(tapOver.approved());
        assertEquals("SINGLE_TXN_CAP_EXCEEDED", tapOver.reasonCode());
        assertEquals(0L, ledger.netSystemSum());
    }

    @Test
    void enforcesIndiaFullKycAnnualFlowAndCertInRules() {
        // Sources:
        // - https://www.rbi.org.in/Scripts/BS_ViewMasDirections.aspx?id=12156 (Para 9.1: Rs. 1,20,000 FY load; Para 9.2: Rs. 2,00,000 Full-KYC)
        // - https://www.cert-in.org.in/PDF/CERT-In_Directions_70B_28.04.2022.pdf (6 hours cyber incident SLA; 180 days ICT log retention)
        CountryPolicy in = CountryPolicy.loadStrict("in", PACKS_DIR);
        assertEquals(12_000_000L, in.annualFlowCapMinor());
        assertEquals(20_000_000L, in.enhancedStockCapMinor());
        assertEquals(1, in.pdpcBreachNotifyDays());
        CountryPolicy.RuleSpec certIn = in.rules().stream()
                .filter(r -> "in_cert_in_70b_incident_sla".equals(r.id()))
                .findFirst()
                .orElseThrow();
        assertEquals(6L, certIn.values().get("notifyHours"));
        assertEquals(180L, certIn.values().get("ictLogRetentionDays"));
    }

    @Test
    void exposesIndiaDeclarativeRulesAndRejectsMalformedBadInputs() throws IOException {
        // Source: https://www.six-group.com/dam/download/financial-information/data-center/iso-currrency/lists/list-one.xml
        CountryPolicy in = CountryPolicy.loadStrict("IN", PACKS_DIR);
        assertTrue(in.rules().size() >= 4);
        assertTrue(in.rules().stream().allMatch(rule ->
                rule.sourceUrl().startsWith("https://") && "2026-12-07".equals(rule.checkedOn())));

        String baseJson = Files.readString(PACKS_DIR.resolve("in").resolve("rules.json"));
        String[] badReplacements = {
                baseJson.replace("\"currency\": \"INR\"", "\"currency\": \"in\""),
                baseJson.replace("\"minorUnitExponent\": 2", "\"minorUnitExponent\": -1"),
                baseJson.replace("\"defaultStockCapMinor\": 1000000", "\"defaultStockCapMinor\": -100"),
                baseJson.replace("\"singleTxnCapMinor\": 500000", "\"singleTxnCapMinor\": 0"),
                baseJson.replace("\"enhancedStockCapMinor\": 20000000", "\"enhancedStockCapMinor\": 500000")
        };
        String[] names = {"ba", "bb", "bc", "bd", "be"};
        int refused = 0;
        Path tmp = Files.createTempDirectory("bad-pack-test");
        for (int i = 0; i < badReplacements.length; i++) {
            Path sub = tmp.resolve(names[i]);
            Files.createDirectories(sub);
            Files.writeString(sub.resolve("rules.json"), badReplacements[i]);
            try {
                CountryPolicy.loadStrict(names[i], tmp);
            } catch (IllegalArgumentException expected) {
                refused++;
            }
        }
        assertEquals(5, refused);
    }

    @Test
    void enforcesSingaporeStrictPolicyAndIso4217MinorUnits() {
        // Source: https://www.six-group.com/dam/download/financial-information/data-center/iso-currrency/lists/list-one.xml
        CountryPolicy sg = CountryPolicy.loadStrict("SG", PACKS_DIR);
        assertEquals("SG", sg.country());
        assertEquals("SGD", sg.currency());
        assertEquals(2, sg.minorUnitExponent());
        CountryPolicy.RuleSpec ccyRule = sg.rules().stream()
                .filter(r -> "sg_currency_sgd".equals(r.id()))
                .findFirst()
                .orElseThrow();
        assertEquals(702L, ccyRule.values().get("numericCode"));
        assertEquals(2L, ccyRule.values().get("minorUnitExponent"));
        assertThrows(IllegalArgumentException.class, () -> CountryPolicy.loadStrict("ZZ", PACKS_DIR));
    }

    @Test
    void enforcesSingaporePsaEMoneyStockAndFlowWorkedExamples() {
        // Sources:
        // - https://sso.agc.gov.sg/SL/PSA2019-RG2?DocDate=20251216 (Reg 18(1): $20,000 stock cap; Reg 18(2): $100,000 flow cap)
        // - https://sso.agc.gov.sg/Act/PSA2019?ProvIds=P12-#pr24- (Section 24 personal payment account e-money restrictions)
        CountryPolicy sg = CountryPolicy.loadStrict("sg", PACKS_DIR);
        CountryPolicy.RuleSpec psr = sg.rules().stream()
                .filter(r -> "sg_psr_reg18_emoney_caps".equals(r.id()))
                .findFirst()
                .orElseThrow();
        assertEquals(2_000_000L, psr.values().get("enhancedStockCapMinor"));
        assertEquals(10_000_000L, psr.values().get("enhancedFlowCapMinor"));
        assertEquals(2_000_000L, sg.enhancedStockCapMinor());
        assertEquals(10_000_000L, sg.enhancedFlowCapMinor());

        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(sg, ledger, Clock.systemUTC());
        engine.issueCard("sg-psa-ok", "sg-fund-ok", 500_000L, EnumSet.allOf(SpendChannel.class));
        assertThrows(IllegalArgumentException.class, () ->
                engine.issueCard("sg-psa-over", "sg-fund-over", 500_001L, EnumSet.allOf(SpendChannel.class)));
        assertEquals("SINGLE_TXN_CAP_EXCEEDED", engine.authorize(
                new AuthorizationRequest("sg-over-1", "sg-psa-ok", "m-sg", 500_001L, "SGD", SpendChannel.ECOM, "5411", "SG")).reasonCode());
    }

    @Test
    void enforcesSingaporePdpcBreachWorkedExamples() {
        // Sources:
        // - https://www.pdpc.gov.sg/organisations/e-services/report-your-organisations-data-breach (3 calendar days; >= 500 individuals or significant harm)
        // - https://www.pdpc.gov.sg/data-protection-obligations (Accountability Obligation: DPO contact and retention policies)
        CountryPolicy sg = CountryPolicy.loadStrict("SG", PACKS_DIR);
        assertEquals(3, sg.pdpcBreachNotifyDays());
        assertEquals(500, sg.pdpcAffectedThreshold());
        assertTrue(sg.rules().stream().allMatch(rule ->
                rule.sourceUrl().startsWith("https://") && "2026-12-08".equals(rule.checkedOn())));
        assertEquals("NOT_NOTIFIABLE", BenchmarkRunner.assessPdpcBreach(sg, 499, false));
        assertEquals("NOTIFIABLE_3_DAYS", BenchmarkRunner.assessPdpcBreach(sg, 500, false));
        assertEquals("NOTIFIABLE_3_DAYS", BenchmarkRunner.assessPdpcBreach(sg, 700, false));
        assertEquals("NOTIFIABLE_3_DAYS", BenchmarkRunner.assessPdpcBreach(sg, 1, true));
    }

    @Test
    void runsFixedSingaporeEvalFileTwelveOfTwelve() {
        BenchmarkRunner.EvalResult eval = BenchmarkRunner.runSgEval(PACKS_DIR, Path.of("evals/sg_scenarios.json"));
        assertEquals(12, eval.passed());
        assertEquals(12, eval.total());
    }

    @Test
    void enforcesUnitedKingdomStrictPolicyAndIso4217Gbp() {
        // Source: https://www.six-group.com/dam/download/financial-information/data-center/iso-currrency/lists/list-one.xml
        CountryPolicy gb = CountryPolicy.loadStrict("GB", PACKS_DIR);
        assertEquals("GB", gb.country());
        assertEquals("GBP", gb.currency());
        assertEquals(2, gb.minorUnitExponent());
        CountryPolicy.RuleSpec ccyRule = gb.rules().stream()
                .filter(r -> "gb_currency_gbp".equals(r.id()))
                .findFirst()
                .orElseThrow();
        assertEquals(826L, ccyRule.values().get("numericCode"));
        assertEquals(2L, ccyRule.values().get("minorUnitExponent"));
        assertThrows(IllegalArgumentException.class, () -> CountryPolicy.loadStrict("XX", PACKS_DIR));
    }

    @Test
    void enforcesUnitedKingdomMlr2017Reg38EMoneyLimits() {
        // Source: https://www.legislation.gov.uk/uksi/2017/692/regulation/38 (GBP 150 stored/monthly, GBP 50 remote/cash redemption)
        CountryPolicy gb = CountryPolicy.loadStrict("gb", PACKS_DIR);
        CountryPolicy.RuleSpec reg38 = gb.rules().stream()
                .filter(r -> "gb_mlr2017_reg38_emoney_sdd".equals(r.id()))
                .findFirst()
                .orElseThrow();
        assertEquals(15_000L, reg38.values().get("maxStoredMinor"));
        assertEquals(15_000L, reg38.values().get("monthlyPaymentCapMinor"));
        assertEquals(5_000L, reg38.values().get("remoteOrCashRedemptionCapMinor"));

        CardSpendGuardEngine engine = new CardSpendGuardEngine(gb, new DoubleEntryLedger(), Clock.systemUTC());
        engine.issueCard("gb-ok", "gb-f-ok", 15_000L, EnumSet.allOf(SpendChannel.class));
        assertThrows(IllegalArgumentException.class, () ->
                engine.issueCard("gb-over", "gb-f-over", 15_001L, EnumSet.allOf(SpendChannel.class)));
        assertEquals("APPROVED", engine.authorize(
                new AuthorizationRequest("gb-txn-ok", "gb-ok", "m-gb", 5_000L, "GBP", SpendChannel.ECOM, "5411", "GB")).reasonCode());
        assertEquals("SINGLE_TXN_CAP_EXCEEDED", engine.authorize(
                new AuthorizationRequest("gb-txn-over", "gb-ok", "m-gb", 5_001L, "GBP", SpendChannel.ECOM, "5411", "GB")).reasonCode());
    }

    @Test
    void enforcesUnitedKingdomIcoBreachAndHmrcSimplifiedInvoice() {
        // Sources:
        // - https://ico.org.uk/for-organisations/report-a-breach/personal-data-breach/ (72-hour / 3-day reporting)
        // - https://www.gov.uk/guidance/record-keeping-for-vat-notice-70021 (GBP 250 simplified VAT invoice threshold, 6y VAT record retention)
        CountryPolicy gb = CountryPolicy.loadStrict("GB", PACKS_DIR);
        assertEquals(25_000L, gb.smallInvoiceCapMinor());
        assertEquals(3, gb.pdpcBreachNotifyDays());
        assertTrue(gb.rules().stream().allMatch(rule ->
                rule.sourceUrl().startsWith("https://") && "2026-12-08".equals(rule.checkedOn())));
        assertEquals("NOTIFIABLE_3_DAYS", BenchmarkRunner.assessPdpcBreach(gb, 1, true));
    }

    @Test
    void runsFixedUnitedKingdomEvalFileTwelveOfTwelve() {
        BenchmarkRunner.EvalResult eval = BenchmarkRunner.runCountryEval("GB", PACKS_DIR, Path.of("evals/gb_scenarios.json"));
        assertEquals(12, eval.passed());
        assertEquals(12, eval.total());
    }

    @Test
    void enforcesNewZealandStrictPolicyAndIso4217Nzd() {
        // Source: https://www.six-group.com/dam/download/financial-information/data-center/iso-currrency/lists/list-one.xml
        CountryPolicy nz = CountryPolicy.loadStrict("NZ", PACKS_DIR);
        assertEquals("NZ", nz.country());
        assertEquals("NZD", nz.currency());
        assertEquals(2, nz.minorUnitExponent());
        CountryPolicy.RuleSpec ccyRule = nz.rules().stream()
                .filter(r -> "nz_currency_nzd".equals(r.id()))
                .findFirst()
                .orElseThrow();
        assertEquals(554L, ccyRule.values().get("numericCode"));
        assertEquals(2L, ccyRule.values().get("minorUnitExponent"));
        assertThrows(IllegalArgumentException.class, () -> CountryPolicy.loadStrict("ZZ", PACKS_DIR));
    }

    @Test
    void enforcesNewZealandDiaSviAndPtrThresholds() {
        // Sources:
        // - https://www.dia.govt.nz/diawebsite.nsf/Files/AML-CFT-2025/$file/AMLCFT-Regulations-for-stored-value-instruments-1.pdf
        // - https://www.dia.govt.nz/diawebsite.nsf/Files/AML-CFT-2024/$file/New-AMLCFT-regulations-for-money-remitters-relating-to-wire-transfers-prescribed-transactions-suspicious-activity-reporting.pdf
        CountryPolicy nz = CountryPolicy.loadStrict("nz", PACKS_DIR);
        CountryPolicy.RuleSpec sviRule = nz.rules().stream()
                .filter(r -> "nz_dia_svi_reg15".equals(r.id()))
                .findFirst()
                .orElseThrow();
        assertEquals(99_999L, sviRule.values().get("cashRedeemableMaxExemptMinor"));
        assertEquals(499_999L, sviRule.values().get("nonCashRedeemableMaxExemptMinor"));
        assertEquals(999_999L, sviRule.values().get("annualReloadMaxExemptMinor"));

        CardSpendGuardEngine engine = new CardSpendGuardEngine(nz, new DoubleEntryLedger(), Clock.systemUTC());
        engine.issueCard("nz-ok", "nz-f-ok", 99_999L, EnumSet.allOf(SpendChannel.class));
        assertThrows(IllegalArgumentException.class, () ->
                engine.issueCard("nz-over", "nz-f-over", 100_000L, EnumSet.allOf(SpendChannel.class)));
        assertEquals("APPROVED", engine.authorize(
                new AuthorizationRequest("nz-txn-ok", "nz-ok", "m-nz", 99_999L, "NZD", SpendChannel.ECOM, "5411", "NZ")).reasonCode());
        assertEquals("SINGLE_TXN_CAP_EXCEEDED", engine.authorize(
                new AuthorizationRequest("nz-txn-over", "nz-ok", "m-nz", 100_000L, "NZD", SpendChannel.ECOM, "5411", "NZ")).reasonCode());
    }

    @Test
    void enforcesNewZealandIrdTaxableSupplyAndOpcBreachNotice() {
        // Sources:
        // - https://www.ird.govt.nz/gst/tax-invoices-for-gst/how-taxable-supply-information-for-gst-works
        // - https://www.ird.govt.nz/managing-my-tax/record-keeping
        // - https://www.privacy.org.nz/responsibilities/privacy-breaches/notify-us/
        CountryPolicy nz = CountryPolicy.loadStrict("NZ", PACKS_DIR);
        assertEquals(20_000L, nz.smallInvoiceCapMinor());
        assertEquals(3, nz.pdpcBreachNotifyDays());
        assertTrue(nz.rules().stream().allMatch(rule ->
                rule.sourceUrl().startsWith("https://") && "2026-12-09".equals(rule.checkedOn())));
        assertEquals("NOTIFIABLE_3_DAYS", BenchmarkRunner.assessPdpcBreach(nz, 1, true));
    }

    @Test
    void runsFixedNewZealandEvalFileTwelveOfTwelve() {
        BenchmarkRunner.EvalResult eval = BenchmarkRunner.runCountryEval("NZ", PACKS_DIR, Path.of("evals/nz_scenarios.json"));
        assertEquals(12, eval.passed());
        assertEquals(12, eval.total());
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
