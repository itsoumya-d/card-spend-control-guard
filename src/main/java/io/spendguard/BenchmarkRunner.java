package io.spendguard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/** Deterministic CLI benchmark running 10,000 card ledger operations and 12 guarded invariants. */
public final class BenchmarkRunner {
    public record Result(
            int operations,
            long elapsedMillis,
            long ledgerResidualMinor,
            int guardedPassed,
            int guardedTotal) {}

    public record EvalResult(int passed, int total) {}

    public static void main(String[] args) {
        Path packs = args.length > 0 ? Path.of(args[0]) : Path.of("packs");
        if (args.length > 1) {
            Path evalPath = Path.of(args[1]);
            long evalStartNs = System.nanoTime();
            String country = detectEvalCountry(evalPath);
            EvalResult eval = runCountryEval(country, packs, evalPath);
            long evalElapsedMs = (System.nanoTime() - evalStartNs) / 1_000_000L;
            int rowsRejected = eval.total() - eval.passed();
            System.out.printf(
                    "%s_eval_passed=%d/%d rows_in=%d rows_out=%d rows_rejected=%d elapsed_ms=%d%n",
                    country.toLowerCase(java.util.Locale.ROOT),
                    eval.passed(),
                    eval.total(),
                    eval.total(),
                    eval.passed(),
                    rowsRejected,
                    evalElapsedMs);
            if (eval.passed() != eval.total()) {
                System.exit(1);
            }
            return;
        }
        Result res = runSuite(packs);
        System.out.printf(
                "ops=%d elapsed_ms=%d ledger_residual=%d guarded=%d/%d%n",
                res.operations(),
                res.elapsedMillis(),
                res.ledgerResidualMinor(),
                res.guardedPassed(),
                res.guardedTotal());
        if (res.ledgerResidualMinor() != 0L || res.guardedPassed() != res.guardedTotal()) {
            System.exit(1);
        }
    }

    public static String assessPdpcBreach(
            CountryPolicy policy, int affectedIndividuals, boolean significantHarm) {
        if (significantHarm || affectedIndividuals >= policy.pdpcAffectedThreshold()) {
            return "NOTIFIABLE_" + policy.pdpcBreachNotifyDays() + "_DAYS";
        }
        return "NOT_NOTIFIABLE";
    }

    @SuppressWarnings("unchecked")
    public static EvalResult runSgEval(Path packsDir, Path evalFile) {
        return runCountryEval("SG", packsDir, evalFile);
    }

    @SuppressWarnings("unchecked")
    public static EvalResult runCountryEval(String countryCode, Path packsDir, Path evalFile) {
        CountryPolicy policy = CountryPolicy.loadStrict(countryCode, packsDir);
        try {
            Map<String, Object> root = MiniJson.parseObject(Files.readString(evalFile, StandardCharsets.UTF_8));
            List<Map<String, Object>> cases = (List<Map<String, Object>>) root.get("cases");
            if (cases == null || cases.isEmpty()) {
                throw new IllegalStateException("Eval suite has no cases: " + evalFile);
            }
            int passed = 0;
            for (int i = 0; i < cases.size(); i++) {
                if (evaluateSgCase(policy, cases.get(i), i)) {
                    passed++;
                }
            }
            return new EvalResult(passed, cases.size());
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read eval file: " + evalFile, ex);
        }
    }

    private static String detectEvalCountry(Path evalFile) {
        try {
            Map<String, Object> root = MiniJson.parseObject(Files.readString(evalFile, StandardCharsets.UTF_8));
            Object country = root.get("country");
            return country != null ? String.valueOf(country) : "SG";
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read eval file: " + evalFile, ex);
        }
    }

    private static boolean evaluateSgCase(CountryPolicy sg, Map<String, Object> row, int idx) {
        String kind = String.valueOf(row.get("kind"));
        return switch (kind) {
            case "RULE_VALUE" -> evaluateRuleValue(sg, row);
            case "ISSUE" -> evaluateIssueCase(sg, ((Long) row.get("amountMinor")), String.valueOf(row.get("expected")), idx);
            case "AUTHORIZE" -> evaluateAuthCase(sg, row, idx);
            case "PDPC_BREACH" -> String.valueOf(row.get("expected")).equals(
                    assessPdpcBreach(
                            sg,
                            ((Long) row.get("affectedIndividuals")).intValue(),
                            ((Long) row.get("significantHarm")) > 0L));
            default -> false;
        };
    }

    private static boolean evaluateRuleValue(CountryPolicy sg, Map<String, Object> row) {
        String ruleId = String.valueOf(row.get("ruleId"));
        String field = String.valueOf(row.get("field"));
        Long expected = (Long) row.get("expectedLong");
        return sg.rules().stream()
                .filter(r -> ruleId.equals(r.id()))
                .findFirst()
                .map(r -> expected.equals(r.values().get(field)))
                .orElse(false);
    }

    private static boolean evaluateIssueCase(
            CountryPolicy sg, long amountMinor, String expected, int idx) {
        CardSpendGuardEngine engine = new CardSpendGuardEngine(sg, new DoubleEntryLedger(), Clock.systemUTC());
        try {
            engine.issueCard("eval-card-" + idx, "eval-fund-" + idx, amountMinor, EnumSet.allOf(SpendChannel.class));
            return "APPROVED".equals(expected);
        } catch (IllegalArgumentException rejected) {
            return "REJECTED".equals(expected);
        }
    }

