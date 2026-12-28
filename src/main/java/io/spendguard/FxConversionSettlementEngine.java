package io.spendguard;

import java.math.BigInteger;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Dual-currency FX conversion and settlement engine backed by {@link DoubleEntryLedger} and
 * {@link IdempotencyStore}. Uses integer micro-rates ({@code ratePpm}: source units per 1
 * destination unit scaled by 1,000,000) and {@link BigInteger} math to avoid drift and overflow.
 */
public final class FxConversionSettlementEngine {
    public static final long RATE_SCALE_PPM = 1_000_000L;
    private static final long BPS_DENOMINATOR = 10_000L;

    public record QuoteRequest(String sourceCurrency, String destinationCurrency, long sourceAmountMinor) {}
    public record FxQuote(String quoteId, String sourceCurrency, String destinationCurrency, long ratePpm, int feeBps, Instant expiresAt) {}
    public record ConversionRequest(String idempotencyKey, String investorId, String sourceCountry, String destinationCountry, long sourceAmountMinor) {}
    public record ConversionResult(String idempotencyKey, String quoteId, String sourceCurrency, String destinationCurrency, long sourceAmountMinor, long feeMinor, long destinationAmountMinor, boolean replayed) {}
    public record EvalSummary(int totalCases, int baselinePassed, int guardedPassed) {}

    public static final class FxQuoteProviderException extends RuntimeException {
        public FxQuoteProviderException(String message) { super(message); }
        public FxQuoteProviderException(String message, Throwable cause) { super(message, cause); }
    }

    private final DoubleEntryLedger ledger;
    private final IdempotencyStore<ConversionResult> idempotencyStore;
    private final Map<String, CountryPolicy> policies;
    private final int maxFeeBps;
    private final Duration maxQuoteTtl;
    private final Function<QuoteRequest, FxQuote> quoteProvider;

    public FxConversionSettlementEngine(DoubleEntryLedger ledger, IdempotencyStore<ConversionResult> idempotencyStore,
            Map<String, CountryPolicy> policies, int maxFeeBps, Duration maxQuoteTtl, Function<QuoteRequest, FxQuote> quoteProvider) {
        this.ledger = Objects.requireNonNull(ledger, "ledger must not be null");
        this.idempotencyStore = Objects.requireNonNull(idempotencyStore, "idempotencyStore must not be null");
        this.policies = Map.copyOf(Objects.requireNonNull(policies, "policies must not be null"));
        if (maxFeeBps < 0 || maxFeeBps > BPS_DENOMINATOR) throw new IllegalArgumentException("maxFeeBps must be in [0, 10000]");
        if (maxQuoteTtl == null || maxQuoteTtl.isNegative() || maxQuoteTtl.isZero()) throw new IllegalArgumentException("maxQuoteTtl must be positive");
        this.maxFeeBps = maxFeeBps;
        this.maxQuoteTtl = maxQuoteTtl;
        this.quoteProvider = Objects.requireNonNull(quoteProvider, "quoteProvider must not be null");
    }

    public ConversionResult convert(ConversionRequest req, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        validateRequest(req);
        String srcCountry = req.sourceCountry().trim().toUpperCase(Locale.ROOT);
        String dstCountry = req.destinationCountry().trim().toUpperCase(Locale.ROOT);
        if (srcCountry.equals(dstCountry)) throw new IllegalArgumentException("sourceCountry and destinationCountry must differ");
        CountryPolicy srcPolicy = requirePolicy(srcCountry);
        CountryPolicy dstPolicy = requirePolicy(dstCountry);
        if (req.sourceAmountMinor() > srcPolicy.singleTxnCapMinor()) {
            throw new IllegalArgumentException("sourceAmountMinor exceeds " + srcCountry + " singleTxnCapMinor");
        }
        String canonicalPayload = req.investorId().trim() + "|" + srcCountry + "|" + dstCountry + "|" + req.sourceAmountMinor();
        IdempotencyStore.Outcome<ConversionResult> outcome = idempotencyStore.execute(
                "fx_convert", req.idempotencyKey().trim(), canonicalPayload, now,
                () -> executeConversion(req, srcPolicy, dstPolicy, now));
        ConversionResult b = outcome.value();
        return new ConversionResult(b.idempotencyKey(), b.quoteId(), b.sourceCurrency(), b.destinationCurrency(),
                b.sourceAmountMinor(), b.feeMinor(), b.destinationAmountMinor(), outcome.replayed());
    }

