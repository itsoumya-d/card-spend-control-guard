package io.spendguard;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Function;

/** Per-product, per-market API guard with strict CountryPolicy caps, scopes, rate windows, daily caps, idempotency, and double-entry postings. */
public final class ProductMarketApiGuard {
    public enum DecisionCode {
        ALLOWED, REJECTED_UNKNOWN_PRODUCT_MARKET, REJECTED_MARKET_DISABLED, REJECTED_MISSING_SCOPE,
        REJECTED_CURRENCY_MISMATCH, REJECTED_BELOW_MIN_AMOUNT, REJECTED_OVER_TXN_CAP,
        REJECTED_DAILY_VOLUME_CAP, REJECTED_RATE_LIMITED, REJECTED_COMPLIANCE
    }

    public record ProductMarketConfig(String productLine, CountryPolicy policy, boolean enabled,
            int maxRequestsPerWindow, long windowSeconds, long minAmountMinor, long maxDailyVolumeMinor,
            Set<String> allowedScopes, String clearingAccount) {
        public ProductMarketConfig {
            if (isBlank(productLine) || policy == null || isBlank(clearingAccount)) {
                throw new IllegalArgumentException("productLine, policy, and clearingAccount are required");
            }
            if (maxRequestsPerWindow <= 0 || windowSeconds <= 0L || minAmountMinor <= 0L
                    || maxDailyVolumeMinor < minAmountMinor || allowedScopes == null || allowedScopes.isEmpty()) {
                throw new IllegalArgumentException("Invalid limits or empty allowedScopes for " + productLine);
            }
            productLine = productLine.trim().toLowerCase(Locale.ROOT);
            allowedScopes = Set.copyOf(allowedScopes);
        }
    }

    public record ProductApiRequest(String requestId, String idempotencyKey, String tenantId, String productLine,
            String countryCode, String currency, String scope, long amountMinor, Instant requestedAt) {}

    public record ApiDecision(DecisionCode code, boolean allowed, boolean replayed, String postingId, String detail) {}

    public record SuiteResult(int baselineBlocked, int guardedBlocked, int totalCases) {}

    public static final class ApiGuardDependencyException extends RuntimeException {
        public ApiGuardDependencyException(String message, Throwable cause) { super(message, cause); }
    }

    private record WindowCounter(long windowEpoch, int count) {}
    private record DailyCounter(LocalDate utcDate, long volumeMinor) {}

    private final Map<String, ProductMarketConfig> configs;
    private final DoubleEntryLedger ledger;
    private final IdempotencyStore<ApiDecision> idempotencyStore;
    private final Function<ProductApiRequest, Boolean> complianceCheck;
    private final Map<String, WindowCounter> rateWindows = new HashMap<>();
    private final Map<String, DailyCounter> dailyVolumes = new HashMap<>();

    public ProductMarketApiGuard(List<ProductMarketConfig> configList, DoubleEntryLedger ledger,
            Duration idempotencyRetention, Function<ProductApiRequest, Boolean> complianceCheck) {
        Objects.requireNonNull(configList, "configList");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.idempotencyStore = new IdempotencyStore<>(idempotencyRetention);
        this.complianceCheck = Objects.requireNonNull(complianceCheck, "complianceCheck");
        Map<String, ProductMarketConfig> map = new HashMap<>();
        for (ProductMarketConfig cfg : configList) {
            String key = marketKey(cfg.productLine(), cfg.policy().country());
            if (map.putIfAbsent(key, cfg) != null) {
                throw new IllegalArgumentException("Duplicate product/market config: " + key);
            }
        }
        this.configs = Map.copyOf(map);
    }

    public ApiDecision handle(ProductApiRequest req) {
        validateRequest(req);
        String product = req.productLine().trim().toLowerCase(Locale.ROOT);
        String country = req.countryCode().trim().toUpperCase(Locale.ROOT);
        String canonical = product + "|" + country + "|" + req.tenantId().trim() + "|"
                + req.currency() + "|" + req.scope().trim() + "|" + req.amountMinor();
        IdempotencyStore.Outcome<ApiDecision> outcome = idempotencyStore.execute(
                "product_api", req.idempotencyKey().trim(), canonical, req.requestedAt(),
                () -> evaluateAndPost(req, product, country));
        ApiDecision d = outcome.value();
        return new ApiDecision(d.code(), d.allowed(), outcome.replayed(), d.postingId(), d.detail());
    }

