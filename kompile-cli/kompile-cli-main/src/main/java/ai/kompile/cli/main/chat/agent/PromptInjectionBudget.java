/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.OptionalDouble;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects local model capacity (parameter scale + effective context window), right-sizes
 * harness-injected prompt sections for small/compact local models so they are not overwhelmed
 * by multi-thousand-token coding essays, and produces a transparent per-turn report telling
 * the user what the harness detected, injected, trimmed, or warns about.
 */
public final class PromptInjectionBudget {

    /** Concise coding prompt used for tiny local models ({@code <= 4B}) instead of the full 3.8k-char coder essay. */
    public static final String COMPACT_LOCAL_CODER_PROMPT =
            "You are a concise, helpful software engineering assistant. "
                    + "Answer the user's request directly and briefly. "
                    + "Only call tools when needed to inspect or edit files, run commands, or search code; "
                    + "read files before editing and keep changes minimal.";

    /**
     * Compact 1-2 line tool-navigation hint appended for {@link Profile#COMPACT_SMALL} models when
     * AGENTS.md/KompileToolGuidance is omitted so tiny models still know how to use core memory
     * and load additional tool groups via {@code activate_tools}.
     */
    public static String compactToolNavigationHint(
            boolean hasMemory, boolean hasActivateTools, List<String> availableGroups) {
        StringBuilder sb = new StringBuilder();
        if (hasMemory) {
            sb.append("Use memory(action='recall', query='<topic>') to check saved context and "
                    + "memory(action='save', ...) for durable facts.");
        }
        if (hasActivateTools && availableGroups != null && !availableGroups.isEmpty()) {
            if (!sb.isEmpty()) sb.append(" ");
            sb.append("Need more tools (e.g. build, lsp, web)? Call activate_tools(action='activate', group='")
                    .append(String.join("|", availableGroups))
                    .append("') or pass a tool name.");
        }
        return sb.toString();
    }

    public static final int SMALL_LOCAL_MEMORY_CONTEXT_CHARS = 800;
    public static final int MEDIUM_LOCAL_MEMORY_CONTEXT_CHARS = 2_000;
    public static final int MEDIUM_LOCAL_PROJECT_CONTEXT_CHARS = 4_000;
    public static final long SMALL_LOCAL_TOOL_COMPACTION_THRESHOLD_TOKENS = 1_000L;
    public static final long MEDIUM_LOCAL_TOOL_COMPACTION_THRESHOLD_TOKENS = 2_000L;
    public static final double HIGH_OVERHEAD_WARN_PERCENT = 20.0d;
    public static final double SMALL_MODEL_WARN_TOKENS = 2_500.0d;

    private static final Pattern PARAM_BILLIONS_PATTERN =
            Pattern.compile("(?i)(?:^|[^a-z0-9])(\\d+(?:\\.\\d+)?)\\s*b(?:$|[^a-z0-9])");

    private PromptInjectionBudget() {
    }

    public enum Profile {
        COMPACT_SMALL("compact-small"),
        COMPACT_MEDIUM("compact-medium"),
        STANDARD("standard");

        private final String wireName;

