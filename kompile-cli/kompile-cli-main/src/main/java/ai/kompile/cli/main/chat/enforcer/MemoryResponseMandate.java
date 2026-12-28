/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.agent.SubagentDelegationGuard;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic turn-end mandate: every response to the user must be preceded, in the same
 * turn, by a successful recall from Kompile's {@code memory} tool.
 *
 * <p>On by default — a project opts out with {@code /enforcer memory off} or
 * {@code enforcer_config set field=memory_before_response value=false}, both of which persist
 * {@link EnforcerConfig#isMemoryBeforeResponse()}. A missing config file means ON.</p>
 *
 * <p>Enforcement points, all sharing this class:</p>
 * <ul>
 *   <li>the agentic chat loop, for native models and for every vendor route whose tool calls
 *       stream back through the provider listener (Claude Code, OpenCode serve, Codex, Gemini);</li>
 *   <li>emulated passthrough, from the vendor's parsed tool-use stream;</li>
 *   <li>Claude Code's own {@code Stop} hook ({@link MemoryResponseHook}), which holds the turn
 *       open inside Claude Code itself, so raw passthrough is covered too.</li>
 * </ul>
 *
 * <p>When the agent tries to finish without a successful recall, the turn stays open and the
 * agent is told to recall and then answer again. Corrections are bounded; this never depends
 * on an LLM judge.</p>
 */
public final class MemoryResponseMandate {

    /** Kompile's memory tool id. */
    public static final String MEMORY_TOOL = "memory";
    public static final int DEFAULT_MAX_CORRECTIONS = 2;
    public static final int HARD_MAX_CORRECTIONS = 4;
    /** Prefix of every correction, so a transcript reader can tell them from user prompts. */
    public static final String MARKER = "[kompile] MEMORY MANDATE";
    /** Section header of the per-turn directive inside the turn's {@code <memory_context>}. */
    public static final String TURN_DIRECTIVE_HEADER = "[Memory mandate]\n";
    static final String TURN_DIRECTIVE = "Call `memory` (action=recall query=<nonblank topic "
            + "relevant to this request>) FIRST and ALONE, and wait for its result before calling "
            + "Read, Edit, Write, bash, or any other tool (parallel tool calls batched in the same "
            + "turn as `memory` are blocked until recall completes; if `memory` is deferred, load it "
            + "via ToolSearch/activate_tools first, then run recall alone). A successful recall with "
            + "no matches counts. Save durable facts, decisions, or corrections separately "
            + "(action=save); saving does not satisfy this requirement. Without a successful recall "
            + "in this turn, your response is held back and you will be asked to give it again.";
    static final String DIRECT_TURN_DIRECTIVE = "Call `memory` with {\"action\":\"recall\",\"query\":\"<topic>\"} "
            + "FIRST and ALONE before calling other tools or answering (`memory` is already active — "
            + "do not call activate_tools to load it). A successful recall with no matches counts; "
            + "save durable facts separately with action='save'.";

    /**
     * Environment variable naming the file a provider's own tool gate reads (OpenCode's guard
     * plugin): {@code {"gate":true}} until the turn has a successful recall.
     */
    public static final String TOOL_GATE_STATE_ENV = "KOMPILE_MEMORY_MANDATE_STATE";

    private static final String CONTEXT_OPEN = "<memory_context>\n";
    private static final String CONTEXT_CLOSE = "</memory_context>";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectReader ARGUMENT_READER = MAPPER.reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    private MemoryResponseMandate() { }

    public enum Mode {
        /** Skips redundant tool recall when host task memory already matched or on short continuations. */
        SMART,
        /** Requires an explicit memory recall tool call on every turn. */
        EVERY_TURN;

        public static Mode parse(String value) {
            if (value == null || value.isBlank()) return SMART;
            String norm = value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            return "every_turn".equals(norm) ? EVERY_TURN : SMART;
        }
    }

    private static final Set<String> CONTINUATION_PHRASES = Set.of(
            "yes", "y", "ok", "okay", "sure", "yep", "yeah", "proceed", "continue", "go",
            "go ahead", "do it", "sounds good", "lgtm", "ship it", "next", "keep going",
            "proceed on all", "yes please", "run tests", "run the tests", "please proceed",
            "looks good", "approved", "confirm", "confirmed");

    /** Effective settings for a working directory. */
    public record Settings(boolean enabled, int maxCorrections, Mode mode) {
        public Settings {
            maxCorrections = Math.max(0, Math.min(HARD_MAX_CORRECTIONS, maxCorrections));
            mode = mode == null ? Mode.SMART : mode;
        }

        public Settings(boolean enabled, int maxCorrections) {
            this(enabled, maxCorrections, Mode.SMART);
        }

        public static Settings defaults() {
            return new Settings(true, DEFAULT_MAX_CORRECTIONS, Mode.SMART);
        }

        /**
         * Read the project's enforcer config, else the user-level one
         * ({@code ~/.kompile/config/enforcer-config.json}, an opt-out for every project).
         * No config file, or one that cannot be read, keeps the shipped default (ON): the
         * mandate is opt-out.
         */
        public static Settings load(Path workingDir) {
            EnforcerConfig project = workingDir == null ? null : EnforcerConfig.load(workingDir);
            return from(project != null ? project : EnforcerConfig.loadUser());
        }

        public static Settings from(EnforcerConfig config) {
            if (config == null) return defaults();
            return new Settings(config.isMemoryBeforeResponse(),
                    config.getMemoryBeforeResponseMaxCorrections(),
                    Mode.parse(config.getMemoryBeforeResponseMode()));
        }
    }

    /**
     * Whether {@code Mode.SMART} already satisfies this turn without forcing another tool recall:
     * either the host already delivered matching {@code [Task-relevant memories]} for this turn, or
     * the session already completed a recall and the user sent a brief continuation acknowledgement.
     */
    public static boolean isSmartSatisfied(String decoratedMessage, boolean recalledEarlierInSession) {
        if (hasHostTaskMemoryMatches(decoratedMessage)) return true;
        if (!recalledEarlierInSession) return false;
        return isShortContinuationPrompt(extractBareUserPrompt(decoratedMessage));
    }

    static boolean hasHostTaskMemoryMatches(String decoratedMessage) {
        if (decoratedMessage == null) return false;
        String bare = ReminderManager.stripReminderBlock(decoratedMessage);
        if (!bare.startsWith(CONTEXT_OPEN)) return false;
        int close = bare.indexOf(CONTEXT_CLOSE, CONTEXT_OPEN.length());
        if (close < 0) return false;
        String context = bare.substring(CONTEXT_OPEN.length(), close);
        int header = context.indexOf(ai.kompile.cli.main.chat.tools.MemoryTool.TASK_MEMORY_HEADER);
        if (header < 0) return false;
        String tail = context.substring(header + ai.kompile.cli.main.chat.tools.MemoryTool.TASK_MEMORY_HEADER.length());
        return tail.contains("Historical context; verify before relying on it.")
                && !tail.startsWith("No task-relevant typed memories")
                && !tail.startsWith("Host recall failed");
    }

    static boolean isShortContinuationPrompt(String prompt) {
        if (prompt == null) return false;
        String cleaned = prompt.trim()
                .replaceAll("^[\"'`\\s]+|[\"'`\\s.!?]+$", "")
                .replaceAll("\\s+", " ")
                .toLowerCase(Locale.ROOT);
        if (cleaned.isEmpty()) return false;
        return CONTINUATION_PHRASES.contains(cleaned);
    }

    private static String extractBareUserPrompt(String decoratedMessage) {
        if (decoratedMessage == null) return "";
        String bare = ReminderManager.stripReminderBlock(decoratedMessage);
        if (bare.startsWith(CONTEXT_OPEN)) {
            int close = bare.indexOf(CONTEXT_CLOSE, CONTEXT_OPEN.length());
            if (close >= 0) {
                return bare.substring(close + CONTEXT_CLOSE.length()).stripLeading();
            }
        }
        return bare;
    }

    /**
     * Whether {@code toolName} is Kompile's memory tool under any vendor's naming:
     * {@code memory}, {@code mcp__kompile__memory} (Claude Code, Codex),
     * {@code kompile_memory} (OpenCode), {@code mcp_kompile_memory} (Gemini).
     * {@code semantic_memory} and other memory-flavoured tools do not count.
     */
    public static boolean isMemoryTool(String toolName) {
        return MEMORY_TOOL.equals(kompileToolName(toolName));
    }

    /**
     * Whether this request is for Kompile's memory tool with an explicit {@code action=recall}
     * and a nonblank text query. The caller must independently verify that the tool succeeded.
     */
    public static boolean isRecall(String toolName, String serializedArgs) {
        if (!isRecallToolName(toolName) || serializedArgs == null) return false;
        try {
            return isRecallArguments(ARGUMENT_READER.readTree(serializedArgs));
        } catch (IOException malformed) {
            return false;
        }
    }

    private static boolean isRecallToolName(String toolName) {
        if (toolName == null) return false;
        return switch (toolName.trim().toLowerCase(Locale.ROOT)) {
            case MEMORY_TOOL, "mcp__kompile__memory", "kompile_memory", "mcp_kompile_memory" -> true;
            default -> false;
        };
    }

    private static boolean isRecallArguments(JsonNode arguments) {
        if (arguments == null || !arguments.isObject()) return false;
        String action = arguments.path("action").textValue();
        String query = arguments.path("query").textValue();
        return ("recall".equals(action) || "search".equals(action))
                && query != null && !query.isBlank();
    }

    /**
     * Whether a tool may run before the turn's successful recall: memory itself, the loaders an
     * agent needs to reach a deferred memory tool (Claude Code's {@code ToolSearch}, Kompile's
     * {@code activate_tools}), and draining coordination mail, which another mandate may be
     * holding every other tool for. Admission does not mean this call satisfies the mandate.
     */
    public static boolean passesToolGate(String toolName, String serializedArgs) {
        if (toolName == null) return false;
        String name = kompileToolName(toolName);
        return MEMORY_TOOL.equals(name) || "toolsearch".equals(name) || "activate_tools".equals(name)
                || CoordinationMessageMandate.isMailboxDrainCall(toolName, serializedArgs);
    }

    /** The refusal a tool call gets while the turn has no successful recall yet. */
    public static String toolGateRefusal(String toolName) {
        return toolGateRefusal(toolName, false);
    }

    /**
     * Tool-gate refusal tailored for whether {@code memory} is already active in the current
     * session's toolset (omits ToolSearch/activate_tools noise when memory is already loaded).
     */
    public static String toolGateRefusal(String toolName, boolean memoryAlreadyLoaded) {
        String loadHint = memoryAlreadyLoaded
                ? " (`memory` is already active — call it directly)."
                : " If `memory` is not loaded, load it first (ToolSearch select:mcp__kompile__memory, or activate_tools).";
        return MARKER + ": `" + toolName + "` was not run. Complete a successful `memory` recall "
                + "(action=recall query=<nonblank topic relevant to this request>) before retrying this tool "
                + "or answering the user. A successful recall with no matches counts; saving is separate "
                + "and does not count." + loadHint + " Then retry this call.";
    }

    /**
     * Atomically write the shared provider/MCP memory-gate file ({@code {"gate":true|false}}).
     * Providers such as OpenCode and Antigravity (agy) — and the Kompile MCP server they launch —
     * read this file to block non-memory tools until a recall succeeds in the current turn.
     */
    public static void writeToolGate(Path gateFile, boolean closed) throws IOException {
        if (gateFile == null) return;
        Path parent = gateFile.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path temp = Files.createTempFile(parent != null ? parent : Path.of("."),
                gateFile.getFileName().toString() + ".", ".tmp");
        try {
            Files.writeString(temp, "{\"gate\":" + closed + "}", StandardCharsets.UTF_8);
            try {
                Files.move(temp, gateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temp, gateFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * Whether {@code gateFile} currently holds {@code {"gate":true}}. Fails OPEN ({@code false})
     * when the path is missing, unreadable, or malformed so standalone sessions are never blocked.
     */
    public static boolean isToolGateClosed(Path gateFile) {
        if (gateFile == null || !Files.isRegularFile(gateFile)) return false;
        try {
            JsonNode state = MAPPER.readTree(Files.readString(gateFile, StandardCharsets.UTF_8));
            return state != null && state.isObject() && state.path("gate").asBoolean(false);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Evaluate the {@link #TOOL_GATE_STATE_ENV} file for a tool call arriving at Kompile's MCP
     * server. Returns a refusal message when the gate is closed and the tool is not admitted
     * ({@link #passesToolGate}); null when the call may proceed.
     */
    public static String evaluateToolGateFile(String gatePath, String toolName, String serializedArgs) {
        if (gatePath == null || gatePath.isBlank() || SubagentDelegationGuard.isSubagent()) return null;
        if (passesToolGate(toolName, serializedArgs)) return null;
        return isToolGateClosed(Path.of(gatePath)) ? toolGateRefusal(toolName) : null;
    }

    /**
     * Open the gate file immediately after a successful {@code memory(action=recall)} completes
     * inside Kompile's MCP server so a provider's very next tool call cannot race the host's
     * asynchronous event stream.
     */
    public static void clearToolGateFileOnRecall(String gatePath, String toolName,
                                                 String serializedArgs, boolean success) {
        if (!success || gatePath == null || gatePath.isBlank()) return;
        if (!isRecall(toolName, serializedArgs)) return;
        Path gateFile = Path.of(gatePath);
        if (!isToolGateClosed(gateFile)) return;
        try {
            writeToolGate(gateFile, false);
        } catch (IOException ignored) {
            // Host chat loop also opens the gate on tool completion.
        }
    }

    private static String kompileToolName(String toolName) {
        if (toolName == null) return "";
        String normalized = toolName.trim().toLowerCase(Locale.ROOT);
        int namespaced = normalized.lastIndexOf("__");
        if (namespaced >= 0 && namespaced + 2 < normalized.length()) {
            normalized = normalized.substring(namespaced + 2);
        }
        if (normalized.startsWith("mcp_kompile_")) {
            normalized = normalized.substring("mcp_kompile_".length());
        } else if (normalized.startsWith("kompile_")) {
            normalized = normalized.substring("kompile_".length());
        }
        return normalized;
    }

    /** Total memory tool calls in a per-tool-name tally (any vendor's naming). */
    public static int memoryCalls(Map<String, ? extends Number> countsByTool) {
        if (countsByTool == null) return 0;
        int total = 0;
        for (Map.Entry<String, ? extends Number> entry : countsByTool.entrySet()) {
            if (isMemoryTool(entry.getKey()) && entry.getValue() != null) total += entry.getValue().intValue();
        }
        return total;
    }

    /** The instruction fed back to an agent that tried to answer without a successful recall. */
    public static String correctionPrompt(int attempt, int maxCorrections) {
        return correctionPrompt(attempt, maxCorrections, false);
    }

    /** Correction prompt tailored for whether {@code memory} is already active in the session. */
    public static String correctionPrompt(int attempt, int maxCorrections, boolean memoryAlreadyLoaded) {
        String loadSentence = memoryAlreadyLoaded
                ? " (`memory` is already active — call it directly, do not call activate_tools).\n"
                : " If `memory` is not loaded, load it with ToolSearch or activate_tools first.\n";
        return MARKER + " (correction " + attempt + "/" + maxCorrections + "): you tried to end this "
                + "turn without a successful `memory` recall.\n"
                + "1. Complete a `memory` recall now (action=recall query=<nonblank topic relevant to this "
                + "request>). Wait for it to succeed; a successful no-match result counts. Saving durable "
                + "facts, decisions, or corrections (action=save) is separate and does not count."
                + loadSentence
                + "2. Then give your final response to the user again, complete — do not just say "
                + "you called memory.";
    }

    /**
     * The turn's message with the memory directive added as the last section of its
     * {@code <memory_context>} envelope (one is created when the turn has none). A leading
     * reminder block stays first; a message that already carries the directive is unchanged.
     * Asking up front lets the agent call memory before it answers, so the held-response
     * correction is the exception rather than the rule.
     */
    public static String withTurnDirective(String message) {
        return withTurnDirective(message, false);
    }

    /** Turn directive variant that omits ToolSearch/activate_tools instructions when memory is already active. */
    public static String withTurnDirective(String message, boolean memoryAlreadyLoaded) {
        if (message == null || message.isBlank()) return message;
        String request = ReminderManager.stripReminderBlock(message);
        String reminders = message.substring(0, message.length() - request.length());
        String directive = memoryAlreadyLoaded ? DIRECT_TURN_DIRECTIVE : TURN_DIRECTIVE;
        String section = TURN_DIRECTIVE_HEADER + directive + "\n";
        if (request.startsWith(CONTEXT_OPEN)) {
            int close = request.indexOf(CONTEXT_CLOSE, CONTEXT_OPEN.length());
            if (close >= 0) {
                String context = request.substring(0, close);
                if (context.contains(TURN_DIRECTIVE_HEADER)) return message;
                return reminders + context + (context.endsWith("\n") ? "" : "\n") + section
                        + request.substring(close);
            }
        }
        return reminders + CONTEXT_OPEN + section + CONTEXT_CLOSE + "\n\n" + request;
    }

    /** Shown to the user when the agent exhausted its corrections without a successful recall. */
    public static String exhaustedNotice(int maxCorrections) {
        return "memory mandate: the agent answered without a successful `memory` recall"
                + (maxCorrections > 0 ? " after " + maxCorrections + " correction(s)" : "")
                + " (opt out with /enforcer memory off)";
    }

    /**
     * Whether a Claude Code session transcript (JSONL) records both a valid recall and a matching
     * successful tool result after the last user prompt. Tool-result echoes and meta entries
     * are not prompts; sidechain (Claude subagent) entries are ignored altogether. A Kompile
     * correction that Claude Code records as a user entry counts as a prompt boundary.
     *
     * @throws IOException when the transcript cannot be read
     */
    public static boolean transcriptHasMemoryCallThisTurn(Path transcript) throws IOException {
        boolean recalled = false;
        Set<String> pendingRecalls = new HashSet<>();
        try (BufferedReader reader = Files.newBufferedReader(transcript, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode entry;
                try {
                    entry = MAPPER.readTree(line);
                } catch (IOException malformed) {
                    continue;
                }
                if (entry == null || !entry.isObject() || entry.path("isSidechain").asBoolean(false)) {
                    continue;
                }
                String type = entry.path("type").asText("");
                if ("user".equals(type) && isUserPrompt(entry)) {
                    recalled = false;
                    pendingRecalls.clear();
                    continue;
                }
                if (recalled) continue;
                JsonNode content = entry.path("message").path("content");
                if (!content.isArray()) continue;
                if ("assistant".equals(type)) {
                    for (JsonNode block : content) {
                        String id = block.path("id").textValue();
                        if ("tool_use".equals(block.path("type").asText()) && id != null && !id.isBlank()
                                && isRecallToolName(block.path("name").textValue())
                                && isRecallArguments(block.path("input"))) {
                            pendingRecalls.add(id);
                        }
                    }
                } else if ("user".equals(type)) {
                    for (JsonNode block : content) {
                        if (!"tool_result".equals(block.path("type").asText())
                                || !pendingRecalls.remove(block.path("tool_use_id").textValue())) continue;
                        JsonNode error = block.path("is_error");
                        // Claude may omit is_error on success. Do not inspect or require a match count.
                        if (error.isMissingNode() || (error.isBoolean() && !error.booleanValue())) {
                            recalled = true;
                            pendingRecalls.clear();
                            break;
                        }
                    }
                }
            }
        }
        return recalled;
    }

    /**
     * Whether the transcript satisfies the mandate under {@code settings}: always true when the
     * current turn completed a successful recall, and under {@link Mode#SMART} also true when the
     * current turn carried host-retrieved task memories or is a short continuation prompt after
     * an earlier successful recall in the same transcript.
     */
    public static boolean transcriptSatisfiesMandate(Path transcript, Settings settings) throws IOException {
        if (settings == null || !settings.enabled()) return true;
        if (settings.mode() == Mode.EVERY_TURN) {
            return transcriptHasMemoryCallThisTurn(transcript);
        }
        boolean recalledThisTurn = false;
        boolean recalledEarlierInSession = false;
        String lastPromptText = "";
        Set<String> pendingRecalls = new HashSet<>();
        try (BufferedReader reader = Files.newBufferedReader(transcript, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode entry;
                try {
                    entry = MAPPER.readTree(line);
                } catch (IOException malformed) {
                    continue;
                }
                if (entry == null || !entry.isObject() || entry.path("isSidechain").asBoolean(false)) {
                    continue;
                }
                String type = entry.path("type").asText("");
                if ("user".equals(type) && isUserPrompt(entry)) {
                    if (recalledThisTurn) recalledEarlierInSession = true;
                    recalledThisTurn = false;
                    pendingRecalls.clear();
                    lastPromptText = extractUserPromptText(entry);
                    continue;
                }
                if (recalledThisTurn) continue;
                JsonNode content = entry.path("message").path("content");
                if (!content.isArray()) continue;
                if ("assistant".equals(type)) {
                    for (JsonNode block : content) {
                        String id = block.path("id").textValue();
                        if ("tool_use".equals(block.path("type").asText()) && id != null && !id.isBlank()
                                && isRecallToolName(block.path("name").textValue())
                                && isRecallArguments(block.path("input"))) {
                            pendingRecalls.add(id);
                        }
                    }
                } else if ("user".equals(type)) {
                    for (JsonNode block : content) {
                        if (!"tool_result".equals(block.path("type").asText())
                                || !pendingRecalls.remove(block.path("tool_use_id").textValue())) continue;
                        JsonNode error = block.path("is_error");
                        if (error.isMissingNode() || (error.isBoolean() && !error.booleanValue())) {
                            recalledThisTurn = true;
                            pendingRecalls.clear();
                            break;
                        }
                    }
                }
            }
        }
        return recalledThisTurn || isSmartSatisfied(lastPromptText, recalledEarlierInSession);
    }

    private static String extractUserPromptText(JsonNode entry) {
        JsonNode content = entry.path("message").path("content");
        if (content.isTextual()) return content.asText("");
        if (!content.isArray()) return "";
        StringBuilder sb = new StringBuilder();
        for (JsonNode block : content) {
            if ("text".equals(block.path("type").asText(""))) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(block.path("text").asText(""));
            }
        }
        return sb.toString();
    }

    private static boolean isUserPrompt(JsonNode entry) {
        if (entry.path("isMeta").asBoolean(false) || entry.path("isCompactSummary").asBoolean(false)) {
            return false;
        }
        JsonNode content = entry.path("message").path("content");
        if (content.isTextual()) return !content.asText().isBlank();
        if (!content.isArray()) return false;
        boolean text = false;
        for (JsonNode block : content) {
            String blockType = block.path("type").asText("");
            if ("tool_result".equals(blockType)) return false;
            if ("text".equals(blockType) || "image".equals(blockType)) text = true;
        }
        return text;
    }
}
