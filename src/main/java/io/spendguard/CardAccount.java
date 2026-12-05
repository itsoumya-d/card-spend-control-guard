package io.spendguard;

import java.util.EnumSet;
import java.util.Set;

/** Issued payment card state including funding account, channel permissions, and cumulative flow. */
public final class CardAccount {
    private final String cardId;
    private final String fundingAccountId;
    private final EnumSet<SpendChannel> enabledChannels;
    private CardStatus status;
    private long cumulativeOutflowMinor;

    CardAccount(String cardId, String fundingAccountId, Set<SpendChannel> enabledChannels) {
        this.cardId = cardId;
        this.fundingAccountId = fundingAccountId;
        this.enabledChannels = enabledChannels.isEmpty()
                ? EnumSet.noneOf(SpendChannel.class)
                : EnumSet.copyOf(enabledChannels);
        this.status = CardStatus.ACTIVE;
    }

    public String cardId() {
        return cardId;
    }

    public String fundingAccountId() {
        return fundingAccountId;
    }

    public CardStatus status() {
        return status;
    }

    public boolean isChannelEnabled(SpendChannel channel) {
        return enabledChannels.contains(channel);
    }

    public long cumulativeOutflowMinor() {
        return cumulativeOutflowMinor;
    }

    public void freeze() {
        this.status = CardStatus.FROZEN;
    }

    public void unfreeze() {
        if (this.status == CardStatus.BLOCKED) {
            throw new IllegalStateException("Blocked cards cannot be unfrozen");
        }
        this.status = CardStatus.ACTIVE;
    }

    public void block() {
        this.status = CardStatus.BLOCKED;
    }

    void recordOutflow(long amountMinor) {
        this.cumulativeOutflowMinor = Math.addExact(this.cumulativeOutflowMinor, amountMinor);
    }
}
