package io.spendguard;

/** Card spending channels matching physical POS, ATM, wallet, and online rails. */
public enum SpendChannel {
    ECOM,
    POS_CHIP,
    POS_CONTACTLESS,
    POS_MAGSTRIPE,
    ATM_WITHDRAWAL,
    MOBILE_WALLETS
}