    private static boolean evaluateAuthCase(CountryPolicy sg, Map<String, Object> row, int idx) {
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(sg, ledger, Clock.systemUTC());
        engine.issueCard("eval-auth-" + idx, "eval-afund-" + idx, sg.defaultStockCapMinor(), EnumSet.allOf(SpendChannel.class));
        AuthorizationDecision d = engine.authorize(new AuthorizationRequest(
                "eval-u-" + idx,
                "eval-auth-" + idx,
                "m-eval",
                (Long) row.get("amountMinor"),
                String.valueOf(row.get("currency")),
                SpendChannel.valueOf(String.valueOf(row.get("channel"))),
                String.valueOf(row.get("mcc")),
                sg.country()));
        return String.valueOf(row.get("expected")).equals(d.reasonCode()) && ledger.netSystemSum() == 0L;
    }

    public static Result runSuite(Path packsDir) {
        long startNs = System.nanoTime();
        CountryPolicy sg = CountryPolicy.load("SG", packsDir);
        DoubleEntryLedger ledger = new DoubleEntryLedger();
        CardSpendGuardEngine engine = new CardSpendGuardEngine(sg, ledger, Clock.systemUTC());

        for (int i = 0; i < 10; i++) {
            engine.issueCard("bench-card-" + i, "bench-fund-" + i, 450_000L, EnumSet.allOf(SpendChannel.class));
        }

        Random rng = new Random(1337L);
        AuthorizationRequest prev = null;
        int ops = 10_000;
        for (int i = 0; i < ops; i++) {
            if (prev != null && i % 5 == 0) {
                engine.authorize(prev);
            } else {
                int idx = rng.nextInt(10);
                String key = UUID.nameUUIDFromBytes(("b-" + i).getBytes()).toString();
                prev = new AuthorizationRequest(
                        key, "bench-card-" + idx, "m-" + idx, 500L + rng.nextInt(2_000), "SGD", SpendChannel.ECOM, "5411", "SG");
                engine.authorize(prev);
            }
        }

        int guardedPassed = verifyGuardedSuite(packsDir);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        return new Result(ops, elapsedMs, ledger.netSystemSum(), guardedPassed, 12);
    }

    private static int verifyGuardedSuite(Path packsDir) {
        CountryPolicy sg = CountryPolicy.load("SG", packsDir);
        DoubleEntryLedger l = new DoubleEntryLedger();
        CardSpendGuardEngine e = new CardSpendGuardEngine(sg, l, Clock.systemUTC());
        CardAccount c = e.issueCard("g-1", "gf-1", 500_000L, EnumSet.of(SpendChannel.ECOM, SpendChannel.POS_CHIP));
        int passed = 0;

        // 1. Happy auth
        AuthorizationDecision d1 = e.authorize(new AuthorizationRequest("k1", "g-1", "m1", 10_000L, "SGD", SpendChannel.ECOM, "5411", "SG"));
        if (d1.approved()) passed++;
        // 2. Exact replay idempotent
        AuthorizationDecision d2 = e.authorize(new AuthorizationRequest("k1", "g-1", "m1", 10_000L, "SGD", SpendChannel.ECOM, "5411", "SG"));
        if (d2.replayed() && d2.approved()) passed++;
        // 3. Reused key with altered payload rejected
        try {
            e.authorize(new AuthorizationRequest("k1", "g-1", "m1", 99_000L, "SGD", SpendChannel.ECOM, "5411", "SG"));
        } catch (IdempotencyConflictException expected) {
            passed++;
        }
        // 4. Capture within hold
        if (e.capture("cap-1", d1.postingId(), "settle-m1", 10_000L).amountMinor() == 10_000L) passed++;
        // 5. Capture replay idempotent
        if (e.capture("cap-1", d1.postingId(), "settle-m1", 10_000L).amountMinor() == 10_000L) passed++;
        // 6. Disabled channel
        if ("CHANNEL_DISABLED".equals(e.authorize(new AuthorizationRequest("k2", "g-1", "m1", 500L, "SGD", SpendChannel.ATM_WITHDRAWAL, "6011", "SG")).reasonCode())) passed++;
        // 7. Blocked MCC
        if ("MCC_BLOCKED".equals(e.authorize(new AuthorizationRequest("k3", "g-1", "m1", 500L, "SGD", SpendChannel.ECOM, "7995", "SG")).reasonCode())) passed++;
        // 8. Currency mismatch
        if ("CURRENCY_MISMATCH".equals(e.authorize(new AuthorizationRequest("k4", "g-1", "m1", 500L, "USD", SpendChannel.ECOM, "5411", "SG")).reasonCode())) passed++;
        // 9. Stock cap overage blocked at issue
        try {
            e.issueCard("g-over", "gf-over", 500_001L, EnumSet.allOf(SpendChannel.class));
        } catch (IllegalArgumentException expected) {
            passed++;
        }
        // 10. Frozen card rejected
        c.freeze();
        if ("CARD_NOT_ACTIVE".equals(e.authorize(new AuthorizationRequest("k5", "g-1", "m1", 500L, "SGD", SpendChannel.ECOM, "5411", "SG")).reasonCode())) passed++;
        c.unfreeze();
        // 11. Zero-sum invariant preserved
        if (l.netSystemSum() == 0L) passed++;
        // 12. Fallback pack resolution works
        if ("DEFAULT".equals(CountryPolicy.load("FR", packsDir).country())) passed++;

        return passed;
    }
}
