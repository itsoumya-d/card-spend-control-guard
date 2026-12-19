package io.spendguard;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Cross-border bank gateway orchestrator enforcing constant-time HMAC handshakes,
 * corridor circuit breaking, SHA-256 payload-bound idempotency, and double-entry accounting.
 */
public final class CrossBorderGatewayOrchestrator {
    public enum GatewayState { INITIATED, SETTLED, REJECTED_SECURITY, CIRCUIT_OPEN, DOWNSTREAM_FAILED }

    public enum CircuitState { CLOSED, OPEN, HALF_OPEN }

    public record GatewayRequest(
            String idempotencyKey,
            String corridor,
            String sourceAccount,
            String destAccount,
            long amountMinor,
            String currency,
            long timestampEpochSec,
            String hmacHex) {}

    public record TransportStatus(boolean success, String bankRef, String reason) {
        public static TransportStatus settled(String bankRef) {
            return new TransportStatus(true, bankRef, "ok");
        }

        public static TransportStatus failed(String reason) {
            return new TransportStatus(false, "", reason == null ? "transport_error" : reason);
        }
    }

    public record GatewayResult(
            GatewayState state, boolean replayed, String bankRef, String message) {}

    public record EvalOutcome(String label, boolean naiveMatched, boolean gatedMatched) {}

    private static final class CorridorBreaker {
        int consecutiveFailures;
        Instant openedAt;
        boolean halfOpenProbeUsed;
    }

    private final byte[] hmacSecret;
    private final long maxSkewSeconds;
    private final int failureThreshold;
    private final Duration cooldown;
    private final IdempotencyStore<GatewayResult> idempotency;
    private final DoubleEntryLedger ledger = new DoubleEntryLedger();
    private final Map<String, CorridorBreaker> breakers = new ConcurrentHashMap<>();

    public CrossBorderGatewayOrchestrator(
            String hmacSecret,
            Duration idempotencyRetention,
            long maxSkewSeconds,
            int failureThreshold,
            Duration cooldown) {
        if (hmacSecret == null || hmacSecret.isBlank()) {
            throw new IllegalArgumentException("hmacSecret cannot be blank");
        }
        if (maxSkewSeconds < 0 || failureThreshold < 1 || cooldown == null || cooldown.isNegative()) {
            throw new IllegalArgumentException("Invalid circuit breaker or clock skew configuration");
        }
        this.hmacSecret = hmacSecret.getBytes(StandardCharsets.UTF_8);
        this.idempotency = new IdempotencyStore<>(idempotencyRetention);
        this.maxSkewSeconds = maxSkewSeconds;
        this.failureThreshold = failureThreshold;
        this.cooldown = cooldown;
    }

    public DoubleEntryLedger ledger() {
        return ledger;
    }

