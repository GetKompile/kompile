/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.harness;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Pluggable LLM turn backend for {@link HarnessRuntimeService}.
 *
 * <p>Production runs use {@link DirectLlmHarnessBackend}, which delegates straight to
 * {@link DirectLlmClient} (supporting Anthropic, OpenAI, Gemini, local-runtime, peer GPUs,
 * and passthrough routes). Tests and embedded hosts may supply a custom implementation.</p>
 */
public interface HarnessLlmBackend extends AutoCloseable {

    record TurnRequest(
            String sessionId,
            String userMessage,
            String systemPrompt,
            ArrayNode toolDefs,
            List<ToolCallResultInput> toolResults,
            String providerOverride,
            String modelOverride,
            String thinkingOverride,
            List<AttachmentInput> attachments,
            AtomicBoolean cancelSignal) {
    }

    interface StreamCallbacks {
        default void onTextDelta(String delta) {}
        default void onThinkingDelta(String delta) {}
    }

    /**
     * Outcome of one LLM round. Numeric usage/cost fields are {@code null} when not measured
     * by the underlying provider so unmeasured metrics are never fabricated as zero.
     */
    record TurnResult(
            String text,
            List<ToolCallOutput> toolCalls,
            boolean failed,
            boolean cancelled,
            String failureMessage,
            Long inputTokens,
            Long outputTokens,
            Long cacheReadTokens,
            Long cacheCreationTokens,
            Double vendorCostUsd) {

        public static TurnResult ok(String text, List<ToolCallOutput> toolCalls) {
            return new TurnResult(
                    text == null ? "" : text,
                    toolCalls == null ? List.of() : List.copyOf(toolCalls),
                    false, false, null,
                    null, null, null, null, null);
        }

        public static TurnResult error(String message) {
            return new TurnResult(
                    "", List.of(), true, false,
                    message == null ? "LLM request failed" : message,
                    null, null, null, null, null);
        }
    }

    TurnResult executeTurn(TurnRequest request, StreamCallbacks callbacks);

    default void clearSession(String sessionId) {
    }

    @Override
    default void close() {
    }

    /** Default production backend delegating to {@link DirectLlmClient}. */
    final class DirectLlmHarnessBackend implements HarnessLlmBackend {

        private final Path workDir;
        private final ObjectMapper mapper;
        private final Map<String, DirectLlmClient> clients = new ConcurrentHashMap<>();

        public DirectLlmHarnessBackend(Path workDir, ObjectMapper mapper) {
            this.workDir = workDir.toAbsolutePath().normalize();
            this.mapper = mapper;
        }

        @Override
        public TurnResult executeTurn(TurnRequest request, StreamCallbacks callbacks) {
            String key = (request.sessionId() == null || request.sessionId().isBlank()
                    ? "default" : request.sessionId())
                    + "|" + safe(request.providerOverride())
                    + "|" + safe(request.modelOverride())
                    + "|" + safe(request.thinkingOverride());

            DirectLlmClient client = clients.computeIfAbsent(key, ignored -> {
                ChatConfig cfg = ChatConfig.load();
                if (request.providerOverride() != null && !request.providerOverride().isBlank()) {
                    cfg.setProvider(request.providerOverride().trim());
                }
                if (request.modelOverride() != null && !request.modelOverride().isBlank()) {
                    cfg.setModel(request.modelOverride().trim());
                }
                if (request.thinkingOverride() != null && !request.thinkingOverride().isBlank()) {
                    cfg.setThinking(request.thinkingOverride().trim());
                }
                return new DirectLlmClient(cfg, mapper, workDir);
            });

            if (request.sessionId() != null && !request.sessionId().isBlank()) {
                client.setTranscriptSessionId(request.sessionId());
            }
            if (request.cancelSignal() != null) {
                client.setCancelSignal(request.cancelSignal());
            }
            Consumer<String> out = chunk -> {
                if (chunk != null && !chunk.isEmpty() && callbacks != null) {
                    callbacks.onTextDelta(chunk);
                }
            };
            Consumer<String> think = chunk -> {
                if (chunk != null && !chunk.isEmpty() && callbacks != null) {
                    callbacks.onThinkingDelta(chunk);
                }
            };
            client.setOutputConsumer(out);
            client.setThinkingConsumer(think);

            DirectLlmClient.StreamResult res = client.streamChat(
                    request.userMessage(),
                    request.systemPrompt(),
                    request.toolDefs() == null || request.toolDefs().isEmpty() ? null : request.toolDefs(),
                    request.toolResults(),
                    request.modelOverride(),
                    request.attachments() == null ? List.of() : request.attachments());

            boolean hasTokens = res.inputTokens > 0 || res.outputTokens > 0
                    || res.cacheReadTokens > 0 || res.cacheCreationTokens > 0;
            Long inTok = hasTokens ? res.inputTokens : null;
            Long outTok = hasTokens ? res.outputTokens : null;
            Long cacheRead = res.cacheReadTokens > 0 ? res.cacheReadTokens : null;
            Long cacheCreate = res.cacheCreationTokens > 0 ? res.cacheCreationTokens : null;
            Double costUsd = res.vendorCostUsd >= 0.0 ? res.vendorCostUsd : null;

            return new TurnResult(
                    res.text == null ? "" : res.text,
                    res.toolCalls == null ? List.of() : List.copyOf(res.toolCalls),
                    res.failed,
                    res.cancelled,
                    res.failureMessage,
                    inTok,
                    outTok,
                    cacheRead,
                    cacheCreate,
                    costUsd);
        }

        @Override
        public void clearSession(String sessionId) {
            if (sessionId == null || sessionId.isBlank()) return;
            String prefix = sessionId + "|";
            clients.entrySet().removeIf(entry -> {
                if (entry.getKey().startsWith(prefix)) {
                    try {
                        entry.getValue().close();
                    } catch (Exception ignored) {
                    }
                    return true;
                }
                return false;
            });
        }

        @Override
        public void close() {
            for (DirectLlmClient c : clients.values()) {
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
            clients.clear();
        }

        private static String safe(String s) {
            return s == null ? "" : s.trim();
        }
    }
}
