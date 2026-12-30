package ai.kompile.cli.main.sync;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies peer TLS identity initialization, peer listener startup/connection, sensitive harness
 * sync paths, and bootstrap HTTP serving work on platforms without Linux SecureDirectoryStream
 * (macOS, Windows) and without POSIX file permissions (Windows).
 */
class PeerCrossPlatformCompatibilityTest {

    @TempDir
    Path temp;

    @Test
    void peerTlsAndListenerWorkWithoutSecureHandlesOrPosixPermissions() throws Exception {
        boolean prevTls = PeerTls.simulateNonPosixForTests;
        boolean prevSecure = SyncPaths.disableSecureHandlesForTests;
        boolean prevPosix = SyncPaths.simulateNonPosixForTests;
        PeerTls.simulateNonPosixForTests = true;
        SyncPaths.disableSecureHandlesForTests = true;
        SyncPaths.simulateNonPosixForTests = true;
        try {
            Path identityDir = temp.resolve("home/peer/identity");
            PeerTls.init(identityDir);

            Path p12 = identityDir.resolve("identity.p12");
            Path password = identityDir.resolve("password");
            Path tokenFile = identityDir.resolve("token");
            assertTrue(Files.isRegularFile(p12));
            assertTrue(Files.isRegularFile(password));
            assertTrue(Files.isRegularFile(tokenFile));

            String fingerprint = PeerTls.fingerprint(p12, password);
            String token = PeerTls.readSecret(tokenFile);
            assertEquals(64, fingerprint.length());
            assertEquals(64, token.length());

            try (PeerServer server = new PeerServer("127.0.0.1", 0,
                    PeerTls.serverContext(p12, password), token,
                    () -> req -> SyncProtocol.ok(req.path("id").asInt()))) {
                try (PeerConnection conn = new PeerConnection(
                        "tls://127.0.0.1:" + server.port(), fingerprint, token)) {
                    ObjectNode ping = SyncProtocol.mapper().createObjectNode()
                            .put("id", 1)
                            .put("op", "ping");
                    com.fasterxml.jackson.databind.JsonNode resp = conn.request(ping);
                    assertTrue(resp.path("ok").asBoolean(false));
                }
            }
        } finally {
            PeerTls.simulateNonPosixForTests = prevTls;
            SyncPaths.disableSecureHandlesForTests = prevSecure;
            SyncPaths.simulateNonPosixForTests = prevPosix;
        }
    }

    @Test
    void sensitiveSyncPathsWorkWithoutSecureHandlesOrPosixWhileStillRejectingSymlinks() throws Exception {
        boolean prevSecure = SyncPaths.disableSecureHandlesForTests;
        boolean prevPosix = SyncPaths.simulateNonPosixForTests;
        SyncPaths.disableSecureHandlesForTests = true;
        SyncPaths.simulateNonPosixForTests = true;
        try {
            Path userHome = temp.resolve("user");
            Path scopeRoot = userHome.resolve(".kompile");
            Files.createDirectories(scopeRoot);
            SyncPaths paths = new SyncPaths(scopeRoot, SyncScope.GLOBAL, userHome);

            SyncEntry cred = new SyncEntry(
                    SyncCatalog.HARNESS_CREDENTIALS,
                    "codex/auth.json",
                    "sha",
                    4L,
                    SyncEntry.Kind.FILE,
                    "codex/auth.json");
            byte[] payload = "{\"token\":\"abc\"}".getBytes(StandardCharsets.UTF_8);
            paths.write(cred, payload);
            assertArrayEquals(payload, paths.read(cred));

            // Still rejects symlinks even on the non-SecureDirectoryStream fallback path.
            Path outside = temp.resolve("outside.json");
            Files.writeString(outside, "secret", StandardCharsets.UTF_8);
            Path credFile = userHome.resolve(".codex/auth.json");
            Files.delete(credFile);
            Files.createSymbolicLink(credFile, outside);
            assertThrows(IOException.class, () -> paths.read(cred));
            assertThrows(IOException.class, () -> paths.write(cred, payload));

            Files.delete(credFile);
            paths.write(cred, payload);
            paths.delete(cred);
            assertFalse(Files.exists(credFile));
        } finally {
            SyncPaths.disableSecureHandlesForTests = prevSecure;
            SyncPaths.simulateNonPosixForTests = prevPosix;
        }
    }

