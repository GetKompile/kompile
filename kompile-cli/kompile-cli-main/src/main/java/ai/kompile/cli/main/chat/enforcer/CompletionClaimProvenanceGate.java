/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.enforcer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic, LLM-free evidence-carrying completion claim gate inspired by
 * arXiv:2612.44815 ("Understanding and Improving the Reliability of Completion Claims
 * in Agentic Program Repair") and arXiv:2612.44951.
 *
 * <p>Tracks per-turn file mutations alongside executed verification receipts (build/test
 * shell commands, {@code lsp action=check}, {@code build}, {@code test_milestone}, etc.)
 * keyed by an incrementing edit generation counter. If the model edits workspace files and
 * then claims verification/passing tests without at least one passing verification receipt
 * executed <em>after</em> the latest edit, the gate flags the missing provenance and can
 * hold the turn for a bounded correction pass.</p>
 */
public final class CompletionClaimProvenanceGate {

    public static final String MARKER = "[kompile] COMPLETION PROVENANCE GATE";
    public static final int DEFAULT_MAX_CORRECTIONS = 2;
    public static final int HARD_MAX_CORRECTIONS = 6;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Set<String> MUTATION_TOOLS = Set.of(
            "edit", "edit_batch", "edit_patch", "patch",
            "write", "write_file", "write_to_file",
            "edit_file", "replace_file_content", "multi_replace_file_content",
            "sed_file", "multiedit", "notebookedit", "apply_patch");

    private static final Set<String> DEDICATED_VERIFICATION_TOOLS = Set.of(
            "build", "test_milestone", "eval", "builtin_eval");

    private static final Set<String> SHELL_TOOLS = Set.of(
            "bash", "process", "run_command", "shell", "terminal");

    private static final List<String> SINGLE_PATH_FIELDS = List.of(
            "file_path", "path", "file", "notebook_path", "target_file", "TargetFile", "Path", "FilePath");

    /** Shell command patterns representing actual build/test/typecheck/lint verification runs. */
    private static final Pattern VERIFICATION_COMMAND_PATTERN = Pattern.compile(
            "(?i)(?:^|[;&|(\\s/])("
                    + "mvn|mvnw|gradle|gradlew|pytest|unittest|cargo\\s+(?:test|check|build|clippy)"
                    + "|npm\\s+(?:test|run\\s+(?:test|build|check|lint|typecheck))"
                    + "|pnpm\\s+(?:test|run\\s+(?:test|build|check|lint|typecheck))"
                    + "|yarn\\s+(?:test|build|check|lint|typecheck)"
                    + "|vitest|jest|mocha|playwright|go\\s+(?:test|vet|build)"
                    + "|ctest|cmake\\s+--build|make(?:\\s|$)|javac|tsc|eslint|ruff|mypy|pyright|flake8"
                    + "|rspec|dotnet\\s+(?:test|build)|phpunit|bazel\\s+(?:test|build)"
                    + "|pt_test_compile\\.sh|run_test_batch\\.sh|native_build\\.sh"
                    + ")(?:\\s|$|[;&|])");

    /** Affirmative completion/verification claims in assistant prose. */
    private static final Pattern COMPLETION_CLAIM_PATTERN = Pattern.compile(
            "(?i)\\b("
                    + "(?:all\\s+)?(?:unit\\s+|integration\\s+)?tests?\\s+(?:now\\s+)?(?:pass(?:ed|es|ing)?|are\\s+(?:green|passing))"
                    + "|build\\s+(?:is\\s+)?(?:green|clean|succeed(?:ed|s)|pass(?:ed|es|ing)?)"
                    + "|compiles?\\s+cleanly"
                    + "|(?:0|zero)\\s+(?:compile\\s+|test\\s+)?(?:errors?|failures?)"
                    + "|(?:suite|checks?)\\s+(?:is|are)\\s+(?:all\\s+)?(?:green|passing|clean)"
                    + "|all\\s+checks\\s+pass(?:ed|ing)?"
                    + "|verified\\s+(?:and\\s+)?(?:passing|green|clean|working)"
                    + "|(?:everything|all\\s+tests)\\s+(?:is|are)\\s+green"
                    + ")\\b");

    /** Negation or explicit caveat immediately preceding a claim phrase. */
    private static final Pattern HEDGED_PREFIX_PATTERN = Pattern.compile(
            "(?i)(?:\\b(?:not|no|never|without|unverified|haven't|have\\s+not|didn't|did\\s+not"
                    + "|cannot|can't|unable\\s+to|skip(?:ped|ping)?|need(?:s)?\\s+to|will\\s+verify"
                    + "|pending|before|until|if)\\b[^.!?\\n]{0,28})$");

    private CompletionClaimProvenanceGate() {
    }

    /** A single executed verification tool call and the edit generation it checked. */
    public record VerificationReceipt(
            String toolName,
            String targetSummary,
            boolean passed,
            long editGeneration) {
    }

    /** Deterministic turn-end assessment of completion-claim provenance. */
    public record Assessment(
            boolean needsEvidence,
            boolean hasCompletionClaim,
            Set<String> modifiedFiles,
            long currentEditGeneration,
            int passingPostEditReceipts,
            int stalePassingReceipts,
            int failingPostEditReceipts,
            String matchedClaimSnippet) {

        public static Assessment pass(
                boolean hasCompletionClaim,
                Set<String> modifiedFiles,
                long currentEditGeneration,
                int passingPostEditReceipts,
                int stalePassingReceipts,
                int failingPostEditReceipts,
                String matchedClaimSnippet) {
            return new Assessment(
                    false, hasCompletionClaim, modifiedFiles, currentEditGeneration,
                    passingPostEditReceipts, stalePassingReceipts, failingPostEditReceipts,
                    matchedClaimSnippet);
        }

        public static Assessment missingProvenance(
                Set<String> modifiedFiles,
                long currentEditGeneration,
                int stalePassingReceipts,
                int failingPostEditReceipts,
                String matchedClaimSnippet) {
            return new Assessment(
                    true, true, modifiedFiles, currentEditGeneration,
                    0, stalePassingReceipts, failingPostEditReceipts, matchedClaimSnippet);
        }
    }

    /** Thread-safe per-turn tracker of workspace edits and post-edit verification receipts. */
    public static final class Tracker {
        private long editGeneration;
        private final LinkedHashSet<String> modifiedFiles = new LinkedHashSet<>();
        private final List<VerificationReceipt> receipts = new ArrayList<>();

        public synchronized void resetForTurn() {
            editGeneration = 0L;
            modifiedFiles.clear();
            receipts.clear();
        }

        public synchronized void observeToolOutcome(
                String toolName, String rawArgs, boolean success, Path workingDirectory) {
            String canonical = JudgeToolPolicy.canonicalToolName(toolName);
            if (canonical.isBlank()) {
                return;
            }
            if (MUTATION_TOOLS.contains(canonical)) {
                if (success) {
                    editGeneration++;
                    extractTargetPaths(rawArgs, workingDirectory, modifiedFiles);
                }
                return;
            }
            String verificationSummary = classifyVerificationCall(canonical, rawArgs);
            if (verificationSummary != null) {
                receipts.add(new VerificationReceipt(canonical, verificationSummary, success, editGeneration));
            }
        }

        public synchronized boolean hasEdits() {
            return editGeneration > 0L;
        }

        public synchronized long editGeneration() {
            return editGeneration;
        }

        public synchronized Set<String> modifiedFiles() {
            return Collections.unmodifiableSet(new LinkedHashSet<>(modifiedFiles));
        }

        public synchronized List<VerificationReceipt> receipts() {
            return List.copyOf(receipts);
        }

        public synchronized boolean hasPostEditPassingVerification() {
            if (editGeneration <= 0L) {
                return true;
            }
            for (VerificationReceipt r : receipts) {
                if (r.passed() && r.editGeneration() == editGeneration) {
                    return true;
                }
            }
            return false;
        }

        synchronized Assessment evaluateLocked(String responseText) {
            String snippet = findCompletionClaimSnippet(responseText);
            boolean claimed = snippet != null;
            int passingCurrent = 0;
            int stalePassing = 0;
            int failingCurrent = 0;
            for (VerificationReceipt r : receipts) {
                if (r.editGeneration() == editGeneration) {
                    if (r.passed()) {
                        passingCurrent++;
                    } else {
                        failingCurrent++;
                    }
                } else if (r.passed() && r.editGeneration() < editGeneration) {
                    stalePassing++;
                }
            }
            Set<String> files = Collections.unmodifiableSet(new LinkedHashSet<>(modifiedFiles));
            if (editGeneration <= 0L || passingCurrent > 0 || !claimed) {
                return Assessment.pass(
                        claimed, files, editGeneration, passingCurrent, stalePassing, failingCurrent, snippet);
            }
            return Assessment.missingProvenance(
                    files, editGeneration, stalePassing, failingCurrent, snippet);
        }
    }

    public static Assessment evaluate(String responseText, Tracker tracker) {
        if (tracker == null) {
            return Assessment.pass(false, Set.of(), 0L, 0, 0, 0, null);
        }
        return tracker.evaluateLocked(responseText);
    }

    public static boolean containsCompletionClaim(String responseText) {
        return findCompletionClaimSnippet(responseText) != null;
    }

    public static String findCompletionClaimSnippet(String responseText) {
        if (responseText == null || responseText.isBlank()) {
            return null;
        }
        Matcher matcher = COMPLETION_CLAIM_PATTERN.matcher(responseText);
        while (matcher.find()) {
            int start = matcher.start();
            String prefix = responseText.substring(Math.max(0, start - 40), start);
            if (!HEDGED_PREFIX_PATTERN.matcher(prefix).find()) {
                return matcher.group(1).trim();
            }
        }
        return null;
    }

    public static String turnEndCorrectionPrompt(Assessment assessment, int attempt, int maxCorrections) {
        StringBuilder sb = new StringBuilder();
        sb.append(MARKER)
                .append(" (correction ").append(attempt).append('/').append(maxCorrections).append("): ")
                .append("STOP — your response claimed \"")
                .append(assessment.matchedClaimSnippet() == null ? "completion" : assessment.matchedClaimSnippet())
                .append("\" after modifying ")
                .append(assessment.modifiedFiles().isEmpty() ? "workspace files" : assessment.modifiedFiles().size() + " file(s)")
                .append(", but no passing post-edit verification receipt exists for edit generation #")
                .append(assessment.currentEditGeneration()).append(".\n");
        if (!assessment.modifiedFiles().isEmpty()) {
            sb.append("Modified files:\n");
            int shown = 0;
            for (String f : assessment.modifiedFiles()) {
                if (shown++ >= 8) {
                    sb.append("- ... (").append(assessment.modifiedFiles().size() - 8).append(" more)\n");
                    break;
                }
                sb.append("- ").append(f).append('\n');
            }
        }
        if (assessment.stalePassingReceipts() > 0) {
            sb.append("Note: ").append(assessment.stalePassingReceipts())
                    .append(" earlier verification pass(es) became STALE after a subsequent edit.\n");
        }
        if (assessment.failingPostEditReceipts() > 0) {
            sb.append("Note: ").append(assessment.failingPostEditReceipts())
                    .append(" post-edit verification run(s) FAILED.\n");
        }
        sb.append("\nRun a real verification command (e.g. unit tests, build, or `lsp action=check`) against the ")
                .append("current edits, or retract the unverified claim and explicitly report what was not verified.");
        return sb.toString();
    }

    public static String exhaustedNotice(int maxCorrections, Assessment assessment) {
        return "Unverified completion claim (\""
                + (assessment.matchedClaimSnippet() == null ? "completion" : assessment.matchedClaimSnippet())
                + "\") persisted after " + maxCorrections + " correction attempt(s) for "
                + assessment.modifiedFiles().size() + " modified file(s) without a passing post-edit receipt.";
    }

    static String classifyVerificationCall(String canonicalTool, String rawArgs) {
        if (DEDICATED_VERIFICATION_TOOLS.contains(canonicalTool)) {
            return canonicalTool;
        }
        String args = rawArgs == null ? "" : rawArgs;
        if ("lsp".equals(canonicalTool)) {
            String lower = args.toLowerCase(Locale.ROOT);
            if (lower.contains("\"action\":\"check\"") || lower.contains("\"action\": \"check\"")
                    || lower.contains("action=check")
                    || lower.contains("\"action\":\"diagnostics\"") || lower.contains("\"action\": \"diagnostics\"")) {
                return "lsp:check";
            }
            return null;
        }
        if (SHELL_TOOLS.contains(canonicalTool)) {
            String cmd = extractCommand(args);
            if (cmd != null && VERIFICATION_COMMAND_PATTERN.matcher(cmd).find()) {
                return canonicalTool + ":" + (cmd.length() > 100 ? cmd.substring(0, 100) + "..." : cmd);
            }
        }
        return null;
    }

    private static String extractCommand(String rawArgs) {
        if (rawArgs == null || rawArgs.isBlank()) {
            return null;
        }
        String trimmed = rawArgs.trim();
        if (trimmed.startsWith("{")) {
            try {
                JsonNode node = MAPPER.readTree(trimmed);
                for (String key : List.of("command", "CommandLine", "cmd")) {
                    JsonNode val = node.get(key);
                    if (val != null && val.isTextual() && !val.asText().isBlank()) {
                        return val.asText().trim();
                    }
                }
            } catch (Exception ignored) {
                // Fall back to raw text inspection
            }
        }
        return trimmed;
    }

    private static void extractTargetPaths(String rawArgs, Path workingDirectory, Set<String> sink) {
        int before = sink.size();
        if (rawArgs != null && rawArgs.trim().startsWith("{")) {
            try {
                JsonNode root = MAPPER.readTree(rawArgs);
                for (String key : SINGLE_PATH_FIELDS) {
                    JsonNode val = root.get(key);
                    if (val != null && val.isTextual() && !val.asText().isBlank()) {
                        sink.add(normalizePath(val.asText(), workingDirectory));
                    }
                }
                for (String arrayKey : List.of("edits", "patches", "files")) {
                    JsonNode arr = root.get(arrayKey);
                    if (arr != null && arr.isArray()) {
                        for (JsonNode entry : arr) {
                            if (entry.isTextual() && !entry.asText().isBlank()) {
                                sink.add(normalizePath(entry.asText(), workingDirectory));
                            } else if (entry.isObject()) {
                                for (String key : SINGLE_PATH_FIELDS) {
                                    JsonNode val = entry.get(key);
                                    if (val != null && val.isTextual() && !val.asText().isBlank()) {
                                        sink.add(normalizePath(val.asText(), workingDirectory));
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // Fall back to untargeted marker below
            }
        }
        if (sink.size() == before) {
            sink.add("<workspace-edit>");
        }
    }

    private static String normalizePath(String rawPath, Path workingDirectory) {
        try {
            Path p = Path.of(rawPath.trim());
            if (!p.isAbsolute() && workingDirectory != null) {
                p = workingDirectory.resolve(p);
            }
            return p.toAbsolutePath().normalize().toString();
        } catch (Exception ignored) {
            return rawPath.trim();
        }
    }
}
