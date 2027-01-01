/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.install.InstallLocalRuntime;
import ai.kompile.cli.main.util.OSResolver;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UpdateCommandTest {

    @Test
    void rootRegistersUpdateCommand() {
        assertTrue(new CommandLine(new MainCommand()).getSubcommands().containsKey("update"));
    }

    @Test
    void updateHelpDoesNotResolveOrMutateAnything(@TempDir Path tempDir) {
        AtomicBoolean resolved = new AtomicBoolean();
        UpdateCommand command = command(tempDir, "linux-x86_64", Map.of(),
                (installed, version, baseUrl, includePrerelease) -> {
                    resolved.set(true);
                    return artifact("2.0.0", "full-linux-x86_64", "zip");
                },
                () -> tempDir.resolve("installer.sh"),
                (arguments, environment) -> 0,
                new StringWriter(), new StringWriter());
        StringWriter usage = new StringWriter();
        CommandLine commandLine = new CommandLine(command);
        commandLine.setOut(new PrintWriter(usage, true));

        assertEquals(0, commandLine.execute("--help"));
        assertFalse(resolved.get());
        assertTrue(usage.toString().contains("-h, --help"));
        assertTrue(usage.toString().contains("--version=VERSION"));
    }

    @Test
    void recoversBaseCliHarnessWhenCompanionOverlayClobberedDistInfoJson(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("lib"));
        Files.writeString(tempDir.resolve("lib/kompile-chat-harness.jar"), "harness");
        Files.writeString(tempDir.resolve("lib/kompile-local-runtime.jar"), "runtime");
        // Simulate an older Windows install.ps1 -Variant local-runtime overwriting .dist-info.json
        // (including a Windows PowerShell 5.1 UTF-8 BOM).
        Files.writeString(tempDir.resolve(".dist-info.json"), "\uFEFF" + """
                {
                  "version": "0.1.0-rc.3",
                  "variant": "local-runtime",
                  "platform": "windows-x86_64",
                  "backendProfile": "cuda-12.9",
                  "distributionClassifier": "local-runtime-windows-x86_64-cuda-12.9"
                }
                """);

        UpdateCommand.InstalledDistribution base = UpdateCommand.readInstalledDistribution(
                tempDir, "windows-x86_64", JsonUtils.standardMapper());
        assertEquals("cli-harness", base.variant());
        assertEquals("windows-x86_64", base.platform());
        assertEquals("none", base.backendProfile());
        assertEquals("cli-harness-windows-x86_64", base.distributionClassifier());
        assertTrue(Files.isRegularFile(tempDir.resolve(".local-runtime-dist-info.json")),
                "clobbered overlay metadata must be preserved as .local-runtime-dist-info.json");
        String patchedBaseRaw = Files.readString(tempDir.resolve(".dist-info.json"), StandardCharsets.UTF_8);
        assertFalse(patchedBaseRaw.startsWith("\uFEFF"), "patched .dist-info.json must not have a UTF-8 BOM");
        var patchedBaseJson = JsonUtils.standardMapper().readTree(patchedBaseRaw);
        assertEquals("cli-harness", patchedBaseJson.path("variant").asText());
        assertEquals("cli-harness-windows-x86_64", patchedBaseJson.path("distributionClassifier").asText());
        assertEquals("none", patchedBaseJson.path("backendProfile").asText());
        String patchedOverlayRaw = Files.readString(
                tempDir.resolve(".local-runtime-dist-info.json"), StandardCharsets.UTF_8);
        assertFalse(patchedOverlayRaw.startsWith("\uFEFF"),
                "preserved .local-runtime-dist-info.json must not have a UTF-8 BOM");

        List<UpdateCommand.InstalledDistribution> overlays = UpdateCommand.readInstalledOverlays(
                tempDir, "windows-x86_64", JsonUtils.standardMapper());
        assertEquals(1, overlays.size());
        assertEquals("local-runtime", overlays.get(0).variant());
        assertEquals("cuda-12.9", overlays.get(0).backendProfile());
    }

    @Test
    void autoPatchesMissingDistInfoJsonAndRefreshesManifestOnDisk(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("lib"));
        Files.createDirectories(tempDir.resolve("bin"));
        Files.writeString(tempDir.resolve("lib/kompile-chat-harness.jar"), "harness-v1");
        Files.writeString(tempDir.resolve("bin/kompile.cmd"), "@echo off\r\n");
        Files.writeString(tempDir.resolve(".version"), "\uFEFF0.1.0-rc.3\r\n", StandardCharsets.UTF_8);
        // Simulate a stale Windows manifest with UTF-8 BOM and an outdated .dist-info.json digest.
        String staleManifest = "\uFEFF"
                + "0".repeat(64) + "  .dist-info.json\r\n"
                + sha256(tempDir.resolve("lib/kompile-chat-harness.jar")) + "  lib/kompile-chat-harness.jar\r\n";
        Files.writeString(tempDir.resolve("manifest.sha256"), staleManifest, StandardCharsets.UTF_8);

        UpdateCommand.InstalledDistribution installed = UpdateCommand.readInstalledDistribution(
                tempDir, "windows-x86_64", JsonUtils.standardMapper());

        assertEquals("0.1.0-rc.3", installed.version());
        assertEquals("cli-harness", installed.variant());
        assertEquals("windows-x86_64", installed.platform());
        assertEquals("none", installed.backendProfile());
        assertEquals("cli-harness-windows-x86_64", installed.distributionClassifier());

        Path patchedPath = tempDir.resolve(".dist-info.json");
        assertTrue(Files.isRegularFile(patchedPath), "missing .dist-info.json must be auto-patched on disk");
        String patchedRaw = Files.readString(patchedPath, StandardCharsets.UTF_8);
        assertFalse(patchedRaw.startsWith("\uFEFF"), "patched .dist-info.json must be BOM-free");
        var patchedJson = JsonUtils.standardMapper().readTree(patchedRaw);
        assertEquals("0.1.0-rc.3", patchedJson.path("version").asText());
        assertEquals("cli-harness", patchedJson.path("variant").asText());
        assertEquals("windows-x86_64", patchedJson.path("platform").asText());
        assertEquals("none", patchedJson.path("backendProfile").asText());
        assertEquals("cli-harness-windows-x86_64", patchedJson.path("distributionClassifier").asText());

        String refreshedManifest = Files.readString(tempDir.resolve("manifest.sha256"), StandardCharsets.UTF_8);
        assertFalse(refreshedManifest.startsWith("\uFEFF"), "refreshed manifest.sha256 must strip BOM");
        assertTrue(refreshedManifest.contains(sha256(patchedPath) + "  .dist-info.json"),
                "manifest.sha256 must record the patched .dist-info.json digest: " + refreshedManifest);
    }

    @Test
    void autoPatchesCorruptPartialAndMismatchedDistInfoJsonOnDisk(@TempDir Path tempDir) throws Exception {
        // 1. Truncated/corrupt JSON with BOM
        Path corruptDir = Files.createDirectories(tempDir.resolve("corrupt"));
        Files.createDirectories(corruptDir.resolve("lib"));
        Files.writeString(corruptDir.resolve("lib/kompile-chat-harness.jar"), "harness");
        Files.writeString(corruptDir.resolve(".version"), "0.1.0-rc.3\n");
        Files.writeString(corruptDir.resolve(".dist-info.json"), "\uFEFF{\"version\":\"0.1.0-rc.3\", broken");

        UpdateCommand.InstalledDistribution repairedCorrupt = UpdateCommand.readInstalledDistribution(
                corruptDir, "windows-x86_64", JsonUtils.standardMapper());
        assertEquals("cli-harness", repairedCorrupt.variant());
        assertEquals("cli-harness-windows-x86_64", repairedCorrupt.distributionClassifier());
        String repairedCorruptRaw = Files.readString(corruptDir.resolve(".dist-info.json"), StandardCharsets.UTF_8);
        assertFalse(repairedCorruptRaw.startsWith("\uFEFF"));
        assertEquals("cli-harness", JsonUtils.standardMapper().readTree(repairedCorruptRaw).path("variant").asText());

        // 2. Partial JSON missing variant and distributionClassifier, preserving components
        Path partialDir = Files.createDirectories(tempDir.resolve("partial"));
        Files.createDirectories(partialDir.resolve("lib"));
        Files.writeString(partialDir.resolve("lib/kompile-chat-harness.jar"), "harness");
        Files.writeString(partialDir.resolve(".dist-info.json"), """
                {
                  "version": "0.1.0-rc.3",
                  "platform": "windows-x86_64",
                  "components": {
                    "cli-harness": { "present": true }
                  }
                }
                """);

        UpdateCommand.InstalledDistribution repairedPartial = UpdateCommand.readInstalledDistribution(
                partialDir, "windows-x86_64", JsonUtils.standardMapper());
        assertEquals("0.1.0-rc.3", repairedPartial.version());
        assertEquals("cli-harness", repairedPartial.variant());
        assertEquals("cli-harness-windows-x86_64", repairedPartial.distributionClassifier());
        var partialJson = JsonUtils.standardMapper().readTree(
                Files.readString(partialDir.resolve(".dist-info.json"), StandardCharsets.UTF_8));
        assertEquals("cli-harness-windows-x86_64", partialJson.path("distributionClassifier").asText());
        assertTrue(partialJson.path("components").path("cli-harness").path("present").asBoolean(false),
                "repaired partial metadata must preserve existing components block");

        // 3. Corrupt classifier on valid variant -> healed and persisted
        Path mismatchDir = Files.createDirectories(tempDir.resolve("mismatch"));
        Files.createDirectories(mismatchDir.resolve("lib"));
        Files.writeString(mismatchDir.resolve("lib/kompile-chat-harness.jar"), "harness");
        writeMetadata(mismatchDir, "0.1.0-rc.3", "cli-harness", "windows-x86_64",
                "cuda-12.9", "stale-wrong-classifier");
        UpdateCommand.InstalledDistribution repairedMismatch = UpdateCommand.readInstalledDistribution(
                mismatchDir, "windows-x86_64", JsonUtils.standardMapper());
        assertEquals("cli-harness", repairedMismatch.variant());
        assertEquals("none", repairedMismatch.backendProfile());
        assertEquals("cli-harness-windows-x86_64", repairedMismatch.distributionClassifier());
        var mismatchJson = JsonUtils.standardMapper().readTree(
                Files.readString(mismatchDir.resolve(".dist-info.json"), StandardCharsets.UTF_8));
        assertEquals("cli-harness-windows-x86_64", mismatchJson.path("distributionClassifier").asText());
        assertEquals("none", mismatchJson.path("backendProfile").asText());
    }

    @Test
    void autoPatchesCorruptOverlayMetadataAndSkipsOrphanedCorruptOverlay(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("lib/backends/cuda-12.9"));
        Files.writeString(tempDir.resolve("lib/kompile-local-runtime.jar"), "runtime");
        Files.writeString(tempDir.resolve("lib/backends/cuda-12.9/backend.jar"), "cuda");
        Files.writeString(tempDir.resolve(".version"), "0.1.0-rc.3\n");
        // Corrupt overlay metadata for an installed overlay JAR -> must be auto-patched on disk.
        Files.writeString(tempDir.resolve(".local-runtime-dist-info.json"), "\uFEFF{ truncated");
        // Corrupt overlay metadata whose JAR is NOT installed -> must be skipped instead of crashing update.
        Files.writeString(tempDir.resolve(".model-serving-dist-info.json"), "not-json");

        List<UpdateCommand.InstalledDistribution> overlays = UpdateCommand.readInstalledOverlays(
                tempDir, "windows-x86_64", JsonUtils.standardMapper());

        assertEquals(1, overlays.size());
        UpdateCommand.InstalledDistribution runtime = overlays.get(0);
        assertEquals("local-runtime", runtime.variant());
        assertEquals("cuda-12.9", runtime.backendProfile());
        assertEquals("local-runtime-windows-x86_64-cuda-12.9", runtime.distributionClassifier());

        String patchedRaw = Files.readString(
                tempDir.resolve(".local-runtime-dist-info.json"), StandardCharsets.UTF_8);
        assertFalse(patchedRaw.startsWith("\uFEFF"));
        var patchedJson = JsonUtils.standardMapper().readTree(patchedRaw);
        assertEquals("local-runtime", patchedJson.path("variant").asText());
        assertEquals("cuda-12.9", patchedJson.path("backendProfile").asText());
        assertEquals("local-runtime-windows-x86_64-cuda-12.9", patchedJson.path("distributionClassifier").asText());

        // Fallback via BOM-prefixed .local-runtime-info.json when .local-runtime-dist-info.json is missing.
        Files.delete(tempDir.resolve(".local-runtime-dist-info.json"));
        Files.writeString(tempDir.resolve(".local-runtime-info.json"), "\uFEFF" + """
                {
                  "version": "0.1.0-rc.3",
                  "platform": "windows-x86_64",
                  "backendProfile": "cuda-12.9"
                }
                """, StandardCharsets.UTF_8);
        List<UpdateCommand.InstalledDistribution> fallbackOverlays = UpdateCommand.readInstalledOverlays(
                tempDir, "windows-x86_64", JsonUtils.standardMapper());
        assertEquals(1, fallbackOverlays.size());
        assertEquals("local-runtime-windows-x86_64-cuda-12.9", fallbackOverlays.get(0).distributionClassifier());
        assertTrue(Files.isRegularFile(tempDir.resolve(".local-runtime-dist-info.json")),
                "fallback recovery must persist .local-runtime-dist-info.json on disk");
    }

    @Test
    void readsAuthoritativeDistributionMetadata(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "1.2.3", "cuda", "linux-x86_64",
                "cuda-12.9", "cuda-linux-x86_64-cuda-12.9");

        UpdateCommand.InstalledDistribution installed = UpdateCommand.readInstalledDistribution(
                tempDir, "linux-x86_64", JsonUtils.standardMapper());

        assertEquals("1.2.3", installed.version());
        assertEquals("cuda", installed.variant());
        assertEquals("cuda-12.9", installed.backendProfile());
        assertEquals("cuda-linux-x86_64-cuda-12.9", installed.distributionClassifier());
    }

    @Test
    void refusesMissingOrCrossPlatformMetadata(@TempDir Path tempDir) throws Exception {
        assertThrows(IllegalArgumentException.class, () -> UpdateCommand.readInstalledDistribution(
                tempDir, "linux-x86_64", JsonUtils.standardMapper()));

        writeMetadata(tempDir, "1.2.3", "full", "windows-x86_64",
                "none", "full-windows-x86_64");
        IllegalArgumentException mismatch = assertThrows(IllegalArgumentException.class,
                () -> UpdateCommand.readInstalledDistribution(
                        tempDir, "linux-x86_64", JsonUtils.standardMapper()));
        assertTrue(mismatch.getMessage().contains("does not match this machine"));
    }

    @Test
    void refusesUnmanagedRuntimeEvenWhenAnotherInstallExists(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "1.0.0", "full", "linux-x86_64",
                "none", "full-linux-x86_64");
        AtomicBoolean resolved = new AtomicBoolean();
        StringWriter stderr = new StringWriter();
        UpdateCommand command = new UpdateCommand(
                () -> tempDir,
                () -> "linux-x86_64",
                () -> false,
                Map.of(),
                (installed, version, baseUrl, includePrerelease) -> {
                    resolved.set(true);
                    return artifact("2.0.0", installed.distributionClassifier(), "zip");
                },
                () -> tempDir.resolve("installer.sh"),
                (arguments, environment) -> 0,
                JsonUtils.standardMapper(),
                new PrintWriter(new StringWriter(), true),
                new PrintWriter(stderr, true));

        assertEquals(3, new CommandLine(command).execute("--check"));
        assertFalse(resolved.get());
        assertTrue(stderr.toString().contains("does not belong to a managed distribution"));
    }

    @Test
    void runtimeDistributionRootWinsOnlyWithoutExplicitOverride(@TempDir Path tempDir) {
        Path configured = tempDir.resolve("default-home");
        Path runtime = tempDir.resolve("manual distribution");

        assertEquals(runtime, UpdateCommand.selectInstallRoot(configured, false, runtime));
        assertEquals(configured, UpdateCommand.selectInstallRoot(configured, true, runtime));
        assertEquals(configured, UpdateCommand.selectInstallRoot(configured, false, null));
    }

    @Test
    void checkNeverMaterializesOrLaunchesInstaller(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "1.0.0", "full", "linux-x86_64",
                "none", "full-linux-x86_64");
        AtomicBoolean materialized = new AtomicBoolean();
        AtomicBoolean launched = new AtomicBoolean();
        StringWriter stdout = new StringWriter();
        UpdateCommand command = command(tempDir, "linux-x86_64", Map.of(),
                (installed, version, baseUrl, includePrerelease) ->
                        artifact("2.0.0", "full-linux-x86_64", "zip"),
                () -> {
                    materialized.set(true);
                    return tempDir.resolve("installer.sh");
                },
                (arguments, environment) -> {
                    launched.set(true);
                    return 0;
                },
                stdout, new StringWriter());

        int exitCode = new CommandLine(command).execute("--check");

        assertEquals(0, exitCode);
        assertFalse(materialized.get());
        assertFalse(launched.get());
        assertTrue(stdout.toString().contains("Update available: 1.0.0 -> 2.0.0"));
    }

    @Test
    void updatePreservesLaneAndSanitizesInstallerEnvironment(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "1.0.0", "cuda", "linux-x86_64",
                "cuda-12.9", "cuda-linux-x86_64-cuda-12.9");
        Path installer = Files.writeString(tempDir.resolve("installer.sh"), "#!/bin/sh\n");
        AtomicReference<List<String>> launchedCommand = new AtomicReference<>();
        AtomicReference<Map<String, String>> launchedEnvironment = new AtomicReference<>();
        Map<String, String> environment = new HashMap<>();
        environment.put("PATH", "/usr/bin");
        environment.put("KOMPILE_VARIANT", "full");
        environment.put("KOMPILE_BACKEND_PROFILE", "cpu");
        environment.put("KOMPILE_DEV", "1");
        environment.put("KOMPILE_MODIFY_PATH", "1");
        environment.put("KOMPILE_UPDATE_TEST_FAIL_AFTER", "1");
        environment.put("KOMPILE_BASH", "/bin/bash");

        UpdateCommand command = command(tempDir, "linux-x86_64", environment,
                (installed, version, baseUrl, includePrerelease) -> artifact("2.0.0",
                        installed.distributionClassifier(), "zip"),
                () -> installer,
                (arguments, childEnvironment) -> {
                    launchedCommand.set(arguments);
                    launchedEnvironment.set(childEnvironment);
                    return 0;
                },
                new StringWriter(), new StringWriter());

        int exitCode = new CommandLine(command).execute("--version", "2.0.0", "--verbose");

        assertEquals(0, exitCode);
        List<String> arguments = launchedCommand.get();
        assertEquals("/bin/bash", arguments.get(0));
        assertContainsPair(arguments, "--variant", "cuda");
        assertContainsPair(arguments, "--backend-profile", "cuda-12.9");
        assertContainsPair(arguments, "--distribution-classifier", "cuda-linux-x86_64-cuda-12.9");
        assertContainsPair(arguments, "--dir", tempDir.toAbsolutePath().normalize().toString());
        assertContainsPair(arguments, "--version", "2.0.0");
        assertTrue(arguments.contains("--update"));
        assertTrue(arguments.contains("--verbose"));

        Map<String, String> childEnvironment = launchedEnvironment.get();
        assertEquals("/usr/bin", childEnvironment.get("PATH"));
        assertEquals("0", childEnvironment.get("KOMPILE_DEV"));
        assertEquals("0", childEnvironment.get("KOMPILE_MODIFY_PATH"));
        assertEquals(tempDir.toAbsolutePath().normalize().toString(),
                childEnvironment.get("KOMPILE_INSTALL_DIR"));
        assertFalse(childEnvironment.containsKey("KOMPILE_VARIANT"));
        assertFalse(childEnvironment.containsKey("KOMPILE_BACKEND_PROFILE"));
        assertFalse(childEnvironment.containsKey("KOMPILE_UPDATE_TEST_FAIL_AFTER"));
    }

    @Test
    void windowsLegacyBashFallbackRefusesWithoutLaunchingInstaller(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "1.0.0", "cli-only", "windows-x86_64",
                "none", "cli-only-windows-x86_64");
        AtomicBoolean launched = new AtomicBoolean();
        StringWriter stderr = new StringWriter();
        UpdateCommand command = new UpdateCommand(
                () -> tempDir,
                () -> "windows-x86_64",
                () -> true,
                Map.of(),
                (installed, version, baseUrl, includePrerelease) -> artifact("2.0.0",
                        installed.distributionClassifier(), "zip"),
                () -> tempDir.resolve("installer.sh"),
                (arguments, environment) -> {
                    launched.set(true);
                    return 0;
                },
                JsonUtils.standardMapper(),
                new PrintWriter(new StringWriter(), true),
                new PrintWriter(stderr, true));

        assertEquals(3, new CommandLine(command).execute("--version", "2.0.0"));
        assertFalse(launched.get());
        assertTrue(stderr.toString().contains("built-in Java updater"));
    }

    @Test
    void windowsApplyUsesJavaApplierAndRunsOverlaysBeforeBase(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "1.0.0", "cli-only", "windows-x86_64",
                "none", "cli-only-windows-x86_64");
        Files.writeString(tempDir.resolve(".local-runtime-dist-info.json"), """
                {
                  "version": "1.0.0",
                  "variant": "local-runtime",
                  "platform": "windows-x86_64",
                  "backendProfile": "cpu",
                  "distributionClassifier": "local-runtime-windows-x86_64"
                }
                """);

        List<String> appliedOrder = new ArrayList<>();
        StringWriter stdout = new StringWriter();
        StringWriter stderr = new StringWriter();
        UpdateCommand command = new UpdateCommand(
                () -> tempDir,
                () -> "windows-x86_64",
                () -> true,
                Map.of(),
                (installed, version, baseUrl, includePrerelease) -> artifact("2.0.0",
                        installed.distributionClassifier(), "zip"),
                null,
                null,
                (target, art, overlay, force, verbose, out, err) -> {
                    appliedOrder.add((overlay ? "overlay:" : "base:") + target.variant() + "@" + art.version());
                    return 0;
                },
                JsonUtils.standardMapper(),
                new PrintWriter(stdout, true),
                new PrintWriter(stderr, true),
                tempDir.resolve("config/update.json"),
                tempDir.resolve("cache/update-check.json"));

        assertEquals(0, new CommandLine(command).execute("--version", "2.0.0"));
        assertEquals(List.of("overlay:local-runtime@2.0.0", "base:cli-only@2.0.0"), appliedOrder);
        assertTrue(stdout.toString().contains("applying automatically as Kompile exits"), stdout.toString());
        assertTrue(stderr.toString().isBlank(), stderr.toString());
    }

    @Test
    void customBaseRequiresAnExplicitVersion(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "1.0.0", "full", "linux-x86_64",
                "none", "full-linux-x86_64");
        AtomicBoolean resolved = new AtomicBoolean();
        StringWriter stderr = new StringWriter();
        UpdateCommand command = command(tempDir, "linux-x86_64", Map.of(),
                (installed, version, baseUrl, includePrerelease) -> {
                    resolved.set(true);
                    return artifact("2.0.0", installed.distributionClassifier(), "zip");
                },
                () -> tempDir.resolve("installer.sh"),
                (arguments, environment) -> 0,
                new StringWriter(), stderr);

        assertEquals(2, new CommandLine(command).execute("--url", tempDir.toUri().toString()));
        assertFalse(resolved.get());
        assertTrue(stderr.toString().contains("requires --version"));
    }

    @Test
    void githubResolverSkipsNonProductReleaseAndUsesChecksummedZipFallback(@TempDir Path tempDir)
            throws Exception {
        UpdateCommand.InstalledDistribution installed = new UpdateCommand.InstalledDistribution(
                tempDir, "1.0.0", "full", "linux-x86_64", "none", "full-linux-x86_64");
        String response = """
                [
                  {"tag_name":"opennlp","draft":false,"assets":[
                    {"name":"model.sdz","browser_download_url":"https://example.test/model.sdz"}
                  ]},
                  {"tag_name":"v2.0.0","draft":false,"prerelease":false,"assets":[
                    {"name":"kompile-dist-2.0.0-full-linux-x86_64.zip",
                     "browser_download_url":"https://example.test/kompile.zip"},
                    {"name":"kompile-dist-2.0.0-full-linux-x86_64.zip.sha256",
                     "browser_download_url":"https://example.test/kompile.zip.sha256"}
                  ]}
                ]
                """;
        UpdateCommand.DefaultReleaseResolver resolver = new UpdateCommand.DefaultReleaseResolver(
                uri -> response, JsonUtils.standardMapper());

        UpdateCommand.ReleaseArtifact artifact = resolver.resolve(installed, null, null, true);

        assertEquals("2.0.0", artifact.version());
        assertTrue(artifact.archiveName().endsWith(".zip"));
        assertEquals("https://example.test/kompile.zip", artifact.archiveUri().toString());
    }

    @Test
    void githubResolverRequiresPrereleaseOptIn(@TempDir Path tempDir) throws Exception {
        UpdateCommand.InstalledDistribution installed = new UpdateCommand.InstalledDistribution(
                tempDir, "1.0.0", "full", "linux-x86_64", "none", "full-linux-x86_64");
        String response = """
                [{"tag_name":"v2.0.0","draft":false,"prerelease":true,"assets":[
                  {"name":"kompile-dist-2.0.0-full-linux-x86_64.zip",
                   "browser_download_url":"https://example.test/kompile.zip"},
                  {"name":"kompile-dist-2.0.0-full-linux-x86_64.zip.sha256",
                   "browser_download_url":"https://example.test/kompile.zip.sha256"}
                ]}]
                """;
        UpdateCommand.DefaultReleaseResolver resolver = new UpdateCommand.DefaultReleaseResolver(
                uri -> response, JsonUtils.standardMapper());

        assertThrows(IOException.class, () -> resolver.resolve(installed, null, null, false));
        assertEquals("2.0.0", resolver.resolve(installed, null, null, true).version());
    }

    @Test
    void implicitUpdateNeverDowngrades(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "3.0.0", "full", "linux-x86_64",
                "none", "full-linux-x86_64");
        AtomicBoolean materialized = new AtomicBoolean();
        StringWriter stdout = new StringWriter();
        UpdateCommand command = command(tempDir, "linux-x86_64", Map.of(),
                (installed, version, baseUrl, includePrerelease) ->
                        artifact("2.0.0", installed.distributionClassifier(), "zip"),
                () -> {
                    materialized.set(true);
                    return tempDir.resolve("installer.sh");
                },
                (arguments, environment) -> 0,
                stdout, new StringWriter());

        assertEquals(0, new CommandLine(command).execute());
        assertFalse(materialized.get());
        assertTrue(stdout.toString().contains("No newer compatible release"));
        assertTrue(UpdateCommand.compareVersions("2.0.0", "1.9.9") > 0);
        assertEquals(0, UpdateCommand.compareVersions("2.0", "2.0.0"));
        assertTrue(UpdateCommand.compareVersions("2.0.0-rc.10", "2.0.0-rc.2") > 0);
        assertTrue(UpdateCommand.compareVersions("2.0.0", "2.0.0-rc.10") > 0);
    }

    @Test
    void forceReinstallsImplicitCurrentVersion(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "2.0.0", "full", "linux-x86_64",
                "none", "full-linux-x86_64");
        Path installer = Files.writeString(tempDir.resolve("installer.sh"), "#!/bin/sh\n");
        AtomicBoolean launched = new AtomicBoolean();
        UpdateCommand command = command(tempDir, "linux-x86_64", Map.of(),
                (installed, version, baseUrl, includePrerelease) ->
                        artifact("2.0.0", installed.distributionClassifier(), "zip"),
                () -> installer,
                (arguments, environment) -> {
                    launched.set(true);
                    return 0;
                },
                new StringWriter(), new StringWriter());

        assertEquals(0, new CommandLine(command).execute("--force"));
        assertTrue(launched.get());
    }

    @Test
    void githubResolverChoosesHighestCompatibleVersionNotApiOrder(@TempDir Path tempDir)
            throws Exception {
        UpdateCommand.InstalledDistribution installed = new UpdateCommand.InstalledDistribution(
                tempDir, "1.0.0", "full", "linux-x86_64", "none", "full-linux-x86_64");
        String response = """
                [
                  {"tag_name":"v1.5.0","draft":false,"prerelease":false,"assets":[
                    {"name":"kompile-dist-1.5.0-full-linux-x86_64.zip","browser_download_url":"https://example.test/1.5.zip"},
                    {"name":"kompile-dist-1.5.0-full-linux-x86_64.zip.sha256","browser_download_url":"https://example.test/1.5.zip.sha256"}
                  ]},
                  {"tag_name":"v2.0.0","draft":false,"prerelease":false,"assets":[
                    {"name":"kompile-dist-2.0.0-full-linux-x86_64.zip","browser_download_url":"https://example.test/2.0.zip"},
                    {"name":"kompile-dist-2.0.0-full-linux-x86_64.zip.sha256","browser_download_url":"https://example.test/2.0.zip.sha256"}
                  ]}
                ]
                """;
        UpdateCommand.DefaultReleaseResolver resolver = new UpdateCommand.DefaultReleaseResolver(
                uri -> response, JsonUtils.standardMapper());

        assertEquals("2.0.0", resolver.resolve(installed, null, null, false).version());
    }

    @Test
    void customFileBaseRequiresArchiveAndChecksum(@TempDir Path tempDir) throws Exception {
        UpdateCommand.InstalledDistribution installed = new UpdateCommand.InstalledDistribution(
                tempDir, "1.0.0", "full", "linux-x86_64", "none", "full-linux-x86_64");
        String name = "kompile-dist-2.0.0-full-linux-x86_64.zip";
        Files.writeString(tempDir.resolve(name), "archive");
        Files.writeString(tempDir.resolve(name + ".sha256"), "checksum");
        UpdateCommand.DefaultReleaseResolver resolver = new UpdateCommand.DefaultReleaseResolver(
                uri -> {
                    throw new AssertionError("custom file resolution must not call GitHub");
                }, JsonUtils.standardMapper());

        UpdateCommand.ReleaseArtifact artifact = resolver.resolve(
                installed, "2.0.0", tempDir.toUri().toString(), false);

        assertEquals(name, artifact.archiveName());
        assertEquals(tempDir.resolve(name).toUri(), artifact.archiveUri());
        assertThrows(IllegalArgumentException.class, () -> resolver.resolve(
                installed, "2.0.0", "http://example.test/releases", false));
    }

    @Test
    void bundledInstallerAndNativeResourceMetadataArePresent() throws Exception {
        ClassLoader loader = UpdateCommand.class.getClassLoader();
        try (InputStream installer = loader.getResourceAsStream(UpdateCommand.INSTALLER_RESOURCE)) {
            assertNotNull(installer, "canonical install.sh must be bundled in the CLI");
            assertTrue(new String(installer.readAllBytes(), StandardCharsets.UTF_8)
                    .contains("Kompile Installer"));
        }
        try (InputStream config = loader.getResourceAsStream(
                "META-INF/native-image/ai.kompile/kompile-cli/resource-config.json")) {
            assertNotNull(config);
            assertTrue(new String(config.readAllBytes(), StandardCharsets.UTF_8)
                    .contains("installer/install\\\\.sh"));
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void offlineInstallerUpdatePromotesPayloadAndPreservesState(@TempDir Path tempDir) throws Exception {
        Path install = tempDir.resolve("installed root");
        createOldInstall(install);
        Path archive = createDistributionArchive(tempDir.resolve("release mirror"),
                "2.0.0", "new-cli\n");
        writeChecksum(archive, sha256(archive));

        ProcessResult result = runInstaller(install, archive, archive.resolveSibling(
                archive.getFileName() + ".sha256"));

        assertEquals(0, result.exitCode(), result.output());
        assertEquals("new-cli\n", Files.readString(install.resolve("bin/kompile")));
        assertFalse(Files.exists(install.resolve("lib/stale.jar")));
        assertFalse(Files.exists(install.resolve("lib/.boot-inf-extracted")));
        assertEquals("unmanaged\n", Files.readString(install.resolve("bin/git-xet")));
        assertEquals("legacy-user-file\n",
                Files.readString(install.resolve("bin/kompile-app-main.jar")));
        assertEquals("{\"mcpServers\":{\"user\":{}}}\n",
                Files.readString(install.resolve("data/mcp-config.json")));
        assertEquals("2.0.0\n", Files.readString(install.resolve(".version")));
        assertFalse(Files.exists(install.resolve(".update.lock")));
        assertFalse(Files.readString(install.resolve("manifest.sha256"))
                .contains("data/mcp-config.json"));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void checksumFailureLeavesExistingInstallUntouched(@TempDir Path tempDir) throws Exception {
        Path install = tempDir.resolve("installed");
        createOldInstall(install);
        Path archive = createDistributionArchive(tempDir, "2.0.0", "new-cli\n");
        Path checksum = archive.resolveSibling(archive.getFileName() + ".sha256");
        Files.writeString(checksum, "0".repeat(64) + "  " + archive.getFileName() + "\n");

        ProcessResult result = runInstaller(install, archive, checksum);

        assertTrue(result.exitCode() != 0, result.output());
        assertEquals("old-cli\n", Files.readString(install.resolve("bin/kompile")));
        assertTrue(Files.exists(install.resolve("lib/stale.jar")));
        assertEquals("1.0.0\n", Files.readString(install.resolve(".version")));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void promotionFailureRollsBackAndRemovesUpdateLock(@TempDir Path tempDir) throws Exception {
        Path install = tempDir.resolve("installed");
        createOldInstall(install);
        Path archive = createDistributionArchive(tempDir, "2.0.0", "new-cli\n");
        Path checksum = archive.resolveSibling(archive.getFileName() + ".sha256");
        writeChecksum(archive, sha256(archive));

        ProcessResult result = runInstaller(install, archive, checksum,
                Map.of("KOMPILE_UPDATE_TEST_FAIL_AFTER", "1"));

        assertTrue(result.exitCode() != 0, result.output());
        assertTrue(result.output().contains("Previous managed payload restored"), result.output());
        assertEquals("old-cli\n", Files.readString(install.resolve("bin/kompile")));
        assertTrue(Files.exists(install.resolve("lib/stale.jar")));
        assertEquals("1.0.0\n", Files.readString(install.resolve(".version")));
        assertFalse(Files.exists(install.resolve(".update.lock")));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void activeUpdateLockPreventsConcurrentMutation(@TempDir Path tempDir) throws Exception {
        Path install = tempDir.resolve("installed");
        createOldInstall(install);
        Files.createDirectories(install.resolve(".update.lock"));
        Path archive = createDistributionArchive(tempDir, "2.0.0", "new-cli\n");
        Path checksum = archive.resolveSibling(archive.getFileName() + ".sha256");
        writeChecksum(archive, sha256(archive));

        ProcessResult result = runInstaller(install, archive, checksum);

        assertTrue(result.exitCode() != 0, result.output());
        assertTrue(result.output().contains("Another update is active"), result.output());
        assertEquals("old-cli\n", Files.readString(install.resolve("bin/kompile")));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void traversalArchiveIsRejectedBeforeMutation(@TempDir Path tempDir) throws Exception {
        Path install = tempDir.resolve("installed");
        createOldInstall(install);
        Path archive = tempDir.resolve("kompile-dist-2.0.0-full-linux-x86_64.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("kompile/../escaped"));
            zip.write("escape".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Path checksum = archive.resolveSibling(archive.getFileName() + ".sha256");
        writeChecksum(archive, sha256(archive));

        ProcessResult result = runInstaller(install, archive, checksum);

        assertTrue(result.exitCode() != 0, result.output());
        assertTrue(result.output().contains("Unsafe archive entry"), result.output());
        assertEquals("old-cli\n", Files.readString(install.resolve("bin/kompile")));
        assertFalse(Files.exists(tempDir.resolve("escaped")));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void symbolicLinkArchiveIsRejectedBeforeExtraction(@TempDir Path tempDir) throws Exception {
        Path install = tempDir.resolve("installed");
        createOldInstall(install);
        Path archiveRoot = Files.createDirectories(tempDir.resolve("kompile"));
        Files.createSymbolicLink(archiveRoot.resolve("link"), Path.of("../../escaped"));
        Path archive = tempDir.resolve("kompile-dist-2.0.0-full-linux-x86_64.zip");
        Process zip;
        try {
            zip = new ProcessBuilder("zip", "-y", "-q", archive.toString(), "kompile/link")
                    .directory(tempDir.toFile())
                    .start();
        } catch (IOException unavailable) {
            Assumptions.assumeTrue(false, "zip command is unavailable");
            return;
        }
        Assumptions.assumeTrue(zip.waitFor(10, TimeUnit.SECONDS) && zip.exitValue() == 0,
                "zip command cannot create symbolic-link fixtures");
        Path checksum = archive.resolveSibling(archive.getFileName() + ".sha256");
        writeChecksum(archive, sha256(archive));

        ProcessResult result = runInstaller(install, archive, checksum);

        assertTrue(result.exitCode() != 0, result.output());
        assertTrue(result.output().contains("symbolic link"), result.output());
        assertEquals("old-cli\n", Files.readString(install.resolve("bin/kompile")));
        assertFalse(Files.exists(tempDir.resolve("escaped")));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void symbolicLinkParentInInstalledRootIsRejectedBeforeMutation(@TempDir Path tempDir)
            throws Exception {
        Path install = tempDir.resolve("installed");
        createOldInstall(install);
        Path externalBin = tempDir.resolve("external-bin");
        Files.move(install.resolve("bin"), externalBin);
        Files.createSymbolicLink(install.resolve("bin"), externalBin);
        Path archive = createDistributionArchive(tempDir.resolve("mirror"),
                "2.0.0", "new-cli\n");
        Path checksum = archive.resolveSibling(archive.getFileName() + ".sha256");
        writeChecksum(archive, sha256(archive));

        ProcessResult result = runInstaller(install, archive, checksum);

        assertTrue(result.exitCode() != 0, result.output());
        assertTrue(result.output().contains("symbolic-link directory"), result.output());
        assertEquals("old-cli\n", Files.readString(externalBin.resolve("kompile")));
        assertEquals("1.0.0\n", Files.readString(install.resolve(".version")));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void installerLatestDiscoveryIgnoresModelReleaseAndUsesZipFallback(@TempDir Path tempDir)
            throws Exception {
        Path archive = createDistributionArchive(tempDir, "2.0.0", "new-cli\n");
        writeChecksum(archive, sha256(archive));
        Path fakeBin = Files.createDirectories(tempDir.resolve("fake-bin"));
        Path fakeCurl = fakeBin.resolve("curl");
        Files.writeString(fakeCurl, """
                #!/usr/bin/env bash
                set -eu
                output=""
                head_request=false
                url=""
                while [ "$#" -gt 0 ]; do
                  case "$1" in
                    -o) output="$2"; shift 2 ;;
                    --head) head_request=true; shift ;;
                    -*) shift ;;
                    *) url="$1"; shift ;;
                  esac
                done
                case "$url" in
                  *"/releases?per_page=100") printf '%s\\n' "$FAKE_RELEASES_JSON"; exit 0 ;;
                esac
                source_path="${url#file://}"
                if [ "$head_request" = true ]; then
                  [ -f "$source_path" ]
                  exit
                fi
                cp "$source_path" "$output"
                """);
        assertTrue(fakeCurl.toFile().setExecutable(true));

        Path install = tempDir.resolve("fresh-install");
        ProcessBuilder builder = new ProcessBuilder(
                "bash", findRepositoryFile("install.sh").toString(),
                "--variant", "full",
                "--dir", install.toString(),
                "--url", tempDir.toUri().toString());
        builder.redirectErrorStream(true);
        builder.environment().put("PATH", fakeBin + ":" + System.getenv("PATH"));
        builder.environment().put("KOMPILE_MODIFY_PATH", "0");
        builder.environment().put("FAKE_RELEASES_JSON", """
                [
                  {"tag_name": "opennlp"},
                  {"tag_name": "v2.0.0"}
                ]
                """);
        Process process = builder.start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "installer latest check timed out");
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertEquals(0, process.exitValue(), output);
        assertTrue(output.contains("Version:   2.0.0"), output);
        assertTrue(output.contains("kompile-dist-2.0.0-full-linux-x86_64.zip"), output);
        assertEquals("2.0.0\n", Files.readString(install.resolve(".version")));
    }

    @Test
    void customFileBaseProducesCanonicalTripleSlashFileUris(@TempDir Path tempDir) throws Exception {
        UpdateCommand.InstalledDistribution installed = new UpdateCommand.InstalledDistribution(
                tempDir, "1.0.0", "cli-harness", "any", "none", "cli-harness-any");
        String name = "kompile-dist-2.0.0-cli-harness-any.zip";
        Files.writeString(tempDir.resolve(name), "archive");
        Files.writeString(tempDir.resolve(name + ".sha256"), "checksum");
        UpdateCommand.DefaultReleaseResolver resolver = new UpdateCommand.DefaultReleaseResolver(
                uri -> {
                    throw new AssertionError("custom file resolution must not call GitHub");
                }, JsonUtils.standardMapper());

        UpdateCommand.ReleaseArtifact artifact = resolver.resolve(
                installed, "2.0.0", tempDir.toUri().toString(), false);

        assertTrue(artifact.archiveUri().toString().startsWith("file:///"),
                "expected canonical file:/// URI, got: " + artifact.archiveUri());
        assertTrue(artifact.checksumUri().toString().startsWith("file:///"),
                "expected canonical file:/// URI, got: " + artifact.checksumUri());
        assertEquals("file:///tmp/example.zip",
                UpdateCommand.formatInstallerUri(URI.create("file:/tmp/example.zip")));
    }

    @Test
    void githubResolverHintsPrereleaseWhenOnlyPrereleaseMatches(@TempDir Path tempDir) throws Exception {
        UpdateCommand.InstalledDistribution installed = new UpdateCommand.InstalledDistribution(
                tempDir, "0.1.0-alpha.1", "cli-harness", "any", "none", "cli-harness-any");
        String response = """
                [{"tag_name":"v0.1.0-rc.2","draft":false,"prerelease":true,"assets":[
                  {"name":"kompile-dist-0.1.0-rc.2-cli-harness-any.zip",
                   "browser_download_url":"https://example.test/harness.zip"},
                  {"name":"kompile-dist-0.1.0-rc.2-cli-harness-any.zip.sha256",
                   "browser_download_url":"https://example.test/harness.zip.sha256"}
                ]}]
                """;
        UpdateCommand.DefaultReleaseResolver resolver = new UpdateCommand.DefaultReleaseResolver(
                uri -> response, JsonUtils.standardMapper());

        IOException err = assertThrows(IOException.class,
                () -> resolver.resolve(installed, null, null, false));
        assertTrue(err.getMessage().contains("0.1.0-rc.2"), err.getMessage());
        assertTrue(err.getMessage().contains("--prerelease"), err.getMessage());
        assertEquals("0.1.0-rc.2", resolver.resolve(installed, null, null, true).version());
    }

    @Test
    void githubAuthTokenAttachedOnlyForGithubApi() {
        assertEquals("tok-a", UpdateCommand.JdkTransport.githubToken(
                Map.of("GITHUB_TOKEN", "tok-a", "GH_TOKEN", "tok-b")));
        assertEquals("tok-b", UpdateCommand.JdkTransport.githubToken(
                Map.of("GH_TOKEN", "tok-b")));
        assertTrue(UpdateCommand.JdkTransport.shouldAttachGithubAuth(
                URI.create("https://api.github.com/repos/GetKompile/kompile/releases"), "tok"));
        assertFalse(UpdateCommand.JdkTransport.shouldAttachGithubAuth(
                URI.create("https://mirror.example.com/releases"), "tok"));
        assertFalse(UpdateCommand.JdkTransport.shouldAttachGithubAuth(
                URI.create("http://api.github.com/repos/GetKompile/kompile/releases"), "tok"));
        assertFalse(UpdateCommand.JdkTransport.shouldAttachGithubAuth(
                URI.create("https://api.github.com/repos/GetKompile/kompile/releases"), ""));
    }

    @Test
    void cliHarnessUpdateIgnoresOverlaidLocalRuntimeBackendProfile(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "1.0.0", "cli-harness", "any", "cuda-12.9", "cli-harness-any");

        UpdateCommand.InstalledDistribution installed = UpdateCommand.readInstalledDistribution(
                tempDir, "linux-x86_64", JsonUtils.standardMapper());

        assertEquals("cli-harness", installed.variant());
        assertEquals("any", installed.platform());
        assertEquals("none", installed.backendProfile());
        assertEquals("cli-harness-any", installed.distributionClassifier());
    }

    @Test
    void cliHarnessUpdateHealsBackendSuffixedDistributionClassifier(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "0.1.0-SNAPSHOT", "cli-harness", "linux-arm64",
                "cuda-13.1", "cli-harness-linux-arm64-cuda-13.1");

        UpdateCommand.InstalledDistribution installed = UpdateCommand.readInstalledDistribution(
                tempDir, "linux-arm64", JsonUtils.standardMapper());

        assertEquals("cli-harness", installed.variant());
        assertEquals("linux-arm64", installed.platform());
        assertEquals("none", installed.backendProfile());
        assertEquals("cli-harness-linux-arm64", installed.distributionClassifier());
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void endToEndCliHarnessUpdateViaFileMirrorPreservesLocalRuntimeOverlay(@TempDir Path tempDir)
            throws Exception {
        Path install = tempDir.resolve("harness-install");
        Files.createDirectories(install.resolve("bin"));
        Files.createDirectories(install.resolve("lib"));
        Files.writeString(install.resolve("bin/kompile"), "#!/usr/bin/env bash\necho v1\n");
        Files.writeString(install.resolve("lib/kompile-cli.jar"), "old-cli-jar");
        Files.writeString(install.resolve(".version"), "1.0.0\n");
        Files.writeString(install.resolve(".variant"), "cli-harness\n");
        writeMetadata(install, "1.0.0", "cli-harness", "any", "none", "cli-harness-any");
        writeManifest(install, install.resolve("manifest.sha256"), List.of(
                "bin/kompile", "lib/kompile-cli.jar", ".version", ".variant", ".dist-info.json"));

        // Simulate a local-runtime companion installed onto cli-harness (which updates .dist-info.json
        // and refreshes manifest.sha256).
        Files.writeString(install.resolve("lib/kompile-local-runtime.jar"), "local-runtime-jar");
        Files.createDirectories(install.resolve("lib/backends/cuda-12.9"));
        Files.writeString(install.resolve("lib/backends/cuda-12.9/nd4j-cuda-12.9.jar"), "cuda-jar");
        InstallLocalRuntime.recordLocalRuntimeMetadata(install, "cuda-12.9", "local-runtime.zip", 2);

        // Build a v2.0.0 cli-harness-any release archive in a local file:// mirror.
        Path mirror = Files.createDirectories(tempDir.resolve("mirror"));
        Path stage = tempDir.resolve("v2-stage");
        Files.createDirectories(stage.resolve("bin"));
        Files.createDirectories(stage.resolve("lib"));
        Files.writeString(stage.resolve("bin/kompile"), "#!/usr/bin/env bash\necho v2\n");
        Files.writeString(stage.resolve("lib/kompile-cli.jar"), "new-cli-jar");
        Files.writeString(stage.resolve(".version"), "2.0.0\n");
        Files.writeString(stage.resolve(".variant"), "cli-harness\n");
        writeMetadata(stage, "2.0.0", "cli-harness", "any", "none", "cli-harness-any");
        writeManifest(stage, stage.resolve("manifest.sha256"), List.of(
                "bin/kompile", "lib/kompile-cli.jar", ".version", ".variant", ".dist-info.json"));

        Path archive = mirror.resolve("kompile-dist-2.0.0-cli-harness-any.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("kompile-dist-2.0.0-cli-harness-any/"));
            zip.closeEntry();
            try (var paths = Files.walk(stage)) {
                for (Path path : paths.sorted().toList()) {
                    if (path.equals(stage) || Files.isDirectory(path)) continue;
                    String relative = stage.relativize(path).toString().replace('\\', '/');
                    zip.putNextEntry(new ZipEntry("kompile-dist-2.0.0-cli-harness-any/" + relative));
                    Files.copy(path, zip);
                    zip.closeEntry();
                }
            }
        }
        writeChecksum(archive, sha256(archive));

        // Run UpdateCommand with real DefaultReleaseResolver AND real install.sh --update (no --force!).
        StringWriter stdout = new StringWriter();
        StringWriter stderr = new StringWriter();
        StringWriter installerOut = new StringWriter();
        UpdateCommand command = new UpdateCommand(
                () -> install,
                () -> "linux-x86_64",
                () -> true,
                System.getenv(),
                new UpdateCommand.DefaultReleaseResolver(
                        uri -> {
                            throw new AssertionError("file mirror must not call GitHub");
                        },
                        JsonUtils.standardMapper()),
                () -> {
                    Path copy = tempDir.resolve("materialized-install.sh");
                    Files.copy(findRepositoryFile("install.sh"), copy,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    return copy;
                },
                (cmd, env) -> {
                    ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
                    pb.environment().clear();
                    pb.environment().putAll(env);
                    Process proc = pb.start();
                    assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "installer update timed out");
                    installerOut.write(new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                    return proc.exitValue();
                },
                JsonUtils.standardMapper(),
                new PrintWriter(stdout, true),
                new PrintWriter(stderr, true));

        int exitCode = new CommandLine(command).execute(
                "--url", mirror.toUri().toString(), "--version", "2.0.0");

        assertEquals(0, exitCode, "stdout=" + stdout + "\nstderr=" + stderr + "\ninstaller=" + installerOut);
        assertEquals("2.0.0\n", Files.readString(install.resolve(".version")));
        assertEquals("new-cli-jar", Files.readString(install.resolve("lib/kompile-cli.jar")));
        assertTrue(Files.isExecutable(install.resolve("bin/kompile")));
        // Overlaid local-runtime companion must remain intact across cli-harness updates.
        assertEquals("local-runtime-jar", Files.readString(install.resolve("lib/kompile-local-runtime.jar")));
        assertEquals("cuda-jar", Files.readString(install.resolve("lib/backends/cuda-12.9/nd4j-cuda-12.9.jar")));
        assertTrue(Files.isRegularFile(install.resolve(InstallLocalRuntime.LOCAL_RUNTIME_INFO_FILE)));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void localRuntimeShellOverlayPreservesBaseManifestAndSurvivesUpdate(@TempDir Path tempDir)
            throws Exception {
        Path mirror = Files.createDirectories(tempDir.resolve("mirror"));
        Path install = tempDir.resolve("install");
        Path installer = findRepositoryFile("install.sh");

        // 1. Create cli-harness-any v1.0.0, local-runtime v1.0.0, and cli-harness-any v2.0.0 archives.
        Path harnessV1 = createHarnessArchive(tempDir.resolve("h1"), mirror, "1.0.0", "cli-v1");
        Path harnessV2 = createHarnessArchive(tempDir.resolve("h2"), mirror, "2.0.0", "cli-v2");
        Path rtStage = tempDir.resolve("rt");
        Files.createDirectories(rtStage.resolve("lib/backends/cpu"));
        Files.writeString(rtStage.resolve("lib/kompile-local-runtime.jar"), "rt-jar");
        Files.writeString(rtStage.resolve("lib/backends/cpu/nd4j-cpu.jar"), "cpu-jar");
        Files.writeString(rtStage.resolve(".version"), "1.0.0\n");
        Files.writeString(rtStage.resolve(".variant"), "local-runtime\n");
        writeMetadata(rtStage, "1.0.0", "local-runtime", "linux-x86_64", "cpu", "local-runtime-linux-x86_64");
        writeManifest(rtStage, rtStage.resolve("manifest.sha256"), List.of(
                "lib/kompile-local-runtime.jar", "lib/backends/cpu/nd4j-cpu.jar",
                ".version", ".variant", ".dist-info.json"));
        Path rtArchive = zipStage(rtStage, mirror, "kompile-dist-1.0.0-local-runtime-linux-x86_64");
        writeChecksum(harnessV1, sha256(harnessV1));
        writeChecksum(harnessV2, sha256(harnessV2));
        writeChecksum(rtArchive, sha256(rtArchive));

        // 2. Fresh-install cli-harness v1.0.0.
        ProcessResult installRes = runScript(
                "bash", installer.toString(),
                "--variant", "cli-harness",
                "--version", "1.0.0",
                "--url", mirror.toUri().toString(),
                "--dir", install.toString());
        assertEquals(0, installRes.exitCode(), installRes.output());

        // 3. Overlay local-runtime via install.sh --variant local-runtime.
        ProcessResult overlayRes = runScript(
                "bash", installer.toString(),
                "--variant", "local-runtime",
                "--backend-profile", "cpu",
                "--version", "1.0.0",
                "--url", mirror.toUri().toString(),
                "--dir", install.toString());
        assertEquals(0, overlayRes.exitCode(), overlayRes.output());
        assertEquals("1.0.0\n", Files.readString(install.resolve(".version")));
        assertEquals("cli-harness\n", Files.readString(install.resolve(".variant")));
        assertTrue(Files.isRegularFile(install.resolve(".local-runtime-manifest.sha256")));
        assertTrue(Files.isRegularFile(install.resolve(".local-runtime-dist-info.json")));

        // 4. Update cli-harness from 1.0.0 to 2.0.0 WITHOUT --force.
        ProcessResult updateRes = runScript(
                "bash", installer.toString(),
                "--update",
                "--variant", "cli-harness",
                "--distribution-classifier", "cli-harness-any",
                "--version", "2.0.0",
                "--dir", install.toString(),
                "--archive-url", harnessV2.toUri().toString(),
                "--checksum-url", harnessV2.resolveSibling(harnessV2.getFileName() + ".sha256").toUri().toString());
        assertEquals(0, updateRes.exitCode(), updateRes.output());
        assertEquals("2.0.0\n", Files.readString(install.resolve(".version")));
        assertEquals("cli-v2", Files.readString(install.resolve("lib/kompile-cli.jar")));
        // local-runtime overlay files survive the update intact.
        assertEquals("rt-jar", Files.readString(install.resolve("lib/kompile-local-runtime.jar")));
        assertEquals("cpu-jar", Files.readString(install.resolve("lib/backends/cpu/nd4j-cpu.jar")));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void zeroFlagInstallerAutoSelectsCliHarnessAndConfiguresPathIdempotently(@TempDir Path tempDir)
            throws Exception {
        Path mirror = Files.createDirectories(tempDir.resolve("mirror"));
        Path fakeHome = Files.createDirectories(tempDir.resolve("home"));
        Path bashrc = Files.writeString(fakeHome.resolve(".bashrc"), "# existing\n");
        Path install = fakeHome.resolve(".kompile");
        Path installer = findRepositoryFile("install.sh");

        Path harnessAny = createHarnessArchive(tempDir.resolve("h-any"), mirror, "1.0.0", "cli-any");
        writeChecksum(harnessAny, sha256(harnessAny));

        // Zero --variant flag: auto-selects cli-harness (falling back to cli-harness-any)
        // and idempotently adds bin/ to PATH in the shell profile.
        for (int attempt = 0; attempt < 2; attempt++) {
            ProcessBuilder pb = new ProcessBuilder(
                    "bash", installer.toString(),
                    "--version", "1.0.0",
                    "--url", mirror.toUri().toString(),
                    "--dir", install.toString()).redirectErrorStream(true);
            pb.environment().put("HOME", fakeHome.toString());
            pb.environment().put("SHELL", "/bin/bash");
            pb.environment().remove("KOMPILE_MODIFY_PATH");
            Process proc = pb.start();
            assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "install timed out");
            String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, proc.exitValue(), out);
        }

        assertEquals("1.0.0\n", Files.readString(install.resolve(".version")));
        assertEquals("cli-harness\n", Files.readString(install.resolve(".variant")));
        String rcContent = Files.readString(bashrc);
        String expectedPath = install.resolve("bin").toString();
        assertTrue(rcContent.contains(expectedPath), rcContent);
        // Second run must not duplicate the PATH export.
        assertEquals(rcContent.indexOf(expectedPath), rcContent.lastIndexOf(expectedPath), rcContent);

        // --no-modify-path must leave a fresh profile untouched.
        Path cleanHome = Files.createDirectories(tempDir.resolve("clean-home"));
        Path cleanRc = Files.writeString(cleanHome.resolve(".bashrc"), "# untouched\n");
        ProcessBuilder noMod = new ProcessBuilder(
                "bash", installer.toString(),
                "--version", "1.0.0",
                "--jvm",
                "--no-modify-path",
                "--url", mirror.toUri().toString(),
                "--dir", cleanHome.resolve(".kompile").toString()).redirectErrorStream(true);
        noMod.environment().put("HOME", cleanHome.toString());
        noMod.environment().put("SHELL", "/bin/bash");
        noMod.environment().remove("KOMPILE_MODIFY_PATH");
        Process noModProc = noMod.start();
        assertTrue(noModProc.waitFor(30, TimeUnit.SECONDS), "no-modify-path install timed out");
        assertEquals(0, noModProc.exitValue(),
                new String(noModProc.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertEquals("# untouched\n", Files.readString(cleanRc));
    }

    @Test
    void readsInstalledCompanionOverlayMetadata(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "1.0.0", "cli-harness", "any", "none", "cli-harness-any");
        writeOverlayMetadata(tempDir, "local-runtime", "1.0.0", "linux-arm64",
                "cuda-13.1-compile", "local-runtime-linux-arm64-cuda-13.1-compile");
        writeOverlayMetadata(tempDir, "model-staging", "1.0.0", "any",
                "none", "model-staging-any");

        List<UpdateCommand.InstalledDistribution> overlays = UpdateCommand.readInstalledOverlays(
                tempDir, "linux-arm64", JsonUtils.standardMapper());

        assertEquals(2, overlays.size());
        assertEquals("local-runtime", overlays.get(0).variant());
        assertEquals("cuda-13.1-compile", overlays.get(0).backendProfile());
        assertEquals("local-runtime-linux-arm64-cuda-13.1-compile", overlays.get(0).distributionClassifier());
        assertEquals("model-staging", overlays.get(1).variant());
        assertEquals("any", overlays.get(1).platform());
        assertEquals("model-staging-any", overlays.get(1).distributionClassifier());
    }

    @Test
    void readInstalledOverlaysFallsBackToLocalRuntimeInfoWhenDistInfoAbsent(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("lib"));
        Files.writeString(tempDir.resolve("lib/kompile-local-runtime.jar"), "rt-jar");
        writeMetadata(tempDir, "0.1.0-rc.3", "cli-harness", "any", "none", "cli-harness-any");
        Files.writeString(tempDir.resolve(InstallLocalRuntime.LOCAL_RUNTIME_INFO_FILE), """
                {
                  "schemaVersion": 1,
                  "platform": "linux-arm64",
                  "backendProfile": "cuda-13.1-compile",
                  "sourceFile": "local-runtime.zip",
                  "stagedFiles": 1
                }
                """);

        List<UpdateCommand.InstalledDistribution> overlays = UpdateCommand.readInstalledOverlays(
                tempDir, "linux-arm64", JsonUtils.standardMapper());
        assertEquals(1, overlays.size());
        assertEquals("local-runtime", overlays.get(0).variant());
        assertEquals("0.1.0-rc.3", overlays.get(0).version());
        assertEquals("cuda-13.1-compile", overlays.get(0).backendProfile());
        assertEquals("local-runtime-linux-arm64-cuda-13.1-compile", overlays.get(0).distributionClassifier());
    }

    @Test
    void githubResolverSupportsSplitPartsOverlayArchive() throws Exception {
        String releasesJson = """
                [
                  {
                    "tag_name": "v0.1.0-rc.3",
                    "draft": false,
                    "prerelease": true,
                    "assets": [
                      {
                        "name": "kompile-dist-0.1.0-rc.3-local-runtime-linux-arm64-cuda-13.1-compile.zip.parts",
                        "browser_download_url": "https://example.test/v0.1.0-rc.3/kompile-dist-0.1.0-rc.3-local-runtime-linux-arm64-cuda-13.1-compile.zip.parts"
                      },
                      {
                        "name": "kompile-dist-0.1.0-rc.3-local-runtime-linux-arm64-cuda-13.1-compile.zip.part-000",
                        "browser_download_url": "https://example.test/v0.1.0-rc.3/kompile-dist-0.1.0-rc.3-local-runtime-linux-arm64-cuda-13.1-compile.zip.part-000"
                      },
                      {
                        "name": "kompile-dist-0.1.0-rc.3-local-runtime-linux-arm64-cuda-13.1-compile.zip.sha256",
                        "browser_download_url": "https://example.test/v0.1.0-rc.3/kompile-dist-0.1.0-rc.3-local-runtime-linux-arm64-cuda-13.1-compile.zip.sha256"
                      }
                    ]
                  }
                ]
                """;
        UpdateCommand.DefaultReleaseResolver resolver = new UpdateCommand.DefaultReleaseResolver(
                uri -> releasesJson, JsonUtils.standardMapper());
        UpdateCommand.InstalledDistribution overlay = new UpdateCommand.InstalledDistribution(
                Path.of("/tmp/kompile"), "0.1.0-rc.2", "local-runtime", "linux-arm64",
                "cuda-13.1-compile", "local-runtime-linux-arm64-cuda-13.1-compile");

        UpdateCommand.ReleaseArtifact resolved = resolver.resolve(overlay, null, null, true);

        assertEquals("0.1.0-rc.3", resolved.version());
        assertEquals("kompile-dist-0.1.0-rc.3-local-runtime-linux-arm64-cuda-13.1-compile.zip",
                resolved.archiveName());
        assertEquals(URI.create("https://example.test/v0.1.0-rc.3/kompile-dist-0.1.0-rc.3-local-runtime-linux-arm64-cuda-13.1-compile.zip"),
                resolved.archiveUri());
        assertEquals(URI.create("https://example.test/v0.1.0-rc.3/kompile-dist-0.1.0-rc.3-local-runtime-linux-arm64-cuda-13.1-compile.zip.sha256"),
                resolved.checksumUri());
    }

    @Test
    void updateRefreshesBaseAndInstalledOverlayAndRespectsBaseOnlyAndComponentFilter(@TempDir Path tempDir)
            throws Exception {
        writeMetadata(tempDir, "1.0.0", "cli-harness", "any", "none", "cli-harness-any");
        writeOverlayMetadata(tempDir, "local-runtime", "1.0.0", "linux-arm64",
                "cuda-13.1-compile", "local-runtime-linux-arm64-cuda-13.1-compile");
        Files.createDirectories(tempDir.resolve("lib/.boot-inf-extracted"));
        Files.writeString(tempDir.resolve("lib/.boot-inf-extracted/stale.class"), "stale");
        Path installer = Files.writeString(tempDir.resolve("installer.sh"), "#!/bin/sh\n");

        // 1. Default update refreshes base first, then local-runtime, and clears .boot-inf-extracted.
        List<List<String>> launched = new ArrayList<>();
        StringWriter stdout = new StringWriter();
        StringWriter stderr = new StringWriter();
        UpdateCommand defaultCmd = command(tempDir, "linux-arm64", Map.of(),
                (installed, version, baseUrl, includePrerelease) -> artifact("2.0.0",
                        installed.distributionClassifier(), "zip"),
                () -> installer,
                (arguments, childEnvironment) -> {
                    launched.add(arguments);
                    return 0;
                },
                stdout, stderr);

        assertEquals(0, new CommandLine(defaultCmd).execute());
        assertEquals(2, launched.size(), "expected base + local-runtime updates: " + launched);
        assertTrue(launched.get(0).contains("--update"));
        assertContainsPair(launched.get(0), "--variant", "cli-harness");
        assertFalse(launched.get(1).contains("--update"), "overlay must use companion overlay install path");
        assertTrue(launched.get(1).contains("--no-modify-path"));
        assertContainsPair(launched.get(1), "--variant", "local-runtime");
        assertContainsPair(launched.get(1), "--backend-profile", "cuda-13.1-compile");
        assertContainsPair(launched.get(1), "--distribution-classifier",
                "local-runtime-linux-arm64-cuda-13.1-compile");
        assertFalse(Files.exists(tempDir.resolve("lib/.boot-inf-extracted")));
        assertTrue(stdout.toString().contains("components: local-runtime 2.0.0"));

        // 2. --base-only skips companion overlays.
        launched.clear();
        UpdateCommand baseOnlyCmd = command(tempDir, "linux-arm64", Map.of(),
                (installed, version, baseUrl, includePrerelease) -> artifact("2.0.0",
                        installed.distributionClassifier(), "zip"),
                () -> installer,
                (arguments, childEnvironment) -> {
                    launched.add(arguments);
                    return 0;
                },
                new StringWriter(), new StringWriter());
        assertEquals(0, new CommandLine(baseOnlyCmd).execute("--base-only"));
        assertEquals(1, launched.size());
        assertContainsPair(launched.get(0), "--variant", "cli-harness");

        // 3. --component updates only the selected installed component (accepting kompile- prefix).
        launched.clear();
        StringWriter compOut = new StringWriter();
        UpdateCommand compCmd = command(tempDir, "linux-arm64", Map.of(),
                (installed, version, baseUrl, includePrerelease) -> artifact("2.0.0",
                        installed.distributionClassifier(), "zip"),
                () -> installer,
                (arguments, childEnvironment) -> {
                    launched.add(arguments);
                    return 0;
                },
                compOut, new StringWriter());
        assertEquals(0, new CommandLine(compCmd).execute("--component", "kompile-local-runtime"));
        assertEquals(1, launched.size());
        assertContainsPair(launched.get(0), "--variant", "local-runtime");
        assertTrue(compOut.toString().contains("Kompile components updated (local-runtime 2.0.0)"));

        // 4. --component for a non-installed component fails cleanly with exit code 2.
        StringWriter missingErr = new StringWriter();
        UpdateCommand missingCompCmd = command(tempDir, "linux-arm64", Map.of(),
                (installed, version, baseUrl, includePrerelease) -> artifact("2.0.0",
                        installed.distributionClassifier(), "zip"),
                () -> installer,
                (arguments, childEnvironment) -> 0,
                new StringWriter(), missingErr);
        assertEquals(2, new CommandLine(missingCompCmd).execute("--component", "model-staging"));
        assertTrue(missingErr.toString().contains("not installed as a managed overlay"));

        // 5. Missing overlay release during implicit update warns and still updates base.
        launched.clear();
        StringWriter skipErr = new StringWriter();
        UpdateCommand skipOverlayCmd = command(tempDir, "linux-arm64", Map.of(),
                (installed, version, baseUrl, includePrerelease) -> {
                    if ("local-runtime".equals(installed.variant())) {
                        throw new IOException("no archive for lane");
                    }
                    return artifact("2.0.0", installed.distributionClassifier(), "zip");
                },
                () -> installer,
                (arguments, childEnvironment) -> {
                    launched.add(arguments);
                    return 0;
                },
                new StringWriter(), skipErr);
        assertEquals(0, new CommandLine(skipOverlayCmd).execute());
        assertEquals(1, launched.size());
        assertContainsPair(launched.get(0), "--variant", "cli-harness");
        assertTrue(skipErr.toString().contains("Skipping component local-runtime"));
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void endToEndCliHarnessAndSplitPartsLocalRuntimeOverlayUpdateViaFileMirror(@TempDir Path tempDir)
            throws Exception {
        Path mirror = Files.createDirectories(tempDir.resolve("mirror"));
        Path install = tempDir.resolve("install");
        Path installer = findRepositoryFile("install.sh");

        // 1. Publish v1.0.0 cli-harness-any and v1.0.0 local-runtime-linux-x86_64.
        Path harnessV1 = createHarnessArchive(tempDir.resolve("h1"), mirror, "1.0.0", "cli-v1");
        writeChecksum(harnessV1, sha256(harnessV1));
        Path rtV1 = createLocalRuntimeArchive(tempDir.resolve("rt1"), mirror, "1.0.0",
                "linux-x86_64", "cpu", "local-runtime-linux-x86_64", "rt-v1", "cpu-v1");
        writeChecksum(rtV1, sha256(rtV1));

        // 2. Publish v2.0.0 cli-harness-any AND split .parts v2.0.0 local-runtime-linux-x86_64.
        Path harnessV2 = createHarnessArchive(tempDir.resolve("h2"), mirror, "2.0.0", "cli-v2");
        writeChecksum(harnessV2, sha256(harnessV2));
        Path rtV2Zip = createLocalRuntimeArchive(tempDir.resolve("rt2"), mirror, "2.0.0",
                "linux-x86_64", "cpu", "local-runtime-linux-x86_64", "rt-v2", "cpu-v2");
        writeChecksum(rtV2Zip, sha256(rtV2Zip));
        splitArchiveIntoParts(rtV2Zip); // Removes monolithic .zip; leaves .parts + .part-000/.part-001 + .sha256.

        // 3. Fresh install cli-harness v1.0.0 and overlay local-runtime v1.0.0.
        ProcessResult installRes = runScript(
                "bash", installer.toString(),
                "--variant", "cli-harness",
                "--version", "1.0.0",
                "--url", mirror.toUri().toString(),
                "--dir", install.toString());
        assertEquals(0, installRes.exitCode(), installRes.output());
        ProcessResult overlayRes = runScript(
                "bash", installer.toString(),
                "--variant", "local-runtime",
                "--backend-profile", "cpu",
                "--version", "1.0.0",
                "--url", mirror.toUri().toString(),
                "--dir", install.toString());
        assertEquals(0, overlayRes.exitCode(), overlayRes.output());
        Files.createDirectories(install.resolve("lib/.boot-inf-extracted"));
        Files.writeString(install.resolve("lib/.boot-inf-extracted/stale.class"), "stale");

        // 4. Run real UpdateCommand against the file:// mirror -> updates BOTH cli-harness and split local-runtime.
        StringWriter stdout = new StringWriter();
        StringWriter stderr = new StringWriter();
        StringWriter installerOut = new StringWriter();
        UpdateCommand updateCommand = new UpdateCommand(
                () -> install,
                () -> "linux-x86_64",
                () -> true,
                System.getenv(),
                new UpdateCommand.DefaultReleaseResolver(
                        uri -> {
                            throw new AssertionError("file mirror must not call GitHub");
                        },
                        JsonUtils.standardMapper()),
                () -> {
                    Path copy = tempDir.resolve("materialized-install.sh");
                    Files.copy(installer, copy, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    return copy;
                },
                (cmd, env) -> {
                    ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
                    pb.environment().clear();
                    pb.environment().putAll(env);
                    Process proc = pb.start();
                    assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "installer update timed out");
                    installerOut.write(new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                    return proc.exitValue();
                },
                JsonUtils.standardMapper(),
                new PrintWriter(stdout, true),
                new PrintWriter(stderr, true));

        int exitCode = new CommandLine(updateCommand).execute(
                "--url", mirror.toUri().toString(), "--version", "2.0.0");

        assertEquals(0, exitCode, "stdout=" + stdout + "\nstderr=" + stderr + "\ninstaller=" + installerOut);
        assertEquals("2.0.0\n", Files.readString(install.resolve(".version")));
        assertEquals("cli-harness\n", Files.readString(install.resolve(".variant")));
        assertEquals("cli-v2", Files.readString(install.resolve("lib/kompile-cli.jar")));
        assertEquals("rt-v2", Files.readString(install.resolve("lib/kompile-local-runtime.jar")));
        assertEquals("cpu-v2", Files.readString(install.resolve("lib/backends/cpu/nd4j-cpu.jar")));
        assertFalse(Files.exists(install.resolve("lib/.boot-inf-extracted")));
        List<UpdateCommand.InstalledDistribution> refreshedOverlays = UpdateCommand.readInstalledOverlays(
                install, "linux-x86_64", JsonUtils.standardMapper());
        assertEquals(1, refreshedOverlays.size());
        assertEquals("2.0.0", refreshedOverlays.get(0).version());
        assertEquals("cpu", refreshedOverlays.get(0).backendProfile());
    }

    @Test
    void updateSkipsMismatchedCpuPipelineServingWhenLocalRuntimeIsCuda(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "0.1.0-rc.2", "cli-harness", "any", "none", "cli-harness-any");
        writeOverlayMetadata(tempDir, "local-runtime", "0.1.0-rc.2", "linux-arm64",
                "cuda-13.1-compile", "local-runtime-linux-arm64-cuda-13.1-compile");
        writeOverlayMetadata(tempDir, "model-staging", "0.1.0-rc.2", "linux-arm64",
                "cpu", "model-staging-linux-arm64");
        writeOverlayMetadata(tempDir, "pipeline-serving", "0.1.0-rc.2", "linux-arm64",
                "cpu", "pipeline-serving-linux-arm64");
        Path installer = Files.writeString(tempDir.resolve("installer.sh"), "#!/bin/sh\n");

        UpdateCommand.ReleaseResolver cpuOnlyServingResolver = (installed, version, baseUrl, includePrerelease) -> {
            if ("pipeline-serving-linux-arm64-cuda-13.1-compile".equals(installed.distributionClassifier())
                    || "model-staging-linux-arm64-cuda-13.1-compile".equals(installed.distributionClassifier())) {
                throw new IOException("no checksummed " + installed.distributionClassifier() + " archive was found");
            }
            return artifact("0.1.0-rc.3", installed.distributionClassifier(), "zip");
        };

        List<List<String>> launched = new ArrayList<>();
        StringWriter stdout = new StringWriter();
        StringWriter stderr = new StringWriter();
        UpdateCommand cmd = command(tempDir, "linux-arm64", Map.of(),
                cpuOnlyServingResolver,
                () -> installer,
                (arguments, childEnvironment) -> {
                    launched.add(arguments);
                    return 0;
                },
                stdout, stderr);

        assertEquals(0, new CommandLine(cmd).execute(), "stdout=" + stdout + "\nstderr=" + stderr);
        // Base + local-runtime + model-staging (pipeline-serving CPU skipped so CUDA jar isn't clobbered).
        assertEquals(3, launched.size(), "launched=" + launched);
        assertContainsPair(launched.get(0), "--variant", "cli-harness");
        assertContainsPair(launched.get(1), "--variant", "local-runtime");
        assertContainsPair(launched.get(1), "--backend-profile", "cuda-13.1-compile");
        assertContainsPair(launched.get(2), "--variant", "model-staging");
        assertTrue(stdout.toString().contains("Skipping component pipeline-serving"),
                "expected skip notice in stdout: " + stdout);

        // Explicit --component pipeline-serving refuses to downgrade to CPU.
        launched.clear();
        StringWriter explicitOut = new StringWriter();
        StringWriter explicitErr = new StringWriter();
        UpdateCommand explicitCmd = command(tempDir, "linux-arm64", Map.of(),
                cpuOnlyServingResolver,
                () -> installer,
                (arguments, childEnvironment) -> {
                    launched.add(arguments);
                    return 0;
                },
                explicitOut, explicitErr);
        assertEquals(1, new CommandLine(explicitCmd).execute("--component", "pipeline-serving"));
        assertTrue(launched.isEmpty(), "must not invoke installer when refusing CPU downgrade");
        assertTrue(explicitErr.toString().contains("Refusing to downgrade"), explicitErr.toString());
    }

    @Test
    void updateUpgradesServingOverlaysToMatchLocalRuntimeCudaWhenPublished(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "0.1.0-rc.3", "cli-harness", "any", "none", "cli-harness-any");
        writeOverlayMetadata(tempDir, "local-runtime", "0.1.0-rc.3", "linux-arm64",
                "cuda-13.1-compile", "local-runtime-linux-arm64-cuda-13.1-compile");
        writeOverlayMetadata(tempDir, "model-staging", "0.1.0-rc.3", "linux-arm64",
                "cpu", "model-staging-linux-arm64");
        writeOverlayMetadata(tempDir, "pipeline-serving", "0.1.0-rc.3", "linux-arm64",
                "cpu", "pipeline-serving-linux-arm64");
        Path installer = Files.writeString(tempDir.resolve("installer.sh"), "#!/bin/sh\n");

        List<List<String>> launched = new ArrayList<>();
        StringWriter stdout = new StringWriter();
        StringWriter stderr = new StringWriter();
        UpdateCommand cmd = command(tempDir, "linux-arm64", Map.of(),
                (installed, version, baseUrl, includePrerelease) ->
                        artifact("0.1.0-rc.3", installed.distributionClassifier(), "zip"),
                () -> installer,
                (arguments, childEnvironment) -> {
                    launched.add(arguments);
                    return 0;
                },
                stdout, stderr);

        assertEquals(0, new CommandLine(cmd).execute(), "stdout=" + stdout + "\nstderr=" + stderr);
        assertEquals(2, launched.size(), "expected CUDA upgrades for model-staging and pipeline-serving: " + launched);
        assertContainsPair(launched.get(0), "--variant", "model-staging");
        assertContainsPair(launched.get(0), "--backend-profile", "cuda-13.1-compile");
        assertContainsPair(launched.get(0), "--distribution-classifier", "model-staging-linux-arm64-cuda-13.1-compile");
        assertContainsPair(launched.get(1), "--variant", "pipeline-serving");
        assertContainsPair(launched.get(1), "--backend-profile", "cuda-13.1-compile");
        assertContainsPair(launched.get(1), "--distribution-classifier", "pipeline-serving-linux-arm64-cuda-13.1-compile");
    }

    @Test
    void installShPreservesLocalRuntimeBackendAndRefusesCpuPipelineServingDowngrade(@TempDir Path tempDir)
            throws Exception {
        Path installer = Path.of("../../install.sh").toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(installer), "missing install.sh at " + installer);
        String hostPlatform = OSResolver.javacppPlatform();

        Path mirror = tempDir.resolve("mirror");
        Files.createDirectories(mirror);
        createHarnessArchive(tempDir.resolve("stage-harness"), mirror, "1.0.0", "cli-v1");

        // Local-runtime CUDA archive including CUDA kompile-pipeline-serving.jar.
        Path rtStage = tempDir.resolve("stage-rt");
        Files.createDirectories(rtStage.resolve("lib/backends/cuda-13.1-compile"));
        Files.writeString(rtStage.resolve("lib/kompile-local-runtime.jar"), "cuda-rt-v1");
        Files.writeString(rtStage.resolve("lib/kompile-pipeline-serving.jar"), "cuda-pipeline-v1");
        Files.writeString(rtStage.resolve("lib/backends/cuda-13.1-compile/nd4j-cuda.jar"), "cuda-backend-v1");
        Files.writeString(rtStage.resolve(".version"), "1.0.0\n");
        Files.writeString(rtStage.resolve(".variant"), "local-runtime\n");
        String rtClassifier = "local-runtime-" + hostPlatform + "-cuda-13.1-compile";
        writeMetadata(rtStage, "1.0.0", "local-runtime", hostPlatform, "cuda-13.1-compile", rtClassifier);
        writeManifest(rtStage, rtStage.resolve("manifest.sha256"), List.of(
                "lib/kompile-local-runtime.jar",
                "lib/kompile-pipeline-serving.jar",
                "lib/backends/cuda-13.1-compile/nd4j-cuda.jar",
                ".version", ".variant", ".dist-info.json"));
        zipStage(rtStage, mirror, "kompile-dist-1.0.0-" + rtClassifier);

        // CPU-only model-staging and pipeline-serving archives in the mirror.
        Path msStage = tempDir.resolve("stage-ms");
        Files.createDirectories(msStage.resolve("lib"));
        Files.writeString(msStage.resolve("lib/kompile-model-staging.jar"), "cpu-staging-v1");
        Files.writeString(msStage.resolve(".version"), "1.0.0\n");
        Files.writeString(msStage.resolve(".variant"), "model-staging\n");
        String msClassifier = "model-staging-" + hostPlatform;
        writeMetadata(msStage, "1.0.0", "model-staging", hostPlatform, "cpu", msClassifier);
        writeManifest(msStage, msStage.resolve("manifest.sha256"), List.of(
                "lib/kompile-model-staging.jar", ".version", ".variant", ".dist-info.json"));
        zipStage(msStage, mirror, "kompile-dist-1.0.0-" + msClassifier);

        Path psStage = tempDir.resolve("stage-ps");
        Files.createDirectories(psStage.resolve("lib"));
        Files.writeString(psStage.resolve("lib/kompile-pipeline-serving.jar"), "cpu-pipeline-v1");
        Files.writeString(psStage.resolve(".version"), "1.0.0\n");
        Files.writeString(psStage.resolve(".variant"), "pipeline-serving\n");
        String psClassifier = "pipeline-serving-" + hostPlatform;
        writeMetadata(psStage, "1.0.0", "pipeline-serving", hostPlatform, "cpu", psClassifier);
        writeManifest(psStage, psStage.resolve("manifest.sha256"), List.of(
                "lib/kompile-pipeline-serving.jar", ".version", ".variant", ".dist-info.json"));
        zipStage(psStage, mirror, "kompile-dist-1.0.0-" + psClassifier);

        Path install = tempDir.resolve("install");
        ProcessResult baseRes = runScript("bash", installer.toString(),
                "--no-modify-path", "--variant", "cli-harness", "--version", "1.0.0",
                "--url", mirror.toUri().toString(), "--dir", install.toString());
        assertEquals(0, baseRes.exitCode(), baseRes.output());

        ProcessResult rtRes = runScript("bash", installer.toString(),
                "--no-modify-path", "--variant", "local-runtime",
                "--backend-profile", "cuda-13.1-compile", "--version", "1.0.0",
                "--url", mirror.toUri().toString(), "--dir", install.toString());
        assertEquals(0, rtRes.exitCode(), rtRes.output());

        JsonNode distInfoAfterRt = JsonUtils.standardMapper().readTree(install.resolve(".dist-info.json").toFile());
        assertEquals("cuda-13.1-compile", distInfoAfterRt.path("localRuntimeBackendProfile").asText());

        // Overlaying CPU model-staging falls back cleanly AND preserves localRuntimeBackendProfile.
        ProcessResult msRes = runScript("bash", installer.toString(),
                "--no-modify-path", "--variant", "model-staging", "--version", "1.0.0",
                "--url", mirror.toUri().toString(), "--dir", install.toString());
        assertEquals(0, msRes.exitCode(), msRes.output());
        assertEquals("cpu-staging-v1", Files.readString(install.resolve("lib/kompile-model-staging.jar")));
        JsonNode distInfoAfterMs = JsonUtils.standardMapper().readTree(install.resolve(".dist-info.json").toFile());
        assertEquals("cuda-13.1-compile", distInfoAfterMs.path("localRuntimeBackendProfile").asText(),
                "model-staging overlay must not clobber localRuntimeBackendProfile");

        // Overlaying pipeline-serving without a CUDA archive refuses to downgrade local-runtime's CUDA JAR.
        ProcessResult psRes = runScript("bash", installer.toString(),
                "--no-modify-path", "--variant", "pipeline-serving", "--version", "1.0.0",
                "--url", mirror.toUri().toString(), "--dir", install.toString());
        assertEquals(0, psRes.exitCode(), psRes.output());
        assertTrue(psRes.output().contains("refusing to downgrade to cpu"), psRes.output());
        assertEquals("cuda-pipeline-v1", Files.readString(install.resolve("lib/kompile-pipeline-serving.jar")),
                "CUDA kompile-pipeline-serving.jar must not be overwritten by CPU archive");
        JsonNode distInfoAfterPs = JsonUtils.standardMapper().readTree(install.resolve(".dist-info.json").toFile());
        assertEquals("cuda-13.1-compile", distInfoAfterPs.path("localRuntimeBackendProfile").asText());
    }

    private static Path createLocalRuntimeArchive(
            Path stage,
            Path mirror,
            String version,
            String platform,
            String backend,
            String classifier,
            String runtimeJarBody,
            String backendJarBody) throws Exception {
        Files.createDirectories(stage.resolve("lib/backends/" + backend));
        Files.writeString(stage.resolve("lib/kompile-local-runtime.jar"), runtimeJarBody);
        Files.writeString(stage.resolve("lib/backends/" + backend + "/nd4j-" + backend + ".jar"), backendJarBody);
        Files.writeString(stage.resolve(".version"), version + "\n");
        Files.writeString(stage.resolve(".variant"), "local-runtime\n");
        writeMetadata(stage, version, "local-runtime", platform, backend, classifier);
        writeManifest(stage, stage.resolve("manifest.sha256"), List.of(
                "lib/kompile-local-runtime.jar",
                "lib/backends/" + backend + "/nd4j-" + backend + ".jar",
                ".version", ".variant", ".dist-info.json"));
        return zipStage(stage, mirror, "kompile-dist-" + version + "-" + classifier);
    }

    private static void splitArchiveIntoParts(Path archive) throws Exception {
        byte[] all = Files.readAllBytes(archive);
        int mid = Math.max(1, all.length / 2);
        String archiveName = archive.getFileName().toString();
        Path part0 = archive.resolveSibling(archiveName + ".part-000");
        Path part1 = archive.resolveSibling(archiveName + ".part-001");
        Files.write(part0, java.util.Arrays.copyOfRange(all, 0, mid));
        Files.write(part1, java.util.Arrays.copyOfRange(all, mid, all.length));
        Files.writeString(archive.resolveSibling(archiveName + ".parts"),
                sha256(part0) + "  " + part0.getFileName() + "\n"
                        + sha256(part1) + "  " + part1.getFileName() + "\n");
        Files.delete(archive);
    }

    private static void writeOverlayMetadata(
            Path root,
            String overlayVariant,
            String version,
            String platform,
            String backend,
            String classifier) throws IOException {
        Files.createDirectories(root);
        Files.writeString(root.resolve("." + overlayVariant + "-dist-info.json"), """
                {
                  "version": "%s",
                  "variant": "%s",
                  "platform": "%s",
                  "backendProfile": "%s",
                  "distributionClassifier": "%s"
                }
                """.formatted(version, overlayVariant, platform, backend, classifier));
    }

    private static Path createHarnessArchive(Path stage, Path mirror, String version, String jarBody)
            throws Exception {
        Files.createDirectories(stage.resolve("bin"));
        Files.createDirectories(stage.resolve("lib"));
        Files.writeString(stage.resolve("bin/kompile"), "#!/usr/bin/env bash\necho " + version + "\n");
        Files.writeString(stage.resolve("lib/kompile-cli.jar"), jarBody);
        Files.writeString(stage.resolve(".version"), version + "\n");
        Files.writeString(stage.resolve(".variant"), "cli-harness\n");
        writeMetadata(stage, version, "cli-harness", "any", "none", "cli-harness-any");
        writeManifest(stage, stage.resolve("manifest.sha256"), List.of(
                "bin/kompile", "lib/kompile-cli.jar", ".version", ".variant", ".dist-info.json"));
        return zipStage(stage, mirror, "kompile-dist-" + version + "-cli-harness-any");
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

    private static ProcessResult runScript(String... command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("KOMPILE_MODIFY_PATH", "0");
        Process process = builder.start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "script timed out");
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new ProcessResult(process.exitValue(), output);
    }

    private static UpdateCommand command(
            Path installRoot,
            String platform,
            Map<String, String> environment,
            UpdateCommand.ReleaseResolver resolver,
            UpdateCommand.InstallerMaterializer materializer,
            UpdateCommand.InstallerLauncher launcher,
            StringWriter stdout,
            StringWriter stderr) {
        return new UpdateCommand(
                () -> installRoot,
                () -> platform,
                () -> true,
                environment,
                resolver,
                materializer,
                launcher,
                JsonUtils.standardMapper(),
                new PrintWriter(stdout, true),
                new PrintWriter(stderr, true));
    }

    private static UpdateCommand.ReleaseArtifact artifact(
            String version, String classifier, String extension) {
        String name = "kompile-dist-" + version + "-" + classifier + "." + extension;
        URI archive = URI.create("https://example.test/" + name);
        return new UpdateCommand.ReleaseArtifact(version, name, archive,
                URI.create(archive + ".sha256"));
    }

    private static void assertContainsPair(List<String> values, String option, String expected) {
        int index = values.indexOf(option);
        assertTrue(index >= 0, "missing option " + option + " in " + values);
        assertTrue(index + 1 < values.size(), "missing value for " + option);
        assertEquals(expected, values.get(index + 1));
    }

    private static void writeMetadata(
            Path root,
            String version,
            String variant,
            String platform,
            String backend,
            String classifier) throws IOException {
        Files.createDirectories(root);
        Files.writeString(root.resolve(".dist-info.json"), """
                {
                  "version": "%s",
                  "variant": "%s",
                  "platform": "%s",
                  "backendProfile": "%s",
                  "distributionClassifier": "%s"
                }
                """.formatted(version, variant, platform, backend, classifier));
    }

    private static void createOldInstall(Path install) throws Exception {
        Files.createDirectories(install.resolve("bin"));
        Files.createDirectories(install.resolve("lib/.boot-inf-extracted"));
        Files.createDirectories(install.resolve("data"));
        Files.writeString(install.resolve("bin/kompile"), "old-cli\n");
        Files.writeString(install.resolve("bin/git-xet"), "unmanaged\n");
        Files.writeString(install.resolve("bin/kompile-app-main.jar"), "legacy-user-file\n");
        Files.writeString(install.resolve("lib/stale.jar"), "stale\n");
        Files.writeString(install.resolve("lib/.boot-inf-extracted/stale.class"), "stale-cache\n");
        Files.writeString(install.resolve("data/mcp-config.json"),
                "{\"mcpServers\":{\"user\":{}}}\n");
        Files.writeString(install.resolve(".version"), "1.0.0\n");
        Files.writeString(install.resolve(".variant"), "full\n");
        writeMetadata(install, "1.0.0", "full", "linux-x86_64",
                "none", "full-linux-x86_64");
        writeManifest(install, install.resolve("manifest.sha256"), List.of(
                "bin/kompile", "lib/stale.jar", "data/mcp-config.json",
                ".version", ".variant", ".dist-info.json"));
    }

    private static Path createDistributionArchive(Path directory, String version, String cliContent)
            throws Exception {
        Path root = directory.resolve("archive-root");
        Files.createDirectories(root.resolve("bin"));
        Files.createDirectories(root.resolve("data"));
        Files.writeString(root.resolve("bin/kompile"), cliContent);
        Files.writeString(root.resolve("data/mcp-config.json"), "{\"mcpServers\":{}}\n");
        Files.writeString(root.resolve(".version"), version + "\n");
        Files.writeString(root.resolve(".variant"), "full\n");
        writeMetadata(root, version, "full", "linux-x86_64",
                "none", "full-linux-x86_64");
        writeManifest(root, root.resolve("manifest.sha256"), List.of(
                "bin/kompile", "data/mcp-config.json", ".version", ".variant", ".dist-info.json"));

        Path archive = directory.resolve(
                "kompile-dist-" + version + "-full-linux-x86_64.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("kompile/"));
            zip.closeEntry();
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted().toList()) {
                    if (path.equals(root) || Files.isDirectory(path)) continue;
                    String relative = root.relativize(path).toString().replace('\\', '/');
                    zip.putNextEntry(new ZipEntry("kompile/" + relative));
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

    private static ProcessResult runInstaller(Path install, Path archive, Path checksum) throws Exception {
        return runInstaller(install, archive, checksum, Map.of());
    }

    private static ProcessResult runInstaller(
            Path install, Path archive, Path checksum, Map<String, String> environment) throws Exception {
        Path installer = findRepositoryFile("install.sh");
        ProcessBuilder builder = new ProcessBuilder(
                "bash", installer.toString(),
                "--update",
                "--version", "2.0.0",
                "--variant", "full",
                "--dir", install.toString(),
                "--archive-url", archive.toUri().toString(),
                "--checksum-url", checksum.toUri().toString());
        builder.redirectErrorStream(true);
        builder.environment().put("KOMPILE_MODIFY_PATH", "0");
        builder.environment().putAll(environment);
        Process process = builder.start();
        boolean finished = process.waitFor(Duration.ofSeconds(30).toMillis(), TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new AssertionError("installer did not finish within 30 seconds");
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new ProcessResult(process.exitValue(), output);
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

    private record ProcessResult(int exitCode, String output) {
    }
}
