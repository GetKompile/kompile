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

package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.common.KompileHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The OS-temp write ban, through the ShellMandatePolicy entry points every lane calls. */
class OsTmpWritePolicyTest {

    /** A project dir; JUnit puts it under the OS temp dir, which must stay writable. */
    @TempDir
    Path project;

    private EnforcerToolCallDecision native_(String tool, String json) {
        return ShellMandatePolicy.evaluateFromSerializedArgs(tool, json, project);
    }

    private EnforcerToolCallDecision shell(String command) {
        return ShellMandatePolicy.evaluateCommand("Bash", command, project);
    }

    private static void assertTmpBlock(EnforcerToolCallDecision decision, String context) {
        assertNotNull(decision, context);
        assertEquals(EnforcerToolCallDecision.Action.BLOCK, decision.getAction(), context);
        assertTrue(decision.getCorrectionPrompt().contains("system temp directory"), decision.getCorrectionPrompt());
        assertTrue(decision.getCorrectionPrompt().contains("$TMPDIR"), decision.getCorrectionPrompt());
    }

    @Test
    void providerNativeFileMutationsIntoTmpAreBlocked() {
        assertTmpBlock(native_("Write", "{\"file_path\":\"/tmp/unit-b-notes.md\",\"content\":\"x\"}"), "Write");
        assertTmpBlock(native_("Edit", "{\"file_path\":\"/tmp/a.txt\",\"old_string\":\"a\",\"new_string\":\"b\"}"), "Edit");
        assertTmpBlock(native_("NotebookEdit", "{\"notebook_path\":\"/private/tmp/n.ipynb\"}"), "NotebookEdit");
        assertTmpBlock(native_("mcp__kompile__edit_batch",
                "{\"edits\":[{\"file_path\":\"" + project.resolve("ok.txt") + "\"},{\"file_path\":\"/tmp/x/y.txt\"}]}"),
                "a batch entry");
    }

    @Test
    void projectKompileHomeAndNonTmpTargetsStayWritable() {
        assertNull(native_("Write", "{\"file_path\":\"" + project.resolve("notes/out.md") + "\"}"),
                "a project that lives under /tmp is still the project");
        assertNull(native_("Write", "{\"file_path\":\"notes/out.md\"}"), "relative to the project");
        Path scratch = KompileHome.homeDirectory().toPath().resolve("conversations/s1/tmp/out.md");
        assertNull(native_("Write", "{\"file_path\":\"" + scratch + "\"}"), "the Kompile tmp itself");
        assertNull(native_("Write", "{\"file_path\":\"/var/tmp/out.md\"}"), "only the system temp dir is in scope");
        assertNull(native_("Read", "{\"file_path\":\"/tmp/old.log\"}"), "reads are never inspected");
        assertNull(native_("Write", "{\"file_path\":\"/tmpfs/out.md\"}"), "a larger word is not /tmp");
    }

    @Test
    void shellWritesIntoTmpAreBlocked() {
        for (String command : List.of(
                "cp build/out.bin /tmp/out.bin",
                "mkdir -p /tmp/kompile-probe",
                "git clone https://example.com/r.git /tmp/repo",
                "tar -C /tmp -xzf bundle.tgz",
                "unzip bundle.zip -d \"/tmp/unpacked\"",
                "mktemp -d /tmp/dl4j-test-batch.XXXXXX",
                "report-tool --out=/tmp/report.json")) {
            assertTmpBlock(shell(command), command);
        }
    }

    @Test
    void changingIntoTmpIsBlockedEvenThoughCdIsReadOnly() {
        EnforcerToolCallDecision decision = shell("cd /tmp && cp a b");
        assertTmpBlock(decision, "cd /tmp");
        assertTrue(decision.getCorrectionPrompt().contains("Changing into"), decision.getCorrectionPrompt());
    }

    @Test
    void readsRemovalsFallbacksAndProjectPathsPass() {
        for (String command : List.of(
                "git -C /tmp/repo log -1",
                "wc -l /tmp/old.log",
                "rm -rf /tmp/kompile-probe",
                "rmdir /tmp/empty",
                "mktemp -d \"${TMPDIR:-/tmp}/dl4j-test-batch.XXXXXX\"",
                "cp a.txt " + project.resolve("b.txt"),
                // (cp into /var/tmp is the draft enforcer's out-of-tree copy, not this ban.)
                "unzip bundle.zip -d /var/tmp/unpacked",
                "unzip bundle.zip -d build/tmp/unpacked")) {
            assertNull(shell(command), command);
        }
    }
}
