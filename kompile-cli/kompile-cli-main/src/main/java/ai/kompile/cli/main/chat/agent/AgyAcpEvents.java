/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.agent.acp.AcpEvent;
import ai.kompile.cli.main.chat.PassthroughStreamParser;

import java.util.function.Consumer;

/** agy's ACP turn events as the {@link PassthroughStreamParser} events every CLI renderer takes. */
public final class AgyAcpEvents {

    private AgyAcpEvents() {}

    public static PassthroughStreamParser.PassthroughEvent toPassthrough(AcpEvent event) {
        if (event instanceof AcpEvent.Text text) {
            return new PassthroughStreamParser.TextChunk(text.text());
        }
        if (event instanceof AcpEvent.Thought thought) {
            return new PassthroughStreamParser.ThinkingChunk(thought.text());
        }
        if (event instanceof AcpEvent.ToolStarted tool) {
            return new PassthroughStreamParser.ToolUse(tool.toolCallId(), tool.name(), tool.input());
        }
        if (event instanceof AcpEvent.ToolUpdated tool) {
            return new PassthroughStreamParser.ToolUpdate(tool.toolCallId(), tool.name(), tool.input());
        }
        if (event instanceof AcpEvent.ToolOutput output) {
            return new PassthroughStreamParser.ToolOutput(output.toolCallId(), output.name(), output.output());
        }
        if (event instanceof AcpEvent.ToolFinished tool) {
            return new PassthroughStreamParser.ToolComplete(tool.toolCallId(), tool.name(), tool.output(),
                    tool.failed() ? 1 : 0, tool.failed());
        }
        if (event instanceof AcpEvent.TurnUsage usage) {
            return new PassthroughStreamParser.TurnComplete(usage.durationMs(), 0.0, 1, usage.inputTokens(),
                    usage.outputTokens(), usage.cacheReadTokens(), usage.cacheWriteTokens());
        }
        return null;
    }

    /** {@code target} fed with each ACP event's passthrough form; null stays null. */
    public static Consumer<AcpEvent> forwardingTo(Consumer<PassthroughStreamParser.PassthroughEvent> target) {
        return target == null ? null : event -> {
            PassthroughStreamParser.PassthroughEvent mapped = toPassthrough(event);
            if (mapped != null) target.accept(mapped);
        };
    }
}
