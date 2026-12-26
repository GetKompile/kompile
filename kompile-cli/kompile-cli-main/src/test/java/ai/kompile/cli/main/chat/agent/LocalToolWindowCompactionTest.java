/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class LocalToolWindowCompactionTest {

    @TempDir
    Path workingDirectory;

    @Test
    void adaptToolDefinitionsCompactsVerboseSchemasEvenOnLargeLocalWindows() {
        ObjectMapper mapper = JsonUtils.standardMapper();
        AgenticChatLoop loop = new AgenticChatLoop(
                null, mapper, new ToolRegistry(mapper), new PermissionService(),
                new AgentRegistry(), workingDirectory, null, null);

        ArrayNode verboseTools = mapper.createArrayNode();
        String longProse = "Detailed operational manual explaining every edge case and fallback rule. ".repeat(15);
        for (int i = 0; i < 16; i++) {
            ObjectNode tool = verboseTools.addObject();
            tool.put("name", "tool_" + i);
            tool.put("description", longProse);
            ObjectNode schema = tool.putObject("input_schema");
            schema.put("type", "object");
            ObjectNode props = schema.putObject("properties");
            props.putObject("path").put("type", "string").put("description", longProse);
        }

        ArrayNode compacted = loop.adaptToolDefinitionsForLocalWindow(verboseTools, "You are a coder.");

        assertNotSame(verboseTools, compacted,
                "verbose tool schemas (>2000 tokens) must be compacted even when window > 8192");
        assertTrue(compacted.toString().length() < verboseTools.toString().length() / 2,
                "compacted schemas should be significantly smaller");
        assertEquals("tool_0", compacted.get(0).path("name").asText());
        assertTrue(compacted.get(0).path("description").asText().length() <= 120);

        ArrayNode tinyTools = mapper.createArrayNode();
        tinyTools.addObject().put("name", "read").put("description", "Read a file.");
        assertSame(tinyTools, loop.adaptToolDefinitionsForLocalWindow(tinyTools, "You are a coder."),
                "compact tool schemas under threshold should remain untouched on large windows");
    }

    @Test
    void compactToolDefinitionsTrimsDirectCamelCaseInputSchemaAndPreservesCuratedHints() {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ToolRegistry registry = new ToolRegistry(mapper);
        registry.register(new ai.kompile.cli.main.chat.tools.MemoryTool());
        registry.register(new ai.kompile.cli.main.chat.tools.ActivateToolsTool(registry.getDynamicToolManager()));
        registry.register(new ai.kompile.cli.main.chat.tools.ReadTool());
        registry.register(new ai.kompile.cli.main.chat.tools.BuildTool());

        AgentConfig coder = new AgentRegistry().getDefault();
        ArrayNode rawDirect = registry.buildProgressiveDirectToolDefinitions(coder);
        var hints = registry.compactHintsForAgent(coder);

        ArrayNode compacted = AgenticChatLoop.compactToolDefinitionsForTightWindow(rawDirect, 120, 64, hints);

        var memoryDef = java.util.stream.StreamSupport.stream(compacted.spliterator(), false)
                .filter(n -> "memory".equals(n.path("name").asText()))
                .findFirst().orElseThrow();
        // Curated compactHint keeps recall/save visible even under tight-window compaction
        assertTrue(memoryDef.path("description").asText().contains("recall"), memoryDef.path("description").asText());
        assertTrue(memoryDef.path("description").asText().contains("save"), memoryDef.path("description").asText());
        // Direct camelCase inputSchema parameter descriptions must actually be trimmed (regression for input_schema bug)
        String fileParamDesc = memoryDef.path("inputSchema").path("properties").path("file").path("description").asText();
        assertTrue(fileParamDesc.length() <= 64, "inputSchema param description must be trimmed: " + fileParamDesc);

        var activateDef = java.util.stream.StreamSupport.stream(compacted.spliterator(), false)
                .filter(n -> "activate_tools".equals(n.path("name").asText()))
                .findFirst().orElseThrow();
        assertTrue(activateDef.path("description").asText().contains("build"),
                "activate_tools hint must still list available groups: " + activateDef.path("description").asText());
        assertTrue(activateDef.path("inputSchema").path("properties").path("group").has("enum"),
                "activate_tools group enum must be preserved");
    }

    @Test
    void settledLiveUsageDoesNotTriggerTrailingZeroUsageRecord() {
        ObjectMapper mapper = JsonUtils.standardMapper();
        List<long[]> recordedCalls = new ArrayList<>();
        ChatSessionMetrics spyMetrics = new ChatSessionMetrics("usage-test") {
            @Override
            public void recordTokenUsage(long input, long output, long cacheRead, long cacheCreation) {
                recordedCalls.add(new long[]{input, output, cacheRead, cacheCreation});
                super.recordTokenUsage(input, output, cacheRead, cacheCreation);
            }
        };

        DirectLlmClient liveUsageClient = new DirectLlmClient(
                new ChatConfig("kompile-local", null, "lfm2.5-1.2b-instruct", "http://127.0.0.1:18090"),
                mapper) {
            @Override
            public StreamResult streamChat(
                    String userMessage,
                    String systemPrompt,
                    ArrayNode toolDefs,
                    List<ToolCallResultInput> toolResults,
                    String modelOverride,
                    List<AttachmentInput> attachments) {
                ProviderActivityListener listener = getProviderActivityListener();
                if (listener != null) {
                    listener.onTokenUsage(128, 24, 0, 0);
                }
                Consumer<String> output = getOutputConsumer();
                if (output != null) {
                    output.accept("Hello!");
                }
                StreamResult out = new StreamResult();
                out.text = "Hello!";
                out.inputTokens = 128;
                out.outputTokens = 24;
                return out;
            }
        };

        AgenticChatLoop loop = new AgenticChatLoop(
                null, mapper, new ToolRegistry(mapper), new PermissionService(),
                new AgentRegistry(), workingDirectory, liveUsageClient, null);
        loop.setSessionMetrics(spyMetrics);
        loop.setMemoryMandateAllowed(false);

        String reply = loop.chat("hi", "usage-guard-" + UUID.randomUUID(), "coder", "default", false);

        assertEquals("Hello!", reply);
        assertEquals(1, recordedCalls.size(),
                "already-reported turn usage must not emit a trailing 0/0 remainder call");
        assertArrayEquals(new long[]{128, 24, 0, 0}, recordedCalls.get(0));
    }

    @Test
    void rejectsOversizedSingleInputBeforeCallingLocalRunner() {
        ObjectMapper mapper = JsonUtils.standardMapper();
        List<String> calledPrompts = new ArrayList<>();
        ChatConfig localConfig = new ChatConfig("kompile-local", null, "qwen3-4b", "http://127.0.0.1:18090");
        localConfig.setContextWindowTokens(2048);

        DirectLlmClient spyClient = new DirectLlmClient(localConfig, mapper) {
            @Override
            public StreamResult streamChat(
                    String userMessage,
                    String systemPrompt,
                    ArrayNode toolDefs,
                    List<ToolCallResultInput> toolResults,
                    String modelOverride,
                    List<AttachmentInput> attachments) {
                calledPrompts.add(userMessage);
                StreamResult out = new StreamResult();
                out.text = "should not run";
                return out;
            }
        };

        AgenticChatLoop loop = new AgenticChatLoop(
                null, mapper, new ToolRegistry(mapper), new PermissionService(),
                new AgentRegistry(), workingDirectory, spyClient, null);
        loop.setMemoryMandateAllowed(false);

        String hugeInput = "word ".repeat(3000); // ~3750 tokens > 2048 context window
        AgenticChatLoop.ProviderChatFailure failure = assertThrows(
                AgenticChatLoop.ProviderChatFailure.class,
                () -> loop.chat(hugeInput, "oversize-" + UUID.randomUUID(), "coder", "default", false));

        assertEquals(ai.kompile.cli.main.chat.config.FailureKind.CONTEXT_OVERFLOW, failure.failureKind());
        assertTrue(failure.getMessage().contains("too long"), failure.getMessage());
        assertTrue(calledPrompts.isEmpty(), "oversized input must fail fast before calling local runner");
    }

    @Test
    void localForceCompactFallsBackToDeterministicDigestAndEmitsCompactionEvent() {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig localConfig = new ChatConfig("kompile-local", null, "qwen3-4b", "http://127.0.0.1:18090");
        localConfig.setContextWindowTokens(4096);

        DirectLlmClient failingSummarizerClient = new DirectLlmClient(localConfig, mapper) {
            @Override
            public StreamResult streamOneShot(String prompt, String systemPrompt, String modelOverride) {
                StreamResult failed = new StreamResult();
                failed.failed = true;
                failed.text = "";
                return failed;
            }
        };

        AgenticChatLoop loop = new AgenticChatLoop(
                null, mapper, new ToolRegistry(mapper), new PermissionService(),
                new AgentRegistry(), workingDirectory, failingSummarizerClient, null);
        List<AgenticChatLoop.CompactionEvent> emitted = new ArrayList<>();
        loop.setCompactionEventListener(emitted::add);
        loop.configureConversationSession("local-compact-" + UUID.randomUUID());

        List<ai.kompile.cli.main.chat.ChatHistory.Turn> turns = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            turns.add(new ai.kompile.cli.main.chat.ChatHistory.Turn(
                    "user", "User turn " + i + ": " + "detailed context about module ".repeat(40)));
            turns.add(new ai.kompile.cli.main.chat.ChatHistory.Turn(
                    "assistant", "Assistant turn " + i + ": " + "detailed implementation notes ".repeat(40)));
        }
        loop.restoreHistory(turns);

        AgenticChatLoop.ForceCompactResult res = loop.forceCompact(null);
        assertTrue(res.isSuccess(), "local /compact must succeed via deterministic fallback: " + res.getMessage());
        assertTrue(res.isUsedFallback(), "should report deterministic fallback when local summarizer fails");
        assertTrue(res.getTokensAfter() < res.getTokensBefore(),
                "compacted tokens must shrink: " + res.getTokensBefore() + " -> " + res.getTokensAfter());
        assertEquals(1, emitted.size(), "must emit compaction event for web/CLI listeners");
        assertEquals(res.getTokensBefore(), emitted.get(0).tokensBefore());
        assertEquals(res.getTokensAfter(), emitted.get(0).tokensAfter());
        assertTrue(emitted.get(0).usedFallback());
    }
}
