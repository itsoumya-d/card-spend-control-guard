package io.spendguard;

/** Thrown when an idempotency key is reused with a different canonical request payload hash. */
public final class IdempotencyConflictException extends RuntimeException {
    private final String idempotencyKey;
    private final String expectedSha256;
    private final String actualSha256;

    public IdempotencyConflictException(
            String idempotencyKey, String expectedSha256, String actualSha256) {
        super("Idempotency key '" + idempotencyKey + "' reused with mismatched payload hash");
        this.idempotencyKey = idempotencyKey;
        this.expectedSha256 = expectedSha256;
        this.actualSha256 = actualSha256;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }

    public String expectedSha256() {
        return expectedSha256;
    }

    public String actualSha256() {
        return actualSha256;
    }
}
