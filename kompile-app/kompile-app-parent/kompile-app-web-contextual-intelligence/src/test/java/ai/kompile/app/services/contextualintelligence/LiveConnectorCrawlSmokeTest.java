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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opt-in end-to-end smoke test against a live Contextual Intelligence (:8083) instance
 * and the installed {@code ~/.kompile/bin/kompile mcp-stdio} CLI harness.
 *
 * <p>Run with:
 * {@code mvn -f kompile-app/pom.xml -pl :kompile-app-web-contextual-intelligence -Dkompile.live.smoke=true -Dtest=LiveConnectorCrawlSmokeTest test}
 */
@EnabledIfSystemProperty(named = "kompile.live.smoke", matches = "true")
class LiveConnectorCrawlSmokeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String BASE_URL = System.getProperty("kompile.ci.url", "http://localhost:8083");

    @TempDir
    Path tempVault;

    @Test
    void exercisesLiveConfigIntegrationsConnectorTestAndRealObsidianCrawl() throws Exception {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        // 1. Verify /api/config and unified /api/interop/topology across :8083 and :8084
        JsonNode config = getJson(client, "/api/config");
        System.out.println("[SMOKE] /api/config => " + config.toPrettyString());
        assertEquals("contextual-intelligence", config.path("mode").asText());
        assertTrue(config.path("chatHarnessInstalled").asBoolean(), "Expected Web Harness to be installed on :8083");
        System.out.println("[SMOKE] Web Harness status: running=" + config.path("chatRunning").asBoolean()
                + " url=" + config.path("chatUrl").asText());

        JsonNode ciTopo = getJson(client, "/api/interop/topology");
        System.out.println("[SMOKE] :8083 /api/interop/topology => " + ciTopo.toPrettyString());
        assertEquals("contextual-intelligence", ciTopo.path("selfAppId").asText());
        assertTrue(ciTopo.path("harnessMcpAvailable").asBoolean());
        assertEquals(5, ciTopo.path("peers").size());
        boolean ciSeesStaging = false;
        for (JsonNode peer : ciTopo.path("peers")) {
            if ("model-staging".equals(peer.path("appId").asText())) {
                ciSeesStaging = peer.path("running").asBoolean()
                        && "http://localhost:8090".equals(peer.path("url").asText())
                        && "http://localhost:8090/catalog".equals(peer.path("deepLinks").path("catalog").asText());
            }
        }
        assertTrue(ciSeesStaging, "Expected :8083 topology to discover running :8090 with path-based deep links");

        JsonNode ctTopo = getJsonAbsolute(client, "http://localhost:8084/api/interop/topology");
        System.out.println("[SMOKE] :8084 /api/interop/topology => " + ctTopo.toPrettyString());
        assertEquals("coding-tools", ctTopo.path("selfAppId").asText());
        assertTrue(ctTopo.path("harnessMcpAvailable").asBoolean());
        assertEquals(5, ctTopo.path("peers").size());
        boolean ctSeesCiRunning = false;
        boolean ctSeesStagingRunning = false;
        for (JsonNode peer : ctTopo.path("peers")) {
            if ("contextual-intelligence".equals(peer.path("appId").asText())) {
                ctSeesCiRunning = peer.path("running").asBoolean()
                        && !peer.path("url").asText().isBlank()
                        && !peer.path("deepLinks").path("fact-sheets").asText().isBlank();
            } else if ("model-staging".equals(peer.path("appId").asText())) {
                ctSeesStagingRunning = peer.path("running").asBoolean()
                        && "http://localhost:8090".equals(peer.path("url").asText());
            }
        }
        assertTrue(ctSeesCiRunning, "Expected :8084 topology to discover running :8083 with deep links");
        assertTrue(ctSeesStagingRunning, "Expected :8084 topology to discover running :8090");

        JsonNode stagingTopo = getJsonAbsolute(client, "http://localhost:8090/api/interop/topology");
        System.out.println("[SMOKE] :8090 /api/interop/topology => " + stagingTopo.toPrettyString());
        assertEquals("model-staging", stagingTopo.path("selfAppId").asText());
        assertEquals(5, stagingTopo.path("peers").size());
        boolean stagingSeesCi = false;
        boolean stagingSeesCt = false;
        for (JsonNode peer : stagingTopo.path("peers")) {
            if ("contextual-intelligence".equals(peer.path("appId").asText())) {
                stagingSeesCi = peer.path("running").asBoolean() && !peer.path("url").asText().isBlank();
            } else if ("coding-tools".equals(peer.path("appId").asText())) {
                stagingSeesCt = peer.path("running").asBoolean() && !peer.path("url").asText().isBlank();
            }
        }
        assertTrue(stagingSeesCi, "Expected :8090 topology to discover running :8083");
        assertTrue(stagingSeesCt, "Expected :8090 topology to discover running :8084");

        // Verify StagingRequestSecurityFilter guards POST /api/interop/apps/*/launch
        HttpRequest unguardedPost = HttpRequest.newBuilder(URI.create("http://localhost:8090/api/interop/apps/bogus/launch"))
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> unguardedResp = client.send(unguardedPost, HttpResponse.BodyHandlers.ofString());
        assertEquals(403, unguardedResp.statusCode(),
                "Expected StagingRequestSecurityFilter to reject POST without X-Kompile-Staging-Request");

        HttpRequest guardedPost = HttpRequest.newBuilder(URI.create("http://localhost:8090/api/interop/apps/bogus/launch"))
                .timeout(Duration.ofSeconds(15))
                .header("X-Kompile-Staging-Request", "1")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> guardedResp = client.send(guardedPost, HttpResponse.BodyHandlers.ofString());
        assertEquals(400, guardedResp.statusCode(),
                "Expected guarded POST with unknown appId to reach StagingInteropController and return 400");

        // 2. Create a temporary Fact Sheet for isolated testing
        JsonNode createdSheet = postJson(client, "/api/fact-sheets", Map.of(
                "name", "Live Connector Smoke Sheet " + System.currentTimeMillis(),
                "description", "Temporary smoke test sheet"
        ));
        System.out.println("[SMOKE] POST /api/fact-sheets => " + createdSheet.toPrettyString());
        long sheetId = createdSheet.path("id").asLong(-1L);
        assertTrue(sheetId > 0, "Expected created fact sheet ID, got: " + createdSheet);

        try {
            // 3. Verify GET /sources/integrations returns live-mcp discovery from deployed kompile-cli.jar
            JsonNode integrations = getJson(client, "/api/fact-sheets/" + sheetId + "/sources/integrations");
            System.out.println("[SMOKE] GET /sources/integrations => discoverySource="
                    + integrations.path("discoverySource").asText()
                    + " warning=" + integrations.path("warning").asText()
                    + " connectors=" + integrations.path("connectors").size()
                    + " webHarnessSettingsUrl=" + integrations.path("webHarnessSettingsUrl").asText());
            assertEquals("live-mcp", integrations.path("discoverySource").asText(),
                    "Expected live-mcp integrations discovery; full response: " + integrations);
            assertTrue(integrations.path("connectors").size() >= 5);

            // 4. Create a tiny local Obsidian vault with interlinked notes
            Files.createDirectories(tempVault.resolve(".obsidian"));
            Files.writeString(tempVault.resolve("Project-Apollo.md"), """
                    # Project Apollo
                    Lead Engineer: [[Alice Chen]]
                    Organization: [[Kompile Labs]]
                    Project Apollo builds a hybrid symbolic-neural knowledge graph runtime.
                    """);
            Files.writeString(tempVault.resolve("Alice-Chen.md"), """
                    # Alice Chen
                    Role: Principal Systems Architect at [[Kompile Labs]].
                    Maintains [[Project Apollo]] and the local MCP connector bridge.
                    """);

            // 5. Dry-run test OBSIDIAN connector via real MCP bridge
            JsonNode obsidianTest = postJson(client, "/api/fact-sheets/" + sheetId + "/sources/connector/test", Map.of(
                    "sourceType", "OBSIDIAN",
                    "locator", tempVault.toAbsolutePath().toString(),
                    "label", "Smoke Obsidian Vault",
                    "maxDocuments", 5
            ));
            System.out.println("[SMOKE] POST /connector/test (OBSIDIAN) => " + obsidianTest.toPrettyString());
            assertTrue(obsidianTest.path("ok").asBoolean(),
                    "Obsidian connector dry-run failed: " + obsidianTest);

            // 6. Dry-run test zero-auth REDDIT connector via real MCP bridge (log result; external network may rate-limit)
            JsonNode redditTest = postJson(client, "/api/fact-sheets/" + sheetId + "/sources/connector/test", Map.of(
                    "sourceType", "REDDIT",
                    "locator", "r/LocalLLaMA",
                    "label", "LocalLLaMA Smoke",
                    "maxDocuments", 3
            ));
            System.out.println("[SMOKE] POST /connector/test (REDDIT) => " + redditTest.toPrettyString());

            // 7. Register the Obsidian connector source on the Fact Sheet
            JsonNode addedSource = postJson(client, "/api/fact-sheets/" + sheetId + "/sources/connector", Map.of(
                    "sourceType", "OBSIDIAN",
                    "locator", tempVault.toAbsolutePath().toString(),
                    "label", "Smoke Obsidian Vault",
                    "maxDocuments", 5
            ));
            System.out.println("[SMOKE] POST /sources/connector => " + addedSource.toPrettyString());
            String sourceId = addedSource.path("id").asText();
            assertFalse(sourceId.isBlank(), "Expected source ID, got: " + addedSource);

            // 8. Run a REAL async crawl through HarnessMcpCrawlBridge -> kompile mcp-stdio -> crawl_documents
            JsonNode launch = postJson(client, "/api/fact-sheets/" + sheetId + "/sources/crawl", Map.of(
                    "sourceIds", List.of(sourceId),
                    "dryRun", false,
                    "steps", List.of("LOADING", "MARKDOWN_EXTRACTION", "CHUNKING", "LEXICAL_INDEX"),
                    "targetMode", "MERGE"
            ));
            System.out.println("[SMOKE] POST /sources/crawl => " + launch.toPrettyString());
            assertTrue(launch.path("ok").asBoolean(), "Crawl launch failed: " + launch);
            String jobId = launch.path("jobId").asText();
            assertFalse(jobId.isBlank(), "Expected async crawl jobId: " + launch);

            // 9. Poll GET /crawls/{jobId} until terminal
            JsonNode lastStatus = null;
            String state = "";
            boolean terminal = false;
            long deadline = System.currentTimeMillis() + 180_000L;
            while (System.currentTimeMillis() < deadline) {
                lastStatus = getJson(client, "/api/fact-sheets/" + sheetId + "/sources/crawls/" + jobId);
                JsonNode run = lastStatus.path("run");
                state = run.path("state").asText("");
                terminal = run.path("terminal").asBoolean(false);
                System.out.println("[SMOKE] Poll job " + jobId + " => state=" + state
                        + " terminal=" + terminal
                        + " kgraphSynced=" + run.path("kgraphSynced").asBoolean()
                        + " syncedNodes=" + run.path("syncedNodes")
                        + " syncedEdges=" + run.path("syncedEdges")
                        + " error=" + lastStatus.path("error").asText(""));
                if (terminal
                        || "COMPLETED".equalsIgnoreCase(state)
                        || "SUCCEEDED".equalsIgnoreCase(state)
                        || "FAILED".equalsIgnoreCase(state)
                        || "CANCELLED".equalsIgnoreCase(state)) {
                    break;
                }
                Thread.sleep(1500L);
            }
            assertNotNull(lastStatus);
            System.out.println("[SMOKE] Final status => " + lastStatus.toPrettyString());

            // 10. Fetch GET /crawls/{jobId}/result and GET /graph-link
            JsonNode result = getJson(client, "/api/fact-sheets/" + sheetId + "/sources/crawls/" + jobId + "/result");
            System.out.println("[SMOKE] GET /crawls/{jobId}/result => " + result.toPrettyString());
            JsonNode graphLink = getJson(client, "/api/fact-sheets/" + sheetId + "/sources/graph-link");
            System.out.println("[SMOKE] GET /graph-link => " + graphLink.toPrettyString());

            assertTrue("COMPLETED".equalsIgnoreCase(state) || "SUCCEEDED".equalsIgnoreCase(state),
                    "Expected crawl to complete cleanly, got state=" + state + " status=" + lastStatus);
            assertTrue(result.path("error").isMissingNode() || result.path("error").isNull(),
                    "Expected crawl result without error: " + result);
            assertTrue(lastStatus.path("run").path("kgraphSynced").asBoolean()
                            || result.path("run").path("kgraphSynced").asBoolean(),
                    "Expected crawled .kgraph archive to auto-sync into the Fact Sheet");
            assertTrue(graphLink.path("entityCount").asLong(0) > 0,
                    "Expected non-zero entities imported into Fact Sheet graph: " + graphLink);
        } finally {
            deleteQuietly(client, "/api/fact-sheets/" + sheetId);
        }
    }

    private static JsonNode getJson(HttpClient client, String path) throws Exception {
        return getJsonAbsolute(client, BASE_URL + path);
    }

    private static JsonNode getJsonAbsolute(HttpClient client, String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(180))
                .GET()
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertTrue(resp.statusCode() >= 200 && resp.statusCode() < 300,
                "GET " + url + " returned HTTP " + resp.statusCode() + ": " + resp.body());
        return MAPPER.readTree(resp.body());
    }

    private static JsonNode postJson(HttpClient client, String path, Object body) throws Exception {
        String json = MAPPER.writeValueAsString(body);
        HttpRequest req = HttpRequest.newBuilder(URI.create(BASE_URL + path))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertTrue(resp.statusCode() >= 200 && resp.statusCode() < 300,
                "POST " + path + " returned HTTP " + resp.statusCode() + ": " + resp.body());
        return MAPPER.readTree(resp.body());
    }

    private static void deleteQuietly(HttpClient client, String path) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(BASE_URL + path))
                    .timeout(Duration.ofSeconds(15))
                    .DELETE()
                    .build();
            client.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception ignored) {
            // Best-effort cleanup
        }
    }
}
