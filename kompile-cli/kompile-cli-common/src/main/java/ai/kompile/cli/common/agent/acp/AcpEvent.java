/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

/**
 * What one Agent Client Protocol turn reports while it runs, independent of any renderer.
 * The CLI maps these to its passthrough events, the app to its SSE events.
 */
public sealed interface AcpEvent {

    /** A piece of the answer ({@code agent_message_chunk}). */
    record Text(String text) implements AcpEvent {}

    /** A piece of the model's reasoning ({@code agent_thought_chunk}). */
    record Thought(String text) implements AcpEvent {}

    /** A tool call began; {@code input} is its arguments as JSON, or empty. */
    record ToolStarted(String toolCallId, String name, String input) implements AcpEvent {}

    /** A running tool call reported updated name or arguments ({@code tool_call_update}). */
    record ToolUpdated(String toolCallId, String name, String input) implements AcpEvent {}

    /** A running tool call reported intermediate streaming output ({@code tool_call_update}). */
    record ToolOutput(String toolCallId, String name, String output) implements AcpEvent {}

    /** A tool call settled; {@code output} is what it returned, when the agent reports it. */
    record ToolFinished(String toolCallId, String name, String output, boolean failed) implements AcpEvent {}

    /**
     * The turn ended. Token counts are this turn's own: input excludes cached tokens, output
     * includes thought tokens.
     */
    record TurnUsage(long durationMs, long inputTokens, long outputTokens, long cacheReadTokens,
                     long cacheWriteTokens, long thoughtTokens) implements AcpEvent {}
}
