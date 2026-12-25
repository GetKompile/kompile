package ai.kompile.cli.main.chat.enforcer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.agent.SubagentDelegationGuard;
import ai.kompile.cli.main.coordination.CoordinationStateManager;

import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Path;

/** Pre-execution gate for provider-native tools, independent of optional judge rules. */
public final class ShellMandateHook {
    public static final String ARGUMENT = "--shell-mandate-hook";

    private ShellMandateHook() { }

    /** Environment the chat gives its provider process: the chat's coordination session id. */
    static final String CHAT_SESSION_ENV = "KOMPILE_PARENT_SESSION_ID";

    /** Claude Code's blocking hook exit code; stderr is returned to the agent. */
    public static int run(InputStream input, PrintStream error) {
        return run(input, error, System.getenv(CHAT_SESSION_ENV),
                SessionEnvironment.get(SubagentDelegationGuard.DEPTH_ENV));
    }

    static int run(InputStream input, PrintStream error, String chatSessionId) {
        return run(input, error, chatSessionId, null);
    }

    /**
     * {@link #run(InputStream, PrintStream)} for the chat {@code chatSessionId}: besides the shell
     * mandate, a native tool call is refused while that chat owes a reply to agent mail it took,
     * since native tools never pass the Kompile tool host where the mailbox mandate runs.
     */
    static int run(InputStream input, PrintStream error, String chatSessionId, String subagentDepth) {
        try {
            JsonNode event = new ObjectMapper().readTree(input);
            if (event == null || !event.isObject() || !event.path("tool_name").isTextual()
                    || !event.has("tool_input")) {
                error.println("[kompile] Shell mandate hook received an invalid tool event; refusing execution.");
                return 2;
            }
            String toolName = event.path("tool_name").asText();
            // Claude's native inter-agent messaging must route through Kompile's
            // edit coordinator; the hook denial teaches the replacement on every
            // attempt that still happens (the launch usually removes the tool).
            if ("SendMessage".equalsIgnoreCase(toolName)) {
                error.println("[kompile] " + SubagentDelegationGuard.sendMessageCorrection());
                return 2;
            }
            JsonNode args = event.get("tool_input");
            if (ShellMandatePolicy.isShellTool(toolName) && !runsNoCommand(toolName, args)
                    && (!args.isObject() || ShellMandatePolicy.extractCommandFromJson(args.toString()) == null)) {
                error.println("[kompile] Shell mandate hook cannot read the shell command; refusing execution.");
                return 2;
            }
            Path cwd = Path.of(event.path("cwd").asText(System.getProperty("user.dir")));
            EnforcerToolCallDecision decision = ShellMandatePolicy.evaluateFromSerializedArgs(
                    toolName, args.toString(), cwd);
            if (decision != null) {
                error.println("[kompile] " + decision.getCorrectionPrompt());
                return 2;
            }
            if (chatSessionId != null && !chatSessionId.isBlank()) {
                EnforcerToolCallDecision owed = CoordinationMessageMandate.evaluateOwedReplies(
                        toolName, args.toString(), CoordinationStateManager.owedRepliesIn(cwd, chatSessionId));
                if (owed != null) {
                    error.println("[kompile] " + owed.getCorrectionPrompt());
                    return 2;
                }
            }
            // Memory mandate: a turn's first action is a memory call.
            String memoryRefusal = MemoryResponseHook.preToolRefusal(
                    event, toolName, args.toString(), subagentDepth);
            if (memoryRefusal != null) {
                error.println(memoryRefusal);
                return 2;
            }
            // Failed-edit mandate: while any edit in this turn failed and has not yet succeeded,
            // block all unrelated operations until every failed edit is applied cleanly.
            EnforcerToolCallDecision failedEdit = FailedEditMandate.evaluateClaudeTranscript(
                    event, toolName, args.toString(), cwd);
            if (failedEdit != null) {
                error.println(failedEdit.getCorrectionPrompt());
                return 2;
            }
            return 0;
        } catch (Exception e) {
            error.println("[kompile] Shell mandate hook failed; refusing execution: " + e.getMessage());
            return 2;
        }
    }

    /**
     * The process tool only executes a command on {@code launch}; list/output/status/stream/kill/monitor
     * read or signal already-tracked processes and carry no command to check. Without an action the
     * call stays unreadable and fails closed.
     */
    private static boolean runsNoCommand(String toolName, JsonNode args) {
        if (!"process".equals(JudgeToolPolicy.canonicalToolName(toolName)) || !args.isObject()) {
            return false;
        }
        JsonNode action = args.get("action");
        return action != null && action.isTextual() && !action.asText().isBlank()
                && !"launch".equalsIgnoreCase(action.asText().trim());
    }
}
