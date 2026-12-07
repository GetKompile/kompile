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
package ai.kompile.cli.main.status;

import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.sync.PeerConnectivityInspector;
import ai.kompile.cli.main.sync.PeerService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("java.lang.System.properties")
class StatusCommandTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    @Test
    void statusReportsPeerConnectivityAndAutoDetectedExternalSources() throws Exception {
        String prevUserHome = System.getProperty("user.home");
        String prevKompileHome = System.getProperty("kompile.home");
        ChatSourceRegistry prevRegistry = ChatSourceRegistry.getInstance();
        ChatSourceRegistry.setInstance(ChatSourceRegistry.of(List.of()));

        Path userHomeB = temp.resolve("peer-b-user");
        Path homeB = userHomeB.resolve(".kompile");
        Path workB = temp.resolve("work-b");
        Files.createDirectories(workB);

        PeerService peerSvcB = new PeerService(homeB, workB, null);
        assertTrue(peerSvcB.execute(OM.createObjectNode().put("action", "init").put("confirmed", true))
                .path("ok").asBoolean());
        ObjectNode listenReqB = OM.createObjectNode()
                .put("action", "listen")
                .put("bind", "127.0.0.1")
                .put("port", 0)
                .put("confirmed", true);
        listenReqB.putArray("components").add("memories").add("transcripts");
        ObjectNode listenResB = peerSvcB.execute(listenReqB);
        assertTrue(listenResB.path("ok").asBoolean(), listenResB.toPrettyString());
        int portB = listenResB.path("port").asInt();
        String fpB = listenResB.path("fingerprint").asText();
        Path tokenB = homeB.resolve("peer/identity/token");

        Path userHomeA = temp.resolve("host-a-user");
        Path homeA = userHomeA.resolve(".kompile");
        Path workA = temp.resolve("work-a");
        Files.createDirectories(workA);
        PeerService peerSvcA = new PeerService(homeA, workA, null);

        try {
            // Initialize local identity & listener on Host A, pair live Peer B and an unreachable peer.
            assertTrue(peerSvcA.execute(OM.createObjectNode().put("action", "init").put("confirmed", true))
                    .path("ok").asBoolean());
            ObjectNode listenResA = peerSvcA.execute(OM.createObjectNode()
                    .put("action", "listen")
                    .put("bind", "127.0.0.1")
                    .put("port", 0)
                    .put("confirmed", true));
            assertTrue(listenResA.path("ok").asBoolean(), listenResA.toPrettyString());
            int portA = listenResA.path("port").asInt();

            assertTrue(peerSvcA.execute(OM.createObjectNode()
                    .put("action", "add")
                    .put("peer", "live-peer")
                    .put("address", "tls://127.0.0.1:" + portB)
                    .put("fingerprint", fpB)
                    .put("tokenFile", tokenB.toString())
                    .put("confirmed", true)).path("ok").asBoolean());
            String offlineFp = "0".repeat(64);
            assertTrue(peerSvcA.execute(OM.createObjectNode()
                    .put("action", "add")
                    .put("peer", "offline-peer")
                    .put("address", "tls://127.0.0.1:1")
                    .put("fingerprint", offlineFp)
                    .put("tokenFile", tokenB.toString())
                    .put("confirmed", true)).path("ok").asBoolean());

            // Seed Hermes & Claude external harness memories on Host A.
            write(userHomeA.resolve(".hermes/memories/MEMORY.md"), "# Hermes\nStatus check.\n");
            write(userHomeA.resolve(".claude/CLAUDE.md"), "# Claude\nStatus check.\n");

            System.setProperty("user.home", userHomeA.toString());
            System.setProperty("kompile.home", homeA.toString());

            // 1. JSON output surfaces peers (identity, live listener, reachable/unreachable peers) + auto-detected sources.
            String jsonOut = captureStdout(() -> {
                int rc = new CommandLine(new StatusCommand()).execute("--json");
                assertEquals(0, rc);
            });
            JsonNode report = OM.readTree(jsonOut);
            JsonNode peers = report.path("peers");
            assertTrue(peers.path("identityInitialized").asBoolean(), jsonOut);
            assertFalse(peers.path("fingerprint").asText().isBlank());
            assertTrue(peers.path("listener").path("listening").asBoolean(), jsonOut);
            assertEquals(portA, peers.path("listener").path("port").asInt());
            assertEquals(2, peers.path("counts").path("total").asInt());
            assertEquals(1, peers.path("counts").path("reachable").asInt(), jsonOut);
            assertEquals(1, peers.path("counts").path("unreachable").asInt(), jsonOut);

            JsonNode sources = report.path("sources");
            assertEquals(2, sources.path("autoDetectedCount").asInt(), jsonOut);
            Set<String> srcNames = new HashSet<>();
            for (JsonNode s : sources.path("sources")) {
                if (s.path("autoDetected").asBoolean()) srcNames.add(s.path("name").asText());
            }
            assertTrue(srcNames.containsAll(List.of("hermes", "claude-code")), "Got: " + srcNames);

            // 2. Text output includes both peers and sources even with no registered web instances.
            String textOut = captureStdout(() -> {
                int rc = new CommandLine(new StatusCommand()).execute();
                assertEquals(0, rc);
            });
            assertTrue(textOut.contains("peers:"), textOut);
            assertTrue(textOut.contains("live-peer"), textOut);
            assertTrue(textOut.contains("reachable"), textOut);
            assertTrue(textOut.contains("offline-peer"), textOut);
            assertTrue(textOut.contains("unreachable"), textOut);
            assertTrue(textOut.contains("sources:"), textOut);
            assertTrue(textOut.contains("hermes"), textOut);
            assertTrue(textOut.contains("claude-code"), textOut);
            assertTrue(textOut.contains("auto-detected"), textOut);

            // 3. --no-backend skips live TCP probing (marks TLS peers unprobed).
            String noProbeOut = captureStdout(() -> {
                int rc = new CommandLine(new StatusCommand()).execute("--json", "--no-backend");
                assertEquals(0, rc);
            });
            JsonNode noProbePeers = OM.readTree(noProbeOut).path("peers").path("peers");
            assertEquals("unprobed", noProbePeers.get(0).path("state").asText(), noProbeOut);

            // 4. Compact summary used by interactive chat /status includes listener + paired peer reachability.
            PeerConnectivityInspector.Snapshot snap = PeerConnectivityInspector.inspect(homeA, true);
            String compact = snap.formatCompactSummary();
            assertTrue(compact.contains("listener 127.0.0.1:" + portA), compact);
            assertTrue(compact.contains("live-peer reachable"), compact);
            assertTrue(compact.contains("offline-peer unreachable"), compact);
        } finally {
            try { peerSvcA.execute(OM.createObjectNode().put("action", "stop").put("confirmed", true)); } catch (Exception ignored) { }
            try { peerSvcB.execute(OM.createObjectNode().put("action", "stop").put("confirmed", true)); } catch (Exception ignored) { }
            ChatSourceRegistry.setInstance(prevRegistry);
            restoreProperty("user.home", prevUserHome);
            restoreProperty("kompile.home", prevKompileHome);
        }
    }

    private static String captureStdout(Runnable action) {
        PrintStream prev = System.out;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(baos, true, StandardCharsets.UTF_8));
            action.run();
        } finally {
            System.setOut(prev);
        }
        return baos.toString(StandardCharsets.UTF_8);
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
