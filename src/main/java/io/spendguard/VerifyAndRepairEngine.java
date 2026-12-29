package io.spendguard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Rubric-driven verify-and-repair loop with mechanical-only fixes and a JSONL audit ledger. */
public final class VerifyAndRepairEngine {
    private static final Pattern ISO_CURRENCY = Pattern.compile("^[A-Z]{3}$");
    private static final Pattern REASON_CODE = Pattern.compile("^[A-Z0-9]+(_[A-Z0-9]+)*$");

    public record RubricCheck(
            String id,
            int weight,
            boolean mechanical,
            long minValue,
            long maxValue,
            String description) {}

    public record Rubric(int threshold, int maxRounds, List<RubricCheck> checks) {}

    public record SpendDecisionRecord(
            String cardId,
            String eventId,
            String currency,
            String reasonCode,
            long amountMinor,
            long retryAfterSeconds,
            long ledgerResidualMinor) {}

    public record VerifyResult(
            int score,
            boolean passed,
            List<String> failedChecks,
            List<String> humanEscalations) {}

    public record RepairLoopResult(
            SpendDecisionRecord finalRecord,
            int initialScore,
            int finalScore,
            int rounds,
            boolean passed,
            List<String> appliedFixes,
            List<String> humanEscalations) {}

    private VerifyAndRepairEngine() {}

