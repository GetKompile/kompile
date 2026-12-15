/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

class PeerLogClientTest {

    @TempDir
    Path temp;

    @Test
    void listsTailsSearchesAndGrepsPeerLogsOverMtls() throws Exception {
        Path serverHome = Files.createDirectories(temp.resolve("srv-home"));
        Path clientHome = Files.createDirectories(temp.resolve("cli-home"));
        Path project = Files.createDirectories(temp.resolve("proj"));

        // Seed nested model-serving log and CLI log on the remote peer
        Path nestedServing = Files.createDirectories(serverHome.resolve("logs/subprocesses/model-serving"));
        Files.writeString(nestedServing.resolve("run-77.log"),
                "2026-12-13 INFO Starting server\n2026-12-13 DSP_DIAG dot_product_attention_v2 KERNEL_FAILURE (50)\n",
                StandardCharsets.UTF_8);
        Path cliLogs = Files.createDirectories(serverHome.resolve("logs/cli"));
        Files.writeString(cliLogs.resolve("kompile-agent-2026-12-13.log"),
                "cli boot ok\n", StandardCharsets.UTF_8);

        // Seed a local log on the client host so federated "all" merges both hosts
        Path localLogs = Files.createDirectories(clientHome.resolve("logs"));
        Files.writeString(localLogs.resolve("local-harness.log"), "local line\n", StandardCharsets.UTF_8);

        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager coord = new CoordinationStateManager(project, "spark-srv", SyncProtocol.mapper());

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        false, true, true, List.of("skills"), new ReentrantLock(), null, null, project))) {
            registerPeer(clientHome, "spark", "127.0.0.1", server.port(), fingerprint, token);

            // 1. Direct single-peer listing
            ObjectNode peerList = PeerLogClient.listPeerLogs(clientHome, "spark", "all", "", 0, 50);
            assertTrue(peerList.path("ok").asBoolean());
            assertEquals("spark", peerList.path("peer").asText());
            Set<String> peerLogIds = new HashSet<>();
            for (JsonNode item : peerList.path("logs")) {
                peerLogIds.add(item.path("logId").asText());
            }
            assertTrue(peerLogIds.contains("peer:spark/subprocess:model-serving/run-77.log"), "got: " + peerLogIds);
            assertTrue(peerLogIds.contains("peer:spark/runtime:cli/kompile-agent-2026-12-13.log"), "got: " + peerLogIds);

            // 2. Federated listing ("all") combines local + peer logs
            ObjectNode allList = PeerLogClient.listFederatedLogs(clientHome, project, "all", "all", "", 0, 50, null);
            assertTrue(allList.path("ok").asBoolean());
            Set<String> allIds = new HashSet<>();
            for (JsonNode item : allList.path("logs")) {
                allIds.add(item.path("logId").asText());
            }
            assertTrue(allIds.contains("runtime:local-harness.log"), "Expected local log in " + allIds);
            assertTrue(allIds.contains("peer:spark/subprocess:model-serving/run-77.log"), "Expected peer log in " + allIds);

            // 3. Parse peer-qualified log ID and read/grep over mTLS
            var parsed = PeerLogClient.parsePeerLogId("peer:spark/subprocess:model-serving/run-77.log").orElseThrow();
            assertEquals("spark", parsed.peer());
            assertEquals("subprocess:model-serving/run-77.log", parsed.remoteLogId());

            ObjectNode tailed = PeerLogClient.readPeerLog(
                    clientHome, parsed.peer(), parsed.remoteLogId(),
                    "tail", 0L, 0, 50, null, null, null, 0, 0);
            assertTrue(tailed.path("ok").asBoolean());
            assertEquals("spark", tailed.path("peer").asText());
            assertEquals("peer:spark/subprocess:model-serving/run-77.log", tailed.path("logId").asText());
            assertTrue(tailed.path("output").asText().contains("KERNEL_FAILURE (50)"));

            ObjectNode grepped = PeerLogClient.readPeerLog(
                    clientHome, "spark", "subprocess:model-serving/run-77.log",
                    "grep", 0L, 0, 0, null, "DSP_DIAG.*KERNEL_FAILURE", false, 0, 20);
            assertTrue(grepped.path("ok").asBoolean());
            assertEquals(1, grepped.path("totalMatches").asInt());
            assertTrue(grepped.path("output").asText().contains("dot_product_attention_v2"));
        } finally {
            coord.shutdown();
        }
    }

    @Test
    void rejectsRemoteLogAccessWhenAllowLogsIsFalse() throws Exception {
        Path serverHome = Files.createDirectories(temp.resolve("srv-nologs"));
        Path clientHome = Files.createDirectories(temp.resolve("cli-nologs"));
        Path project = Files.createDirectories(temp.resolve("proj-nologs"));

        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager coord = new CoordinationStateManager(project, "nologs-srv", SyncProtocol.mapper());

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        false, true, false, List.of("skills"), new ReentrantLock(), null, null, project))) {
            registerPeer(clientHome, "locked-box", "127.0.0.1", server.port(), fingerprint, token);

            IOException ex = assertThrows(IOException.class, () ->
                    PeerLogClient.listPeerLogs(clientHome, "locked-box", "all", "", 0, 20));
            assertTrue(ex.getMessage().toLowerCase().contains("disabled"), ex.getMessage());
        } finally {
            coord.shutdown();
        }
    }

    @Test
    void streamsCompleteRawPeerLogAcrossMultipleChunksWithoutTruncation() throws Exception {
        Path serverHome = Files.createDirectories(temp.resolve("srv-stream"));
        Path clientHome = Files.createDirectories(temp.resolve("cli-stream"));
        Path project = Files.createDirectories(temp.resolve("proj-stream"));

        StringBuilder expected = new StringBuilder();
        for (int i = 1; i <= 2505; i++) {
            expected.append("line-").append(i).append(" payload=alpha-beta-gamma-").append(i).append('\n');
        }
        Path nestedServing = Files.createDirectories(serverHome.resolve("logs/subprocesses/model-serving"));
        Files.writeString(nestedServing.resolve("full-run.log"), expected.toString(), StandardCharsets.UTF_8);

        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager coord = new CoordinationStateManager(project, "spark-stream", SyncProtocol.mapper());

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        false, true, true, List.of("skills"), new ReentrantLock(), null, null, project))) {
            registerPeer(clientHome, "spark", "127.0.0.1", server.port(), fingerprint, token);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            long bytes = PeerLogClient.streamPeerLog(
                    clientHome, "spark", "subprocess:model-serving/full-run.log", out, 4096);
            String actual = out.toString(StandardCharsets.UTF_8);
            assertEquals(expected.toString().getBytes(StandardCharsets.UTF_8).length, bytes);
            assertEquals(expected.toString(), actual);
            assertTrue(actual.startsWith("line-1 "));
            assertTrue(actual.endsWith("line-2505 payload=alpha-beta-gamma-2505\n"));

            assertThrows(IOException.class, () ->
                    PeerLogClient.streamPeerLog(clientHome, "spark", "subprocess:../../etc/passwd", new ByteArrayOutputStream(), 4096));
        } finally {
            coord.shutdown();
        }
    }

    private static void registerPeer(Path clientHome, String name, String host, int port,
                                     String fingerprint, String token) throws IOException {
        Path tokenFile = clientHome.resolve("peer/tokens").resolve(name + ".token");
        Files.createDirectories(tokenFile.getParent());
        Files.writeString(tokenFile, token + "\n", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(tokenFile, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) { }
        SyncPeerStore store = new SyncPeerStore(clientHome);
        ObjectNode peer = SyncProtocol.mapper().createObjectNode()
                .put("transport", "tls")
                .put("address", "tls://" + host + ":" + port)
                .put("fingerprint", fingerprint)
                .put("tokenFile", tokenFile.toString());
        store.savePeer(name, peer);
    }
}
