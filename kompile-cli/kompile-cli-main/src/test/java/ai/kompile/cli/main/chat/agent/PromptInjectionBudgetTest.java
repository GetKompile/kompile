/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.exec.ExecJsonEvents;
import ai.kompile.cli.main.chat.exec.HeadlessRunEvent;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.core.llm.ModelContextWindows;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class PromptInjectionBudgetTest {

    @TempDir
    Path workingDirectory;

    @Test
    void detectsParameterScaleContextWindowAndPolicies() {
        assertEquals(1.2d, PromptInjectionBudget.parseParameterBillions("lfm2.5-1.2b-instruct").orElseThrow(), 1e-6);
        assertEquals(0.8d, PromptInjectionBudget.parseParameterBillions("qwen3.5-0.8b").orElseThrow(), 1e-6);
        assertEquals(8.0d, PromptInjectionBudget.parseParameterBillions("llama-3.1-8b-instant").orElseThrow(), 1e-6);
        assertTrue(PromptInjectionBudget.parseParameterBillions("claude-sonnet-4").isEmpty());

        assertEquals(32_768, ModelContextWindows.getContextWindow("lfm2.5-1.2b-instruct"));

        PromptInjectionBudget.Policy small = PromptInjectionBudget.resolvePolicy(true, "lfm2.5-1.2b-instruct", 32_768);
        assertEquals(PromptInjectionBudget.Profile.COMPACT_SMALL, small.profile());
        assertTrue(small.useCompactCoderPrompt());
        assertEquals(0, small.maxProjectContextChars());
        assertEquals(PromptInjectionBudget.SMALL_LOCAL_MEMORY_CONTEXT_CHARS, small.maxMemoryContextChars());

        PromptInjectionBudget.Policy medium = PromptInjectionBudget.resolvePolicy(true, "qwen2.5-coder-7b", 32_768);
        assertEquals(PromptInjectionBudget.Profile.COMPACT_MEDIUM, medium.profile());
        assertFalse(medium.useCompactCoderPrompt());
        assertEquals(PromptInjectionBudget.MEDIUM_LOCAL_PROJECT_CONTEXT_CHARS, medium.maxProjectContextChars());

        PromptInjectionBudget.Policy cloud = PromptInjectionBudget.resolvePolicy(false, "claude-sonnet-4", 200_000);
        assertEquals(PromptInjectionBudget.Profile.STANDARD, cloud.profile());
        assertEquals(Integer.MAX_VALUE, cloud.maxProjectContextChars());
    }

    @Test
    void smallLocalModelRightSizesCoderPromptAndEmitsPromptContextNotice() throws Exception {
        Files.writeString(workingDirectory.resolve("AGENTS.md"),
                "# Project Rules\n" + "Detailed repo architecture rule line.\n".repeat(200),
                StandardCharsets.UTF_8);

        ObjectMapper mapper = JsonUtils.standardMapper();
        AtomicReference<String> observedSystemPrompt = new AtomicReference<>();
        DirectLlmClient localClient = new DirectLlmClient(
                new ChatConfig("kompile-local", null, "lfm2.5-1.2b-instruct", "http://127.0.0.1:18099"),
                mapper) {
            @Override
            public StreamResult streamChat(
                    String userMessage,
                    String systemPrompt,
                    ArrayNode toolDefs,
                    List<ToolCallResultInput> toolResults,
                    String modelOverride,
                    List<AttachmentInput> attachments) {
                observedSystemPrompt.set(systemPrompt);
                StreamResult out = new StreamResult();
                out.text = "Ready!";
                out.inputTokens = 120;
                out.outputTokens = 4;
                return out;
            }
        };

        List<PromptInjectionBudget.Report> emitted = new ArrayList<>();
        AgenticChatLoop loop = new AgenticChatLoop(
                null, mapper, new ToolRegistry(mapper), new PermissionService(),
                new AgentRegistry(), workingDirectory, localClient, null);
        loop.setMemoryMandateAllowed(false);
        loop.setPromptContextListener(emitted::add);

        String reply = loop.chat(
                "<memory_context>\n[Persistent memory]\n- short rule\n</memory_context>\n\ntest",
                "prompt-budget-" + UUID.randomUUID(),
                "coder",
                "default",
                false);

        assertEquals("Ready!", reply);
        assertNotNull(observedSystemPrompt.get());
        assertTrue(observedSystemPrompt.get().contains(PromptInjectionBudget.COMPACT_LOCAL_CODER_PROMPT),
                "1.2B local model should receive compact coding prompt");
        assertFalse(observedSystemPrompt.get().contains("Progress Reports:"),
                "1.2B local model must not receive full multi-section coder essay");
        assertFalse(observedSystemPrompt.get().contains("Detailed repo architecture rule line"),
                "1.2B local model must omit large AGENTS.md instead of flooding Turn 1");

        assertEquals(1, emitted.size(), "prompt context report should be emitted once on Turn 1");
        PromptInjectionBudget.Report report = emitted.get(0);
        assertEquals("lfm2.5-1.2b-instruct", report.model());
        assertEquals(32_768, report.contextWindow());
        assertEquals(PromptInjectionBudget.Profile.COMPACT_SMALL, report.profile());
        assertTrue(report.projectContextOmittedTokens() > 1000);
        assertTrue(report.memoryTokens() > 0);
        assertTrue(report.adjustments().stream().anyMatch(a -> a.contains("compact coding prompt")),
                report.adjustments().toString());
        assertTrue(report.adjustments().stream().anyMatch(a -> a.contains("omitted AGENTS.md/skills")),
                report.adjustments().toString());

        // Verify JSONL wire serialization matches HeadlessRunEvent.PROMPT_CONTEXT contract
        String jsonLine = ExecJsonEvents.event(mapper,
                HeadlessRunEvent.promptContext("sess-1", report.toJson(mapper)));
        JsonNode parsed = mapper.readTree(jsonLine);
        assertEquals("prompt_context", parsed.path("type").asText());
        assertEquals("lfm2.5-1.2b-instruct", parsed.path("data").path("model").asText());
        assertEquals(32_768, parsed.path("data").path("contextWindow").asInt());
        assertTrue(parsed.path("data").path("summary").asText().contains("32k ctx"));
    }
}
