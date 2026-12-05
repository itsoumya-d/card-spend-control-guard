package io.spendguard;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Thread-safe idempotency registry storing SHA-256 canonical payload digests and cached outcomes.
 * Detects key reuse with altered parameters and supports bounded TTL eviction.
 */
public final class IdempotencyStore<T> {
    public record Outcome<T>(T value, boolean replayed, String payloadSha256) {}

    private record Entry<T>(String payloadSha256, T result, Instant expiresAt) {}

    private final ConcurrentHashMap<String, Entry<T>> entries = new ConcurrentHashMap<>();
    private final Duration retention;

    public IdempotencyStore(Duration retention) {
        if (retention == null || retention.isNegative() || retention.isZero()) {
            throw new IllegalArgumentException("Idempotency retention duration must be positive");
        }
        this.retention = retention;
    }

    public Outcome<T> execute(
            String operation, String key, String canonicalPayload, Instant now, Supplier<T> action) {
        if (operation == null || operation.isBlank() || key == null || key.isBlank()) {
            throw new IllegalArgumentException("Operation and idempotency key must be non-blank");
        }
        String compositeKey = operation + ":" + key;
        String digest = sha256Hex(canonicalPayload);

        Entry<T> existing = entries.get(compositeKey);
        if (existing != null) {
            if (!existing.expiresAt().isAfter(now)) {
                entries.remove(compositeKey, existing);
            } else if (!existing.payloadSha256().equals(digest)) {
                throw new IdempotencyConflictException(key, existing.payloadSha256(), digest);
            } else {
                return new Outcome<>(existing.result(), true, digest);
            }
        }

        T computed = action.get();
        Entry<T> created = new Entry<>(digest, computed, now.plus(retention));
        Entry<T> raced = entries.putIfAbsent(compositeKey, created);
        if (raced != null && raced.expiresAt().isAfter(now)) {
            if (!raced.payloadSha256().equals(digest)) {
                throw new IdempotencyConflictException(key, raced.payloadSha256(), digest);
            }
            return new Outcome<>(raced.result(), true, digest);
        }
        return new Outcome<>(computed, false, digest);
    }

    public int purgeExpired(Instant now) {
        int removed = 0;
        Iterator<Map.Entry<String, Entry<T>>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            if (!it.next().getValue().expiresAt().isAfter(now)) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
