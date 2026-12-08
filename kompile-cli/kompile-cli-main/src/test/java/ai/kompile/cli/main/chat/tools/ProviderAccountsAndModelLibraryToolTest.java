/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.models.HuggingFaceModelLibrary;
import ai.kompile.cli.main.project.HybridPipelineRunner;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ProviderAccountsAndModelLibraryToolTest {
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    @TempDir
    Path tempDir;

    @Test
    void providerAccountsToolListsSwitchesAndRemovesWithoutExposingSecrets() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth.json"));
        store.putApiKey("openai", "primary", "sk-super-secret-primary-111", true);
        store.putApiKey("openai", "secondary", "sk-super-secret-secondary-222", false);

        ProviderAccountsTool tool = new ProviderAccountsTool(MAPPER, () -> store);
        ToolContext ctx = testContext();

        ToolResult listed = tool.execute(MAPPER.createObjectNode().put("action", "list"), ctx);
        assertFalse(listed.isError(), listed.getOutput());
        assertFalse(listed.getOutput().contains("sk-super-secret"), "raw secrets must never appear in output");
        JsonNode listJson = MAPPER.readTree(listed.getOutput());
        assertEquals(2, listJson.path("count").asInt());

        ToolResult switched = tool.execute(MAPPER.createObjectNode()
                .put("action", "switch")
                .put("provider", "openai")
                .put("credentialName", "secondary"), ctx);
        assertFalse(switched.isError(), switched.getOutput());
        assertEquals("secondary", MAPPER.readTree(switched.getOutput()).path("activeCredentialName").asText());

        ToolResult status = tool.execute(MAPPER.createObjectNode()
                .put("action", "status")
                .put("provider", "openai")
                .put("credentialName", "secondary"), ctx);
        assertFalse(status.isError(), status.getOutput());
        JsonNode statusJson = MAPPER.readTree(status.getOutput());
        assertTrue(statusJson.path("found").asBoolean());
        assertEquals("secondary", statusJson.path("activeCredentialName").asText());

        ToolResult removed = tool.execute(MAPPER.createObjectNode()
                .put("action", "remove")
                .put("provider", "openai")
                .put("credentialName", "primary"), ctx);
        assertFalse(removed.isError(), removed.getOutput());
        assertTrue(MAPPER.readTree(removed.getOutput()).path("removed").asBoolean());
        assertEquals(1, store.list("openai").size());
    }

    @Test
    void modelLibraryToolReportsStatusAndLocalInventoryCleanly() throws Exception {
        HuggingFaceModelLibrary library = new HuggingFaceModelLibrary(tempDir, tempDir);
        ModelLibraryTool tool = new ModelLibraryTool(MAPPER, () -> library);
        ToolContext ctx = testContext();

        ToolResult status = tool.execute(MAPPER.createObjectNode().put("action", "status"), ctx);
        assertFalse(status.isError(), status.getOutput());
        JsonNode statusJson = MAPPER.readTree(status.getOutput());
        assertTrue(statusJson.isObject());

        ToolResult list = tool.execute(MAPPER.createObjectNode().put("action", "list"), ctx);
        assertFalse(list.isError(), list.getOutput());
        assertTrue(MAPPER.readTree(list.getOutput()).isObject());

        ToolResult unknown = tool.execute(MAPPER.createObjectNode().put("action", "invalid_action"), ctx);
        assertTrue(unknown.isError());
    }

    @Test
    void hybridPipelineRunnerChainsLocalStageIntoChatStagePreservingRoutingOptions() throws Exception {
        UnifiedPipelineDefinition localStage = UnifiedPipelineDefinition.builder()
                .pipelineId("local-ocr")
                .kind(UnifiedPipelineDefinition.PipelineKind.GENERIC)
                .topology(UnifiedPipelineDefinition.ExecutionTopology.SEQUENCE)
                .pipelineSpec(Map.of(
                        "@class", "ai.kompile.pipelines.framework.runtime.pipeline.SequencePipeline",
                        "id", "local-ocr",
                        "steps", List.of()))
                .build();
        UnifiedPipelineDefinition chatStage = UnifiedPipelineDefinition.builder()
                .pipelineId("chat-refine")
                .kind(UnifiedPipelineDefinition.PipelineKind.LLM)
                .topology(UnifiedPipelineDefinition.ExecutionTopology.SEQUENCE)
                .processor(Map.of(
                        "type", "CHAT_MODEL",
                        "provider", "openai",
                        "modelId", "gpt-5.4",
                        "prompt", "Clean OCR"))
                .build();

        AtomicReference<Map<String, Object>> receivedChatInput = new AtomicReference<>();
        HybridPipelineRunner runner = new HybridPipelineRunner(
                (def, input, timeout) -> Map.of("markdown", "Raw OCR Page 1"),
                (root, def, input, progress, chunks, observer) -> {
                    receivedChatInput.set(input);
                    if (chunks != null) chunks.accept("Cleaned Page 1");
                    return "Cleaned Page 1";
                });

        StringBuilder streamed = new StringBuilder();
        Map<String, Object> result = runner.execute(
                tempDir,
                List.of(
                        new HybridPipelineRunner.Stage("ocr", localStage),
                        new HybridPipelineRunner.Stage("refine", chatStage)),
                Map.of(
                        "filePath", "page1.pdf",
                        "promptCacheKey", "novel-88",
                        "promptCacheRetention", "long",
                        "credentialName", "reader-acct"),
                Duration.ofMinutes(2),
                null,
                streamed::append,
                null);

        assertEquals("HYBRID", result.get("execution"));
        assertEquals("Cleaned Page 1", result.get("text"));
        assertEquals("Cleaned Page 1", streamed.toString());
        assertEquals("Raw OCR Page 1", receivedChatInput.get().get("text"));
        assertEquals("novel-88", receivedChatInput.get().get("promptCacheKey"));
        assertEquals("long", receivedChatInput.get().get("promptCacheRetention"));
        assertEquals("reader-acct", receivedChatInput.get().get("credentialName"));
    }

    private ToolContext testContext() {
        PermissionService permissions = new PermissionService();
        permissions.setUserOverride("provider_accounts", PermissionService.PermissionLevel.ALLOW);
        permissions.setUserOverride("model_library", PermissionService.PermissionLevel.ALLOW);
        return new ToolContext("test-agent",
                AgentConfig.builder("test-agent").enabledTools(Set.of("provider_accounts", "model_library")).build(),
                permissions, tempDir, new ToolRegistry(MAPPER));
    }
}
