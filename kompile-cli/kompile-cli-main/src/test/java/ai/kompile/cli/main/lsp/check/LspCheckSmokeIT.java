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
 * limitations under the License.
 */

package ai.kompile.cli.main.lsp.check;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.lsp.LspServerManager;
import ai.kompile.cli.main.lsp.LspServerRegistry;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code lsp action=check} against a real language server (rust-analyzer). Skips cleanly when
 * rust-analyzer or cargo is not installed; never fails for a missing binary.
 */
@TemporaryUserHome
class LspCheckSmokeIT {

    @Test
    void realServerSeparatesCleanFromBrokenAndChecksStagedText(@TempDir Path tmp) throws Exception {
        // On PATH is not enough: ~/.cargo/bin/rust-analyzer is a rustup proxy that exits 1 when the
        // component is not installed.
        Assumptions.assumeTrue(runs("rust-analyzer", "--version"), "rust-analyzer not installed");
        Assumptions.assumeTrue(runs("cargo", "--version"), "cargo not installed");

        Files.writeString(tmp.resolve("Cargo.toml"), """
                [package]
                name = "check_smoke"
                version = "0.1.0"
                edition = "2021"
                """);
        Path src = Files.createDirectories(tmp.resolve("src"));
        Path clean = src.resolve("main.rs");
        Files.writeString(clean, "mod broken;\nfn main() { let x = 1; println!(\"{}\", x); }\n");
        Path broken = src.resolve("broken.rs");
        Files.writeString(broken, "pub fn f() { let y = ; }\n");
        Path overlay = Files.createDirectories(tmp.resolve("overlay/src"));
        Files.writeString(overlay.resolve("broken.rs"), "pub fn f() { let y = 2; let _ = y; }\n");

        LspCheckRunner runner = LspCheckRunner.forManager(LspServerManager.getInstance());
        LspCheckRunner.Request base = LspCheckRunner.Request.builder()
                .files(List.of(clean, broken)).workingDirectory(tmp)
                .timeoutMs(120_000).settleMs(2_000).build();

        LspCheckRunner.Report report = runner.run(base);
        System.out.println("[LspCheckSmokeIT] " + report.verdicts());
        assertEquals("PASS", report.fileOutcomes().get(clean), report.verdicts().toString());
        assertTrue(report.fileOutcomes().get(broken).startsWith("FAIL"), report.verdicts().toString());
        assertFalse(report.pass());

        LspCheckRunner.Report staged = runner.run(base.toBuilder().files(List.of(broken))
                .overlayDir(tmp.resolve("overlay")).overlayRoot(tmp).build());
        System.out.println("[LspCheckSmokeIT] staged " + staged.verdicts());
        assertTrue(staged.pass(), "the staged fix is what gets checked: " + staged.verdicts());
        assertEquals("pub fn f() { let y = ; }\n", Files.readString(broken), "the tree is untouched");

        LspCheckRunner.Report again = runner.run(base.toBuilder().files(List.of(broken)).build());
        assertFalse(again.pass(), "after the overlay check the server sees the tree bytes again: " + again.verdicts());
    }

    private static boolean runs(String... command) {
        if (LspServerRegistry.locate(command[0]).isEmpty()) {
            return false;
        }
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}