        Profile(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    public record Policy(
            Profile profile,
            double parameterBillions,
            int contextWindow,
            boolean localRoute,
            boolean useCompactCoderPrompt,
            int maxProjectContextChars,
            int maxMemoryContextChars,
            long toolCompactionThresholdTokens) {

        public boolean isCompact() {
            return profile != Profile.STANDARD;
        }
    }

    public record SystemPromptAssembly(
            String prompt,
            long baseTokens,
            long baseSavedTokens,
            long projectTokens,
            long projectOmittedTokens,
            boolean usedCompactCoderPrompt,
            boolean omittedProjectContext,
            boolean trimmedProjectContext) {
    }

    public record Report(
            String model,
            String provider,
            Profile profile,
            double parameterBillions,
            int contextWindow,
            boolean localRoute,
            long baseSystemTokens,
            long projectContextTokens,
            long projectContextOmittedTokens,
            long toolTokens,
            int toolCount,
            boolean toolsCompacted,
            long toolsSavedTokens,
            long memoryTokens,
            long reminderTokens,
            long totalInjectedTokens,
            double percentOfWindow,
            List<String> adjustments,
            List<String> warnings) {

        public String severity() {
            return warnings.isEmpty() ? "info" : "warning";
        }

        /** Surface a note whenever local model sizing is active, anything was trimmed, or overhead is high. */
        public boolean shouldNotifyUser() {
            return localRoute || !adjustments.isEmpty() || !warnings.isEmpty();
        }

        /** Stable key so consecutive identical turns do not spam duplicate CLI notices. */
        public String dedupSignature() {
            return model + "|" + provider + "|" + profile.wireName() + "|" + contextWindow
                    + "|" + baseSystemTokens + "|" + projectContextTokens + "|" + toolCount
                    + "|" + toolsCompacted + "|" + (memoryTokens > 0) + "|" + (reminderTokens > 0)
                    + "|" + adjustments.size() + "|" + warnings.size();
        }

        public String summaryLine() {
            StringBuilder sb = new StringBuilder();
            sb.append("Prompt context");
            if (model != null && !model.isBlank()) {
                sb.append(" · ").append(model);
            }
            List<String> qualifiers = new ArrayList<>();
            if (parameterBillions > 0.0d) {
                qualifiers.add("~" + formatBillions(parameterBillions) + "B");
            }
            if (contextWindow > 0) {
                qualifiers.add(formatWindow(contextWindow) + " ctx");
            }
            if (!qualifiers.isEmpty()) {
                sb.append(" (").append(String.join(", ", qualifiers)).append(")");
            }
            sb.append(": injected ~").append(formatTokens(totalInjectedTokens)).append(" tok");
            if (contextWindow > 0) {
                sb.append(String.format(Locale.ROOT, " (%.1f%%)", percentOfWindow));
            }
            List<String> parts = new ArrayList<>();
            if (baseSystemTokens > 0) parts.add("system " + formatTokens(baseSystemTokens));
            if (projectContextTokens > 0) parts.add("project/skills " + formatTokens(projectContextTokens));
            if (toolTokens > 0) {
                parts.add("tools " + formatTokens(toolTokens) + " (" + toolCount
                        + (toolsCompacted ? " compacted" : "") + ")");
            }
            if (memoryTokens > 0) parts.add("memory " + formatTokens(memoryTokens));
            if (reminderTokens > 0) parts.add("reminders " + formatTokens(reminderTokens));
            if (!parts.isEmpty()) {
                sb.append(" [").append(String.join(", ", parts)).append("]");
            }
            if (!adjustments.isEmpty()) {
                sb.append(" · ").append(String.join("; ", adjustments));
            }
            if (!warnings.isEmpty()) {
                sb.append(" · Warning: ").append(String.join("; ", warnings));
            }
            return sb.toString();
        }

        public ObjectNode toJson(ObjectMapper mapper) {
            ObjectNode root = mapper.createObjectNode();
            root.put("model", model == null ? "" : model);
            root.put("provider", provider == null ? "" : provider);
            root.put("profile", profile.wireName());
            if (parameterBillions > 0.0d) {
                root.put("parameterBillions", parameterBillions);
            }
            root.put("contextWindow", contextWindow);
            root.put("localRoute", localRoute);
            root.put("severity", severity());
            root.put("summary", summaryLine());

            ObjectNode sections = root.putObject("sections");
            sections.put("systemTokens", baseSystemTokens);
            sections.put("projectTokens", projectContextTokens);
            sections.put("projectOmittedTokens", projectContextOmittedTokens);
            sections.put("toolTokens", toolTokens);
            sections.put("toolCount", toolCount);
            sections.put("toolsCompacted", toolsCompacted);
            sections.put("toolsSavedTokens", toolsSavedTokens);
            sections.put("memoryTokens", memoryTokens);
            sections.put("reminderTokens", reminderTokens);
            sections.put("totalInjectedTokens", totalInjectedTokens);
            sections.put("percentOfWindow", Math.round(percentOfWindow * 10.0d) / 10.0d);

            ArrayNode adj = root.putArray("adjustments");
            for (String item : adjustments) {
                adj.add(item);
            }
            ArrayNode warn = root.putArray("warnings");
            for (String item : warnings) {
                warn.add(item);
            }
            return root;
        }
    }

    /** Parse parameter scale in billions from a model identifier (e.g. {@code lfm2.5-1.2b-instruct} -> {@code 1.2}). */
    public static OptionalDouble parseParameterBillions(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return OptionalDouble.empty();
        }
        Matcher m = PARAM_BILLIONS_PATTERN.matcher(modelId);
        double found = -1.0d;
        while (m.find()) {
            try {
                double val = Double.parseDouble(m.group(1));
                if (val > 0.0d && val <= 1000.0d) {
                    found = val;
                }
            } catch (NumberFormatException ignored) {
                // ignore non-numeric captures
            }
        }
        return found > 0.0d ? OptionalDouble.of(found) : OptionalDouble.empty();
    }

