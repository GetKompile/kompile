/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.agent.acp.AcpEvent;
import ai.kompile.cli.common.agent.acp.FakeAcpServer;
import ai.kompile.cli.main.chat.PassthroughStreamParser;
import ai.kompile.cli.main.chat.PassthroughStreamParser.PassthroughEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link SubprocessAgentRunner}'s agy lane on the shared ACP session, against {@link FakeAcpServer}. */
class SubprocessAgentRunnerAgyAcpTest {

    @TempDir
    Path dir;
    private Path fake;
    private Path log;

    @BeforeEach
    void writeFake() throws IOException {
        fake = FakeAcpServer.write(dir);
        log = dir.resolve("acp.log");
    }

    private SubprocessAgentRunner runner() {
        SubprocessAgentRunner runner = new SubprocessAgentRunner("agy", dir.toString(), false, false,
                null, 0, null, null, null) {
            @Override
            protected String resolveHeadlessBinary() {
                return fake.toString();
            }
        };
        runner.setExtraEnvironment(new HashMap<>(Map.of("FAKE_ACP_LOG", log.toString())));
        return runner;
    }

    @Test
    void theRunnersHeadlessAgyTurnsRideOneAcpServerAndKeepTheConversation() throws Exception {
        SubprocessAgentRunner runner = runner();
        try {
            List<PassthroughEvent> events = new CopyOnWriteArrayList<>();
            SubprocessAgentRunner.NativeResult first = runner.runHeadless("hi", 10_000, events::add);
            assertEquals(0, first.exitCode(), first.error());
            assertEquals("S1", first.nativeSessionId());
            assertEquals(new PassthroughStreamParser.SessionInit("S1"), events.get(0));
            assertTrue(events.contains(new PassthroughStreamParser.ToolUse("t1", "read_file", "{\"Path\":\"a.txt\"}")));
            assertTrue(events.contains(new PassthroughStreamParser.TextChunk("world")));
            assertTrue(events.get(events.size() - 1) instanceof PassthroughStreamParser.TurnComplete);

            SubprocessAgentRunner.NativeResult second = runner.runHeadless("more", 10_000, event -> { });
            assertEquals(0, second.exitCode(), second.error());
            assertEquals("S1", second.nativeSessionId());
            assertEquals(1, FakeAcpServer.count(log, "ARGS"), "both turns ride the same server");
            assertEquals(1, FakeAcpServer.count(log, "METHOD session/new"));
            assertTrue(FakeAcpServer.logLines(log).stream().anyMatch(line -> line.startsWith("ARGS acp")),
                    FakeAcpServer.logLines(log).toString());
        } finally {
            runner.cleanup();
        }
    }

    @Test
    void aRestoredNativeSessionIsResumedNotRecreated() throws Exception {
        SubprocessAgentRunner runner = runner();
        try {
            runner.restoreNativeSession("S-saved");
            SubprocessAgentRunner.NativeResult result = runner.runHeadless("hi", 10_000, event -> { });
            assertEquals(0, result.exitCode(), result.error());
            assertEquals("S-saved", result.nativeSessionId());
            assertEquals(1, FakeAcpServer.count(log, "METHOD session/resume"));
            assertEquals(0, FakeAcpServer.count(log, "METHOD session/new"));
        } finally {
            runner.cleanup();
        }
    }

    @Test
    void agyHasNoPerTurnCommand() {
        assertTrue(SubprocessAgentRunner.runsOnAcp("agy"));
        assertTrue(SubprocessAgentRunner.runsOnAcp("Antigravity"));
        assertFalse(SubprocessAgentRunner.runsOnAcp("claude"));
        assertFalse(SubprocessAgentRunner.runsOnAcp(null));
        assertThrows(IllegalStateException.class, () -> SubprocessAgentRunner.buildManagedCommand(
                "agy", "agy", "hi", false, null, true, dir, null));
    }

