/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.install;

import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.tools.SourcesTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.extensions.process.ProcessExtensionStore;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sources.HarnessSourceService;
import ai.kompile.cli.main.sync.RemoteInstallProbe;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
@ResourceLock("java.lang.System.properties")
class ArtifactSourceCatalogTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    @Test
    void publishCatalogAndInstallFromBlobStoreWithSha256Verification() throws Exception {
        Path kompileHome = Files.createDirectories(temp.resolve("home"));
        Path installRoot = Files.createDirectories(temp.resolve("install"));
        Path bucketDir = Files.createDirectories(temp.resolve("bucket"));

        BlobStoreConfig.StoreEntry entry = new BlobStoreConfig.StoreEntry();
        entry.provider = BlobStoreConfig.PROVIDER_FILESYSTEM;
        entry.localPath = bucketDir.toString();
        entry.readOnly = false;
        BlobStoreConfig cfg = new BlobStoreConfig();
        cfg.stores.put("team-bucket", entry);
        cfg.save(BlobStoreConfig.configFile(kompileHome));

        HarnessSourceService srcSvc = new HarnessSourceService(kompileHome, temp);
        ObjectNode added = srcSvc.addSource(
                "team-s3", HarnessSourceConfig.TYPE_BLOB_STORE, "team-bucket",
                HarnessSourceConfig.MODE_READ_WRITE, List.of("extensions"), 100, "", false, List.of(), "Team release bucket");
        assertTrue(added.path("ok").asBoolean());

        Path runtimeJar = temp.resolve("kompile-local-runtime-0.2.0.jar");
        writeMinimalJar(runtimeJar, "kompile-local-runtime/marker.txt", "local-runtime-v0.2.0");

        Path backendJar = temp.resolve("nd4j-native-linux-x86_64.jar");
        writeMinimalJar(backendJar, "nd4j/marker.txt", "nd4j-cpu-backend");

        Path extZip = temp.resolve("hello-ext-1.2.0.zip");
        writeExtensionZip(extZip, "hello-ext", "1.2.0");

        RemoteInstallProbe localProbe = RemoteInstallProbe.probeLocal(installRoot);
        String platform = localProbe.platform();

        // Publish all three artifacts via ArtifactSourceCatalog
        ObjectNode pubRt = ArtifactSourceCatalog.publishToSource(
                kompileHome, "team-s3", runtimeJar, "local-runtime", "0.2.0", "local-runtime", platform, "cpu", false);
        assertTrue(pubRt.path("ok").asBoolean());
        assertFalse(pubRt.path("sha256").asText("").isBlank());

        ObjectNode pubBe = ArtifactSourceCatalog.publishToSource(
                kompileHome, "team-s3", backendJar, "backend-libs", "0.2.0", "nd4j-native", platform, "cpu", false);
        assertTrue(pubBe.path("ok").asBoolean());

        ObjectNode pubExt = ArtifactSourceCatalog.publishToSource(
                kompileHome, "team-s3", extZip, "extension", "1.2.0", "hello-ext", "any", "any", false);
        assertTrue(pubExt.path("ok").asBoolean());

        // List catalog
        ObjectNode catalog = ArtifactSourceCatalog.listCatalog(kompileHome, installRoot, "team-s3", "all");
        assertTrue(catalog.path("ok").asBoolean());
        assertEquals(3, catalog.path("count").asInt());
        assertTrue(ArtifactSourceCatalog.formatCatalogText(catalog).contains("hello-ext"));

        // Install local-runtime
        ObjectNode rtRes = ArtifactSourceCatalog.installFromSource(
                kompileHome, installRoot, "team-s3", "", "local-runtime", "cpu", true, false);
        assertTrue(rtRes.path("ok").asBoolean());
        assertTrue(rtRes.path("sha256Verified").asBoolean());
        assertTrue(Files.isRegularFile(installRoot.resolve("lib/kompile-local-runtime.jar")));

        // Install backend-libs
        ObjectNode beRes = ArtifactSourceCatalog.installFromSource(
                kompileHome, installRoot, "team-s3", "", "backend-libs", "cpu", true, false);
        assertTrue(beRes.path("ok").asBoolean());
        assertTrue(beRes.path("sha256Verified").asBoolean());
        assertTrue(Files.isRegularFile(installRoot.resolve("lib/backends/cpu/nd4j-native-linux-x86_64.jar")));

        // Install extension
        ObjectNode extRes = ArtifactSourceCatalog.installFromSource(
                kompileHome, installRoot, "team-s3", "hello-ext", "extension", "auto", false, false);
        assertTrue(extRes.path("ok").asBoolean());
        assertTrue(extRes.path("sha256Verified").asBoolean());
        assertEquals("hello-ext", extRes.path("extensionId").asText());
        assertEquals("1.2.0", extRes.path("extensionVersion").asText());
        ProcessExtensionStore extStore = new ProcessExtensionStore(kompileHome.resolve("extensions"), OM);
        assertTrue(extStore.find("hello-ext").isPresent());

        // Corrupt the stored local-runtime blob and verify SHA-256 rejection
        Path storedRuntime = bucketDir.resolve(pubRt.path("key").asText());
        assertTrue(Files.isRegularFile(storedRuntime), "Expected stored runtime at " + storedRuntime);
        Files.writeString(storedRuntime, "tampered-bytes", StandardCharsets.UTF_8);

        IOException tamperEx = assertThrows(IOException.class, () ->
                ArtifactSourceCatalog.installFromSource(
                        kompileHome, installRoot, "team-s3", "", "local-runtime", "cpu", true, false));
        assertTrue(tamperEx.getMessage().contains("SHA-256 verification failed"), tamperEx.getMessage());
    }

    @Test
    void discoversAndInstallsFromGitHubReleasesSourceViaMockApi() throws Exception {
        Path kompileHome = Files.createDirectories(temp.resolve("gh-home"));
        Path installRoot = Files.createDirectories(temp.resolve("gh-install"));
        RemoteInstallProbe localProbe = RemoteInstallProbe.probeLocal(installRoot);
        String platform = localProbe.platform();

        byte[] runtimeJarBytes = buildMinimalJarBytes("kompile-local-runtime/gh.txt", "gh-runtime-0.3.0");
        String runtimeSha = sha256Hex(runtimeJarBytes);
        String runtimeAsset = "kompile-dist-0.3.0-local-runtime-" + platform + "-cpu.jar";

        byte[] extZipBytes = buildExtensionZipBytes("gh-plugin", "2.0.0");
        String extSha = sha256Hex(extZipBytes);
        String extAsset = "kompile-extension-gh-plugin-2.0.0.zip";

        AtomicReference<String> seenAuthorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;
        server.createContext("/repos/GetKompile/test-plugins/releases", exchange -> {
            seenAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String json = """
                    [
                      {
                        "tag_name": "v0.3.0",
                        "draft": false,
                        "prerelease": false,
                        "assets": [
                          {
                            "name": "%s",
                            "size": %d,
                            "browser_download_url": "%s/download/%s"
                          },
                          {
                            "name": "%s.sha256",
                            "size": %d,
                            "browser_download_url": "%s/download/%s.sha256"
                          },
                          {
                            "name": "%s",
                            "size": %d,
                            "browser_download_url": "%s/download/%s"
                          },
                          {
                            "name": "%s.sha256",
                            "size": %d,
                            "browser_download_url": "%s/download/%s.sha256"
                          }
                        ]
                      }
                    ]
                    """.formatted(
                    runtimeAsset, runtimeJarBytes.length, baseUrl, runtimeAsset,
                    runtimeAsset, runtimeSha.length(), baseUrl, runtimeAsset,
                    extAsset, extZipBytes.length, baseUrl, extAsset,
                    extAsset, extSha.length(), baseUrl, extAsset);
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/download/", exchange -> {
            String p = exchange.getRequestURI().getPath();
            byte[] body;
            if (p.endsWith("/" + runtimeAsset)) {
                body = runtimeJarBytes;
            } else if (p.endsWith("/" + runtimeAsset + ".sha256")) {
                body = (runtimeSha + "  " + runtimeAsset + "\n").getBytes(StandardCharsets.UTF_8);
            } else if (p.endsWith("/" + extAsset)) {
                body = extZipBytes;
            } else if (p.endsWith("/" + extAsset + ".sha256")) {
                body = (extSha + "  " + extAsset + "\n").getBytes(StandardCharsets.UTF_8);
            } else {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();

        String prevApiBase = System.getProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP);
        System.setProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP, baseUrl);
        try {
            // The stored `github` integration token (temporary user home) authenticates the Releases API.
            CredentialStore.create().putApiKey("github", "ci", "ghp_test_catalog_token", true);
            HarnessSourceService srcSvc = new HarnessSourceService(kompileHome, temp);
            ObjectNode added = srcSvc.addSource(
                    "gh-releases", HarnessSourceConfig.TYPE_GITHUB_RELEASES, "GetKompile/test-plugins",
                    HarnessSourceConfig.MODE_READ_ONLY, List.of("extensions"), 100, "", false, List.of(), "GitHub test releases");
            assertTrue(added.path("ok").asBoolean());

            ObjectNode health = srcSvc.test("gh-releases");
            assertTrue(health.path("ok").asBoolean(), health.toPrettyString());

            ObjectNode catalog = ArtifactSourceCatalog.listCatalog(kompileHome, installRoot, "gh-releases", "all");
            assertTrue(catalog.path("ok").asBoolean());
            assertEquals(2, catalog.path("count").asInt());
            assertEquals("Bearer ghp_test_catalog_token", seenAuthorization.get());

            // Dry-run preview first
            ObjectNode preview = ArtifactSourceCatalog.installFromSource(
                    kompileHome, installRoot, "gh-releases", "gh-plugin", "extension", "auto", false, true);
            assertTrue(preview.path("ok").asBoolean());
            assertTrue(preview.path("dryRun").asBoolean());
            assertFalse(Files.exists(kompileHome.resolve("extensions/installed.json")));

            // Apply install of both runtime and extension
            ObjectNode rtInstalled = ArtifactSourceCatalog.installFromSource(
                    kompileHome, installRoot, "gh-releases", "", "local-runtime", "cpu", true, false);
            assertTrue(rtInstalled.path("ok").asBoolean());
            assertTrue(rtInstalled.path("sha256Verified").asBoolean());
            assertTrue(Files.isRegularFile(installRoot.resolve("lib/kompile-local-runtime.jar")));

            ObjectNode extInstalled = ArtifactSourceCatalog.installFromSource(
                    kompileHome, installRoot, "gh-releases", "gh-plugin", "extension", "auto", false, false);
            assertTrue(extInstalled.path("ok").asBoolean());
            assertTrue(extInstalled.path("sha256Verified").asBoolean());
            assertEquals("gh-plugin", extInstalled.path("extensionId").asText());
            assertTrue(new ProcessExtensionStore(kompileHome.resolve("extensions"), OM).find("gh-plugin").isPresent());
        } finally {
            server.stop(0);
            if (prevApiBase == null) {
                System.clearProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP);
            } else {
                System.setProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP, prevApiBase);
            }
        }
    }

    @Test
    void sourcesToolParsesAndExecutesCatalogInstallAndPublishCommands() throws Exception {
        Path kompileHome = Files.createDirectories(temp.resolve("tool-home"));
        Path localRepo = Files.createDirectories(temp.resolve("local-repo"));

        HarnessSourceService srcSvc = new HarnessSourceService(kompileHome, temp);
        srcSvc.addSource("local-reg", HarnessSourceConfig.TYPE_LOCAL_DIR, localRepo.toString(),
                HarnessSourceConfig.MODE_READ_WRITE, List.of("extensions"), 100, "", false, List.of(), "Local registry");

        Path extZip = temp.resolve("cli-tool-ext.zip");
        writeExtensionZip(extZip, "cli-tool-ext", "0.1.0");

        SourcesTool.Command pubDry = SourcesTool.parseCommand(
                "publish local-reg " + extZip + " --kind extension --version 0.1.0 --name cli-tool-ext");
        assertTrue(pubDry.runs());
        assertFalse(pubDry.changes());
        assertTrue(pubDry.dryRunNotice());

        SourcesTool.Command pubApply = SourcesTool.parseCommand(
                "publish local-reg " + extZip + " --kind extension --version 0.1.0 --name cli-tool-ext --yes --json");
        assertTrue(pubApply.runs());
        assertTrue(pubApply.changes());

        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        ToolContext ctx = new ToolContext("test-sources-tool", null, perms, temp, null);
        SourcesTool tool = new SourcesTool();

        ToolResult pubRes = tool.executeWithHome(pubApply.params(), ctx, kompileHome);
        assertFalse(pubRes.isError(), pubRes.getOutput());

        SourcesTool.Command catCmd = SourcesTool.parseCommand("catalog local-reg --kind extension --json");
        ToolResult catRes = tool.executeWithHome(catCmd.params(), ctx, kompileHome);
        assertFalse(catRes.isError(), catRes.getOutput());
        JsonNode catJson = OM.readTree(catRes.getOutput());
        assertEquals(1, catJson.path("count").asInt());

        SourcesTool.Command instCmd = SourcesTool.parseCommand("install local-reg cli-tool-ext --kind extension --yes --json");
        ToolResult instRes = tool.executeWithHome(instCmd.params(), ctx, kompileHome);
        assertFalse(instRes.isError(), instRes.getOutput());
        assertTrue(new ProcessExtensionStore(kompileHome.resolve("extensions"), OM).find("cli-tool-ext").isPresent());
    }

    @Test
    void blocksExplicitWrongPlatformInstallAndMislabeledNativeRuntimeJar() throws Exception {
        Path kompileHome = Files.createDirectories(temp.resolve("guard-home"));
        Path installRoot = Files.createDirectories(temp.resolve("guard-install"));
        Path localRepo = Files.createDirectories(temp.resolve("guard-repo"));

        HarnessSourceService srcSvc = new HarnessSourceService(kompileHome, temp);
        srcSvc.addSource("guard-reg", HarnessSourceConfig.TYPE_LOCAL_DIR, localRepo.toString(),
                HarnessSourceConfig.MODE_READ_WRITE, List.of("extensions"), 100, "", false, List.of(), "Guard registry");

        String localPlatform = RemoteInstallProbe.probeLocal(installRoot).platform();
        String otherPlatform = localPlatform.startsWith("macosx-") ? "linux-arm64" : "macosx-arm64";

        // 1. Publish an artifact explicitly labeled for another OS/arch
        Path otherRtJar = temp.resolve("kompile-local-runtime-other.jar");
        writeMinimalJar(otherRtJar, "kompile-local-runtime/marker.txt", "other-platform");
        ObjectNode pubOther = ArtifactSourceCatalog.publishToSource(
                kompileHome, "guard-reg", otherRtJar, "local-runtime", "0.4.0", "other-rt", otherPlatform, "cpu", false);
        assertTrue(pubOther.path("ok").asBoolean());
        String otherId = pubOther.path("key").asText();

        // Dry-run preview must report ok=false / compatible=false
        ObjectNode previewMismatch = ArtifactSourceCatalog.installFromSource(
                kompileHome, installRoot, "guard-reg", otherId, "local-runtime", "cpu", true, true);
        assertFalse(previewMismatch.path("ok").asBoolean());
        assertFalse(previewMismatch.path("compatible").asBoolean(true));
        assertTrue(previewMismatch.path("message").asText().contains("Incompatible platform"), previewMismatch.toPrettyString());

        // Real install must refuse even when replace=true
        IOException platformEx = assertThrows(IOException.class, () ->
                ArtifactSourceCatalog.installFromSource(
                        kompileHome, installRoot, "guard-reg", otherId, "local-runtime", "cpu", true, false));
        assertTrue(platformEx.getMessage().contains("Incompatible platform"), platformEx.getMessage());

        // 2. Publish a mislabeled JAR claiming localPlatform but containing a foreign native shared library
        Path mislabeledJar = temp.resolve("kompile-local-runtime-mislabeled.jar");
        byte[] foreignBinary = localPlatform.startsWith("macosx-")
                ? NativeBinaryVerifierTest.elfHeader(183)
                : NativeBinaryVerifierTest.macho64LeHeader(0x0100000C);
        String foreignEntry = localPlatform.startsWith("macosx-")
                ? "native/linux-arm64/libnd4jcpu.so"
                : "native/macosx-arm64/libnd4jcpu.dylib";
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(mislabeledJar))) {
            jos.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            jos.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry(foreignEntry));
            jos.write(foreignBinary);
            jos.closeEntry();
        }
        ObjectNode pubMislabeled = ArtifactSourceCatalog.publishToSource(
                kompileHome, "guard-reg", mislabeledJar, "local-runtime", "0.4.1", "mislabeled-rt", localPlatform, "cpu", false);
        assertTrue(pubMislabeled.path("ok").asBoolean());

        IOException headerEx = assertThrows(IOException.class, () ->
                ArtifactSourceCatalog.installFromSource(
                        kompileHome, installRoot, "guard-reg", pubMislabeled.path("key").asText(), "local-runtime", "cpu", true, false));
        assertTrue(headerEx.getMessage().contains("none compatible with host platform"), headerEx.getMessage());
        assertFalse(Files.exists(installRoot.resolve("lib/kompile-local-runtime.jar")));
    }

    @Test
    void installLocalRuntimeOverlayExtractsBackendsAndRecordsDistMetadata() throws Exception {
        Path installRoot = Files.createDirectories(temp.resolve("overlay-install"));
        // Seed a thin cli-harness .dist-info.json with backendProfile=none
        Files.writeString(installRoot.resolve(".dist-info.json"), """
                {
                  "variant": "cli-harness",
                  "version": "0.1.0-SNAPSHOT",
                  "backendProfile": "none"
                }
                """, StandardCharsets.UTF_8);

        Path overlayZip = temp.resolve("kompile-dist-0.1.0-local-runtime-overlay.zip");
        byte[] rtJarBytes = buildMinimalJarBytes("kompile-local-runtime/ok.txt", "ok");
        byte[] backendJarBytes = buildMinimalJarBytes("nd4j/ok.txt", "cuda");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(overlayZip))) {
            zos.putNextEntry(new ZipEntry("kompile/lib/kompile-local-runtime.jar"));
            zos.write(rtJarBytes);
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("kompile/lib/backends/cuda-12.9/nd4j-cuda-12.9.jar"));
            zos.write(backendJarBytes);
            zos.closeEntry();
        }

        int staged = InstallLocalRuntime.installLocalArtifact(overlayZip, installRoot, "cuda-12.9");
        assertEquals(2, staged);
        assertTrue(Files.isRegularFile(installRoot.resolve("lib/kompile-local-runtime.jar")));
        assertTrue(Files.isRegularFile(installRoot.resolve("lib/backends/cuda-12.9/nd4j-cuda-12.9.jar")));
        assertTrue(Files.isRegularFile(installRoot.resolve(InstallLocalRuntime.LOCAL_RUNTIME_INFO_FILE)));

        JsonNode distInfo = OM.readTree(installRoot.resolve(".dist-info.json").toFile());
        assertEquals("cuda-12.9", distInfo.path("backendProfile").asText());

        RemoteInstallProbe probe = RemoteInstallProbe.probeLocal(installRoot);
        assertEquals("cuda-12.9", probe.installedBackend());
        assertEquals("cuda-12.9", probe.effectiveBackend());
    }

    @Test
    void releaseInstallLeavesTheBackendToTheInstallerUntilALaneIsRecorded() throws Exception {
        Path installRoot = Files.createDirectories(temp.resolve("release-backend"));
        Files.writeString(installRoot.resolve(".dist-info.json"), """
                {
                  "variant": "cli-harness",
                  "version": "0.1.0-SNAPSHOT",
                  "backendProfile": "none"
                }
                """, StandardCharsets.UTF_8);

        assertEquals("auto", InstallLocalRuntime.resolveReleaseBackend("auto", installRoot));
        assertEquals("auto", InstallLocalRuntime.resolveReleaseBackend(null, installRoot));
        assertEquals("cuda-13.1", InstallLocalRuntime.resolveReleaseBackend(" cuda-13.1 ", installRoot));

        InstallLocalRuntime.recordLocalRuntimeMetadata(installRoot, "cuda-13.1-compile", "local-runtime.zip", 1);
        assertEquals("cuda-13.1-compile", InstallLocalRuntime.resolveReleaseBackend("auto", installRoot));
    }

    private static void writeMinimalJar(Path dest, String entryName, String content) throws IOException {
        Files.write(dest, buildMinimalJarBytes(entryName, content));
    }

    private static byte[] buildMinimalJarBytes(String entryName, String content) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (JarOutputStream jos = new JarOutputStream(baos)) {
            jos.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            jos.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry(entryName));
            jos.write(content.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static void writeExtensionZip(Path dest, String id, String version) throws IOException {
        Files.write(dest, buildExtensionZipBytes(id, version));
    }

    private static byte[] buildExtensionZipBytes(String id, String version) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("extension.json"));
            String manifest = """
                    {"schemaVersion":1,"id":"%s","version":"%s","apiVersion":1,
                     "commands":{"%s":{"kind":"jar","path":"main.jar","args":[]}}}
                    """.formatted(id, version, id);
            zos.write(manifest.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("main.jar"));
            zos.write("trusted-extension-jar-bytes".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return baos.toByteArray();
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(bytes);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
