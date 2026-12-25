/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.chat.sources.ExternalVendorPathsStore;
import ai.kompile.core.agent.AgentInstallSpec;
import ai.kompile.core.agent.AgentProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessInstallerTest {

    @Test
    void registryHarnessesAreInstallableByNameCommandOrDisplayName() {
        for (String name : List.of("claude", "codex", "gemini", "opencode", "agy", "pi",
                "claude-cli", "gemini-cli", "pi-cli", "Antigravity", "OpenCode", "Gemini", "Pi")) {
            assertTrue(HarnessInstaller.canInstall(name), name + " should be installable");
        }
        assertFalse(HarnessInstaller.canInstall("no-such-agent"));
    }

    @Test
    void bareInstallWithoutPromptListsEveryHarnessAndHowToInstall() {
        String listing = HarnessInstaller.run("", line -> { }, null);

        for (String command : List.of("claude", "codex", "gemini", "opencode", "agy", "pi")) {
            assertTrue(listing.contains(command), listing);
        }
        assertTrue(listing.contains("/install <agent>"), listing);
    }

    @Test
    void bareInstallPromptsAndBlankAnswerCancels() {
        List<String> shown = new ArrayList<>();
        String result = HarnessInstaller.run("", line -> { }, (lines, question) -> {
            shown.addAll(lines);
            return "";
        });

        assertEquals("Install cancelled.", result);
        assertTrue(shown.stream().anyMatch(line -> line.contains("1.")), String.join("\n", shown));
    }

    @Test
    void unknownHarnessOrPickReportsTheInstallableOnes() {
        assertTrue(HarnessInstaller.run("no-such-agent", line -> { }, null)
                .startsWith("No installer for 'no-such-agent'"));
        assertTrue(HarnessInstaller.run("", line -> { }, (lines, question) -> "99")
                .startsWith("No installer for '99'"));
        assertTrue(HarnessInstaller.run("claude codex", line -> { }, null).startsWith("Usage: /install"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void installRunsTheVendorInstallerThenFindsTheBinaryInItsDirectory(@TempDir Path home) throws Exception {
        Path bin = home.resolve("bin");
        String command = "kompile-fake-harness-" + ProcessHandle.current().pid();
        String installer = "mkdir -p '" + bin + "' && printf '#!/bin/sh\\necho fake-harness 1.2.3\\n' > '"
                + bin.resolve(command) + "' && chmod +x '" + bin.resolve(command) + "'"
                + " && echo \"installing with flag=$FAKE_INSTALLER_FLAG\"";
        AgentProvider agent = AgentProvider.builder()
                .name(command + "-cli").displayName("Fake Harness").command(command)
                .install(new AgentInstallSpec(installer, null, List.of(bin.toString()), List.of(),
                        Map.of("FAKE_INSTALLER_FLAG", "on"), "fake login"))
                .build();
        List<String> output = new ArrayList<>();

        String result = HarnessInstaller.install(agent, false, output::add);

        assertTrue(Files.isExecutable(bin.resolve(command)));
        assertTrue(output.contains("  installing with flag=on"), String.join("\n", output));
        assertTrue(result.startsWith("Installed Fake Harness at " + bin.resolve(command)), result);
        assertTrue(result.contains("(fake-harness 1.2.3)"), result);
        assertTrue(result.contains("is not on this session's PATH"), result);
        assertTrue(result.contains("Sign in before first use: fake login"), result);

        // Installed now: a plain rerun does not run the installer again.
        List<String> rerun = new ArrayList<>();
        String again = HarnessInstaller.install(agent, false, rerun::add);
        assertTrue(again.contains("already installed"), again);
        assertTrue(rerun.isEmpty(), String.join("\n", rerun));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void failedInstallerReportsItsExitCodeAndTheCommandToRerun(@TempDir Path home) {
        AgentProvider agent = AgentProvider.builder()
                .name("kompile-broken-harness-cli").displayName("Broken").command("kompile-broken-harness")
                .install(new AgentInstallSpec("echo download failed >&2; exit 7", null,
                        List.of(home.toString()), List.of(), Map.of(), null))
                .build();
        List<String> output = new ArrayList<>();

        String result = HarnessInstaller.install(agent, false, output::add);

        assertTrue(result.contains("exited with code 7"), result);
        assertTrue(result.contains("echo download failed"), result);
        assertTrue(output.contains("  download failed"), String.join("\n", output));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void installerThatOutlivesItsTimeoutIsStopped() {
        HarnessInstaller.InstallerRun run = HarnessInstaller.runInstaller(
                List.of("bash", "-c", "sleep 30"), Map.of(), line -> { }, 300, TimeUnit.MILLISECONDS);

        assertNotNull(run.failure());
        assertTrue(run.failure().contains("did not finish"), run.failure());
    }

    @Test
    void installerOutputDropsColourCodesAndSpinnerRedraws() {
        assertEquals("Done", HarnessInstaller.clean("\u001B[31mDone\u001B[0m"));
        assertEquals("✓ Download complete", HarnessInstaller.clean("⠋ Downloading...\r✓ Download complete"));
        assertEquals("", HarnessInstaller.clean("   "));
    }

    @Test
    void installDirectoriesExpandHomeAndVariablesAndDropUnsetOnes() {
        List<Path> dirs = HarnessInstaller.binDirs(
                List.of("~/.local/bin", "${LOCALAPPDATA}/agy/bin", "${UNSET_FOR_TEST}/x", " "),
                Map.of("LOCALAPPDATA", "/appdata"), "/home/u");

        assertEquals(List.of(Path.of("/home/u/.local/bin"), Path.of("/appdata/agy/bin")), dirs);
    }

    @Test
    void installerRunsThroughThePlatformShell() {
        assertEquals(List.of("bash", "-c", "curl x | bash"), HarnessInstaller.installerCommand("curl x | bash", false));
        assertEquals("powershell", HarnessInstaller.installerCommand("irm x | iex", true).get(0));
        assertEquals("irm x | iex", HarnessInstaller.installerCommand("irm x | iex", true).get(5));
    }

    @Test
    void binaryOutsideTheInstallDirectoriesIsNotFound(@TempDir Path empty) {
        assertNull(HarnessInstaller.findBinary("claude", List.of(empty), false));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void ensureInstalledDownloadsInHarnessOnFirstUseAndReusesBinaryAfterward(@TempDir Path home) throws Exception {
        Path bin = home.resolve("bin");
        String command = "kompile-ondemand-harness-" + ProcessHandle.current().pid();
        String installer = "mkdir -p '" + bin + "' && printf '#!/bin/sh\\necho ondemand 2.0.0\\n' > '"
                + bin.resolve(command) + "' && chmod +x '" + bin.resolve(command) + "'"
                + " && echo 'downloading ondemand agent'";
        AgentProvider agent = AgentProvider.builder()
                .name(command + "-cli").displayName("OnDemand Harness").command(command)
                .install(new AgentInstallSpec(installer, null, List.of(bin.toString()), List.of(),
                        Map.of(), "ondemand login"))
                .build();

        List<String> firstOut = new ArrayList<>();
        String resolved = HarnessInstaller.ensureInstalled(agent, firstOut::add);
        assertEquals(bin.resolve(command).toAbsolutePath().toString(), resolved);
        assertTrue(firstOut.stream().anyMatch(line -> line.contains("downloading in harness")),
                String.join("\n", firstOut));
        assertTrue(firstOut.stream().anyMatch(line -> line.contains("downloading ondemand agent")),
                String.join("\n", firstOut));

        List<String> secondOut = new ArrayList<>();
        String cached = HarnessInstaller.ensureInstalled(agent, secondOut::add);
        assertEquals(resolved, cached);
        assertTrue(secondOut.isEmpty(), "already-installed binary must not re-run download: " + secondOut);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void ensureInstalledRespectsAutoInstallOptOutForManualOnlyMode(@TempDir Path home) {
        String previous = System.getProperty(HarnessInstaller.AUTO_INSTALL_PROPERTY);
        AgentProvider agent = AgentProvider.builder()
                .name("kompile-manual-only-cli").displayName("Manual Only").command("kompile-manual-only")
                .install(new AgentInstallSpec("echo should-not-run && exit 1", null,
                        List.of(home.toString()), List.of(), Map.of(), null))
                .build();
        try {
            System.setProperty(HarnessInstaller.AUTO_INSTALL_PROPERTY, "false");
            assertFalse(HarnessInstaller.isAutoInstallEnabled());
            List<String> out = new ArrayList<>();
            assertNull(HarnessInstaller.ensureInstalled(agent, out::add));
            assertTrue(out.isEmpty(), "opt-out must skip automatic download: " + out);
        } finally {
            if (previous == null) {
                System.clearProperty(HarnessInstaller.AUTO_INSTALL_PROPERTY);
            } else {
                System.setProperty(HarnessInstaller.AUTO_INSTALL_PROPERTY, previous);
            }
        }
    }

    @Test
    void ensureInstalledReturnsNullForUnknownAgent() {
        List<String> out = new ArrayList<>();
        assertNull(HarnessInstaller.ensureInstalled("no-such-agent-xyz", out::add));
        assertTrue(out.isEmpty());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void managedInstallUpdatesAndUninstallsUnderKompileHarnessesRoot(@TempDir Path tempRoot) throws Exception {
        Path harnessesRoot = tempRoot.resolve("kompile-home").resolve("harnesses");
        Path fakeUserHome = tempRoot.resolve("user-home");
        Files.createDirectories(fakeUserHome);

        String command = "kompile-managed-harness-" + ProcessHandle.current().pid();
        String installCmd = "mkdir -p \"$KOMPILE_HARNESS_BIN\" && printf '#!/bin/sh\\necho managed-cli 1.0.0\\n' > \"$KOMPILE_HARNESS_BIN/"
                + command + "\" && chmod +x \"$KOMPILE_HARNESS_BIN/" + command + "\""
                + " && echo \"prefix=$NPM_CONFIG_PREFIX\"";
        String updateCmd = "printf '#!/bin/sh\\necho managed-cli 2.1.0\\n' > \"$KOMPILE_HARNESS_BIN/"
                + command + "\" && chmod +x \"$KOMPILE_HARNESS_BIN/" + command + "\" && echo updated";
        AgentProvider agent = AgentProvider.builder()
                .name(command + "-cli").displayName("Managed Harness").command(command)
                .install(new AgentInstallSpec(installCmd, null, List.of("~/.local/bin"), List.of(),
                        Map.of("CUSTOM_DIR", "${KOMPILE_HARNESS_BIN}"), command + " login",
                        updateCmd, null))
                .build();

        HarnessInstaller.HarnessStatus before = HarnessInstaller.inspect(agent, harnessesRoot, false);
        assertFalse(before.installed());
        assertFalse(before.managedByKompile());
        assertEquals("not-installed", before.installLocation());
        assertTrue(before.canInstall());
        assertFalse(before.canUninstall());

        HarnessInstaller.OperationResult installed = HarnessInstaller.installDetailed(
                agent, false, null, harnessesRoot, fakeUserHome);
        assertTrue(installed.ok(), installed.message());
        assertTrue(installed.installed());
        assertTrue(installed.managedByKompile());
        assertEquals("managed-cli 1.0.0", installed.version());
        assertTrue(installed.sizeBytes() > 0L);
        Path expectedDir = harnessesRoot.resolve(command + "-cli");
        assertTrue(installed.binaryPath().startsWith(expectedDir.toString()), installed.binaryPath());
        assertTrue(Files.isRegularFile(expectedDir.resolve(HarnessInstaller.RECEIPT_FILE)));

        HarnessInstaller.HarnessStatus inspected = HarnessInstaller.inspect(agent, harnessesRoot, true);
        assertTrue(inspected.installed());
        assertTrue(inspected.managedByKompile());
        assertEquals("kompile-managed", inspected.installLocation());
        assertEquals("managed-cli 1.0.0", inspected.version());
        assertTrue(inspected.canUpdate());
        assertTrue(inspected.canUninstall());

        HarnessInstaller.OperationResult updated = HarnessInstaller.updateDetailed(
                agent, null, harnessesRoot, fakeUserHome);
        assertTrue(updated.ok(), updated.message());
        assertTrue(updated.updated());
        assertEquals("managed-cli 1.0.0", updated.previousVersion());
        assertEquals("managed-cli 2.1.0", updated.version());
        assertTrue(updated.message().contains("managed-cli 1.0.0 -> managed-cli 2.1.0"), updated.message());

        HarnessInstaller.OperationResult removed = HarnessInstaller.uninstallDetailed(
                agent, harnessesRoot, fakeUserHome);
        assertTrue(removed.ok(), removed.message());
        assertFalse(removed.installed());
        assertFalse(Files.exists(expectedDir));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void relocatesStandaloneUserHomeVendorBinaryIntoManagedDirAndCleansSymlinkOnUninstall(@TempDir Path tempRoot) throws Exception {
        Path harnessesRoot = tempRoot.resolve("kompile-home").resolve("harnesses");
        Path fakeUserHome = tempRoot.resolve("user-home");
        Path localBin = fakeUserHome.resolve(".local").resolve("bin");
        Files.createDirectories(localBin);

        String command = "kompile-reloc-harness-" + ProcessHandle.current().pid();
        // Simulate a vendor script that ignores XDG_BIN_HOME and writes directly to ~/.local/bin/<cmd>
        String installCmd = "mkdir -p '" + localBin + "' && printf '#!/bin/sh\\necho reloc 1.0\\n' > '"
                + localBin.resolve(command) + "' && chmod +x '" + localBin.resolve(command) + "'";
        AgentProvider agent = AgentProvider.builder()
                .name(command + "-cli").displayName("Relocated Harness").command(command)
                .install(new AgentInstallSpec(installCmd, null, List.of(localBin.toString()), List.of(),
                        Map.of(), null))
                .build();

        HarnessInstaller.OperationResult installed = HarnessInstaller.installDetailed(
                agent, false, null, harnessesRoot, fakeUserHome);
        assertTrue(installed.ok(), installed.message());
        assertTrue(installed.managedByKompile());
        Path managedBin = harnessesRoot.resolve(command + "-cli").resolve("bin").resolve(command);
        assertTrue(Files.isRegularFile(managedBin), "binary should live inside ~/.kompile/harnesses");
        assertTrue(Files.isSymbolicLink(localBin.resolve(command)), "convenience symlink should preserve user PATH");

        HarnessInstaller.OperationResult removed = HarnessInstaller.uninstallDetailed(
                agent, harnessesRoot, fakeUserHome);
        assertTrue(removed.ok(), removed.message());
        assertFalse(Files.exists(managedBin));
        assertFalse(Files.exists(localBin.resolve(command)), "dangling managed symlink should be cleaned up");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void inspectAndLocateHonorCustomConfiguredBinaryPath(@TempDir Path tempRoot) throws Exception {
        Path pathsFile = tempRoot.resolve("vendor-paths.json");
        Path harnessesRoot = tempRoot.resolve("harnesses");
        Path customBinDir = Files.createDirectories(tempRoot.resolve("custom-install").resolve("bin"));
        String command = "kompile-custom-bin-" + ProcessHandle.current().pid();
        Path exe = customBinDir.resolve(command);
        Files.writeString(exe, "#!/bin/sh\necho custom-cli 3.4.5\n");
        exe.toFile().setExecutable(true, false);

        AgentProvider agent = AgentProvider.builder()
                .name(command + "-cli").displayName("Custom CLI").command(command)
                .install(new AgentInstallSpec("echo noop", null, List.of(), List.of(), Map.of(), null))
                .build();

        String previous = System.getProperty(ExternalVendorPathsStore.PATH_PROPERTY);
        try {
            System.setProperty(ExternalVendorPathsStore.PATH_PROPERTY, pathsFile.toString());
            new ExternalVendorPathsStore(pathsFile).save(command + "-cli", null, customBinDir.getParent().toString());

            HarnessInstaller.HarnessStatus status = HarnessInstaller.inspect(agent, harnessesRoot, true);
            assertTrue(status.installed());
            assertFalse(status.managedByKompile());
            assertEquals("custom", status.installLocation());
            assertEquals(exe.toAbsolutePath().toString(), status.binaryPath());
            assertEquals("custom-cli 3.4.5", status.version());
        } finally {
            if (previous == null) {
                System.clearProperty(ExternalVendorPathsStore.PATH_PROPERTY);
            } else {
                System.setProperty(ExternalVendorPathsStore.PATH_PROPERTY, previous);
            }
        }
    }

    @Test
    void discoverDynamicInstallDirsFindsIdeExtensionBundledCodexAndNestedAppRoot(@TempDir Path home) throws Exception {
        Path extBin = Files.createDirectories(
                home.resolve(".vscode").resolve("extensions").resolve("openai.chatgpt-0.4.12").resolve("bin").resolve("linux-x64"));
        Path codexExe = extBin.resolve("codex");
        Files.writeString(codexExe, "#!/bin/sh\necho codex 0.4.12\n");
        codexExe.toFile().setExecutable(true);

        List<Path> discovered = HarnessInstaller.discoverDynamicInstallDirs("codex", Map.of(), home.toString(), false);
        assertTrue(discovered.contains(extBin), "Expected extension arch bin dir in " + discovered);
        assertEquals(codexExe.toAbsolutePath().toString(),
                HarnessInstaller.findBinary("codex", discovered, false));

        // Selecting a desktop app root (e.g. Antigravity) expands to resources/app/bin automatically.
        Path agyRoot = Files.createDirectories(home.resolve("Antigravity"));
        Path agyBin = Files.createDirectories(agyRoot.resolve("resources").resolve("app").resolve("bin"));
        Path agyExe = agyBin.resolve("agy");
        Files.writeString(agyExe, "#!/bin/sh\necho agy 1.5.15\n");
        agyExe.toFile().setExecutable(true);

        List<Path> expanded = HarnessInstaller.expandConfiguredInstallRoot(agyRoot);
        assertTrue(expanded.contains(agyBin), "Expected resources/app/bin in " + expanded);
        assertEquals(agyExe.toAbsolutePath().toString(),
                HarnessInstaller.findBinary("agy", expanded, false));
    }

    @Test
    void discoverAntigravityDesktopInstallFindsWindowsMacAndLinuxAppInstalls(@TempDir Path tmp) throws Exception {
        // 1. Windows per-user Squirrel/Electron install (%LOCALAPPDATA%\Antigravity\app-2.38.0\Antigravity.exe)
        Path localAppData = Files.createDirectories(tmp.resolve("win-localappdata"));
        Path squirrelApp = Files.createDirectories(localAppData.resolve("Antigravity").resolve("app-2.38.0"));
        Path winExe = squirrelApp.resolve("Antigravity.exe");
        Files.writeString(winExe, "stub");
        Path pkgDir = Files.createDirectories(squirrelApp.resolve("resources").resolve("app"));
        Files.writeString(pkgDir.resolve("package.json"), "{\"name\":\"antigravity\",\"version\":\"2.38.0\"}");

        String foundWin = HarnessInstaller.discoverAntigravityDesktopInstall(
                Map.of("LOCALAPPDATA", localAppData.toString()), tmp.toString(), true, null);
        assertEquals(winExe.toAbsolutePath().toString(), foundWin);
        assertEquals("desktop 2.38.0", HarnessInstaller.readDesktopAppVersion(Path.of(foundWin)));

        // 2. Windows system-wide install (%ProgramFiles%\Antigravity\Antigravity.exe)
        Path progFiles = Files.createDirectories(tmp.resolve("win-progfiles"));
        Path sysApp = Files.createDirectories(progFiles.resolve("Antigravity"));
        Path sysExe = sysApp.resolve("Antigravity.exe");
        Files.writeString(sysExe, "stub");

        String foundSysWin = HarnessInstaller.discoverAntigravityDesktopInstall(
                Map.of("ProgramFiles", progFiles.toString()), tmp.toString(), true, null);
        assertEquals(sysExe.toAbsolutePath().toString(), foundSysWin);

        // 3. macOS user Applications .app bundle (~/Applications/Antigravity.app)
        Path macHome = Files.createDirectories(tmp.resolve("mac-home"));
        Path macApp = Files.createDirectories(macHome.resolve("Applications").resolve("Antigravity.app"));
        Path macBin = Files.createDirectories(macApp.resolve("Contents").resolve("MacOS")).resolve("Antigravity");
        Files.writeString(macBin, "#!/bin/sh\n");
        macBin.toFile().setExecutable(true);

        String foundMac = HarnessInstaller.discoverAntigravityDesktopInstall(
                Map.of(), macHome.toString(), false, null);
        assertEquals(macApp.toAbsolutePath().normalize().toString(), foundMac);

        // 4. Linux tarball install (~/Antigravity/Antigravity)
        Path linuxHome = Files.createDirectories(tmp.resolve("linux-home"));
        Path linuxBin = Files.createDirectories(linuxHome.resolve("Antigravity")).resolve("Antigravity");
        Files.writeString(linuxBin, "#!/bin/sh\n");
        linuxBin.toFile().setExecutable(true);

        String foundLinux = HarnessInstaller.discoverAntigravityDesktopInstall(
                Map.of(), linuxHome.toString(), false, null);
        assertEquals(linuxBin.toAbsolutePath().toString(), foundLinux);
    }

    @Test
    void discoverDesktopInstallFindsCodexAndClaudeDesktopApps(@TempDir Path tmp) throws Exception {
        // 1. Codex Desktop macOS .app bundle
        Path macHome = Files.createDirectories(tmp.resolve("mac-home"));
        Path codexApp = Files.createDirectories(macHome.resolve("Applications").resolve("Codex.app"));
        Path codexMacBin = Files.createDirectories(codexApp.resolve("Contents").resolve("MacOS")).resolve("Codex");
        Files.writeString(codexMacBin, "#!/bin/sh\n");
        codexMacBin.toFile().setExecutable(true);

        String foundCodexMac = HarnessInstaller.discoverDesktopInstall(
                "codex", Map.of(), macHome.toString(), false, null);
        assertEquals(codexApp.toAbsolutePath().normalize().toString(), foundCodexMac);

        // 2. Codex Desktop Windows install (%LOCALAPPDATA%\Programs\OpenAI\Codex\Codex.exe)
        Path localAppData = Files.createDirectories(tmp.resolve("win-localappdata"));
        Path codexWinExe = Files.createDirectories(localAppData.resolve("Programs").resolve("OpenAI").resolve("Codex"))
                .resolve("Codex.exe");
        Files.writeString(codexWinExe, "stub");

        String foundCodexWin = HarnessInstaller.discoverDesktopInstall(
                "codex", Map.of("LOCALAPPDATA", localAppData.toString()), tmp.toString(), true, null);
        assertEquals(codexWinExe.toAbsolutePath().toString(), foundCodexWin);

        // 3. Claude Desktop macOS .app bundle
        Path claudeApp = Files.createDirectories(macHome.resolve("Applications").resolve("Claude.app"));
        Path claudeMacBin = Files.createDirectories(claudeApp.resolve("Contents").resolve("MacOS")).resolve("Claude");
        Files.writeString(claudeMacBin, "#!/bin/sh\n");
        claudeMacBin.toFile().setExecutable(true);

        String foundClaudeMac = HarnessInstaller.discoverDesktopInstall(
                "claude", Map.of(), macHome.toString(), false, null);
        assertEquals(claudeApp.toAbsolutePath().normalize().toString(), foundClaudeMac);

        // 4. Claude Desktop Windows Squirrel install (%LOCALAPPDATA%\AnthropicClaude\app-1.2.3\claude.exe)
        Path claudeSquirrel = Files.createDirectories(localAppData.resolve("AnthropicClaude").resolve("app-1.2.3"));
        Path claudeWinExe = claudeSquirrel.resolve("claude.exe");
        Files.writeString(claudeWinExe, "stub");

        String foundClaudeWin = HarnessInstaller.discoverDesktopInstall(
                "claude", Map.of("LOCALAPPDATA", localAppData.toString()), tmp.toString(), true, null);
        assertEquals(claudeWinExe.toAbsolutePath().toString(), foundClaudeWin);

        // 5. Unknown harness returns null
        assertNull(HarnessInstaller.discoverDesktopInstall("gemini", Map.of(), macHome.toString(), false, null));
    }

    @Test
    void discoverAntigravityDesktopInstallFindsWindowsPathWingetScoopAndFallbackLocalAppData(@TempDir Path tmp)
            throws Exception {
        // 1. Missing LOCALAPPDATA falls back to <home>/AppData/Local/Programs/Antigravity/Antigravity.exe
        Path fallbackHome = Files.createDirectories(tmp.resolve("fallback-home"));
        Path fallbackExe = Files.createDirectories(
                fallbackHome.resolve("AppData").resolve("Local").resolve("Programs").resolve("Antigravity"))
                .resolve("Antigravity.exe");
        Files.writeString(fallbackExe, "stub");
        assertEquals(fallbackExe.toAbsolutePath().toString(),
                HarnessInstaller.discoverAntigravityDesktopInstall(Map.of(), fallbackHome.toString(), true, null));

        // 2. Windows PATH entry pointing at ...\Antigravity\bin discovers parent Antigravity.exe (quoted or unquoted)
        Path customInstall = Files.createDirectories(tmp.resolve("custom-root").resolve("Antigravity"));
        Path customBin = Files.createDirectories(customInstall.resolve("bin"));
        Files.writeString(customBin.resolve("antigravity.cmd"), "@echo off\n");
        Path customExe = customInstall.resolve("Antigravity.exe");
        Files.writeString(customExe, "stub");
        Path emptyHome = Files.createDirectories(tmp.resolve("empty-home"));
        assertEquals(customExe.toAbsolutePath().toString(),
                HarnessInstaller.discoverAntigravityDesktopInstall(
                        Map.of("Path", "C:\\Windows\\System32;\"" + customBin + "\""),
                        emptyHome.toString(), true, null));

        // 3. WinGet package layout (%LocalAppData%\Microsoft\WinGet\Packages\Google.Antigravity_*\Antigravity.exe)
        Path wingetLocal = Files.createDirectories(tmp.resolve("winget-local"));
        Path wingetExe = Files.createDirectories(wingetLocal.resolve("Microsoft").resolve("WinGet")
                .resolve("Packages").resolve("Google.Antigravity_8wekyb3d8bbwe")).resolve("Antigravity.exe");
        Files.writeString(wingetExe, "stub");
        assertEquals(wingetExe.toAbsolutePath().toString(),
                HarnessInstaller.discoverAntigravityDesktopInstall(
                        Map.of("LocalAppData", wingetLocal.toString()),
                        emptyHome.toString(), true, null));

        // 4. Scoop layout (<home>\scoop\apps\antigravity\current\Antigravity.exe)
        Path scoopHome = Files.createDirectories(tmp.resolve("scoop-home"));
        Path scoopExe = Files.createDirectories(
                scoopHome.resolve("scoop").resolve("apps").resolve("antigravity").resolve("current"))
                .resolve("Antigravity.exe");
        Files.writeString(scoopExe, "stub");
        assertEquals(scoopExe.toAbsolutePath().toString(),
                HarnessInstaller.discoverAntigravityDesktopInstall(Map.of(), scoopHome.toString(), true, null));
    }
}
