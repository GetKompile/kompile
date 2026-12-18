/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.pipeline.PipelineMain;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class PipelineToolBatchAndMediaTest {

    private ObjectMapper mapper;
    private ToolContext context;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper().findAndRegisterModules();
        PermissionService permissions = new PermissionService();
        permissions.setUserOverride("pipeline", PermissionService.PermissionLevel.ALLOW);
        context = new ToolContext("pipeline-agent", AgentConfig.builder("pipeline-agent")
                .enabledTools(Set.of("pipeline")).build(), permissions, tempDir,
                new ToolRegistry(mapper));
    }

    @Test
    void capabilitiesAdvertiseMediaTemplatesAndBatchActions() throws Exception {
        PipelineTool tool = new PipelineTool(mapper, Runnable::run,
                (root, def, input, progress, chunks) -> "ok:" + input.get("prompt"));

        ToolResult result = tool.execute(mapper.createObjectNode().put("action", "capabilities"), context);
        assertFalse(result.isError(), result.getOutput());
        JsonNode json = mapper.readTree(result.getOutput());

        JsonNode templates = json.path("composition").path("defaultTemplates");
        assertTrue(templates.has("imageGeneration"));
        assertTrue(templates.has("audioGeneration"));
        assertTrue(templates.has("videoGeneration"));

        JsonNode contracts = json.path("inputContracts");
        assertTrue(contracts.has("IMAGE_GENERATION"));
        assertTrue(contracts.has("AUDIO_GENERATION"));
        assertTrue(contracts.has("VIDEO_GENERATION"));

        assertTrue(json.has("batchOffline"));
        List<String> actions = mapper.convertValue(json.get("actions"),
                mapper.getTypeFactory().constructCollectionType(List.class, String.class));
        assertTrue(actions.containsAll(List.of("batch_run", "batch_status", "batch_cancel", "batch_list")));
    }

    @Test
    void batchRunStatusListAndResumeWorkViaMcpTool() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        PipelineTool tool = new PipelineTool(mapper, Runnable::run,
                (root, d, input, progress, chunks) -> {
                    calls.incrementAndGet();
                    return "resp:" + input.get("text");
                });

        UnifiedPipelineDefinition def = UnifiedPipelineDefinition.builder()
                .pipelineId("chat-batch-test")
                .kind(UnifiedPipelineDefinition.PipelineKind.LLM)
                .topology(UnifiedPipelineDefinition.ExecutionTopology.SEQUENCE)
                .processor(Map.of(
                        "type", "CHAT_MODEL",
                        "provider", "custom",
                        "modelId", "configured-model",
                        "prompt", "Echo"))
                .build();
        ObjectNode createReq = mapper.createObjectNode().put("action", "create").put("expectedActiveVersion", 0);
        createReq.set("definition", mapper.valueToTree(def));
        ToolResult createRes = tool.execute(createReq, context);
        assertFalse(createRes.isError(), createRes.getOutput());

        ObjectNode runReq = mapper.createObjectNode()
                .put("action", "batch_run")
                .put("pipelineId", "chat-batch-test")
                .put("batchId", "mcp-batch-1")
                .put("wait", true);
        ArrayNode items = runReq.putArray("items");
        items.addObject().put("customId", "c1").putObject("input").put("text", "alpha");
        items.addObject().put("customId", "c2").putObject("input").put("text", "beta");

        ToolResult runRes = tool.execute(runReq, context);
        assertFalse(runRes.isError(), runRes.getOutput());
        JsonNode manifest = mapper.readTree(runRes.getOutput());
        assertEquals("COMPLETED", manifest.path("status").asText());
        assertEquals(2, manifest.path("completedItems").asInt());
        assertEquals(2, calls.get());
        assertTrue(Files.isRegularFile(Path.of(manifest.path("outputPath").asText())));

        ToolResult statusRes = tool.execute(mapper.createObjectNode()
                .put("action", "batch_status")
                .put("batchId", "mcp-batch-1"), context);
        assertFalse(statusRes.isError(), statusRes.getOutput());
        assertEquals("COMPLETED", mapper.readTree(statusRes.getOutput()).path("status").asText());

        ToolResult listRes = tool.execute(mapper.createObjectNode().put("action", "batch_list"), context);
        assertFalse(listRes.isError(), listRes.getOutput());
        assertEquals(1, mapper.readTree(listRes.getOutput()).size());

        runReq.put("resume", true);
        ToolResult resumeRes = tool.execute(runReq, context);
        assertFalse(resumeRes.isError(), resumeRes.getOutput());
        assertEquals(2, calls.get(), "Resumed batch must not re-run already-completed items");
    }

    @Test
    void pipelineCliRegistersBatchSubcommand() {
        CommandLine cli = new CommandLine(new PipelineMain());
        assertTrue(cli.getSubcommands().containsKey("batch"));
    }
}
