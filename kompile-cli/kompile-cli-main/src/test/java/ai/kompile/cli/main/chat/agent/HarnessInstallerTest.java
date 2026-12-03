/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.agent;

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
}
