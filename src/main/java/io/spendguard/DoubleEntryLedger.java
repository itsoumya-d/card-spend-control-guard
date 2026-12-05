package io.spendguard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable double-entry minor-unit ledger guaranteeing SUM(all account balances) == 0.
 * All monetary amounts are strictly integer minor units (e.g., SGD cents).
 */
public final class DoubleEntryLedger {
    public record Posting(
            String postingId,
            String debitAccount,
            String creditAccount,
            long amountMinor,
            String currency) {}

    private final Map<String, Long> balances = new LinkedHashMap<>();
    private final List<Posting> postings = new ArrayList<>();

    public synchronized Posting post(
            String postingId,
            String debitAccount,
            String creditAccount,
            long amountMinor,
            String currency) {
        if (postingId == null || postingId.isBlank()) {
            throw new IllegalArgumentException("postingId cannot be blank");
        }
        if (debitAccount == null || debitAccount.isBlank()
                || creditAccount == null || creditAccount.isBlank()) {
            throw new IllegalArgumentException("Account identifiers must be non-blank");
        }
        if (debitAccount.equals(creditAccount)) {
            throw new IllegalArgumentException("Debit and credit accounts must differ");
        }
        if (amountMinor <= 0L) {
            throw new IllegalArgumentException("amountMinor must be strictly positive");
        }
        if (currency == null || currency.length() != 3) {
            throw new IllegalArgumentException("Currency must be a 3-letter ISO code");
        }

        long debitNext = Math.addExact(balances.getOrDefault(debitAccount, 0L), -amountMinor);
        long creditNext = Math.addExact(balances.getOrDefault(creditAccount, 0L), amountMinor);
        balances.put(debitAccount, debitNext);
        balances.put(creditAccount, creditNext);

        Posting entry = new Posting(postingId, debitAccount, creditAccount, amountMinor, currency);
        postings.add(entry);
        return entry;
    }

    public synchronized long balanceOf(String accountId) {
        return balances.getOrDefault(accountId, 0L);
    }

    public synchronized long netSystemSum() {
        long sum = 0L;
        for (long val : balances.values()) {
            sum = Math.addExact(sum, val);
        }
        return sum;
    }

    public synchronized List<Posting> postings() {
        return Collections.unmodifiableList(new ArrayList<>(postings));
    }
}
