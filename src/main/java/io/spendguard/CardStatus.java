package io.spendguard;

/** Lifecycle state of an issued payment card. */
public enum CardStatus {
    ACTIVE,
    FROZEN,
    BLOCKED
}
