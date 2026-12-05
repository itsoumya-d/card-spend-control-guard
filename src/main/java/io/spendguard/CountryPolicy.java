package io.spendguard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Jurisdiction-specific card spend and e-money caps loaded from declarative JSON rule packs.
 * Falls back to packs/default/rules.json only when that specific country directory is absent.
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
        int pdpcBreachNotifyDays,
        int pdpcAffectedThreshold,
        int idempotencyRetentionHours,
        Set<SpendChannel> allowedChannels,
        Set<String> blockedMccs) {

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
        int notifyDays = (int) requireLong(obj, "pdpcBreachNotifyDays");
        int affectedThreshold = (int) requireLong(obj, "pdpcAffectedThreshold");
        int retentionHours = (int) requireLong(obj, "idempotencyRetentionHours");

        EnumSet<SpendChannel> channels = EnumSet.noneOf(SpendChannel.class);
        for (Object item : requireList(obj, "allowedChannels")) {
            channels.add(SpendChannel.valueOf(String.valueOf(item)));
        }
        Set<String> blockedMccs = new HashSet<>();
        for (Object item : requireList(obj, "blockedMccs")) {
            blockedMccs.add(String.valueOf(item));
        }

        return new CountryPolicy(
                country,
                currency,
                exp,
                stockCap,
                enhancedStockCap,
                annualFlow,
                enhancedFlow,
                singleCap,
                notifyDays,
                affectedThreshold,
                retentionHours,
                Set.copyOf(channels),
                Set.copyOf(blockedMccs));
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
