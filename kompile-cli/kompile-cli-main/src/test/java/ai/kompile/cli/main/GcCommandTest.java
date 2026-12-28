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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.main;

import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.gc.GcConfig;
import ai.kompile.cli.common.gc.KnownProjects;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code kompile gc}: CLI flags, action resolution, project scope, and help output. */
@TemporaryUserHome
class GcCommandTest {

    @Test
    void allProjectsAddsEveryRegisteredProjectToTheRunsProjectRoots(@TempDir Path work) throws Exception {
        Path current = Files.createDirectories(work.resolve("current/.kompile")).getParent().toRealPath();
        Path other = Files.createDirectories(work.resolve("other/.kompile")).getParent().toRealPath();
        Path kompileHome = Files.createDirectories(Path.of(System.getProperty("user.home"), ".kompile"));
        new ChatWorkspaceStore(kompileHome.resolve(KnownProjects.WORKSPACE_FILE)).register(other);

        GcCommand plain = new GcCommand();
        new CommandLine(plain).parseArgs("run");
        assertEquals(List.of(current), plain.buildOptions(GcConfig.load(), kompileHome, current).projectRoots());

        GcCommand all = new GcCommand();
        new CommandLine(all).parseArgs("run", "--all-projects", "--yes");
        assertEquals(List.of(current, other), all.buildOptions(GcConfig.load(), kompileHome, current).projectRoots());
    }

    @Test
    void bareYesApplyAndDryRunFalseExecuteDefaultRunInsteadOfDryRunReport() throws Exception {
        for (String[] cliArgs : new String[][]{{"-y"}, {"--yes"}, {"--apply"}, {"--dry-run=false"}}) {
            Path kompileHome = Files.createDirectories(Path.of(System.getProperty("user.home"), ".kompile"));
            Path staleTmp = Files.createDirectories(kompileHome.resolve("tmp")).resolve("stale-" + cliArgs[0].replaceAll("[^a-z]", ""));
            Files.writeString(staleTmp, "cleanup-me");
            Files.setLastModifiedTime(staleTmp, FileTime.from(Instant.now().minus(Duration.ofDays(10))));

            Capture result = runGc(cliArgs);
            assertEquals(0, result.exit(), "args=" + List.of(cliArgs) + " err=" + result.err());
            assertFalse(Files.exists(staleTmp), "stale temp file must be deleted for " + List.of(cliArgs));
            assertFalse(result.out().contains("Dry run: nothing was changed."), result.out());
        }
    }

    @Test
    void bareGcReportRendersExtrasBeforeTotalAndLeavesFilesUntouched() throws Exception {
        Path kompileHome = Files.createDirectories(Path.of(System.getProperty("user.home"), ".kompile"));
        Path staleTmp = Files.createDirectories(kompileHome.resolve("tmp")).resolve("keep-me");
        Files.writeString(staleTmp, "dry-run-only");
        Files.setLastModifiedTime(staleTmp, FileTime.from(Instant.now().minus(Duration.ofDays(10))));

        Capture result = runGc();
        assertEquals(0, result.exit(), result.err());
        assertTrue(Files.exists(staleTmp), "bare kompile gc must not delete anything");
        String out = result.out();
        int searchIdx = out.indexOf("search-index");
        int totalIdx = out.indexOf("total");
        int dryIdx = out.indexOf("Dry run: nothing was changed.");
        assertTrue(searchIdx >= 0 && searchIdx < totalIdx, out);
        assertTrue(totalIdx < dryIdx, out);
        assertTrue(out.contains("kompile gc --yes"), out);
    }

    @Test
    void reportWithApplyAndConflictingFlagsAndTargetAsActionFailWithClearHints() {
        Capture reportYes = runGc("report", "--yes");
        assertEquals(2, reportYes.exit());
        assertTrue(reportYes.err().contains("read-only"), reportYes.err());
        assertTrue(reportYes.err().contains("kompile gc --yes"), reportYes.err());

        Capture conflict = runGc("run", "--yes", "--dry-run=true");
        assertEquals(2, conflict.exit());
        assertTrue(conflict.err().contains("Cannot combine"), conflict.err());

        Capture targetAsAction = runGc("cache", "--yes");
        assertEquals(2, targetAsAction.exit());
        assertTrue(targetAsAction.err().contains("kompile gc run cache"), targetAsAction.err());

        Capture trashAsAction = runGc("trash");
        assertEquals(2, trashAsAction.exit());
        assertTrue(trashAsAction.err().contains("kompile gc purge trash --delete-conversations"), trashAsAction.err());
    }

    @Test
    void helpListsActionsTargetsAndExamples() {
        StringWriter out = new StringWriter();
        CommandLine cmd = new CommandLine(new GcCommand()).setOut(new PrintWriter(out));
        assertEquals(0, cmd.execute("--help"));
        String text = out.toString();
        assertTrue(text.contains("kompile gc --yes"), text);
        assertTrue(text.contains("--dry-run"), text);
        assertTrue(text.contains("Default (run):"), text);
        assertTrue(text.contains("external-caches"), text);
        assertTrue(text.contains("Examples:"), text);
    }

    private record Capture(int exit, String out, String err) {}

    private static Capture runGc(String... args) {
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
            int exit = new CommandLine(new GcCommand()).execute(args);
            return new Capture(exit,
                    outBuf.toString(StandardCharsets.UTF_8),
                    errBuf.toString(StandardCharsets.UTF_8));
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
    }
}
