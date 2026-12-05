package io.spendguard;

import java.nio.file.Path;
import java.time.Clock;
import java.util.EnumSet;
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

    public static void main(String[] args) {
        Path packs = args.length > 0 ? Path.of(args[0]) : Path.of("packs");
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