    /** Resolve the active prompt-injection policy for a route/model/window combination. */
    public static Policy resolvePolicy(boolean localRoute, String modelId, int contextWindow) {
        double paramsB = parseParameterBillions(modelId).orElse(0.0d);
        if (localRoute) {
            boolean tinyByParams = paramsB > 0.0d && paramsB <= 4.0d;
            boolean tinyByWindow = contextWindow > 0 && contextWindow <= 8_192;
            if (tinyByParams || tinyByWindow) {
                return new Policy(
                        Profile.COMPACT_SMALL,
                        paramsB,
                        contextWindow,
                        true,
                        true,
                        0,
                        SMALL_LOCAL_MEMORY_CONTEXT_CHARS,
                        SMALL_LOCAL_TOOL_COMPACTION_THRESHOLD_TOKENS);
            }
            boolean mediumByParams = paramsB > 4.0d && paramsB <= 14.0d;
            boolean mediumByWindow = contextWindow > 0 && contextWindow <= 32_768;
            if (mediumByParams || mediumByWindow) {
                return new Policy(
                        Profile.COMPACT_MEDIUM,
                        paramsB,
                        contextWindow,
                        true,
                        false,
                        MEDIUM_LOCAL_PROJECT_CONTEXT_CHARS,
                        MEDIUM_LOCAL_MEMORY_CONTEXT_CHARS,
                        MEDIUM_LOCAL_TOOL_COMPACTION_THRESHOLD_TOKENS);
            }
            return new Policy(
                    Profile.STANDARD,
                    paramsB,
                    contextWindow,
                    true,
                    false,
                    Integer.MAX_VALUE,
                    MEDIUM_LOCAL_MEMORY_CONTEXT_CHARS,
                    MEDIUM_LOCAL_TOOL_COMPACTION_THRESHOLD_TOKENS);
        }
        return new Policy(
                Profile.STANDARD,
                paramsB,
                contextWindow,
                false,
                false,
                Integer.MAX_VALUE,
                Integer.MAX_VALUE,
                Long.MAX_VALUE);
    }

    /** Memory context character cap for a local serving model. */
    public static int memoryBudgetChars(String modelId, int contextWindow) {
        return resolvePolicy(true, modelId, contextWindow).maxMemoryContextChars();
    }

    /** Estimate token count using the same ceil(chars/4) convention as {@link LocalContextInventory}. */
    public static long estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        return (text.length() + 3L) / 4L;
    }

