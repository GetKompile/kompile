package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class UsageImportCommandTest {
    @TempDir Path temp;

    private static final Instant SINCE = Instant.parse("2026-11-01T00:00:00Z");
    private static final String SLUG_DIR = "-work-alpha";

    /** A user table pricing every anthropic model: input 1, cache write 5m 2, cache read 0.5, output 4 (per M). */
    private ModelPriceCatalog catalog() throws Exception {
        Path prices = temp.resolve("model-prices.json");
        Files.writeString(prices, """
                {"schemaVersion": 1, "version": "test-2026", "rules": [
                  {"provider": "anthropic", "model": "*", "input": 1, "cacheWrite5m": 2,
                   "cacheWrite1h": 3, "cacheRead": 0.5, "output": 4}
                ]}
                """);
        return ModelPriceCatalog.withOverride(prices);
    }

    @Test
    void sessionsAKompileChatOrWorkerDroveAreFoundByTheirTranscriptLinks() throws Exception {
        Path conversations = temp.resolve("conversations");
        Path links = conversations.resolve("kompile-chat-1").resolve("claude-code");
        Files.createDirectories(links);
        Files.writeString(links.resolve("claude-a.path"), "/x/claude-a.jsonl");
        Files.writeString(links.resolve("claude-a.jsonl"), "");
        Files.createDirectories(conversations.resolve("kompile-chat-2"));
        Files.writeString(conversations.resolve("kompile-chat-2.token-usage.jsonl"), "");

        assertEquals(Set.of("claude-a"), UsageImportCommand.kompileLinkedClaudeSessions(conversations));
        assertTrue(UsageImportCommand.kompileLinkedClaudeSessions(temp.resolve("absent")).isEmpty());
    }

    /**
     * Writes a Claude Code projects tree: sess-1 with a partially streamed message (msg_1 twice, the
     * final line carries output 40), a cached follow-up, a synthetic zero-usage line, a user line, a
     * malformed line, and a subagent log; plus a Kompile-launched session and a session before the window.
     */
    private Path fixtures() throws Exception {
        Path projects = temp.resolve("projects");
        Path slug = projects.resolve(SLUG_DIR);
        Files.createDirectories(slug.resolve("sess-1").resolve("subagents"));
        Files.writeString(slug.resolve("sess-1.jsonl"), String.join("\n",
                "{\"type\":\"assistant\",\"requestId\":\"req_1\",\"cwd\":\"/work/alpha\",\"timestamp\":\"2026-11-20T10:00:00.000Z\","
                        + "\"message\":{\"id\":\"msg_1\",\"model\":\"claude-opus-5-5\",\"usage\":{\"input_tokens\":100,"
                        + "\"cache_creation_input_tokens\":500,\"cache_read_input_tokens\":0,\"output_tokens\":10,"
                        + "\"cache_creation\":{\"ephemeral_5m_input_tokens\":500,\"ephemeral_1h_input_tokens\":0}}}}",
                "{\"type\":\"assistant\",\"requestId\":\"req_1\",\"cwd\":\"/work/alpha\",\"timestamp\":\"2026-11-20T10:00:00.000Z\","
                        + "\"message\":{\"id\":\"msg_1\",\"model\":\"claude-opus-5-5\",\"usage\":{\"input_tokens\":100,"
                        + "\"cache_creation_input_tokens\":500,\"cache_read_input_tokens\":0,\"output_tokens\":40,"
                        + "\"cache_creation\":{\"ephemeral_5m_input_tokens\":500,\"ephemeral_1h_input_tokens\":0}}}}",
                "{\"type\":\"user\",\"message\":{\"role\":\"user\",\"content\":\"hi\"}}",
                "{\"type\":\"assistant\",\"requestId\":\"req_2\",\"cwd\":\"/work/alpha\",\"timestamp\":\"2026-11-20T10:01:00.000Z\","
                        + "\"message\":{\"id\":\"msg_2\",\"model\":\"claude-opus-5-5\",\"usage\":{\"input_tokens\":200,"
                        + "\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":1000,\"output_tokens\":20}}}",
                "{\"type\":\"assistant\",\"requestId\":\"req_3\",\"cwd\":\"/work/alpha\",\"timestamp\":\"2026-11-20T10:02:00.000Z\","
                        + "\"message\":{\"id\":\"msg_3\",\"model\":\"<synthetic>\",\"usage\":{\"input_tokens\":0,"
                        + "\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":0,\"output_tokens\":0}}}",
                "{not json",
                "") + "\n");
        Files.writeString(slug.resolve("sess-1").resolve("subagents").resolve("agent-x.jsonl"),
                "{\"type\":\"assistant\",\"requestId\":\"req_9\",\"cwd\":\"/work/alpha\",\"timestamp\":\"2026-11-20T10:05:00.000Z\","
                        + "\"isSidechain\":true,\"message\":{\"id\":\"msg_9\",\"model\":\"claude-haiku-5-5\","
                        + "\"usage\":{\"input_tokens\":50,\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":0,"
                        + "\"output_tokens\":5}}}\n");
        Files.writeString(slug.resolve("sess-managed.jsonl"),
                "{\"type\":\"assistant\",\"requestId\":\"req_m\",\"cwd\":\"/work/alpha\",\"timestamp\":\"2026-11-20T11:00:00.000Z\","
                        + "\"message\":{\"id\":\"msg_m\",\"model\":\"claude-opus-5-5\",\"usage\":{\"input_tokens\":7,"
                        + "\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":0,\"output_tokens\":7}}}\n");
        Files.writeString(slug.resolve("sess-old.jsonl"),
                "{\"type\":\"assistant\",\"requestId\":\"req_old\",\"cwd\":\"/work/alpha\",\"timestamp\":\"2026-10-01T00:00:00.000Z\","
                        + "\"message\":{\"id\":\"msg_old\",\"model\":\"claude-opus-5-5\",\"usage\":{\"input_tokens\":9,"
                        + "\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":0,\"output_tokens\":9}}}\n");
        return projects;
    }

    private static boolean managedSess(String harness, String sessionId) {
        return "claude-code".equals(harness) && "sess-managed".equals(sessionId);
    }

    private UsageImportCommand.Result run(Path projects, Path conversations, boolean dryRun) throws Exception {
        return UsageImportCommand.importClaudeCode(projects, conversations, catalog(), SINCE, dryRun,
                UsageImportCommandTest::managedSess);
    }

    private static UsageImportCommand.SessionResult session(UsageImportCommand.Result result, String id) {
        return result.sessions().stream().filter(s -> s.sessionId().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void importsEachRequestOnceWithItsFinalCountPricedAndSubagentsInTheSameSession() throws Exception {
        Path conversations = temp.resolve("conversations");
        UsageImportCommand.Result result = run(fixtures(), conversations, false);

        UsageImportCommand.SessionResult sess1 = session(result, "sess-1");
        assertFalse(sess1.managed());
        assertEquals(3, sess1.imported(), "msg_1 (final count), msg_2 and the subagent's msg_9");
        assertEquals(1, sess1.subagentImported());
        assertEquals(0, sess1.unpriced());
        assertEquals(0.00211, sess1.usd(), 1e-9, "0.00126 + 0.00078 + 0.00007");
        assertEquals(1, result.malformedLines(), "the '{not json' line is counted, not imported");

        assertTrue(session(result, "sess-managed").managed(), "Kompile-launched sessions are skipped");
        assertTrue(result.sessions().stream().noneMatch(s -> s.sessionId().equals("sess-old")),
                "a session with nothing in the window is not reported");

        List<TokenUsageJournal.Entry> journaled = TokenUsageJournal.read(conversations, null,
                Instant.EPOCH, Instant.now().plusSeconds(60)).entries();
        assertEquals(3, journaled.size());
        assertTrue(journaled.stream().allMatch(e -> e.sessionId().equals("claude-code-sess-1")));
        assertTrue(journaled.stream().allMatch(e -> "import:claude-code".equals(e.detail().source())));
        assertTrue(journaled.stream().allMatch(e -> e.costUsd() != null), "every imported request is priced");
        TokenUsageJournal.Entry msg1 = journaled.stream()
                .filter(e -> "req_1".equals(e.detail().requestId())).findFirst().orElseThrow();
        assertEquals(40, msg1.output(), "the largest output for a repeated message id wins");
        assertEquals(500, msg1.detail().cacheWrite5m());
        TokenUsageJournal.Entry sub = journaled.stream()
                .filter(e -> "req_9".equals(e.detail().requestId())).findFirst().orElseThrow();
        assertEquals("x", sub.detail().agentId());
        assertEquals("subagent", sub.detail().querySource());
        assertEquals("claude-code", sub.agent());
        assertEquals("anthropic", sub.provider());
    }

    @Test
    void reimportingIsIdempotent() throws Exception {
        Path projects = fixtures();
        Path conversations = temp.resolve("conversations");
        run(projects, conversations, false);
        UsageImportCommand.Result again = run(projects, conversations, false);
        UsageImportCommand.SessionResult sess1 = session(again, "sess-1");
        assertEquals(0, sess1.imported());
        assertEquals(3, sess1.alreadyJournaled());
        assertEquals(3, TokenUsageJournal.read(conversations, null, Instant.EPOCH,
                Instant.now().plusSeconds(60)).entries().size(), "nothing counted twice");
    }

    @Test
    void aRequestTheLiveReceiverAlreadyJournaledIsNotCountedAgain() throws Exception {
        Path conversations = temp.resolve("conversations");
        TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, "claude-code-sess-1"),
                new TokenUsageJournal.Entry(Instant.parse("2026-11-20T10:00:00Z"), "claude-code-sess-1", "/work/alpha",
                        "claude-code", "anthropic", "claude-opus-5-5", 100, 40, 0, 500, null, 0,
                        new TokenUsageJournal.Detail(500, 0, "otel:claude-code", "req_1", null, null, null, null, null)),
                catalog());
        UsageImportCommand.Result result = run(fixtures(), conversations, false);
        UsageImportCommand.SessionResult sess1 = session(result, "sess-1");
        assertEquals(2, sess1.imported(), "msg_2 and the subagent's msg_9; req_1 was live-recorded");
        assertEquals(1, sess1.alreadyJournaled());
    }

    @Test
    void aDryRunPricesAndCountsButWritesNothing() throws Exception {
        Path conversations = temp.resolve("conversations");
        UsageImportCommand.Result result = run(fixtures(), conversations, true);
        assertEquals(3, session(result, "sess-1").imported());
        assertFalse(Files.exists(TokenUsageJournal.pathFor(conversations, "claude-code-sess-1")));
        String text = UsageImportCommand.render(result, temp, Instant.parse("2026-11-01T00:00:00Z"), true);
        assertTrue(text.contains("dry run: nothing written"), text);
        assertTrue(text.contains("Would import: 3 requests"), text);
    }

    @Test
    void theReportNamesEachSessionAndTheKompileLaunchedSkip() throws Exception {
        UsageImportCommand.Result result = run(fixtures(), temp.resolve("conversations"), false);
        String text = UsageImportCommand.render(result, temp, SINCE, false);
        assertTrue(text.contains("claude-code-sess-1"), text);
        assertTrue(text.contains("skipped 1: launched by Kompile"), text);
        assertFalse(text.contains("claude-code-sess-managed"), "a skipped session is counted, not listed");
        assertTrue(text.contains("1 malformed log lines skipped"), text);
    }

    @Test
    void aHeadlessSessionIsSkippedUnlessIncludedBecauseItsLauncherJournalsIt() throws Exception {
        Path projects = temp.resolve("headless-projects");
        Path slug = projects.resolve(SLUG_DIR);
        Files.createDirectories(slug);
        Files.writeString(slug.resolve("sess-p.jsonl"), String.join("\n",
                "{\"type\":\"user\",\"entrypoint\":\"sdk-cli\",\"message\":{\"role\":\"user\",\"content\":\"hi\"}}",
                "{\"type\":\"assistant\",\"entrypoint\":\"sdk-cli\",\"requestId\":\"req_p\",\"cwd\":\"/work/alpha\","
                        + "\"timestamp\":\"2026-11-20T10:00:00.000Z\",\"message\":{\"id\":\"msg_p\",\"model\":\"claude-opus-5-5\","
                        + "\"usage\":{\"input_tokens\":10,\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":0,"
                        + "\"output_tokens\":10}}}") + "\n");
        Path conversations = temp.resolve("conversations");

        UsageImportCommand.Result skipped = UsageImportCommand.importClaudeCode(projects, conversations, catalog(),
                SINCE, true, (h, id) -> false, false);
        assertTrue(session(skipped, "sess-p").managed());
        assertEquals(UsageImportCommand.SKIP_HEADLESS, session(skipped, "sess-p").skipReason());

        UsageImportCommand.Result included = UsageImportCommand.importClaudeCode(projects, conversations, catalog(),
                SINCE, true, (h, id) -> false, true);
        assertEquals(1, session(included, "sess-p").imported());
    }

    @Test
    void aKompileEntrypointSessionIsAlsoSkippedAsHeadlessUnlessIncluded() throws Exception {
        Path projects = temp.resolve("kompile-entrypoint-projects");
        Path slug = projects.resolve(SLUG_DIR);
        Files.createDirectories(slug);
        Files.writeString(slug.resolve("sess-kompile.jsonl"), String.join("\n",
                "{\"type\":\"user\",\"entrypoint\":\"kompile\",\"message\":{\"role\":\"user\",\"content\":\"hi\"}}",
                "{\"type\":\"assistant\",\"entrypoint\":\"kompile\",\"requestId\":\"req_k\",\"cwd\":\"/work/alpha\","
                        + "\"timestamp\":\"2026-11-20T10:00:00.000Z\",\"message\":{\"id\":\"msg_k\",\"model\":\"claude-opus-5-5\","
                        + "\"usage\":{\"input_tokens\":10,\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":0,"
                        + "\"output_tokens\":10}}}") + "\n");
        Path conversations = temp.resolve("conversations-kompile");

        UsageImportCommand.Result skipped = UsageImportCommand.importClaudeCode(projects, conversations, catalog(),
                SINCE, true, (h, id) -> false, false);
        assertTrue(session(skipped, "sess-kompile").managed());
        assertEquals(UsageImportCommand.SKIP_HEADLESS, session(skipped, "sess-kompile").skipReason());

        UsageImportCommand.Result included = UsageImportCommand.importClaudeCode(projects, conversations, catalog(),
                SINCE, true, (h, id) -> false, true);
        assertEquals(1, session(included, "sess-kompile").imported());
    }
}
