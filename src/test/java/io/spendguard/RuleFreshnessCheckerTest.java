package io.spendguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuleFreshnessCheckerTest {

    private static CountryPolicy samplePolicy(String checkedOn) {
        return new CountryPolicy(
                "SG",
                "SGD",
                2,
                500_000L,
                2_000_000L,
                10_000_000L,
                10_000_000L,
                500_000L,
                0L,
                3,
                500,
                24,
                Set.of(SpendChannel.POS_CHIP),
                Set.of(),
                List.of(new CountryPolicy.RuleSpec("SG-PDPC-01", "breach", Map.of(), "https://pdpc.gov.sg", checkedOn)));
    }

    @Test
    void warnsWhenLatestWatchedChangeIsNewerThanPackRules(@TempDir Path tmp) throws Exception {
        Path watchDir = tmp.resolve("watch");
        Files.createDirectories(watchDir);
        Files.writeString(
                watchDir.resolve("latest.json"),
                "{\"updated_on\":\"2026-12-19\",\"countries\":{\"SG\":{\"latest_change_date\":\"2026-12-19\",\"url\":\"https://pdpc.gov.sg\"}}}",
                StandardCharsets.UTF_8);

        var report = RuleFreshnessChecker.check("sg", "Asia/Singapore", samplePolicy("2026-12-08"), watchDir);
        assertTrue(report.stale());
        assertEquals("Asia/Singapore", report.timeZone());
        assertTrue(report.warningMessage().contains("older than official source change=2026-12-19"));
    }

    @Test
    void passesWithoutWarningWhenPackIsCurrentUsingSystemTimezone(@TempDir Path tmp) throws Exception {
        Path watchDir = tmp.resolve("watch");
        Files.createDirectories(watchDir);
        Files.writeString(
                watchDir.resolve("latest.json"),
                "{\"updated_on\":\"2026-12-10\",\"countries\":{\"SG\":{\"latest_change_date\":\"2026-12-08\"}}}",
                StandardCharsets.UTF_8);

        var report = RuleFreshnessChecker.check("SG", null, samplePolicy("2026-12-09"), watchDir);
        assertFalse(report.stale());
        assertEquals(ZoneId.systemDefault().getId(), report.timeZone());
        assertEquals("", report.warningMessage());
    }

    @Test
    void returnsNotStaleWhenWatchLatestMissingAndRejectsBadTimezone(@TempDir Path tmp) {
        var missing = RuleFreshnessChecker.check("SG", "UTC", samplePolicy("2026-12-09"), tmp.resolve("missing-watch"));
        assertFalse(missing.stale());
        assertThrows(
                Exception.class,
                () -> RuleFreshnessChecker.check("SG", "Not/A_Zone", samplePolicy("2026-12-09"), tmp));
    }
}
