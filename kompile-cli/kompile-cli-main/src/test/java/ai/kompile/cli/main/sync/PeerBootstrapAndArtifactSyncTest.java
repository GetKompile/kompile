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

import ai.kompile.cli.main.chat.tools.PeerTool;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import picocli.CommandLine;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("java.lang.System.properties")
class PeerBootstrapAndArtifactSyncTest {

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
    void bootstrapHttpServerServesAllowlistedFilesWithHeadAndGetAndPairingHint() throws Exception {
        Path repo = temp.resolve("repo");
        Path installSh = repo.resolve("install.sh");
        write(installSh, "#!/usr/bin/env bash\necho ok\n");

        Path distDir = repo.resolve("dist");
        Path tarGz = distDir.resolve("kompile-dist-0.1.0-SNAPSHOT-cli-harness-any.tar.gz");
        Path zip = distDir.resolve("kompile-dist-0.1.0-SNAPSHOT-cli-harness-any.zip");
        byte[] tarBytes = "fake-tar-gz-payload-12345".getBytes(StandardCharsets.UTF_8);
        byte[] zipBytes = "fake-zip-payload-67890".getBytes(StandardCharsets.UTF_8);
        Files.createDirectories(distDir);
        Files.write(tarGz, tarBytes);
        Files.write(zip, zipBytes);
        String expectedTarSha = SyncInventoryScanner.sha256(tarGz);
        String expectedZipSha = SyncInventoryScanner.sha256(zip);
        // Deliberately omit .sha256 for tar.gz to verify on-the-fly checksum synthesis,
        // and write sidecar for zip to verify sidecar reading.
        write(distDir.resolve(zip.getFileName() + ".sha256"), expectedZipSha + "  " + zip.getFileName() + "\n");

        // Set up a home with a real peer identity to verify pairing instructions never leak the token.
        Path kompileHome = temp.resolve("home");
        Path peerIdDir = kompileHome.resolve("peer/identity");
        PeerTls.init(peerIdDir);
        String homePin = PeerTls.fingerprint(peerIdDir.resolve("identity.p12"), peerIdDir.resolve("password"));
        String homeToken = PeerTls.readSecret(peerIdDir.resolve("token"));

        try (PeerBootstrapHttpServer server = PeerBootstrapHttpServer.start(
                "127.0.0.1", 0, distDir, installSh, null, "10.0.0.5", repo)) {
            assertEquals(2, server.archives().size());
            assertEquals("kompile-dist-0.1.0-SNAPSHOT-cli-harness-any.tar.gz", server.primaryArchive().filename());

            String cmd = server.bootstrapCommand();
            assertTrue(cmd.contains("http://10.0.0.5:" + server.port() + "/install.sh"), cmd);
            assertTrue(cmd.contains("--variant cli-harness"), cmd);
            assertTrue(cmd.contains("--version 0.1.0-SNAPSHOT"), cmd);
            assertTrue(cmd.contains("--url http://10.0.0.5:" + server.port() + "/dist"), cmd);

            Optional<String> pairing = server.pairingInstructions(kompileHome, 7337);
            assertTrue(pairing.isPresent());
            assertTrue(pairing.get().contains("tls://10.0.0.5:7337"), pairing.get());
            assertTrue(pairing.get().contains(homePin), pairing.get());
            assertTrue(pairing.get().contains("--allow-artifacts"), pairing.get());
            assertFalse(pairing.get().contains(homeToken), "Pairing instructions must never print secret token");

            HttpClient client = HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.port();

            // HEAD must succeed with exact Content-Length (install.sh url_exists uses curl --head).
            HttpResponse<Void> headTar = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/dist/" + tarGz.getFileName()))
                            .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(200, headTar.statusCode());
            assertEquals(String.valueOf(tarBytes.length), headTar.headers().firstValue("Content-Length").orElse(""));

            // GET install.sh, archive, and synthesized .sha256.
            HttpResponse<String> getScript = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/install.sh")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, getScript.statusCode());
            assertTrue(getScript.body().contains("echo ok"));

            HttpResponse<byte[]> getTar = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/dist/" + tarGz.getFileName())).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, getTar.statusCode());
            assertArrayEquals(tarBytes, getTar.body());

            HttpResponse<String> getTarSha = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/dist/" + tarGz.getFileName() + ".sha256")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, getTarSha.statusCode());
            assertTrue(getTarSha.body().startsWith(expectedTarSha + "  " + tarGz.getFileName()));

            // Path traversal, unlisted files, and non-GET/HEAD methods are rejected.
            HttpResponse<String> traversal = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/../peer/identity/token")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, traversal.statusCode());

            HttpResponse<String> missing = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/dist/other.zip")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, missing.statusCode());

            HttpResponse<String> post = client.send(
                    HttpRequest.newBuilder(URI.create(base + "/install.sh"))
                            .POST(HttpRequest.BodyPublishers.ofString("x")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(405, post.statusCode());
        }
    }

    @Test
    void tlsPeerArtifactSyncStreamsMultiChunkJarsAndEnforcesAllowArtifactsOptIn() throws Exception {
        Path senderHome = temp.resolve("sender-home");
        Path receiverHome = temp.resolve("receiver-home");
        Files.createDirectories(senderHome.resolve("bin"));
        Files.createDirectories(senderHome.resolve("lib"));
        Files.createDirectories(receiverHome.resolve("lib/.boot-inf-extracted"));
        write(receiverHome.resolve("lib/.boot-inf-extracted/stale.class"), "stale");

        // Create a launcher and a >2.3 MiB synthetic harness JAR to exercise multi-chunk TLS streaming.
        write(senderHome.resolve("bin/kompile"), "#!/usr/bin/env bash\necho harness\n");
        senderHome.resolve("bin/kompile").toFile().setExecutable(true);
        byte[] largeJar = new byte[(2 * 1024 * 1024) + 321_000];
        Arrays.fill(largeJar, (byte) 0x5A);
        for (int i = 0; i < largeJar.length; i += 4096) {
            largeJar[i] = (byte) (i & 0xFF);
        }
        Files.write(senderHome.resolve("lib/kompile-cli.jar"), largeJar);
        write(senderHome.resolve(".dist-info.json"),
                "{\"version\":\"0.1.0-SNAPSHOT\",\"variant\":\"cli-harness\",\"platform\":\"linux-x86_64\",\"backendProfile\":\"cpu\"}");

        CoordinationStateManager coord = new CoordinationStateManager(temp.resolve("proj"), "listener", SyncProtocol.mapper());

        // 1. Listener with allowArtifacts=false answers artifact_probe but rejects artifact writes.
        try (PeerServer readOnlyServer = startPeerServer(receiverHome, coord, false)) {
            PeerService sender = new PeerService(senderHome, temp, coord);
            pair(sender, "box-b", readOnlyServer);

            ObjectNode previewReq = args("sync").put("peer", "box-b").put("artifactsOnly", true);
            previewReq.putArray("artifacts").add("launcher").add("cli-harness");
            ObjectNode preview = sender.execute(previewReq);
            assertTrue(preview.path("ok").asBoolean(), preview.toPrettyString());
            assertTrue(preview.path("dryRun").asBoolean());
            assertFalse(preview.path("artifacts").path("remoteAllowArtifacts").asBoolean());
            assertEquals(2, preview.path("artifacts").path("items").size());

            ObjectNode applyReq = previewReq.deepCopy().put("dryRun", false).put("confirmed", true);
            IOException rejected = assertThrows(IOException.class, () -> sender.execute(applyReq));
            assertTrue(rejected.getMessage().contains("--allow-artifacts"), rejected.getMessage());
            assertFalse(Files.exists(receiverHome.resolve("lib/kompile-cli.jar")));
        }

        // 2. Listener with allowArtifacts=true accepts multi-chunk stream, verifies SHA-256, purges .boot-inf-extracted, writes .dist-info.json.
        try (PeerServer writableServer = startPeerServer(receiverHome, coord, true)) {
            PeerService sender = new PeerService(senderHome, temp, coord);
            // Re-pair to the new port.
            sender.execute(args("remove").put("peer", "box-b").put("confirmed", true));
            pair(sender, "box-b", writableServer);

            ObjectNode applyReq = args("sync").put("peer", "box-b")
                    .put("artifactsOnly", true).put("dryRun", false).put("confirmed", true);
            applyReq.putArray("artifacts").add("launcher").add("cli-harness");
            ObjectNode applied = sender.execute(applyReq);
            assertTrue(applied.path("ok").asBoolean(), applied.toPrettyString());
            assertTrue(applied.path("artifacts").path("remoteAllowArtifacts").asBoolean());
            assertEquals(3, applied.path("artifacts").path("deployed").size());

            assertTrue(Files.isExecutable(receiverHome.resolve("bin/kompile")));
            assertArrayEquals(largeJar, Files.readAllBytes(receiverHome.resolve("lib/kompile-cli.jar")));
            assertFalse(Files.exists(receiverHome.resolve("lib/.boot-inf-extracted")));
            JsonNode distInfo = SyncProtocol.mapper().readTree(receiverHome.resolve(".dist-info.json").toFile());
            assertEquals("cli-harness", distInfo.path("variant").asText());

            // 3. Direct protocol attack checks: disallowed path and bad SHA-256 fail closed with zero leftover staging files.
            try (PeerConnection conn = new PeerConnection("tls://127.0.0.1:" + writableServer.port(), pin, token)) {
                ObjectNode badDest = SyncProtocol.request(1, PeerArtifactHandler.OP_BEGIN)
                        .put("relativeDest", "config/auth.json")
                        .put("size", 10)
                        .put("sha256", "a".repeat(64));
                assertThrows(IOException.class, () -> conn.request(badDest));

                ObjectNode badShaBegin = SyncProtocol.request(2, PeerArtifactHandler.OP_BEGIN)
                        .put("relativeDest", "bin/kompile")
                        .put("size", 4)
                        .put("sha256", "0".repeat(64));
                JsonNode started = conn.request(badShaBegin);
                String tid = started.path("transferId").asText();
                conn.request(SyncProtocol.request(3, PeerArtifactHandler.OP_CHUNK)
                        .put("transferId", tid)
                        .put("offset", 0)
                        .put("dataBase64", java.util.Base64.getEncoder().encodeToString("test".getBytes(StandardCharsets.UTF_8))));
                assertThrows(IOException.class, () -> conn.request(SyncProtocol.request(4, PeerArtifactHandler.OP_COMMIT)
                        .put("transferId", tid)));
            }
            // No leftover .peer-*.tmp staging files in bin/
            try (var files = Files.list(receiverHome.resolve("bin"))) {
                assertTrue(files.noneMatch(p -> p.getFileName().toString().contains(".peer-")));
            }
        }
    }

    @Test
    void kompileSyncCommandDeploysArtifactsAndStateOverTlsPeerWithoutSsh() throws Exception {
        String prevUserHome = System.getProperty("user.home");
        String prevKompileHome = System.getProperty("kompile.home");
        String prevInstallDir = System.getProperty("kompile.install.dir");
        try {
            Path senderUserHome = temp.resolve("sync-sender-user");
            Path senderKompile = senderUserHome.resolve(".kompile");
            Path receiverKompile = temp.resolve("sync-receiver-kompile");
            Files.createDirectories(senderKompile.resolve("bin"));
            Files.createDirectories(senderKompile.resolve("lib"));
            Files.createDirectories(receiverKompile);

            write(senderKompile.resolve("bin/kompile"), "#!/usr/bin/env bash\necho cli\n");
            senderKompile.resolve("bin/kompile").toFile().setExecutable(true);
            write(senderKompile.resolve("lib/kompile-remote.jar"), "remote-cli-jar-bytes");
            write(senderKompile.resolve("skills/demo/SKILL.md"), "# Demo skill\n");

            System.setProperty("user.home", senderUserHome.toString());
            System.setProperty("kompile.home", senderKompile.toString());
            System.setProperty("kompile.install.dir", senderKompile.toString());

            CoordinationStateManager coord = new CoordinationStateManager(temp.resolve("proj2"), "listener", SyncProtocol.mapper());
            try (PeerServer server = startPeerServer(receiverKompile, coord, true)) {
                PeerService peerSvc = new PeerService(senderKompile, temp, coord);
                pair(peerSvc, "box-c", server);

                int exit = new CommandLine(new SyncCommand()).execute(
                        "box-c", "--artifacts", "launcher,remote-cli", "--only", "skills", "--yes");
                assertEquals(0, exit);
                assertTrue(Files.isExecutable(receiverKompile.resolve("bin/kompile")));
                assertEquals("remote-cli-jar-bytes", Files.readString(receiverKompile.resolve("lib/kompile-remote.jar")));
                assertEquals("# Demo skill\n", Files.readString(receiverKompile.resolve("skills/demo/SKILL.md")));
            }
        } finally {
            restoreProperty("user.home", prevUserHome);
            restoreProperty("kompile.home", prevKompileHome);
            restoreProperty("kompile.install.dir", prevInstallDir);
        }
    }

    @Test
    void peerBackendVisibilityAndBidirectionalPullPushOfNativeRuntimeBackendLibsAndPlugins() throws Exception {
        Path providerHome = temp.resolve("provider-gpu");
        Path clientHome = temp.resolve("client-gpu");
        Files.createDirectories(providerHome.resolve("lib/backends/cuda-12.9"));
        Files.createDirectories(providerHome.resolve("extensions/packages/hello-plugin/1.0.0"));
        Files.createDirectories(clientHome.resolve("lib/.boot-inf-extracted"));
        write(clientHome.resolve("lib/.boot-inf-extracted/old.class"), "stale");

        write(providerHome.resolve(".dist-info.json"),
                "{\"version\":\"0.1.0-SNAPSHOT\",\"variant\":\"full\",\"platform\":\""
                        + RemoteInstallProbe.currentPlatform() + "\",\"backendProfile\":\"cuda-12.9\"}");
        write(clientHome.resolve(".dist-info.json"),
                "{\"version\":\"0.1.0-SNAPSHOT\",\"variant\":\"cli-harness\",\"platform\":\""
                        + RemoteInstallProbe.currentPlatform() + "\",\"backendProfile\":\"cuda-12.9\"}");

        // Populate native runtime, backend-libs, and an executable plugin on providerHome.
        byte[] runtimeBytes = new byte[1_250_000];
        Arrays.fill(runtimeBytes, (byte) 0x3C);
        Files.write(providerHome.resolve("lib/kompile-local-runtime.jar"), runtimeBytes);
        write(providerHome.resolve("lib/backends/cuda-12.9/nd4j-cuda-12.9.jar"), "cuda-backend-lib");
        write(providerHome.resolve("extensions/installed.json"), "{\"hello-plugin\":\"1.0.0\"}\n");
        Path pluginScript = providerHome.resolve("extensions/packages/hello-plugin/1.0.0/run.sh");
        write(pluginScript, "#!/usr/bin/env bash\necho hello-plugin\n");
        pluginScript.toFile().setExecutable(true);

        CoordinationStateManager coord = new CoordinationStateManager(temp.resolve("proj-dist"), "listener", SyncProtocol.mapper());

        // 1. Pull from read-only peer (allowArtifacts=false) works for native-runtime, backend-libs, and plugins!
        try (PeerServer readOnlyProvider = startPeerServer(providerHome, coord, false)) {
            PeerService client = new PeerService(clientHome, temp, coord);
            pair(client, "gpu-box", readOnlyProvider);

            // Saved peer list exposes cached remotePlatform, remoteBackendProfile, remoteInstalledArtifacts, remoteInstalledPlugins.
            ObjectNode list = client.execute(args("list"));
            assertTrue(list.path("ok").asBoolean(), list.toPrettyString());
            assertEquals("cuda-12.9", list.path("localBackendProfile").asText());
            JsonNode gpuPeer = list.path("peers").get(0);
            assertEquals("cuda-12.9", gpuPeer.path("remoteBackendProfile").asText());
            assertEquals(RemoteInstallProbe.currentPlatform(), gpuPeer.path("remotePlatform").asText());
            assertTrue(gpuPeer.path("remoteInstalledPlugins").toString().contains("hello-plugin@1.0.0"));

            // peer artifacts inspects both local and remote backends, libraries, and plugins.
            ObjectNode artProbe = client.execute(args("artifacts").put("peer", "gpu-box"));
            assertTrue(artProbe.path("ok").asBoolean(), artProbe.toPrettyString());
            assertEquals("cuda-12.9", artProbe.path("remote").path("backendProfile").asText());
            assertTrue(artProbe.path("remote").path("installedFamilies").toString().contains("local-runtime"));
            assertTrue(artProbe.path("remote").path("installedFamilies").toString().contains("backend-libs"));
            assertTrue(artProbe.path("remote").path("installedFamilies").toString().contains("plugins"));
            assertTrue(artProbe.path("remote").path("installedPlugins").toString().contains("hello-plugin@1.0.0"));

            // Pull local-runtime + backend-libs + plugins over TLS (even though allowArtifacts=false on provider!).
            ObjectNode pullReq = args("sync")
                    .put("peer", "gpu-box")
                    .put("direction", "pull")
                    .put("artifactsOnly", true)
                    .put("dryRun", false)
                    .put("confirmed", true);
            pullReq.putArray("artifacts").add("local-runtime").add("backend-libs").add("plugins");
            ObjectNode pulled = client.execute(pullReq);
            assertTrue(pulled.path("ok").asBoolean(), pulled.toPrettyString());
            assertEquals("pull", pulled.path("artifacts").path("direction").asText());
            assertEquals(4, pulled.path("artifacts").path("items").size());

            assertArrayEquals(runtimeBytes, Files.readAllBytes(clientHome.resolve("lib/kompile-local-runtime.jar")));
            assertEquals("cuda-backend-lib", Files.readString(clientHome.resolve("lib/backends/cuda-12.9/nd4j-cuda-12.9.jar")));
            assertEquals("{\"hello-plugin\":\"1.0.0\"}\n", Files.readString(clientHome.resolve("extensions/installed.json")));
            assertTrue(Files.isExecutable(clientHome.resolve("extensions/packages/hello-plugin/1.0.0/run.sh")));
            assertFalse(Files.exists(clientHome.resolve("lib/.boot-inf-extracted")));

            // Security check: OP_FETCH_BEGIN rejects non-allowlisted paths and traversal.
            try (PeerConnection conn = new PeerConnection("tls://127.0.0.1:" + readOnlyProvider.port(), pin, token)) {
                assertThrows(IOException.class, () -> conn.request(
                        SyncProtocol.request(1, PeerArtifactHandler.OP_FETCH_BEGIN).put("relativeDest", "config/auth.json")));
                assertThrows(IOException.class, () -> conn.request(
                        SyncProtocol.request(2, PeerArtifactHandler.OP_FETCH_BEGIN).put("relativeDest", "extensions/../auth.json")));
            }
        }

        // 2. Push plugins + backend-libs + local-runtime from client -> a writable third host.
        Path targetHome = temp.resolve("target-gpu");
        Files.createDirectories(targetHome);
        write(targetHome.resolve(".dist-info.json"),
                "{\"version\":\"0.1.0-SNAPSHOT\",\"variant\":\"cli-harness\",\"platform\":\""
                        + RemoteInstallProbe.currentPlatform() + "\",\"backendProfile\":\"cuda-12.9\"}");
        try (PeerServer writableTarget = startPeerServer(targetHome, coord, true)) {
            PeerService client = new PeerService(clientHome, temp, coord);
            client.execute(args("remove").put("peer", "gpu-box").put("confirmed", true));
            pair(client, "target-box", writableTarget);

            ObjectNode pushReq = args("sync")
                    .put("peer", "target-box")
                    .put("direction", "push")
                    .put("artifactsOnly", true)
                    .put("dryRun", false)
                    .put("confirmed", true);
            pushReq.putArray("artifacts").add("local-runtime").add("backend-libs").add("plugins");
            ObjectNode pushed = client.execute(pushReq);
            assertTrue(pushed.path("ok").asBoolean(), pushed.toPrettyString());
            assertEquals("push", pushed.path("artifacts").path("direction").asText());

            assertArrayEquals(runtimeBytes, Files.readAllBytes(targetHome.resolve("lib/kompile-local-runtime.jar")));
            assertEquals("cuda-backend-lib", Files.readString(targetHome.resolve("lib/backends/cuda-12.9/nd4j-cuda-12.9.jar")));
            assertTrue(Files.isExecutable(targetHome.resolve("extensions/packages/hello-plugin/1.0.0/run.sh")));
        }

        // 3. Backend mismatch protection: CPU host refuses pulling cuda-12.9 local-runtime without override,
        //    but can still pull lane-agnostic plugins cleanly.
        Path cpuHome = temp.resolve("client-cpu");
        Files.createDirectories(cpuHome);
        write(cpuHome.resolve(".dist-info.json"),
                "{\"version\":\"0.1.0-SNAPSHOT\",\"variant\":\"cli-harness\",\"platform\":\""
                        + RemoteInstallProbe.currentPlatform() + "\",\"backendProfile\":\"cpu\"}");
        try (PeerServer gpuServer = startPeerServer(providerHome, coord, false)) {
            PeerService cpuClient = new PeerService(cpuHome, temp, coord);
            pair(cpuClient, "gpu-box", gpuServer);

            ObjectNode badPull = args("sync").put("peer", "gpu-box").put("direction", "pull")
                    .put("artifactsOnly", true).put("dryRun", true);
            badPull.putArray("artifacts").add("local-runtime");
            IOException mismatch = assertThrows(IOException.class, () -> cpuClient.execute(badPull));
            assertTrue(mismatch.getMessage().contains("Backend mismatch"), mismatch.getMessage());

            ObjectNode pluginPull = args("sync").put("peer", "gpu-box").put("direction", "pull")
                    .put("artifactsOnly", true).put("dryRun", false).put("confirmed", true);
            pluginPull.putArray("artifacts").add("plugins");
            ObjectNode okPlugins = cpuClient.execute(pluginPull);
            assertTrue(okPlugins.path("ok").asBoolean(), okPlugins.toPrettyString());
            assertTrue(Files.isExecutable(cpuHome.resolve("extensions/packages/hello-plugin/1.0.0/run.sh")));
        }
    }

    @Test
    void peerToolSchemaExposesArtifactControls() {
        var tool = new PeerTool(new CoordinationStateManager(temp.resolve("p"), "s", SyncProtocol.mapper()));
        JsonNode props = tool.parameterSchema().path("properties");
        assertTrue(props.has("allowArtifacts"));
        assertTrue(props.has("artifacts"));
        assertTrue(props.has("artifactsOnly"));
        assertTrue(props.has("backend"));
        assertTrue(props.has("fromRepo"));
    }

    private PeerServer startPeerServer(Path home, CoordinationStateManager coord, boolean allowArtifacts) throws Exception {
        SyncPaths mounts = new SyncPaths(home, SyncScope.GLOBAL, home.getParent());
        return new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(identity.resolve("identity.p12"), identity.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills", "memories", "roles"), coord, false, false, allowArtifacts));
    }

    private void pair(PeerService service, String name, PeerServer server) throws Exception {
        ObjectNode req = args("add")
                .put("peer", name)
                .put("address", "tls://127.0.0.1:" + server.port())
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