    @Test
    void peerTlsAndSensitiveSyncWorkBeneathExecuteOnlyAncestorDirectory() throws Exception {
        // Reproduces Android untrusted_app / iOS App Sandbox / 0711 /data/user/0 where
        // opendir() on an ancestor fails with AccessDeniedException while lstat() and direct
        // access to the app-owned leaf directory succeed.
        if (!PeerTls.supportsPosix(temp)) {
            return;
        }
        Path traverseOnlyAncestor = temp.resolve("sandbox-ancestor");
        Path userHome = traverseOnlyAncestor.resolve("app-user");
        Path scopeRoot = userHome.resolve(".kompile");
        Path identityDir = scopeRoot.resolve("peer/identity");
        Files.createDirectories(scopeRoot);
        PeerTls.init(identityDir);

        var executeOnly = java.nio.file.attribute.PosixFilePermissions.fromString("--x--x--x");
        var restored = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------");
        Files.setPosixFilePermissions(traverseOnlyAncestor, executeOnly);
        try {
            Path p12 = identityDir.resolve("identity.p12");
            Path password = identityDir.resolve("password");
            Path tokenFile = identityDir.resolve("token");

            // PeerTls.readSecret / fingerprint / serverContext must succeed via direct parent anchor.
            String token = PeerTls.readSecret(tokenFile);
            assertEquals(64, token.length());
            assertEquals(64, PeerTls.fingerprint(p12, password).length());
            assertNotNull(PeerTls.serverContext(p12, password));

            // Sensitive SyncPaths write / read / delete must succeed beneath execute-only ancestor.
            SyncPaths paths = new SyncPaths(scopeRoot, SyncScope.GLOBAL, userHome);
            SyncEntry cred = new SyncEntry(
                    SyncCatalog.HARNESS_CREDENTIALS,
                    "codex/auth.json",
                    "sha",
                    15L,
                    SyncEntry.Kind.FILE,
                    "codex/auth.json");
            byte[] payload = "{\"token\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            paths.write(cred, payload);
            assertArrayEquals(payload, paths.read(cred));

            // Symlinks must still be rejected even when root-walk fell back to direct parent anchor.
            Path outside = userHome.resolve("outside.json");
            Files.writeString(outside, "secret", StandardCharsets.UTF_8);
            Path credFile = userHome.resolve(".codex/auth.json");
            Files.delete(credFile);
            Files.createSymbolicLink(credFile, outside);
            assertThrows(IOException.class, () -> paths.read(cred));
            assertThrows(IOException.class, () -> paths.write(cred, payload));

            Files.delete(credFile);
            paths.write(cred, payload);
            paths.delete(cred);
            assertFalse(Files.exists(credFile));
        } finally {
            Files.setPosixFilePermissions(traverseOnlyAncestor, restored);
        }
    }

    @Test
    void bootstrapHttpServerServesInstallPs1AlongsideInstallSh() throws Exception {
        Path work = temp.resolve("bootstrap");
        Files.createDirectories(work);
        Path installSh = work.resolve("install.sh");
        Path installPs1 = work.resolve("install.ps1");
        Path archive = work.resolve("kompile-dist-0.2.0-cli-harness-any.zip");
        Files.writeString(installSh, "#!/usr/bin/env bash\necho ok\n", StandardCharsets.UTF_8);
        Files.writeString(installPs1, "Write-Host 'ok'\n", StandardCharsets.UTF_8);
        Files.write(archive, new byte[]{0x50, 0x4b, 0x05, 0x06});

        try (PeerBootstrapHttpServer server = PeerBootstrapHttpServer.start(
                "127.0.0.1", 0, archive, installSh, null, "127.0.0.1", work)) {
            assertTrue(server.windowsInstallScript().isPresent());
            assertTrue(server.windowsBootstrapCommand().isPresent());
            assertTrue(server.windowsBootstrapCommand().get().contains("/install.ps1"));

            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> ps1Resp = client.send(
                    HttpRequest.newBuilder(URI.create(server.baseUrl() + "/install.ps1")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ps1Resp.statusCode());
            assertTrue(ps1Resp.body().contains("Write-Host 'ok'"));
        }
    }
}
