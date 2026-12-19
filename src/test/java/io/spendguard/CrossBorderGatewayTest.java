package io.spendguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.spendguard.CrossBorderGatewayOrchestrator.CircuitState;
import io.spendguard.CrossBorderGatewayOrchestrator.GatewayRequest;
import io.spendguard.CrossBorderGatewayOrchestrator.GatewayResult;
import io.spendguard.CrossBorderGatewayOrchestrator.GatewayState;
import io.spendguard.CrossBorderGatewayOrchestrator.TransportStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class CrossBorderGatewayTest {
    private static final String SECRET = "gateway-hmac-key-2026";
    private static final Instant NOW = Instant.parse("2026-12-19T06:00:00Z");

    private static GatewayRequest signedReq(
            String key, String corridor, long amountMinor, String currency, Instant ts) {
        String sig = CrossBorderGatewayOrchestrator.signPayload(
                SECRET, key, corridor, "src-sgd-01", "dst-usd-09", amountMinor, currency, ts.getEpochSecond());
        return new GatewayRequest(
                key, corridor, "src-sgd-01", "dst-usd-09", amountMinor, currency, ts.getEpochSecond(), sig);
    }

    @Test
    void normalCrossBorderSettlementAndIdempotentReplay() {
        CrossBorderGatewayOrchestrator gw = new CrossBorderGatewayOrchestrator(
                SECRET, Duration.ofMinutes(10), 60, 2, Duration.ofSeconds(30));
        GatewayRequest req = signedReq("idem-100", "SG-US", 25_000L, "SGD", NOW);

        GatewayResult first = gw.dispatch(req, NOW, r -> TransportStatus.settled("bank-ref-1"));
        assertEquals(GatewayState.SETTLED, first.state());
        assertFalse(first.replayed());
        assertEquals(1, gw.ledger().postings().size());
        assertEquals(0L, gw.ledger().netSystemSum());

        GatewayResult replay = gw.dispatch(req, NOW.plusSeconds(5), r -> TransportStatus.settled("bank-ref-2"));
        assertTrue(replay.replayed());
        assertEquals("bank-ref-1", replay.bankRef());
        assertEquals(1, gw.ledger().postings().size());
    }

    @Test
    void emptyAndNullInputsRejected() {
        CrossBorderGatewayOrchestrator gw = new CrossBorderGatewayOrchestrator(
                SECRET, Duration.ofMinutes(5), 60, 2, Duration.ofSeconds(30));
        assertThrows(IllegalArgumentException.class, () ->
                gw.dispatch(new GatewayRequest("  ", "SG-US", "a", "b", 100L, "SGD", NOW.getEpochSecond(), "sig"),
                        NOW, r -> TransportStatus.settled("ref")));
        assertThrows(IllegalArgumentException.class, () ->
                gw.dispatch(null, NOW, r -> TransportStatus.settled("ref")));
    }

    @Test
    void malformedSignatureTamperingAndCurrencyRejected() {
        CrossBorderGatewayOrchestrator gw = new CrossBorderGatewayOrchestrator(
                SECRET, Duration.ofMinutes(5), 60, 2, Duration.ofSeconds(30));
        GatewayRequest badSig = new GatewayRequest(
                "idem-bad", "SG-US", "src", "dst", 1000L, "SGD", NOW.getEpochSecond(), "00deadbeef");
        GatewayResult denied = gw.dispatch(badSig, NOW, r -> TransportStatus.settled("ref"));
        assertEquals(GatewayState.REJECTED_SECURITY, denied.state());
        assertEquals(0, gw.ledger().postings().size());

        GatewayRequest ok = signedReq("idem-tamper", "SG-US", 10_000L, "SGD", NOW);
        gw.dispatch(ok, NOW, r -> TransportStatus.settled("ref-ok"));
        GatewayRequest tamperedAmount = signedReq("idem-tamper", "SG-US", 99_999L, "SGD", NOW);
        assertThrows(IdempotencyConflictException.class, () ->
                gw.dispatch(tamperedAmount, NOW.plusSeconds(2), r -> TransportStatus.settled("ref-2")));
    }

    @Test
    void boundaryValuesTimestampSkewAndAmountChecked() {
        CrossBorderGatewayOrchestrator gw = new CrossBorderGatewayOrchestrator(
                SECRET, Duration.ofMinutes(5), 60, 2, Duration.ofSeconds(30));
        GatewayRequest edgeOk = signedReq("idem-edge", "SG-EU", 1L, "SGD", NOW.minusSeconds(60));
        assertEquals(GatewayState.SETTLED, gw.dispatch(edgeOk, NOW, r -> TransportStatus.settled("ok")).state());

        GatewayRequest stale = signedReq("idem-stale", "SG-EU", 1L, "SGD", NOW.minusSeconds(61));
        assertEquals(GatewayState.REJECTED_SECURITY,
                gw.dispatch(stale, NOW, r -> TransportStatus.settled("no")).state());

        assertThrows(IllegalArgumentException.class, () ->
                gw.dispatch(signedReq("idem-zero", "SG-EU", 0L, "SGD", NOW), NOW, r -> TransportStatus.settled("no")));
    }

    @Test
    void bankCircuitBreakerOpensOnFailuresAndRecoversHalfOpen() {
        CrossBorderGatewayOrchestrator gw = new CrossBorderGatewayOrchestrator(
                SECRET, Duration.ofMinutes(5), 60, 2, Duration.ofSeconds(30));
        GatewayRequest r1 = signedReq("cb-1", "SG-JP", 500L, "SGD", NOW);
        GatewayRequest r2 = signedReq("cb-2", "SG-JP", 500L, "SGD", NOW.plusSeconds(1));
        GatewayRequest r3 = signedReq("cb-3", "SG-JP", 500L, "SGD", NOW.plusSeconds(2));

        assertEquals(GatewayState.DOWNSTREAM_FAILED,
                gw.dispatch(r1, NOW, r -> TransportStatus.failed("timeout")).state());
        assertEquals(GatewayState.DOWNSTREAM_FAILED,
                gw.dispatch(r2, NOW.plusSeconds(1), r -> TransportStatus.failed("504")).state());
        assertEquals(CircuitState.OPEN, gw.circuitState("SG-JP", NOW.plusSeconds(1)));

        GatewayResult blocked = gw.dispatch(r3, NOW.plusSeconds(2), r -> TransportStatus.settled("never-called"));
        assertEquals(GatewayState.CIRCUIT_OPEN, blocked.state());

        GatewayRequest r4 = signedReq("cb-4", "SG-JP", 500L, "SGD", NOW.plusSeconds(32));
        GatewayResult recovered = gw.dispatch(r4, NOW.plusSeconds(32), r -> TransportStatus.settled("ok-after"));
        assertEquals(GatewayState.SETTLED, recovered.state());
        assertEquals(CircuitState.CLOSED, gw.circuitState("SG-JP", NOW.plusSeconds(32)));
        assertEquals(0L, gw.ledger().netSystemSum());
    }

    @Test
    void propertyZeroSumInvariantAndBenchmark12Cases() {
        CrossBorderGatewayOrchestrator gw = new CrossBorderGatewayOrchestrator(
                SECRET, Duration.ofMinutes(10), 120, 3, Duration.ofSeconds(20));
        for (int i = 0; i < 50; i++) {
            final int idx = i;
            GatewayRequest req = signedReq("fuzz-" + idx, "SG-UK", 100L + idx, "SGD", NOW);
            gw.dispatch(req, NOW, r -> TransportStatus.settled("ref-" + idx));
            gw.dispatch(req, NOW.plusSeconds(1), r -> TransportStatus.settled("dup-" + idx));
        }
        assertEquals(50, gw.ledger().postings().size());
        assertEquals(0L, gw.ledger().netSystemSum());

        List<CrossBorderGatewayOrchestrator.EvalOutcome> eval = gw.runFixed12Eval(SECRET, NOW);
        long naiveOk = eval.stream().filter(CrossBorderGatewayOrchestrator.EvalOutcome::naiveMatched).count();
        long gatedOk = eval.stream().filter(CrossBorderGatewayOrchestrator.EvalOutcome::gatedMatched).count();
        assertEquals(12, eval.size());
        assertEquals(4L, naiveOk);
        assertEquals(12L, gatedOk);
    }
}
