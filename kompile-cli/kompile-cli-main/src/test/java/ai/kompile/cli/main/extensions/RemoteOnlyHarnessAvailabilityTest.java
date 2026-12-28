/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.extensions;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.LocalChildTelemetryProvider;
import ai.kompile.cli.main.chat.LocalServingRuntimePool;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.LocalServingHandle;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.ActivateToolsTool;
import ai.kompile.cli.main.chat.tools.AmbientGardenTool;
import ai.kompile.cli.main.chat.tools.AmbientMemoryGardener;
import ai.kompile.cli.main.chat.tools.CodeGraphTool;
import ai.kompile.cli.main.chat.tools.DynamicToolManager;
import ai.kompile.cli.main.chat.tools.FallbackKnowledgeStatusTool;
import ai.kompile.cli.main.chat.tools.SemanticMemoryEngine;
import ai.kompile.cli.main.chat.tools.SemanticMemoryTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolRegistryFactory;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.codeindex.CodeGraphLearningProvider;
import ai.kompile.cli.main.extensions.tools.ToolExtensionContext;
import ai.kompile.cli.main.extensions.tools.ToolExtensionLoader;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies presence-aware extension loading, MCP/chat tool slicing, explicit
 * embedding/runtime availability reporting, and SPI decoupling in remote-only mode.
 */
class RemoteOnlyHarnessAvailabilityTest {

    private final ObjectMapper mapper = JsonUtils.standardMapper();

