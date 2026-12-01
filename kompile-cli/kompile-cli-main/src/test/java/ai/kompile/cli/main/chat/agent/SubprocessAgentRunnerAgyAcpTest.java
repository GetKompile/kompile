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
            assertTrue(events.contains(new PassthroughStreamParser.ToolUse("read_file", "{\"Path\":\"a.txt\"}")));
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
        assertEquals(new PassthroughStreamParser.ToolUse("read", "{}"),
                AgyAcpEvents.toPassthrough(new AcpEvent.ToolStarted("1", "read", "{}")));
        assertEquals(new PassthroughStreamParser.ToolComplete("read", "out", 1, true),
                AgyAcpEvents.toPassthrough(new AcpEvent.ToolFinished("1", "read", "out", true)));
        PassthroughStreamParser.TurnComplete done = (PassthroughStreamParser.TurnComplete)
                AgyAcpEvents.toPassthrough(new AcpEvent.TurnUsage(7, 10, 5, 3, 1, 2));
        assertEquals(7, done.durationMs());
        assertEquals(10, done.inputTokens());
        assertEquals(5, done.outputTokens());
        assertEquals(3, done.cacheReadTokens());
        assertEquals(1, done.cacheCreationTokens());
    }
}
