package ai.kompile.cli.main.sync;

import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies peering reconnectivity across server shutdowns, restarts, dead sockets,
 * listener config persistence, and background bilateral reconciliation.
 */
class PeerReconnectTest {

    @TempDir
    Path temp;

    private static ObjectNode args(String action) {
        return SyncProtocol.mapper().createObjectNode().put("action", action);
    }

    @Test
    void peerConnectionAutoReconnectsAfterServerShutdownAndRestart() throws Exception {
        Path idDir = temp.resolve("id");
        PeerTls.init(idDir);
        String fp = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        String token = PeerTls.readSecret(idDir.resolve("token"));

        AtomicInteger serverGen = new AtomicInteger(1);
        PeerServer server1 = new PeerServer(
                "127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> req -> SyncProtocol.ok(req.path("id").asInt()).put("gen", serverGen.get()));
        int port = server1.port();

        PeerServer server2 = null;
        try (PeerConnection conn = new PeerConnection("tls://127.0.0.1:" + port, fp, token)
                .withTimeouts(2_000, 3_000)
                .withConnectRetries(2, 100L)) {
            JsonNode r1 = conn.request(SyncProtocol.request(1, "status"));
            assertTrue(r1.path("ok").asBoolean());
            assertEquals(1, r1.path("gen").asInt());
            assertTrue(conn.isConnected());

            // Shut down the remote peer server completely.
            server1.close();
            assertTrue(server1.isClosed());

            // Calling while server is down must fail and clean up dead socket state.
            IOException downError = assertThrows(IOException.class, () -> conn.request(SyncProtocol.request(2, "status")));
            assertTrue(downError.getMessage().contains("Peer unreachable"),
                    "Expected unreachable diagnostic when listener is down, got: " + downError.getMessage());
            assertFalse(conn.isConnected(), "Dead socket must be cleared after failure");

            // Restart peer server on the same port.
            serverGen.set(2);
            server2 = new PeerServer(
                    "127.0.0.1", port,
                    PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                    token,
                    () -> req -> SyncProtocol.ok(req.path("id").asInt()).put("gen", serverGen.get()));

            // Reusing the SAME PeerConnection instance automatically reconnects and succeeds.
            JsonNode r2 = conn.request(SyncProtocol.request(3, "status"));
            assertTrue(r2.path("ok").asBoolean());
            assertEquals(2, r2.path("gen").asInt());
            assertTrue(conn.isConnected());

            // Now restart server WHILE conn still believes its socket is open (stale socket recovery).
            server2.close();
            serverGen.set(3);
            server2 = new PeerServer(
                    "127.0.0.1", port,
                    PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                    token,
                    () -> req -> SyncProtocol.ok(req.path("id").asInt()).put("gen", serverGen.get()));

            // First request on the stale socket transparently detects disconnect, reconnects, and succeeds!
            JsonNode r3 = conn.request(SyncProtocol.request(4, "status"));
            assertTrue(r3.path("ok").asBoolean());
            assertEquals(3, r3.path("gen").asInt());
        } finally {
            server1.close();
            if (server2 != null) server2.close();
        }
    }

    @Test
    void peerConnectionNeverRetriesAuthRejectionOrFingerprintMismatch() throws Exception {
        Path idDir = temp.resolve("id-auth");
        PeerTls.init(idDir);
        String fp = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String wrongToken = "0".repeat(64);
        String wrongFp = "f".repeat(64);

        try (PeerServer server = new PeerServer(
                "127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> req -> SyncProtocol.ok(req.path("id").asInt()))) {
            long t0 = System.nanoTime();
            try (PeerConnection badAuth = new PeerConnection("tls://127.0.0.1:" + server.port(), fp, wrongToken)
                    .withTimeouts(2_000, 2_000)
                    .withConnectRetries(5, 500L)) {
                IOException authErr = assertThrows(IOException.class, () -> badAuth.request(SyncProtocol.request(1, "status")));
                assertTrue(authErr.getMessage().contains("Peer authentication rejected"),
                        "Expected auth rejection diagnostic, got: " + authErr.getMessage());
            }
            long authMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertTrue(authMs < 1_500L, "Auth rejection must fail fast without retrying backoff (took " + authMs + "ms)");

            long t1 = System.nanoTime();
            try (PeerConnection badPin = new PeerConnection("tls://127.0.0.1:" + server.port(), wrongFp, token)
                    .withTimeouts(2_000, 2_000)
                    .withConnectRetries(5, 500L)) {
                IOException pinErr = assertThrows(IOException.class, () -> badPin.request(SyncProtocol.request(1, "status")));
                assertTrue(pinErr.getMessage().contains("Peer TLS verification failed"),
                        "Expected TLS verification diagnostic, got: " + pinErr.getMessage());
            }
            long pinMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);
            assertTrue(pinMs < 1_500L, "TLS pin mismatch must fail fast without retrying backoff (took " + pinMs + "ms)");
        }
    }

    @Test
    void peerServerSurvivesAbortedClientAndInvokesOnClosedCallback() throws Exception {
        Path idDir = temp.resolve("id-srv");
        PeerTls.init(idDir);
        String fp = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        String token = PeerTls.readSecret(idDir.resolve("token"));

        CountDownLatch closedLatch = new CountDownLatch(1);
        PeerServer server = new PeerServer(
                "127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> req -> SyncProtocol.ok(req.path("id").asInt()),
                null,
                closedLatch::countDown);
        try {
            // Connect a plain TCP client and immediately drop it mid-handshake.
            try (Socket raw = new Socket()) {
                raw.connect(new InetSocketAddress("127.0.0.1", server.port()), 2_000);
            }
            assertFalse(server.isClosed());

            // Real authenticated peer must still connect cleanly.
            try (PeerConnection conn = new PeerConnection("tls://127.0.0.1:" + server.port(), fp, token)) {
                assertTrue(conn.request(SyncProtocol.request(1, "status")).path("ok").asBoolean());
            }

            server.close();
            assertTrue(server.isClosed());
            assertTrue(closedLatch.await(2, TimeUnit.SECONDS), "onClosed callback must run when PeerServer closes");
        } finally {
            server.close();
        }
    }

    @Test
    void peerReconnectorAutomaticallyReconnectsWhenRemoteServerShutsDownAndRestarts() throws Exception {
        Path homeA = temp.resolve("home-a");
        Path homeB = temp.resolve("home-b");
        Path workA = temp.resolve("work-a");
        Path workB = temp.resolve("work-b");
        Files.createDirectories(workA);
        Files.createDirectories(workB);

        var coordA = new CoordinationStateManager(workA, "agent-a", SyncProtocol.mapper());
        var coordB = new CoordinationStateManager(workB, "agent-b", SyncProtocol.mapper());
        var serviceA = new PeerService(homeA, workA, coordA);
        var serviceB = new PeerService(homeB, workB, coordB);

        serviceA.execute(args("init").put("confirmed", true));
        serviceB.execute(args("init").put("confirmed", true));

        // Start listener B on an ephemeral port, then pair A -> B.
        ObjectNode listenB = serviceB.execute(args("listen")
                .put("confirmed", true)
                .put("bind", "127.0.0.1")
                .put("port", 0)
                .put("broadcast", true));
        int portB = listenB.path("port").asInt();

        try {
            ObjectNode addOnA = serviceA.execute(args("add")
                    .put("confirmed", true)
                    .put("peer", "peer-b")
                    .put("address", "tls://127.0.0.1:" + portB));
            assertTrue(addOnA.path("ok").asBoolean());

            // Start a fast-interval PeerReconnector on homeA watching peer-b.
            AtomicInteger regCalls = new AtomicInteger(0);
            try (PeerReconnector reconnector = new PeerReconnector(
                    homeA,
                    () -> true,
                    () -> {
                        regCalls.incrementAndGet();
                        return null; // status-only heartbeat + reconnect check
                    },
                    false,
                    PeerDiscovery.DEFAULT_UDP_PORT,
                    100L,  // tick
                    150L,  // initial retry
                    400L,  // max retry
                    200L,  // heartbeat
                    5_000L,
                    1_000,
                    1_500)) {

                awaitCondition(() -> reconnector.isPeerConnected("peer-b"), 4_000L,
                        "Reconnector should connect to peer-b initially");
                int initialRegCalls = regCalls.get();
                assertTrue(initialRegCalls >= 1);

                // Shut down peer-b's server!
                serviceB.execute(args("stop").put("confirmed", true));

                awaitCondition(() -> !reconnector.isPeerConnected("peer-b"), 4_000L,
                        "Reconnector should detect peer-b shutdown on heartbeat");

                // Restart peer-b's server on the same port!
                ObjectNode restartB = serviceB.execute(args("listen")
                        .put("confirmed", true)
                        .put("bind", "127.0.0.1")
                        .put("port", portB)
                        .put("broadcast", false));
                assertTrue(restartB.path("ok").asBoolean());

                awaitCondition(() -> reconnector.isPeerConnected("peer-b") && reconnector.reconnectCount("peer-b") >= 1,
                        5_000L,
                        "Reconnector must automatically reconnect to peer-b after restart");
                assertTrue(regCalls.get() > initialRegCalls,
                        "Reconnector must re-send bilateral registration upon reconnecting");

                ObjectNode snap = reconnector.snapshot();
                assertEquals(1, snap.path("connectedCount").asInt());
                assertEquals(0, snap.path("reconnectingCount").asInt());
            }
        } finally {
            try { serviceA.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
            try { serviceB.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
        }
    }

    @Test
    void listenerConfigPersistsAutoStartAndExplicitStopDisablesItAndReconnectActionWorks() throws Exception {
        Path homeA = temp.resolve("cfg-a");
        Path homeB = temp.resolve("cfg-b");
        Path workA = temp.resolve("cfg-work-a");
        Path workB = temp.resolve("cfg-work-b");
        Files.createDirectories(workA);
        Files.createDirectories(workB);

        var serviceA = new PeerService(homeA, workA, new CoordinationStateManager(workA, "a", SyncProtocol.mapper()));
        var serviceB = new PeerService(homeB, workB, new CoordinationStateManager(workB, "b", SyncProtocol.mapper()));
        serviceA.execute(args("init").put("confirmed", true));
        serviceB.execute(args("init").put("confirmed", true));

        ObjectNode listenA = serviceA.execute(args("listen")
                .put("confirmed", true)
                .put("bind", "127.0.0.1")
                .put("port", 0)
                .put("allowModels", true)
                .put("broadcast", false));
        ObjectNode listenB = serviceB.execute(args("listen")
                .put("confirmed", true)
                .put("bind", "127.0.0.1")
                .put("port", 0)
                .put("broadcast", true));
        try {
            assertTrue(listenA.path("autoStart").asBoolean());
            Optional<ObjectNode> savedA = PeerService.readSavedListenerConfig(homeA);
            assertTrue(savedA.isPresent(), "listen must persist listener-config.json");
            assertTrue(savedA.get().path("autoStart").asBoolean());
            assertTrue(savedA.get().path("allowModels").asBoolean());
            assertEquals("127.0.0.1", savedA.get().path("bind").asText());

            // Pair A -> B, then stop B and verify reconnect reports failure cleanly.
            serviceA.execute(args("add")
                    .put("confirmed", true)
                    .put("peer", "peer-b")
                    .put("address", "tls://127.0.0.1:" + listenB.path("port").asInt()));

            int portB = listenB.path("port").asInt();
            serviceB.execute(args("stop").put("confirmed", true));

            // Explicit stop on B must flip autoStart=false while keeping saved config fields.
            Optional<ObjectNode> stoppedCfgB = PeerService.readSavedListenerConfig(homeB);
            assertTrue(stoppedCfgB.isPresent());
            assertFalse(stoppedCfgB.get().path("autoStart").asBoolean(),
                    "Explicit peer stop must set autoStart=false");

            ObjectNode offlineReconnect = serviceA.execute(args("reconnect").put("peer", "peer-b").put("discover", false));
            assertTrue(offlineReconnect.path("ok").asBoolean());
            assertEquals(1, offlineReconnect.path("attempted").asInt());
            assertEquals(0, offlineReconnect.path("connected").asInt());
            assertEquals(1, offlineReconnect.path("failed").asInt());

            // Restart B on the same port and run peer reconnect from A.
            serviceB.execute(args("listen")
                    .put("confirmed", true)
                    .put("bind", "127.0.0.1")
                    .put("port", portB)
                    .put("broadcast", false));

            ObjectNode onlineReconnect = serviceA.execute(args("reconnect").put("peer", "peer-b").put("discover", false));
            assertTrue(onlineReconnect.path("ok").asBoolean());
            assertEquals(1, onlineReconnect.path("connected").asInt());
            assertEquals(0, onlineReconnect.path("failed").asInt());
            assertTrue(onlineReconnect.path("peers").get(0).path("reciprocalRegistered").asBoolean(),
                    "Reconnect must refresh bilateral registration on remote peer");

            ObjectNode localStatus = serviceA.execute(args("local_status"));
            assertTrue(localStatus.path("listening").asBoolean());
            assertTrue(localStatus.path("autoStart").asBoolean());
            assertTrue(localStatus.has("reconnect"));
        } finally {
            try { serviceA.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
            try { serviceB.execute(args("stop").put("confirmed", true)); } catch (Exception ignored) { }
        }
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMs, String message)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(50L);
        }
        assertTrue(condition.getAsBoolean(), message);
    }
}
