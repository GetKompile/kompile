/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.main.blob;

import ai.kompile.cli.common.blob.ArchiveBlobStore;
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.blob.HttpArchiveBlobStore;
import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.BlobStoreTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.sync.PeerTls;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end two-harness test: Harness B exposes its live and archived transcripts over pinned TLS
 * via {@link BlobStoreHttpServer}, and Harness A attaches, syncs, searches, reads, and restores
 * them through {@link BlobStoreTool} / {@code /blob-store} with zero kompile-app involvement.
 */
@TemporaryUserHome
class BlobStoreHarnessEndToEndTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @TempDir
    Path tempDir;

    private Path serverHome;

    @AfterEach
    void tearDown() {
        if (serverHome != null) {
            BlobStoreHttpServer.stop(serverHome);
        }
    }

    @Test
    void remoteHarnessSharesLiveAndArchivedTranscriptsOverPinnedTls() throws Exception {
        serverHome = tempDir.resolve("harness-b");
        Path convB = serverHome.resolve("conversations");
        Files.createDirectories(convB);

        // Live conversation on Harness B.
        String liveSession = "live-cuda-dsp-session";
        Files.writeString(convB.resolve(liveSession + ".txt"), """
                # Kompile Conversation Transcript
                # Agent: gemini
                # Working Directory: /workspace/dl4j
                # Started: 2026-11-30 06:00:00
                > Check CUDA graph replay cache invalidation
                < Confirmed BuildStamp invalidates DspPlanDiskCache cleanly.
                """, StandardCharsets.UTF_8);

        // Archived + packed conversation on Harness B.
        String archSession = "archived-metal-kernel";
        Path archTxt = convB.resolve(archSession + ".txt");
        Files.writeString(archTxt, """
                # Kompile Conversation Transcript
                # Agent: claude
                # Working Directory: /workspace/dl4j
                # Started: 2026-09-15 12:00:00
                > Fix Metal gelu precision drift
                < Switched gelu approximation constant to exact tanh formula.
                """, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(archTxt, FileTime.from(Instant.now().minus(60, ChronoUnit.DAYS)));
        new ChatTranscriptRetention(ChatTranscriptRetention.Policy.of(30, 0, 0)).apply(convB.toFile(), false);
        ChatTranscriptRetention.packTrash(convB.toFile(), false);

        BlobStoreTool tool = new BlobStoreTool(OM);

        // Start Harness B read-only TLS server on ephemeral port 0.
        ObjectNode serveStart = OM.createObjectNode();
        serveStart.put("action", "serve");
        serveStart.put("serve_action", "start");
        serveStart.put("bind", "127.0.0.1");
        serveStart.put("port", 0);
        serveStart.put("read_only", true);
        ToolResult started = tool.executeWithHome(serveStart, serverHome, tempDir);
        assertFalse(started.isError(), started.getOutput());

        String endpoint = started.getMetadata().get("endpoint").toString();
        String fingerprint = started.getMetadata().get("fingerprint").toString();
        String tokenFile = started.getMetadata().get("tokenFile").toString();
        String token = PeerTls.readSecret(Path.of(tokenFile));

        // Configure Harness A to attach Harness B using the shared /blob-store add grammar.
        Path clientHome = tempDir.resolve("harness-a");
        BlobStoreTool.Command addCmd = BlobStoreTool.parseCommand(
                "add gpu-box provider=kompile-http endpoint=" + endpoint
                        + " fingerprint=" + fingerprint + " secret_file=" + tokenFile + " --read-only");
        assertTrue(addCmd.runs());
        ToolResult added = tool.executeWithHome(addCmd.params(), clientHome, tempDir);
        assertFalse(added.isError(), added.getOutput());

        // Verify secret token is never written into blob-store.json.
        String rawConfig = Files.readString(BlobStoreConfig.configFile(clientHome), StandardCharsets.UTF_8);
        assertFalse(rawConfig.contains(token));

        // Connectivity test succeeds over pinned TLS.
        ToolResult tested = tool.executeWithHome(BlobStoreTool.parseCommand("test gpu-box").params(), clientHome, tempDir);
        assertFalse(tested.isError(), tested.getOutput());
        assertTrue(tested.getOutput().contains("list OK"));

        // Pull both live-index and archive-index shards from Harness B.
        ToolResult synced = tool.executeWithHome(
                BlobStoreTool.parseCommand("sync gpu-box --direction pull --yes").params(), clientHome, tempDir);
        assertFalse(synced.isError(), synced.getOutput());
        assertEquals(2, synced.getMetadata().get("indexesPulled"));

        // Search finds Harness B's LIVE transcript.
        ToolResult liveSearch = tool.executeWithHome(
                BlobStoreTool.parseCommand("search DspPlanDiskCache --store gpu-box --scope live").params(),
                clientHome, tempDir);
        assertFalse(liveSearch.isError(), liveSearch.getOutput());
        assertTrue(liveSearch.getOutput().contains(liveSession));

        // Search finds Harness B's ARCHIVED transcript.
        ToolResult archSearch = tool.executeWithHome(
                BlobStoreTool.parseCommand("search gelu --store gpu-box --scope archived").params(),
                clientHome, tempDir);
        assertFalse(archSearch.isError(), archSearch.getOutput());
        assertTrue(archSearch.getOutput().contains(archSession));

        // Read Harness B's live transcript and archived transcript directly.
        ToolResult readLive = tool.executeWithHome(
                BlobStoreTool.parseCommand("read " + liveSession + " --store gpu-box").params(),
                clientHome, tempDir);
        assertFalse(readLive.isError(), readLive.getOutput());
        assertTrue(readLive.getOutput().contains("BuildStamp"));

        ToolResult readArch = tool.executeWithHome(
                BlobStoreTool.parseCommand("read " + archSession + " --store gpu-box").params(),
                clientHome, tempDir);
        assertFalse(readArch.isError(), readArch.getOutput());
        assertTrue(readArch.getOutput().contains("tanh formula"));

        // Restore Harness B's archived session onto Harness A.
        ToolResult restored = tool.executeWithHome(
                BlobStoreTool.parseCommand("restore " + archSession + " --store gpu-box --yes").params(),
                clientHome, tempDir);
        assertFalse(restored.isError(), restored.getOutput());
        assertTrue(Files.isRegularFile(clientHome.resolve("conversations").resolve(archSession + ".txt")));

        // Security checks:
        // 1. Bad bearer token -> 401
        HttpArchiveBlobStore badTokenClient = new HttpArchiveBlobStore(
                endpoint, "wrong-token", true, PeerTls.clientContext(fingerprint));
        IOException authErr = assertThrows(IOException.class, () -> badTokenClient.list("manifests/"));
        assertTrue(authErr.getMessage().contains("401"));

        // 2. Wrong TLS fingerprint -> handshake failure
        String wrongPin = "0".repeat(64);
        HttpArchiveBlobStore badPinClient = new HttpArchiveBlobStore(
                endpoint, token, true, PeerTls.clientContext(wrongPin));
        assertThrows(IOException.class, () -> badPinClient.list("manifests/"));

        // 3. Read-only server rejects PUT even from a writable client, and rejects disallowed keys like auth.json.
        HttpArchiveBlobStore writableClient = new HttpArchiveBlobStore(
                endpoint, token, false, PeerTls.clientContext(fingerprint));
        Path dummy = tempDir.resolve("dummy.txt");
        Files.writeString(dummy, "nope");
        IOException roErr = assertThrows(IOException.class,
                () -> writableClient.put("blobs/chats/hack/files.tar.gz", dummy, null));
        assertTrue(roErr.getMessage().contains("403"));
        IOException forbiddenKey = assertThrows(IOException.class, () -> writableClient.head("auth.json"));
        assertTrue(forbiddenKey.getMessage().contains("403"));
    }

    @Test
    void subagentAllowedReadOnlyAndDeniedMutations() throws Exception {
        BlobStoreTool tool = new BlobStoreTool(OM);
        AgentConfig subagent = AgentConfig.builder("worker").enabledTools(Set.of("*")).isSubagent(true).build();
        PermissionService permissions = new PermissionService();
        permissions.setUserOverride("blob_store", PermissionService.PermissionLevel.ALLOW);
        ToolContext ctx = new ToolContext("sess-sub", subagent, permissions, tempDir, null);

        ObjectNode addReq = OM.createObjectNode();
        addReq.put("action", "add");
        addReq.put("name", "x");
        addReq.put("provider", "filesystem");
        addReq.put("local_path", tempDir.toString());
        assertThrows(ToolExecutionException.class, () -> tool.execute(addReq, ctx));

        ObjectNode serveStart = OM.createObjectNode();
        serveStart.put("action", "serve");
        serveStart.put("serve_action", "start");
        assertThrows(ToolExecutionException.class, () -> tool.execute(serveStart, ctx));

        // Read-only status passes subagent guard.
        ObjectNode statusReq = OM.createObjectNode();
        statusReq.put("action", "status");
        ToolResult statusRes = tool.execute(statusReq, ctx);
        assertFalse(statusRes.isError());
    }

    @Test
    void commandParserHandlesAllSubcommands() {
        assertTrue(BlobStoreTool.parseCommand("").runs());
        assertEquals("status", BlobStoreTool.parseCommand("").params().path("action").asText());
        assertTrue(BlobStoreTool.parseCommand("setup").interactiveSetup());
        assertEquals(BlobStoreTool.COMMAND_HELP, BlobStoreTool.parseCommand("help").message());

        BlobStoreTool.Command syncDry = BlobStoreTool.parseCommand("sync r2 --evict");
        assertTrue(syncDry.dryRunNotice());
        assertFalse(syncDry.changes());

        BlobStoreTool.Command syncApply = BlobStoreTool.parseCommand("sync r2 --yes");
        assertFalse(syncApply.dryRunNotice());
        assertTrue(syncApply.changes());

        BlobStoreTool.Command search = BlobStoreTool.parseCommand("search \"flash attention\" --store all --scope live");
        assertTrue(search.runs());
        assertEquals("flash attention", search.params().path("query").asText());
        assertEquals("live", search.params().path("scope").asText());
    }
}
