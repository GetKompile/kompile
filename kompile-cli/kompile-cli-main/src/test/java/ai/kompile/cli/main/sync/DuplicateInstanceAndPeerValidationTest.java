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

import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sources.HarnessSourceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.DatagramSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DuplicateInstanceAndPeerValidationTest {

    @TempDir
    Path tempDir;

    @Test
    void homeIdentityDetectsSameDirectoryAcrossSymlinksAndDistinguishesSeparateHomes() throws Exception {
        Path homeA = Files.createDirectories(tempDir.resolve("home-a"));
        Path homeB = Files.createDirectories(tempDir.resolve("home-b"));
        Path symlinkToA = Files.createSymbolicLink(tempDir.resolve("home-a-link"), homeA);

        KompileHomeIdentity idA1 = KompileHomeIdentity.loadOrCreate(homeA);
        KompileHomeIdentity idA2 = KompileHomeIdentity.loadOrCreate(symlinkToA);
        KompileHomeIdentity idB = KompileHomeIdentity.loadOrCreate(homeB);

        assertEquals(idA1.homeId(), idA2.homeId());
        assertNotEquals(idA1.homeId(), idB.homeId());
        assertTrue(KompileHomeIdentity.isSameKompileHome(homeA, symlinkToA));
        assertFalse(KompileHomeIdentity.isSameKompileHome(homeA, homeB));
    }

    @Test
    void peerAddRejectsSameHomeEvenWithDifferentTlsCertificateAndRejectsDuplicatePeer() throws Exception {
        Path homeA = Files.createDirectories(tempDir.resolve("home-a"));
        Path homeB = Files.createDirectories(tempDir.resolve("home-b"));
        Path work = Files.createDirectories(tempDir.resolve("work"));

        // Separate TLS identity dir pointing at the SAME homeA (simulates 2 instances sharing ~/.kompile)
        Path altIdentityForA = tempDir.resolve("alt-id-for-a");
        PeerTls.init(altIdentityForA);
        String altFpA = PeerTls.fingerprint(altIdentityForA.resolve("identity.p12"), altIdentityForA.resolve("password"));
        String altTokenA = PeerTls.readSecret(altIdentityForA.resolve("token"));

        // Distinct valid peer homeB
        Path idB = homeB.resolve("peer/identity");
        PeerTls.init(idB);
        String fpB = PeerTls.fingerprint(idB.resolve("identity.p12"), idB.resolve("password"));
        String tokenB = PeerTls.readSecret(idB.resolve("token"));

        CoordinationStateManager coordA = new CoordinationStateManager(work, "coord-a", SyncProtocol.mapper());
        CoordinationStateManager coordB = new CoordinationStateManager(work, "coord-b", SyncProtocol.mapper());
        try {
            PeerService serviceA = new PeerService(homeA, work, coordA);
            serviceA.execute(SyncProtocol.mapper().createObjectNode().put("action", "init").put("confirmed", true));
            String localFpA = PeerIdentityGuard.localFingerprint(homeA);

            // 1. Pairing with our own TLS identity is rejected immediately
            ObjectNode selfAdd = SyncProtocol.mapper().createObjectNode()
                    .put("action", "add").put("peer", "myself")
                    .put("address", "tls://127.0.0.1:7337")
                    .put("fingerprint", localFpA)
                    .put("tokenFile", homeA.resolve("peer/identity/token").toString())
                    .put("confirmed", true);
            IOException selfErr = assertThrows(IOException.class, () -> serviceA.execute(selfAdd));
            assertTrue(selfErr.getMessage().toLowerCase().contains("same") || selfErr.getMessage().toLowerCase().contains("tls identity"),
                    "Expected clear self-peer rejection: " + selfErr.getMessage());

            // 2. Pairing with another listener that has a DIFFERENT cert but serves the SAME homeA is rejected via homeId!
            SyncPaths mountsA = SyncPaths.configured(homeA, SyncScope.GLOBAL, null);
            try (PeerServer duplicateServerOnHomeA = new PeerServer(
                    "127.0.0.1", 0,
                    PeerTls.serverContext(altIdentityForA.resolve("identity.p12"), altIdentityForA.resolve("password")),
                    altTokenA,
                    () -> PeerService.handler(mountsA, SyncCatalog.DEFAULT_COMPONENTS, coordA, false, false))) {

                ObjectNode sameHomeAdd = SyncProtocol.mapper().createObjectNode()
                        .put("action", "add").put("peer", "dup-same-folder")
                        .put("address", "tls://127.0.0.1:" + duplicateServerOnHomeA.port())
                        .put("fingerprint", altFpA)
                        .put("tokenFile", altIdentityForA.resolve("token").toString())
                        .put("confirmed", true);
                IOException sameHomeErr = assertThrows(IOException.class, () -> serviceA.execute(sameHomeAdd));
                assertTrue(sameHomeErr.getMessage().contains("same Kompile home"),
                        "Expected same-home rejection: " + sameHomeErr.getMessage());
            }

            // 3. Pairing with a genuinely separate Kompile home on the same host (homeB) SUCCEEDS,
            //    and attempting to pair homeB a second time under a different alias is rejected as a duplicate!
            SyncPaths mountsB = SyncPaths.configured(homeB, SyncScope.GLOBAL, null);
            try (PeerServer validServerB = new PeerServer(
                    "127.0.0.1", 0,
                    PeerTls.serverContext(idB.resolve("identity.p12"), idB.resolve("password")),
                    tokenB,
                    () -> PeerService.handler(mountsB, SyncCatalog.DEFAULT_COMPONENTS, coordB, false, false))) {

                ObjectNode validAdd = SyncProtocol.mapper().createObjectNode()
                        .put("action", "add").put("peer", "other-profile")
                        .put("address", "tls://127.0.0.1:" + validServerB.port())
                        .put("fingerprint", fpB)
                        .put("tokenFile", idB.resolve("token").toString())
                        .put("confirmed", true);
                ObjectNode added = serviceA.execute(validAdd);
                assertTrue(added.path("ok").asBoolean());
                assertEquals(KompileHomeIdentity.loadOrCreate(homeB).homeId(), added.path("remoteHomeId").asText());

                // Attempt to register homeB again under a second name -> rejected as duplicate
                ObjectNode dupAdd = validAdd.deepCopy().put("peer", "other-profile-alias");
                IOException dupErr = assertThrows(IOException.class, () -> serviceA.execute(dupAdd));
                assertTrue(dupErr.getMessage().contains("Duplicate peer"),
                        "Expected duplicate peer rejection: " + dupErr.getMessage());
            }
        } finally {
            coordA.shutdown();
            coordB.shutdown();
        }
    }

    @Test
    void peerSyncAndListAndSourcesGuardPreExistingSelfPeersAndSameHomeLocalDir() throws Exception {
        Path homeA = Files.createDirectories(tempDir.resolve("home-guard"));
        Path symlinkToA = Files.createSymbolicLink(tempDir.resolve("home-guard-link"), homeA);
        Path work = Files.createDirectories(tempDir.resolve("work-guard"));

        CoordinationStateManager coord = new CoordinationStateManager(work, "coord-guard", SyncProtocol.mapper());
        try {
            PeerService service = new PeerService(homeA, work, coord);
            service.execute(SyncProtocol.mapper().createObjectNode().put("action", "init").put("confirmed", true));
            String homeIdA = KompileHomeIdentity.loadOrCreate(homeA).homeId();

            // Simulate a stale/hand-edited self-pointing peer record in sync/peers/
            SyncPeerStore store = new SyncPeerStore(homeA);
            ObjectNode badPeer = SyncProtocol.mapper().createObjectNode()
                    .put("name", "accidental-self")
                    .put("address", "tls://127.0.0.1:7337")
                    .put("fingerprint", PeerIdentityGuard.localFingerprint(homeA))
                    .put("tokenFile", homeA.resolve("peer/identity/token").toString())
                    .put("remoteHomeId", homeIdA);
            store.savePeer("accidental-self", badPeer);

            // peer list must flag selfPeer=true, validSyncPeer=false
            ObjectNode listResp = service.execute(SyncProtocol.mapper().createObjectNode().put("action", "list"));
            JsonNode peerEntry = listResp.path("peers").get(0);
            assertTrue(peerEntry.path("selfPeer").asBoolean());
            assertFalse(peerEntry.path("validSyncPeer").asBoolean());
            assertFalse(peerEntry.path("invalidReason").asText("").isBlank());

            // peer sync must refuse to run
            ObjectNode syncReq = SyncProtocol.mapper().createObjectNode()
                    .put("action", "sync").put("peer", "accidental-self").put("dryRun", true);
            IOException syncErr = assertThrows(IOException.class, () -> service.execute(syncReq));
            assertTrue(syncErr.getMessage().contains("Refusing to sync"));

            // HarnessSourceService must refuse attaching own Kompile home (via symlink) OR self-pointing peer
            HarnessSourceService sources = new HarnessSourceService(homeA, work);
            assertThrows(IllegalArgumentException.class, () ->
                    sources.addSource("self-dir", HarnessSourceConfig.TYPE_LOCAL_DIR, symlinkToA.toString(),
                            HarnessSourceConfig.MODE_READ_WRITE, null, 100, "", true, null, ""));
            assertThrows(IllegalArgumentException.class, () ->
                    sources.addSource("self-peer", HarnessSourceConfig.TYPE_PEER, "accidental-self",
                            HarnessSourceConfig.MODE_READ_WRITE, null, 100, "", true, null, ""));
        } finally {
            coord.shutdown();
        }
    }

    @Test
    void localStatusDetectsDuplicateLiveWebInstancesSharingSameKompileHome() throws Exception {
        Path home = Files.createDirectories(tempDir.resolve("home-instances"));
        Path work = Files.createDirectories(tempDir.resolve("work-instances"));
        long currentPid = ProcessHandle.current().pid();

        // Register two live web harness instances (different ports, including launcher type kompile-app-chat),
        // a duplicate pid:port registration for the first server (must deduplicate to 1), plus 1 dead PID.
        InstanceRegistry.register(home, InstanceInfo.builder()
                .name("kompile-chat-web-8081").type("kompile-app-chat").port(8081).pid(currentPid)
                .startedAt(Instant.now()).build());
        InstanceRegistry.register(home, InstanceInfo.builder()
                .name("chat-8081-" + currentPid).type("chat").port(8081).pid(currentPid)
                .startedAt(Instant.now()).build());
        InstanceRegistry.register(home, InstanceInfo.builder()
                .name("chat-harness-8082-" + currentPid).type("chat-harness").port(8082).pid(currentPid)
                .startedAt(Instant.now()).build());
        InstanceRegistry.register(home, InstanceInfo.builder()
                .name("chat-harness-8083-99999999").type("chat-harness").port(8083).pid(99_999_999L)
                .startedAt(Instant.now()).build());

        CoordinationStateManager coord = new CoordinationStateManager(work, "coord-inst", SyncProtocol.mapper());
        try {
            PeerService service = new PeerService(home, work, coord);
            ObjectNode status = service.execute(SyncProtocol.mapper().createObjectNode().put("action", "local_status"));
            assertTrue(status.path("duplicateInstancesDetected").asBoolean());
            assertEquals(2, status.path("activeWebInstanceCount").asInt(),
                    "Same pid:port must deduplicate while distinct ports count as 2");
            assertEquals(3, status.path("activeInstances").size(), "Dead PID must be ignored");
            assertTrue(status.path("duplicateInstanceWarning").asText("").contains("2 web/chat instances"));
        } finally {
            coord.shutdown();
        }
    }

    @Test
    void autoDiscoveryBroadcastsOverUdpAndAutoPullsCredentialsOverTlsWithoutTokenFilePath() throws Exception {
        Path homeA = Files.createDirectories(tempDir.resolve("home-disc-a"));
        Path homeB = Files.createDirectories(tempDir.resolve("home-disc-b"));
        Path work = Files.createDirectories(tempDir.resolve("work-disc"));
        Files.createDirectories(homeB.resolve("skills/remote-skill"));
        Files.writeString(homeB.resolve("skills/remote-skill/SKILL.md"), "# Remote skill\nAuto-discovered!\n");

        int udpPort;
        try (DatagramSocket probe = new DatagramSocket(0)) {
            udpPort = probe.getLocalPort();
        }

        CoordinationStateManager coordA = new CoordinationStateManager(work, "disc-a", SyncProtocol.mapper());
        CoordinationStateManager coordB = new CoordinationStateManager(work, "disc-b", SyncProtocol.mapper());
        try {
            PeerService serviceA = new PeerService(homeA, work, coordA);
            PeerService serviceB = new PeerService(homeB, work, coordB);
            serviceA.execute(SyncProtocol.mapper().createObjectNode().put("action", "init").put("confirmed", true));
            serviceB.execute(SyncProtocol.mapper().createObjectNode().put("action", "init").put("confirmed", true));

            // Missing token file gives actionable error message (not bare NoSuchFileException)
            ObjectNode missingTokenReq = SyncProtocol.mapper().createObjectNode()
                    .put("action", "add").put("peer", "bazzite")
                    .put("address", "tls://127.0.0.1:7337")
                    .put("fingerprint", "a".repeat(64))
                    .put("tokenFile", tempDir.resolve("var/home/bazzite/.kompile/peer/identity/token").toString())
                    .put("confirmed", true);
            IOException missingErr = assertThrows(IOException.class, () -> serviceA.execute(missingTokenReq));
            assertTrue(missingErr.getMessage().contains("not found on this host"),
                    "Expected clear missing-file error: " + missingErr.getMessage());

            // Start listener on homeB with broadcast enabled on custom UDP port
            ObjectNode listenReq = SyncProtocol.mapper().createObjectNode()
                    .put("action", "listen").put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", true).put("discoveryPort", udpPort).put("confirmed", true);
            listenReq.putArray("components").add("skills").add("memories").add("roles");
            ObjectNode startedB = serviceB.execute(listenReq);
            int portB = startedB.path("port").asInt();
            assertTrue(startedB.path("broadcast").asBoolean());

            try {
                // homeB scanning itself must NOT list itself as a remote peer!
                ObjectNode selfScan = serviceB.execute(SyncProtocol.mapper().createObjectNode()
                        .put("action", "discover").put("discoveryPort", udpPort).put("timeoutMs", 600));
                assertEquals(0, selfScan.path("count").asInt(), "Self must never appear in LAN discovery: " + selfScan);

                // homeA scanning discovers homeB over UDP without leaking raw token in UDP beacon!
                ObjectNode scanA = serviceA.execute(SyncProtocol.mapper().createObjectNode()
                        .put("action", "discover").put("discoveryPort", udpPort).put("timeoutMs", 800));
                assertEquals(1, scanA.path("count").asInt(), "homeA should discover homeB: " + scanA);
                JsonNode foundB = scanA.path("discovered").get(0);
                assertEquals(portB, foundB.path("port").asInt());
                assertEquals(KompileHomeIdentity.loadOrCreate(homeB).homeId(), foundB.path("homeId").asText());
                assertFalse(foundB.has("token"), "Raw token must never be broadcast over cleartext UDP");
                assertFalse(foundB.path("alreadyPaired").asBoolean());

                // homeA pairs with homeB passing ONLY name + address (zero fingerprint / zero tokenFile!)
                ObjectNode autoAdd = SyncProtocol.mapper().createObjectNode()
                        .put("action", "add").put("peer", "box-b")
                        .put("address", "tls://127.0.0.1:" + portB)
                        .put("confirmed", true);
                ObjectNode paired = serviceA.execute(autoAdd);
                assertTrue(paired.path("ok").asBoolean());
                assertTrue(paired.path("autoDiscovered").asBoolean());
                Path savedTokenFile = Path.of(paired.path("tokenFile").asText());
                assertTrue(Files.isRegularFile(savedTokenFile), "Auto-pulled token must be saved locally");

                // Live status & sync work immediately using the auto-pulled cert pin & token!
                ObjectNode status = serviceA.execute(SyncProtocol.mapper().createObjectNode()
                        .put("action", "status").put("peer", "box-b"));
                assertTrue(status.path("ok").asBoolean());
                assertTrue(status.path("validSyncPeer").asBoolean());

                ObjectNode sync = serviceA.execute(SyncProtocol.mapper().createObjectNode()
                        .put("action", "sync").put("peer", "box-b").put("dryRun", false).put("confirmed", true));
                assertTrue(sync.path("ok").asBoolean());
                assertTrue(Files.exists(homeA.resolve("skills/remote-skill/SKILL.md")),
                        "Skill should sync cleanly after zero-config auto-pull pairing");
            } finally {
                serviceB.execute(SyncProtocol.mapper().createObjectNode().put("action", "stop").put("confirmed", true));
            }

            // When listener restarts with broadcast=false (--no-broadcast), TLS op=discover rejects cleanly
            ObjectNode noBroadcastListen = SyncProtocol.mapper().createObjectNode()
                    .put("action", "listen").put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", false).put("confirmed", true);
            noBroadcastListen.putArray("components").add("skills");
            ObjectNode quietB = serviceB.execute(noBroadcastListen);
            try {
                IOException disabledErr = assertThrows(IOException.class,
                        () -> PeerConnection.probeDiscovery("tls://127.0.0.1:" + quietB.path("port").asInt()));
                assertTrue(disabledErr.getMessage().contains("disabled"),
                        "Expected disabled auto-discovery message: " + disabledErr.getMessage());
            } finally {
                serviceB.execute(SyncProtocol.mapper().createObjectNode().put("action", "stop").put("confirmed", true));
            }
        } finally {
            coordA.shutdown();
            coordB.shutdown();
        }
    }

    @Test
    void listenerShutsDownAutomaticallyWhenParentProcessExitsAndAllowsImmediatePortRebind() throws Exception {
        Path home = Files.createDirectories(tempDir.resolve("home-parent-exit"));
        Path work = Files.createDirectories(tempDir.resolve("work-parent-exit"));
        CoordinationStateManager coord = new CoordinationStateManager(work, "coord-parent", SyncProtocol.mapper());

        // Spawn a real dummy parent process we control and can kill to simulate parent web process death.
        Process dummyParent = new ProcessBuilder("sleep", "30").start();
        try {
            PeerService service = new PeerService(home, work, coord);
            service.execute(SyncProtocol.mapper().createObjectNode().put("action", "init").put("confirmed", true));

            ObjectNode listenReq = SyncProtocol.mapper().createObjectNode()
                    .put("action", "listen").put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", false).put("parentPid", dummyParent.pid()).put("confirmed", true);
            listenReq.putArray("components").add("skills");
            ObjectNode started = service.execute(listenReq);
            int boundPort = started.path("port").asInt();
            assertEquals(dummyParent.pid(), started.path("parentPid").asLong());
            assertTrue(Files.isRegularFile(home.resolve("peer/listener.json")));

            // Kill the dummy parent forcibly (simulating SIGKILL on main kompile web process)
            dummyParent.destroyForcibly();
            dummyParent.waitFor();

            // Wait up to 3s for ProcessHandle.onExit() to close the listener and release the port
            long deadline = System.currentTimeMillis() + 3_000L;
            while (System.currentTimeMillis() < deadline
                    && service.execute(SyncProtocol.mapper().createObjectNode().put("action", "local_status")).path("listening").asBoolean()) {
                Thread.sleep(50L);
            }
            assertFalse(service.execute(SyncProtocol.mapper().createObjectNode().put("action", "local_status")).path("listening").asBoolean(),
                    "Listener must auto-stop when parent PID exits");
            assertFalse(Files.exists(home.resolve("peer/listener.json")),
                    "listener.json must be cleaned up when parent PID exits");

            // Immediate rebind on the exact same port must succeed (SO_REUSEADDR)
            ObjectNode rebindReq = SyncProtocol.mapper().createObjectNode()
                    .put("action", "listen").put("bind", "127.0.0.1").put("port", boundPort)
                    .put("broadcast", false).put("confirmed", true);
            rebindReq.putArray("components").add("skills");
            ObjectNode rebound = service.execute(rebindReq);
            try {
                assertEquals(boundPort, rebound.path("port").asInt());
            } finally {
                service.execute(SyncProtocol.mapper().createObjectNode().put("action", "stop").put("confirmed", true));
            }
        } finally {
            if (dummyParent.isAlive()) dummyParent.destroyForcibly();
            coord.shutdown();
        }
    }
}
