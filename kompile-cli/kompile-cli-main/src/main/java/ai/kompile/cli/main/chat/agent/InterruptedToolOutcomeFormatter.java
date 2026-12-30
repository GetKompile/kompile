/*
 *   Copyright 2026 Kompile Inc.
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

package ai.kompile.cli.main.chat.agent;

import java.util.Locale;
import java.util.Set;

/**
 * Epistemic-honesty formatter for interrupted/dangling tool calls during conversation
 * replay and ledger recovery.
 *
 * <p>Grounded in <em>Tell Only What You Know: An Empirical Study of How Coding-Agent
 * Harnesses Report Interrupted Tool Calls</em> (arXiv:2612.46686): asserting that an
 * interrupted tool call was "cancelled before execution" without proof misleads resumed
 * models into repeating side-effecting actions (deployments, emails, file writes, shell
 * commands). Retaining the started call and explicitly reporting an unknown outcome with
 * inspect-before-retry guidance dramatically reduces accidental duplicate side effects.</p>
 */
public final class InterruptedToolOutcomeFormatter {

    /**
     * Tools verified to be strictly read-only (no filesystem, git, process, network-write,
     * memory-write, or external-channel side effects). Any tool outside this allowlist —
     * including unknown/custom MCP tools — is conservatively treated as potentially
     * side-effecting so recovery never encourages blind retries.
     */
    private static final Set<String> KNOWN_READ_ONLY_TOOLS = Set.of(
            "read",
            "read_batch",
            "read_file",
            "view_file",
            "grep",
            "grep_batch",
            "glob",
            "list",
            "list_dir",
            "todoread",
            "webfetch",
            "websearch",
            "fetch_result",
            "fetch_result_batch",
            "code_search",
            "code_graph",
            "graph_search",
            "knowledge_search",
            "knowledge_status",
            "rag_search",
            "semantic_memory",
            "transcript_search",
            "task_transcript",
            "diff_index",
            "file_activity",
            "file_context",
            "ask_graph_query",
            "ask_graph_verify",
            "ask_graph_explain",
            "ask_graph_explain_fused",
            "ask_graph_claim",
            "ask_graph_synthesize",
            "graph_reason",
            "graph_reasoning_query",
            "graph_centrality",
            "graph_aggregate",
            "graph_bayes",
            "graph_embeddings",
            "graph_psl",
            "graph_forecast",
            "graph_simulate",
            "list_resources",
            "read_resource",
            "mcp_tool_search",
            "tool_call_catalog",
            "cost",
            "insights"
    );

    private InterruptedToolOutcomeFormatter() {
    }

    /**
     * Normalize a tool name by stripping common MCP namespace prefixes
     * ({@code mcp_kompile_}, {@code mcp__kompile__}, {@code kompile:}) and lowercasing.
     */
    public static String normalizeToolName(String toolName) {
        if (toolName == null) {
            return "";
        }
        String normalized = toolName.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("mcp__kompile__")) {
            normalized = normalized.substring("mcp__kompile__".length());
        } else if (normalized.startsWith("mcp_kompile_")) {
            normalized = normalized.substring("mcp_kompile_".length());
        } else if (normalized.startsWith("kompile:")) {
            normalized = normalized.substring("kompile:".length());
        }
        return normalized;
    }

    /**
     * Returns {@code true} only when the tool is known to be strictly read-only.
     * Unknown or custom tools return {@code false} (fail-safe).
     */
    public static boolean isKnownReadOnlyTool(String toolName) {
        String normalized = normalizeToolName(toolName);
        return !normalized.isEmpty() && KNOWN_READ_ONLY_TOOLS.contains(normalized);
    }

    /**
     * Format a synthetic tool-result body for a dangling tool call whose execution was
     * interrupted by a stop, crash, restart, or compaction boundary before a result was
     * durably recorded. Reports strictly what the harness knows ({@code outcome=unknown})
     * without falsely asserting pre-execution cancellation.
     */
    public static String formatInterruptedUnknownOutcome(
            String toolName, String toolCallId, String recoveryContext) {
        String displayName = (toolName == null || toolName.isBlank()) ? "unknown_tool" : toolName.trim();
        String ctx = (recoveryContext == null || recoveryContext.isBlank())
                ? "session recovery"
                : recoveryContext.trim();
        String idSuffix = (toolCallId == null || toolCallId.isBlank())
                ? ""
                : " [call_id=" + toolCallId.trim() + "]";

        if (isKnownReadOnlyTool(displayName)) {
            return "[interrupted: outcome=unknown] Read-only tool call '" + displayName + "'" + idSuffix
                    + " was interrupted during " + ctx + " before a result was recorded. "
                    + "No result was captured; it is safe to re-run if still needed.";
        }
        return "[interrupted: outcome=unknown] Tool call '" + displayName + "'" + idSuffix
                + " was interrupted during " + ctx + " before a result was recorded. "
                + "This tool may have already executed side effects or may still be running. "
                + "Do NOT assume it failed or was cancelled before execution; inspect current "
                + "workspace, process, or external state before retrying.";
    }

    /**
     * Format a message ONLY when the harness holds direct proof that execution never started
     * (for example, an explicit pre-dispatch guard blocked the call before worker entry).
     */
    public static String formatConfirmedPreDispatchCancellation(String toolName, String reason) {
        String displayName = (toolName == null || toolName.isBlank()) ? "unknown_tool" : toolName.trim();
        String suffix = (reason == null || reason.isBlank()) ? "" : " (" + reason.trim() + ")";
        return "[cancelled: pre-dispatch] Tool call '" + displayName
                + "' was confirmed cancelled before execution started" + suffix + ".";
    }
}
