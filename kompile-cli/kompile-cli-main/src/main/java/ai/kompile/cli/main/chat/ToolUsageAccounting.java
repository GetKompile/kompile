package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.metrics.ModelUsageEvent;
import ai.kompile.cli.common.metrics.ModelUsageScope;
import ai.kompile.cli.common.metrics.ToolCallUsage;
import ai.kompile.cli.common.metrics.ToolInvocationContext;
import ai.kompile.cli.common.metrics.ToolUsageRecorder;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.mcp.stdio.StdioInvocationAccounting;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Per-call tool usage for transports other than the MCP stdio server (the in-chat tool loop,
 * the socket MCP session): the same {@link StdioInvocationAccounting} the stdio server uses, so
 * every transport writes one usage journal and model usage made inside a tool (a subagent's
 * requests, a model-backed guard) is charged to the call that caused it.
 */
public final class ToolUsageAccounting {
    private static volatile ToolUsageAccounting shared;

    private final StdioInvocationAccounting accounting;

    public ToolUsageAccounting(ToolUsageRecorder recorder) {
        this.accounting = new StdioInvocationAccounting(JsonUtils.standardMapper(), recorder);
    }

    /** Records into the usage journal the tool dashboards read ({@link ToolCallIndex}). */
    public static ToolUsageAccounting shared() {
        ToolUsageAccounting accounting = shared;
        if (accounting == null) {
            synchronized (ToolUsageAccounting.class) {
                if (shared == null) {
                    shared = new ToolUsageAccounting(new ToolUsageRecorder() {
                        @Override
                        public void record(ToolCallUsage usage) {
                            ToolCallIndex.getInstance().recordUsageDirect(usage);
                        }

                        @Override
                        public ObjectNode toJsonNode(ObjectMapper mapper) {
                            return null;
                        }
                    });
                }
                accounting = shared;
            }
        }
        return accounting;
    }

    /** True for Kompile's own MCP tools already accounted at the MCP server boundary. */
    public static boolean isKompileMcpTool(String toolName) {
        return toolName != null && (toolName.startsWith("mcp__kompile__")
                || toolName.startsWith("mcp_kompile_")
                || toolName.startsWith("kompile_"));
    }

    /** Parse a raw tool input string into a JsonNode for argument token measurement (never throws). */
    public static JsonNode parseArgumentsNode(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) return JsonUtils.standardMapper().createObjectNode();
        try {
            return JsonUtils.standardMapper().readTree(rawInput);
        } catch (Exception nonJson) {
            return JsonUtils.standardMapper().getNodeFactory().textNode(rawInput);
        }
    }

    /** Open accounting for one call; null when the call has no session to account it under. */
    public Invocation begin(String sessionId, String toolName, String agentName, String source,
                            JsonNode arguments, String clientRequestId) {
        if (sessionId == null || sessionId.isBlank() || toolName == null) return null;
        try {
            return new Invocation(accounting.begin(sessionId, null, toolName, toolName, agentName, source,
                    arguments, clientRequestId));
        } catch (RuntimeException unavailable) {
            return null; // accounting never blocks a tool
        }
    }

    /**
     * One call's accounting. {@link #open} makes it the innermost usage scope on the calling
     * thread; work handed to another thread carries it with {@link ModelUsageScope#bind}.
     */
    public final class Invocation {
        private final ToolInvocationContext context;
        private final List<ModelUsageEvent> events = Collections.synchronizedList(new ArrayList<>());
        private boolean open;
        private volatile boolean detached;
        private boolean finished;
        private volatile ToolCallUsage finalized;

        private Invocation(ToolInvocationContext context) {
            this.context = context;
        }

        public String invocationId() {
            return context.invocationId();
        }

        public ToolCallUsage finalizedUsage() {
            return finalized;
        }

        public void open() {
            if (open) return;
            ModelUsageScope.open(context.invocationId());
            open = true;
        }

        /** Close the scope this invocation opened (only that one) and keep what it collected. */
        public void close() {
            if (!open) return;
            open = false;
            events.addAll(ModelUsageScope.closeAndCollect());
        }

        /** The call went to the background; its response is an acknowledgement, not its result. */
        public void markDetached() {
            detached = true;
        }

        /** Finalize once; later calls are ignored. Never throws. Returns the finalized usage when written. */
        public ToolCallUsage finish(ToolResult result, ToolResult rawResult, ToolCallUsage.ExecutionOutcome outcome) {
            close();
            if (finished) return finalized;
            finished = true;
            long now = System.currentTimeMillis();
            if (detached && outcome == ToolCallUsage.ExecutionOutcome.EXECUTED) {
                finalized = accounting.finalizeBackgroundAcknowledgement(context, result, now);
                return finalized;
            }
            boolean cancelled = outcome == ToolCallUsage.ExecutionOutcome.CANCELLED;
            finalized = accounting.finalizeCall(context, result, rawResult, outcome,
                    cancelled ? ToolCallUsage.ResponseDisposition.SUPPRESSED
                            : ToolCallUsage.ResponseDisposition.DELIVERED,
                    result == null || result.isError(), now, List.copyOf(events));
            return finalized;
        }
    }
}
