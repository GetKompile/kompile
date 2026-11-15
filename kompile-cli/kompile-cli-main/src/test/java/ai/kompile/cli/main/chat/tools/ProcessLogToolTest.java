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
 *  limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessLogToolTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @TempDir
    Path tempDir;

    private CoordinationStateManager coordinator;
    private BackgroundProcessManager processes;
    private ProcessLogTool tool;
    private String processId;

    @BeforeEach
    void setUp() {
        coordinator = new CoordinationStateManager(tempDir, "log-owner", OM, tempDir.resolve("system-coordination"));
        coordinator.registerAgent("process log test", null, "codex", 0,
                ProcessHandle.current().pid(), "tool-transcript", null);
        processes = new BackgroundProcessManager("log-owner", tempDir);
        tool = new ProcessLogTool(processes, coordinator);
        processId = processes.registerVirtual(BackgroundProcessManager.ProcessKind.COMMAND,
                "mvn test", "build", ProcessHandle.current().pid(), Map.of()).getId();
        for (int i = 1; i <= 30; i++) {
            String line = switch (i) {
                case 10 -> "[ERROR] Compilation failure in Foo.java";
                case 20 -> "[error] lowercase failure";
                case 25 -> "Tests run: 5, Failures: 1";
                default -> "line " + i;
            };
            assertTrue(processes.appendVirtualOutput(processId, line));
        }
    }

    @AfterEach
    void tearDown() {
        processes.close();
        coordinator.shutdown();
    }

    @Test
    void readPagesLineNumberedFromOffset() throws Exception {
        ToolResult result = tool.execute(params("read").put("offset", 9).put("limit", 3), null);

        assertFalse(result.isError(), result.getOutput());
        String out = result.getOutput();
        assertTrue(out.contains("     9\tline 9"), out);
        assertTrue(out.contains("    10\t[ERROR] Compilation failure in Foo.java"), out);
        assertTrue(out.contains("    11\tline 11"), out);
        assertFalse(out.contains("line 12"), out);
        assertTrue(out.contains("lines 9-11 of 30 (continue with offset=12)"), out);
    }

    @Test
    void readPastEndReportsLength() throws Exception {
        ToolResult result = tool.execute(params("read").put("offset", 99), null);

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("offset 99 is past the end; log has 30 lines"), result.getOutput());
    }

    @Test
    void tailReturnsLastLinesWithTheirNumbers() throws Exception {
        ToolResult result = tool.execute(params("tail").put("tail_lines", 2), null);

        assertFalse(result.isError(), result.getOutput());
        String out = result.getOutput();
        assertTrue(out.contains("(28 earlier lines; read with offset)"), out);
        assertTrue(out.contains("    29\tline 29"), out);
        assertTrue(out.contains("    30\tline 30"), out);
        assertFalse(out.contains("line 28"), out);
    }

    @Test
    void searchIsLiteralAndCaseInsensitiveByDefault() throws Exception {
        ToolResult result = tool.execute(params("search").put("query", "[error]"), null);

        assertFalse(result.isError(), result.getOutput());
        String out = result.getOutput();
        assertTrue(out.contains("    10:[ERROR] Compilation failure"), out);
        assertTrue(out.contains("    20:[error] lowercase failure"), out);
        assertTrue(out.contains("2 matches in 30 lines"), out);
    }

    @Test
    void grepIsRegexCaseSensitiveWithContextAndSeparators() throws Exception {
        ToolResult result = tool.execute(params("grep").put("pattern", "fail(ure|ures)").put("context_lines", 1), null);

        assertFalse(result.isError(), result.getOutput());
        String out = result.getOutput();
        // Line 10 has "failure", line 20 "failure", line 25 "Failures" (capital F: not matched).
        assertTrue(out.contains("     9-line 9\n    10:[ERROR] Compilation failure in Foo.java\n    11-line 11\n--\n"), out);
        assertTrue(out.contains("    19-line 19\n    20:[error] lowercase failure\n    21-line 21"), out);
        assertFalse(out.contains("25:"), out);
        assertTrue(out.contains("2 matches in 30 lines"), out);
    }

    @Test
    void grepCapsShownMatchesButCountsAll() throws Exception {
        ToolResult result = tool.execute(params("grep").put("pattern", "^line").put("max_matches", 3)
                .put("offset", 5), null);

        assertFalse(result.isError(), result.getOutput());
        String out = result.getOutput();
        assertTrue(out.contains("     5:line 5") && out.contains("     7:line 7"), out);
        assertFalse(out.contains("8:line 8"), out);
        assertTrue(out.contains("23 matches from line 5 in 30 lines (showing first 3"), out);
        assertEquals(23L, ((Number) result.getMetadata().get("matches")).longValue());
    }

    @Test
    void invalidRegexAndMissingArgumentsAreErrors() throws Exception {
        assertTrue(tool.execute(params("grep").put("pattern", "("), null).isError());
        assertTrue(tool.execute(params("grep"), null).isError());
        assertTrue(tool.execute(params("search"), null).isError());
        assertTrue(tool.execute(params("bogus"), null).isError());
        ToolResult missing = tool.execute(OM.createObjectNode().put("action", "read").put("process_id", "proc-999"), null);
        assertTrue(missing.isError());
        assertTrue(missing.getOutput().contains("Process not found: proc-999"), missing.getOutput());
    }

    @Test
    void resolvesLocalProcessByOsPid() throws Exception {
        ToolResult result = tool.execute(OM.createObjectNode().put("action", "tail")
                .put("process_id", String.valueOf(ProcessHandle.current().pid())).put("tail_lines", 1), null);

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().startsWith("[" + processId + "]"), result.getOutput());
        assertTrue(result.getOutput().contains("line 30"), result.getOutput());
    }

    @Test
    void readsSharedProcessLogFromCoordination() throws Exception {
        Path sharedLog = tempDir.resolve("shared.log");
        Files.write(sharedLog, new byte[]{'o', 'k', '\n', (byte) 0xC3, (byte) 0x28, '\n', 'e', 'n', 'd', '\n'});
        coordinator.publishProcess("proc-777", "make", "other session build", 0L, "COMPLETED",
                sharedLog.toString(), "builder");

        ToolResult result = tool.execute(OM.createObjectNode().put("action", "search")
                .put("process_id", "proc-777").put("query", "end"), null);

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().startsWith("[proc-777] shared:"), result.getOutput());
        // Line 2 is malformed UTF-8: decoded leniently, so line 3 is still found.
        assertTrue(result.getOutput().contains("     3:end"), result.getOutput());
    }

    @Test
    void missingLogFileIsReportedNotFailed() throws Exception {
        String empty = processes.registerVirtual(BackgroundProcessManager.ProcessKind.COMMAND,
                "true", "no output", Map.of()).getId();

        ToolResult result = tool.execute(OM.createObjectNode().put("action", "tail").put("process_id", empty), null);

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("(no output"), result.getOutput());
    }

    private ObjectNode params(String action) {
        return OM.createObjectNode().put("action", action).put("process_id", processId);
    }
}