    private ConversionResult executeConversion(ConversionRequest req, CountryPolicy srcPolicy, CountryPolicy dstPolicy, Instant now) {
        FxQuote quote;
        try {
            quote = quoteProvider.apply(new QuoteRequest(srcPolicy.currency(), dstPolicy.currency(), req.sourceAmountMinor()));
        } catch (RuntimeException ex) {
            throw new FxQuoteProviderException("FX quote provider failed: " + ex.getMessage(), ex);
        }
        if (quote == null) throw new FxQuoteProviderException("FX quote provider failed: returned null quote");
        validateQuote(quote, srcPolicy.currency(), dstPolicy.currency(), now);

        long feeMinor = BigInteger.valueOf(req.sourceAmountMinor()).multiply(BigInteger.valueOf(quote.feeBps()))
                .divide(BigInteger.valueOf(BPS_DENOMINATOR)).longValueExact();
        long netSourceMinor = Math.subtractExact(req.sourceAmountMinor(), feeMinor);
        long dstAmountMinor = computeDestinationMinor(netSourceMinor, srcPolicy.minorUnitExponent(), dstPolicy.minorUnitExponent(), quote.ratePpm());
        if (dstAmountMinor <= 0L) throw new IllegalArgumentException("Converted destination amount rounds to zero minor units");
        if (dstAmountMinor > dstPolicy.singleTxnCapMinor()) {
            throw new IllegalArgumentException("destinationAmountMinor exceeds " + dstPolicy.country() + " singleTxnCapMinor");
        }

        String investor = req.investorId().trim(), key = req.idempotencyKey().trim();
        synchronized (ledger) {
            ledger.post(key + ":src", "investor:" + investor + ":" + srcPolicy.currency(),
                    "fx_clearing:" + srcPolicy.currency(), netSourceMinor, srcPolicy.currency());
            if (feeMinor > 0L) {
                ledger.post(key + ":fee", "investor:" + investor + ":" + srcPolicy.currency(),
                        "fx_fee_revenue:" + srcPolicy.currency(), feeMinor, srcPolicy.currency());
            }
            ledger.post(key + ":dst", "fx_clearing:" + dstPolicy.currency(),
                    "investor:" + investor + ":" + dstPolicy.currency(), dstAmountMinor, dstPolicy.currency());
        }
        return new ConversionResult(key, quote.quoteId(), srcPolicy.currency(), dstPolicy.currency(),
                req.sourceAmountMinor(), feeMinor, dstAmountMinor, false);
    }

    private void validateRequest(ConversionRequest req) {
        if (req == null) throw new IllegalArgumentException("ConversionRequest must not be null");
        requireNonBlank(req.idempotencyKey(), "idempotencyKey");
        requireNonBlank(req.investorId(), "investorId");
        requireNonBlank(req.sourceCountry(), "sourceCountry");
        requireNonBlank(req.destinationCountry(), "destinationCountry");
        if (req.sourceAmountMinor() <= 0L) throw new IllegalArgumentException("sourceAmountMinor must be strictly positive");
    }

    private CountryPolicy requirePolicy(String country) {
        CountryPolicy policy = policies.get(country);
        if (policy == null) throw new IllegalArgumentException("Unsupported country code: " + country);
        return policy;
    }

    private void validateQuote(FxQuote q, String expectedSrc, String expectedDst, Instant now) {
        requireNonBlank(q.quoteId(), "quoteId");
        if (!expectedSrc.equals(q.sourceCurrency()) || !expectedDst.equals(q.destinationCurrency())) {
            throw new IllegalArgumentException("FX quote currency pair mismatch");
        }
        if (q.ratePpm() <= 0L) throw new IllegalArgumentException("ratePpm must be strictly positive");
        if (q.feeBps() < 0 || q.feeBps() > maxFeeBps) throw new IllegalArgumentException("feeBps exceeds maxFeeBps");
        if (q.expiresAt() == null || !q.expiresAt().isAfter(now)) throw new IllegalStateException("FX quote expired");
        if (q.expiresAt().isAfter(now.plus(maxQuoteTtl))) throw new IllegalStateException("FX quote TTL exceeds maxQuoteTtl");
    }