    @AfterEach
    void restoreRemoteOnlyProperty() {
        System.clearProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY);
    }

    @Test
    void remoteOnlyModeFiltersHeavyExtensionsWhileKeepingCodeByDefault() {
        System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, "true");
        assertTrue(InstalledCliExtensions.isRemoteOnlyMode());
        assertFalse(InstalledCliExtensions.isMinimalRemoteOnlyMode());

        var catalog = InstalledCliExtensions.discover();
        Set<String> ids = catalog.descriptors().stream()
                .map(d -> d.id())
                .collect(java.util.stream.Collectors.toSet());

        assertTrue(ids.contains(OptionalToolAvailability.CODE_EXTENSION_ID));
        for (String heavy : OptionalToolAvailability.LOCAL_RUNTIME_EXTENSION_IDS) {
            assertFalse(ids.contains(heavy), "Heavy extension must be filtered in remote-only mode: " + heavy);
        }

        System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, "minimal");
        assertTrue(InstalledCliExtensions.isMinimalRemoteOnlyMode());
        var minimalIds = InstalledCliExtensions.discover().descriptors().stream()
                .map(d -> d.id())
                .collect(java.util.stream.Collectors.toSet());
        assertFalse(minimalIds.contains(OptionalToolAvailability.CODE_EXTENSION_ID));
    }

    @Test
    void toolExtensionLoaderContributionIfPresentSkipsAbsentExtensions(@TempDir Path tempDir) {
        ToolExtensionLoader loader = new ToolExtensionLoader(
                List.of(), Set.of(),
                new ToolExtensionContext(mapper, null, null, null, tempDir, ToolExtensionContext.Surface.MCP));
        assertFalse(loader.hasOwner("rag_search"));
        assertTrue(loader.contributionIfPresent("rag_search").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> loader.contribution("rag_search"));
    }

    @Test
    void toolRegistryFactoryBuildsCleanlyInRemoteOnlyModeWithFallbackKnowledgeStatus(@TempDir Path tempDir) throws Exception {
        System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, "true");
        ToolRegistry registry = ToolRegistryFactory.create(
                mapper, null, new AgentRegistry(), autoApprovePermissions(), null,
                null, null, null, null, tempDir, null);

        // Core harness tools remain active
        assertNotNull(registry.get("read"));
        assertNotNull(registry.get("edit"));
        assertNotNull(registry.get("bash"));
        assertNotNull(registry.get("memory"));
        assertNotNull(registry.get("code_search"));

        // Heavy local runtime tools are omitted
        assertNull(registry.get("rag_search"));
        assertNull(registry.get("crawl_source"));
        assertNull(registry.get("graph_embeddings"));
        assertNull(registry.get("pipeline"));
        assertNull(registry.get("model_runtime"));

        // Lightweight knowledge_status fallback reports explicit readiness + install hint
        assertInstanceOf(FallbackKnowledgeStatusTool.class, registry.get("knowledge_status"));
        ToolResult status = registry.get("knowledge_status").execute(
                mapper.createObjectNode(),
                new ToolContext("test-session", null, autoApprovePermissions(), tempDir, null));
        assertFalse(status.isError());
        assertEquals(Boolean.FALSE, status.getMetadata().get("localRuntimeInstalled"));
        assertEquals(Boolean.FALSE, status.getMetadata().get("denseEmbeddingsAvailable"));
        assertTrue(status.getOutput().contains("kompile install local-runtime"));
    }

    @Test
    void optionalToolAvailabilityProducesActionableMessagesAndStartupNotice() {
        assertTrue(OptionalToolAvailability.isKnownOptionalTool("rag_search"));
        assertTrue(OptionalToolAvailability.isKnownOptionalTool("graph_embeddings"));
        assertTrue(OptionalToolAvailability.isKnownOptionalTool("crawl_source"));
        assertFalse(OptionalToolAvailability.isKnownOptionalTool("totally_unknown_tool"));

        String ragMsg = OptionalToolAvailability.unavailableMessage("rag_search").orElseThrow();
        assertTrue(ragMsg.contains("builtin.knowledge"));
        assertTrue(ragMsg.contains("kompile install local-runtime"));
        assertTrue(ragMsg.contains("--url"));

        String modelMsg = OptionalToolAvailability.unavailableMessage("model_runtime").orElseThrow();
        assertTrue(modelMsg.contains("kompile install model-serving"));

        assertTrue(OptionalToolAvailability.unavailableMessage("totally_unknown_tool").isEmpty());

        String notice = OptionalToolAvailability.startupNotice(
                List.of("rag_search", "crawl_source", "graph_embeddings")).orElseThrow();
        assertTrue(notice.contains("builtin.knowledge"));
        assertTrue(notice.contains("builtin.crawl"));
        assertTrue(notice.contains("builtin.graph"));
        assertTrue(notice.contains("kompile install local-runtime"));
    }

    @Test
    void dynamicToolManagerIntersectsGroupsAndAnnotatesInactiveRuntimeGroups() throws Exception {
        DynamicToolManager dtm = new DynamicToolManager();
        dtm.register("read", "Read file", mapper.createObjectNode());
        dtm.register("memory", "Persistent memory", mapper.createObjectNode());
        dtm.register("semantic_memory", "Semantic memory", mapper.createObjectNode());

        // Core 'memory' is already active; activating 'knowledge' (or legacy alias 'memory')
        // must ONLY expose registered tools (never unregistered rag_search/knowledge_search).
        assertTrue(dtm.isActive("memory"), "memory must already be active in core");
        List<String> added = dtm.activateGroup("memory");
        assertEquals(List.of("semantic_memory"), added);
        Set<String> active = dtm.getActiveToolIds();
        assertTrue(active.contains("memory"));
        assertTrue(active.contains("semantic_memory"));
        assertFalse(active.contains("rag_search"));
        assertFalse(active.contains("knowledge_search"));

        // Optional runtime groups with 0 registered tools are explicitly annotated in summary
        String summary = dtm.describeAvailableGroups();
        assertTrue(summary.contains("Inactive optional runtime groups"));
        assertTrue(summary.contains("crawl"));
        assertTrue(summary.contains("graph"));
        assertTrue(summary.contains("kompile install contextual-intelligence"));
        assertTrue(summary.contains("kompile install local-runtime"));

        // Activating an inactive optional group (new 'graph' or legacy 'graph_query') explains how to install/launch it
        var activateTool = new ActivateToolsTool(dtm);
        ToolResult graphGroupRes = activateTool.execute(
                mapper.createObjectNode().put("action", "activate").put("group", "graph_query"),
                null);
        assertFalse(graphGroupRes.isError());
        assertTrue(graphGroupRes.getOutput().toLowerCase().contains("contextual intelligence")
                || graphGroupRes.getOutput().toLowerCase().contains("contextual-intelligence"),
                graphGroupRes.getOutput());

        ToolResult crawlGroupRes = activateTool.execute(
                mapper.createObjectNode().put("action", "activate").put("group", "crawl"),
                null);
        assertFalse(crawlGroupRes.isError());
        assertTrue(crawlGroupRes.getOutput().contains("kompile install local-runtime"),
                crawlGroupRes.getOutput());
    }

    @Test
    void semanticMemoryReportsTfidfOnlyAndRefusesLoadEncoderInRemoteOnlyMode(@TempDir Path tempDir) throws Exception {
        System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, "true");
        SemanticMemoryEngine engine = new SemanticMemoryEngine(tempDir);
        try {
            engine.initialize();
            assertFalse(engine.isDenseRuntimeAvailable());
            assertFalse(engine.isDenseMode());
            assertTrue(engine.getEncoderMode().contains("tfidf-only"));
            assertTrue(engine.getEncoderMode().contains("kompile install local-runtime"));

            SemanticMemoryTool tool = new SemanticMemoryTool(engine);
            ToolContext ctx = new ToolContext("test-session", null, autoApprovePermissions(), tempDir, null);

            ObjectNode statsParams = mapper.createObjectNode().put("action", "stats");
            ToolResult stats = tool.execute(statsParams, ctx);
            assertFalse(stats.isError());
            assertTrue(stats.getOutput().contains("dense runtime available: false"));

            ObjectNode loadParams = mapper.createObjectNode().put("action", "load_encoder");
            ToolResult load = tool.execute(loadParams, ctx);
            assertTrue(load.isError());
            assertTrue(load.getOutput().contains("kompile install local-runtime"));

            // TF-IDF indexing and search continue working normally
            ObjectNode indexParams = mapper.createObjectNode()
                    .put("action", "index_turn")
                    .put("content", "Modular remote harness keeps TF-IDF memory working");
            ToolResult indexed = tool.execute(indexParams, ctx);
            assertFalse(indexed.isError());

            ObjectNode searchParams = mapper.createObjectNode()
                    .put("action", "search")
                    .put("query", "remote harness memory");
            ToolResult found = tool.execute(searchParams, ctx);
            assertFalse(found.isError());
            assertTrue(found.getOutput().contains("Modular remote harness"));
        } finally {
            engine.shutdown();
        }
    }

    @Test
    void localChildTelemetryProviderAndLocalServingHandleAreWired(@TempDir Path tempDir) {
        assertTrue(LocalServingHandle.class.isAssignableFrom(LocalServingRuntimePool.Binding.class));
        assertTrue(LocalServingHandle.Lease.class.isAssignableFrom(LocalServingRuntimePool.Lease.class));

        LocalChildTelemetryProvider provider = ServiceLoader.load(LocalChildTelemetryProvider.class)
                .findFirst().orElseThrow();
        System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, "true");
        assertEquals(Boolean.FALSE, provider.embeddingStatus(tempDir).get("running"));
        assertTrue(provider.residentServingEndpoints().isEmpty());
    }

    @Test
    void codeGraphLearnReportsUnavailableNeverDisabledInRemoteOnlyMode(@TempDir Path tempDir) throws Exception {
        assertTrue(CodeGraphLearningProvider.load().isPresent());

        System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, "true");
        assertTrue(CodeGraphLearningProvider.load().isEmpty());

        CodeGraphTool tool = new CodeGraphTool(null, mapper);
        ObjectNode params = mapper.createObjectNode();
        params.put("action", "learn");
        ToolResult result = tool.execute(params,
                new ToolContext("test-session", null, autoApprovePermissions(), tempDir, null));
        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("UNAVAILABLE"));
        assertTrue(result.getOutput().contains("kompile install local-runtime"));
        assertFalse(result.getOutput().contains("DISABLED"));
    }

    @Test
    void ambientGardenStatusReportsTfIdfOnlyInRemoteOnlyMode(@TempDir Path tempDir) throws Exception {
        System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, "true");
        AmbientGardenTool tool = new AmbientGardenTool(new AmbientMemoryGardener(tempDir));
        ObjectNode params = mapper.createObjectNode();
        params.put("action", "status");
        ToolResult result = tool.execute(params,
                new ToolContext("test-session", null, autoApprovePermissions(), tempDir, null));
        assertFalse(result.isError());
        assertTrue(result.getOutput().contains("tfidf-only"));
        assertTrue(result.getOutput().contains("kompile install local-runtime"));
        assertEquals("tfidf-only", result.getMetadata().get("searchMode"));
    }

    @Test
    void kompileLocalModelDiscoveryReportsUnavailableInRemoteOnlyMode() throws Exception {
        System.setProperty(InstalledCliExtensions.REMOTE_ONLY_PROPERTY, "true");
        ModelDiscovery.Result result = ChatProviderRegistry.find("kompile-local")
                .modelDiscoveryStrategy()
                .discover(null);
        assertEquals(ModelDiscovery.Status.UNAVAILABLE, result.status());
        assertTrue(result.message().contains("kompile install local-runtime"));
    }

    private static PermissionService autoApprovePermissions() {
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        return permissions;
    }
}
