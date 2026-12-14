/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.ChatCommandCatalog;
import ai.kompile.cli.main.chat.ProcessesCommand;
import ai.kompile.cli.main.chat.exec.WebChatInput;
import ai.kompile.cli.main.chat.exec.WebCommandResolver;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ProcessLogBrowserTest {

    @TempDir
    Path temp;

    @Test
    void listsPagesSearchesGrepsAndEnforcesConfinementAcrossManagedScopes() throws Exception {
        Path workDir = temp.resolve("proj");
        Path kompileHome = temp.resolve("khome");

        write(workDir.resolve(".kompile/process-output/sess-a/proc-001.log"),
                "line1 start\nline2 compiling\nline3 ERROR: failed to link\nline4 retrying\nline5 BUILD SUCCESS\n");
        write(kompileHome.resolve("process-output/sess-g/proc-002.log"), "global output\n");
        write(kompileHome.resolve("logs/peer-listener.log"), "Peer listener listening on 0.0.0.0:7337\n");
        write(kompileHome.resolve("logs/subprocesses/graph-sub.log"), "graph subprocess healthy\n");
        write(kompileHome.resolve("logs/lsp/jdtls.log"), "jdtls ready\n");
        write(kompileHome.resolve("logs/.retention-sweep.stamp"), "ignore stamp\n");

        // Outside secret file + symlink inside managed dir must be ignored/rejected.
        Path secret = temp.resolve("outside-secret.log");
        write(secret, "TOP_SECRET\n");
        Files.createSymbolicLink(kompileHome.resolve("logs/symlink-escape.log"), secret);

        ObjectNode all = ProcessLogBrowser.listLogs(workDir, kompileHome, "all", "", 0, 50, null);
        assertTrue(all.path("ok").asBoolean());
        assertEquals(5, all.path("totalCount").asInt(), all.toPrettyString());
        assertFalse(all.toString().contains("symlink-escape.log"));
        assertFalse(all.toString().contains(".retention-sweep.stamp"));

        // Scope filter narrows cleanly.
        ObjectNode projOnly = ProcessLogBrowser.listLogs(workDir, kompileHome, "project", "", 0, 50, null);
        assertEquals(1, projOnly.path("totalCount").asInt());
        assertEquals("project:sess-a/proc-001.log", projOnly.path("logs").get(0).path("logId").asText());

        // Tail mode
        ObjectNode tailed = ProcessLogBrowser.readLog(workDir, kompileHome, "project:sess-a/proc-001.log",
                "tail", 1, 200, 2, null, null, null, 0, 100, null, null);
        assertTrue(tailed.path("ok").asBoolean());
        assertEquals(5L, tailed.path("totalLines").asLong());
        assertEquals(4L, tailed.path("startLine").asLong());
        assertEquals(5L, tailed.path("endLine").asLong());
        assertTrue(tailed.path("output").asText().contains("5\tline5 BUILD SUCCESS"));

        // Read (pagination) mode
        ObjectNode page1 = ProcessLogBrowser.readLog(workDir, kompileHome, "project:sess-a/proc-001.log",
                "read", 1, 2, 100, null, null, null, 0, 100, null, null);
        assertEquals(2, page1.path("returnedLines").asInt());
        assertTrue(page1.path("hasMore").asBoolean());
        assertTrue(page1.path("output").asText().contains("1\tline1 start"));
        assertTrue(page1.path("output").asText().contains("2\tline2 compiling"));

        // Search mode (case-insensitive literal + context)
        ObjectNode searched = ProcessLogBrowser.readLog(workDir, kompileHome, "project:sess-a/proc-001.log",
                "search", 1, 200, 100, "error: failed", null, true, 1, 100, null, null);
        assertEquals(1L, searched.path("totalMatches").asLong());
        assertTrue(searched.path("output").asText().contains("2-line2 compiling"));
        assertTrue(searched.path("output").asText().contains("3:line3 ERROR: failed to link"));
        assertTrue(searched.path("output").asText().contains("4-line4 retrying"));

        // Grep mode (regex)
        ObjectNode grepped = ProcessLogBrowser.readLog(workDir, kompileHome, "project:sess-a/proc-001.log",
                "grep", 1, 200, 100, null, "ERROR|SUCCESS", false, 0, 100, null, null);
        assertEquals(2L, grepped.path("totalMatches").asLong());

        // Path traversal & symlink escapes fail closed.
        assertThrows(IllegalArgumentException.class, () -> ProcessLogBrowser.readLog(
                workDir, kompileHome, "runtime:../outside-secret.log", "tail", 1, 100, 10, null, null, null, 0, 100, null, null));
        assertThrows(IOException.class, () -> ProcessLogBrowser.readLog(
                workDir, kompileHome, "runtime:symlink-escape.log", "tail", 1, 100, 10, null, null, null, 0, 100, null, null));
    }

    @Test
    void slashCommandsAndCliSubcommandsWorkEndToEnd() throws Exception {
        Path workDir = temp.resolve("cli-proj");
        Path kompileHome = temp.resolve("cli-home");
        write(workDir.resolve(".kompile/process-output/sess-1/proc-010.log"),
                "alpha\nbeta WARN something\ngamma done\n");

        // Catalog exposes /process-logs and /process-log for Web, mid-run, and passthrough.
        assertTrue(ChatCommandCatalog.isBuiltin("process-logs"));
        assertTrue(ChatCommandCatalog.isBuiltin("process-log"));
        assertEquals(ChatCommandCatalog.WebSupport.SUPPORTED, ChatCommandCatalog.webSupport("process-logs"));
        assertTrue(ChatCommandCatalog.answersDuringRun("process-logs"));
        assertTrue(ChatCommandCatalog.answersInPassthrough("process-logs"));

        // Slash list + search + read
        ProcessLogBrowser.SlashResult listed = ProcessLogBrowser.executeSlashCommand(
                "/process-logs", "project", workDir, kompileHome, null, null);
        assertTrue(listed.ok(), listed.text());
        assertTrue(listed.text().contains("project:sess-1/proc-010.log"), listed.text());

        ProcessLogBrowser.SlashResult searched = ProcessLogBrowser.executeSlashCommand(
                "/process-logs", "search project:sess-1/proc-010.log warn --context 1", workDir, kompileHome, null, null);
        assertTrue(searched.ok(), searched.text());
        assertTrue(searched.text().contains("2:beta WARN something"), searched.text());

        // WebCommandResolver dispatches /process-logs cleanly
        String prevHome = System.getProperty("kompile.home");
        System.setProperty("kompile.home", kompileHome.toString());
        try {
            var webRes = WebCommandResolver.resolve(
                    new WebChatInput(WebChatInput.VERSION, "/process-logs project", "", "sess-1"), workDir);
            assertEquals(WebCommandResolver.Status.COMPLETED, webRes.status());
            assertTrue(webRes.text().contains("project:sess-1/proc-010.log"), webRes.text());
        } finally {
            if (prevHome == null) System.clearProperty("kompile.home");
            else System.setProperty("kompile.home", prevHome);
        }

        // CLI `kompile processes logs --json` and `kompile processes log ... --json`
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream prevOut = System.out;
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        try {
            int rcList = new CommandLine(new ProcessesCommand()).execute(
                    "logs", "--working-dir", workDir.toString(), "--home", kompileHome.toString(), "--json");
            assertEquals(0, rcList);
            assertTrue(buf.toString(StandardCharsets.UTF_8).contains("project:sess-1/proc-010.log"));

            buf.reset();
            int rcRead = new CommandLine(new ProcessesCommand()).execute(
                    "log", "project:sess-1/proc-010.log", "--mode", "grep", "--pattern", "WARN",
                    "--working-dir", workDir.toString(), "--home", kompileHome.toString(), "--json");
            assertEquals(0, rcRead);
            assertTrue(buf.toString(StandardCharsets.UTF_8).contains("beta WARN something"));
        } finally {
            System.setOut(prevOut);
        }
    }

    @Test
    void listsAndReadsTranscriptCliLogsAndLlmFailureDumps() throws Exception {
        Path workDir = temp.resolve("diag-proj");
        Path kompileHome = temp.resolve("diag-home");
        write(kompileHome.resolve("logs/kompile-chat-web-8081.out.log"), "web harness started\n");
        write(kompileHome.resolve("logs/transcripts/sess-42/cli.log"), "21:16:00 WARN cli diagnostic\n");
        write(kompileHome.resolve("logs/llm-failures/20261214-err.json"), "{\"status\":500}\n");

        ObjectNode all = ProcessLogBrowser.listLogs(workDir, kompileHome, "all", "", 0, 50, null);
        assertEquals(3, all.path("totalCount").asInt(), all.toPrettyString());
        assertTrue(all.toString().contains("runtime:kompile-chat-web-8081.out.log"));
        assertTrue(all.toString().contains("transcript:sess-42/cli.log"));
        assertTrue(all.toString().contains("runtime:llm-failures/20261214-err.json"));

        ObjectNode transcripts = ProcessLogBrowser.listLogs(workDir, kompileHome, "transcript", "", 0, 50, null);
        assertEquals(1, transcripts.path("totalCount").asInt());
        assertEquals("transcript:sess-42/cli.log", transcripts.path("logs").get(0).path("logId").asText());

        ObjectNode cliLog = ProcessLogBrowser.readLog(workDir, kompileHome, "transcript:sess-42/cli.log",
                "tail", 1, 100, 50, null, null, null, 0, 100, null, null);
        assertTrue(cliLog.path("output").asText().contains("WARN cli diagnostic"));

        ObjectNode llmFail = ProcessLogBrowser.readLog(workDir, kompileHome, "runtime:llm-failures/20261214-err.json",
                "tail", 1, 100, 50, null, null, null, 0, 100, null, null);
        assertTrue(llmFail.path("output").asText().contains("\"status\":500"));
    }

    private static void write(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }
}
