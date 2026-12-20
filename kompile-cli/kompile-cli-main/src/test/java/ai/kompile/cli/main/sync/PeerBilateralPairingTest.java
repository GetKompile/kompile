package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies automatic bilateral TLS peering:
 * <ul>
 *   <li>When A connects to B while both have listeners, B automatically registers A as a full TLS peer.</li>
 *   <li>When A connects to B without a listener yet, B immediately shows A as an inbound-only peer and
 *       automatically upgrades A in-place to a full bilateral TLS peer as soon as A starts listening.</li>
 *   <li>Explicit fingerprint+token pairing (even with broadcast=false) is also bilateral.</li>
 *   <li>Loopback-only listeners from non-loopback remote IPs are safely recorded as inbound-only.</li>
 *   <li>Repeated registrations are idempotent and self-registration is rejected.</li>
 * </ul>
 */
class PeerBilateralPairingTest {

    @TempDir
    Path temp;

    private static ObjectNode args(String action) {
        return SyncProtocol.mapper().createObjectNode().put("action", action);
    }

    @Test
    void bilateralPairingWhenBothPeersListenEnablesImmediateTwoWayAccess() throws Exception {
        Path homeA = Files.createDirectories(temp.resolve("home-a"));
        Path homeB = Files.createDirectories(temp.resolve("home-b"));
        Path workA = Files.createDirectories(temp.resolve("work-a"));
        Path workB = Files.createDirectories(temp.resolve("work-b"));

        // Seed a skill on A so B can search/sync from A immediately after A pairs with B.
        Files.createDirectories(homeA.resolve("skills/alpha-skill"));
        Files.writeString(homeA.resolve("skills/alpha-skill/SKILL.md"), "# Alpha Skill\nBilateral needle token 42\n");

        CoordinationStateManager coordA = new CoordinationStateManager(workA, "alpha", SyncProtocol.mapper());
        CoordinationStateManager coordB = new CoordinationStateManager(workB, "beta", SyncProtocol.mapper());
        PeerService serviceA = new PeerService(homeA, workA, coordA);
        PeerService serviceB = new PeerService(homeB, workB, coordB);

        try {
            serviceA.execute(args("init").put("confirmed", true));
            serviceB.execute(args("init").put("confirmed", true));

            ObjectNode listenA = serviceA.execute(args("listen")
                    .put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", true).put("discoveryPort", 0)
                    .put("confirmed", true));
            ObjectNode listenB = serviceB.execute(args("listen")
                    .put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", true).put("discoveryPort", 0)
                    .put("confirmed", true));

            int portA = listenA.path("port").asInt();
            int portB = listenB.path("port").asInt();
            String fpA = listenA.path("fingerprint").asText();
            String homeIdA = KompileHomeIdentity.loadOrCreate(homeA).homeId();

            // ONLY A connects to B (zero-config TLS auto-pair). B never manually runs `peer add`.
            ObjectNode addResp = serviceA.execute(args("add")
                    .put("peer", "beta")
                    .put("address", "tls://127.0.0.1:" + portB)
                    .put("confirmed", true));
            assertTrue(addResp.path("ok").asBoolean(), addResp.toPrettyString());
            JsonNode reciprocal = addResp.path("reciprocal");
            assertTrue(reciprocal.path("registered").asBoolean(), addResp.toPrettyString());
            assertEquals("bilateral", reciprocal.path("mode").asText(), addResp.toPrettyString());
            assertEquals("tls://127.0.0.1:" + portA, reciprocal.path("address").asText());
            String aliasOnB = reciprocal.path("peerName").asText();
            assertFalse(aliasOnB.isBlank());

            // B's `peer list` immediately shows A as a full bilateral TLS peer.
            ObjectNode listB = serviceB.execute(args("list"));
            assertEquals(1, listB.path("peers").size(), listB.toPrettyString());
            JsonNode peerAOnB = listB.path("peers").get(0);
            assertEquals(aliasOnB, peerAOnB.path("name").asText());
            assertEquals("tls://127.0.0.1:" + portA, peerAOnB.path("address").asText());
            assertEquals(fpA, peerAOnB.path("fingerprint").asText());
            assertEquals(homeIdA, peerAOnB.path("remoteHomeId").asText());
            assertTrue(peerAOnB.path("reciprocal").asBoolean());
            assertFalse(peerAOnB.path("inboundOnly").asBoolean(false));
            assertTrue(peerAOnB.path("validSyncPeer").asBoolean());

            // Stored peer JSON on B must never embed the secret token; token lives in peer/tokens/<alias>.token.
            String rawPeerJson = Files.readString(homeB.resolve("sync/peers/" + aliasOnB + ".json"));
            String secretTokenA = PeerTls.readSecret(homeA.resolve("peer/identity/token"));
            assertFalse(rawPeerJson.contains(secretTokenA), "Peer JSON must never contain raw secret token");
            assertTrue(Files.isRegularFile(homeB.resolve("peer/tokens/" + aliasOnB + ".token")));

            // B can immediately call status and federated search against A without any manual pairing on B!
            ObjectNode statusFromB = serviceB.execute(args("status").put("peer", aliasOnB));
            assertTrue(statusFromB.path("ok").asBoolean(), statusFromB.toPrettyString());
            assertEquals(homeIdA, statusFromB.path("homeId").asText());

            ObjectNode searchFromB = serviceB.execute(args("search")
                    .put("peer", aliasOnB)
                    .put("includeLocal", false)
                    .put("query", "Bilateral needle token 42"));
            assertTrue(searchFromB.path("ok").asBoolean(), searchFromB.toPrettyString());
            assertTrue(searchFromB.path("hits").size() >= 1, "Expected B to search A's skill immediately: " + searchFromB.toPrettyString());
        } finally {
            try { serviceA.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
            try { serviceB.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
            coordA.shutdown();
            coordB.shutdown();
        }
    }

    @Test
    void inboundOnlyPeerIsVisibleImmediatelyAndAutoUpgradesWhenInitiatorStartsListening() throws Exception {
        Path homeA = Files.createDirectories(temp.resolve("home-inbound-a"));
        Path homeB = Files.createDirectories(temp.resolve("home-inbound-b"));
        Path workA = Files.createDirectories(temp.resolve("work-inbound-a"));
        Path workB = Files.createDirectories(temp.resolve("work-inbound-b"));

        CoordinationStateManager coordA = new CoordinationStateManager(workA, "alpha-in", SyncProtocol.mapper());
        CoordinationStateManager coordB = new CoordinationStateManager(workB, "beta-in", SyncProtocol.mapper());
        PeerService serviceA = new PeerService(homeA, workA, coordA);
        PeerService serviceB = new PeerService(homeB, workB, coordB);

        try {
            serviceB.execute(args("init").put("confirmed", true));
            ObjectNode listenB = serviceB.execute(args("listen")
                    .put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", true).put("discoveryPort", 0)
                    .put("confirmed", true));
            int portB = listenB.path("port").asInt();

            // A has NOT initialized a peer identity or started a listener yet.
            String homeIdA = KompileHomeIdentity.loadOrCreate(homeA).homeId();
            ObjectNode addResp = serviceA.execute(args("add")
                    .put("peer", "beta")
                    .put("address", "tls://127.0.0.1:" + portB)
                    .put("confirmed", true));
            assertTrue(addResp.path("ok").asBoolean(), addResp.toPrettyString());
            assertTrue(addResp.path("reciprocal").path("registered").asBoolean(), addResp.toPrettyString());
            assertEquals("inbound_only", addResp.path("reciprocal").path("mode").asText(), addResp.toPrettyString());
            String aliasOnB = addResp.path("reciprocal").path("peerName").asText();

            // B immediately shows A in `peer list` as inbound-only.
            ObjectNode listBefore = serviceB.execute(args("list"));
            assertEquals(1, listBefore.path("peers").size(), listBefore.toPrettyString());
            JsonNode inboundEntry = listBefore.path("peers").get(0);
            assertEquals(aliasOnB, inboundEntry.path("name").asText());
            assertTrue(inboundEntry.path("inboundOnly").asBoolean());
            assertTrue(inboundEntry.path("reciprocal").asBoolean());
            assertEquals("", inboundEntry.path("address").asText(""));
            assertEquals("127.0.0.1", inboundEntry.path("remoteAddress").asText(""));
            assertEquals(homeIdA, inboundEntry.path("remoteHomeId").asText());

            // TLS-only clients cleanly skip inbound-only peers; inspector classifies them as inbound-only (not ssh).
            assertTrue(PeerSearchClient.listTlsPeers(homeB).isEmpty());
            PeerConnectivityInspector.Snapshot snap = PeerConnectivityInspector.inspect(homeB, true);
            assertEquals(1, snap.peers().size());
            assertEquals("inbound", snap.peers().get(0).transport());
            assertEquals("inbound-only", snap.peers().get(0).state());

            // Outbound status from B gives a clear message while A has no listener.
            IOException err = assertThrows(IOException.class,
                    () -> serviceB.execute(args("status").put("peer", aliasOnB)));
            assertTrue(err.getMessage().contains("without an active TLS listener"), err.getMessage());

            // Now A initializes identity and starts listening -> A automatically announces itself to B!
            serviceA.execute(args("init").put("confirmed", true));
            ObjectNode listenA = serviceA.execute(args("listen")
                    .put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", true).put("discoveryPort", 0)
                    .put("confirmed", true));
            int portA = listenA.path("port").asInt();
            String fpA = listenA.path("fingerprint").asText();

            // Wait briefly for the background announcement from A's listen() to upgrade B's record in-place.
            long deadline = System.currentTimeMillis() + 5_000L;
            JsonNode upgraded = null;
            while (System.currentTimeMillis() < deadline) {
                ObjectNode listAfter = serviceB.execute(args("list"));
                if (listAfter.path("peers").size() == 1
                        && !listAfter.path("peers").get(0).path("inboundOnly").asBoolean(false)
                        && ("tls://127.0.0.1:" + portA).equals(listAfter.path("peers").get(0).path("address").asText(""))) {
                    upgraded = listAfter.path("peers").get(0);
                    break;
                }
                Thread.sleep(50L);
            }
            assertNotNull(upgraded, "Expected B's peer record to auto-upgrade to full bilateral TLS after A started listening");
            assertEquals(aliasOnB, upgraded.path("name").asText(), "Upgrade must keep existing peer alias (no duplicate)");
            assertEquals(fpA, upgraded.path("fingerprint").asText());
            assertEquals(List.of(aliasOnB), PeerSearchClient.listTlsPeers(homeB));

            // B can now immediately query status on A!
            ObjectNode statusFromB = serviceB.execute(args("status").put("peer", aliasOnB));
            assertTrue(statusFromB.path("ok").asBoolean(), statusFromB.toPrettyString());
            assertEquals(homeIdA, statusFromB.path("homeId").asText());
        } finally {
            try { serviceA.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
            try { serviceB.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
            coordA.shutdown();
            coordB.shutdown();
        }
    }

    @Test
    void explicitFingerprintAndTokenPairingWithNoBroadcastIsAlsoBilateral() throws Exception {
        Path homeA = Files.createDirectories(temp.resolve("home-explicit-a"));
        Path homeB = Files.createDirectories(temp.resolve("home-explicit-b"));
        Path workA = Files.createDirectories(temp.resolve("work-explicit-a"));
        Path workB = Files.createDirectories(temp.resolve("work-explicit-b"));

        CoordinationStateManager coordA = new CoordinationStateManager(workA, "alpha-exp", SyncProtocol.mapper());
        CoordinationStateManager coordB = new CoordinationStateManager(workB, "beta-exp", SyncProtocol.mapper());
        PeerService serviceA = new PeerService(homeA, workA, coordA);
        PeerService serviceB = new PeerService(homeB, workB, coordB);

        try {
            serviceA.execute(args("init").put("confirmed", true));
            serviceB.execute(args("init").put("confirmed", true));

            ObjectNode listenA = serviceA.execute(args("listen")
                    .put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", false)
                    .put("confirmed", true));
            ObjectNode listenB = serviceB.execute(args("listen")
                    .put("bind", "127.0.0.1").put("port", 0)
                    .put("broadcast", false)
                    .put("confirmed", true));

            ObjectNode addResp = serviceA.execute(args("add")
                    .put("peer", "beta-strict")
                    .put("address", "tls://127.0.0.1:" + listenB.path("port").asInt())
                    .put("fingerprint", listenB.path("fingerprint").asText())
                    .put("tokenFile", homeB.resolve("peer/identity/token").toString())
                    .put("confirmed", true));
            assertTrue(addResp.path("ok").asBoolean(), addResp.toPrettyString());
            assertTrue(addResp.path("reciprocal").path("registered").asBoolean());
            assertEquals("bilateral", addResp.path("reciprocal").path("mode").asText());

            String aliasOnB = addResp.path("reciprocal").path("peerName").asText();
            ObjectNode statusFromB = serviceB.execute(args("status").put("peer", aliasOnB));
            assertTrue(statusFromB.path("ok").asBoolean(), statusFromB.toPrettyString());
            assertEquals(listenA.path("homeId").asText(), statusFromB.path("homeId").asText());
        } finally {
            try { serviceA.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
            try { serviceB.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
            coordA.shutdown();
            coordB.shutdown();
        }
    }

    @Test
    void resolveReciprocalAddressHandlesWildcardLoopbackAndRemoteLoopbackSafely() throws Exception {
        InetAddress lanRemote = InetAddress.getByName("192.168.1.42");
        InetAddress loopbackRemote = InetAddress.getByName("127.0.0.1");
        InetAddress ipv6Remote = InetAddress.getByName("2001:db8::5");

        var wildcardLan = PeerService.resolveReciprocalAddress("0.0.0.0", 7337, lanRemote);
        assertEquals("tls://192.168.1.42:7337", wildcardLan.address());
        assertNull(wildcardLan.note());

        var wildcardIpv6 = PeerService.resolveReciprocalAddress("::", 7337, ipv6Remote);
        assertEquals("tls://[" + ipv6Remote.getHostAddress() + "]:7337", wildcardIpv6.address());
        assertEquals(7337, PeerConnection.validateAddress(wildcardIpv6.address()).getPort());
        assertNull(wildcardIpv6.note());

        var sameHostLoopback = PeerService.resolveReciprocalAddress("127.0.0.1", 8443, loopbackRemote);
        assertEquals("tls://127.0.0.1:8443", sameHostLoopback.address());
        assertNull(sameHostLoopback.note());

        var remoteLoopback = PeerService.resolveReciprocalAddress("127.0.0.1", 7337, lanRemote);
        assertNull(remoteLoopback.address());
        assertNotNull(remoteLoopback.note());
        assertTrue(remoteLoopback.note().contains("loopback"), remoteLoopback.note());

        var explicitLan = PeerService.resolveReciprocalAddress("10.0.0.7", 7337, lanRemote);
        assertEquals("tls://10.0.0.7:7337", explicitLan.address());
        assertNull(explicitLan.note());
    }

    @Test
    void repeatedRegistrationIsIdempotentAndSelfRegistrationIsRejected() throws Exception {
        Path homeB = Files.createDirectories(temp.resolve("home-idemp-b"));
        Path workB = Files.createDirectories(temp.resolve("work-idemp-b"));
        CoordinationStateManager coordB = new CoordinationStateManager(workB, "beta-idemp", SyncProtocol.mapper());
        PeerService serviceB = new PeerService(homeB, workB, coordB);

        try {
            serviceB.execute(args("init").put("confirmed", true));
            String homeIdB = KompileHomeIdentity.loadOrCreate(homeB).homeId();
            String fpB = PeerIdentityGuard.localFingerprint(homeB);

            // Self-registration must be rejected.
            ObjectNode selfReq = SyncProtocol.request(1, PeerService.OP_REGISTER_PEER)
                    .put("homeId", homeIdB)
                    .put("hostname", "self-host")
                    .put("fingerprint", fpB)
                    .put("listening", false);
            ObjectNode selfResp = PeerService.handleRegisterPeer(homeB, selfReq, InetAddress.getByName("127.0.0.1"));
            assertFalse(selfResp.path("ok").asBoolean());

            // Valid remote peer registers on port 7337, then re-registers after restarting on port 7444.
            String remoteFp = "a".repeat(64);
            String remoteToken = "b".repeat(64);
            ObjectNode reg1 = SyncProtocol.request(2, PeerService.OP_REGISTER_PEER)
                    .put("homeId", "remote-home-uuid-1")
                    .put("hostname", "workstation")
                    .put("suggestedName", "workstation")
                    .put("fingerprint", remoteFp)
                    .put("token", remoteToken)
                    .put("listening", true)
                    .put("listenerPort", 7337)
                    .put("listenerBind", "0.0.0.0");
            ObjectNode r1 = PeerService.handleRegisterPeer(homeB, reg1, InetAddress.getByName("192.168.1.50"));
            assertTrue(r1.path("ok").asBoolean(), r1.toPrettyString());
            assertFalse(r1.path("updated").asBoolean());
            assertEquals("workstation", r1.path("peerName").asText());
            assertEquals("tls://192.168.1.50:7337", r1.path("address").asText());

            ObjectNode reg2 = reg1.deepCopy().put("id", 3).put("listenerPort", 7444);
            ObjectNode r2 = PeerService.handleRegisterPeer(homeB, reg2, InetAddress.getByName("192.168.1.51"));
            assertTrue(r2.path("ok").asBoolean(), r2.toPrettyString());
            assertTrue(r2.path("updated").asBoolean());
            assertEquals("workstation", r2.path("peerName").asText());
            assertEquals("tls://192.168.1.51:7444", r2.path("address").asText());

            SyncPeerStore store = new SyncPeerStore(homeB);
            assertEquals(List.of("workstation"), store.listPeers());
        } finally {
            coordB.shutdown();
        }
    }
}
