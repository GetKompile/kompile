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

import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies peer chat federation: listing Kompile + 3rd-party harness chats on a peer,
 * read-only rich transcript browsing, permission gating on {@code transcripts},
 * and local carry-over resume into a workspace project across real mTLS peers.
 */
class PeerChatFederationTest {

    @TempDir
    Path temp;

    private static ObjectNode args(String action) {
        return SyncProtocol.mapper().createObjectNode().put("action", action);
    }

    private static void seedKompileChat(Path home, Path projectDir, String sessionId,
                                        String title, List<String[]> qaPairs) throws IOException {
        ChatHistory history = new ChatHistory(sessionId, home);
        try {
            history.open(null, "claude", false, projectDir);
            for (String[] pair : qaPairs) {
                history.logUserMessage(pair[0]);
                history.logAssistantMessage(pair[1], 0, 0);
            }
        } finally {
            history.close();
        }
        if (title != null && !title.isBlank()) {
            ai.kompile.cli.common.chat.sources.KompileTranscriptFormat.writeTitleOverride(
                    history.getTranscriptFile(), title);
        }
    }

    @Test
    void handlerListsKompileAndNativeChatsPaginatesRichTurnsAndRespectsPermissionGate() throws Exception {
        Path home = Files.createDirectories(temp.resolve("handler-home"));
        Path proj = Files.createDirectories(temp.resolve("proj-alpha"));

        seedKompileChat(home, proj, "sess-main-1", "Refactor parser", List.of(
                new String[]{"Explain the parser bug", "The lexer skipped escaped quotes."},
                new String[]{"Write a fix", "Updated escape handling in Lexer.java."}
        ));
        seedKompileChat(home, proj, "subagent-hidden-99", "Internal subagent", List.<String[]>of(
                new String[]{"subtask", "done"}
        ));

        ChatSourceAdapter fakeClaude = new ChatSourceAdapter() {
            @Override public String id() { return "claude-code"; }
            @Override public String displayName() { return "Claude Code"; }
            @Override public ai.kompile.cli.common.chat.sources.SourceInfo discover() {
                return ai.kompile.cli.common.chat.sources.SourceInfo.available("claude-code", "Claude Code", proj.toString(), 1);
            }
            @Override public List<ChatSessionSummary> list() {
                return List.of(new ChatSessionSummary(
                        "claude-sess-7", "claude-code", "Investigate CUDA crash", "claude",
                        2, System.currentTimeMillis() + 5_000L, proj.toString(),
                        "claude-opus-4-6", "anthropic", "high"));
            }
            @Override public List<ChatTurn> readTurns(String sessionId) {
                return List.of(
                        new ChatTurn("user", "Why did CUDA OOM?", Instant.parse("2026-12-20T09:00:00Z")),
                        new ChatTurn("assistant", "KV cache buffer exceeded VRAM.", Instant.parse("2026-12-20T09:00:05Z"))
                );
            }
            @Override public List<RichTurn> readRichTurns(String sessionId) {
                return List.of(
                        new RichTurn("user", "Why did CUDA OOM?", null, List.of(),
                                Instant.parse("2026-12-20T09:00:00Z"), false),
                        new RichTurn("assistant", "KV cache buffer exceeded VRAM.",
                                "Checking VRAM math for 32K context",
                                List.of(ToolCallView.completed("tc-1", "read", "DeviceMemory.java",
                                        true, 0, "maxBytes=24GB", null)),
                                Instant.parse("2026-12-20T09:00:05Z"), false)
                );
            }
            @Override public Optional<Path> resolveWorkingDirectory(String sessionId) { return Optional.of(proj); }
            @Override public String resolveTitle(String sessionId) { return "Investigate CUDA crash"; }
            @Override public Optional<SessionMetadata> readMetadata(String sessionId) {
                return Optional.of(new SessionMetadata("claude-opus-4-6", "anthropic", "high", "main"));
            }
        };

        // Disabled handler must refuse every op.
        PeerChatHandler disabled = new PeerChatHandler(home, false, List.of(fakeClaude));
        ObjectNode denied = disabled.handle(SyncProtocol.request(1, PeerChatHandler.OP_CHATS_LIST));
        assertFalse(denied.path("ok").asBoolean());
        assertTrue(denied.path("error").asText().toLowerCase().contains("disabled"));

        // Enabled handler lists both Kompile and Claude chats and excludes subagent-* sessions.
        PeerChatHandler enabled = new PeerChatHandler(home, true, List.of(fakeClaude));
        ObjectNode listed = enabled.handle(SyncProtocol.request(2, PeerChatHandler.OP_CHATS_LIST));
        assertTrue(listed.path("ok").asBoolean(), listed.toPrettyString());
        assertEquals(2, listed.path("count").asInt(), listed.toPrettyString());
        JsonNode first = listed.path("chats").get(0);
        assertEquals("claude-code", first.path("source").asText());
        assertEquals("claude-sess-7", first.path("sessionId").asText());
        assertEquals("proj-alpha", first.path("projectName").asText());
        assertEquals("claude-opus-4-6", first.path("model").asText());

        // Filter by includeNative=false returns Kompile only.
        ObjectNode kompileOnly = enabled.handle(SyncProtocol.request(3, PeerChatHandler.OP_CHATS_LIST)
                .put("includeNative", false));
        assertEquals(1, kompileOnly.path("count").asInt());
        assertEquals("sess-main-1", kompileOnly.path("chats").get(0).path("sessionId").asText());

        // Read rich transcript with thinking + tool call cards + pagination.
        ObjectNode readPage = enabled.handle(SyncProtocol.request(4, PeerChatHandler.OP_CHAT_READ)
                .put("sessionId", "claude-sess-7")
                .put("source", "claude-code")
                .put("limit", 1));
        assertTrue(readPage.path("ok").asBoolean(), readPage.toPrettyString());
        assertEquals(2, readPage.path("totalTurns").asInt());
        assertEquals(1, readPage.path("startIndex").asInt());
        assertTrue(readPage.path("hasMore").asBoolean());
        assertEquals(1, readPage.path("nextBefore").asInt());
        assertEquals("Checking VRAM math for 32K context",
                readPage.path("turns").get(0).path("thinking").asText());
        assertEquals("read",
                readPage.path("turns").get(0).path("toolUses").get(0).path("tool").asText());
        assertEquals("claude-opus-4-6", readPage.path("metadata").path("model").asText());
        assertEquals("main", readPage.path("metadata").path("gitBranch").asText());

        // Fetch earlier page with before=1.
        ObjectNode earlier = enabled.handle(SyncProtocol.request(5, PeerChatHandler.OP_CHAT_READ)
                .put("sessionId", "claude-sess-7")
                .put("source", "claude-code")
                .put("limit", 1)
                .put("before", 1));
        assertTrue(earlier.path("ok").asBoolean());
        assertEquals(0, earlier.path("startIndex").asInt());
        assertFalse(earlier.path("hasMore").asBoolean());
        assertEquals("Why did CUDA OOM?", earlier.path("turns").get(0).path("content").asText());
    }

