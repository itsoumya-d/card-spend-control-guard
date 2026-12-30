package io.spendguard;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MobileReleaseReadinessTest {

    private static MobileReleaseReadinessGate.ReleaseCandidate validCandidate() {
        return new MobileReleaseReadinessGate.ReleaseCandidate(
            "com.example.wallet", "2.4.0", 42, 41, 9980, 1450, 120, true, true, true
        );
    }

    @Test
    void normalCompliantReleaseIsApproved() {
        var gate = new MobileReleaseReadinessGate();
        var verdict = gate.evaluate(validCandidate(), null);
        assertEquals("APPROVE", verdict.decision());
        assertEquals(7, verdict.passedChecks());
        assertEquals(7, verdict.totalChecks());
        assertTrue(verdict.findings().isEmpty());
        assertEquals(64, verdict.fingerprintSha256().length());
    }

    @Test
    void emptyAndMalformedInputsAreRejected() {
        var gate = new MobileReleaseReadinessGate();
        assertThrows(IllegalArgumentException.class, () -> gate.evaluate(null, null));
        assertThrows(IllegalArgumentException.class, () -> gate.evaluate(
            new MobileReleaseReadinessGate.ReleaseCandidate("  ", "2.4.0", 42, 41, 9980, 1450, 120, true, true, true), null));
        assertThrows(IllegalArgumentException.class, () -> gate.evaluate(
            new MobileReleaseReadinessGate.ReleaseCandidate("com.app", "bad", 42, 41, 9980, 1450, 120, true, true, true), null));
        assertThrows(IllegalArgumentException.class, () -> gate.evaluate(
            new MobileReleaseReadinessGate.ReleaseCandidate("com.app", "2.4.0", 42, 41, 10001, 1450, 120, true, true, true), null));
        assertThrows(IllegalArgumentException.class, () -> gate.evaluate(
            new MobileReleaseReadinessGate.ReleaseCandidate("com.app", "2.4.0", 42, 41, 9980, 0, 120, true, true, true), null));
    }

    @Test
    void boundaryValuesBlockBeforeAllow() {
        var gate = new MobileReleaseReadinessGate();
        assertEquals("APPROVE", gate.evaluate(new MobileReleaseReadinessGate.ReleaseCandidate(
            "com.app", "2.4.0", 42, 41, 9950, 2500, 200, true, true, true), null).decision());
        assertEquals("BLOCK", gate.evaluate(new MobileReleaseReadinessGate.ReleaseCandidate(
            "com.app", "2.4.0", 42, 41, 9949, 2500, 200, true, true, true), null).decision());
        assertEquals("BLOCK", gate.evaluate(new MobileReleaseReadinessGate.ReleaseCandidate(
            "com.app", "2.4.0", 42, 41, 9950, 2501, 200, true, true, true), null).decision());
        assertEquals("BLOCK", gate.evaluate(new MobileReleaseReadinessGate.ReleaseCandidate(
            "com.app", "2.4.0", 42, 41, 9950, 2500, 201, true, true, true), null).decision());
        assertEquals("BLOCK", gate.evaluate(new MobileReleaseReadinessGate.ReleaseCandidate(
            "com.app", "2.4.0", 41, 41, 9980, 1450, 120, true, true, true), null).decision());
    }

    @Test
    void dependencyProbeFailureIsWrappedAndRedacted() {
        var gate = new MobileReleaseReadinessGate();
        var ex = assertThrows(MobileReleaseReadinessGate.ReleaseProbeException.class, () ->
            gate.evaluate(validCandidate(), appId -> {
                throw new RuntimeException("store api timeout with sk-live1234567890 and Bearer supersecretvalue123");
            })
        );
        assertFalse(ex.getMessage().contains("sk-live1234567890"));
        assertFalse(ex.getMessage().contains("supersecretvalue123"));
        assertTrue(ex.getMessage().contains("[REDACTED]"));

        assertThrows(MobileReleaseReadinessGate.ReleaseProbeException.class, () ->
            gate.evaluate(validCandidate(), appId -> null)
        );
    }

    @Test
    void probeMetricsOverrideAndBlockRegressedRelease() {
        var gate = new MobileReleaseReadinessGate();
        var v = gate.evaluate(validCandidate(), appId -> Map.of("crashFreeBps", 9800, "coldStartMs", 2800));
        assertEquals("BLOCK", v.decision());
        assertEquals(2, v.findings().size());
    }

    @Test
    void deterministicFingerprintAndBlockingSuiteInvariant() {
        var gate = new MobileReleaseReadinessGate();
        var a = gate.evaluate(validCandidate(), null);
        var b = gate.evaluate(validCandidate(), null);
        assertEquals(a.fingerprintSha256(), b.fingerprintSha256());

        var summary = gate.evaluateReleaseSuite();
        assertEquals(0, summary.get("baselineBlocked"));
        assertEquals(8, summary.get("unsafeBlocked"));
        assertEquals(8, summary.get("unsafeTotal"));
        assertEquals(4, summary.get("validApproved"));
        assertEquals(4, summary.get("validTotal"));

        var unsigned = gate.evaluate(new MobileReleaseReadinessGate.ReleaseCandidate(
            "com.app", "2.4.0", 99, 41, 10000, 800, 0, false, true, true), null);
        assertEquals("BLOCK", unsigned.decision());
        assertEquals(List.of("ios_signing"), unsigned.findings().stream().map(f -> f.checkId()).toList());
    }
}
