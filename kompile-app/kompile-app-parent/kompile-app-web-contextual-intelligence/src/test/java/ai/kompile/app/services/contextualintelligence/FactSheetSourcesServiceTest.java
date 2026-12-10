/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.contextualintelligence;

import ai.kompile.app.facts.domain.FactSheet;
import ai.kompile.app.facts.service.FactSheetService;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.CapabilitiesResponse;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.ConnectorSourceRequest;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.CrawlLaunchResponse;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.CrawlRequest;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.CrawlResultResponse;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.CrawlStatusResponse;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.ForkResult;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.GraphLinkInfo;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.IntegrationsOverviewResponse;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.ManagedSource;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.SourceKind;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.SourceStatus;
import ai.kompile.app.services.contextualintelligence.HarnessMcpCrawlBridge.McpToolResponse;
import ai.kompile.app.services.contextualintelligence.KgraphWorkspaceService.KgraphActivationResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FactSheetSourcesServiceTest {

    @TempDir
    Path tempDir;

    private ObjectMapper mapper;
    private List<String> invokedTools;
    private List<Map<String, Object>> invokedArgs;
    private KgraphWorkspaceService kgraphWorkspaceService;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        invokedTools = new ArrayList<>();
        invokedArgs = new ArrayList<>();
        kgraphWorkspaceService = mock(KgraphWorkspaceService.class);
    }

    @Test
    void uploadInlineLocalPathAndUrlPersistAndDeleteCleanly() throws Exception {
        HarnessMcpCrawlBridge bridge = new HarnessMcpCrawlBridge(mapper,
                (dir, tool, args, timeout) -> McpToolResponse.success(mapper.createObjectNode(), "{}"),
                null);
        FactSheetSourcesService service = new FactSheetSourcesService(tempDir, mapper, bridge, kgraphWorkspaceService);

        MockMultipartFile pdf = new MockMultipartFile(
                "files", "Q4-Report.pdf", "application/pdf", "%PDF-1.4 fake".getBytes(StandardCharsets.UTF_8));
        List<ManagedSource> uploaded = service.uploadFiles(7L, List.of(pdf), "standard-text");
        assertThat(uploaded).hasSize(1);
        assertThat(uploaded.get(0).kind()).isEqualTo(SourceKind.FILE_UPLOAD);
        assertThat(uploaded.get(0).sourceType()).isEqualTo("FILE");
        assertThat(Files.isRegularFile(Path.of(uploaded.get(0).location()))).isTrue();

        ManagedSource note = service.addInlineText(7L, "Architecture Notes", "# Heading\nBody text", "md", null);
        assertThat(note.kind()).isEqualTo(SourceKind.INLINE_TEXT);
        assertThat(note.mimeType()).isEqualTo("text/markdown");
        assertThat(Files.readString(Path.of(note.location()))).contains("Body text");

        Path externalDir = tempDir.resolve("sample-repo");
        Files.createDirectories(externalDir);
        Files.writeString(externalDir.resolve("pom.xml"), "<project/>");
        ManagedSource repo = service.addLocalPath(7L, externalDir.toString(), "Sample Repo", null, "code");
        assertThat(repo.kind()).isEqualTo(SourceKind.LOCAL_PATH);
        assertThat(repo.sourceType()).isEqualTo("CODE_PROJECT");

        ManagedSource url = service.addUrl(7L, "https://docs.example.com/guide", "Guide", "WEB_CRAWL", 2, 15, null);
        assertThat(url.kind()).isEqualTo(SourceKind.URL);
        assertThat(url.sourceType()).isEqualTo("WEB_CRAWL");
        assertThat(url.maxDepth()).isEqualTo(2);
        assertThat(url.maxDocuments()).isEqualTo(15);

        assertThat(service.listSources(7L)).hasSize(4);

        // Deleting an uploaded file deletes its copy inside fs-7/uploads; deleting a local path keeps external folder
        assertThat(service.deleteSource(7L, uploaded.get(0).id())).isTrue();
        assertThat(Files.exists(Path.of(uploaded.get(0).location()))).isFalse();
        assertThat(service.deleteSource(7L, repo.id())).isTrue();
        assertThat(Files.isDirectory(externalDir)).isTrue();
        assertThat(service.listSources(7L)).hasSize(2);

        assertThatThrownBy(() -> service.addUrl(7L, "ftp://invalid.example.com", null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("http://");
    }

    @Test
    void capabilitiesDiscoverMergesLiveMcpAndFallsBackWhenHarnessUnavailable() {
        HarnessMcpCrawlBridge liveBridge = new HarnessMcpCrawlBridge(mapper, (dir, tool, args, timeout) -> {
            invokedTools.add(tool);
            ObjectNode root = mapper.createObjectNode();
            root.putObject("pipelines").putArray("registered").add("custom-legal-pdf");
            root.putObject("sources").putArray("sourceTypes").add("NOTION");
            return McpToolResponse.success(root, root.toString());
        }, null);

        FactSheetSourcesService liveService = new FactSheetSourcesService(tempDir, mapper, liveBridge, null);
        CapabilitiesResponse caps = liveService.discoverCapabilities(3L);
        assertThat(caps.discoverySource()).isEqualTo("live-mcp");
        assertThat(caps.pipelines()).extracting(FactSheetSourcesService.PipelineOption::id)
                .contains("standard-text", "vlm-document", "custom-legal-pdf");
        assertThat(caps.sourceTypes()).contains("FILE", "URL", "NOTION");

        HarnessMcpCrawlBridge brokenBridge = new HarnessMcpCrawlBridge(mapper, (dir, tool, args, timeout) ->
                McpToolResponse.failure("CLI unavailable", null), null);
        FactSheetSourcesService fallbackService = new FactSheetSourcesService(tempDir, mapper, brokenBridge, null);
        CapabilitiesResponse fallback = fallbackService.discoverCapabilities(3L);
        assertThat(fallback.discoverySource()).isEqualTo("fallback");
        assertThat(fallback.pipelines()).isNotEmpty();
        assertThat(fallback.steps()).isNotEmpty();
    }

    @Test
    void dryRunAndAsyncCrawlLifecycleAutoSyncsProducedKgraphIntoFactSheet() throws Exception {
        Path sheetDir = tempDir.resolve("fs-11");
        Path producedKgraph = sheetDir.resolve("data").resolve("knowledge_graph.kgraph");

        when(kgraphWorkspaceService.activateArchive(anyString(), anyLong(), anyBoolean()))
                .thenReturn(new KgraphActivationResult(
                        11L, "Sheet 11", producedKgraph.toString(), "knowledge_graph.kgraph",
                        42, 68, 42, 110, true, "2026-12-09T00:00:00Z"));

        HarnessMcpCrawlBridge bridge = new HarnessMcpCrawlBridge(mapper, (dir, tool, args, timeout) -> {
            invokedTools.add(tool);
            invokedArgs.add(args);
            if ("crawl_documents".equals(tool)) {
                boolean dryRun = Boolean.TRUE.equals(args.get("dryRun"));
                ObjectNode resp = mapper.createObjectNode();
                if (dryRun) {
                    resp.put("dryRun", true);
                    resp.put("resolvedPipeline", "standard-text");
                } else {
                    resp.put("jobId", "job-local-99");
                    resp.put("state", "RUNNING");
                    resp.put("terminal", false);
                    resp.put("pollAfterMs", 1500);
                }
                return McpToolResponse.success(resp, resp.toString());
            }
            if ("crawl_control".equals(tool) && "status".equals(args.get("operation"))) {
                Files.createDirectories(producedKgraph.getParent());
                Files.writeString(producedKgraph, "mock-kgraph-archive");
                ObjectNode resp = mapper.createObjectNode();
                resp.put("jobId", "job-local-99");
                resp.put("state", "COMPLETED");
                resp.put("terminal", true);
                resp.put("progress", 1.0);
                return McpToolResponse.success(resp, resp.toString());
            }
            if ("crawl_result".equals(tool)) {
                ObjectNode resp = mapper.createObjectNode();
                resp.put("jobId", "job-local-99");
                resp.put("kgraphPath", producedKgraph.toString());
                resp.put("documentsProcessed", 1);
                return McpToolResponse.success(resp, resp.toString());
            }
            return McpToolResponse.success(mapper.createObjectNode(), "{}");
        }, null);

        FactSheetSourcesService service = new FactSheetSourcesService(tempDir, mapper, bridge, kgraphWorkspaceService);
        ManagedSource note = service.addInlineText(11L, "Spec", "Alice works at Acme.", "md", null);

        // 1. Dry-run preview does not create a crawl run or change status
        CrawlLaunchResponse preview = service.startCrawl(11L, new CrawlRequest(
                List.of(note.id()), true, "standard-text", List.of("LOADING", "GRAPH_EXTRACTION"), true, null, null));
        assertThat(preview.ok()).isTrue();
        assertThat(preview.dryRun()).isTrue();
        assertThat(preview.preview().path("resolvedPipeline").asText()).isEqualTo("standard-text");
        assertThat(service.listCrawls(11L)).isEmpty();
        assertThat(service.listSources(11L).get(0).status()).isEqualTo(SourceStatus.PENDING);

        // 2. Real async crawl launch marks source CRAWLING and persists run
        CrawlLaunchResponse launch = service.startCrawl(11L, new CrawlRequest(
                List.of(note.id()), false, "standard-text", List.of("LOADING", "GRAPH_EXTRACTION"), true, "chat", "gpt-5"));
        assertThat(launch.ok()).isTrue();
        assertThat(launch.jobId()).isEqualTo("job-local-99");
        assertThat(service.listSources(11L).get(0).status()).isEqualTo(SourceStatus.CRAWLING);
        assertThat(service.listCrawls(11L)).hasSize(1);

        // 3. Status poll transitions to COMPLETED, marks source INDEXED, and auto-activates .kgraph
        CrawlStatusResponse status = service.getCrawlStatus(11L, "job-local-99");
        assertThat(status.run().terminal()).isTrue();
        assertThat(status.run().state()).isEqualTo("COMPLETED");
        assertThat(status.run().kgraphSynced()).isTrue();
        assertThat(status.run().syncedNodes()).isEqualTo(42);
        assertThat(status.kgraphActivation()).isNotNull();
        assertThat(service.listSources(11L).get(0).status()).isEqualTo(SourceStatus.INDEXED);
        verify(kgraphWorkspaceService).activateArchive(producedKgraph.toString(), 11L, true);

        // 4. Result retrieval returns structured result without duplicate activation
        CrawlResultResponse result = service.getCrawlResult(11L, "job-local-99");
        assertThat(result.result().path("documentsProcessed").asInt()).isEqualTo(1);
        assertThat(invokedTools).contains("crawl_documents", "crawl_control", "crawl_result");
    }

    @Test
    void externalKgraphDefaultsToForkWhileFreshTopicForkCreatesCleanManagedSheet() throws Exception {
        Path externalDir = tempDir.resolve("external-archives");
        Files.createDirectories(externalDir);
        Path externalKgraph = externalDir.resolve("baseline.kgraph");
        Files.writeString(externalKgraph, "external-kgraph-bytes");

        Path managedRoot = tempDir.resolve("managed-sheets");
        FactSheetService factSheetService = mock(FactSheetService.class);

        FactSheet externalSheet = new FactSheet();
        externalSheet.setId(20L);
        externalSheet.setName("baseline.kgraph");
        externalSheet.setDescription("[kgraph:" + externalKgraph + "] Loaded from portable .kgraph archive");

        FactSheet forkedSheet = new FactSheet();
        forkedSheet.setId(21L);
        forkedSheet.setName("Topic Branch");
        forkedSheet.setDescription("Fresh topic graph");

        when(factSheetService.getSheetById(20L)).thenReturn(java.util.Optional.of(externalSheet));
        when(factSheetService.getSheetById(21L)).thenReturn(java.util.Optional.of(forkedSheet));
        when(factSheetService.getSheetByName(anyString())).thenReturn(java.util.Optional.empty());
        when(factSheetService.createSheet(anyString(), anyString(), anyString(), anyString())).thenReturn(forkedSheet);
        when(factSheetService.activateSheet(21L)).thenReturn(forkedSheet);
        when(kgraphWorkspaceService.activateArchive(anyString(), anyLong(), anyBoolean()))
                .thenReturn(new KgraphActivationResult(
                        21L, "Topic Branch", managedRoot.resolve("fs-21/data/knowledge_graph.kgraph").toString(),
                        "knowledge_graph.kgraph", 15, 22, 15, 30, true, "2026-12-10T00:00:00Z"));
        when(kgraphWorkspaceService.exportFactSheetKgraph(20L)).thenReturn("live-export".getBytes(StandardCharsets.UTF_8));

        HarnessMcpCrawlBridge bridge = new HarnessMcpCrawlBridge(mapper, (dir, tool, args, timeout) -> {
            ObjectNode resp = mapper.createObjectNode();
            resp.put("jobId", "job-fork-21");
            resp.put("state", "RUNNING");
            resp.put("terminal", false);
            return McpToolResponse.success(resp, resp.toString());
        }, null);

        FactSheetSourcesService service = new FactSheetSourcesService(
                managedRoot, mapper, bridge, kgraphWorkspaceService, factSheetService);

        // External .kgraph sheet defaults to FORK_NEW_SHEET so external file is never silently overwritten
        GraphLinkInfo extLink = service.getGraphLink(20L);
        assertThat(extLink.backingKind()).isEqualTo("EXTERNAL_KGRAPH");
        assertThat(extLink.defaultTargetMode()).isEqualTo("FORK_NEW_SHEET");
        assertThat(extLink.externalKgraphPath()).isEqualTo(externalKgraph.toString());

        // Add a source to sheet 20 and launch a fresh topic crawl into a brand-new sheet (seedFromCurrentGraph=false)
        ManagedSource note = service.addInlineText(20L, "New Topic Note", "Topic specific content", "md", null);
        CrawlLaunchResponse launch = service.startCrawl(20L, new CrawlRequest(
                List.of(note.id()), false, "standard-text", List.of("LOADING"), false,
                null, null, "FORK_NEW_SHEET", "Topic Branch", false));
        assertThat(launch.ok()).isTrue();
        assertThat(launch.targetFactSheetId()).isEqualTo(21L);
        assertThat(launch.resolvedTargetMode()).isEqualTo("FORK_NEW_SHEET");
        assertThat(service.listSources(21L)).hasSize(1);
        // External file untouched and NOT seeded because seedFromCurrentGraph=false
        assertThat(Files.exists(managedRoot.resolve("fs-21/data/knowledge_graph.kgraph"))).isFalse();

        // Explicit fork with seed copies the external .kgraph into managed storage
        ForkResult fork = service.forkKgraphToManagedSheet(20L, externalKgraph.toString(), "Seeded Editable", true);
        assertThat(fork.factSheetId()).isEqualTo(21L);
        assertThat(Files.isRegularFile(Path.of(fork.managedKgraphPath()))).isTrue();

        // Live export returns bytes
        assertThat(new String(service.exportFactSheetKgraph(20L), StandardCharsets.UTF_8)).isEqualTo("live-export");
    }

    @Test
    @SuppressWarnings("unchecked")
    void connectorSourcesStripSecretsForwardToCrawlDocumentsAndParseLiveIntegrationsOverview() throws Exception {
        HarnessMcpCrawlBridge bridge = new HarnessMcpCrawlBridge(mapper, (dir, tool, args, timeout) -> {
            invokedTools.add(tool);
            invokedArgs.add(args);
            if ("integrations".equals(tool) && "status".equals(args.get("action"))) {
                ObjectNode root = mapper.createObjectNode();
                var oauth = root.putArray("oauthIntegrations");
                oauth.addObject().put("provider", "notion").put("connected", true).put("activeCredential", "work-notion");
                oauth.addObject().put("provider", "reddit").put("connected", false);
                oauth.addObject().put("provider", "slack").put("connected", false);
                var vaults = root.putArray("obsidianVaults");
                vaults.addObject().put("name", "research").put("vaultPath", "/tmp/vault").put("enabled", true);
                return McpToolResponse.success(root, root.toString());
            }
            if ("crawl_documents".equals(tool)) {
                ObjectNode resp = mapper.createObjectNode();
                resp.put("dryRun", true);
                resp.put("resolvedPipeline", "standard-text");
                return McpToolResponse.success(resp, resp.toString());
            }
            return McpToolResponse.success(mapper.createObjectNode(), "{}");
        }, null);

        FactSheetSourcesService service = new FactSheetSourcesService(tempDir, mapper, bridge, null);

        IntegrationsOverviewResponse overview = service.getIntegrationsOverview(30L);
        assertThat(overview.discoverySource()).isEqualTo("live-mcp");
        assertThat(overview.obsidianVaults()).hasSize(1);
        assertThat(overview.obsidianVaults().get(0).name()).isEqualTo("research");
        assertThat(overview.connectors())
                .anySatisfy(c -> {
                    assertThat(c.sourceType()).isEqualTo("NOTION");
                    assertThat(c.connected()).isTrue();
                    assertThat(c.activeAccount()).isEqualTo("work-notion");
                })
                .anySatisfy(c -> {
                    assertThat(c.sourceType()).isEqualTo("REDDIT");
                    assertThat(c.publicAccess()).isTrue();
                    assertThat(c.requiresAuth()).isFalse();
                });

        // Add Reddit connector with an accidental secret key -> must be stripped before persistence
        ManagedSource reddit = service.addConnectorSource(30L, new ConnectorSourceRequest(
                "reddit",
                "r/LocalLLaMA",
                "LocalLLaMA Top",
                25,
                Map.of("sortType", "top", "timePeriod", "week", "includeComments", true, "accessToken", "SHOULD_BE_STRIPPED"),
                null));
        assertThat(reddit.kind()).isEqualTo(SourceKind.CONNECTOR);
        assertThat(reddit.sourceType()).isEqualTo("REDDIT");
        assertThat(reddit.properties()).containsEntry("sortType", "top").doesNotContainKey("accessToken");

        // Dry-run crawl forwards sourceType + locator + sanitized properties into crawl_documents
        CrawlLaunchResponse preview = service.startCrawl(30L, new CrawlRequest(
                List.of(reddit.id()), true, "standard-text", List.of("LOADING"), false, null, null));
        assertThat(preview.ok()).isTrue();
        Map<String, Object> crawlArgs = invokedArgs.get(invokedArgs.size() - 1);
        List<Map<String, Object>> docs = (List<Map<String, Object>>) crawlArgs.get("documents");
        assertThat(docs).hasSize(1);
        assertThat(docs.get(0)).containsEntry("sourceType", "REDDIT").containsEntry("path", "r/LocalLLaMA");
        assertThat((Map<String, Object>) docs.get(0).get("properties"))
                .containsEntry("sortType", "top")
                .doesNotContainKey("accessToken");

        // Direct testConnector runs dry-run preview cleanly without mutating sources.json
        CrawlLaunchResponse tested = service.testConnector(30L, new ConnectorSourceRequest(
                "NOTION", "workspace", "Notion Workspace", 20, Map.of("includeSubpages", true), null));
        assertThat(tested.ok()).isTrue();
        assertThat(tested.dryRun()).isTrue();
        assertThat(service.listSources(30L)).hasSize(1);
    }

    @Test
    void bridgeUnwrapsKompileTitlePrefixedJsonAndStructuredContentEnvelopes() throws Exception {
        // 1. Title-prefixed JSON text (e.g. IntegrationsTool.status() with no metadata)
        String integrationsText = "Integrations status\n{\n  \"oauthIntegrations\": [{\"provider\": \"notion\", \"connected\": true}]\n}";
        JsonNode fromTitleText = HarnessMcpCrawlBridge.extractPayload(mapper.createObjectNode(), integrationsText, mapper);
        assertThat(fromTitleText).isNotNull();
        assertThat(fromTitleText.path("oauthIntegrations").get(0).path("provider").asText()).isEqualTo("notion");

        // 2. Kompile structuredContent envelope with JSON output + metadata (e.g. crawl_status / crawl_discover)
        var resultWithJsonOut = mapper.createObjectNode();
        var scJson = resultWithJsonOut.putObject("structuredContent");
        scJson.put("title", "crawl_status");
        scJson.put("output", "{\"status\":\"COMPLETED\",\"documentsProcessed\":2}");
        scJson.putObject("metadata").put("jobId", "job-99").put("kgraphPath", "/tmp/out.kgraph");
        JsonNode unwrappedJson = HarnessMcpCrawlBridge.extractPayload(resultWithJsonOut, "crawl_status\n{}", mapper);
        assertThat(unwrappedJson.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(unwrappedJson.path("documentsProcessed").asInt()).isEqualTo(2);
        assertThat(unwrappedJson.path("jobId").asText()).isEqualTo("job-99");
        assertThat(unwrappedJson.path("kgraphPath").asText()).isEqualTo("/tmp/out.kgraph");

        // 3. Kompile structuredContent envelope with plain-text output + metadata (e.g. async crawl_documents)
        var resultWithTextOut = mapper.createObjectNode();
        var scText = resultWithTextOut.putObject("structuredContent");
        scText.put("title", "crawl_documents");
        scText.put("output", "Started async crawl job job-42");
        scText.putObject("metadata").put("jobId", "job-42").put("status", "RUNNING");
        JsonNode unwrappedMeta = HarnessMcpCrawlBridge.extractPayload(resultWithTextOut, "crawl_documents\nStarted", mapper);
        assertThat(unwrappedMeta.path("jobId").asText()).isEqualTo("job-42");
        assertThat(unwrappedMeta.path("status").asText()).isEqualTo("RUNNING");
    }
}
