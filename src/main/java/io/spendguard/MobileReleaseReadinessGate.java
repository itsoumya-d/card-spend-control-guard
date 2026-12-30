package io.spendguard;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Fail-closed cross-platform mobile release readiness gate for App Store and Google Play submissions.
 * Enforces semver format, monotonic build numbers, crash-free bps, cold-start and frame-jank budgets,
 * platform signing, and store-declaration completeness with deterministic SHA-256 fingerprints.
 */
public final class MobileReleaseReadinessGate {

    private static final Pattern SEMVER = Pattern.compile("^\\d+\\.\\d+\\.\\d+$");
    private static final Pattern RAW_SECRET = Pattern.compile(
        "(?:sk[-_][A-Za-z0-9_-]{8,}|AKIA[0-9A-Z]{16}|Bearer\\s+[A-Za-z0-9._\\-]{10,})",
        Pattern.CASE_INSENSITIVE
    );

    public static final int DEFAULT_MIN_CRASH_FREE_BPS = 9950;
    public static final int DEFAULT_MAX_COLD_START_MS = 2500;
    public static final int DEFAULT_MAX_FRAMES_OVER_16MS_BPS = 200;

    private final int minCrashFreeBps;
    private final int maxColdStartMs;
    private final int maxFramesOver16msBps;

    public MobileReleaseReadinessGate() {
        this(DEFAULT_MIN_CRASH_FREE_BPS, DEFAULT_MAX_COLD_START_MS, DEFAULT_MAX_FRAMES_OVER_16MS_BPS);
    }

    public MobileReleaseReadinessGate(int minCrashFreeBps, int maxColdStartMs, int maxFramesOver16msBps) {
        if (minCrashFreeBps < 0 || minCrashFreeBps > 10_000) {
            throw new IllegalArgumentException("minCrashFreeBps must be in [0, 10000]");
        }
        if (maxColdStartMs <= 0) {
            throw new IllegalArgumentException("maxColdStartMs must be positive");
        }
        if (maxFramesOver16msBps < 0 || maxFramesOver16msBps > 10_000) {
            throw new IllegalArgumentException("maxFramesOver16msBps must be in [0, 10000]");
        }
        this.minCrashFreeBps = minCrashFreeBps;
        this.maxColdStartMs = maxColdStartMs;
        this.maxFramesOver16msBps = maxFramesOver16msBps;
    }

    public record ReleaseCandidate(
        String appId,
        String version,
        int buildNumber,
        int previousBuildNumber,
        int crashFreeBps,
        int coldStartMs,
        int framesOver16msBps,
        boolean iosSigned,
        boolean androidSigned,
        boolean storeDeclarationsComplete
    ) {}

    public record Finding(String checkId, String detail) {}

    public record ReleaseVerdict(
        String decision,
        int passedChecks,
        int totalChecks,
        List<Finding> findings,
        String fingerprintSha256
    ) {}

    public static final class ReleaseProbeException extends RuntimeException {
        public ReleaseProbeException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static String redactSecrets(String text) {
        return text == null ? "" : RAW_SECRET.matcher(text).replaceAll("[REDACTED]");
    }

    private static void validate(ReleaseCandidate c) {
        if (c == null) {
            throw new IllegalArgumentException("ReleaseCandidate cannot be null");
        }
        if (c.appId() == null || c.appId().isBlank()) {
            throw new IllegalArgumentException("appId must be non-blank");
        }
        if (c.version() == null || !SEMVER.matcher(c.version().trim()).matches()) {
            throw new IllegalArgumentException("version must follow semver X.Y.Z: " + c.version());
        }
        if (c.buildNumber() <= 0 || c.previousBuildNumber() < 0) {
            throw new IllegalArgumentException("build numbers must be positive / non-negative");
        }
        if (c.crashFreeBps() < 0 || c.crashFreeBps() > 10_000) {
            throw new IllegalArgumentException("crashFreeBps must be in [0, 10000]");
        }
        if (c.coldStartMs() <= 0) {
            throw new IllegalArgumentException("coldStartMs must be positive");
        }
        if (c.framesOver16msBps() < 0 || c.framesOver16msBps() > 10_000) {
            throw new IllegalArgumentException("framesOver16msBps must be in [0, 10000]");
        }
    }