    @Test
    void everyAcpEventHasItsPassthroughForm() {
        assertEquals(new PassthroughStreamParser.TextChunk("a"), AgyAcpEvents.toPassthrough(new AcpEvent.Text("a")));
        assertEquals(new PassthroughStreamParser.ThinkingChunk("t"),
                AgyAcpEvents.toPassthrough(new AcpEvent.Thought("t")));
        assertEquals(new PassthroughStreamParser.ToolUse("1", "read", "{}"),
                AgyAcpEvents.toPassthrough(new AcpEvent.ToolStarted("1", "read", "{}")));
        assertEquals(new PassthroughStreamParser.ToolUpdate("1", "read_file", "{\"Path\":\"a.txt\"}"),
                AgyAcpEvents.toPassthrough(new AcpEvent.ToolUpdated("1", "read_file", "{\"Path\":\"a.txt\"}")));
        assertEquals(new PassthroughStreamParser.ToolOutput("1", "read_file", "partial"),
                AgyAcpEvents.toPassthrough(new AcpEvent.ToolOutput("1", "read_file", "partial")));
        assertEquals(new PassthroughStreamParser.ToolComplete("1", "read", "out", 1, true),
                AgyAcpEvents.toPassthrough(new AcpEvent.ToolFinished("1", "read", "out", true)));
        PassthroughStreamParser.TurnComplete done = (PassthroughStreamParser.TurnComplete)
                AgyAcpEvents.toPassthrough(new AcpEvent.TurnUsage(7, 10, 5, 3, 1, 2));
        assertEquals(7, done.durationMs());
        assertEquals(10, done.inputTokens());
        assertEquals(5, done.outputTokens());
        assertEquals(3, done.cacheReadTokens());
        assertEquals(1, done.cacheCreationTokens());
    }

    @Test
    void restoringDesktopAgySessionPassesAppDataDirProactively() throws Exception {
        SubprocessAgentRunner runner = new SubprocessAgentRunner("agy", dir.toString(), false, false,
                null, 0, null, null, null) {
            @Override
            protected String resolveHeadlessBinary() {
                return fake.toString();
            }

            @Override
            protected String resolveAgyAppDataDir(String sessionId) {
                return "d1e0501f-65cc-4f22-86ea-6dfd3ceb03a8".equals(sessionId) ? "antigravity" : null;
            }
        };
        runner.setExtraEnvironment(new HashMap<>(Map.of("FAKE_ACP_LOG", log.toString())));
        try {
            runner.restoreNativeSession("d1e0501f-65cc-4f22-86ea-6dfd3ceb03a8");
            SubprocessAgentRunner.NativeResult result = runner.runHeadless("hi", 10_000, event -> { });
            assertEquals(0, result.exitCode(), result.error());
            assertEquals("d1e0501f-65cc-4f22-86ea-6dfd3ceb03a8", result.nativeSessionId());
            List<String> lines = FakeAcpServer.logLines(log);
            assertTrue(lines.stream().anyMatch(line -> line.startsWith("ARGS ")
                    && line.contains("--app-data-dir antigravity")), lines.toString());
        } finally {
            runner.cleanup();
        }
    }