    /** Extract the injected {@code <memory_context>...</memory_context>} slice from an outbound user turn, if present. */
    public static String extractXmlBlock(String text, String openTag, String closeTag) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        while (cursor < text.length()) {
            int start = text.indexOf(openTag, cursor);
            if (start < 0) {
                break;
            }
            int end = text.indexOf(closeTag, start + openTag.length());
            if (end < 0) {
                out.append(text, start, text.length());
                break;
            }
            out.append(text, start, end + closeTag.length());
            cursor = end + closeTag.length();
        }
        return out.toString();
    }

    public static Report buildReport(
            String model,
            String provider,
            Policy policy,
            SystemPromptAssembly systemAssembly,
            long rawToolTokens,
            long effectiveToolTokens,
            int toolCount,
            boolean toolsCompacted,
            String outboundUserMessage) {
        String memBlock = extractXmlBlock(outboundUserMessage, "<memory_context>", "</memory_context>");
        String remBlock = extractXmlBlock(outboundUserMessage, "<kompile_reminders>", "</kompile_reminders>");
        long memoryTokens = estimateTokens(memBlock);
        long reminderTokens = estimateTokens(remBlock);

        long baseTokens = systemAssembly == null ? 0L : systemAssembly.baseTokens();
        long projectTokens = systemAssembly == null ? 0L : systemAssembly.projectTokens();
        long projectOmitted = systemAssembly == null ? 0L : systemAssembly.projectOmittedTokens();
        long toolsSaved = Math.max(0L, rawToolTokens - effectiveToolTokens);
        long total = baseTokens + projectTokens + effectiveToolTokens + memoryTokens + reminderTokens;
        int window = policy.contextWindow();
        double pct = window > 0 ? (total * 100.0d) / window : 0.0d;

        List<String> adjustments = new ArrayList<>();
        String scaleLabel = policy.parameterBillions() > 0.0d
                ? "~" + formatBillions(policy.parameterBillions()) + "B local model"
                : (window > 0 ? formatWindow(window) + " local model" : "local model");

        if (systemAssembly != null && systemAssembly.usedCompactCoderPrompt()) {
            adjustments.add("used compact coding prompt for " + scaleLabel
                    + (systemAssembly.baseSavedTokens() > 0
                    ? " (-" + formatTokens(systemAssembly.baseSavedTokens()) + " tok)" : ""));
        }
        if (systemAssembly != null && systemAssembly.omittedProjectContext() && projectOmitted > 0) {
            adjustments.add("omitted AGENTS.md/skills (-" + formatTokens(projectOmitted)
                    + " tok) for " + scaleLabel);
        } else if (systemAssembly != null && systemAssembly.trimmedProjectContext() && projectOmitted > 0) {
            adjustments.add("trimmed AGENTS.md/skills (-" + formatTokens(projectOmitted)
                    + " tok) for " + scaleLabel);
        }
        if (toolsCompacted && toolsSaved > 0) {
            adjustments.add("compacted " + toolCount + " tool schemas (-" + formatTokens(toolsSaved) + " tok)");
        }
        if (policy.localRoute() && memoryTokens > 0 && policy.maxMemoryContextChars() < Integer.MAX_VALUE) {
            adjustments.add("capped <memory_context> to " + policy.maxMemoryContextChars() + " chars");
        }

        List<String> warnings = new ArrayList<>();
        if (window > 0 && pct >= HIGH_OVERHEAD_WARN_PERCENT) {
            warnings.add(String.format(Locale.ROOT,
                    "injected prompt uses %.1f%% of %s context window", pct, formatWindow(window)));
        }
        if (policy.profile() == Profile.COMPACT_SMALL && total > SMALL_MODEL_WARN_TOKENS) {
            warnings.add("~" + formatTokens(total) + " injected tokens may still crowd a " + scaleLabel
                    + " (consider disabling unused MCP tools/reminders or using a larger model)");
        }

        return new Report(
                model,
                provider,
                policy.profile(),
                policy.parameterBillions(),
                window,
                policy.localRoute(),
                baseTokens,
                projectTokens,
                projectOmitted,
                effectiveToolTokens,
                toolCount,
                toolsCompacted,
                toolsSaved,
                memoryTokens,
                reminderTokens,
                total,
                pct,
                List.copyOf(adjustments),
                List.copyOf(warnings));
    }

    private static String formatBillions(double b) {
        if (Math.abs(b - Math.rint(b)) < 0.05d) {
            return Long.toString(Math.round(b));
        }
        return String.format(Locale.ROOT, "%.1f", b);
    }

    private static String formatWindow(int tokens) {
        if (tokens >= 1_000_000 && tokens % 1_000_000 == 0) {
            return (tokens / 1_000_000) + "M";
        }
        if (tokens >= 1024 && tokens % 1024 == 0) {
            return (tokens / 1024) + "k";
        }
        if (tokens >= 1000) {
            return String.format(Locale.ROOT, "%.0fk", tokens / 1000.0d);
        }
        return Integer.toString(tokens);
    }

    private static String formatTokens(long tokens) {
        if (tokens >= 10_000) {
            return String.format(Locale.ROOT, "%.1fk", tokens / 1000.0d);
        }
        return Long.toString(tokens);
    }
}
