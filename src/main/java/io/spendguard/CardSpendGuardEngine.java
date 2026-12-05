package io.spendguard;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Core card spend-control and settlement engine enforcing declarative country policy limits,
 * strict payload-bound idempotency, and double-entry minor-unit accounting.
 */
public final class CardSpendGuardEngine {
    private static final String TREASURY_RESERVE = "system:treasury-funding-reserve";
    private static final String TOPIC = "card.spend.decisions";

    private final CountryPolicy policy;
    private final DoubleEntryLedger ledger;
    private final Clock clock;
    private final IdempotencyStore<AuthorizationDecision> authIdempotency;
    private final IdempotencyStore<DoubleEntryLedger.Posting> captureIdempotency;
    private final Map<String, CardAccount> cards = new ConcurrentHashMap<>();
    private final Map<String, DoubleEntryLedger.Posting> pendingHolds = new ConcurrentHashMap<>();

    public CardSpendGuardEngine(CountryPolicy policy, DoubleEntryLedger ledger, Clock clock) {
        this.policy = policy;
        this.ledger = ledger;
        this.clock = clock;
        Duration retention = Duration.ofHours(policy.idempotencyRetentionHours());
        this.authIdempotency = new IdempotencyStore<>(retention);
        this.captureIdempotency = new IdempotencyStore<>(retention);
    }

    public synchronized CardAccount issueCard(
            String cardId, String fundingAccountId, long initialBalanceMinor, Set<SpendChannel> channels) {
        if (cardId == null || cardId.isBlank() || fundingAccountId == null || fundingAccountId.isBlank()) {
            throw new IllegalArgumentException("cardId and fundingAccountId must be non-blank");
        }
        if (initialBalanceMinor < 0L || initialBalanceMinor > policy.defaultStockCapMinor()) {
            throw new IllegalArgumentException(
                    "Initial funding exceeds jurisdiction stock cap of " + policy.defaultStockCapMinor());
        }
        if (cards.containsKey(cardId)) {
            throw new IllegalArgumentException("Duplicate cardId: " + cardId);
        }
        if (initialBalanceMinor > 0L) {
            ledger.post(
                    "fund:" + cardId,
                    TREASURY_RESERVE,
                    fundingAccountId,
                    initialBalanceMinor,
                    policy.currency());
        }
        CardAccount account = new CardAccount(cardId, fundingAccountId, channels);
        cards.put(cardId, account);
        return account;
    }

    public synchronized AuthorizationDecision authorize(AuthorizationRequest req) {
        Instant now = clock.instant();
        String digest = IdempotencyStore.sha256Hex(req.canonicalPayload());
        IdempotencyStore.Outcome<AuthorizationDecision> outcome = authIdempotency.execute(
                "authorize",
                req.idempotencyKey(),
                req.canonicalPayload(),
                now,
                () -> evaluateAndPostAuthorization(req, digest));

        AuthorizationDecision dec = outcome.value();
        if (outcome.replayed()) {
            return new AuthorizationDecision(
                    dec.approved(), true, dec.reasonCode(), dec.postingId(), dec.event());
        }
        return dec;
    }

    public synchronized DoubleEntryLedger.Posting capture(
            String idempotencyKey, String authPostingId, String merchantSettlementAccount, long captureMinor) {
        if (authPostingId == null || authPostingId.isBlank()) {
            throw new IllegalArgumentException("authPostingId is required");
        }
        DoubleEntryLedger.Posting hold = pendingHolds.get(authPostingId);
        if (hold == null) {
            throw new IllegalArgumentException("Unknown authorization hold: " + authPostingId);
        }
        if (captureMinor <= 0L || captureMinor > hold.amountMinor()) {
            throw new IllegalArgumentException("Capture amount outside authorized hold bounds");
        }
        String canonical = authPostingId + "|" + merchantSettlementAccount + "|" + captureMinor;
        return captureIdempotency
                .execute(
                        "capture",
                        idempotencyKey,
                        canonical,
                        clock.instant(),
                        () -> ledger.post(
                                "cap:" + idempotencyKey,
                                hold.creditAccount(),
                                merchantSettlementAccount,
                                captureMinor,
                                hold.currency()))
                .value();
    }

    public int purgeExpiredIdempotency() {
        Instant now = clock.instant();
        return authIdempotency.purgeExpired(now) + captureIdempotency.purgeExpired(now);
    }

    private AuthorizationDecision evaluateAndPostAuthorization(
            AuthorizationRequest req, String digest) {
        CardAccount card = cards.get(req.cardId());
        if (card == null) {
            return reject(req, digest, "CARD_UNKNOWN");
        }
        if (!policy.currency().equals(req.currency())) {
            return reject(req, digest, "CURRENCY_MISMATCH");
        }
        if (card.status() != CardStatus.ACTIVE) {
            return reject(req, digest, "CARD_NOT_ACTIVE");
        }
        if (!policy.allowedChannels().contains(req.channel()) || !card.isChannelEnabled(req.channel())) {
            return reject(req, digest, "CHANNEL_DISABLED");
        }
        if (policy.blockedMccs().contains(req.mcc())) {
            return reject(req, digest, "MCC_BLOCKED");
        }
        if (req.amountMinor() > policy.singleTxnCapMinor()) {
            return reject(req, digest, "SINGLE_TXN_CAP_EXCEEDED");
        }
        if (Math.addExact(card.cumulativeOutflowMinor(), req.amountMinor()) > policy.annualFlowCapMinor()) {
            return reject(req, digest, "ANNUAL_FLOW_CAP_EXCEEDED");
        }
        long available = ledger.balanceOf(card.fundingAccountId());
        if (available < req.amountMinor()) {
            return reject(req, digest, "INSUFFICIENT_FUNDS");
        }

        String postingId = "auth:" + req.idempotencyKey();
        DoubleEntryLedger.Posting hold = ledger.post(
                postingId,
                card.fundingAccountId(),
                "pending:" + card.cardId(),
                req.amountMinor(),
                req.currency());
        pendingHolds.put(postingId, hold);
        card.recordOutflow(req.amountMinor());

        CardSpendEvent event = new CardSpendEvent(
                TOPIC, card.cardId(), req.idempotencyKey(), digest, req.currency(), req.amountMinor(), true, "APPROVED");
        return new AuthorizationDecision(true, false, "APPROVED", postingId, event);
    }

    private AuthorizationDecision reject(AuthorizationRequest req, String digest, String reasonCode) {
        CardSpendEvent event = new CardSpendEvent(
                TOPIC, req.cardId(), req.idempotencyKey(), digest, req.currency(), req.amountMinor(), false, reasonCode);
        return new AuthorizationDecision(false, false, reasonCode, null, event);
    }
}
