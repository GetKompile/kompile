/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.channel.runtime;

import ai.kompile.channel.api.ChannelChatEngine;
import ai.kompile.channel.api.ChannelConnectionRequest;
import ai.kompile.channel.api.ChannelConnectionUpdate;
import ai.kompile.channel.api.ChannelConnectionView;
import ai.kompile.channel.api.ChannelType;
import ai.kompile.cli.common.chat.SessionChannelInbox;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.gateway.core.gateway.channel.ChannelAdapter;
import ai.kompile.kclaw.task.KompileCliRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ChannelTypeUserSessionsTest {

    @TempDir
    Path tempDir;

    @Test
    void userSessionsChannelCreatesAndReusesSeparateNamedHarnessSessionsPerUser() throws Exception {
        Path stateFile = tempDir.resolve("kclaw").resolve("harness-channel-sessions.json");
        Path conversationsDir = tempDir.resolve("conversations");
        Files.createDirectories(conversationsDir);

        List<KompileCliRunner.RunOptions> runs = new CopyOnWriteArrayList<>();
        List<String> prompts = new CopyOnWriteArrayList<>();
        List<String> replies = new CopyOnWriteArrayList<>();
        ChannelAdapter.MessageResponder responder = collectingResponder(replies);

        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> {
                    prompts.add(prompt);
                    runs.add(options);
                    return new KompileCliRunner.Result(true, "reply:" + options.sessionId(), null);
                },
                () -> true,
                tempDir.toFile(),
                List::of,
                stateFile,
                conversationsDir,
                0L)) {

            // Alice messages in thread-1 -> creates her dedicated named session
            send(executor, responder, "discord-team", ChannelType.USER_SESSIONS, List.of(),
                    msg("m1", "u-alice", "alice", "hello from thread 1", "chan-1", Map.of()));
            assertEquals(1, runs.size());
            String aliceSession = runs.get(0).sessionId();
            assertEquals("channel-discord-team-alice", aliceSession);
            assertFalse(runs.get(0).resume());
            assertTrue(prompts.get(0).startsWith("[discord-team:alice] "));
            Path aliceTitleFile = conversationsDir.resolve(aliceSession + ".txt.title");
            assertTrue(Files.isRegularFile(aliceTitleFile));
            assertEquals("alice (discord-team)", Files.readString(aliceTitleFile, StandardCharsets.UTF_8).trim());

            // Bob messages in the same channel -> gets his own separate named session
            send(executor, responder, "discord-team", ChannelType.USER_SESSIONS, List.of(),
                    msg("m2", "u-bob", "bob", "hi from bob", "chan-1", Map.of()));
            assertEquals(2, runs.size());
            String bobSession = runs.get(1).sessionId();
            assertEquals("channel-discord-team-bob", bobSession);
            assertNotEquals(aliceSession, bobSession);
            assertFalse(runs.get(1).resume());

            // Alice messages again from a DIFFERENT channel/DM -> reuses her exact session with resume=true
            send(executor, responder, "discord-team", ChannelType.USER_SESSIONS, List.of(),
                    msg("m3", "u-alice", "alice", "follow up from DM", "dm-99", Map.of()));
            assertEquals(3, runs.size());
            assertEquals(aliceSession, runs.get(2).sessionId());
            assertTrue(runs.get(2).resume());

            // /status shows USER_SESSIONS and Alice's session
            send(executor, responder, "discord-team", ChannelType.USER_SESSIONS, List.of(),
                    msg("m4", "u-alice", "alice", "/status", "dm-99", Map.of()));
            String statusReply = replies.get(replies.size() - 1);
            assertTrue(statusReply.contains("USER_SESSIONS (from=alice)"));
            assertTrue(statusReply.contains(aliceSession));

            // /new resets only Alice's session epoch, leaving Bob's untouched
            send(executor, responder, "discord-team", ChannelType.USER_SESSIONS, List.of(),
                    msg("m5", "u-alice", "alice", "/new", "dm-99", Map.of()));
            send(executor, responder, "discord-team", ChannelType.USER_SESSIONS, List.of(),
                    msg("m6", "u-alice", "alice", "fresh alice session", "dm-99", Map.of()));
            assertEquals("channel-discord-team-alice-e1", runs.get(3).sessionId());
            assertFalse(runs.get(3).resume());

            send(executor, responder, "discord-team", ChannelType.USER_SESSIONS, List.of(),
                    msg("m7", "u-bob", "bob", "bob still active", "chan-1", Map.of()));
            assertEquals(bobSession, runs.get(4).sessionId());
            assertTrue(runs.get(4).resume());
        }
    }

    @Test
    void configuredSessionUserNamesFilterAndAliasSenders() throws Exception {
        Path conversationsDir = tempDir.resolve("conversations");
        Files.createDirectories(conversationsDir);

        List<KompileCliRunner.RunOptions> runs = new CopyOnWriteArrayList<>();
        List<String> replies = new CopyOnWriteArrayList<>();
        ChannelAdapter.MessageResponder responder = collectingResponder(replies);

        List<String> configuredNames = List.of("alice@example.com=alice-ops", "@bob");

        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> {
                    runs.add(options);
                    return new KompileCliRunner.Result(true, "ok", null);
                },
                () -> true,
                tempDir.toFile(),
                List::of,
                tempDir.resolve("kclaw").resolve("state.json"),
                conversationsDir,
                0L)) {

            // Alice matched by email reply_to -> mapped to alias "alice-ops"
            send(executor, responder, "email-ops", ChannelType.USER_SESSIONS, configuredNames,
                    msg("e1", "alice@example.com", "Alice Smith", "check cluster", "email",
                            Map.of("reply_to", "alice@example.com")));
            assertEquals("channel-email-ops-alice-ops", runs.get(0).sessionId());

            // Bob matched ignoring leading '@'
            send(executor, responder, "email-ops", ChannelType.USER_SESSIONS, configuredNames,
                    msg("e2", "u2", "bob", "status please", "chan-1", Map.of()));
            assertEquals("channel-email-ops-bob", runs.get(1).sessionId());

            // Charlie is NOT in sessionUserNames -> falls back to default RESPOND hashed session
            send(executor, responder, "email-ops", ChannelType.USER_SESSIONS, configuredNames,
                    msg("e3", "u3", "charlie", "hello", "chan-1", Map.of()));
            assertTrue(runs.get(2).sessionId().matches("channel-[0-9a-f]{24}"));
        }
    }

    @Test
    void userSessionsReusesExistingNamedHarnessSessionAndRoutesLiveInbox() throws Exception {
        Path conversationsDir = tempDir.resolve("conversations");
        Files.createDirectories(conversationsDir);

        // Pre-create an existing Kompile session titled "alice" with a live SessionChannelInbox listener
        String existingId = "existing-alice-live";
        Path transcript = conversationsDir.resolve(existingId + ".txt");
        Files.writeString(transcript, "──── Conversation: " + existingId + " ────\n", StandardCharsets.UTF_8);
        KompileTranscriptFormat.writeTitleOverride(transcript, "alice");
        SessionChannelInbox.registerListener(conversationsDir, existingId);

        CountDownLatch handled = new CountDownLatch(1);
        Thread liveWorker = new Thread(() -> {
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline) {
                for (SessionChannelInbox.Request req : SessionChannelInbox.claimPendingRequests(conversationsDir, existingId)) {
                    try {
                        SessionChannelInbox.writeResponse(conversationsDir, existingId, req.requestId(),
                                true, "live-from-alice-worker:" + req.prompt(), null);
                    } catch (Exception ignored) {}
                    handled.countDown();
                    return;
                }
                try { Thread.sleep(25); } catch (InterruptedException ignored) { return; }
            }
        });
        liveWorker.setDaemon(true);
        liveWorker.start();

        List<String> replies = new CopyOnWriteArrayList<>();
        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> fail("Expected live inbox handoff, not headless turnRunner"),
                () -> true,
                tempDir.toFile(),
                List::of,
                tempDir.resolve("kclaw").resolve("state.json"),
                conversationsDir,
                0L)) {

            send(executor, collectingResponder(replies), "slack-dev", ChannelType.USER_SESSIONS, List.of(),
                    msg("s1", "U123", "alice", "run diagnostics", "C99", Map.of()));
            assertTrue(handled.await(5, TimeUnit.SECONDS));
            assertEquals(List.of("live-from-alice-worker:run diagnostics"), replies);
        } finally {
            SessionChannelInbox.unregisterListener(conversationsDir, existingId);
        }
    }

    @Test
    void harnessChannelServicePersistsAndUpdatesChannelType() throws Exception {
        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (p, o) -> new KompileCliRunner.Result(true, "ok", null),
                () -> true,
                tempDir.toFile());
             HarnessChannelService service = new HarnessChannelService(tempDir, executor)) {

            // Default (null / 8-arg) -> RESPOND
            ChannelConnectionView defaultConn = service.create(new ChannelConnectionRequest(
                    "discord-default", "discord", ChannelChatEngine.KOMPILE_CLI, "coder", null,
                    Map.of("allowAllInbound", true), Map.of("botToken", "tok-1"), false));
            assertEquals(ChannelType.RESPOND, defaultConn.channelType());

            // Explicit USER_SESSIONS with sessionUserNames
            ChannelConnectionView userSessionsConn = service.create(new ChannelConnectionRequest(
                    "discord-users", "discord", ChannelChatEngine.KOMPILE_CLI, "coder", null,
                    Map.of("allowAllInbound", true, "sessionUserNames", List.of("alice", "bob")),
                    Map.of("botToken", "tok-2"), false, ChannelType.USER_SESSIONS));
            assertEquals(ChannelType.USER_SESSIONS, userSessionsConn.channelType());
            assertEquals(List.of("alice", "bob"), userSessionsConn.settings().get("sessionUserNames"));

            // Update preserves channelType when null, and switches when specified
            ChannelConnectionView preserved = service.update("discord-users",
                    new ChannelConnectionUpdate(null, "researcher", null, null, null, null, null));
            assertEquals(ChannelType.USER_SESSIONS, preserved.channelType());

            ChannelConnectionView switched = service.update("discord-default",
                    new ChannelConnectionUpdate(null, null, null, null, null, null, ChannelType.USER_SESSIONS));
            assertEquals(ChannelType.USER_SESSIONS, switched.channelType());
        }
    }

    private static void send(
            HarnessChannelExecutor executor,
            ChannelAdapter.MessageResponder responder,
            String connectionName,
            ChannelType channelType,
            List<String> sessionUserNames,
            ChannelAdapter.IncomingMessage message) throws Exception {
        executor.dispatch(connectionName, "coder", null, null, null, null,
                channelType, sessionUserNames, message, responder).get(10, TimeUnit.SECONDS);
    }

    private static ChannelAdapter.IncomingMessage msg(
            String id, String userId, String userName, String content,
            String channelId, Map<String, Object> metadata) {
        return new ChannelAdapter.IncomingMessage(
                id, userId, userName, content, channelId, System.currentTimeMillis(), null, metadata);
    }

    private static ChannelAdapter.MessageResponder collectingResponder(List<String> replies) {
        return new ChannelAdapter.MessageResponder() {
            @Override public void reply(ChannelAdapter.OutgoingMessage message) { replies.add(message.content()); }
            @Override public void replyError(String error) { replies.add("ERR:" + error); }
            @Override public void typing() {}
        };
    }
}
