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
import ai.kompile.cli.main.MainCommand;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.AmbientGardenTool;
import ai.kompile.cli.main.chat.tools.AmbientMemoryGardener;
import ai.kompile.cli.main.chat.tools.CliTool;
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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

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
    void mainCommandBuildsPicoCliTreeAndPrintsVersionOnSlimClasspath() {
        CommandLine cmd = new CommandLine(new MainCommand());
        StringWriter out = new StringWriter();
        cmd.setOut(new PrintWriter(out));
        assertEquals(0, cmd.execute("--version"), "kompile --version must succeed on slim classpath");
        assertFalse(out.toString().isBlank(), "kompile --version must emit version text");
        assertNotNull(cmd.getSubcommands().get("auth"), "auth subcommand must register cleanly");
        assertNotNull(cmd.getSubcommands().get("computer"), "computer subcommand must register on slim cli-harness");
        assertNotNull(cmd.getSubcommands().get("phone"), "phone subcommand must register on slim cli-harness");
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

        // Core harness tools & hooks work
        assertNotNull(registry.get("read"));
        assertNotNull(registry.get("edit"));
        assertNotNull(registry.get("bash"));
        assertNotNull(registry.get("memory"));
        assertNotNull(registry.get("hooks"));
        assertNotNull(registry.get("code_search"));
        assertNotNull(registry.get("code_graph"));

        // Computer Use tools (desktop, browser, phone, paired remote PC) must ship in slim cli-harness-any
        assertNotNull(registry.get("computer"), "computer tool must be registered on slim classpath");
        assertNotNull(registry.get("phone"), "phone tool must be registered on slim classpath");
        assertNotNull(registry.get("browser"), "browser tool must be registered on slim classpath");
        assertNotNull(registry.get("peer"), "peer tool must be registered on slim classpath");
        assertTrue(registry.get("peer").parameterSchema().toString().contains("host_computer"),
                "peer tool on slim classpath must expose host_computer for remote PC control");
        assertTrue(registry.getDynamicToolManager().activateGroup("computer")
                        .containsAll(List.of("computer", "phone", "browser")),
                "computer tool group must activate computer, phone, and browser on slim classpath");
        assertEquals(PermissionService.PermissionLevel.ASK,
                new PermissionService().defaultLevels().get("computer"),
                "computer permission must default to ASK");

        // Hooks tool executes cleanly on slim classpath (list project+global hooks)
        ObjectNode listHooks = mapper.createObjectNode();
        listHooks.put("action", "list");
        ToolResult hooksResult = registry.get("hooks").execute(listHooks, ctx);
        assertFalse(hooksResult.isError(), "hooks tool failed on slim classpath: " + hooksResult.getOutput());

        // Heavy local runtime tools omitted
        assertNull(registry.get("rag_search"));
        assertNull(registry.get("crawl_source"));
        assertNull(registry.get("graph_embeddings"));
        assertNull(registry.get("graph_psl"));
        assertNull(registry.get("graph_extraction"));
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

    @Test
    void remoteUrlEnablesCrawlAndGraphToolsOverPureJdkHttpOnSlimClasspath(@TempDir Path tempDir) throws Exception {
        assertFalse(InstalledCliExtensions.isLocalRuntimePresent());

        AtomicInteger crawlStartHits = new AtomicInteger();
        AtomicInteger singleSourceHits = new AtomicInteger();
        AtomicInteger sourceTypesHits = new AtomicInteger();
        AtomicInteger jobResultHits = new AtomicInteger();
        AtomicInteger verifyHits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/unified-crawl/start", exchange -> {
            crawlStartHits.incrementAndGet();
            writeJson(exchange, 202, """
                    {"jobId":"remote-job-42","status":"STARTED","factSheetId":1,"sourceCount":1}
                    """);
        });
        server.createContext("/api/unified-crawl/single-source", exchange -> {
            singleSourceHits.incrementAndGet();
            writeJson(exchange, 200, """
                    {"dryRun":true,"completed":true,"persisted":false,"status":"DRY_RUN","entityCount":2,"relationCount":1}
                    """);
        });
        server.createContext("/api/unified-crawl/source-types", exchange -> {
            sourceTypesHits.incrementAndGet();
            writeJson(exchange, 200, "[\"FILE\",\"DIRECTORY\",\"URL\"]");
        });
        server.createContext("/api/unified-crawl/jobs/remote-job-42", exchange -> {
            jobResultHits.incrementAndGet();
            writeJson(exchange, 200, """
                    {"jobId":"remote-job-42","status":"COMPLETED","terminal":true,"factSheetId":1}
                    """);
        });
        server.createContext("/api/kb-grounding/verify", exchange -> {
            verifyHits.incrementAndGet();
            writeJson(exchange, 200, """
                    {"verdict":"SUPPORTED","confidence":0.92,"calibratedConfidence":0.90,"naturalLanguageSummary":"Verified remotely."}
                    """);
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            PermissionService perms = new PermissionService();
            perms.setAutoApproveAll(true);
            ToolContext ctx = new ToolContext("slim-remote-session", null, perms, tempDir, null);

            ToolRegistry registry = ToolRegistryFactory.create(
                    mapper, baseUrl, new AgentRegistry(), perms, null,
                    null, null, null, null, tempDir, null);

            List<String> expectedRemoteTools = List.of(
                    "crawl_documents", "crawl_source", "crawl_discover", "crawl_control", "crawl_result",
                    "rag_search", "graph_search", "knowledge_search", "knowledge_status", "knowledge_graph",
                    "ask_graph_verify", "ask_graph_query", "ask_graph_explain", "ask_graph_mebn",
                    "graph_reason", "graph_psl", "graph_extraction", "graph_import", "graph_export");
            for (String toolId : expectedRemoteTools) {
                CliTool tool = registry.get(toolId);
                assertNotNull(tool, "Remote URL must enable " + toolId + " on slim classpath");
                JsonNode schema = tool.parameterSchema();
                assertNotNull(schema, "parameterSchema() must succeed on slim classpath for " + toolId);
            }

            // Local-only tools remain omitted without local-runtime
            assertNull(registry.get("model_runtime"));
            assertNull(registry.get("pipeline"));
            assertNull(registry.get("graph_reasoning_query"));

            // Live HTTP round-trip: crawl_documents
            ObjectNode docsParams = mapper.createObjectNode();
            docsParams.put("name", "Remote PDF crawl");
            ArrayNode documents = docsParams.putArray("documents");
            documents.addObject().put("path", "/data/input_documents/spec.pdf");
            ToolResult docsResult = registry.get("crawl_documents").execute(docsParams, ctx);
            assertFalse(docsResult.isError(), "crawl_documents failed: " + docsResult.getOutput());
            assertEquals(1, crawlStartHits.get());
            assertEquals("remote-job-42", docsResult.getMetadata().get("jobId"));

            // Live HTTP round-trip: crawl_source (dryRun)
            ObjectNode srcParams = mapper.createObjectNode();
            srcParams.put("path", "/data/input_documents/spec.pdf");
            srcParams.put("dryRun", true);
            ToolResult srcResult = registry.get("crawl_source").execute(srcParams, ctx);
            assertFalse(srcResult.isError(), "crawl_source failed: " + srcResult.getOutput());
            assertEquals(1, singleSourceHits.get());

            // Live HTTP round-trip: crawl_discover (sources)
            ObjectNode discParams = mapper.createObjectNode();
            discParams.put("section", "sources");
            ToolResult discResult = registry.get("crawl_discover").execute(discParams, ctx);
            assertFalse(discResult.isError(), "crawl_discover failed: " + discResult.getOutput());
            assertEquals(1, sourceTypesHits.get());

            // Live HTTP round-trip: crawl_result
            ObjectNode resParams = mapper.createObjectNode();
            resParams.put("jobId", "remote-job-42");
            ToolResult resResult = registry.get("crawl_result").execute(resParams, ctx);
            assertFalse(resResult.isError(), "crawl_result failed: " + resResult.getOutput());
            assertEquals(1, jobResultHits.get());

            // Live HTTP round-trip: ask_graph_verify
            ObjectNode verifyParams = mapper.createObjectNode();
            verifyParams.put("atom", "dependsOn(ServiceA, QueueB)");
            ToolResult verifyResult = registry.get("ask_graph_verify").execute(verifyParams, ctx);
            assertFalse(verifyResult.isError(), "ask_graph_verify failed: " + verifyResult.getOutput());
            assertEquals(1, verifyHits.get());
            assertTrue(verifyResult.getOutput().contains("SUPPORTED"));
        } finally {
            server.stop(0);
        }
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