    public static Rubric loadRubric(Path rubricPath) {
        if (rubricPath == null || !Files.isRegularFile(rubricPath)) {
            throw new IllegalArgumentException("Rubric file not found: " + rubricPath);
        }
        String raw;
        try {
            raw = Files.readString(rubricPath, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Failed to read rubric file: " + rubricPath, ex);
        }
        Map<String, Object> root = MiniJson.parseObject(raw);
        int threshold = toInt(root.get("threshold"), "threshold");
        int maxRounds = toInt(root.get("maxRounds"), "maxRounds");
        if (threshold < 0 || threshold > 100) {
            throw new IllegalArgumentException("Rubric threshold must be in [0, 100]");
        }
        if (maxRounds < 1 || maxRounds > 10) {
            throw new IllegalArgumentException("Rubric maxRounds must be in [1, 10]");
        }
        Object rawChecks = root.get("checks");
        if (!(rawChecks instanceof List<?> list) || list.isEmpty()) {
            throw new IllegalArgumentException("Rubric checks must be a non-empty JSON array");
        }
        List<RubricCheck> checks = new ArrayList<>();
        int totalWeight = 0;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("Each rubric check must be a JSON object");
            }
            String id = requireString(map.get("id"), "check.id");
            int weight = toInt(map.get("weight"), "check.weight");
            boolean mechanical = Boolean.TRUE.equals(map.get("mechanical"));
            long minVal = map.get("minValue") instanceof Number n ? n.longValue() : 0L;
            long maxVal = map.get("maxValue") instanceof Number n ? n.longValue() : 0L;
            String desc = map.get("description") instanceof String s ? s : "";
            totalWeight += weight;
            checks.add(new RubricCheck(id, weight, mechanical, minVal, maxVal, desc));
        }
        if (totalWeight != 100) {
            throw new IllegalArgumentException("Rubric check weights must sum to 100, got " + totalWeight);
        }
        return new Rubric(threshold, maxRounds, List.copyOf(checks));
    }

    public static VerifyResult verify(SpendDecisionRecord record, Rubric rubric) {
        if (record == null || rubric == null) {
            throw new IllegalArgumentException("record and rubric are required");
        }
        int score = 0;
        List<String> failed = new ArrayList<>();
        List<String> escalations = new ArrayList<>();
        for (RubricCheck check : rubric.checks()) {
            boolean ok = evaluateCheck(record, check);
            if (ok) {
                score += check.weight();
            } else {
                failed.add(check.id());
                if (!check.mechanical()) {
                    escalations.add(check.id());
                }
            }
        }
        return new VerifyResult(score, score >= rubric.threshold(), List.copyOf(failed), List.copyOf(escalations));
    }

    public static RepairLoopResult verifyAndRepair(
            SpendDecisionRecord record,
            Rubric rubric,
            Path ledgerPath) {
        VerifyResult initial = verify(record, rubric);
        SpendDecisionRecord current = record;
        List<String> allFixes = new ArrayList<>();
        List<String> latestEscalations = initial.humanEscalations();
        int finalScore = initial.score();
        boolean passed = initial.passed();
        int roundsUsed = 0;

        if (passed) {
            roundsUsed = 1;
            appendLedger(ledgerPath, 1, initial.score(), initial.score(), true, List.of(), initial.humanEscalations());
            return new RepairLoopResult(current, initial.score(), finalScore, roundsUsed, true, List.of(), latestEscalations);
        }

        for (int round = 1; round <= rubric.maxRounds(); round++) {
            roundsUsed = round;
            VerifyResult before = verify(current, rubric);
            List<String> roundFixes = new ArrayList<>();
            current = applyMechanicalFixes(current, rubric, before.failedChecks(), roundFixes);
            VerifyResult after = verify(current, rubric);
            allFixes.addAll(roundFixes);
            finalScore = after.score();
            passed = after.passed();
            latestEscalations = after.humanEscalations();
            appendLedger(ledgerPath, round, before.score(), after.score(), passed, roundFixes, latestEscalations);
            if (passed || roundFixes.isEmpty()) {
                break;
            }
        }
        return new RepairLoopResult(
                current,
                initial.score(),
                finalScore,
                roundsUsed,
                passed,
                List.copyOf(allFixes),
                List.copyOf(latestEscalations));
    }

    private static boolean evaluateCheck(SpendDecisionRecord r, RubricCheck check) {
        return switch (check.id()) {
            case "currency_iso_format" -> r.currency() != null && ISO_CURRENCY.matcher(r.currency()).matches();
            case "reason_code_format" -> r.reasonCode() != null && REASON_CODE.matcher(r.reasonCode()).matches();
            case "event_id_present" -> r.eventId() != null && !r.eventId().isBlank();
            case "retry_after_bounds" -> r.retryAfterSeconds() >= check.minValue()
                    && r.retryAfterSeconds() <= check.maxValue();
            case "ledger_balanced" -> r.ledgerResidualMinor() == 0L;
            default -> false;
        };
    }

    private static SpendDecisionRecord applyMechanicalFixes(
            SpendDecisionRecord r,
            Rubric rubric,
            List<String> failedChecks,
            List<String> applied) {
        String eventId = r.eventId();
        String currency = r.currency();
        String reason = r.reasonCode();
        long retryAfter = r.retryAfterSeconds();

        for (RubricCheck check : rubric.checks()) {
            if (!check.mechanical() || !failedChecks.contains(check.id())) {
                continue;
            }
            switch (check.id()) {
                case "currency_iso_format" -> {
                    if (currency != null) {
                        String norm = currency.trim().toUpperCase(Locale.ROOT);
                        if (ISO_CURRENCY.matcher(norm).matches() && !norm.equals(currency)) {
                            currency = norm;
                            applied.add("normalized_currency");
                        }
                    }
                }
                case "reason_code_format" -> {
                    if (reason != null) {
                        String norm = reason.trim()
                                .toUpperCase(Locale.ROOT)
                                .replaceAll("[^A-Z0-9]+", "_")
                                .replaceAll("^_+|_+$", "");
                        if (REASON_CODE.matcher(norm).matches() && !norm.equals(reason)) {
                            reason = norm;
                            applied.add("normalized_reason_code");
                        }
                    }
                }
                case "event_id_present" -> {
                    eventId = "evt-" + shortSha256(r.cardId() + "|" + currency + "|" + r.amountMinor());
                    applied.add("derived_event_id");
                }
                case "retry_after_bounds" -> {
                    long clamped = Math.max(check.minValue(), Math.min(check.maxValue(), retryAfter));
                    if (clamped != retryAfter) {
                        retryAfter = clamped;
                        applied.add("clamped_retry_after");
                    }
                }
                default -> {}
            }
        }
        return new SpendDecisionRecord(r.cardId(), eventId, currency, reason, r.amountMinor(), retryAfter, r.ledgerResidualMinor());
    }

    private static void appendLedger(
            Path ledgerPath,
            int round,
            int scoreBefore,
            int scoreAfter,
            boolean passed,
            List<String> fixes,
            List<String> escalations) {
        if (ledgerPath == null) {
            return;
        }
        String line = "{"
                + "\"round\":" + round + ","
                + "\"scoreBefore\":" + scoreBefore + ","
                + "\"scoreAfter\":" + scoreAfter + ","
                + "\"passed\":" + passed + ","
                + "\"appliedFixes\":" + toJsonArray(fixes) + ","
                + "\"humanEscalations\":" + toJsonArray(escalations)
                + "}\n";
        try {
            if (ledgerPath.getParent() != null) {
                Files.createDirectories(ledgerPath.getParent());
            }
            Files.writeString(
                    ledgerPath,
                    line,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to append verify-repair ledger: " + ledgerPath, ex);
        }
    }

    private static String toJsonArray(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(MiniJson.quote(items.get(i)));
        }
        return sb.append(']').toString();
    }

    private static String shortSha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 12);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static int toInt(Object val, String name) {
        if (!(val instanceof Number n)) {
            throw new IllegalArgumentException("Expected integer for '" + name + "'");
        }
        return n.intValue();
    }

    private static String requireString(Object val, String name) {
        if (!(val instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("Expected non-blank string for '" + name + "'");
        }
        return s.trim();
    }

    public static void main(String[] args) {
        Path rubricPath = args.length > 0 ? Path.of(args[0]) : Path.of("rubric.json");
        Path ledgerPath = args.length > 1 ? Path.of(args[1]) : Path.of("target/verify_repair_ledger.jsonl");
        Rubric rubric = loadRubric(rubricPath);
        SpendDecisionRecord broken = new SpendDecisionRecord("card-101", "", " eur ", "ok-approved ", 2500L, 999L, 0L);
        RepairLoopResult res = verifyAndRepair(broken, rubric, ledgerPath);
        System.out.printf(
                "verify_repair before=%d/100 after=%d/100 rounds=%d passed=%s fixes=%s escalations=%s ledger=%s%n",
                res.initialScore(),
                res.finalScore(),
                res.rounds(),
                res.passed(),
                res.appliedFixes(),
                res.humanEscalations(),
                ledgerPath);
    }
}
