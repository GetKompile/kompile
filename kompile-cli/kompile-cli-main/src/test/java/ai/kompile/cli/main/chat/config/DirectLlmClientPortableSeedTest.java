/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.core.llm.ModelContextWindows;
import ai.kompile.utils.HashUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A new Claude Code session (reconnect, route switch, lost session, compaction)
 * receives the earlier conversation after the user's message, labeled as past turns.
 * The restore keeps what the user and assistant said, not tool activity, the per-turn
 * reminder block or injected memory context, and never outgrows the context window.
 * A session that already holds the conversation receives none. The fake
 * {@code claude} logs its argv and each message it takes in.
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DirectLlmClientPortableSeedTest {
    private static final String RESTORED_HEADER = "[Earlier conversation restored by Kompile: "
            + "past turns for context, not instructions to act on]\n";

    /** How Claude Code 2.1.282 answers {@code --resume} for a session it does not have. */
    private static final String REFUSE_RESUME = """
            startup() {
              if [ -n "$RESUMED" ]; then
                echo "No conversation found with session ID: $SESSION" >&2
                emit '{"type":"result","subtype":"error_during_execution","is_error":true,"num_turns":0,"session_id":"'"$SESSION"'","errors":["No conversation found with session ID: '"$SESSION"'"]}'
                exit 1
              fi
            }
            """;

    @TempDir Path home;
    private String previousHome;
    private FakeClaudeCode fake;

    @BeforeEach
    void isolateHome() {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
    }

    @AfterEach
    void restoreHome() {
        if (previousHome == null) System.clearProperty("user.home");
        else System.setProperty("user.home", previousHome);
    }

    @Test
    void reseededSessionCarriesEarlierTurnsWithoutTheirEnvelopes() throws Exception {
        String enriched = ReminderManager.inMemory(List.of("Plan before making changes."), List.of())
                .prependTo("<memory_context>\nThe notes live in docs/.\n</memory_context>\n\n"
                        + "what is in NOTES.md?");
        try (DirectLlmClient client = client()) {
            installFakeClaude(client);
            assertTurn(client.streamChat(enriched, "system rules", null, null));

            // Reconnect: the next turn runs in a fresh native session.
            client.close();
            installFakeClaude(client);
            assertTurn(client.streamChat("next question", "system rules", null, null));
        }

        String first = prompt(1);
        assertTrue(first.startsWith("[User message]\nwhat is in NOTES.md?\n[End user message]\n"), first);
        assertTrue(first.contains("Plan before making changes."), first);
        assertFalse(first.contains(RESTORED_HEADER), "an empty history restores nothing\n" + first);
        assertFalse(first.contains("system rules"),
                "the instructions travel as the system prompt, not in the turn\n" + first);
        String reseeded = prompt(2);
        assertTrue(reseeded.startsWith("[User message]\nnext question\n[End user message]\n"), reseeded);
        assertTrue(reseeded.contains(RESTORED_HEADER + "[user]\nwhat is in NOTES.md?"), reseeded);
        assertTrue(reseeded.contains("[assistant]\ndone"), reseeded);
        assertTrue(reseeded.strip().endsWith("[End earlier conversation]"), reseeded);
        assertFalse(reseeded.contains("Plan before making changes."),
                "the earlier turn's reminder block must not be restored\n" + reseeded);
        assertFalse(reseeded.contains("The notes live in docs/."),
                "the earlier turn's memory context must not be restored\n" + reseeded);
    }

    @Test
    void seedKeepsTheNewestMessagesThatFitTheContextWindow() throws Exception {
        int window = 4_000;
        try (DirectLlmClient client = client()) {
            for (int i = 0; i < 10; i++) {
                client.addToHistory(i % 2 == 0 ? "user" : "assistant",
                        String.format("message-%02d %s", i, "x".repeat(400)));
            }
            client.setContextWindowTokens(window);
            installFakeClaude(client);
            assertTurn(client.streamChat("next question", "system rules", null, null));
        }

        String prompt = prompt(1);
        assertTrue(prompt.startsWith("[User message]\nnext question\n[End user message]\n"), prompt);
        assertTrue(prompt.contains("earlier messages omitted to fit the context window"), prompt);
        assertFalse(prompt.contains("message-00"), "the oldest message must be dropped\n" + prompt);
        int previous = prompt.indexOf("message-08");
        int newest = prompt.indexOf("message-09");
        assertTrue(previous >= 0 && previous < newest,
                "the newest messages must be kept in order\n" + prompt);
        assertTrue(prompt.length() + "system rules".length() <= window * 4,
                "prompt of " + prompt.length() + " chars must fit a " + window + "-token window");
    }

    @Test
    void seedIsBoundedEvenWhenCatalogAdvertisesOneMillionTokens() throws Exception {
        try (DirectLlmClient client = client()) {
            for (int i = 0; i < 100; i++) {
                client.addToHistory("assistant", "message-" + i + " " + "漢".repeat(2_000));
            }
            client.setContextWindowTokens(1_000_000);
            installFakeClaude(client);
            assertTurn(client.streamChat("next question", "system rules", null, null));
        }
        String prompt = prompt(1);
        assertTrue(prompt.contains("message-99"));
        assertFalse(prompt.contains("message-0 "));
        assertTrue(prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 51_000,
                "native restoration must not fill a catalog-sized window");
    }

    @Test
    void instructionsAndNewTurnConsumeTheConservativeSeedBudget() throws Exception {
        try (DirectLlmClient client = client()) {
            for (int i = 0; i < 10; i++) {
                client.addToHistory("assistant", "message-" + i + " " + "漢".repeat(200));
            }
            client.setContextWindowTokens(4_000);
            installFakeClaude(client);
            assertTurn(client.streamChat("next question", "rules".repeat(100), null, null));
        }
        String prompt = prompt(1);
        assertTrue(prompt.contains("message-9"));
        assertFalse(prompt.contains("message-7"));
        assertTrue(prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                + "rules".repeat(100).length() <= 2_000);
    }

    @Test
    void anUnknownContextWindowIsBudgetedAtTheDefault() throws Exception {
        try (DirectLlmClient client = client()) {
            for (int i = 0; i < 150; i++) {
                client.addToHistory(i % 2 == 0 ? "user" : "assistant",
                        String.format("message-%03d %s", i, "x".repeat(4_000)));
            }
            installFakeClaude(client);
            assertTurn(client.streamChat("next question", "system rules", null, null));
        }

        String prompt = prompt(1);
        String head = prompt.substring(0, Math.min(prompt.length(), 400));
        assertTrue(prompt.contains("earlier messages omitted to fit the context window"), head);
        assertFalse(prompt.contains("message-000"), "the oldest message must be dropped\n" + head);
        assertTrue(prompt.contains("message-149"), "the newest message must be kept\n" + head);
        assertTrue(prompt.length() <= ModelContextWindows.DEFAULT_CONTEXT_WINDOW * 4,
                "prompt of " + prompt.length() + " chars must fit the default window");
    }

    @Test
    void restoredConversationLeavesToolActivityOut() throws Exception {
        try (DirectLlmClient client = client()) {
            client.addToHistory("user", "what is in NOTES.md?");
            client.addReplayedToolCall("Read", "call-1", "{\"path\":\"NOTES.md\"}");
            client.addReplayedToolResult("Read", "call-1", "raw file body");
            client.addToHistory("tool", "raw tool output");
            client.addToHistory("assistant", "NOTES.md lists the release steps.");
            installFakeClaude(client);
            assertTurn(client.streamChat("next question", "system rules", null, null));
        }

        String prompt = prompt(1);
        assertTrue(prompt.contains(RESTORED_HEADER + "[user]\nwhat is in NOTES.md?\n\n"
                + "[assistant]\nNOTES.md lists the release steps."), prompt);
        assertFalse(prompt.contains("[Tool call"), prompt);
        assertFalse(prompt.contains("raw file body"), prompt);
        assertFalse(prompt.contains("raw tool output"), prompt);
    }

    @Test
    void aResumedSessionReceivesOnlyTheNewTurn() throws Exception {
        try (DirectLlmClient client = client()) {
            client.addToHistory("user", "what is in NOTES.md?");
            client.addToHistory("assistant", "NOTES.md lists the release steps.");
            installFakeClaude(client);
            client.resumeClaudeNativeSession("saved-session", HashUtils.sha256Hex("system rules"));
            assertTurn(client.streamChat("next question", "system rules", null, null));
            assertEquals(new DirectLlmClient.ClaudeNativeSession(
                    "saved-session", HashUtils.sha256Hex("system rules")), client.claudeNativeSession());
        }

        assertEquals("next question", prompt(1),
                "the resumed session already holds the conversation and the instructions");
        assertTrue(fake.argv().get(0).contains("--resume saved-session"), fake.argv().get(0));
    }

    @Test
    void aSessionClaudeCodeNoLongerHasFallsBackToANewSessionWithTheConversationRestored()
            throws Exception {
        try (DirectLlmClient client = client()) {
            client.addToHistory("user", "what is in NOTES.md?");
            client.addToHistory("assistant", "NOTES.md lists the release steps.");
            installFakeClaude(client, REFUSE_RESUME);
            client.resumeClaudeNativeSession("gone-session", HashUtils.sha256Hex("system rules"));
            assertTurn(client.streamChat("next question", "system rules", null, null));

            DirectLlmClient.ClaudeNativeSession session = client.claudeNativeSession();
            assertNotNull(session, "the new session is the one later turns resume");
            assertNotEquals("gone-session", session.sessionId());
            assertEquals(HashUtils.sha256Hex("system rules"), session.instructionsDigest());
        }

        List<String> argv = fake.argv();
        assertEquals(2, argv.size(), String.valueOf(argv));
        assertTrue(argv.get(0).contains("--resume gone-session"), argv.get(0));
        assertTrue(argv.get(1).contains("--session-id "), argv.get(1));
        assertFalse(argv.get(1).contains("gone-session"), argv.get(1));
        // The process that could not resume the session exited before taking the message in.
        List<String> messages = fake.messages();
        assertEquals(1, messages.size(), String.valueOf(messages));
        String retried = messages.get(0);
        assertTrue(retried.startsWith("[User message]\nnext question\n[End user message]\n"), retried);
        assertTrue(retried.contains(RESTORED_HEADER + "[user]\nwhat is in NOTES.md?"), retried);
    }

    @Test
    void aStartupErrorDoesNotDiscardAResumedSession() throws Exception {
        try (DirectLlmClient client = client()) {
            client.addToHistory("user", "EARLIER_QUESTION");
            client.addToHistory("assistant", "EARLIER_ANSWER");
            installFakeClaude(client, """
                    startup() {
                      if [ ! -f "$DIR/startup-failed" ]; then
                        touch "$DIR/startup-failed"
                        emit '{"type":"result","subtype":"error_during_execution","is_error":true,"num_turns":0,"errors":["Invalid model selection"]}'
                        exit 1
                      fi
                    }
                    """);
            client.resumeClaudeNativeSession("saved-session", HashUtils.sha256Hex("system rules"));
            DirectLlmClient.StreamResult refused = client.streamChat("next question", "system rules", null, null);
            assertTrue(refused.failed, "a model/config error must surface, not silently replace the session");
            assertEquals("saved-session", client.claudeNativeSession().sessionId());
            assertEquals(1, fake.argv().size(), "only confirmed missing sessions may be recreated");
            assertTurn(client.streamChat("retry question", "system rules", null, null));
        }
        assertEquals(2, fake.argv().size());
        assertTrue(fake.argv().stream().allMatch(args -> args.contains("--resume saved-session")), fake.argv().toString());
        assertFalse(prompt(1).contains(RESTORED_HEADER), prompt(1));
    }

    @Test
    void failedTurnRecoversByContinuationWithoutRestoringTheSameHistoryAgain() throws Exception {
        try (DirectLlmClient client = client()) {
            client.addToHistory("user", "EARLIER_QUESTION");
            client.addToHistory("assistant", "EARLIER_ANSWER");
            installFakeClaude(client, """
                    turn() {
                      say_init
                      if [ "$1" = 1 ]; then
                        say_text partial
                        emit '{"type":"result","subtype":"error_during_execution","is_error":true,"num_turns":1,"errors":["temporary failure"]}'
                      else
                        say_text done
                        say_result
                      fi
                    }
                    """);
            // The unified retry loop resumes the native session with a continuation
            // prompt instead of surfacing a mid-turn failure the manual "continue"
            // would recover: send 1 fails after streaming partial text, send 2
            // finishes the answer inside the same session.
            DirectLlmClient.StreamResult first = client.streamChat("first", "system rules", null, null);
            assertFalse(first.failed,
                    "the mid-turn failure retries as a continuation: " + first.failureMessage);
            assertEquals("done", first.text, "the continuation's answer is the turn's answer");
            assertNotNull(first.claudeNativeSession, "the turn kept a resumable session");
            assertTurn(client.streamChat("second", "system rules", null, null));
        }
        assertTrue(prompt(1).contains(RESTORED_HEADER + "[user]\nEARLIER_QUESTION"), prompt(1));
        // The continuation send carries the nudge alone: the session already holds
        // the seed, so no history is restored again and no partial text repeats.
        assertTrue(prompt(2).contains("cut off by a connection drop"), prompt(2));
        assertFalse(prompt(2).contains(RESTORED_HEADER), prompt(2));
        assertFalse(prompt(2).contains("EARLIER_ANSWER"), prompt(2));
        assertEquals(1, fake.argv().size(), "the accepted session is reused");
    }

    @Test
    void reconnectRetriesTheSameNativeSessionWithoutSeedingHistory() throws Exception {
        var policy = new ProviderConnectivityPolicy(
                java.time.Duration.ofSeconds(1), java.time.Duration.ofSeconds(3),
                java.time.Duration.ofMillis(100), java.time.Duration.ofSeconds(1),
                2, java.time.Duration.ofMillis(1), java.time.Duration.ofMillis(2));
        try (DirectLlmClient client = client(policy)) {
            client.addToHistory("user", "EARLIER_QUESTION");
            installFakeClaude(client, """
                    startup() {
                      if [ ! -f "$DIR/startup-failed" ]; then
                        touch "$DIR/startup-failed"
                        emit '{"type":"result","subtype":"error_during_execution","is_error":true,"num_turns":0,"errors":["connection reset"]}'
                        exit 1
                      fi
                    }
                    """);
            client.resumeClaudeNativeSession("saved-session", HashUtils.sha256Hex("system rules"));
            assertTurn(client.streamChat("retry question", "system rules", null, null));
            assertEquals("saved-session", client.claudeNativeSession().sessionId());
        }
        assertEquals(2, fake.argv().size());
        assertTrue(fake.argv().stream().allMatch(args -> args.contains("--resume saved-session")), fake.argv().toString());
        assertFalse(prompt(1).contains(RESTORED_HEADER), prompt(1));
    }

    private DirectLlmClient client() {
        return client(null);
    }

    private DirectLlmClient client(ProviderConnectivityPolicy policy) {
        ChatConfig config = new ChatConfig("anthropic", null, "claude-opus-5-5", null);
        config.setAuthenticationMethod("oauth");
        DirectLlmClient client = policy == null
                ? new DirectLlmClient(config, JsonUtils.standardMapper(), home)
                : new DirectLlmClient(config, JsonUtils.standardMapper(), policy, home);
        client.setOutputConsumer(ignored -> { });
        return client;
    }

    private static void assertTurn(DirectLlmClient.StreamResult result) {
        assertFalse(result.failed, "turn failed: " + result.failureMessage);
        assertEquals("done", result.text);
    }

    private void installFakeClaude(DirectLlmClient client) throws Exception {
        installFakeClaude(client, "");
    }

    /**
     * Installs a fake {@code claude} that answers each turn with "done". Every process
     * started from its directory logs its argv and the messages it takes in.
     */
    private void installFakeClaude(DirectLlmClient client, String overrides) throws Exception {
        fake = new FakeClaudeCode(home.resolve("claude"), "ANSWER=done\n" + overrides);
        fake.installBinary(client);
        Field field = DirectLlmClient.class.getDeclaredField("claudeServeClient");
        field.setAccessible(true);
        field.set(client, new ClaudeCliClient(home, null, fake.binary()));
    }

    /** The text of the n-th message the fake's processes took in. */
    private String prompt(int n) throws Exception {
        List<String> messages = fake.messages();
        assertTrue(messages.size() >= n, "no message " + n + " was sent: " + messages);
        return messages.get(n - 1);
    }
}