    private synchronized ApiDecision evaluateAndPost(ProductApiRequest req, String product, String country) {
        ProductMarketConfig cfg = configs.get(marketKey(product, country));
        if (cfg == null) return reject(DecisionCode.REJECTED_UNKNOWN_PRODUCT_MARKET, "unregistered product/market");
        if (!cfg.enabled()) return reject(DecisionCode.REJECTED_MARKET_DISABLED, "market disabled");
        if (!cfg.allowedScopes().contains(req.scope().trim())) return reject(DecisionCode.REJECTED_MISSING_SCOPE, "missing required scope");
        if (!cfg.policy().currency().equals(req.currency())) return reject(DecisionCode.REJECTED_CURRENCY_MISMATCH, "expected " + cfg.policy().currency());
        if (req.amountMinor() < cfg.minAmountMinor()) return reject(DecisionCode.REJECTED_BELOW_MIN_AMOUNT, "below product minimum");
        if (req.amountMinor() > cfg.policy().singleTxnCapMinor()) return reject(DecisionCode.REJECTED_OVER_TXN_CAP, "exceeds singleTxnCapMinor");
        String quotaKey = req.tenantId().trim() + "|" + marketKey(product, country);
        long windowEpoch = req.requestedAt().getEpochSecond() / cfg.windowSeconds();
        WindowCounter wc = rateWindows.get(quotaKey);
        int nextCount = (wc != null && wc.windowEpoch() == windowEpoch) ? wc.count() + 1 : 1;
        if (nextCount > cfg.maxRequestsPerWindow()) return reject(DecisionCode.REJECTED_RATE_LIMITED, "window quota exhausted");
        LocalDate utcDate = req.requestedAt().atZone(ZoneOffset.UTC).toLocalDate();
        DailyCounter dc = dailyVolumes.get(quotaKey);
        long usedVolume = (dc != null && dc.utcDate().equals(utcDate)) ? dc.volumeMinor() : 0L;
        long nextVolume = Math.addExact(usedVolume, req.amountMinor());
        if (nextVolume > cfg.maxDailyVolumeMinor()) return reject(DecisionCode.REJECTED_DAILY_VOLUME_CAP, "daily volume cap exceeded");
        Boolean compliant;
        try { compliant = complianceCheck.apply(req); }
        catch (RuntimeException ex) { throw new ApiGuardDependencyException("compliance check failed", ex); }
        if (compliant == null) throw new ApiGuardDependencyException("compliance check returned null", null);
        if (!compliant) return reject(DecisionCode.REJECTED_COMPLIANCE, "denied by compliance");
        rateWindows.put(quotaKey, new WindowCounter(windowEpoch, nextCount));
        dailyVolumes.put(quotaKey, new DailyCounter(utcDate, nextVolume));
        String postingId = "papi-" + IdempotencyStore.sha256Hex(req.idempotencyKey() + "|" + req.requestId()).substring(0, 12);
        ledger.post(postingId, "tenant:" + req.tenantId().trim(), cfg.clearingAccount(), req.amountMinor(), req.currency());
        return new ApiDecision(DecisionCode.ALLOWED, true, false, postingId, "accepted");
    }