    @Test
    void bilateralMtlsPeersCanListBrowseReadOnlyAndResumeChatsAcrossHosts() throws Exception {
        Path homeA = Files.createDirectories(temp.resolve("home-a"));
        Path homeB = Files.createDirectories(temp.resolve("home-b"));
        Path workA = Files.createDirectories(temp.resolve("work-a"));
        Path workB = Files.createDirectories(temp.resolve("work-b"));

        seedKompileChat(homeA, workA, "peer-a-chat-1", "Distributed cache design", List.of(
                new String[]{"How should we shard keys?", "Use consistent hashing with 128 vnodes."},
                new String[]{"What about failover?", "Promote the next clockwise ring replica."}
        ));
        seedKompileChat(homeB, workB, "peer-b-chat-1", "Benchmark CUDA matmul", List.<String[]>of(
                new String[]{"Run fp16 GEMM benchmark", "Measured 412 TFLOPS on GB10."}
        ));

        PeerService serviceA = new PeerService(homeA, workA,
                new CoordinationStateManager(workA, "alpha", SyncProtocol.mapper()));
        PeerService serviceB = new PeerService(homeB, workB,
                new CoordinationStateManager(workB, "beta", SyncProtocol.mapper()));

        try {
            serviceA.execute(args("init").put("confirmed", true));
            serviceB.execute(args("init").put("confirmed", true));

            ObjectNode listenReqA = args("listen")
                    .put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", true).put("discoveryPort", 0)
                    .put("confirmed", true);
            ArrayNode compsA = listenReqA.putArray("components");
            compsA.add("skills").add("memories").add("transcripts");
            ObjectNode listenA = serviceA.execute(listenReqA);
            assertTrue(listenA.path("allowChats").asBoolean(), listenA.toPrettyString());

            ObjectNode listenReqB = args("listen")
                    .put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", true).put("discoveryPort", 0)
                    .put("confirmed", true);
            ArrayNode compsB = listenReqB.putArray("components");
            compsB.add("skills").add("memories").add("transcripts");
            ObjectNode listenB = serviceB.execute(listenReqB);
            assertTrue(listenB.path("allowChats").asBoolean(), listenB.toPrettyString());

            // Pair A -> B (bilateral auto-registration gives B access to A too).
            ObjectNode addResp = serviceA.execute(args("add")
                    .put("peer", "beta")
                    .put("address", "tls://127.0.0.1:" + listenB.path("port").asInt())
                    .put("confirmed", true));
            assertTrue(addResp.path("ok").asBoolean(), addResp.toPrettyString());
            String aliasAOnB = addResp.path("reciprocal").path("peerName").asText();
            assertFalse(aliasAOnB.isBlank());

            // 1. A lists B's chats via PeerService ("chats" action).
            ObjectNode chatsOnA = serviceA.execute(args("chats")
                    .put("peer", "beta")
                    .put("includeNative", false));
            assertTrue(chatsOnA.path("ok").asBoolean(), chatsOnA.toPrettyString());
            assertEquals(1, chatsOnA.path("count").asInt(), chatsOnA.toPrettyString());
            JsonNode bChat = chatsOnA.path("chats").get(0);
            assertEquals("beta", bChat.path("peer").asText());
            assertEquals("peer-b-chat-1", bChat.path("sessionId").asText());
            assertEquals("Benchmark CUDA matmul", bChat.path("title").asText());

            // 2. B lists A's chats bilaterally without any manual reverse pairing.
            ObjectNode chatsOnB = serviceB.execute(args("chats")
                    .put("peer", aliasAOnB)
                    .put("includeNative", false));
            assertTrue(chatsOnB.path("ok").asBoolean(), chatsOnB.toPrettyString());
            assertEquals(1, chatsOnB.path("count").asInt(), chatsOnB.toPrettyString());
            assertEquals("peer-a-chat-1", chatsOnB.path("chats").get(0).path("sessionId").asText());

            // 3. B browses A's chat read-only: B's local conversations dir must NOT gain any new files.
            long beforeFiles = Files.list(homeB.resolve("conversations")).count();
            ObjectNode browsed = serviceB.execute(args("chat_read")
                    .put("peer", aliasAOnB)
                    .put("sessionId", "peer-a-chat-1")
                    .put("source", "kompile")
                    .put("limit", 50));
            assertTrue(browsed.path("ok").asBoolean(), browsed.toPrettyString());
            assertEquals("Distributed cache design", browsed.path("title").asText());
            assertEquals(4, browsed.path("totalTurns").asInt());
            assertEquals("How should we shard keys?", browsed.path("turns").get(0).path("content").asText());
            assertEquals("Promote the next clockwise ring replica.", browsed.path("turns").get(3).path("content").asText());
            assertEquals(beforeFiles, Files.list(homeB.resolve("conversations")).count(),
                    "Read-only browse must not create local conversation files");

            // 4. B resumes A's chat into B's local workspace project.
            ObjectNode resumed = serviceB.execute(args("chat_resume")
                    .put("peer", aliasAOnB)
                    .put("sessionId", "peer-a-chat-1")
                    .put("source", "kompile")
                    .put("workingDirectory", workB.toString()));
            assertTrue(resumed.path("ok").asBoolean(), resumed.toPrettyString());
            assertFalse(resumed.path("reused").asBoolean());
            assertEquals(4, resumed.path("turnsImported").asInt());
            String localId = resumed.path("chat").path("id").asText();
            assertEquals("Distributed cache design", resumed.path("chat").path("name").asText());
            assertEquals("peer:" + aliasAOnB, resumed.path("chat").path("route").asText());

            // Verify materialized transcript on B is readable by ChatHistory and points to workB.
            ChatHistory localHistory = new ChatHistory(localId, homeB);
            List<ChatHistory.Turn> restoredTurns = localHistory.readTurns();
            assertEquals(4, restoredTurns.size());
            assertEquals("How should we shard keys?", restoredTurns.get(0).content());
            assertEquals("Promote the next clockwise ring replica.", restoredTurns.get(3).content());
            String rawTranscript = Files.readString(localHistory.getTranscriptFile(), StandardCharsets.UTF_8);
            assertTrue(rawTranscript.contains("CWD:     " + workB.toRealPath()));
            assertTrue(rawTranscript.contains("Resumed from peer " + aliasAOnB));

            // Verify ChatWorkspaceStore registered it under workB.
            ChatWorkspaceStore wsB = new ChatWorkspaceStore(homeB.resolve("chat-workspace.json"));
            ChatWorkspaceStore.Chat storedChat = wsB.findChat(workB, localId);
            assertNotNull(storedChat);
            assertEquals("standard", storedChat.framework());
            assertEquals("peer:" + aliasAOnB, storedChat.route());

            // 5. Repeat resume is idempotent (reuses existing local continuation).
            ObjectNode resumedAgain = serviceB.execute(args("chat_resume")
                    .put("peer", aliasAOnB)
                    .put("sessionId", "peer-a-chat-1")
                    .put("source", "kompile")
                    .put("workingDirectory", workB.toString()));
            assertTrue(resumedAgain.path("ok").asBoolean());
            assertTrue(resumedAgain.path("reused").asBoolean());
            assertEquals(localId, resumedAgain.path("chat").path("id").asText());

            // 6. forceNew=true creates a distinct local fork.
            ObjectNode forked = serviceB.execute(args("chat_resume")
                    .put("peer", aliasAOnB)
                    .put("sessionId", "peer-a-chat-1")
                    .put("source", "kompile")
                    .put("workingDirectory", workB.toString())
                    .put("forceNew", true));
            assertTrue(forked.path("ok").asBoolean());
            assertFalse(forked.path("reused").asBoolean());
            assertNotEquals(localId, forked.path("chat").path("id").asText());
        } finally {
            try { serviceA.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
            try { serviceB.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
        }
    }

    @Test
    void peerWithoutTranscriptsExposedRejectsChatListing() throws Exception {
        Path homeA = Files.createDirectories(temp.resolve("no-tx-a"));
        Path homeB = Files.createDirectories(temp.resolve("no-tx-b"));
        Path workA = Files.createDirectories(temp.resolve("no-tx-wa"));
        Path workB = Files.createDirectories(temp.resolve("no-tx-wb"));

        PeerService serviceA = new PeerService(homeA, workA,
                new CoordinationStateManager(workA, "a", SyncProtocol.mapper()));
        PeerService serviceB = new PeerService(homeB, workB,
                new CoordinationStateManager(workB, "b", SyncProtocol.mapper()));

        try {
            serviceA.execute(args("init").put("confirmed", true));
            serviceB.execute(args("init").put("confirmed", true));

            // B listens with default components (skills, memories, roles — NO transcripts).
            ObjectNode listenB = serviceB.execute(args("listen")
                    .put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", true).put("discoveryPort", 0)
                    .put("confirmed", true));
            assertFalse(listenB.path("allowChats").asBoolean());

            serviceA.execute(args("add")
                    .put("peer", "beta")
                    .put("address", "tls://127.0.0.1:" + listenB.path("port").asInt())
                    .put("confirmed", true));

            ObjectNode listed = serviceA.execute(args("chats").put("peer", "beta"));
            assertTrue(listed.path("ok").asBoolean());
            assertFalse(listed.path("available").asBoolean());
            assertEquals(0, listed.path("count").asInt());
            assertTrue(listed.path("peerErrors").toString().toLowerCase().contains("disabled"));
        } finally {
            try { serviceA.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
            try { serviceB.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
        }
    }

    @Test
    void chatReadShortCircuitsWhenSinceFingerprintMatchesAndReturnsNewTurnsOnUpdate() throws Exception {
        Path home = Files.createDirectories(temp.resolve("fp-home"));
        Path convDir = Files.createDirectories(home.resolve("conversations"));
        Path work = Files.createDirectories(temp.resolve("fp-work"));

        Files.writeString(
                convDir.resolve("live-fp-session.txt"),
                "CWD: " + work.toAbsolutePath().normalize() + "\n"
                        + "[title] Live tail test\n"
                        + "> First prompt\n\n"
                        + "< Initial reply\n",
                StandardCharsets.UTF_8);

        PeerChatHandler handler = new PeerChatHandler(home, true, List.of());
        ObjectNode first = handler.handle(SyncProtocol.request(1, PeerChatHandler.OP_CHAT_READ)
                .put("sessionId", "live-fp-session")
                .put("source", "kompile")
                .put("limit", 100));
        assertTrue(first.path("ok").asBoolean(), first.toPrettyString());
        assertFalse(first.path("unchanged").asBoolean(false));
        assertEquals(2, first.path("totalTurns").asInt());
        String fp1 = first.path("fingerprint").asText();
        assertFalse(fp1.isBlank(), "Expected non-blank fingerprint on first read");

        // Repeat with matching sinceFingerprint -> O(1) unchanged response without turns array.
        ObjectNode unchanged = handler.handle(SyncProtocol.request(2, PeerChatHandler.OP_CHAT_READ)
                .put("sessionId", "live-fp-session")
                .put("source", "kompile")
                .put("limit", 100)
                .put("sinceFingerprint", fp1));
        assertTrue(unchanged.path("ok").asBoolean(), unchanged.toPrettyString());
        assertTrue(unchanged.path("unchanged").asBoolean(false));
        assertEquals(fp1, unchanged.path("fingerprint").asText());
        assertFalse(unchanged.has("turns"));

        // Append a live event -> fingerprint changes -> returns updated streaming turn!
        ai.kompile.cli.common.chat.sources.CliLiveEventLog.turnStart(convDir, "live-fp-session", "Second prompt");
        ai.kompile.cli.common.chat.sources.CliLiveEventLog.chunk(convDir, "live-fp-session", "Streaming chunk");
        ObjectNode updated = handler.handle(SyncProtocol.request(3, PeerChatHandler.OP_CHAT_READ)
                .put("sessionId", "live-fp-session")
                .put("source", "kompile")
                .put("limit", 100)
                .put("sinceFingerprint", fp1));
        assertTrue(updated.path("ok").asBoolean(), updated.toPrettyString());
        assertFalse(updated.path("unchanged").asBoolean(false));
        assertTrue(updated.path("externallyActive").asBoolean(false));
        assertNotEquals(fp1, updated.path("fingerprint").asText());
        assertEquals(4, updated.path("totalTurns").asInt());
        assertEquals("Streaming chunk", updated.path("turns").get(3).path("content").asText());
        assertTrue(updated.path("turns").get(3).path("streaming").asBoolean(false));
    }
}
