package io.spendguard;

/** Authorization decision returned to caller alongside idempotency replay flag and event payload. */
public record AuthorizationDecision(
        boolean approved,
        boolean replayed,
        String reasonCode,
        String postingId,
        CardSpendEvent event) {}
