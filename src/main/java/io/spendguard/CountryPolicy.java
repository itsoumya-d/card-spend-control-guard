package io.spendguard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Jurisdiction-specific card spend and e-money caps loaded from declarative JSON rule packs.
 * Use {@link #loadStrict(String, Path)} when an explicit country pack is required and unknown codes
 * must fail fast rather than falling back to {@code packs/default/rules.json}.
 */
public record CountryPolicy(
        String country,
        String currency,
        int minorUnitExponent,
        long defaultStockCapMinor,
        long enhancedStockCapMinor,
        long annualFlowCapMinor,
        long enhancedFlowCapMinor,
        long singleTxnCapMinor,
        long smallInvoiceCapMinor,
        int pdpcBreachNotifyDays,
        int pdpcAffectedThreshold,
        int idempotencyRetentionHours,
        Set<SpendChannel> allowedChannels,
        Set<String> blockedMccs,
        List<RuleSpec> rules) {

    /** Provenance record for an individual declarative rule entry inside a country pack. */
    public record RuleSpec(
            String id,
            String decides,
            Map<String, Object> values,
            String sourceUrl,
            String checkedOn) {}

    public CountryPolicy(
            String country,
            String currency,
            int minorUnitExponent,
            long defaultStockCapMinor,
            long enhancedStockCapMinor,
            long annualFlowCapMinor,
            long enhancedFlowCapMinor,
            long singleTxnCapMinor,
            int pdpcBreachNotifyDays,
            int pdpcAffectedThreshold,
            int idempotencyRetentionHours,
            Set<SpendChannel> allowedChannels,
            Set<String> blockedMccs) {
        this(
                country,
                currency,
                minorUnitExponent,
                defaultStockCapMinor,
                enhancedStockCapMinor,
                annualFlowCapMinor,
                enhancedFlowCapMinor,
                singleTxnCapMinor,
                0L,
                pdpcBreachNotifyDays,
                pdpcAffectedThreshold,
                idempotencyRetentionHours,
                allowedChannels,
                blockedMccs,
                List.of());
    }

    public static CountryPolicy load(String countryCode, Path packsDir) {
        if (packsDir == null || !Files.isDirectory(packsDir)) {
            throw new IllegalStateException("Packs directory does not exist: " + packsDir);
        }
        String normalized = (countryCode == null || countryCode.isBlank())
                ? "default"
                : countryCode.trim().toLowerCase(Locale.ROOT);
        Path candidate = packsDir.resolve(normalized).resolve("rules.json");
        Path fallback = packsDir.resolve("default").resolve("rules.json");
        Path chosen = Files.isRegularFile(candidate) ? candidate : fallback;
        if (!Files.isRegularFile(chosen)) {
            throw new IllegalStateException("Neither country pack nor default pack found under " + packsDir);
        }
        return readPackFile(chosen);
    }

    /**
     * Loads the exact country pack without falling back to default, failing loudly when the
     * country code is blank or no matching {@code packs/<country>/rules.json} file exists.
     */
    public static CountryPolicy loadStrict(String countryCode, Path packsDir) {
        if (packsDir == null || !Files.isDirectory(packsDir)) {
            throw new IllegalStateException("Packs directory does not exist: " + packsDir);
        }
        if (countryCode == null || countryCode.isBlank()) {
            throw new IllegalArgumentException("Unknown country rule pack: countryCode must not be blank");
        }
        String normalized = countryCode.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[a-z]{2,16}")) {
            throw new IllegalArgumentException("Unknown country rule pack: " + countryCode);
        }
        Path candidate = packsDir.resolve(normalized).resolve("rules.json");
        if (!Files.isRegularFile(candidate)) {
            throw new IllegalArgumentException("Unknown country rule pack: " + countryCode.trim().toUpperCase(Locale.ROOT));
        }
        return readPackFile(candidate);
    }

    private static CountryPolicy readPackFile(Path chosen) {
        try {
            String raw = Files.readString(chosen, StandardCharsets.UTF_8);
            Map<String, Object> obj = MiniJson.parseObject(raw);
            return fromMap(obj);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read country policy pack: " + chosen, ex);
        }
    }

    private static CountryPolicy fromMap(Map<String, Object> obj) {
        String country = requireString(obj, "country");
        String currency = requireString(obj, "currency");
        int exp = (int) requireLong(obj, "minorUnitExponent");
        long stockCap = requireLong(obj, "defaultStockCapMinor");
        long enhancedStockCap = requireLong(obj, "enhancedStockCapMinor");
        long annualFlow = requireLong(obj, "annualFlowCapMinor");
        long enhancedFlow = requireLong(obj, "enhancedFlowCapMinor");
        long singleCap = requireLong(obj, "singleTxnCapMinor");
        long smallInvoiceCap = obj.containsKey("smallInvoiceCapMinor") ? requireLong(obj, "smallInvoiceCapMinor") : 0L;
        int notifyDays = (int) requireLong(obj, "pdpcBreachNotifyDays");
        int affectedThreshold = (int) requireLong(obj, "pdpcAffectedThreshold");
        int retentionHours = (int) requireLong(obj, "idempotencyRetentionHours");

        if (!currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("Invalid ISO 4217 currency code: " + currency);
        }
        if (exp < 0 || exp > 6) {
            throw new IllegalArgumentException("minorUnitExponent must be in [0, 6]: " + exp);
        }
        if (stockCap <= 0L || enhancedStockCap < stockCap || annualFlow <= 0L || enhancedFlow < annualFlow
                || singleCap <= 0L || smallInvoiceCap < 0L || notifyDays <= 0 || affectedThreshold <= 0
                || retentionHours <= 0) {
            throw new IllegalArgumentException("Negative or inconsistent minor-unit/threshold cap in pack: " + country);
        }

        EnumSet<SpendChannel> channels = EnumSet.noneOf(SpendChannel.class);
        for (Object item : requireList(obj, "allowedChannels")) {
            channels.add(SpendChannel.valueOf(String.valueOf(item)));
        }
        Set<String> blockedMccs = new HashSet<>();
        for (Object item : requireList(obj, "blockedMccs")) {
            blockedMccs.add(String.valueOf(item));
        }
        List<RuleSpec> ruleSpecs = parseRuleSpecs(obj.get("rules"));

        return new CountryPolicy(
                country,
                currency,
                exp,
                stockCap,
                enhancedStockCap,
                annualFlow,
                enhancedFlow,
                singleCap,
                smallInvoiceCap,
                notifyDays,
                affectedThreshold,
                retentionHours,
                Set.copyOf(channels),
                Set.copyOf(blockedMccs),
                ruleSpecs);
    }

    @SuppressWarnings("unchecked")
    private static List<RuleSpec> parseRuleSpecs(Object rawRules) {
        if (rawRules == null) {
            return List.of();
        }
        if (!(rawRules instanceof List<?> list)) {
            throw new IllegalStateException("Invalid rules list in pack");
        }
        List<RuleSpec> specs = new ArrayList<>(list.size());
        for (Object entry : list) {
            if (!(entry instanceof Map<?, ?> rawMap)) {
                throw new IllegalStateException("Invalid rule entry object in rules list");
            }
            Map<String, Object> ruleMap = (Map<String, Object>) rawMap;
            String id = requireString(ruleMap, "id");
            String decides = requireString(ruleMap, "decides");
            Object valsObj = ruleMap.get("values");
            if (!(valsObj instanceof Map<?, ?> valsMap)) {
                throw new IllegalStateException("Missing or invalid values object in rule: " + id);
            }
            String sourceUrl = requireString(ruleMap, "source_url");
            String checkedOn = requireString(ruleMap, "checked_on");
            specs.add(new RuleSpec(
                    id,
                    decides,
                    Collections.unmodifiableMap((Map<String, Object>) valsMap),
                    sourceUrl,
                    checkedOn));
        }
        return List.copyOf(specs);
    }

    private static String requireString(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (!(val instanceof String str) || str.isBlank()) {
            throw new IllegalStateException("Missing or invalid string rule field: " + key);
        }
        return str;
    }

    private static long requireLong(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (!(val instanceof Long num)) {
            throw new IllegalStateException("Missing or invalid integer rule field: " + key);
        }
        return num;
    }

    private static List<?> requireList(Map<String, Object> obj, String key) {
        Object val = obj.get(key);
        if (!(val instanceof List<?> list)) {
            throw new IllegalStateException("Missing or invalid list rule field: " + key);
        }
        return list;
    }
}
