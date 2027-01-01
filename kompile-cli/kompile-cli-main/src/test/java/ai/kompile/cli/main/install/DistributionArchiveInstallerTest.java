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

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.nd4j.common.io.ResumableDownloader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DistributionArchiveInstallerTest {

    @Test
    void overlayInstallResumesAfterMidStreamDisconnectOverHttpUsingDl4jDownloader(@TempDir Path tempDir)
            throws Exception {
        Path installRoot = tempDir.resolve("install");
        seedBaseCliHarnessInstall(installRoot);

        // Build a pipeline-serving overlay ZIP large enough to split mid-transfer.
        byte[] payloadBytes = new byte[128 * 1024];
        Arrays.fill(payloadBytes, (byte) 'K');
        String overlayDistInfo = """
                {
                  "version": "0.1.0-rc.3",
                  "variant": "pipeline-serving",
                  "platform": "linux-arm64",
                  "backendProfile": "cuda-13.1-compile",
                  "distributionClassifier": "pipeline-serving-linux-arm64-cuda-13.1-compile",
                  "components": {
                    "pipeline-serving": { "present": true, "file": "lib/kompile-pipeline-serving.jar" }
                  }
                }
                """;
        byte[] zipBytes = buildDistributionZip(
                "kompile-dist-0.1.0-rc.3-pipeline-serving-linux-arm64-cuda-13.1-compile",
                Map.of(
                        ".dist-info.json", overlayDistInfo.getBytes(StandardCharsets.UTF_8),
                        "lib/kompile-pipeline-serving.jar", payloadBytes,
                        "bin/kompile-pipeline-serving", "#!/bin/sh\necho ok\n".getBytes(StandardCharsets.UTF_8)
                ));
        String zipSha = sha256(zipBytes);
        String archiveName = "kompile-dist-0.1.0-rc.3-pipeline-serving-linux-arm64-cuda-13.1-compile.zip";
        String etag = "\"overlay-v1\"";

        AtomicInteger archiveRequests = new AtomicInteger();
        AtomicBoolean sawRangeResume = new AtomicBoolean();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/" + archiveName + ".sha256", exchange -> {
            byte[] body = (zipSha + "  " + archiveName + "\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("ETag", "\"sha-v1\"");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/" + archiveName, exchange -> {
            int attempt = archiveRequests.incrementAndGet();
            String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
            exchange.getResponseHeaders().add("ETag", etag);
            exchange.getResponseHeaders().add("Accept-Ranges", "bytes");
            if (attempt == 1) {
                // Simulate a mid-stream CDN disconnect after half the payload.
                int cut = zipBytes.length / 2;
                exchange.sendResponseHeaders(200, zipBytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(zipBytes, 0, cut);
                    os.flush();
                }
                exchange.close();
                return;
            }
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                sawRangeResume.set(true);
                int start = Integer.parseInt(rangeHeader.substring("bytes=".length()).replace("-", ""));
                int remaining = zipBytes.length - start;
                exchange.getResponseHeaders().add(
                        "Content-Range", "bytes " + start + "-" + (zipBytes.length - 1) + "/" + zipBytes.length);
                exchange.sendResponseHeaders(206, remaining);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(zipBytes, start, remaining);
                }
                return;
            }
            exchange.sendResponseHeaders(200, zipBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(zipBytes);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            ResumableDownloader.DownloadPolicy fastPolicy = ResumableDownloader.DownloadPolicy.builder()
                    .maxAttempts(4)
                    .connectTimeout(Duration.ofSeconds(5))
                    .readIdleTimeout(Duration.ofSeconds(10))
                    .initialBackoff(Duration.ofMillis(10))
                    .maxBackoff(Duration.ofMillis(50))
                    .build();
            DistributionArchiveInstaller installer = new DistributionArchiveInstaller(
                    new ResumableDownloader(), fastPolicy, JsonUtils.standardMapper());

            Files.createDirectories(installRoot.resolve("lib/.boot-inf-extracted"));
            Files.writeString(installRoot.resolve("lib/.boot-inf-extracted/stale.txt"), "stale");

            DistributionArchiveInstaller.InstallRequest req = new DistributionArchiveInstaller.InstallRequest(
                    installRoot,
                    "0.1.0-rc.3",
                    "pipeline-serving",
                    "linux-arm64",
                    "cuda-13.1-compile",
                    "pipeline-serving-linux-arm64-cuda-13.1-compile",
                    archiveName,
                    URI.create("http://127.0.0.1:" + port + "/" + archiveName),
                    URI.create("http://127.0.0.1:" + port + "/" + archiveName + ".sha256"),
                    false,
                    true,
                    false,
                    true,
                    0
            );
            StringWriter stdout = new StringWriter();
            StringWriter stderr = new StringWriter();
            installer.install(req, new PrintWriter(stdout, true), new PrintWriter(stderr, true));

            assertEquals(2, archiveRequests.get(), "Expected initial drop + 1 resumed retry");
            assertTrue(sawRangeResume.get(), "DL4J ResumableDownloader should send Range header on retry");
            assertTrue(Files.isRegularFile(installRoot.resolve("lib/kompile-pipeline-serving.jar")));
            assertEquals(payloadBytes.length, Files.size(installRoot.resolve("lib/kompile-pipeline-serving.jar")));
            assertFalse(Files.exists(installRoot.resolve("lib/.boot-inf-extracted")),
                    "Overlay install must clear stale .boot-inf-extracted");

            // Base CLI metadata must be preserved with overlay component merged in.
            JsonNode baseMeta = JsonUtils.standardMapper().readTree(installRoot.resolve(".dist-info.json").toFile());
            assertEquals("cli-harness", baseMeta.path("variant").asText());
            assertTrue(baseMeta.path("components").path("pipeline-serving").path("present").asBoolean());
            assertTrue(Files.isRegularFile(installRoot.resolve(".pipeline-serving-dist-info.json")));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void multipartPartsArchiveDownloadsAssemblesAndVerifiesOverHttp(@TempDir Path tempDir) throws Exception {
        Path installRoot = tempDir.resolve("install");
        seedBaseCliHarnessInstall(installRoot);

        String overlayDistInfo = """
                {
                  "version": "0.1.0-rc.3",
                  "variant": "local-runtime",
                  "platform": "linux-arm64",
                  "backendProfile": "cuda-13.1-compile",
                  "distributionClassifier": "local-runtime-linux-arm64-cuda-13.1-compile",
                  "components": {
                    "local-runtime": { "present": true }
                  }
                }
                """;
        byte[] jarBytes = "local-runtime-payload-bytes".repeat(500).getBytes(StandardCharsets.UTF_8);
        byte[] zipBytes = buildDistributionZip(
                "kompile-dist-0.1.0-rc.3-local-runtime-linux-arm64-cuda-13.1-compile",
                Map.of(
                        ".dist-info.json", overlayDistInfo.getBytes(StandardCharsets.UTF_8),
                        "lib/kompile-local-runtime.jar", jarBytes
                ));
        int mid = zipBytes.length / 2;
        byte[] part0 = Arrays.copyOfRange(zipBytes, 0, mid);
        byte[] part1 = Arrays.copyOfRange(zipBytes, mid, zipBytes.length);

        String archiveName = "kompile-dist-0.1.0-rc.3-local-runtime-linux-arm64-cuda-13.1-compile.zip";
        String zipSha = sha256(zipBytes);
        String partsManifest = sha256(part0) + "  " + archiveName + ".part-000\n"
                + sha256(part1) + "  " + archiveName + ".part-001\n";

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/" + archiveName, exchange -> respond(exchange, 404, new byte[0]));
        server.createContext("/" + archiveName + ".sha256", exchange ->
                respond(exchange, 200, (zipSha + "  " + archiveName + "\n").getBytes(StandardCharsets.UTF_8)));
        server.createContext("/" + archiveName + ".parts", exchange ->
                respond(exchange, 200, partsManifest.getBytes(StandardCharsets.UTF_8)));
        server.createContext("/" + archiveName + ".part-000", exchange -> respond(exchange, 200, part0));
        server.createContext("/" + archiveName + ".part-001", exchange -> respond(exchange, 200, part1));
        server.start();

        try {
            int port = server.getAddress().getPort();
            DistributionArchiveInstaller installer = new DistributionArchiveInstaller();
            DistributionArchiveInstaller.InstallRequest req = new DistributionArchiveInstaller.InstallRequest(
                    installRoot, "0.1.0-rc.3", "local-runtime", "linux-arm64", "cuda-13.1-compile",
                    "local-runtime-linux-arm64-cuda-13.1-compile", archiveName,
                    URI.create("http://127.0.0.1:" + port + "/" + archiveName),
                    URI.create("http://127.0.0.1:" + port + "/" + archiveName + ".sha256"),
                    false, true, false, false, 0
            );
            installer.install(req, new PrintWriter(new StringWriter(), true), new PrintWriter(new StringWriter(), true));

            assertTrue(Files.isRegularFile(installRoot.resolve("lib/kompile-local-runtime.jar")));
            JsonNode baseMeta = JsonUtils.standardMapper().readTree(installRoot.resolve(".dist-info.json").toFile());
            assertEquals("cuda-13.1-compile", baseMeta.path("localRuntimeBackendProfile").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void managedBaseUpdatePromotesAtomicallyPreservesStateAndRollsBackOnFault(@TempDir Path tempDir) throws Exception {
        Path installRoot = tempDir.resolve("install");
        seedBaseCliHarnessInstall(installRoot);
        Files.createDirectories(installRoot.resolve("config"));
        Files.writeString(installRoot.resolve("config/user.json"), "{\"keep\":true}");

        String newDistInfo = """
                {
                  "version": "2.0.0",
                  "variant": "cli-harness",
                  "platform": "any",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-harness-any"
                }
                """;
        byte[] zipBytes = buildDistributionZip(
                "kompile-dist-2.0.0-cli-harness-any",
                Map.of(
                        ".dist-info.json", newDistInfo.getBytes(StandardCharsets.UTF_8),
                        "lib/kompile-cli-harness.jar", "new-jar-v2".getBytes(StandardCharsets.UTF_8),
                        "bin/kompile", "#!/bin/sh\necho v2\n".getBytes(StandardCharsets.UTF_8),
                        "config/user.json", "{\"keep\":false}".getBytes(StandardCharsets.UTF_8)
                ));
        Path mirror = tempDir.resolve("mirror");
        Files.createDirectories(mirror);
        String archiveName = "kompile-dist-2.0.0-cli-harness-any.zip";
        Path zipPath = mirror.resolve(archiveName);
        Files.write(zipPath, zipBytes);
        Path shaPath = mirror.resolve(archiveName + ".sha256");
        Files.writeString(shaPath, sha256(zipBytes) + "  " + archiveName + "\n");

        DistributionArchiveInstaller installer = new DistributionArchiveInstaller();

        // 1. Injected fault mid-promotion must roll back completely and release lock.
        DistributionArchiveInstaller.InstallRequest failingReq = new DistributionArchiveInstaller.InstallRequest(
                installRoot, "2.0.0", "cli-harness", "any", "none", "cli-harness-any",
                archiveName, zipPath.toUri(), shaPath.toUri(), true, false, false, false, 1);
        assertThrows(IOException.class, () -> installer.install(
                failingReq, new PrintWriter(new StringWriter(), true), new PrintWriter(new StringWriter(), true)));
        assertFalse(Files.exists(installRoot.resolve(".update.lock")));
        assertEquals("old-jar-v1", Files.readString(installRoot.resolve("lib/kompile-cli-harness.jar")));

        // 2. Clean promotion succeeds and preserves user state seed.
        DistributionArchiveInstaller.InstallRequest okReq = new DistributionArchiveInstaller.InstallRequest(
                installRoot, "2.0.0", "cli-harness", "any", "none", "cli-harness-any",
                archiveName, zipPath.toUri(), shaPath.toUri(), true, false, false, false, 0);
        installer.install(okReq, new PrintWriter(new StringWriter(), true), new PrintWriter(new StringWriter(), true));
        assertEquals("new-jar-v2", Files.readString(installRoot.resolve("lib/kompile-cli-harness.jar")));
        assertEquals("{\"keep\":true}", Files.readString(installRoot.resolve("config/user.json")));
    }

    @Test
    void rejectsZipWithSymlinkOrPathTraversal(@TempDir Path tempDir) throws Exception {
        Path installRoot = tempDir.resolve("install");
        seedBaseCliHarnessInstall(installRoot);
        Path mirror = tempDir.resolve("mirror");
        Files.createDirectories(mirror);

        // Symlink ZIP entry (Unix mode 0120777)
        Path symlinkZip = mirror.resolve("bad-symlink.zip");
        try (ZipArchiveOutputStream zos = new ZipArchiveOutputStream(symlinkZip.toFile())) {
            ZipArchiveEntry e = new ZipArchiveEntry("top/bin/evil");
            e.setUnixMode(0120777);
            zos.putArchiveEntry(e);
            zos.write("/etc/passwd".getBytes(StandardCharsets.UTF_8));
            zos.closeArchiveEntry();
        }
        Path shaPath = mirror.resolve("bad-symlink.zip.sha256");
        Files.writeString(shaPath, sha256(Files.readAllBytes(symlinkZip)) + "  bad-symlink.zip\n");

        DistributionArchiveInstaller installer = new DistributionArchiveInstaller();
        DistributionArchiveInstaller.InstallRequest req = new DistributionArchiveInstaller.InstallRequest(
                installRoot, "2.0.0", "cli-harness", "any", "none", "cli-harness-any",
                "bad-symlink.zip", symlinkZip.toUri(), shaPath.toUri(), true, false, false, false, 0);
        IOException ex = assertThrows(IOException.class, () -> installer.install(
                req, new PrintWriter(new StringWriter(), true), new PrintWriter(new StringWriter(), true)));
        assertTrue(ex.getMessage().toLowerCase().contains("symbolic link"), ex.getMessage());
    }

    @Test
    void windowsBaseUpdateStagesVerifiedPayloadAndHandsOffToDeferredPromoter(@TempDir Path tempDir) throws Exception {
        Path installRoot = tempDir.resolve("install");
        Files.createDirectories(installRoot.resolve("lib"));
        Files.createDirectories(installRoot.resolve("bin"));
        Files.createDirectories(installRoot.resolve("config"));
        String oldDistInfo = """
                {
                  "version": "1.0.0",
                  "variant": "cli-only",
                  "platform": "windows-x86_64",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-only-windows-x86_64"
                }
                """;
        Files.writeString(installRoot.resolve(".dist-info.json"), oldDistInfo);
        Files.writeString(installRoot.resolve("lib/kompile-cli.jar"), "old-win-jar-v1");
        Files.writeString(installRoot.resolve("bin/kompile.cmd"), "@echo off\r\necho v1\r\n");
        Files.writeString(installRoot.resolve("config/user.json"), "{\"keep\":true}");
        String oldManifest = sha256(Files.readAllBytes(installRoot.resolve(".dist-info.json"))) + "  .dist-info.json\n"
                + sha256(Files.readAllBytes(installRoot.resolve("lib/kompile-cli.jar"))) + "  lib/kompile-cli.jar\n"
                + sha256(Files.readAllBytes(installRoot.resolve("bin/kompile.cmd"))) + "  bin/kompile.cmd\n";
        Files.writeString(installRoot.resolve("manifest.sha256"), oldManifest);

        String newDistInfo = """
                {
                  "version": "2.0.0",
                  "variant": "cli-only",
                  "platform": "windows-x86_64",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-only-windows-x86_64"
                }
                """;
        byte[] zipBytes = buildDistributionZip(
                "kompile-dist-2.0.0-cli-only-windows-x86_64",
                Map.of(
                        ".dist-info.json", newDistInfo.getBytes(StandardCharsets.UTF_8),
                        "lib/kompile-cli.jar", "new-win-jar-v2".getBytes(StandardCharsets.UTF_8),
                        "bin/kompile.cmd", "@echo off\r\necho v2\r\n".getBytes(StandardCharsets.UTF_8),
                        "config/user.json", "{\"keep\":false}".getBytes(StandardCharsets.UTF_8)
                ));
        Path mirror = tempDir.resolve("mirror");
        Files.createDirectories(mirror);
        String archiveName = "kompile-dist-2.0.0-cli-only-windows-x86_64.zip";
        Path zipPath = mirror.resolve(archiveName);
        Files.write(zipPath, zipBytes);
        Path shaPath = mirror.resolve(archiveName + ".sha256");
        Files.writeString(shaPath, sha256(zipBytes) + "  " + archiveName + "\n");

        AtomicReference<Path> launchedScript = new AtomicReference<>();
        AtomicReference<Path> launchedPlan = new AtomicReference<>();
        AtomicReference<Path> launchedLog = new AtomicReference<>();
        DistributionArchiveInstaller installer = new DistributionArchiveInstaller(
                new ResumableDownloader(),
                DistributionArchiveInstaller.defaultPolicy(),
                JsonUtils.standardMapper(),
                (script, plan, log) -> {
                    launchedScript.set(script);
                    launchedPlan.set(plan);
                    launchedLog.set(log);
                });

        // 1. Local modification without --force fails BEFORE handoff and cleans up lock.
        Files.writeString(installRoot.resolve("lib/kompile-cli.jar"), "locally-edited");
        DistributionArchiveInstaller.InstallRequest strictReq = new DistributionArchiveInstaller.InstallRequest(
                installRoot, "2.0.0", "cli-only", "windows-x86_64", "none", "cli-only-windows-x86_64",
                archiveName, zipPath.toUri(), shaPath.toUri(), true, false, false, false, 0);
        IOException modErr = assertThrows(IOException.class, () -> installer.install(
                strictReq, new PrintWriter(new StringWriter(), true), new PrintWriter(new StringWriter(), true)));
        assertTrue(modErr.getMessage().contains("modified locally"), modErr.getMessage());
        assertEquals(null, launchedScript.get());
        assertFalse(Files.exists(installRoot.resolve(".update.lock")));

        // 2. Restore original file -> clean handoff stages plan + PS1 script and preserves workDir/lockDir for promoter.
        Files.writeString(installRoot.resolve("lib/kompile-cli.jar"), "old-win-jar-v1");
        StringWriter out = new StringWriter();
        installer.install(strictReq, new PrintWriter(out, true), new PrintWriter(new StringWriter(), true));

        assertTrue(launchedScript.get() != null && Files.isRegularFile(launchedScript.get()));
        assertTrue(launchedPlan.get() != null && Files.isRegularFile(launchedPlan.get()));
        assertEquals(installRoot.resolve(DistributionArchiveInstaller.WINDOWS_UPDATE_LOG_NAME), launchedLog.get());

        JsonNode plan = JsonUtils.standardMapper().readTree(launchedPlan.get().toFile());
        assertEquals(installRoot.toString(), plan.path("installRoot").asText());
        assertTrue(plan.path("parentPid").asLong() > 0);
        assertTrue(Files.isDirectory(Path.of(plan.path("stagedRoot").asText())));
        assertTrue(Files.isDirectory(Path.of(plan.path("lockDir").asText())));
        assertTrue(Files.isRegularFile(Path.of(plan.path("manifestFile").asText())));
        assertEquals(2, plan.path("nonBinManaged").size()); // .dist-info.json, lib/kompile-cli.jar
        assertEquals(1, plan.path("binManaged").size());    // bin/kompile.cmd
        assertEquals("bin/kompile.cmd", plan.path("binManaged").get(0).asText());
        assertEquals(1, plan.path("stateSeedFiles").size()); // config/user.json
        assertEquals("config/user.json", plan.path("stateSeedFiles").get(0).asText());

        String ps1 = Files.readString(launchedScript.get());
        assertTrue(ps1.contains("Move-WithRetry"));
        assertTrue(ps1.contains("Rolling back partial Windows update"));
        assertTrue(ps1.contains("Kompile Windows update applied successfully."));
        assertTrue(out.toString().contains("detached promoter started"));
    }

    @Test
    void pipelineServingFallsBackToPlainPlatformArchiveWhenBackendArchiveAbsent(@TempDir Path tempDir) {
        java.util.List<DistributionArchiveInstaller.CandidateTarget> vulkanCandidates =
                DistributionArchiveInstaller.buildCandidateTargets(
                        tempDir, "pipeline-serving", "windows-x86_64", "vulkan");
        assertEquals(
                java.util.List.of("pipeline-serving-windows-x86_64-vulkan", "pipeline-serving-windows-x86_64"),
                vulkanCandidates.stream().map(DistributionArchiveInstaller.CandidateTarget::classifier).toList());

        java.util.List<DistributionArchiveInstaller.CandidateTarget> cpuCandidates =
                DistributionArchiveInstaller.buildCandidateTargets(
                        tempDir, "pipeline-serving", "windows-x86_64", "cpu");
        assertEquals(
                java.util.List.of(
                        "pipeline-serving-windows-x86_64-cpu-compile",
                        "pipeline-serving-windows-x86_64-cpu",
                        "pipeline-serving-windows-x86_64"),
                cpuCandidates.stream().map(DistributionArchiveInstaller.CandidateTarget::classifier).toList());
    }

    private static void seedBaseCliHarnessInstall(Path root) throws Exception {
        Files.createDirectories(root.resolve("lib"));
        Files.createDirectories(root.resolve("bin"));
        String distInfo = """
                {
                  "version": "1.0.0",
                  "variant": "cli-harness",
                  "platform": "any",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-harness-any"
                }
                """;
        Files.writeString(root.resolve(".dist-info.json"), distInfo);
        Files.writeString(root.resolve("lib/kompile-cli-harness.jar"), "old-jar-v1");
        Files.writeString(root.resolve("bin/kompile"), "#!/bin/sh\necho v1\n");
        String manifest = sha256(Files.readAllBytes(root.resolve(".dist-info.json"))) + "  .dist-info.json\n"
                + sha256(Files.readAllBytes(root.resolve("lib/kompile-cli-harness.jar"))) + "  lib/kompile-cli-harness.jar\n"
                + sha256(Files.readAllBytes(root.resolve("bin/kompile"))) + "  bin/kompile\n";
        Files.writeString(root.resolve("manifest.sha256"), manifest);
    }

    private static byte[] buildDistributionZip(String topDir, Map<String, byte[]> files) throws Exception {
        Map<String, byte[]> all = new LinkedHashMap<>(files);
        StringBuilder manifest = new StringBuilder();
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            manifest.append(sha256(entry.getValue())).append("  ").append(entry.getKey()).append('\n');
        }
        all.put("manifest.sha256", manifest.toString().getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipArchiveOutputStream zos = new ZipArchiveOutputStream(baos)) {
            for (Map.Entry<String, byte[]> entry : all.entrySet()) {
                ZipArchiveEntry ze = new ZipArchiveEntry(topDir + "/" + entry.getKey());
                zos.putArchiveEntry(ze);
                zos.write(entry.getValue());
                zos.closeArchiveEntry();
            }
        }
        return baos.toByteArray();
    }

    private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().add("ETag", "\"etag-" + status + "-" + body.length + "\"");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    @Test
    void verifyAndEnsureAgyToolPermissionsAddsAllowRuleAndSurfacesConflicts(@TempDir Path tempDir) throws Exception {
        Path gemini = tempDir.resolve(".gemini");
        Files.createDirectories(gemini.resolve("antigravity-cli"));
        Path guard = tempDir.resolve("guard");
        Path install = tempDir.resolve("install");

        StringWriter okOut = new StringWriter();
        var okReport = DistributionArchiveInstaller.verifyAndEnsureAgyToolPermissions(
                gemini, guard, install, false, new PrintWriter(okOut, true));
        assertTrue(okReport.ok(), okReport.toString());
        assertTrue(okOut.toString().contains("Verified Antigravity (agy) Kompile tool permissions"), okOut.toString());
        assertTrue(Files.readString(gemini.resolve("antigravity-cli").resolve("settings.json"))
                .contains(ai.kompile.cli.common.agent.acp.AgyToolPermissions.KOMPILE_MCP_ALLOW_RULE));

        Files.writeString(gemini.resolve("antigravity-cli").resolve("settings.json"), """
                {
                  "permissions": {
                    "allow": ["mcp(kompile/*)"],
                    "ask": ["mcp(kompile/bash)"]
                  }
                }
                """);
        StringWriter warnOut = new StringWriter();
        var warnReport = DistributionArchiveInstaller.verifyAndEnsureAgyToolPermissions(
                gemini, guard, install, false, new PrintWriter(warnOut, true));
        assertFalse(warnReport.ok());
        assertTrue(warnOut.toString().contains("Warning: Antigravity (agy) Kompile tool permissions need attention"),
                warnOut.toString());
        assertTrue(warnOut.toString().contains("mcp(kompile/bash)"), warnOut.toString());
    }

    @Test
    void updateToleratesBomPrefixedAndCorruptExistingManifest(@TempDir Path tempDir) throws Exception {
        // 1. Windows deferred update with PowerShell 5.1 UTF-8 BOM on both .dist-info.json and manifest.sha256
        Path winRoot = tempDir.resolve("win-install");
        Files.createDirectories(winRoot.resolve("lib"));
        Files.createDirectories(winRoot.resolve("bin"));
        String oldDistInfo = "\uFEFF" + """
                {
                  "version": "1.0.0",
                  "variant": "cli-only",
                  "platform": "windows-x86_64",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-only-windows-x86_64"
                }
                """;
        Files.writeString(winRoot.resolve(".dist-info.json"), oldDistInfo, StandardCharsets.UTF_8);
        Files.writeString(winRoot.resolve("lib/kompile-cli.jar"), "old-win-jar-v1", StandardCharsets.UTF_8);
        Files.writeString(winRoot.resolve("bin/kompile.cmd"), "@echo off\r\necho v1\r\n", StandardCharsets.UTF_8);
        String bomManifest = "\uFEFF"
                + sha256(Files.readAllBytes(winRoot.resolve(".dist-info.json"))) + "  .dist-info.json\r\n"
                + sha256(Files.readAllBytes(winRoot.resolve("lib/kompile-cli.jar"))) + "  lib/kompile-cli.jar\r\n"
                + sha256(Files.readAllBytes(winRoot.resolve("bin/kompile.cmd"))) + "  bin/kompile.cmd\r\n";
        Files.writeString(winRoot.resolve("manifest.sha256"), bomManifest, StandardCharsets.UTF_8);

        String newWinDistInfo = """
                {
                  "version": "2.0.0",
                  "variant": "cli-only",
                  "platform": "windows-x86_64",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-only-windows-x86_64"
                }
                """;
        byte[] winZip = buildDistributionZip(
                "kompile-dist-2.0.0-cli-only-windows-x86_64",
                Map.of(
                        ".dist-info.json", newWinDistInfo.getBytes(StandardCharsets.UTF_8),
                        "lib/kompile-cli.jar", "new-win-jar-v2".getBytes(StandardCharsets.UTF_8),
                        "bin/kompile.cmd", "@echo off\r\necho v2\r\n".getBytes(StandardCharsets.UTF_8)
                ));
        Path mirror = Files.createDirectories(tempDir.resolve("mirror"));
        String winArchiveName = "kompile-dist-2.0.0-cli-only-windows-x86_64.zip";
        Path winZipPath = mirror.resolve(winArchiveName);
        Files.write(winZipPath, winZip);
        Path winShaPath = mirror.resolve(winArchiveName + ".sha256");
        Files.writeString(winShaPath, sha256(winZip) + "  " + winArchiveName + "\n");

        AtomicReference<Path> launchedScript = new AtomicReference<>();
        DistributionArchiveInstaller winInstaller = new DistributionArchiveInstaller(
                new ResumableDownloader(),
                DistributionArchiveInstaller.defaultPolicy(),
                JsonUtils.standardMapper(),
                (script, plan, log) -> launchedScript.set(script));

        DistributionArchiveInstaller.InstallRequest bomReq = new DistributionArchiveInstaller.InstallRequest(
                winRoot, "2.0.0", "cli-only", "windows-x86_64", "none", "cli-only-windows-x86_64",
                winArchiveName, winZipPath.toUri(), winShaPath.toUri(), true, false, false, false, 0);
        StringWriter bomOut = new StringWriter();
        winInstaller.install(bomReq, new PrintWriter(bomOut, true), new PrintWriter(new StringWriter(), true));
        assertTrue(launchedScript.get() != null && Files.isRegularFile(launchedScript.get()),
                "BOM-prefixed manifest.sha256 must not block Windows update: " + bomOut);

        // 2. Drifted/stale .dist-info.json digest in manifest.sha256 does NOT block update without --force
        deleteDirectoryQuietly(winRoot.resolve(".update.lock"));
        Files.writeString(winRoot.resolve(".dist-info.json"), """
                {
                  "version": "1.0.0",
                  "variant": "cli-only",
                  "platform": "windows-x86_64",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-only-windows-x86_64"
                }
                """, StandardCharsets.UTF_8);
        launchedScript.set(null);
        winInstaller.install(bomReq, new PrintWriter(new StringWriter(), true), new PrintWriter(new StringWriter(), true));
        assertTrue(launchedScript.get() != null && Files.isRegularFile(launchedScript.get()),
                "stale .dist-info.json digest in manifest.sha256 must not block update without --force");

        // 3. Corrupt existing manifest.sha256 on Windows deferred update -> warns and stages cleanly
        deleteDirectoryQuietly(winRoot.resolve(".update.lock"));
        Files.writeString(winRoot.resolve("manifest.sha256"), "not-a-sha256  .dist-info.json\n!!!corrupt!!!\n");
        launchedScript.set(null);
        StringWriter corruptWinOut = new StringWriter();
        winInstaller.install(bomReq, new PrintWriter(corruptWinOut, true), new PrintWriter(new StringWriter(), true));
        assertTrue(launchedScript.get() != null && Files.isRegularFile(launchedScript.get()),
                "corrupt existing manifest.sha256 must warn and still stage Windows update");
        assertTrue(corruptWinOut.toString().contains("existing manifest.sha256 is corrupt"),
                corruptWinOut.toString());

        // 3. Corrupt existing manifest.sha256 on direct managed update -> replaces with fresh valid manifest
        Path posixRoot = tempDir.resolve("posix-install");
        seedBaseCliHarnessInstall(posixRoot);
        Files.writeString(posixRoot.resolve("manifest.sha256"), "garbage-corrupt-manifest\n");
        String newPosixDistInfo = """
                {
                  "version": "2.0.0",
                  "variant": "cli-harness",
                  "platform": "any",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-harness-any"
                }
                """;
        byte[] posixZip = buildDistributionZip(
                "kompile-dist-2.0.0-cli-harness-any",
                Map.of(
                        ".dist-info.json", newPosixDistInfo.getBytes(StandardCharsets.UTF_8),
                        "lib/kompile-cli-harness.jar", "new-harness-v2".getBytes(StandardCharsets.UTF_8),
                        "bin/kompile", "#!/bin/sh\necho v2\n".getBytes(StandardCharsets.UTF_8)
                ));
        String posixArchiveName = "kompile-dist-2.0.0-cli-harness-any.zip";
        Path posixZipPath = mirror.resolve(posixArchiveName);
        Files.write(posixZipPath, posixZip);
        Path posixShaPath = mirror.resolve(posixArchiveName + ".sha256");
        Files.writeString(posixShaPath, sha256(posixZip) + "  " + posixArchiveName + "\n");

        DistributionArchiveInstaller posixInstaller = new DistributionArchiveInstaller();
        DistributionArchiveInstaller.InstallRequest posixReq = new DistributionArchiveInstaller.InstallRequest(
                posixRoot, "2.0.0", "cli-harness", "any", "none", "cli-harness-any",
                posixArchiveName, posixZipPath.toUri(), posixShaPath.toUri(), true, false, false, false, 0);
        posixInstaller.install(posixReq, new PrintWriter(new StringWriter(), true), new PrintWriter(new StringWriter(), true));
        assertEquals("new-harness-v2", Files.readString(posixRoot.resolve("lib/kompile-cli-harness.jar")));
        String rebuiltManifest = Files.readString(posixRoot.resolve("manifest.sha256"), StandardCharsets.UTF_8);
        assertFalse(rebuiltManifest.startsWith("\uFEFF"));
        assertTrue(rebuiltManifest.contains(sha256(newPosixDistInfo.getBytes(StandardCharsets.UTF_8)) + "  .dist-info.json"),
                rebuiltManifest);
    }

    private static void deleteDirectoryQuietly(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(data));
    }
}
