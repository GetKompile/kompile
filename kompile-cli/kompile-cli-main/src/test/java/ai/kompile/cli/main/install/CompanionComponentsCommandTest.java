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
import ai.kompile.cli.main.MainCommand;
import ai.kompile.cli.main.UpdateCommand;
import ai.kompile.cli.main.uninstall.UnInstallMain;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompanionComponentsCommandTest {

    @Test
    void rootAndInstallRegisterListAndUninstallCommands() {
        CommandLine root = new CommandLine(new MainCommand());
        assertTrue(root.getSubcommands().containsKey("list"));
        assertTrue(root.getSubcommands().containsKey("components"));
        assertTrue(root.getSubcommands().containsKey("uninstall"));

        CommandLine install = root.getSubcommands().get("install");
        assertTrue(install.getSubcommands().containsKey("list"));

        CommandLine uninstall = root.getSubcommands().get("uninstall");
        assertTrue(uninstall.getSubcommands().containsKey("graalvm"));
        assertTrue(uninstall.getSubcommands().containsKey("python"));
        assertTrue(uninstall.getSubcommands().containsKey("maven"));
        assertTrue(uninstall.getSubcommands().containsKey("all"));
    }

    @Test
    void listReportsBaseDistributionAndInstalledAndAvailableComponents(@TempDir Path tempDir) throws Exception {
        writeBaseInstall(tempDir, "0.1.0-rc.3");
        Files.createDirectories(tempDir.resolve("lib/backends/cuda-13.1-compile"));
        Files.writeString(tempDir.resolve("lib/kompile-local-runtime.jar"), "local-runtime-payload");
        Files.writeString(tempDir.resolve("lib/backends/cuda-13.1-compile/nd4j-cuda-13.1.jar"), "cuda-payload");
        writeOverlayMetadata(tempDir, "local-runtime", "0.1.0-rc.3", "linux-arm64",
                "cuda-13.1-compile", "local-runtime-linux-arm64-cuda-13.1-compile");
        writeManifest(tempDir, tempDir.resolve(".local-runtime-manifest.sha256"), List.of(
                "lib/kompile-local-runtime.jar",
                "lib/backends/cuda-13.1-compile/nd4j-cuda-13.1.jar",
                ".version", ".variant", ".dist-info.json"));

        // Default table output lists installed overlays.
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int exit = new CommandLine(new ListComponentsCommand(new PrintWriter(out, true), new PrintWriter(err, true)))
                .execute("--dir", tempDir.toString());
        assertEquals(0, exit, err.toString());
        String table = out.toString();
        assertTrue(table.contains("cli-harness 0.1.0-rc.3"), table);
        assertTrue(table.contains("local-runtime"), table);
        assertTrue(table.contains("cuda-13.1-compile"), table);
        assertFalse(table.contains("model-staging"), table);

        // --all lists available (not-yet-installed) companion components too.
        StringWriter allOut = new StringWriter();
        int allExit = new CommandLine(new ListComponentsCommand(new PrintWriter(allOut, true), new PrintWriter(err, true)))
                .execute("--dir", tempDir.toString(), "--all");
        assertEquals(0, allExit);
        assertTrue(allOut.toString().contains("model-staging"), allOut.toString());
        assertTrue(allOut.toString().contains("available"), allOut.toString());

        // --json produces structured metadata.
        StringWriter jsonOut = new StringWriter();
        int jsonExit = new CommandLine(new ListComponentsCommand(new PrintWriter(jsonOut, true), new PrintWriter(err, true)))
                .execute("--dir", tempDir.toString(), "--json");
        assertEquals(0, jsonExit);
        JsonNode json = JsonUtils.standardMapper().readTree(jsonOut.toString());
        assertEquals("cli-harness", json.path("base").path("variant").asText());
        assertEquals("0.1.0-rc.3", json.path("base").path("version").asText());
        boolean foundLocalRuntime = false;
        for (JsonNode comp : json.path("components")) {
            if ("local-runtime".equals(comp.path("id").asText())) {
                foundLocalRuntime = true;
                assertTrue(comp.path("installed").asBoolean());
                assertEquals("cuda-13.1-compile", comp.path("backendProfile").asText());
                assertEquals(2, comp.path("managedFileCount").asInt());
            }
        }
        assertTrue(foundLocalRuntime);
    }

    @Test
    void uninstallRemovesOverlayFilesPreservesBaseAndSharedOverlayFiles(@TempDir Path tempDir) throws Exception {
        writeBaseInstall(tempDir, "1.0.0");
        Files.createDirectories(tempDir.resolve("lib/backends/cpu"));
        Files.createDirectories(tempDir.resolve("lib/.boot-inf-extracted"));
        Files.writeString(tempDir.resolve("lib/.boot-inf-extracted/stale.class"), "stale");
        Files.writeString(tempDir.resolve("lib/kompile-local-runtime.jar"), "rt-jar");
        Files.writeString(tempDir.resolve("lib/kompile-pipeline-serving.jar"), "shared-serving-jar");
        Files.writeString(tempDir.resolve("lib/backends/cpu/nd4j-cpu.jar"), "cpu-jar");
        Files.writeString(tempDir.resolve("data/user-state.json"), "{\"keep\":true}");
        writeOverlayMetadata(tempDir, "local-runtime", "1.0.0", "linux-x86_64", "cpu", "local-runtime-linux-x86_64");
        writeManifest(tempDir, tempDir.resolve(".local-runtime-manifest.sha256"), List.of(
                "lib/kompile-local-runtime.jar",
                "lib/kompile-pipeline-serving.jar",
                "lib/backends/cpu/nd4j-cpu.jar",
                ".version", ".variant", ".dist-info.json"));

        // Second overlay also owns lib/kompile-pipeline-serving.jar.
        writeOverlayMetadata(tempDir, "pipeline-serving", "1.0.0", "linux-x86_64", "cpu", "pipeline-serving-linux-x86_64");
        writeManifest(tempDir, tempDir.resolve(".pipeline-serving-manifest.sha256"), List.of(
                "lib/kompile-pipeline-serving.jar",
                ".version", ".variant", ".dist-info.json"));

        // Dry run does not delete anything.
        StringWriter dryOut = new StringWriter();
        StringWriter dryErr = new StringWriter();
        int dryExit = new CommandLine(new UnInstallMain(new PrintWriter(dryOut, true), new PrintWriter(dryErr, true)))
                .execute("--dir", tempDir.toString(), "--dry-run", "kompile-local-runtime");
        assertEquals(0, dryExit, dryErr.toString());
        assertTrue(dryOut.toString().contains("Dry run"));
        assertTrue(Files.isRegularFile(tempDir.resolve("lib/kompile-local-runtime.jar")));

        // Real uninstall removes local-runtime payload & metadata, preserves base, user state, and shared JAR.
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int exit = new CommandLine(new UnInstallMain(new PrintWriter(out, true), new PrintWriter(err, true)))
                .execute("--dir", tempDir.toString(), "local-runtime");
        assertEquals(0, exit, err.toString());
        assertFalse(Files.exists(tempDir.resolve("lib/kompile-local-runtime.jar")));
        assertFalse(Files.exists(tempDir.resolve("lib/backends/cpu/nd4j-cpu.jar")));
        assertFalse(Files.exists(tempDir.resolve("lib/backends")));
        assertFalse(Files.exists(tempDir.resolve(".local-runtime-manifest.sha256")));
        assertFalse(Files.exists(tempDir.resolve(".local-runtime-dist-info.json")));
        assertFalse(Files.exists(tempDir.resolve("lib/.boot-inf-extracted")));

        // Base files, user state, and shared file owned by pipeline-serving remain intact.
        assertEquals("cli-v1", Files.readString(tempDir.resolve("lib/kompile-cli.jar")));
        assertEquals("1.0.0\n", Files.readString(tempDir.resolve(".version")));
        assertEquals("cli-harness\n", Files.readString(tempDir.resolve(".variant")));
        assertEquals("{\"keep\":true}", Files.readString(tempDir.resolve("data/user-state.json")));
        assertEquals("shared-serving-jar", Files.readString(tempDir.resolve("lib/kompile-pipeline-serving.jar")));
        assertTrue(out.toString().contains("Preserved shared path(s): lib/kompile-pipeline-serving.jar"), out.toString());

        // Uninstalling again fails cleanly because it is no longer installed.
        StringWriter againErr = new StringWriter();
        int againExit = new CommandLine(new UnInstallMain(new PrintWriter(new StringWriter(), true), new PrintWriter(againErr, true)))
                .execute("--dir", tempDir.toString(), "local-runtime");
        assertEquals(1, againExit);
        assertTrue(againErr.toString().contains("not installed"), againErr.toString());

        // Unknown component returns exit code 2.
        StringWriter badErr = new StringWriter();
        int badExit = new CommandLine(new UnInstallMain(new PrintWriter(new StringWriter(), true), new PrintWriter(badErr, true)))
                .execute("--dir", tempDir.toString(), "bogus-component");
        assertEquals(2, badExit);
        assertTrue(badErr.toString().contains("Unknown component"), badErr.toString());
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void endToEndInstallListUninstallOverlayPreservesBaseUpdateIntegrity(@TempDir Path tempDir) throws Exception {
        Path mirror = Files.createDirectories(tempDir.resolve("mirror"));
        Path install = tempDir.resolve("install");
        Path installer = findRepositoryFile("install.sh");

        Path harnessV1 = createHarnessArchive(tempDir.resolve("h1"), mirror, "1.0.0", "cli-v1");
        Path harnessV2 = createHarnessArchive(tempDir.resolve("h2"), mirror, "2.0.0", "cli-v2");
        Path rtV1 = createLocalRuntimeArchive(tempDir.resolve("rt1"), mirror, "1.0.0", "rt-v1", "cpu-v1");
        writeChecksum(harnessV1, sha256(harnessV1));
        writeChecksum(harnessV2, sha256(harnessV2));
        writeChecksum(rtV1, sha256(rtV1));

        // 1. Fresh install cli-harness v1.0.0 and overlay local-runtime v1.0.0.
        assertEquals(0, runScript("bash", installer.toString(),
                "--variant", "cli-harness", "--version", "1.0.0",
                "--url", mirror.toUri().toString(), "--dir", install.toString()));
        assertEquals(0, runScript("bash", installer.toString(),
                "--variant", "local-runtime", "--backend-profile", "cpu", "--version", "1.0.0",
                "--url", mirror.toUri().toString(), "--dir", install.toString()));

        // 2. `kompile list` sees local-runtime installed.
        CompanionOverlayManager.InstallSummary before = CompanionOverlayManager.inspect(install);
        assertTrue(before.components().stream()
                .anyMatch(c -> "local-runtime".equals(c.id()) && c.installed() && "1.0.0".equals(c.version())));

        // 3. `kompile uninstall local-runtime` cleanly removes overlay and updates base .dist-info.json + manifest.sha256.
        StringWriter uninstallOut = new StringWriter();
        StringWriter uninstallErr = new StringWriter();
        int uninstallExit = new CommandLine(new UnInstallMain(
                new PrintWriter(uninstallOut, true), new PrintWriter(uninstallErr, true)))
                .execute("--dir", install.toString(), "local-runtime");
        assertEquals(0, uninstallExit, uninstallErr.toString());
        assertFalse(Files.exists(install.resolve("lib/kompile-local-runtime.jar")));
        assertFalse(Files.exists(install.resolve(".local-runtime-dist-info.json")));
        assertFalse(Files.exists(install.resolve(".local-runtime-manifest.sha256")));

        // 4. `kompile list` now reports local-runtime as not installed.
        CompanionOverlayManager.InstallSummary after = CompanionOverlayManager.inspect(install);
        assertTrue(after.components().stream()
                .anyMatch(c -> "local-runtime".equals(c.id()) && !c.installed()));

        // 5. Base cli-harness still passes strict `install.sh --update` (NO --force!) to v2.0.0.
        assertEquals(0, runScript("bash", installer.toString(),
                "--update",
                "--variant", "cli-harness",
                "--distribution-classifier", "cli-harness-any",
                "--version", "2.0.0",
                "--dir", install.toString(),
                "--archive-url", harnessV2.toUri().toString(),
                "--checksum-url", harnessV2.resolveSibling(harnessV2.getFileName() + ".sha256").toUri().toString()));
        assertEquals("2.0.0\n", Files.readString(install.resolve(".version")));
        assertEquals("cli-v2", Files.readString(install.resolve("lib/kompile-cli.jar")));
        assertFalse(Files.exists(install.resolve("lib/kompile-local-runtime.jar")));
    }

    private static void writeBaseInstall(Path install, String version) throws Exception {
        Files.createDirectories(install.resolve("bin"));
        Files.createDirectories(install.resolve("lib"));
        Files.createDirectories(install.resolve("data"));
        Files.writeString(install.resolve("bin/kompile"), "#!/usr/bin/env bash\necho " + version + "\n");
        Files.writeString(install.resolve("lib/kompile-cli.jar"), "cli-v1");
        Files.writeString(install.resolve(".version"), version + "\n");
        Files.writeString(install.resolve(".variant"), "cli-harness\n");
        Files.writeString(install.resolve(".dist-info.json"), """
                {
                  "version": "%s",
                  "variant": "cli-harness",
                  "platform": "any",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-harness-any",
                  "localRuntimeBackendProfile": "cpu",
                  "components": {
                    "local-runtime": { "present": true }
                  }
                }
                """.formatted(version));
        writeManifest(install, install.resolve("manifest.sha256"), List.of(
                "bin/kompile", "lib/kompile-cli.jar", ".version", ".variant", ".dist-info.json"));
    }

    private static void writeOverlayMetadata(
            Path root, String overlay, String version, String platform, String backend, String classifier)
            throws IOException {
        Files.writeString(root.resolve("." + overlay + "-dist-info.json"), """
                {
                  "version": "%s",
                  "variant": "%s",
                  "platform": "%s",
                  "backendProfile": "%s",
                  "distributionClassifier": "%s"
                }
                """.formatted(version, overlay, platform, backend, classifier));
    }

    private static Path createHarnessArchive(Path stage, Path mirror, String version, String jarBody)
            throws Exception {
        Files.createDirectories(stage.resolve("bin"));
        Files.createDirectories(stage.resolve("lib"));
        Files.writeString(stage.resolve("bin/kompile"), "#!/usr/bin/env bash\necho " + version + "\n");
        Files.writeString(stage.resolve("lib/kompile-cli.jar"), jarBody);
        Files.writeString(stage.resolve(".version"), version + "\n");
        Files.writeString(stage.resolve(".variant"), "cli-harness\n");
        Files.writeString(stage.resolve(".dist-info.json"), """
                {
                  "version": "%s",
                  "variant": "cli-harness",
                  "platform": "any",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-harness-any"
                }
                """.formatted(version));
        writeManifest(stage, stage.resolve("manifest.sha256"), List.of(
                "bin/kompile", "lib/kompile-cli.jar", ".version", ".variant", ".dist-info.json"));
        return zipStage(stage, mirror, "kompile-dist-" + version + "-cli-harness-any");
    }

    private static Path createLocalRuntimeArchive(
            Path stage, Path mirror, String version, String rtBody, String cpuBody) throws Exception {
        Files.createDirectories(stage.resolve("lib/backends/cpu"));
        Files.writeString(stage.resolve("lib/kompile-local-runtime.jar"), rtBody);
        Files.writeString(stage.resolve("lib/backends/cpu/nd4j-cpu.jar"), cpuBody);
        Files.writeString(stage.resolve(".version"), version + "\n");
        Files.writeString(stage.resolve(".variant"), "local-runtime\n");
        Files.writeString(stage.resolve(".dist-info.json"), """
                {
                  "version": "%s",
                  "variant": "local-runtime",
                  "platform": "linux-x86_64",
                  "backendProfile": "cpu",
                  "distributionClassifier": "local-runtime-linux-x86_64",
                  "components": {
                    "local-runtime": { "present": true }
                  }
                }
                """.formatted(version));
        writeManifest(stage, stage.resolve("manifest.sha256"), List.of(
                "lib/kompile-local-runtime.jar", "lib/backends/cpu/nd4j-cpu.jar",
                ".version", ".variant", ".dist-info.json"));
        return zipStage(stage, mirror, "kompile-dist-" + version + "-local-runtime-linux-x86_64");
    }

    private static Path zipStage(Path stage, Path outDir, String baseName) throws IOException {
        Path archive = outDir.resolve(baseName + ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry(baseName + "/"));
            zip.closeEntry();
            try (var paths = Files.walk(stage)) {
                for (Path path : paths.sorted().toList()) {
                    if (path.equals(stage) || Files.isDirectory(path)) continue;
                    String relative = stage.relativize(path).toString().replace('\\', '/');
                    zip.putNextEntry(new ZipEntry(baseName + "/" + relative));
                    Files.copy(path, zip);
                    zip.closeEntry();
                }
            }
        }
        return archive;
    }

    private static void writeManifest(Path root, Path manifest, List<String> paths) throws Exception {
        List<String> lines = new ArrayList<>();
        for (String path : paths) {
            lines.add(sha256(root.resolve(path)) + "  " + path);
        }
        Files.writeString(manifest, String.join("\n", lines) + "\n");
    }

    private static void writeChecksum(Path archive, String checksum) throws IOException {
        Files.writeString(archive.resolveSibling(archive.getFileName() + ".sha256"),
                checksum + "  " + archive.getFileName() + "\n");
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static int runScript(String... command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("KOMPILE_MODIFY_PATH", "0");
        Process process = builder.start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "script timed out");
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), output);
        return process.exitValue();
    }

    private static Path findRepositoryFile(String name) {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            Path candidate = current.resolve(name);
            if (Files.isRegularFile(candidate)) return candidate;
            current = current.getParent();
        }
        throw new IllegalStateException("Could not find repository file: " + name);
    }
}
