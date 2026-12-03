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
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import ai.kompile.cli.main.chat.tools.PeerTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tools.TranscriptSearchTool;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("java.lang.System.properties")
class PeerFederatedSearchTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    private Path identity;
    private String pin;
    private String token;

    @BeforeEach
    void initIdentity() throws Exception {
        identity = temp.resolve("identity");
        PeerTls.init(identity);
        pin = PeerTls.fingerprint(identity.resolve("identity.p12"), identity.resolve("password"));
        token = PeerTls.readSecret(identity.resolve("token"));
    }

    @Test
    void federatedSearchQueriesLocalAndPeersAcrossComponentsWithoutTransferringFiles() throws Exception {
        Path homeA = temp.resolve("home-a");
        Path projA = temp.resolve("proj-a");
        Path homeB = temp.resolve("home-b");
        Path projB = temp.resolve("proj-b");

        // Box A local files.
        write(homeA.resolve("memory/local_note.md"), """
                ---
                name: local-cuda-note
                description: Local CUDA replay cache behavior
                type: reference
                ---
                Local host observes DspPlanDiskCache hit on startup.
                """);
        write(homeA.resolve("skills/local-skill/SKILL.md"), "# Local skill\nUse DspPlanDiskCache check.\n");
        write(homeA.resolve("conversations/local-sess-1.txt"), """
                # Kompile Conversation Transcript
                # Agent: gemini
                # Working Directory: /work/local
                # Started: 2026-11-30 10:00:00
                > Check local DspPlanDiskCache status
                < Local cache hit confirmed.
                """);

        // Box B remote files (transcripts exposed via searchComponents ONLY — NOT sync components!).
        write(homeB.resolve("memory/remote_vulkan.md"), """
                ---
                name: remote-vulkan-note
                description: Remote Vulkan pipeline diagnostics
                type: project
                ---
                Remote box B diagnosed DspPlanDiskCache invalidation after BuildStamp bump.
                """);
        write(homeB.resolve("skills/remote-bench/SKILL.md"), "# Remote bench\nRun DspPlanDiskCache verification.\n");
        write(homeB.resolve("conversations/remote-sess-42.txt"), """
                # Kompile Conversation Transcript
                # Agent: claude
                # Working Directory: /work/remote
                # Started: 2026-11-30 11:30:00
                > Investigate DspPlanDiskCache invalidation on box B
                < Confirmed BuildStamp mismatch forced clean plan rebuild.
                """);
        write(homeB.resolve("auth.json"), "{\"apiKey\":\"super-secret-DspPlanDiskCache\"}");

        CoordinationStateManager coordA = new CoordinationStateManager(projA, "agent-a", SyncProtocol.mapper());
        CoordinationStateManager coordB = new CoordinationStateManager(projB, "agent-b", SyncProtocol.mapper());
        SyncPaths mountsB = new SyncPaths(homeB, SyncScope.GLOBAL, temp);

        // Expose skills/memories for sync, plus transcripts ONLY for read-only search/read.
        List<String> syncFamilies = List.of("skills", "memories");
        List<String> searchFamilies = List.of("skills", "memories", "transcripts");
        try (PeerServer serverB = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(identity.resolve("identity.p12"), identity.resolve("password")),
                token,
                () -> PeerService.handler(mountsB, syncFamilies, coordB, false, false, false, true, searchFamilies))) {

            PeerService svcA = new PeerService(homeA, projA, coordA);
            pair(svcA, "box-b", serverB.port());

            // Register an unreachable peer as well to verify non-fatal error reporting.
            ObjectNode deadAdd = args("add")
                    .put("peer", "offline-box")
                    .put("address", "tls://127.0.0.1:1")
                    .put("fingerprint", "f".repeat(64))
                    .put("tokenFile", identity.resolve("token").toString())
                    .put("confirmed", true);
            svcA.execute(deadAdd);

            // Federated search across memories, skills, and transcripts (local + all peers).
            ObjectNode searchReq = args("search")
                    .put("query", "DspPlanDiskCache")
                    .put("limit", 50);
            searchReq.putArray("components").add("memories").add("skills").add("transcripts");
            ObjectNode result = svcA.execute(searchReq);
            assertTrue(result.path("ok").asBoolean(), result.toPrettyString());
            assertTrue(result.path("localMatches").asInt() >= 3, result.toPrettyString());
            assertTrue(result.path("peerMatches").asInt() >= 3, result.toPrettyString());
            assertTrue(result.path("peerErrors").has("offline-box"), result.toPrettyString());

            // Confirm secrets were never searched or leaked.
            assertFalse(result.toString().contains("super-secret"), result.toPrettyString());

            // Confirm zero remote files were copied onto Box A's disk!
            assertFalse(Files.exists(homeA.resolve("conversations/remote-sess-42.txt")));
            assertFalse(Files.exists(homeA.resolve("memory/remote_vulkan.md")));
            assertFalse(Files.exists(homeA.resolve("skills/remote-bench/SKILL.md")));

            // Verify transcripts are search-only (sync fetch on transcripts MUST still fail closed).
            try (PeerConnection conn = new PeerConnection("tls://127.0.0.1:" + serverB.port(), pin, token)) {
                ObjectNode fetchTx = SyncProtocol.request(1, SyncProtocol.OP_FETCH);
                fetchTx.putObject("entry").put("component", "transcripts").put("path", "remote-sess-42.txt");
                assertThrows(IOException.class, () -> conn.request(fetchTx));
            }

            // Verify paged peer_read works for transcripts (by prefix), memories, and skills, and rejects credentials/traversal.
            ObjectNode readTx = svcA.execute(args("read")
                    .put("peer", "box-b").put("component", "transcripts").put("path", "remote-sess-42").put("offset", 1).put("limit", 50));
            assertTrue(readTx.path("ok").asBoolean(), readTx.toPrettyString());
            assertTrue(readTx.path("content").asText().contains("BuildStamp mismatch"));

            ObjectNode readMem = svcA.execute(args("read")
                    .put("peer", "box-b").put("component", "memories").put("path", "remote_vulkan.md"));
            assertTrue(readMem.path("ok").asBoolean());
            assertTrue(readMem.path("content").asText().contains("Remote Vulkan pipeline diagnostics"));

            assertThrows(IOException.class, () -> svcA.execute(args("read")
                    .put("peer", "box-b").put("component", "credentials").put("path", "auth.json")));
            assertThrows(IOException.class, () -> svcA.execute(args("read")
                    .put("peer", "box-b").put("component", "memories").put("path", "../auth.json")));
        }
    }

    @Test
    void listenerWithAllowSearchFalseRejectsSearchAndRead() throws Exception {
        Path homeA = temp.resolve("nosearch-a");
        Path homeB = temp.resolve("nosearch-b");
        write(homeB.resolve("skills/s/SKILL.md"), "needle");
        CoordinationStateManager coord = new CoordinationStateManager(temp.resolve("proj"), "a", SyncProtocol.mapper());
        SyncPaths mountsB = new SyncPaths(homeB, SyncScope.GLOBAL, temp);

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(identity.resolve("identity.p12"), identity.resolve("password")),
                token,
                () -> PeerService.handler(mountsB, List.of("skills"), coord, false, false, false, false, List.of("skills")))) {
            try (PeerConnection conn = new PeerConnection("tls://127.0.0.1:" + server.port(), pin, token)) {
                JsonNode status = conn.request(SyncProtocol.request(1, "status"));
                assertFalse(status.path("allowSearch").asBoolean(true));
                ObjectNode search = SyncProtocol.request(2, PeerSearchHandler.OP_SEARCH).put("query", "needle");
                assertThrows(IOException.class, () -> conn.request(search));
                ObjectNode read = SyncProtocol.request(3, PeerSearchHandler.OP_READ)
                        .put("component", "skills").put("path", "s/SKILL.md");
                assertThrows(IOException.class, () -> conn.request(read));
            }
        }
    }

    @Test
    void memoryToolAndTranscriptSearchToolQueryLocalAndPeersWithoutTransfer() throws Exception {
        String prevUserHome = System.getProperty("user.home");
        String prevKompileHome = System.getProperty("kompile.home");
        try {
            Path userA = temp.resolve("tool-user-a");
            Path homeA = userA.resolve(".kompile");
            Path workA = temp.resolve("tool-work-a");
            Path homeB = temp.resolve("tool-home-b");
            Path workB = temp.resolve("tool-work-b");
            Files.createDirectories(workA);
            Files.createDirectories(workB);

            write(workA.resolve(".kompile/memory/local_mem.md"), """
                    ---
                    name: local-kernel-mem
                    description: Local kernel note about FlashAttention
                    type: reference
                    ---
                    Local FlashAttention tuning baseline.
                    """);
            write(homeB.resolve("memory/peer_mem.md"), """
                    ---
                    name: peer-kernel-mem
                    description: Peer kernel note about FlashAttention
                    type: project
                    ---
                    Peer B observed FlashAttention warp occupancy win.
                    """);
            write(homeA.resolve("conversations/local-chat-1.txt"), """
                    # Kompile Conversation Transcript
                    # Agent: gemini
                    # Working Directory: /work/a
                    # Started: 2026-11-30 09:00:00
                    > Local FlashAttention benchmark
                    < Local throughput 120 tok/s.
                    """);
            write(homeB.resolve("conversations/peer-chat-99.txt"), """
                    # Kompile Conversation Transcript
                    # Agent: claude
                    # Working Directory: /work/b
                    # Started: 2026-11-30 12:00:00
                    > Remote FlashAttention benchmark on peer B
                    < Peer B reached 210 tok/s.
                    """);

            System.setProperty("user.home", userA.toString());
            System.setProperty("kompile.home", homeA.toString());

            CoordinationStateManager coordB = new CoordinationStateManager(workB, "b", SyncProtocol.mapper());
            SyncPaths mountsB = new SyncPaths(homeB, SyncScope.GLOBAL, temp);
            try (PeerServer serverB = new PeerServer("127.0.0.1", 0,
                    PeerTls.serverContext(identity.resolve("identity.p12"), identity.resolve("password")),
                    token,
                    () -> PeerService.handler(mountsB, List.of("memories"), coordB, false, false, false, true,
                            List.of("memories", "transcripts")))) {

                PeerService peerSvc = new PeerService(homeA, workA,
                        new CoordinationStateManager(workA, "a", SyncProtocol.mapper()));
                pair(peerSvc, "gpu-peer", serverB.port());

                PermissionService perms = new PermissionService();
                perms.setAutoApproveAll(true);
                ToolContext ctx = new ToolContext("test-sess", null, perms, workA, null);

                // 1. MemoryTool: recall + search with include_peers=true returns both local and peer memories.
                MemoryTool memTool = new MemoryTool();
                ToolResult recallRes = memTool.execute(OM.createObjectNode()
                        .put("action", "recall")
                        .put("query", "FlashAttention")
                        .put("include_peers", true), ctx);
                assertFalse(recallRes.isError(), recallRes.getOutput());
                assertTrue(recallRes.getOutput().contains("local-kernel-mem"), recallRes.getOutput());
                assertTrue(recallRes.getOutput().contains("[peer:gpu-peer]"), recallRes.getOutput());
                assertTrue(recallRes.getOutput().contains("peer-kernel-mem"), recallRes.getOutput());

                // MemoryTool: direct peer read pages remote file without saving locally.
                ToolResult memRead = memTool.execute(OM.createObjectNode()
                        .put("action", "read")
                        .put("peer", "gpu-peer")
                        .put("file", "peer_mem.md")
                        .put("scope", "global"), ctx);
                assertFalse(memRead.isError(), memRead.getOutput());
                assertTrue(memRead.getOutput().contains("warp occupancy win"), memRead.getOutput());
                assertFalse(Files.exists(homeA.resolve("memory/peer_mem.md")));

                // 2. TranscriptSearchTool: fulltext & grep search with include_peers=true returns local + peer hits.
                TranscriptSearchTool txTool = new TranscriptSearchTool();
                ToolResult fulltextRes = txTool.execute(OM.createObjectNode()
                        .put("action", "fulltext")
                        .put("query", "FlashAttention")
                        .put("include_peers", true), ctx);
                assertFalse(fulltextRes.isError(), fulltextRes.getOutput());
                assertTrue(fulltextRes.getOutput().contains("local-chat-1"), fulltextRes.getOutput());
                assertTrue(fulltextRes.getOutput().contains("[peer:gpu-peer] peer-chat-99"), fulltextRes.getOutput());

                ToolResult grepRes = txTool.execute(OM.createObjectNode()
                        .put("action", "search")
                        .put("pattern", "210 tok/s")
                        .put("include_peers", true), ctx);
                assertFalse(grepRes.isError(), grepRes.getOutput());
                assertTrue(grepRes.getOutput().contains("[peer:gpu-peer] peer-chat-99"), grepRes.getOutput());

                // TranscriptSearchTool: read with include_peers=true pages peer transcript without local copy.
                ToolResult txRead = txTool.execute(OM.createObjectNode()
                        .put("action", "read")
                        .put("session_id", "peer-chat-99")
                        .put("include_peers", true), ctx);
                assertFalse(txRead.isError(), txRead.getOutput());
                assertTrue(txRead.getOutput().contains("Peer B reached 210 tok/s"), txRead.getOutput());
                assertFalse(Files.exists(homeA.resolve("conversations/peer-chat-99.txt")));

                // 3. PeerTool: supervised child CAN execute read-only peer search!
                ctx.markSupervisedChild();
                PeerTool peerTool = new PeerTool(new CoordinationStateManager(workA, "child", SyncProtocol.mapper()));
                ToolResult childSearch = peerTool.execute(OM.createObjectNode()
                        .put("action", "search")
                        .put("query", "FlashAttention"), ctx);
                assertFalse(childSearch.isError(), childSearch.getOutput());
                assertTrue(childSearch.getOutput().contains("peer-chat-99"), childSearch.getOutput());
            }
        } finally {
            restoreProperty("user.home", prevUserHome);
            restoreProperty("kompile.home", prevKompileHome);
        }
    }

    private void pair(PeerService service, String name, int port) throws Exception {
        ObjectNode req = args("add")
                .put("peer", name)
                .put("address", "tls://127.0.0.1:" + port)
                .put("fingerprint", pin)
                .put("tokenFile", identity.resolve("token").toString())
                .put("confirmed", true);
        assertTrue(service.execute(req).path("ok").asBoolean());
    }

    private static ObjectNode args(String action) {
        return SyncProtocol.mapper().createObjectNode().put("action", action);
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