    @Test
    void switchingAgysOwnAccountRestartsManagedPassthroughAcpServerAndResumes() throws Exception {
        Path geminiHome = dir.resolve("gemini-home");
        Path agyLogDir = geminiHome.resolve("antigravity-cli").resolve("log");
        Files.createDirectories(agyLogDir);
        Path firstLogin = agyLogDir.resolve("acp-login-20261211_200119-101.log");
        Files.writeString(firstLogin,
                "applyAuthResult: email=first@example.test, authMethod=consumer\n");
        Files.setLastModifiedTime(firstLogin, java.nio.file.attribute.FileTime.fromMillis(1_000_000L));

        SubprocessAgentRunner runner = runner();
        runner.setExtraEnvironment(new HashMap<>(Map.of(
                "FAKE_ACP_LOG", log.toString(),
                "GEMINI_HOME", geminiHome.toString())));
        try {
            SubprocessAgentRunner.NativeResult first = runner.runHeadless("hi", 10_000, event -> { });
            assertEquals(0, first.exitCode(), first.error());
            assertEquals("S1", first.nativeSessionId());
            assertEquals(1, FakeAcpServer.count(log, "ARGS"));

            Path secondLogin = agyLogDir.resolve("acp-login-20261212_090733-202.log");
            Files.writeString(secondLogin,
                    "applyAuthResult: email=second@example.test, authMethod=consumer\n");
            Files.setLastModifiedTime(secondLogin, java.nio.file.attribute.FileTime.fromMillis(2_000_000L));

            SubprocessAgentRunner.NativeResult second = runner.runHeadless("after switch", 10_000, event -> { });
            assertEquals(0, second.exitCode(), second.error());
            assertEquals("S1", second.nativeSessionId());
            assertEquals(2, FakeAcpServer.count(log, "ARGS"),
                    "switching agy's own login must restart the managed passthrough ACP server");
            assertEquals(1, FakeAcpServer.count(log, "METHOD session/resume"),
                    "restarted passthrough ACP server must resume the same conversation");
        } finally {
            runner.cleanup();
        }
    }

    @Test
    void buildManagedCommandEmitsExactResumeFlagsForEveryVendor() {
        List<String> claude = SubprocessAgentRunner.buildManagedCommand(
                "claude", "claude", "follow up", true, "claude-uuid-1", true, dir, null);
        assertTrue(claude.contains("--resume") && claude.contains("claude-uuid-1"), claude.toString());

        List<String> codex = SubprocessAgentRunner.buildManagedCommand(
                "codex", "codex", "follow up", true, "codex-uuid-1", true, dir, null);
        assertTrue(codex.contains("exec") && codex.contains("resume") && codex.contains("codex-uuid-1"), codex.toString());

        List<String> gemini = SubprocessAgentRunner.buildManagedCommand(
                "gemini", "gemini", "follow up", true, "gemini-uuid-1", true, dir, null);
        assertTrue(gemini.contains("--resume") && gemini.contains("gemini-uuid-1"), gemini.toString());

        List<String> qwen = SubprocessAgentRunner.buildManagedCommand(
                "qwen", "qwen", "follow up", true, "qwen-uuid-1", true, dir, null);
        assertTrue(qwen.contains("--resume") && qwen.contains("qwen-uuid-1"), qwen.toString());

        List<String> opencode = SubprocessAgentRunner.buildManagedCommand(
                "opencode", "opencode", "follow up", true, "ses_open123", true, dir, null);
        assertTrue(opencode.contains("--session") && opencode.contains("ses_open123"), opencode.toString());

        List<String> pi = SubprocessAgentRunner.buildManagedCommand(
                "pi", "pi", "follow up", true, "pi-uuid-1", true, dir, null);
        assertTrue(pi.contains("--session") && pi.contains("pi-uuid-1"), pi.toString());
    }

