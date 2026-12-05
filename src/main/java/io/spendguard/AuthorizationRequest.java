package io.spendguard;

/** Immutable card spend authorization request in exact integer minor units. */
public record AuthorizationRequest(
        String idempotencyKey,
        String cardId,
        String merchantId,
        long amountMinor,
        String currency,
        SpendChannel channel,
        String mcc,
        String countryCode) {

    public AuthorizationRequest {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must be non-blank");
        }
        if (cardId == null || cardId.isBlank()) {
            throw new IllegalArgumentException("cardId must be non-blank");
        }
        if (merchantId == null || merchantId.isBlank()) {
            throw new IllegalArgumentException("merchantId must be non-blank");
        }
        if (amountMinor <= 0L) {
            throw new IllegalArgumentException("amountMinor must be strictly positive");
        }
        if (currency == null || currency.length() != 3) {
            throw new IllegalArgumentException("currency must be 3-letter ISO code");
        }
        if (channel == null) {
            throw new IllegalArgumentException("channel is required");
        }
        if (mcc == null || mcc.isBlank()) {
            throw new IllegalArgumentException("mcc is required");
        }
        if (countryCode == null || countryCode.isBlank()) {
            throw new IllegalArgumentException("countryCode is required");
        }
    }

    String canonicalPayload() {
        return String.join(
                "|",
                cardId,
                merchantId,
                Long.toString(amountMinor),
                currency,
                channel.name(),
                mcc,
                countryCode);
    }
}
