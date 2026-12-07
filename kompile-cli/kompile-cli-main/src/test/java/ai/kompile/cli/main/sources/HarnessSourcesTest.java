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

import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import ai.kompile.cli.main.chat.tools.SourcesTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tools.TranscriptSearchTool;
import ai.kompile.cli.main.onboarding.ExplainCommand;
import ai.kompile.cli.main.sync.PeerService;
import ai.kompile.cli.main.sync.PeerTls;
import ai.kompile.cli.main.sync.SyncProtocol;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("java.lang.System.properties")
class HarnessSourcesTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    @Test
    void mixPeerBlobStoreLocalDirAndExternalHarnessEndToEnd() throws Exception {
        String prevUserHome = System.getProperty("user.home");
        String prevKompileHome = System.getProperty("kompile.home");
        ChatSourceAdapter synthetic = fakeAdapter(
                "synth-harness", "Synthetic Harness", "ext-sess-99",
                "Check unicorn-quantum-signal from external harness",
                "External harness observed unicorn-quantum-signal.");

        ChatSourceRegistry prevRegistry = ChatSourceRegistry.getInstance();
        ChatSourceRegistry.setInstance(ChatSourceRegistry.of(List.of(synthetic)));
        try {
            // Host B: live writable TLS peer with a memory & transcript.
            Path userHomeB = temp.resolve("host-b-user");
            Path homeB = userHomeB.resolve(".kompile");
            Path projectB = temp.resolve("project-b");
            Files.createDirectories(projectB);
            write(homeB.resolve("memory/peer_rule.md"),
                    "# Peer Rule\nAlways verify unicorn-quantum-signal on peer host B.\n");
            write(homeB.resolve("conversations/peer-sess-1.txt"),
                    "[user]\nTesting unicorn-quantum-signal on peer B\n");
            PeerService peerSvcB = new PeerService(homeB, projectB, null);
            assertTrue(peerSvcB.execute(OM.createObjectNode()
                    .put("action", "init").put("confirmed", true)).path("ok").asBoolean(false));
            Path tokenB = homeB.resolve("peer/identity/token");
            ObjectNode listenReq = OM.createObjectNode()
                    .put("action", "listen")
                    .put("bind", "127.0.0.1")
                    .put("port", 0)
                    .put("confirmed", true);
            listenReq.putArray("components").add("memories").add("skills").add("transcripts");
            ObjectNode listenRes = peerSvcB.execute(listenReq);
            assertTrue(listenRes.path("ok").asBoolean(false), listenRes.toPrettyString());
            int portB = listenRes.path("port").asInt();
            String fpB = listenRes.path("fingerprint").asText();

            try {
                // Host A: local Kompile home + filesystem blob store + local shared dir + paired peer B.
                Path userHomeA = temp.resolve("host-a-user");
                Path homeA = userHomeA.resolve(".kompile");
                Path projectA = temp.resolve("project-a");
                Path blobRoot = temp.resolve("team-blob-store");
                Path sharedDir = temp.resolve("shared-nfs-dir");
                Files.createDirectories(projectA);
                Files.createDirectories(blobRoot);
                Files.createDirectories(sharedDir);
                System.setProperty("user.home", userHomeA.toString());
                System.setProperty("kompile.home", homeA.toString());

                // Seed local memory on Host A.
                write(homeA.resolve("memory/local_note.md"),
                        "# Local Note\nLocal host A saw unicorn-quantum-signal locally.\n");

                // Pair Host B as TLS peer on Host A.
                PeerService peerSvcA = new PeerService(homeA, projectA, null);
                ObjectNode addPeer = peerSvcA.execute(OM.createObjectNode()
                        .put("action", "add")
                        .put("peer", "gpu-box")
                        .put("address", "tls://127.0.0.1:" + portB)
                        .put("fingerprint", fpB)
                        .put("tokenFile", tokenB.toString())
                        .put("confirmed", true));
                assertTrue(addPeer.path("ok").asBoolean(false), addPeer.toPrettyString());

                // Configure filesystem blob store on Host A.
                BlobStoreConfig blobCfg = new BlobStoreConfig();
                BlobStoreConfig.StoreEntry storeEntry = new BlobStoreConfig.StoreEntry();
                storeEntry.provider = BlobStoreConfig.PROVIDER_FILESYSTEM;
                storeEntry.localPath = blobRoot.toString();
                storeEntry.readOnly = false;
                blobCfg.stores.put("team-archive", storeEntry);
                blobCfg.save(BlobStoreConfig.configFile(homeA));

                SourcesTool sourcesTool = new SourcesTool();
                ToolContext ctx = autoContext(projectA);

                // 1. Discover finds TLS peer, blob store, and synthetic external harness.
                ToolResult disc = sourcesTool.executeWithHome(OM.createObjectNode().put("action", "discover"), ctx, homeA);
                assertFalse(disc.isError(), disc.getOutput());
                assertTrue(disc.getOutput().contains("gpu-box"), disc.getOutput());
                assertTrue(disc.getOutput().contains("team-archive"), disc.getOutput());
                assertTrue(disc.getOutput().contains("synth-harness"), disc.getOutput());

                // 2. Auto-attach dry-run previews without saving; confirmed apply writes sources.json.
                ToolResult attachDry = sourcesTool.executeWithHome(
                        OM.createObjectNode().put("action", "auto_attach").put("dryRun", true), ctx, homeA);
                assertFalse(attachDry.isError(), attachDry.getOutput());
                assertFalse(Files.exists(HarnessSourceConfig.configFile(homeA)));

                ToolResult attachApply = sourcesTool.executeWithHome(
                        OM.createObjectNode().put("action", "auto_attach").put("dryRun", false).put("confirmed", true),
                        ctx, homeA);
                assertFalse(attachApply.isError(), attachApply.getOutput());
                assertTrue(Files.isRegularFile(HarnessSourceConfig.configFile(homeA)));

                // 3. Add a local-dir source explicitly.
                ToolResult addDir = sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "add")
                        .put("name", "shared-dir")
                        .put("type", "local-dir")
                        .put("ref", sharedDir.toString())
                        .put("mode", "read-write")
                        .put("priority", 50)
                        .put("confirmed", true), ctx, homeA);
                assertFalse(addDir.isError(), addDir.getOutput());

                // 4. Write harness components across blob-store, TLS peer, and local-dir!
                assertFalse(sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "write").put("source", "blob-team-archive")
                        .put("component", "memories").put("path", "blob_memory.md")
                        .put("content", "# Blob Memory\nStored unicorn-quantum-signal in team blob store.\n")
                        .put("confirmed", true), ctx, homeA).isError());

                assertFalse(sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "write").put("source", "blob-team-archive")
                        .put("component", "skills").put("path", "check-deploy/SKILL.md")
                        .put("content", "# Check Deploy\nVerify unicorn-quantum-signal before deploy.\n")
                        .put("confirmed", true), ctx, homeA).isError());

                assertFalse(sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "write").put("source", "blob-team-archive")
                        .put("component", "transcripts").put("path", "blob-sess-7.txt")
                        .put("content", "[user]\nBlob transcript mentioning unicorn-quantum-signal.\n")
                        .put("confirmed", true), ctx, homeA).isError());

                // Write directly to writable TLS peer source!
                ToolResult writePeer = sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "write").put("source", "peer-gpu-box")
                        .put("component", "memories").put("path", "pushed_to_peer.md")
                        .put("content", "# Pushed To Peer\nDirect write to peer host B.\n")
                        .put("confirmed", true), ctx, homeA);
                assertFalse(writePeer.isError(), writePeer.getOutput());
                assertTrue(Files.isRegularFile(homeB.resolve("memory/pushed_to_peer.md")));

                // Write to local-dir source!
                assertFalse(sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "write").put("source", "shared-dir")
                        .put("component", "prompts").put("path", "triage.md")
                        .put("content", "# Triage Prompt\nSearch unicorn-quantum-signal in shared dir.\n")
                        .put("confirmed", true), ctx, homeA).isError());

                // 5. Security guards: reject traversal, auth.json, machine-bound configs, and external-harness writes.
                assertTrue(sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "write").put("source", "blob-team-archive")
                        .put("component", "memories").put("path", "../escape.md")
                        .put("content", "bad").put("confirmed", true), ctx, homeA).isError());
                assertTrue(sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "write").put("source", "blob-team-archive")
                        .put("component", "config").put("path", "auth.json")
                        .put("content", "{}").put("confirmed", true), ctx, homeA).isError());
                assertTrue(sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "write").put("source", "blob-team-archive")
                        .put("component", "config").put("path", "nd4j-environment-config.json")
                        .put("content", "{}").put("confirmed", true), ctx, homeA).isError());
                assertTrue(sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "write").put("source", "synth-harness")
                        .put("component", "transcripts").put("path", "x.txt")
                        .put("content", "nope").put("confirmed", true), ctx, homeA).isError());

                // 6. Unified federated search mixes ALL 5 sources simultaneously!
                ToolResult searchAll = sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "search")
                        .put("query", "unicorn-quantum-signal"), ctx, homeA);
                assertFalse(searchAll.isError(), searchAll.getOutput());
                JsonNode searchJson = OM.readTree(searchAll.getOutput());
                Set<String> hitSources = new HashSet<>();
                for (JsonNode h : searchJson.path("hits")) {
                    hitSources.add(h.path("source").asText());
                }
                assertTrue(hitSources.contains("local"), "Missing local hit: " + searchAll.getOutput());
                assertTrue(hitSources.contains("blob-team-archive"), "Missing blob-store hit: " + searchAll.getOutput());
                assertTrue(hitSources.contains("peer-gpu-box"), "Missing peer hit: " + searchAll.getOutput());
                assertTrue(hitSources.contains("shared-dir"), "Missing local-dir hit: " + searchAll.getOutput());
                assertTrue(hitSources.contains("synth-harness"), "Missing external-harness hit: " + searchAll.getOutput());

                // 7. MemoryTool transparent integration: recall + direct write/read across sources!
                MemoryTool memoryTool = new MemoryTool();
                ToolResult memRecall = memoryTool.execute(OM.createObjectNode()
                        .put("action", "recall")
                        .put("query", "unicorn-quantum-signal")
                        .put("include_sources", true), ctx);
                assertFalse(memRecall.isError(), memRecall.getOutput());
                assertTrue(memRecall.getOutput().contains("blob-team-archive"), memRecall.getOutput());
                assertTrue(memRecall.getOutput().contains("peer-gpu-box"), memRecall.getOutput());

                ToolResult memWriteSrc = memoryTool.execute(OM.createObjectNode()
                        .put("action", "write")
                        .put("source", "blob-team-archive")
                        .put("file", "via_memory_tool.md")
                        .put("content", "Written transparently via MemoryTool"), ctx);
                assertFalse(memWriteSrc.isError(), memWriteSrc.getOutput());

                ToolResult memReadSrc = memoryTool.execute(OM.createObjectNode()
                        .put("action", "read")
                        .put("source", "blob-team-archive")
                        .put("file", "via_memory_tool.md"), ctx);
                assertFalse(memReadSrc.isError(), memReadSrc.getOutput());
                assertTrue(memReadSrc.getOutput().contains("Written transparently via MemoryTool"));

                // 8. TranscriptSearchTool transparent integration across blob-store + peer + external harness!
                TranscriptSearchTool txTool = new TranscriptSearchTool();
                ToolResult txSearch = txTool.execute(OM.createObjectNode()
                        .put("action", "search")
                        .put("pattern", "unicorn-quantum-signal")
                        .put("include_sources", true), ctx);
                assertFalse(txSearch.isError(), txSearch.getOutput());
                assertTrue(txSearch.getOutput().contains("blob-team-archive"), txSearch.getOutput());
                assertTrue(txSearch.getOutput().contains("peer-gpu-box"), txSearch.getOutput());
                assertTrue(txSearch.getOutput().contains("synth-harness"), txSearch.getOutput());

                ToolResult txReadBlob = txTool.execute(OM.createObjectNode()
                        .put("action", "read")
                        .put("session_id", "blob-sess-7")
                        .put("source", "blob-team-archive"), ctx);
                assertFalse(txReadBlob.isError(), txReadBlob.getOutput());
                assertTrue(txReadBlob.getOutput().contains("Blob transcript mentioning unicorn-quantum-signal"));

                // 9. Pull from blob store & external harness into local home; push local home to shared-dir.
                ToolResult pullRes = sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "pull")
                        .put("source", "blob-team-archive")
                        .put("dryRun", false)
                        .put("confirmed", true), ctx, homeA);
                assertFalse(pullRes.isError(), pullRes.getOutput());
                assertTrue(Files.isRegularFile(homeA.resolve("memory/blob_memory.md")));
                assertTrue(Files.isRegularFile(homeA.resolve("skills/check-deploy/SKILL.md")));

                ToolResult pullExt = sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "pull")
                        .put("source", "synth-harness")
                        .put("dryRun", false)
                        .put("confirmed", true), ctx, homeA);
                assertFalse(pullExt.isError(), pullExt.getOutput());
                assertTrue(Files.isRegularFile(homeA.resolve("conversations/imported-synth-harness-ext-sess-99.txt")));

                ToolResult pushRes = sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "push")
                        .put("source", "shared-dir")
                        .put("dryRun", false)
                        .put("confirmed", true)
                        .set("components", OM.createArrayNode().add("memories").add("skills")), ctx, homeA);
                assertFalse(pushRes.isError(), pushRes.getOutput());
                assertTrue(Files.isRegularFile(sharedDir.resolve("memory/local_note.md")));
                assertTrue(Files.isRegularFile(sharedDir.resolve("skills/check-deploy/SKILL.md")));

                // 10. CLI commands (kompile sources & kompile explain sources) + slash grammar parser.
                assertEquals(0, new CommandLine(new SourcesCommand()).execute("--home", homeA.toString(), "status"));
                assertEquals(0, new CommandLine(new SourcesCommand()).execute("--home", homeA.toString(), "test", "--json"));
                assertEquals(0, new CommandLine(new ExplainCommand()).execute("sources", "--json", "--home", homeA.toString()));

                SourcesTool.Command parsed = SourcesTool.parseCommand(
                        "add extra type=local-dir ref=/tmp/foo mode=read-only components=memories,skills priority=25");
                assertTrue(parsed.runs());
                assertEquals("add", parsed.params().path("action").asText());
                assertEquals("extra", parsed.params().path("name").asText());
                assertEquals("local-dir", parsed.params().path("type").asText());
                assertEquals("read-only", parsed.params().path("mode").asText());
                assertEquals(25, parsed.params().path("priority").asInt());

                // 11. Supervised child can read/search/discover/preview pull, but cannot mutate sources or write.
                ctx.markSupervisedChild();
                assertFalse(sourcesTool.executeWithHome(OM.createObjectNode().put("action", "status"), ctx, homeA).isError());
                assertFalse(sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "search").put("query", "unicorn-quantum-signal"), ctx, homeA).isError());
                assertFalse(sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "pull").put("source", "blob-team-archive").put("dryRun", true), ctx, homeA).isError());
                assertTrue(sourcesTool.executeWithHome(OM.createObjectNode()
                        .put("action", "write").put("source", "blob-team-archive")
                        .put("component", "memories").put("path", "child.md")
                        .put("content", "nope").put("confirmed", true), ctx, homeA).isError());
                assertTrue(memoryTool.execute(OM.createObjectNode()
                        .put("action", "write").put("source", "blob-team-archive")
                        .put("file", "child.md").put("content", "nope"), ctx).isError());
            } finally {
                peerSvcB.execute(OM.createObjectNode().put("action", "stop").put("confirmed", true));
            }
        } finally {
            ChatSourceRegistry.setInstance(prevRegistry);
            restoreProperty("user.home", prevUserHome);
            restoreProperty("kompile.home", prevKompileHome);
        }
    }

    @Test
    void transcriptItemsExcludeSidecarsSortNewestFirstAndPaginate() throws Exception {
        Path home = temp.resolve("paginated-home");
        Path convs = home.resolve("conversations");
        write(convs.resolve("sess-old.txt"), "old conversation");
        write(convs.resolve("sess-mid.txt"), "mid conversation");
        write(convs.resolve("sess-new.txt"), "new conversation");
        write(convs.resolve("sess-new.chat-config.json"), "{}");
        write(convs.resolve("sess-new.metrics.json"), "{}");
        write(convs.resolve("sess-new.enforcer.metrics.json"), "{}");
        write(convs.resolve("sess-new.ledger.jsonl"), "{}");

        Files.setLastModifiedTime(convs.resolve("sess-old.txt"),
                FileTime.from(Instant.parse("2026-01-01T00:00:00Z")));
        Files.setLastModifiedTime(convs.resolve("sess-mid.txt"),
                FileTime.from(Instant.parse("2026-06-01T00:00:00Z")));
        Files.setLastModifiedTime(convs.resolve("sess-new.txt"),
                FileTime.from(Instant.parse("2026-11-01T00:00:00Z")));

        HarnessSourceService svc = new HarnessSourceService(home, temp);
        ObjectNode page1 = svc.listItems("local", HarnessComponent.TRANSCRIPTS, "", null, 0, 2);
        assertEquals(3, page1.path("totalCount").asInt());
        assertEquals(2, page1.path("count").asInt());
        assertTrue(page1.path("hasMore").asBoolean());
        assertEquals("sess-new.txt", page1.path("items").get(0).path("path").asText());
        assertEquals("sess-mid.txt", page1.path("items").get(1).path("path").asText());

        ObjectNode page2 = svc.listItems("local", HarnessComponent.TRANSCRIPTS, "", null, 2, 2);
        assertEquals(3, page2.path("totalCount").asInt());
        assertEquals(1, page2.path("count").asInt());
        assertFalse(page2.path("hasMore").asBoolean());
        assertEquals("sess-old.txt", page2.path("items").get(0).path("path").asText());

        ObjectNode filtered = svc.listItems("local", HarnessComponent.TRANSCRIPTS, "", "mid", 0, 10);
        assertEquals(1, filtered.path("totalCount").asInt());
        assertEquals("sess-mid.txt", filtered.path("items").get(0).path("path").asText());

        // Peer list exposes local TLS fingerprint without leaking secrets once initialized.
        PeerService peerSvc = new PeerService(home, temp, null);
        assertTrue(peerSvc.execute(OM.createObjectNode().put("action", "init").put("confirmed", true))
                .path("ok").asBoolean());
        ObjectNode peerList = peerSvc.execute(OM.createObjectNode().put("action", "list"));
        assertTrue(peerList.path("localIdentityInitialized").asBoolean());
        assertFalse(peerList.path("localFingerprint").asText().isBlank());
        assertTrue(peerList.path("localTokenFile").asText().endsWith("token"));
    }

    @Test
    void externalHarnessMemoriesAutoSurfaceAsSourcesWithoutManualAttach() throws Exception {
        ChatSourceRegistry prevRegistry = ChatSourceRegistry.getInstance();
        ChatSourceRegistry.setInstance(ChatSourceRegistry.of(List.of()));
        try {
            Path fakeUser = temp.resolve("ext-mem-user");
            Path home = fakeUser.resolve(".kompile");
            Path workDir = temp.resolve("ext-mem-work");
            Files.createDirectories(home);
            Files.createDirectories(workDir);

            // Seed Hermes, Claude Code, Codex, and Antigravity memory stores plus local Kompile MEMORY.md.
            write(home.resolve("memory/MEMORY.md"), "# Kompile Memory\nOwn memory must never be clobbered.\n");
            write(fakeUser.resolve(".hermes/memories/MEMORY.md"),
                    "# Hermes Memory\nAlways run emerald-falcon-check before cutting a release.\n");
            write(fakeUser.resolve(".claude/CLAUDE.md"),
                    "# Claude Rules\nClaude prefers emerald-falcon-check with verbose logs.\n");
            write(fakeUser.resolve(".codex/AGENTS.md"),
                    "# Codex Instructions\nCodex validates emerald-falcon-check in CI.\n");
            write(fakeUser.resolve(".gemini/antigravity/knowledge/release/overview.md"),
                    "# Antigravity Knowledge\nAgy notes emerald-falcon-check invariant.\n");

            HarnessSourceService svc = new HarnessSourceService(home, workDir);

            // 1. status() surfaces all 4 third-party harnesses automatically with autoDetected=true (no sources.json yet!).
            assertFalse(Files.exists(HarnessSourceConfig.configFile(home)));
            ObjectNode st = svc.status();
            assertEquals(0, st.path("configuredCount").asInt());
            assertEquals(4, st.path("autoDetectedCount").asInt(), st.toPrettyString());
            assertEquals(0, st.path("discoveredUnattachedCount").asInt(), st.toPrettyString());

            Set<String> autoNames = new HashSet<>();
            for (JsonNode s : st.path("sources")) {
                assertTrue(s.path("autoDetected").asBoolean(false), s.toPrettyString());
                assertEquals(HarnessSourceConfig.TYPE_EXTERNAL_HARNESS, s.path("type").asText());
                assertEquals(HarnessSourceConfig.MODE_READ_ONLY, s.path("mode").asText());
                autoNames.add(s.path("name").asText());
            }
            assertTrue(autoNames.containsAll(List.of("hermes", "claude-code", "codex", "agy")),
                    "Expected all 4 external harnesses, got: " + autoNames);

            // 2. Browse (listItems), readItem, and testSource work immediately on auto-detected sources.
            ObjectNode hermesItems = svc.listItems("hermes", HarnessComponent.MEMORIES, "", null, 0, 50);
            assertTrue(hermesItems.path("ok").asBoolean());
            assertEquals(1, hermesItems.path("totalCount").asInt(), hermesItems.toPrettyString());
            String hermesPath = hermesItems.path("items").get(0).path("path").asText();

            ObjectNode hermesContent = svc.read("hermes", HarnessComponent.MEMORIES, hermesPath, 1, 100);
            assertTrue(hermesContent.path("content").asText().contains("emerald-falcon-check"),
                    hermesContent.toPrettyString());

            ObjectNode health = svc.test("hermes");
            assertTrue(health.path("ok").asBoolean(), health.toPrettyString());

            // 3. Federated search finds matches across all 4 auto-detected external harnesses!
            ObjectNode search = svc.search("emerald-falcon-check", Set.of(HarnessComponent.MEMORIES), "all", false, true, 50);
            Set<String> hitSources = new HashSet<>();
            for (JsonNode h : search.path("hits")) {
                hitSources.add(h.path("source").asText());
            }
            assertTrue(hitSources.containsAll(List.of("hermes", "claude-code", "codex", "agy")),
                    "Expected search hits from all 4 external harnesses, got: " + hitSources);

            // 4. Pulling Hermes's MEMORY.md namespaces it safely without overwriting Kompile's own MEMORY.md.
            ObjectNode pull = svc.pull("hermes", Set.of(HarnessComponent.MEMORIES), List.of(), false, true);
            assertTrue(pull.path("ok").asBoolean(), pull.toPrettyString());
            assertEquals(1, pull.path("itemCount").asInt());
            String destPath = pull.path("items").get(0).path("localPath").asText();
            assertTrue(destPath.startsWith("imported-hermes-") && destPath.endsWith(".md"),
                    "Expected safe namespaced pull path, got: " + destPath);
            assertTrue(Files.readString(home.resolve("memory/MEMORY.md")).contains("Own memory must never be clobbered"));
            assertTrue(Files.readString(home.resolve("memory").resolve(destPath)).contains("emerald-falcon-check"));
        } finally {
            ChatSourceRegistry.setInstance(prevRegistry);
        }
    }

    private static ChatSourceAdapter fakeAdapter(String id, String displayName,
                                                 String sessionId, String userText, String assistantText) {
        return new ChatSourceAdapter() {
            @Override public String id() { return id; }
            @Override public String displayName() { return displayName; }
            @Override public SourceInfo discover() { return SourceInfo.available(id, displayName, "/synthetic/" + id, 1); }
            @Override public List<ChatSessionSummary> list() {
                return List.of(new ChatSessionSummary(
                        sessionId, id, displayName + " session", id, 2, System.currentTimeMillis(), "/work"));
            }
            @Override public List<ChatTurn> readTurns(String sid) {
                if (!sessionId.equals(sid)) return List.of();
                return List.of(
                        new ChatTurn("user", userText, Instant.now()),
                        new ChatTurn("assistant", assistantText, Instant.now()));
            }
        };
    }

    private static ToolContext autoContext(Path workDir) {
        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        return new ToolContext("sources-test", null, perms, workDir, null);
    }

    private static void write(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }
}
