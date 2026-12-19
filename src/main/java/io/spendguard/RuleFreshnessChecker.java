package io.spendguard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Compares loaded country pack {@code checkedOn} dates against {@code watch/latest.json} using the
 * caller's country and configured timezone (defaulting to {@link ZoneId#systemDefault()}).
 */
public final class RuleFreshnessChecker {

    private RuleFreshnessChecker() {}

    public record FreshnessReport(
            String country,
            String timeZone,
            LocalDate rulesCheckedOn,
            LocalDate latestSourceChangeDate,
            boolean stale,
            String warningMessage) {}

    public static FreshnessReport check(
            String countryCode,
            String timeZoneId,
            CountryPolicy policy,
            Path watchDir) {
        if (policy == null) {
            throw new IllegalArgumentException("policy must not be null");
        }
        String country = (countryCode == null || countryCode.isBlank())
                ? policy.country()
                : countryCode.trim().toUpperCase(Locale.ROOT);
        ZoneId zone = (timeZoneId == null || timeZoneId.isBlank())
                ? ZoneId.systemDefault()
                : ZoneId.of(timeZoneId.trim());

        LocalDate rulesDate = oldestCheckedDate(policy).orElse(LocalDate.now(zone));
        if (watchDir == null) {
            return new FreshnessReport(country, zone.getId(), rulesDate, null, false, "");
        }
        Path latestFile = watchDir.resolve("latest.json");
        if (!Files.isRegularFile(latestFile)) {
            return new FreshnessReport(country, zone.getId(), rulesDate, null, false, "");
        }

        try {
            Map<String, Object> root = MiniJson.parseObject(Files.readString(latestFile, StandardCharsets.UTF_8));
            Object countriesObj = root.get("countries");
            if (!(countriesObj instanceof Map<?, ?> countries)) {
                return new FreshnessReport(country, zone.getId(), rulesDate, null, false, "");
            }
            Object countryEntry = countries.get(country);
            if (!(countryEntry instanceof Map<?, ?> entryMap)) {
                return new FreshnessReport(country, zone.getId(), rulesDate, null, false, "");
            }
            Object changeDateRaw = entryMap.get("latest_change_date");
            if (changeDateRaw == null || String.valueOf(changeDateRaw).isBlank()) {
                return new FreshnessReport(country, zone.getId(), rulesDate, null, false, "");
            }
            LocalDate sourceDate = LocalDate.parse(String.valueOf(changeDateRaw).trim());
            boolean stale = rulesDate.isBefore(sourceDate);
            String warn = stale
                    ? String.format(
                            Locale.ROOT,
                            "WARN [%s @ %s]: rules checked_on=%s are older than official source change=%s",
                            country,
                            zone.getId(),
                            rulesDate,
                            sourceDate)
                    : "";
            return new FreshnessReport(country, zone.getId(), rulesDate, sourceDate, stale, warn);
        } catch (IOException | DateTimeParseException ex) {
            throw new IllegalStateException("Failed to read watch/latest.json freshness metadata", ex);
        }
    }

    private static Optional<LocalDate> oldestCheckedDate(CountryPolicy policy) {
        LocalDate oldest = null;
        for (CountryPolicy.RuleSpec rule : policy.rules()) {
            if (rule.checkedOn() == null || rule.checkedOn().isBlank()) {
                continue;
            }
            LocalDate parsed = LocalDate.parse(rule.checkedOn().trim());
            if (oldest == null || parsed.isBefore(oldest)) {
                oldest = parsed;
            }
        }
        return Optional.ofNullable(oldest);
    }
}