    public static String signPayload(
            String secret,
            String key,
            String corridor,
            String source,
            String dest,
            long amountMinor,
            String currency,
            long tsEpochSec) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("secret cannot be blank");
        }
        String canonical = key + "|" + corridor + "|" + source + "|" + dest + "|"
                + amountMinor + "|" + currency + "|" + tsEpochSec;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }

    public CircuitState circuitState(String corridor, Instant now) {
        CorridorBreaker cb = breakers.get(corridor);
        if (cb == null || cb.openedAt == null) {
            return CircuitState.CLOSED;
        }
        return now.isBefore(cb.openedAt.plus(cooldown)) ? CircuitState.OPEN : CircuitState.HALF_OPEN;
    }

    public GatewayResult dispatch(
            GatewayRequest req, Instant now, Function<GatewayRequest, TransportStatus> bankCall) {
        validateRequest(req, now, bankCall);
        String canonical = req.corridor() + "|" + req.sourceAccount() + "|" + req.destAccount()
                + "|" + req.amountMinor() + "|" + req.currency();

        IdempotencyStore.Outcome<GatewayResult> out = idempotency.execute(
                "crossborder", req.idempotencyKey(), canonical, now,
                () -> executeChecked(req, now, bankCall));
        GatewayResult val = out.value();
        return out.replayed()
                ? new GatewayResult(val.state(), true, val.bankRef(), val.message())
                : val;
    }

    private void validateRequest(
            GatewayRequest req, Instant now, Function<GatewayRequest, TransportStatus> bankCall) {
        if (req == null || now == null || bankCall == null) {
            throw new IllegalArgumentException("req, now, and bankCall must be non-null");
        }
        if (isBlank(req.idempotencyKey()) || isBlank(req.corridor())
                || isBlank(req.sourceAccount()) || isBlank(req.destAccount()) || isBlank(req.hmacHex())) {
            throw new IllegalArgumentException("Request fields and hmacHex must be non-blank");
        }
        if (req.amountMinor() <= 0L) {
            throw new IllegalArgumentException("amountMinor must be strictly positive");
        }
        if (req.currency() == null || req.currency().length() != 3) {
            throw new IllegalArgumentException("currency must be a 3-letter ISO code");
        }
    }

    private GatewayResult executeChecked(
            GatewayRequest req, Instant now, Function<GatewayRequest, TransportStatus> bankCall) {
        long skew = Math.abs(now.getEpochSecond() - req.timestampEpochSec());
        if (skew > maxSkewSeconds || !verifyHmac(req)) {
            return new GatewayResult(GatewayState.REJECTED_SECURITY, false, "", "handshake_rejected");
        }

        CorridorBreaker cb = breakers.computeIfAbsent(req.corridor(), k -> new CorridorBreaker());
        CircuitState state = circuitState(req.corridor(), now);
        if (state == CircuitState.OPEN || (state == CircuitState.HALF_OPEN && cb.halfOpenProbeUsed)) {
            return new GatewayResult(GatewayState.CIRCUIT_OPEN, false, "", "corridor_circuit_open");
        }
        if (state == CircuitState.HALF_OPEN) {
            cb.halfOpenProbeUsed = true;
        }

        TransportStatus status;
        try {
            status = bankCall.apply(req);
        } catch (RuntimeException ex) {
            status = TransportStatus.failed(ex.getMessage());
        }
        if (status == null || !status.success()) {
            cb.consecutiveFailures += 1;
            if (cb.consecutiveFailures >= failureThreshold) {
                cb.openedAt = now;
                cb.halfOpenProbeUsed = false;
            }
            return new GatewayResult(GatewayState.DOWNSTREAM_FAILED, false, "",
                    status == null ? "null_transport_response" : status.reason());
        }

        cb.consecutiveFailures = 0;
        cb.openedAt = null;
        cb.halfOpenProbeUsed = false;
        ledger.post(req.idempotencyKey(), req.sourceAccount(), req.destAccount(),
                req.amountMinor(), req.currency());
        return new GatewayResult(GatewayState.SETTLED, false, status.bankRef(), "settled");
    }

    private boolean verifyHmac(GatewayRequest req) {
        String expected = signPayload(
                new String(hmacSecret, StandardCharsets.UTF_8), req.idempotencyKey(), req.corridor(),
                req.sourceAccount(), req.destAccount(), req.amountMinor(), req.currency(),
                req.timestampEpochSec());
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), req.hmacHex().getBytes(StandardCharsets.UTF_8));
    }

    public List<EvalOutcome> runFixed12Eval(String secret, Instant ts) {
        List<EvalOutcome> outcomes = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String key = "eval-ok-" + i;
            String sig = signPayload(secret, key, "SG-US", "a", "b", 100L + i, "SGD", ts.getEpochSecond());
            GatewayResult res = dispatch(
                    new GatewayRequest(key, "SG-US", "a", "b", 100L + i, "SGD", ts.getEpochSecond(), sig),
                    ts, r -> TransportStatus.settled("ok-" + key));
            outcomes.add(new EvalOutcome(key, true, res.state() == GatewayState.SETTLED));
        }
        for (int i = 0; i < 8; i++) {
            String key = "eval-bad-" + i;
            boolean badSig = i < 4;
            long skew = badSig ? 0L : maxSkewSeconds + 10L;
            String sig = badSig ? "deadbeef"
                    : signPayload(secret, key, "SG-US", "a", "b", 200L, "SGD", ts.minusSeconds(skew).getEpochSecond());
            GatewayResult res = dispatch(
                    new GatewayRequest(key, "SG-US", "a", "b", 200L, "SGD",
                            ts.minusSeconds(skew).getEpochSecond(), sig),
                    ts, r -> TransportStatus.settled("should-reject"));
            outcomes.add(new EvalOutcome(key, false, res.state() == GatewayState.REJECTED_SECURITY));
        }
        return outcomes;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
