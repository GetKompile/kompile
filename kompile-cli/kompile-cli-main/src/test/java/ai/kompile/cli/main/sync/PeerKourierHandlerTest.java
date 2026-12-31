/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.kourier.KourierModels.*;
import ai.kompile.cli.common.kourier.KourierScheduleRunner;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PeerKourierHandlerTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void handlesSnapshotScheduleUpsertActionAndInboxAck(@TempDir Path tmp) {
        AtomicInteger wakeups = new AtomicInteger();
        try (KourierScheduleRunner runner = new KourierScheduleRunner(
                tmp, null, null, null,
                req -> {
                    wakeups.incrementAndGet();
                    return new KourierScheduleRunner.HeadlessTurnResult(true, 0, "Ran on peer", null);
                })) {
            PeerKourierHandler handler = new PeerKourierHandler(tmp, null, true, () -> runner);

            ScheduleItem item = new ScheduleItem(
                    null, "Nightly digest", ScheduleKind.RECURRING_TASK, ScheduleType.CRON,
                    null, "0 22 * * *", "UTC", "spark", tmp.toString(), null,
                    "Summarize builds", ScheduleActionMode.RUN_PROMPT, ScheduleStatus.ACTIVE,
                    null, null, null, null, 0, null, null, null, null,
                    "anthropic", "claude-haiku-4-5", "coder", null);
            ObjectNode upsertReq = SyncProtocol.request(1, PeerKourierHandler.OP_SCHEDULE_UPSERT);
            upsertReq.set("schedule", MAPPER.valueToTree(item));
            ObjectNode upsertRes = handler.handle(upsertReq);
            assertTrue(upsertRes.path("ok").asBoolean());
            String id = upsertRes.path("schedule").path("id").asText();
            assertFalse(id.isBlank());
            assertEquals("local", upsertRes.path("schedule").path("targetPeer").asText());
            assertEquals("claude-haiku-4-5", upsertRes.path("schedule").path("model").asText());
            assertTrue(upsertRes.path("schedule").path("targetSessionId").asText().startsWith("kourier-"));

            ObjectNode snapReq = SyncProtocol.request(2, PeerKourierHandler.OP_SNAPSHOT)
                    .put("peerName", "spark").put("limit", 50);
            ObjectNode snapRes = handler.handle(snapReq);
            assertTrue(snapRes.path("ok").asBoolean());
            assertEquals(1, snapRes.path("schedules").size());

            ObjectNode runNowReq = SyncProtocol.request(6, PeerKourierHandler.OP_SCHEDULE_ACTION)
                    .put("scheduleId", id).put("action", "run-now");
            ObjectNode runNowRes = handler.handle(runNowReq);
            assertTrue(runNowRes.path("ok").asBoolean());
            assertTrue(runNowRes.path("triggered").asBoolean());

            ObjectNode pauseReq = SyncProtocol.request(3, PeerKourierHandler.OP_SCHEDULE_ACTION)
                    .put("scheduleId", id).put("action", "pause");
            ObjectNode pauseRes = handler.handle(pauseReq);
            assertTrue(pauseRes.path("ok").asBoolean());
            assertEquals("PAUSED", pauseRes.path("schedule").path("status").asText());

            ObjectNode ackReq = SyncProtocol.request(4, PeerKourierHandler.OP_INBOX_ACK)
                    .put("itemId", "evt:spark:kompile:s1").put("state", "ACKED");
            ObjectNode ackRes = handler.handle(ackReq);
            assertTrue(ackRes.path("ok").asBoolean());
            assertEquals("ACKED", ackRes.path("triage").path("state").asText());

            ObjectNode delReq = SyncProtocol.request(5, PeerKourierHandler.OP_SCHEDULE_ACTION)
                    .put("scheduleId", id).put("action", "delete");
            assertTrue(handler.handle(delReq).path("deleted").asBoolean());
        }
    }

    @Test
    void sessionPromptResumesIdleSavedSessionByDefaultAndRespectsResumeIfIdleFalse(@TempDir Path tmp) throws Exception {
        Path convDir = java.nio.file.Files.createDirectories(tmp.resolve("conversations"));
        java.nio.file.Files.writeString(convDir.resolve("sess-idle-1.txt"),
                "Started: 2026-12-31T07:00:00Z\nAgent: coder\nCWD: " + tmp + "\n[title] Idle Session\n\n");
        java.util.concurrent.CountDownLatch ranLatch = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> seenSession = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> seenPrompt = new java.util.concurrent.atomic.AtomicReference<>();

        try (KourierScheduleRunner runner = new KourierScheduleRunner(
                tmp, null, null, null,
                req -> {
                    seenSession.set(req.sessionId());
                    seenPrompt.set(req.prompt());
                    ranLatch.countDown();
                    return new KourierScheduleRunner.HeadlessTurnResult(true, 0, "Resumed OK", null);
                })) {
            PeerKourierHandler handler = new PeerKourierHandler(tmp, null, true, () -> runner);

            // resumeIfIdle=false -> returns clear error
            ObjectNode noResumeReq = SyncProtocol.request(10, PeerKourierHandler.OP_SESSION_PROMPT)
                    .put("sessionId", "sess-idle-1")
                    .put("prompt", "Implement bot bridge")
                    .put("resumeIfIdle", false);
            ObjectNode noResumeRes = handler.handle(noResumeReq);
            assertFalse(noResumeRes.path("ok").asBoolean());
            assertTrue(noResumeRes.path("error").asText().contains("no live interactive inbox listener"),
                    noResumeRes.toPrettyString());

            // Default (resumeIfIdle=true) -> resumes asynchronously via runner
            ObjectNode resumeReq = SyncProtocol.request(11, PeerKourierHandler.OP_SESSION_PROMPT)
                    .put("sessionId", "sess-idle-1")
                    .put("prompt", "Implement bot bridge");
            ObjectNode resumeRes = handler.handle(resumeReq);
            assertTrue(resumeRes.path("ok").asBoolean(), resumeRes.toPrettyString());
            assertTrue(resumeRes.path("delivered").asBoolean());
            assertEquals("resumed_async", resumeRes.path("deliveryMode").asText());
            assertTrue(ranLatch.await(5, java.util.concurrent.TimeUnit.SECONDS), "Expected async resume turn to run");
            assertEquals("sess-idle-1", seenSession.get());
            assertEquals("Implement bot bridge", seenPrompt.get());
            String scheduleId = resumeRes.path("scheduleId").asText();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (runner.isRunning(scheduleId) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
        }
    }
}