    public static SuiteResult evaluateControlSuite(Path packsDir) {
        Instant t = Instant.parse("2026-12-31T08:00:00Z");
        CountryPolicy in = CountryPolicy.loadStrict("IN", packsDir);
        long maxTxn = in.singleTxnCapMinor();
        ProductMarketConfig active = new ProductMarketConfig("brokerage", in, true, 1, 60L, 1_000L, maxTxn, Set.of("orders:write"), "clearing:brokerage:IN");
        ProductMarketConfig off = new ProductMarketConfig("bonds", in, false, 5, 60L, 1_000L, maxTxn, Set.of("orders:write"), "clearing:bonds:IN");
        ProductMarketApiGuard g = new ProductMarketApiGuard(List.of(active, off), new DoubleEntryLedger(), Duration.ofHours(1), r -> !r.tenantId().equals("blocked"));
        int blocked = 0;
        List<ProductApiRequest> cases = List.of(
                new ProductApiRequest("1", "s1", "u1", "crypto", "IN", "INR", "orders:write", 1_000L, t),
                new ProductApiRequest("2", "s2", "u1", "brokerage", "ZZ", "INR", "orders:write", 1_000L, t),
                new ProductApiRequest("3", "s3", "u1", "bonds", "IN", "INR", "orders:write", 1_000L, t),
                new ProductApiRequest("4", "s4", "u1", "brokerage", "IN", "INR", "read:only", 1_000L, t),
                new ProductApiRequest("5", "s5", "u1", "brokerage", "IN", "USD", "orders:write", 1_000L, t),
                new ProductApiRequest("6", "s6", "u1", "brokerage", "IN", "INR", "orders:write", 999L, t),
                new ProductApiRequest("7", "s7", "u1", "brokerage", "IN", "INR", "orders:write", maxTxn + 1L, t),
                new ProductApiRequest("8", "s8", "blocked", "brokerage", "IN", "INR", "orders:write", 1_000L, t));
        for (ProductApiRequest c : cases) if (!g.handle(c).allowed()) blocked++;
        g.handle(new ProductApiRequest("9a", "s9a", "u2", "brokerage", "IN", "INR", "orders:write", maxTxn, t));
        if (!g.handle(new ProductApiRequest("9b", "s9b", "u2", "brokerage", "IN", "INR", "orders:write", 1_000L, t.plusSeconds(1))).allowed()) blocked++;
        if (!g.handle(new ProductApiRequest("10", "s10", "u2", "brokerage", "IN", "INR", "orders:write", 1_000L, t.plusSeconds(61))).allowed()) blocked++;
        try { g.handle(new ProductApiRequest("11", "s9a", "u2", "brokerage", "IN", "INR", "orders:write", 2_000L, t)); }
        catch (IdempotencyConflictException ex) { blocked++; }
        ProductMarketApiGuard failing = new ProductMarketApiGuard(List.of(active), new DoubleEntryLedger(), Duration.ofHours(1), r -> null);
        try { failing.handle(new ProductApiRequest("12", "s12", "u3", "brokerage", "IN", "INR", "orders:write", 1_000L, t)); }
        catch (ApiGuardDependencyException ex) { blocked++; }
        return new SuiteResult(0, blocked, 12);
    }

    public static void main(String[] args) {
        SuiteResult r = evaluateControlSuite(args.length > 0 ? Path.of(args[0]) : Path.of("packs"));
        System.out.printf("ProductMarketApiGuard baseline=%d/%d guarded=%d/%d%n", r.baselineBlocked(), r.totalCases(), r.guardedBlocked(), r.totalCases());
    }

    private static void validateRequest(ProductApiRequest req) {
        if (req == null || isBlank(req.requestId()) || isBlank(req.idempotencyKey()) || isBlank(req.tenantId())
                || isBlank(req.productLine()) || isBlank(req.countryCode()) || isBlank(req.scope()) || req.requestedAt() == null) {
            throw new IllegalArgumentException("All request identifiers, scope, and requestedAt are required");
        }
        if (req.currency() == null || !req.currency().matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("currency must be an uppercase 3-letter ISO code");
        }
        if (req.amountMinor() <= 0L) throw new IllegalArgumentException("amountMinor must be strictly positive");
    }

    private static ApiDecision reject(DecisionCode code, String detail) { return new ApiDecision(code, false, false, null, detail); }
    private static String marketKey(String p, String c) { return p.trim().toLowerCase(Locale.ROOT) + ":" + c.trim().toUpperCase(Locale.ROOT); }
    private static boolean isBlank(String s) { return s == null || s.isBlank(); }
}
