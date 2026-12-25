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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainCommandTest {

    @Test
    void commandUsageTextIsSafeForManPageFormatting() {
        Set<CommandLine.Model.CommandSpec> visited =
                Collections.newSetFromMap(new IdentityHashMap<>());
        List<String> missingSummaries = new ArrayList<>();
        assertFormatSafe(new CommandLine(new MainCommand()).getCommandSpec(),
                visited, missingSummaries);
        assertTrue(missingSummaries.isEmpty(),
                "Commands without man-page summaries: " + missingSummaries);
    }

    private static void assertFormatSafe(
            CommandLine.Model.CommandSpec command,
            Set<CommandLine.Model.CommandSpec> visited,
            List<String> missingSummaries) {
        if (!visited.add(command)) return;
        String owner = command.qualifiedName(" ");
        boolean hasSummary = hasNonBlankLine(command.usageMessage().header())
                || hasNonBlankLine(command.usageMessage().description());
        if (!hasSummary) missingSummaries.add(owner);
        assertFormatSafe(owner, "header", command.usageMessage().header());
        assertFormatSafe(owner, "description", command.usageMessage().description());
        assertFormatSafe(owner, "footer", command.usageMessage().footer());
        command.subcommands().values().forEach(
                child -> assertFormatSafe(child.getCommandSpec(), visited, missingSummaries));
    }

    private static boolean hasNonBlankLine(String[] lines) {
        for (String line : lines) {
            if (line != null && !line.isBlank()) return true;
        }
        return false;
    }

    private static void assertFormatSafe(String owner, String field, String[] lines) {
        for (String line : lines) {
            assertDoesNotThrow(() -> String.format(line),
                    () -> owner + " has a man-page-unsafe " + field + ": " + line);
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void jlineAlternateCharsetIsDisabledSoBoxDrawingNeverDegradesToAcsMnemonics() throws Exception {
        String previous = System.getProperty("org.jline.utils.disableAlternateCharset");
        System.clearProperty("org.jline.utils.disableAlternateCharset");
        try {
            java.lang.reflect.Method configure =
                    MainCommand.class.getDeclaredMethod("configureJLineRendering");
            configure.setAccessible(true);
            configure.invoke(null);

            assertEquals("true", System.getProperty("org.jline.utils.disableAlternateCharset"),
                    "MainCommand must opt out of JLine's alt-charset box-drawing substitution "
                            + "before any AttributedString use — otherwise real Unicode "
                            + "box-drawing characters (panels, activity-view headers) can "
                            + "render as literal ACS mnemonic letters ('q', 'x', ...) under "
                            + "tmux when the smacs/rmacs framing does not survive a redraw");
        } finally {
            if (previous == null) {
                System.clearProperty("org.jline.utils.disableAlternateCharset");
            } else {
                System.setProperty("org.jline.utils.disableAlternateCharset", previous);
            }
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void delegatedDistributionBinaryReceivesResolvedInstallRoot(@TempDir Path tempDir) throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("bin"));
        Files.createDirectories(tempDir.resolve("lib"));
        Path observedRoot = tempDir.resolve("observed-root");
        Path componentBinary = binDir.resolve("kompile-component");
        String outputPath = observedRoot.toString().replace("'", "'\"'\"'");
        Files.writeString(componentBinary,
                "#!/bin/sh\nprintf '%s' \"$KOMPILE_INSTALL_DIR\" > '" + outputPath + "'\n");
        assertTrue(componentBinary.toFile().setExecutable(true));

        String previousInstallDir = System.getProperty("kompile.install.dir");
        try {
            System.setProperty("kompile.install.dir", tempDir.toString());
            int exitCode = new MainCommand.DelegatingCommand("kompile-component", "test").call();

            assertEquals(0, exitCode);
            assertEquals(tempDir.toFile().getAbsolutePath(), Files.readString(observedRoot));
        } finally {
            if (previousInstallDir == null) {
                System.clearProperty("kompile.install.dir");
            } else {
                System.setProperty("kompile.install.dir", previousInstallDir);
            }
        }
    }

    @Test
    void topLevelPromptShorthandParsesAndDelegatesWithoutBreakingSubcommands(@TempDir Path workDir) {
        MainCommand main = new MainCommand();
        CommandLine cli = new CommandLine(main);
        CommandLine.ParseResult parsed = cli.parseArgs(
                "-p", "Summarize the repo",
                "--json",
                "--model", "gpt-5.4",
                "-C", workDir.toString());
        assertFalse(parsed.hasSubcommand());
        assertEquals("Summarize the repo", main.prompt);
        assertTrue(main.json);
        assertEquals("gpt-5.4", main.model);
        assertEquals(workDir.toString(), main.cwd);

        // Conflicting --quiet + --json exercises ExecCommand.run(...) validation cleanly.
        int exit = new CommandLine(new MainCommand()).execute("-p", "hello", "-q", "--json");
        assertEquals(2, exit);

        // Subcommand '-p' (chat --port) remains completely unaffected by top-level '-p'.
        CommandLine chatCli = new CommandLine(new MainCommand());
        CommandLine.ParseResult chatParsed = chatCli.parseArgs("chat", "-p", "8081");
        assertTrue(chatParsed.hasSubcommand());
        assertEquals("chat", chatParsed.subcommand().commandSpec().name());
        assertTrue(chatParsed.subcommand().hasMatchedOption("-p"));
    }

    @Test
    void metadataAndProtocolInvocationsSkipStartupMaintenance() {
        assertTrue(MainCommand.isMetadataOnlyRequest(new String[]{"--version"}));
        assertTrue(MainCommand.isMetadataOnlyRequest(new String[]{"-V"}));
        assertTrue(MainCommand.isMetadataOnlyRequest(new String[]{"--help"}));
        assertTrue(MainCommand.isMetadataOnlyRequest(new String[]{"-h"}));
        assertTrue(MainCommand.isMetadataOnlyRequest(new String[]{"gc", "--help"}));
        assertTrue(MainCommand.isMetadataOnlyRequest(new String[]{"gc", "-h"}));
        assertTrue(MainCommand.isMetadataOnlyRequest(new String[]{"chat", "--help"}));
        assertTrue(MainCommand.isMetadataOnlyRequest(new String[]{"passthrough", "--help"}));
        assertFalse(MainCommand.isMetadataOnlyRequest(new String[]{"passthrough", "claude", "--help"}));
        assertFalse(MainCommand.isMetadataOnlyRequest(new String[]{"chat"}));
        assertFalse(MainCommand.isMetadataOnlyRequest(new String[]{"gc", "--yes"}));

        assertFalse(MainCommand.shouldBootstrapNativeLibraries(new String[]{"gc"}, true));
        assertFalse(MainCommand.shouldBootstrapNativeLibraries(new String[]{"gc", "--help"}, true));
        assertFalse(MainCommand.shouldBootstrapNativeLibraries(new String[]{"chat", "--help"}, true));
        assertTrue(MainCommand.shouldBootstrapNativeLibraries(new String[]{"chat"}, true));

        // On JVM launches, chat / mcp-stdio / doctor defer multi-GB native extraction until local-runtime use
        assertFalse(MainCommand.shouldBootstrapNativeLibraries(new String[]{"chat"}, false));
        assertFalse(MainCommand.shouldBootstrapNativeLibraries(new String[]{"mcp-stdio"}, false));
        assertFalse(MainCommand.shouldBootstrapNativeLibraries(new String[]{"doctor"}, false));
        assertFalse(MainCommand.shouldBootstrapNativeLibraries(new String[]{"passthrough"}, false));
        assertFalse(MainCommand.shouldBootstrapNativeLibraries(new String[]{"resume"}, false));
        assertTrue(MainCommand.shouldBootstrapNativeLibraries(new String[]{"crawl"}, false));

        assertFalse(MainCommand.shouldRunStartupMaintenance(new String[]{"--version"}));
        assertFalse(MainCommand.shouldRunStartupMaintenance(new String[]{"gc"}));
        assertFalse(MainCommand.shouldRunStartupMaintenance(new String[]{"gc", "--help"}));
        assertFalse(MainCommand.shouldRunStartupMaintenance(new String[]{"mcp-stdio"}));
        assertFalse(MainCommand.shouldRunStartupMaintenance(new String[]{"serve"}));
        assertFalse(MainCommand.shouldRunStartupMaintenance(new String[]{"daemon"}));
        assertTrue(MainCommand.shouldRunStartupMaintenance(new String[]{"chat"}));
    }
}
