package io.spendguard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.spendguard.VerifyAndRepairEngine.RepairLoopResult;
import io.spendguard.VerifyAndRepairEngine.Rubric;
import io.spendguard.VerifyAndRepairEngine.SpendDecisionRecord;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VerifyAndRepairTest {
    private static final Path RUBRIC_PATH = Path.of("rubric.json");

    @Test
    void brokenMechanicalFixtureRepairsAndPasses(@TempDir Path tempDir) {
        Rubric rubric = VerifyAndRepairEngine.loadRubric(RUBRIC_PATH);
        Path ledger = tempDir.resolve("ledger.jsonl");
        SpendDecisionRecord broken = new SpendDecisionRecord(
                "card-101", "", " eur ", "ok-approved ", 2500L, 999L, 0L);

        RepairLoopResult res = VerifyAndRepairEngine.verifyAndRepair(broken, rubric, ledger);
        assertEquals(20, res.initialScore());
        assertEquals(100, res.finalScore());
        assertEquals(1, res.rounds());
        assertTrue(res.passed());
        assertEquals("EUR", res.finalRecord().currency());
        assertEquals("OK_APPROVED", res.finalRecord().reasonCode());
        assertTrue(res.finalRecord().eventId().startsWith("evt-"));
        assertEquals(300L, res.finalRecord().retryAfterSeconds());
        assertTrue(res.humanEscalations().isEmpty());
    }

    @Test
    void nonMechanicalLedgerFaultIsReportedAndLeftAlone(@TempDir Path tempDir) {
        Rubric rubric = VerifyAndRepairEngine.loadRubric(RUBRIC_PATH);
        Path ledger = tempDir.resolve("ledger.jsonl");
        SpendDecisionRecord unbalanced = new SpendDecisionRecord(
                "card-202", "evt-fixed", "EUR", "APPROVED", 5000L, 30L, -50L);

        RepairLoopResult res = VerifyAndRepairEngine.verifyAndRepair(unbalanced, rubric, ledger);
        assertEquals(80, res.initialScore());
        assertEquals(80, res.finalScore());
        assertFalse(res.passed());
        assertEquals(-50L, res.finalRecord().ledgerResidualMinor());
        assertEquals(List.of(), res.appliedFixes());
        assertEquals(List.of("ledger_balanced"), res.humanEscalations());
    }

    @Test
    void cleanRecordPassesWithoutRepair(@TempDir Path tempDir) {
        Rubric rubric = VerifyAndRepairEngine.loadRubric(RUBRIC_PATH);
        Path ledger = tempDir.resolve("ledger.jsonl");
        SpendDecisionRecord clean = new SpendDecisionRecord(
                "card-303", "evt-clean", "EUR", "APPROVED", 1200L, 0L, 0L);

        RepairLoopResult res = VerifyAndRepairEngine.verifyAndRepair(clean, rubric, ledger);
        assertEquals(100, res.initialScore());
        assertEquals(100, res.finalScore());
        assertEquals(1, res.rounds());
        assertTrue(res.passed());
        assertTrue(res.appliedFixes().isEmpty());
    }

    @Test
    void missingRubricRaisesClearError(@TempDir Path tempDir) {
        assertThrows(
                IllegalArgumentException.class,
                () -> VerifyAndRepairEngine.loadRubric(tempDir.resolve("missing.json")));
    }

    @Test
    void ledgerWritesValidJsonlLinePerRound(@TempDir Path tempDir) throws IOException {
        Rubric rubric = VerifyAndRepairEngine.loadRubric(RUBRIC_PATH);
        Path ledger = tempDir.resolve("audit.jsonl");
        SpendDecisionRecord broken = new SpendDecisionRecord(
                "card-404", "", " gbp ", "declined-cap", 900L, -5L, 0L);

        RepairLoopResult res = VerifyAndRepairEngine.verifyAndRepair(broken, rubric, ledger);
        List<String> lines = Files.readAllLines(ledger);
        assertEquals(res.rounds(), lines.size());
        Map<String, Object> parsed = MiniJson.parseObject(lines.get(0));
        assertEquals(20L, parsed.get("scoreBefore"));
        assertEquals(100L, parsed.get("scoreAfter"));
        assertEquals(true, parsed.get("passed"));
    }

    @Test
    void maxRoundsBoundNeverExceeded(@TempDir Path tempDir) {
        Rubric rubric = VerifyAndRepairEngine.loadRubric(RUBRIC_PATH);
        Path ledger = tempDir.resolve("bound.jsonl");
        SpendDecisionRecord mixed = new SpendDecisionRecord(
                "card-505", "", " usd ", "ok ", 100L, 500L, 25L);

        RepairLoopResult res = VerifyAndRepairEngine.verifyAndRepair(mixed, rubric, ledger);
        assertTrue(res.rounds() <= rubric.maxRounds());
        assertFalse(res.passed());
        assertEquals(80, res.finalScore());
        assertEquals(25L, res.finalRecord().ledgerResidualMinor());
        assertEquals(List.of("ledger_balanced"), res.humanEscalations());
    }
}
