/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.common.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SessionChannelInboxTest {

    @TempDir
    Path tempDir;

    @Test
    void enqueueFireAndForgetRequiresLiveListenerAndClaimsCleanly() throws Exception {
        Path conversationsDir = tempDir.resolve("conversations");
        String sessionId = "live-web-queue-test";

        assertNull(SessionChannelInbox.enqueue(conversationsDir, sessionId, SessionChannelInbox.SOURCE_WEB, "hello"));

        SessionChannelInbox.registerListener(conversationsDir, sessionId);
        try {
            assertTrue(SessionChannelInbox.isLiveListener(conversationsDir, sessionId));
            String reqId = SessionChannelInbox.enqueue(
                    conversationsDir, sessionId, SessionChannelInbox.SOURCE_WEB, "follow up from web");
            assertNotNull(reqId);

            SessionChannelInbox.LiveQueueSnapshot beforeClaim = SessionChannelInbox.readLiveQueueSnapshot(
                    tempDir, conversationsDir, sessionId);
            assertEquals(List.of("follow up from web"), beforeClaim.messages());
            assertFalse(beforeClaim.fingerprint().isEmpty());

            List<SessionChannelInbox.Request> claimed =
                    SessionChannelInbox.claimPendingRequests(conversationsDir, sessionId);
            assertEquals(1, claimed.size());
            SessionChannelInbox.Request req = claimed.get(0);
            assertEquals(reqId, req.requestId());
            assertTrue(req.isWebSource());
            assertFalse(req.expectsResponse());
            assertEquals("follow up from web", req.prompt());

            Path procFile = SessionChannelInbox.inboxDir(conversationsDir, sessionId)
                    .resolve("proc-" + reqId + ".json");
            assertTrue(Files.isRegularFile(procFile));
            SessionChannelInbox.completeFireAndForget(conversationsDir, sessionId, reqId);
            assertFalse(Files.exists(procFile));
        } finally {
            SessionChannelInbox.unregisterListener(conversationsDir, sessionId);
        }
        assertFalse(SessionChannelInbox.isLiveListener(conversationsDir, sessionId));
    }

    @Test
    void readLiveQueueSnapshotCombinesPersistedMessageQueueAndPendingInboxRequests() throws Exception {
        Path conversationsDir = tempDir.resolve("conversations");
        Path queuesDir = tempDir.resolve("queues");
        Files.createDirectories(queuesDir);
        String sessionId = "combined-queue-test";

        Files.writeString(
                queuesDir.resolve("queue-" + sessionId + ".json"),
                "[{\"id\":\"1\",\"content\":\"first queued in cli\"},{\"id\":\"2\",\"content\":\"second queued\"}]",
                StandardCharsets.UTF_8);

        SessionChannelInbox.registerListener(conversationsDir, sessionId);
        try {
            SessionChannelInbox.enqueue(conversationsDir, sessionId, SessionChannelInbox.SOURCE_WEB, "third from web");
            SessionChannelInbox.LiveQueueSnapshot snapshot = SessionChannelInbox.readLiveQueueSnapshot(
                    tempDir, conversationsDir, sessionId);
            assertEquals(List.of("first queued in cli", "second queued", "third from web"), snapshot.messages());
            assertTrue(snapshot.fingerprint().contains("qf:"));
            assertTrue(snapshot.fingerprint().contains("|in:"));
        } finally {
            SessionChannelInbox.unregisterListener(conversationsDir, sessionId);
        }
    }
}