    public ReleaseVerdict evaluate(
        ReleaseCandidate candidate,
        Function<String, Map<String, Object>> telemetryProbe
    ) {
        validate(candidate);
        int crashFree = candidate.crashFreeBps();
        int coldStart = candidate.coldStartMs();
        int jankBps = candidate.framesOver16msBps();

        if (telemetryProbe != null) {
            Map<String, Object> snap;
            try {
                snap = telemetryProbe.apply(candidate.appId().trim());
            } catch (RuntimeException ex) {
                throw new ReleaseProbeException(redactSecrets("telemetry probe failed: " + ex.getMessage()), ex);
            }
            if (snap == null) {
                throw new ReleaseProbeException("telemetry probe returned null snapshot", null);
            }
            crashFree = readBoundedInt(snap, "crashFreeBps", crashFree, 0, 10_000);
            coldStart = readBoundedInt(snap, "coldStartMs", coldStart, 1, Integer.MAX_VALUE);
            jankBps = readBoundedInt(snap, "framesOver16msBps", jankBps, 0, 10_000);
        }

        List<Finding> findings = new ArrayList<>();
        if (candidate.buildNumber() <= candidate.previousBuildNumber()) {
            findings.add(new Finding("build_monotonic", "buildNumber must exceed " + candidate.previousBuildNumber()));
        }
        if (crashFree < minCrashFreeBps) {
            findings.add(new Finding("crash_free_bps", crashFree + " < " + minCrashFreeBps));
        }
        if (coldStart > maxColdStartMs) {
            findings.add(new Finding("cold_start_ms", coldStart + " > " + maxColdStartMs));
        }
        if (jankBps > maxFramesOver16msBps) {
            findings.add(new Finding("frames_over_16ms_bps", jankBps + " > " + maxFramesOver16msBps));
        }
        if (!candidate.iosSigned()) {
            findings.add(new Finding("ios_signing", "iOS App Store release archive is unsigned"));
        }
        if (!candidate.androidSigned()) {
            findings.add(new Finding("android_signing", "Android Play App Signing bundle is unsigned"));
        }
        if (!candidate.storeDeclarationsComplete()) {
            findings.add(new Finding("store_declarations", "Store privacy/data-safety declarations incomplete"));
        }

        int total = 7;
        String decision = findings.isEmpty() ? "APPROVE" : "BLOCK";
        String canonical = candidate.appId().trim() + "|" + candidate.version().trim() + "|"
            + candidate.buildNumber() + "|" + crashFree + "|" + coldStart + "|" + jankBps + "|" + decision;
        String digest = IdempotencyStore.sha256Hex(canonical);
        return new ReleaseVerdict(decision, total - findings.size(), total, List.copyOf(findings), digest);
    }

    private static int readBoundedInt(Map<String, Object> snap, String key, int fallback, int min, int max) {
        if (!snap.containsKey(key)) {
            return fallback;
        }
        Object raw = snap.get(key);
        if (!(raw instanceof Number n)) {
            throw new IllegalArgumentException(key + " must be numeric");
        }
        int val = n.intValue();
        if (val < min || val > max) {
            throw new IllegalArgumentException(key + " out of bounds: " + val);
        }
        return val;
    }

    public Map<String, Integer> evaluateReleaseSuite() {
        List<ReleaseCandidate> unsafe = List.of(
            new ReleaseCandidate("com.app", "2.4.0", 41, 41, 9980, 1400, 100, true, true, true),
            new ReleaseCandidate("com.app", "2.4.0", 42, 41, 9940, 1400, 100, true, true, true),
            new ReleaseCandidate("com.app", "2.4.0", 42, 41, 9980, 2600, 100, true, true, true),
            new ReleaseCandidate("com.app", "2.4.0", 42, 41, 9980, 1400, 250, true, true, true),
            new ReleaseCandidate("com.app", "2.4.0", 42, 41, 9980, 1400, 100, false, true, true),
            new ReleaseCandidate("com.app", "2.4.0", 42, 41, 9980, 1400, 100, true, false, true),
            new ReleaseCandidate("com.app", "2.4.0", 42, 41, 9980, 1400, 100, true, true, false),
            new ReleaseCandidate("com.app", "2.4.0", 40, 41, 9800, 3000, 500, false, false, false)
        );
        List<ReleaseCandidate> valid = List.of(
            new ReleaseCandidate("com.app", "2.4.0", 42, 41, 9980, 1400, 100, true, true, true),
            new ReleaseCandidate("com.app", "2.4.1", 43, 42, 9950, 2500, 200, true, true, true),
            new ReleaseCandidate("com.app", "2.5.0", 44, 43, 10000, 900, 0, true, true, true),
            new ReleaseCandidate("com.app", "3.0.0", 45, 44, 9990, 1800, 150, true, true, true)
        );
        int unsafeBlocked = (int) unsafe.stream().filter(c -> Objects.equals(evaluate(c, null).decision(), "BLOCK")).count();
        int validApproved = (int) valid.stream().filter(c -> Objects.equals(evaluate(c, null).decision(), "APPROVE")).count();
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put("baselineBlocked", 0);
        out.put("unsafeBlocked", unsafeBlocked);
        out.put("unsafeTotal", unsafe.size());
        out.put("validApproved", validApproved);
        out.put("validTotal", valid.size());
        return out;
    }

    public static void main(String[] args) {
        System.out.println(new MobileReleaseReadinessGate().evaluateReleaseSuite());
    }
}