    @Test
    void crossAppDesktopResumeRetriesOnceInjectsDesktopMcpAndReusesServerOnTurnTwo() throws Exception {
        String previousBinary = System.getProperty("kompile.cli.binary");
        Path fakeKompile = dir.resolve("fake-kompile-cli");
        Files.writeString(fakeKompile, "#!/usr/bin/env bash\nexit 0\n");
        assertTrue(fakeKompile.toFile().setExecutable(true));

        Path geminiHome = dir.resolve("desktop-gemini-home");
        Files.createDirectories(geminiHome.resolve("antigravity"));
        Path customLog = dir.resolve("cross-app-acp.log");
        Path fakeCrossApp = dir.resolve("fake-agy-cross-app.sh");
        Files.writeString(fakeCrossApp, """
                #!/usr/bin/env bash
                log="$FAKE_ACP_LOG"
                echo "ARGS $*" >> "$log"
                if [[ -n "$KOMPILE_MCP_TOOLS_READY_FILE" ]]; then : > "$KOMPILE_MCP_TOOLS_READY_FILE"; fi
                app_dir="antigravity-cli"
                prev=""
                for a in "$@"; do
                  if [[ "$prev" == "--app-data-dir" ]]; then app_dir="$a"; fi
                  prev="$a"
                done
                while IFS= read -r line; do
                  id=""; method=""; sid=""
                  [[ $line =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  [[ $line =~ \\"method\\":\\"([^\\"]+)\\" ]] && method="${BASH_REMATCH[1]}"
                  [[ $line =~ \\"sessionId\\":\\"([^\\"]+)\\" ]] && sid="${BASH_REMATCH[1]}"
                  echo "METHOD $method $line" >> "$log"
                  case "$method" in
                    initialize)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"protocolVersion":1,"agentInfo":{"name":"Fake ACP"},"agentCapabilities":{},"authMethods":[{"id":"oauth-personal"}]}}' ;;
                    session/resume)
                      if [[ "$app_dir" != "antigravity" ]]; then
                        echo '{"jsonrpc":"2.0","id":'"$id"',"error":{"code":-32602,"message":"Session not found: '"$sid"' belongs to another app (app data dir \\"antigravity\\") and cannot be loaded or resumed here"}}'
                      else
                        echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"sessionId":"'"$sid"'"}}'
                      fi ;;
                    session/prompt)
                      echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"'"$sid"'","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"ok"}}}}'
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"stopReason":"end_turn"}}' ;;
                  esac
                done
                """);
        assertTrue(fakeCrossApp.toFile().setExecutable(true));

        System.setProperty("kompile.cli.binary", fakeKompile.toString());
        SubprocessAgentRunner runner = new SubprocessAgentRunner("agy", dir.toString(), false, true,
                null, 0, null, null, null) {
            @Override
            protected String resolveHeadlessBinary() {
                return fakeCrossApp.toString();
            }

            @Override
            protected String resolveAgyAppDataDir(String sessionId) {
                return null; // Force discovery via cross-app retry.
            }
        };
        runner.setExtraEnvironment(new HashMap<>(Map.of(
                "FAKE_ACP_LOG", customLog.toString(),
                "GEMINI_HOME", geminiHome.toString(),
                "KOMPILE_TOOL_SESSION_ID", "web-session-desktop")));
        try {
            runner.restoreNativeSession("d1e0501f-65cc-4f22-86ea-6dfd3ceb03a8");
            SubprocessAgentRunner.NativeResult turn1 = runner.runHeadless("first", 10_000, event -> { });
            assertEquals(0, turn1.exitCode(), turn1.error());

            Path desktopMcp = geminiHome.resolve("antigravity").resolve("mcp_config.json");
            assertTrue(Files.isRegularFile(desktopMcp),
                    "cross-app Desktop resume must inject antigravity/mcp_config.json");
            String desktopJson = Files.readString(desktopMcp);
            assertTrue(desktopJson.contains(fakeKompile.toString()), desktopJson);

            SubprocessAgentRunner.NativeResult turn2 = runner.runHeadless("second", 10_000, event -> { });
            assertEquals(0, turn2.exitCode(), turn2.error());

            List<String> lines = FakeAcpServer.logLines(customLog);
            long spawns = lines.stream().filter(l -> l.startsWith("ARGS ")).count();
            assertEquals(2, spawns, "Turn 2 must reuse the retried antigravity ACP server without a 3rd spawn: " + lines);
            assertTrue(lines.stream().anyMatch(l -> l.startsWith("METHOD session/resume ")
                    && l.contains("\"mcpServers\"") && l.contains("\"kompile\"")),
                    "session/resume must carry the Kompile stdio MCP server over ACP: " + lines);
        } finally {
            runner.cleanup();
            if (previousBinary == null) System.clearProperty("kompile.cli.binary");
            else System.setProperty("kompile.cli.binary", previousBinary);
        }
    }
}
