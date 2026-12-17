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
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

class PeerHostBridgeTest {

    @TempDir
    Path temp;

    @Test
    void hostControlIsFailClosedByDefault() throws Exception {
        Path serverHome = Files.createDirectories(temp.resolve("srv-closed"));
        Path clientHome = Files.createDirectories(temp.resolve("cli-closed"));
        Path project = Files.createDirectories(temp.resolve("proj-closed"));

        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager srvCoord = new CoordinationStateManager(project, "srv-closed", SyncProtocol.mapper());
        CoordinationStateManager cliCoord = new CoordinationStateManager(project, "cli-closed", SyncProtocol.mapper());

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), srvCoord, false, false, false,
                        false, true, true, false, List.of("skills"), new ReentrantLock(), null, null, project))) {
            registerPeer(clientHome, "workstation", "127.0.0.1", server.port(), fingerprint, token);
            PeerService client = new PeerService(clientHome, project, cliCoord);

            ObjectNode status = client.execute(SyncProtocol.mapper().createObjectNode()
                    .put("action", "status").put("peer", "workstation"));
            assertTrue(status.path("ok").asBoolean());
            assertFalse(status.path("allowHostControl").asBoolean());

            IOException denied = assertThrows(IOException.class, () -> client.execute(
                    SyncProtocol.mapper().createObjectNode()
                            .put("action", "host_processes")
                            .put("subAction", "list")
                            .put("peer", "workstation")));
            assertTrue(denied.getMessage().toLowerCase().contains("disabled"), "got: " + denied.getMessage());
        }
    }

    @Test
    void hostControlSupportsProcessesEnforcersCompanionsAndRemoteTerminalWhenOptedIn() throws Exception {
        Path serverHome = Files.createDirectories(temp.resolve("srv-open"));
        Path clientHome = Files.createDirectories(temp.resolve("cli-open"));
        Path project = Files.createDirectories(temp.resolve("proj-open"));

        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager srvCoord = new CoordinationStateManager(project, "srv-open", SyncProtocol.mapper());
        CoordinationStateManager cliCoord = new CoordinationStateManager(project, "cli-open", SyncProtocol.mapper());

        Path procLog = Files.createDirectories(project.resolve(".kompile/logs")).resolve("proc-1.log");
        Files.writeString(procLog, "step 1\nstep 2 done\n", StandardCharsets.UTF_8);
        srvCoord.publishProcess("proc-1", "echo hi", "test job", 999999L, "completed", procLog.toString(), "command");

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), srvCoord, false, false, false,
                        false, true, true, true, List.of("skills"), new ReentrantLock(), null, null, project))) {
            registerPeer(clientHome, "workstation", "127.0.0.1", server.port(), fingerprint, token);
            PeerService client = new PeerService(clientHome, project, cliCoord);

            ObjectNode status = client.execute(SyncProtocol.mapper().createObjectNode()
                    .put("action", "status").put("peer", "workstation"));
            assertTrue(status.path("allowHostControl").asBoolean());

            // 1. Processes list & output & config
            ObjectNode procs = client.execute(SyncProtocol.mapper().createObjectNode()
                    .put("action", "host_processes").put("subAction", "list").put("peer", "workstation"));
            assertTrue(procs.path("ok").asBoolean());
            assertTrue(procs.path("processes").size() >= 1);

            ObjectNode procOut = client.execute(SyncProtocol.mapper().createObjectNode()
                    .put("action", "host_processes").put("subAction", "output")
                    .put("peer", "workstation").put("processId", "proc-1").put("tail", 20));
            assertTrue(procOut.path("ok").asBoolean());
            assertTrue(procOut.path("output").asText("").contains("step 2 done"));

            ObjectNode cfgSet = client.execute(SyncProtocol.mapper().createObjectNode()
                    .put("action", "host_processes").put("subAction", "config_set")
                    .put("peer", "workstation").put("confirmed", true)
                    .put("maxConcurrent", 4).put("maxRuntimeMinutes", 30));
            assertTrue(cfgSet.path("ok").asBoolean());
            assertEquals(4, cfgSet.path("config").path("maxConcurrent").asInt());

            // 2. Process & Build Enforcers
            ObjectNode setBuildReq = SyncProtocol.mapper().createObjectNode()
                    .put("action", "host_enforcers").put("subAction", "set_build")
                    .put("peer", "workstation").put("confirmed", true).put("enabled", true);
            ArrayNode patterns = setBuildReq.putArray("bannedPatterns");
            patterns.add("mvn deploy");
            ObjectNode setBuildRes = client.execute(setBuildReq);
            assertTrue(setBuildRes.path("ok").asBoolean());

            ObjectNode enforcers = client.execute(SyncProtocol.mapper().createObjectNode()
                    .put("action", "host_enforcers").put("subAction", "get").put("peer", "workstation"));
            assertTrue(enforcers.path("ok").asBoolean());
            assertEquals("mvn deploy", enforcers.path("build").path("bannedPatterns").get(0).asText());

            // 3. Companions status
            ObjectNode companions = client.execute(SyncProtocol.mapper().createObjectNode()
                    .put("action", "host_companions").put("subAction", "status").put("peer", "workstation"));
            assertTrue(companions.path("ok").asBoolean());
            assertTrue(companions.has("contextualIntelligenceInstalled"));
            assertTrue(companions.has("codingToolsInstalled"));

            // 4. Remote Terminal launch, transcript, remove
            ObjectNode termLaunch = client.execute(SyncProtocol.mapper().createObjectNode()
                    .put("action", "host_terminal").put("subAction", "launch")
                    .put("peer", "workstation").put("confirmed", true)
                    .put("command", "echo KOMPILE_REMOTE_OK"));
            assertTrue(termLaunch.path("ok").asBoolean());
            String termId = termLaunch.path("session").path("id").asText();
            assertFalse(termId.isBlank());

            String transcript = "";
            for (int i = 0; i < 20; i++) {
                ObjectNode tr = client.execute(SyncProtocol.mapper().createObjectNode()
                        .put("action", "host_terminal").put("subAction", "transcript")
                        .put("peer", "workstation").put("sessionId", termId));
                transcript = tr.path("transcript").asText("");
                if (transcript.contains("KOMPILE_REMOTE_OK")) break;
                Thread.sleep(50L);
            }
            assertTrue(transcript.contains("KOMPILE_REMOTE_OK"), "transcript was: " + transcript);

            ObjectNode removed = client.execute(SyncProtocol.mapper().createObjectNode()
                    .put("action", "host_terminal").put("subAction", "remove")
                    .put("peer", "workstation").put("confirmed", true).put("sessionId", termId));
            assertTrue(removed.path("ok").asBoolean());
            assertTrue(removed.path("removed").asBoolean());
        }
    }

    private void registerPeer(Path clientHome, String name, String host, int port, String fp, String token) throws Exception {
        Path tokenFile = Files.createDirectories(clientHome.resolve("peer/tokens")).resolve(name + ".token");
        Files.writeString(tokenFile, token + "\n", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(tokenFile, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
        }
        SyncPeerStore store = new SyncPeerStore(clientHome);
        ObjectNode peer = SyncProtocol.mapper().createObjectNode()
                .put("address", "tls://" + host + ":" + port)
                .put("fingerprint", fp)
                .put("tokenFile", tokenFile.toString());
        store.savePeer(name, peer);
    }
}
