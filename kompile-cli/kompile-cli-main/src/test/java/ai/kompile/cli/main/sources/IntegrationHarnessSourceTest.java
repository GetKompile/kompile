/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sources;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.source.ErpConnectionCredentials;
import ai.kompile.cli.main.auth.source.ObsidianVaultRegistry;
import ai.kompile.cli.main.auth.source.SourceCredentialResolver;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.SourcesTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class IntegrationHarnessSourceTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    @Test
    void obsidianRedditAndNotionAutoSurfaceAndWorkAcrossBrowseSearchReadAndPull() throws Exception {
        ChatSourceRegistry prevRegistry = ChatSourceRegistry.getInstance();
        ChatSourceRegistry.setInstance(ChatSourceRegistry.of(List.of()));
        try {
            Path fakeUser = temp.resolve("int-user");
            Path home = fakeUser.resolve(".kompile");
            Path workDir = temp.resolve("int-work");
            Path vaultDir = temp.resolve("my-obsidian-vault");
            Files.createDirectories(home);
            Files.createDirectories(workDir);

            // Seed Kompile's own MEMORY.md to prove pulls never clobber it.
            write(home.resolve("memory/MEMORY.md"), "# Kompile Memory\nDo not overwrite me.\n");

            // 1. Seed a real Obsidian vault profile + nested notes (plus ignored .obsidian & .trash files).
            write(vaultDir.resolve("Architecture/Memory.md"),
                    "# Vault Architecture\nObsidian note tracking cobalt-aurora-signal across teams.\n");
            write(vaultDir.resolve("Daily/2026-12-08.md"),
                    "# Daily Log\nReviewed cobalt-aurora-signal rollout checklist.\n");
            write(vaultDir.resolve(".obsidian/workspace.json"), "{\"secret\":\"ignore\"}");
            write(vaultDir.resolve(".trash/old-note.md"), "cobalt-aurora-signal in trash must be ignored");

            CredentialStore creds = new CredentialStore(home.resolve(CredentialStore.AUTH_FILE));
            ObsidianVaultRegistry vaults = new ObsidianVaultRegistry(
                    home.resolve("config").resolve(ObsidianVaultRegistry.CONFIG_FILE), creds);
            vaults.save("work", vaultDir.toString(), null, null, true, true, 15);

            // 2. Seed connected Reddit & Notion credentials in profile-scoped auth.json + workspace external crawl snapshots.
            creds.putApiKey("reddit", "default", "fake-reddit-token", false);
            creds.putApiKey("notion", "default", "fake-notion-token", false);
            write(workDir.resolve("data/knowledge-sources/default/external/reddit-localllama/post-42.md"),
                    "# r/LocalLLaMA Discussion\nBenchmarking cobalt-aurora-signal on local GPUs.\n");
            write(workDir.resolve("data/knowledge-sources/default/external/notion-wiki/runbook.md"),
                    "# Notion Runbook\nProduction cobalt-aurora-signal deployment procedure.\n");

            HarnessSourceService svc = new HarnessSourceService(home, workDir);

            // status() automatically surfaces obsidian-work, reddit, and notion with autoDetected=true!
            ObjectNode status = svc.status();
            assertEquals(0, status.path("configuredCount").asInt());
            assertEquals(3, status.path("autoDetectedCount").asInt(), status.toPrettyString());
            assertEquals(0, status.path("discoveredUnattachedCount").asInt(), status.toPrettyString());

            Set<String> names = new HashSet<>();
            for (JsonNode s : status.path("sources")) {
                assertTrue(s.path("autoDetected").asBoolean(false), s.toPrettyString());
                assertEquals(HarnessSourceConfig.TYPE_INTEGRATION, s.path("type").asText());
                assertEquals(HarnessSourceConfig.MODE_READ_ONLY, s.path("mode").asText());
                names.add(s.path("name").asText());
            }
            assertTrue(names.containsAll(List.of("obsidian-work", "reddit", "notion")),
                    "Expected obsidian-work, reddit, notion; got: " + names);

            // Browse Obsidian vault: excludes .obsidian/ and .trash/, lists 2 real Markdown notes.
            ObjectNode obsItems = svc.listItems("obsidian-work", HarnessComponent.MEMORIES, "", null, 0, 50);
            assertEquals(2, obsItems.path("totalCount").asInt(), obsItems.toPrettyString());

            // Read a note from Obsidian and a snapshot from Notion.
            ObjectNode obsRead = svc.read("obsidian-work", HarnessComponent.MEMORIES, "Architecture/Memory.md", 1, 50);
            assertTrue(obsRead.path("content").asText().contains("cobalt-aurora-signal"));

            ObjectNode notionItems = svc.listItems("notion", HarnessComponent.MEMORIES, "", null, 0, 50);
            assertEquals(1, notionItems.path("totalCount").asInt(), notionItems.toPrettyString());
            String notionPath = notionItems.path("items").get(0).path("path").asText();
            ObjectNode notionRead = svc.read("notion", HarnessComponent.MEMORIES, notionPath, 1, 50);
            assertTrue(notionRead.path("content").asText().contains("Production cobalt-aurora-signal"));

            // Health checks report ok=true for Obsidian, Reddit, and Notion without leaking tokens!
            ObjectNode healthAll = svc.test("all");
            assertTrue(healthAll.path("ok").asBoolean(), healthAll.toPrettyString());
            assertFalse(healthAll.toString().contains("fake-reddit-token"));
            assertFalse(healthAll.toString().contains("fake-notion-token"));

            // Unified federated search returns hits from Obsidian, Reddit, and Notion together!
            ObjectNode search = svc.search("cobalt-aurora-signal", Set.of(HarnessComponent.MEMORIES), "all", false, true, 50);
            Set<String> hitSources = new HashSet<>();
            for (JsonNode h : search.path("hits")) {
                hitSources.add(h.path("source").asText());
            }
            assertTrue(hitSources.containsAll(List.of("obsidian-work", "reddit", "notion")),
                    "Expected search hits across obsidian-work, reddit, notion; got: " + hitSources);

            // Pull from Obsidian safely namespaces destination filenames without clobbering MEMORY.md.
            ObjectNode pull = svc.pull("obsidian-work", Set.of(HarnessComponent.MEMORIES),
                    List.of("Architecture/Memory.md"), false, true);
            assertTrue(pull.path("ok").asBoolean(), pull.toPrettyString());
            String localPath = pull.path("items").get(0).path("localPath").asText();
            assertTrue(localPath.startsWith("imported-obsidian-work-") && localPath.endsWith(".md"), localPath);
            assertTrue(Files.readString(home.resolve("memory/MEMORY.md")).contains("Do not overwrite me."));
            assertTrue(Files.readString(home.resolve("memory").resolve(localPath)).contains("cobalt-aurora-signal"));

            // Adding an explicit scoped Reddit source via SourcesTool persists cleanly and suppresses duplicate bare reddit.
            SourcesTool sourcesTool = new SourcesTool();
            ToolContext ctx = autoContext(workDir);
            ToolResult added = sourcesTool.executeWithHome(OM.createObjectNode()
                    .put("action", "add")
                    .put("name", "ml-reddit")
                    .put("type", "integration")
                    .put("ref", "reddit:r/LocalLLaMA")
                    .put("confirmed", true), ctx, home);
            assertFalse(added.isError(), added.getOutput());

            ObjectNode afterAdd = svc.status();
            assertEquals(1, afterAdd.path("configuredCount").asInt());
            Set<String> afterNames = new HashSet<>();
            for (JsonNode s : afterAdd.path("sources")) {
                afterNames.add(s.path("name").asText());
            }
            assertTrue(afterNames.contains("ml-reddit"));
            assertFalse(afterNames.contains("reddit"), "Explicit scoped reddit source should supersede bare auto-detected reddit");

            // Invalid provider ref is rejected before saving.
            ToolResult bad = sourcesTool.executeWithHome(OM.createObjectNode()
                    .put("action", "add")
                    .put("name", "bad-int")
                    .put("type", "integration")
                    .put("ref", "unknown-provider:abc")
                    .put("confirmed", true), ctx, home);
            assertTrue(bad.isError());
        } finally {
            ChatSourceRegistry.setInstance(prevRegistry);
        }
    }

    @Test
    void connectorMaterializesOnDemandAndServesSubsequentReadsFromCache() throws Exception {
        Path home = temp.resolve("cache-home");
        Path workDir = temp.resolve("cache-work");
        Files.createDirectories(home);
        Files.createDirectories(workDir);

        AtomicInteger materializeCalls = new AtomicInteger();
        IntegrationHarnessSource.Materializer fakeMaterializer = (sourceType, locator, props, targetDir, maxDocs) -> {
            materializeCalls.incrementAndGet();
            assertEquals("REDDIT", sourceType);
            assertEquals("r/MachineLearning", locator);
            write(targetDir.resolve("thread-1.md"), "# r/MachineLearning\nFresh quantized-kernel-signal post.\n");
        };

        try (IntegrationHarnessSource src = new IntegrationHarnessSource(
                "reddit-ml", "reddit:r/MachineLearning", home, workDir, true, fakeMaterializer)) {
            List<HarnessSource.SourceItem> items = src.list(HarnessComponent.MEMORIES, "");
            assertEquals(1, items.size());
            assertEquals(1, materializeCalls.get());

            // Subsequent search and read hit the warm cache (no extra upstream fetch).
            List<HarnessSource.SourceHit> hits = src.search("quantized-kernel-signal", Set.of(HarnessComponent.MEMORIES), 10);
            assertEquals(1, hits.size());
            assertEquals(1, materializeCalls.get());

            HarnessSource.SourceContent content = src.read(HarnessComponent.MEMORIES, items.get(0).path(), 1, 50);
            assertTrue(content.content().contains("quantized-kernel-signal"));
            assertEquals(1, materializeCalls.get());

            // Write is rejected because integration sources are read-only.
            assertThrows(UnsupportedOperationException.class,
                    () -> src.write(HarnessComponent.MEMORIES, "note.md", "nope"));
        }
    }

    @Test
    void obsidianRestOnlyVaultListsSearchesReadsAndHealthChecks() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/vault/", exchange -> {
                if (!"Bearer obs-rest-secret".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    exchange.close();
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                String body;
                String ct;
                if ("/vault/".equals(path)) {
                    body = "{\"files\":[\"Notes/\",\"root.md\",\".obsidian/\"]}";
                    ct = "application/json";
                } else if ("/vault/Notes/".equals(path)) {
                    body = "{\"files\":[\"rest-note.md\"]}";
                    ct = "application/json";
                } else if ("/vault/root.md".equals(path)) {
                    body = "# Root Note\nTop-level Obsidian REST note.\n";
                    ct = "text/markdown";
                } else if ("/vault/Notes/rest-note.md".equals(path)) {
                    body = "# REST Note\nCaptured obsidian-rest-beacon over Local REST API.\n";
                    ct = "text/markdown";
                } else {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                    return;
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", ct);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
            String restUrl = "http://127.0.0.1:" + server.getAddress().getPort();

            Path home = temp.resolve("rest-obs-home");
            Path work = temp.resolve("rest-obs-work");
            Files.createDirectories(home);
            Files.createDirectories(work);
            CredentialStore creds = new CredentialStore(home.resolve(CredentialStore.AUTH_FILE));
            ObsidianVaultRegistry vaults = new ObsidianVaultRegistry(
                    home.resolve("config").resolve(ObsidianVaultRegistry.CONFIG_FILE), creds);
            vaults.save("remote", "", restUrl, "obs-rest-secret", true, false, 15);

            try (IntegrationHarnessSource src = new IntegrationHarnessSource("obsidian-remote", "obsidian:remote", home, work, true)) {
                ObjectNode health = src.health();
                assertTrue(health.path("ok").asBoolean(), health.toPrettyString());
                assertEquals("rest", health.path("transport").asText());

                List<HarnessSource.SourceItem> items = src.list(HarnessComponent.MEMORIES, "");
                assertEquals(2, items.size());

                List<HarnessSource.SourceHit> hits = src.search("obsidian-rest-beacon", Set.of(HarnessComponent.MEMORIES), 10);
                assertEquals(1, hits.size());
                assertEquals("Notes/rest-note.md", hits.get(0).path());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void richLocatorMappingErpDiscoveryAndCredentialResolutionFixes() throws Exception {
        Path home = temp.resolve("rich-map-home");
        Path work = temp.resolve("rich-map-work");
        Files.createDirectories(home);
        Files.createDirectories(work);

        // 1. Locator-to-metadata mapping across all connectors.
        assertEquals("workspace", new IntegrationHarnessSource("n", "notion", home, work, true)
                .buildMaterializeRequest().locator());
        assertEquals("home", new IntegrationHarnessSource("r", "reddit", home, work, true)
                .buildMaterializeRequest().locator());

        // Public Reddit subreddit reports ok=true with publicFallback=true even without OAuth!
        ObjectNode pubRedditHealth = new IntegrationHarnessSource("r-pub", "reddit:r/LocalLLaMA", home, work, true).health();
        assertTrue(pubRedditHealth.path("ok").asBoolean(), pubRedditHealth.toPrettyString());
        assertTrue(pubRedditHealth.path("publicFallback").asBoolean());

        var discordReq = new IntegrationHarnessSource("d", "discord:99887766/111,222", home, work, true).buildMaterializeRequest();
        assertEquals("99887766", discordReq.locator());
        assertEquals("111,222", discordReq.properties().get("channelIds"));

        var jiraReq = new IntegrationHarnessSource("j", "jira:https://acme.atlassian.net|ENG", home, work, true).buildMaterializeRequest();
        assertEquals("https://acme.atlassian.net", jiraReq.locator());
        assertEquals("project = ENG ORDER BY updated DESC", jiraReq.properties().get("jql"));

        var confReq = new IntegrationHarnessSource("c", "confluence:https://acme.atlassian.net/wiki/spaces/ARCH/overview", home, work, true).buildMaterializeRequest();
        assertEquals("https://acme.atlassian.net/wiki", confReq.locator());
        assertEquals("ARCH", confReq.properties().get("spaceKey"));

        var gmailReq = new IntegrationHarnessSource("g", "gmail:label:inbox", home, work, true).buildMaterializeRequest();
        assertEquals("label:inbox", gmailReq.properties().get("gmailQuery"));

        var driveReq = new IntegrationHarnessSource("gd", "gdrive:folder:fld-42", home, work, true).buildMaterializeRequest();
        assertEquals("fld-42", driveReq.properties().get("folderId"));

        var emailReq = new IntegrationHarnessSource("em", "email:alice@imap.example.com:993/INBOX", home, work, true).buildMaterializeRequest();
        assertEquals("alice", emailReq.properties().get("username"));
        assertEquals("imap.example.com", emailReq.properties().get("host"));
        assertEquals(993, emailReq.properties().get("port"));
        assertEquals("INBOX", emailReq.properties().get("folders"));

        // 2. Atlassian static API token resolves to apiToken (Basic), never Bearer accessToken.
        CredentialStore creds = new CredentialStore(home.resolve(CredentialStore.AUTH_FILE));
        ManagedCredential atlCred = ManagedCredential.apiKey(
                "atl-static-tok", Map.of("email", "alice@acme.test"));
        creds.put("atlassian", "default", atlCred, true);

        SourceCredentialResolver resolver = SourceCredentialResolver.forStore(creds);
        Map<String, Object> jiraProps = new LinkedHashMap<>();
        resolver.resolveStoredCredentials("JIRA", jiraProps);
        assertEquals("atl-static-tok", jiraProps.get("apiToken"));
        assertEquals("alice@acme.test", jiraProps.get("email"));
        assertNull(jiraProps.get("accessToken"));

        // Reddit public fallback does not throw when no Reddit OAuth token is stored.
        Map<String, Object> redditProps = new LinkedHashMap<>();
        assertDoesNotThrow(() -> resolver.resolveStoredCredentials("REDDIT", redditProps));

        // 3. Saved ERP connection is auto-discovered and resolves cleanly through profile-scoped CredentialStore.
        ErpConnectionCredentials.save(creds, "ODATA", "prod-odata",
                "https://erp.example.com/odata", "", "svc", "erp-secret", 0L);
        HarnessSourceRegistry registry = new HarnessSourceRegistry(home, work);
        List<HarnessSourceRegistry.DiscoveredBackend> discovered = registry.discoverIntegrations(null);
        assertTrue(discovered.stream().anyMatch(d -> "erp:odata:prod-odata".equals(d.ref())),
                "Expected ERP connection to be discovered, got: " + discovered);
    }

    private static ToolContext autoContext(Path workDir) {
        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        return new ToolContext("integration-sources-test", null, perms, workDir, null);
    }

    private static void write(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }
}
