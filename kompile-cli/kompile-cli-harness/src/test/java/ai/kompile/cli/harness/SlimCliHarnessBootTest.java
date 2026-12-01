/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.harness;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.AmbientGardenTool;
import ai.kompile.cli.main.chat.tools.AmbientMemoryGardener;
import ai.kompile.cli.main.chat.tools.CodeGraphTool;
import ai.kompile.cli.main.chat.tools.FallbackKnowledgeStatusTool;
import ai.kompile.cli.main.chat.tools.SemanticMemoryEngine;
import ai.kompile.cli.main.chat.tools.SemanticMemoryTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolRegistryFactory;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.codeindex.CodeGraphLearningProvider;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.extensions.OptionalToolAvailability;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that {@code kompile-cli-harness} runs cleanly on a genuinely slim classpath
 * containing ZERO ND4J, DL4J, JavaCPP, Anserini/Lucene, Spring, Hibernate, PDFBox, or
 * graph-reasoning JARs, with zero flags required.
 */
class SlimCliHarnessBootTest {

    private final ObjectMapper mapper = JsonUtils.newStandardMapper();

    @Test
    void runtimeClasspathIsCompletelyFreeOfHeavyMlGraphSpringAndLoaderDeps() {
        ClassLoader cl = SlimCliHarnessBootTest.class.getClassLoader();
        assertNull(cl.getResource("org/nd4j/linalg/factory/Nd4j.class"),
                "Slim CLI harness must not include ND4J");
        assertNull(cl.getResource("org/bytedeco/javacpp/Loader.class"),
                "Slim CLI harness must not include JavaCPP");
        assertNull(cl.getResource("io/anserini/encoder/samediff/GenericDenseSameDiffEncoder.class"),
                "Slim CLI harness must not include Anserini/SameDiff");
        assertNull(cl.getResource("ai/kompile/graph/reasoning/unified/UnifiedGraph.class"),
                "Slim CLI harness must not include kompile-graph-reasoning");
        assertNull(cl.getResource("org/springframework/web/client/RestTemplate.class"),
                "Slim CLI harness must not include Spring Web");
        assertNull(cl.getResource("org/hibernate/SessionFactory.class"),
                "Slim CLI harness must not include Hibernate");
        assertNull(cl.getResource("org/apache/pdfbox/Loader.class"),
                "Slim CLI harness must not include PDFBox");
        assertNull(cl.getResource("pi-mcp-adapter/adapter.zip"),
                "Slim CLI harness must not bundle npm node_modules pi-mcp-adapter/adapter.zip");
        assertNull(cl.getResource("pi-mcp-adapter/package.json"),
                "Slim CLI harness must not bundle vendored pi-mcp-adapter/package.json");
        assertNull(cl.getResource("pi-mcp-adapter/index.ts"),
                "Slim CLI harness must not bundle vendored pi-mcp-adapter/index.ts");
    }

    @Test
    void localRuntimeIsAutomaticallyDetectedAbsentWithZeroFlags(@TempDir Path tempDir) throws Exception {
        assertFalse(InstalledCliExtensions.isRemoteOnlyMode());
        assertFalse(InstalledCliExtensions.isLocalRuntimePresent());
        assertFalse(SemanticMemoryEngine.isDenseRuntimeInstalled());
        assertTrue(CodeGraphLearningProvider.load().isEmpty());

        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        ToolContext ctx = new ToolContext("slim-session", null, perms, tempDir, null);

        ToolRegistry registry = ToolRegistryFactory.create(
                mapper, null, new AgentRegistry(), perms, null,
                null, null, null, null, tempDir, null);

        // Core harness tools work
        assertNotNull(registry.get("read"));
        assertNotNull(registry.get("edit"));
        assertNotNull(registry.get("bash"));
        assertNotNull(registry.get("memory"));
        assertNotNull(registry.get("code_search"));
        assertNotNull(registry.get("code_graph"));

        // Heavy local runtime tools omitted
        assertNull(registry.get("rag_search"));
        assertNull(registry.get("crawl_source"));
        assertNull(registry.get("graph_embeddings"));
        assertNull(registry.get("pipeline"));
        assertNull(registry.get("model_runtime"));

        // Lightweight knowledge_status fallback active
        assertInstanceOf(FallbackKnowledgeStatusTool.class, registry.get("knowledge_status"));
        ToolResult status = registry.get("knowledge_status").execute(mapper.createObjectNode(), ctx);
        assertFalse(status.isError());
        assertTrue(status.getOutput().contains(OptionalToolAvailability.LOCAL_RUNTIME_INSTALL_HINT));

        // code_graph action=learn explicitly reports UNAVAILABLE (never DISABLED)
        ObjectNode learnParams = mapper.createObjectNode();
        learnParams.put("action", "learn");
        ToolResult learn = new CodeGraphTool(null, mapper).execute(learnParams, ctx);
        assertTrue(learn.isError());
        assertTrue(learn.getOutput().contains("UNAVAILABLE"));
        assertFalse(learn.getOutput().contains("DISABLED"));

        // ambient_garden reports tfidf-only explicitly
        ObjectNode gardenParams = mapper.createObjectNode();
        gardenParams.put("action", "status");
        ToolResult garden = new AmbientGardenTool(new AmbientMemoryGardener(tempDir)).execute(gardenParams, ctx);
        assertFalse(garden.isError());
        assertEquals("tfidf-only", garden.getMetadata().get("searchMode"));

        // semantic_memory works in TF-IDF-only mode and refuses load_encoder with install hint
        SemanticMemoryEngine engine = new SemanticMemoryEngine(tempDir.resolve("mem"));
        try {
            SemanticMemoryTool semTool = new SemanticMemoryTool(engine);
            ObjectNode loadParams = mapper.createObjectNode();
            loadParams.put("action", "load_encoder");
            ToolResult loadRes = semTool.execute(loadParams, ctx);
            assertTrue(loadRes.isError());
            assertTrue(loadRes.getOutput().contains(OptionalToolAvailability.LOCAL_RUNTIME_INSTALL_HINT));
        } finally {
            engine.shutdown();
        }

        // kompile-local provider discovery returns UNAVAILABLE with install hint
        ModelDiscovery.Result discovery = ChatProviderRegistry.find("kompile-local")
                .modelDiscoveryStrategy().discover(null);
        assertEquals(ModelDiscovery.Status.UNAVAILABLE, discovery.status());
        assertTrue(discovery.message().contains("kompile install local-runtime"));
    }

    @Test
    void mainCommandParsesCoreSubcommandsOnSlimClasspath() {
        java.util.List<String> failures = new java.util.ArrayList<>();
        picocli.CommandLine.Command ann = ai.kompile.cli.main.MainCommand.class
                .getAnnotation(picocli.CommandLine.Command.class);
        for (Class<?> sub : ann.subcommands()) {
            try {
                new picocli.CommandLine(sub);
            } catch (Throwable t) {
                failures.add(sub.getName() + " -> " + t);
            }
        }
        assertTrue(failures.isEmpty(), "Subcommands failed on slim classpath:\n" + String.join("\n", failures));

        picocli.CommandLine cmd = new picocli.CommandLine(new ai.kompile.cli.main.MainCommand());
        assertNotNull(cmd.getSubcommands().get("chat"));
        assertNotNull(cmd.getSubcommands().get("mcp-stdio"));
        assertNotNull(cmd.getSubcommands().get("sync"));
        assertNotNull(cmd.getSubcommands().get("doctor"));
    }
}