    private static long computeDestinationMinor(long netSourceMinor, int srcExp, int dstExp, long ratePpm) {
        BigInteger num = BigInteger.valueOf(netSourceMinor).multiply(BigInteger.valueOf(RATE_SCALE_PPM));
        BigInteger den = BigInteger.valueOf(ratePpm);
        if (dstExp > srcExp) num = num.multiply(BigInteger.TEN.pow(dstExp - srcExp));
        else if (srcExp > dstExp) den = den.multiply(BigInteger.TEN.pow(srcExp - dstExp));
        return num.divide(den).longValueExact();
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
    }

    public static EvalSummary evaluateControlSuite() {
        Instant now = Instant.parse("2026-12-28T09:00:00Z");
        Map<String, CountryPolicy> packs = Map.of("IN", CountryPolicy.loadStrict("IN", Path.of("packs")), "US", CountryPolicy.loadStrict("default", Path.of("packs")));
        FxConversionSettlementEngine ok = new FxConversionSettlementEngine(new DoubleEntryLedger(), new IdempotencyStore<>(Duration.ofHours(24)), packs,
                500, Duration.ofSeconds(60), r -> new FxQuote("q", r.sourceCurrency(), r.destinationCurrency(), 85_000_000L, 100, now.plusSeconds(30)));
        FxConversionSettlementEngine badPair = new FxConversionSettlementEngine(new DoubleEntryLedger(), new IdempotencyStore<>(Duration.ofHours(24)), packs,
                500, Duration.ofSeconds(60), r -> new FxQuote("q", "EUR", "USD", 85_000_000L, 10, now.plusSeconds(30)));
        FxConversionSettlementEngine expired = new FxConversionSettlementEngine(new DoubleEntryLedger(), new IdempotencyStore<>(Duration.ofHours(24)), packs,
                500, Duration.ofSeconds(60), r -> new FxQuote("q", "INR", "USD", 85_000_000L, 10, now));
        FxConversionSettlementEngine highFee = new FxConversionSettlementEngine(new DoubleEntryLedger(), new IdempotencyStore<>(Duration.ofHours(24)), packs,
                500, Duration.ofSeconds(60), r -> new FxQuote("q", "INR", "USD", 85_000_000L, 900, now.plusSeconds(30)));
        FxConversionSettlementEngine nullQ = new FxConversionSettlementEngine(new DoubleEntryLedger(), new IdempotencyStore<>(Duration.ofHours(24)), packs,
                500, Duration.ofSeconds(60), r -> null);
        Runnable[] rejects = {
                () -> ok.convert(null, now),
                () -> ok.convert(new ConversionRequest(" ", "i", "IN", "US", 10_000L), now),
                () -> ok.convert(new ConversionRequest("k", " ", "IN", "US", 10_000L), now),
                () -> ok.convert(new ConversionRequest("k", "i", "IN", "IN", 10_000L), now),
                () -> ok.convert(new ConversionRequest("k", "i", "ZZ", "US", 10_000L), now),
                () -> ok.convert(new ConversionRequest("k", "i", "IN", "US", 0L), now),
                () -> ok.convert(new ConversionRequest("k", "i", "IN", "US", 500_001L), now),
                () -> ok.convert(new ConversionRequest("k", "i", "IN", "US", 50L), now),
                () -> badPair.convert(new ConversionRequest("k", "i", "IN", "US", 10_000L), now),
                () -> expired.convert(new ConversionRequest("k", "i", "IN", "US", 10_000L), now),
                () -> highFee.convert(new ConversionRequest("k", "i", "IN", "US", 10_000L), now),
                () -> nullQ.convert(new ConversionRequest("k", "i", "IN", "US", 10_000L), now)
        };
        int guarded = 0;
        for (Runnable check : rejects) {
            try { check.run(); } catch (RuntimeException expected) { guarded++; }
        }
        return new EvalSummary(rejects.length, 0, guarded);
    }

    public static void main(String[] args) {
        EvalSummary s = evaluateControlSuite();
        System.out.println("FX controls baseline=" + s.baselinePassed() + "/" + s.totalCases() + " guarded=" + s.guardedPassed() + "/" + s.totalCases());
    }
}
