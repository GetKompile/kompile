/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.mcp;

import ai.kompile.cli.common.metrics.ModelUsageEvent;
import ai.kompile.cli.common.metrics.ModelUsageScope;
import ai.kompile.cli.common.metrics.ToolInvocationContext;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.tools.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 7 wiring: every tool execution runs with a {@link ModelUsageScope} open, so
 * provider-reported usage recorded by an in-process {@link ChatSessionMetrics} during
 * the tool (subagent chat loops, model-backed guards) lands on the invocation.
 */
class McpStdioCommandModelUsageScopeTest {

    private ToolInvocationContext ctx(String invocationId) {
        return new ToolInvocationContext(invocationId, "sess-1",
                ToolInvocationContext.PROVENANCE_TRANSCRIPT_RESOLVED,
                null, "req-1", null, "srv-1", "task", "task", "worker", "mcp-stdio",
                System.currentTimeMillis());
    }

    @Test
    void inProcessModelUsageDuringExecutionLandsInTheSink() {
        List<ModelUsageEvent> sink = new ArrayList<>();
        ToolResult result = McpStdioCommand.executeWithUsageScope(ctx("inv-1"), sink, () -> {
            ChatSessionMetrics metrics = new ChatSessionMetrics("child-1");
            metrics.setProvider("anthropic");
            metrics.setModel("claude-x");
            metrics.recordTokenUsage(100, 50, 20, 5);
            return ToolResult.success("ok");
        });

        assertEquals(1, sink.size());
        ModelUsageEvent event = sink.get(0);
        assertEquals("inv-1", event.invocationId());
        assertEquals("anthropic", event.provider());
        assertEquals("claude-x", event.modelId());
        assertEquals(100L, event.inputTokens());
        assertEquals(50L, event.outputTokens());
        assertEquals(20L, event.cacheReadTokens());
        assertEquals(5L, event.cacheWriteTokens());
        assertEquals(ModelUsageEvent.UsageReporting.PROVIDER_REPORTED, event.reporting());
        assertEquals("ok", result.getOutput());
        assertEquals(0, ModelUsageScope.depth());
    }

    @Test
    void executionFailureStillKeepsCollectedEventsAndClearsTheScope() {
        List<ModelUsageEvent> sink = new ArrayList<>();
        assertThrows(IllegalStateException.class, () -> McpStdioCommand.executeWithUsageScope(
                ctx("inv-2"), sink, () -> {
                    ChatSessionMetrics metrics = new ChatSessionMetrics("child-2");
                    metrics.setProvider("openai");
                    metrics.setModel("gpt-x");
                    metrics.recordTokenUsage(10, 5, 0, 0);
                    throw new IllegalStateException("boom");
                }));

        assertEquals(1, sink.size());
        assertEquals(10L, sink.get(0).inputTokens());
        assertEquals(0, ModelUsageScope.depth());
    }

    @Test
    void nullContextIsAHarmlessNoOpWithNoLeakedScope() {
        List<ModelUsageEvent> sink = new ArrayList<>();
        ToolResult result = McpStdioCommand.executeWithUsageScope(
                null, sink, () -> ToolResult.success("ran"));

        assertTrue(sink.isEmpty());
        assertEquals(0, ModelUsageScope.depth());
        assertEquals("ran", result.getOutput());
    }
}
