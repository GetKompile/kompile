/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.kourier;

import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.common.kourier.KourierModels.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class KourierCoreTest {

    @Test
    void cronAndIntervalProjectionsWork() {
        assertEquals(Optional.of(300_000L), KourierCronSupport.parseIntervalMs("5m"));
        assertEquals(Optional.of(7_200_000L), KourierCronSupport.parseIntervalMs("2h"));
        assertTrue(KourierCronSupport.parseCron("*/15 9-17 * * 1-5").isPresent());
        assertTrue(KourierCronSupport.parseCron("bad cron").isEmpty());

        ScheduleItem cronItem = new ScheduleItem(
                "s1", "Morning standup", ScheduleKind.RECURRING_TASK, ScheduleType.CRON,
                null, "0 9 * * *", "UTC", "local", null, null, "Check builds",
                ScheduleActionMode.RUN_PROMPT, ScheduleStatus.ACTIVE,
                "2026-12-28T00:00:00Z", "2026-12-28T00:00:00Z", null, null, 0,
                null, null, KourierScheduleStore.SOURCE_KOURIER, null);
        List<Instant> occ = KourierCronSupport.projectOccurrences(
                cronItem, Instant.parse("2026-12-28T00:00:00Z"), Instant.parse("2026-12-30T23:59:59Z"), 10);
        assertEquals(3, occ.size());
        assertEquals(Instant.parse("2026-12-28T09:00:00Z"), occ.get(0));
        assertEquals(Instant.parse("2026-12-30T09:00:00Z"), occ.get(2));
    }

    @Test
    void scheduleStoreCrudAndCliLoopInterop(@TempDir Path tmp) throws Exception {
        KourierScheduleStore store = new KourierScheduleStore(tmp);
        ScheduleItem created = store.upsert(new ScheduleItem(
                null, "Review PR queue", ScheduleKind.REMINDER, ScheduleType.ONCE,
                "2026-12-29T10:00:00Z", null, "UTC", "local", "/repo/app", null,
                "Check open PRs", ScheduleActionMode.NOTIFY_INBOX, ScheduleStatus.ACTIVE,
                null, null, null, null, 0, null, null, null, null));
        assertNotNull(created.id());
        assertNotNull(created.nextFireAt());

        // Seed a CLI scheduled-loop file
        Path loopsDir = tmp.resolve("scheduled-loops");
        Files.createDirectories(loopsDir);
        Files.writeString(loopsDir.resolve("global.json"), """
                {"loops":[{"id":"abc12345","schedule":"15m","prompt":"Check CI","isCron":false,"status":"ACTIVE","createdAt":"2026-12-28T01:00:00Z","fireCount":2}]}
                """);

        List<ScheduleItem> all = store.listAll();
        assertEquals(2, all.size());
        assertTrue(all.stream().anyMatch(s -> s.id().equals("loop:global:abc12345")));

        Optional<ScheduleItem> paused = store.updateStatus("loop:global:abc12345", ScheduleStatus.PAUSED);
        assertTrue(paused.isPresent());
        assertEquals(ScheduleStatus.PAUSED, paused.get().status());

        Optional<ScheduleItem> fired = store.recordFireOutcome(
                created.id(), Instant.parse("2026-12-29T10:00:01Z"), true, "sess-99", "Reminded user", null);
        assertTrue(fired.isPresent());
        assertEquals(ScheduleStatus.COMPLETED, fired.get().status());
        assertEquals(1, store.listRuns(10).size());

        assertTrue(store.delete(created.id()));
    }

    @Test
    void discoversPerSessionLoopsAndMaintainsDedicatedReminderChat(@TempDir Path tmp) throws Exception {
        Path convDir = tmp.resolve("conversations");
        Files.createDirectories(convDir);
        Files.writeString(convDir.resolve("sess-alpha.txt"),
                "Started: 2026-12-28T00:00:00Z\nAgent: kompile\nCWD: /repo/dl4j\n[title] Nightly Kernel Sweep\n\n> Check kernels\n\n");
        Files.writeString(convDir.resolve("sess-alpha.loops.json"), """
                [{"id":"lp99","schedule":"30m","prompt":"Check benchmark progress","createdAt":"2026-12-28T01:00:00Z","status":"ACTIVE","fireCount":5}]
                """);

        KourierScheduleStore store = new KourierScheduleStore(tmp);
        List<ScheduleItem> listed = store.listAll();
        ScheduleItem sessionLoop = listed.stream()
                .filter(s -> s.id().equals("session-loop:sess-alpha:lp99"))
                .findFirst()
                .orElseThrow();
        assertEquals("sess-alpha", sessionLoop.targetSessionId());
        assertEquals("/repo/dl4j", sessionLoop.workingDirectory());
        assertEquals(KourierScheduleStore.SOURCE_SESSION_LOOP, sessionLoop.sourceStore());

        // Edit & pause the discovered session loop
        ScheduleItem editedLoop = store.upsert(new ScheduleItem(
                sessionLoop.id(), sessionLoop.title(), ScheduleKind.RECURRING_TASK, ScheduleType.INTERVAL,
                null, "15m", "UTC", "local", "/repo/dl4j", "sess-alpha", "Check GPU kernels",
                ScheduleActionMode.RUN_PROMPT, ScheduleStatus.PAUSED,
                null, null, null, null, 0, null, null, null, null));
        assertEquals("15m", editedLoop.schedule());
        assertEquals(ScheduleStatus.PAUSED, editedLoop.status());

        // Creating a standalone recurring reminder allocates a dedicated persistent Kompile chat
        ScheduleItem reminder = store.upsert(new ScheduleItem(
                null, "Standup Check", ScheduleKind.REMINDER, ScheduleType.INTERVAL,
                null, "1h", "UTC", "local", "/repo/kompile", null,
                "Review PRs and agent status", ScheduleActionMode.NOTIFY_INBOX, ScheduleStatus.ACTIVE,
                null, null, null, null, 0, null, null, null, null));
        String dedicatedSid = reminder.targetSessionId();
        assertNotNull(dedicatedSid);
        assertTrue(dedicatedSid.startsWith("kourier-"));
        Path transcript = convDir.resolve(dedicatedSid + ".txt");
        assertTrue(Files.isRegularFile(transcript));
        List<ChatTurn> initialTurns = ai.kompile.cli.common.chat.sources.KompileTranscriptFormat.readTurns(transcript);
        assertEquals(2, initialTurns.size());
        assertEquals("user", initialTurns.get(0).role());
        assertEquals("assistant", initialTurns.get(1).role());

        // Recurring triggers reuse the exact same dedicated chat and append turns
        assertEquals(dedicatedSid, store.ensureDedicatedChatForSchedule(reminder));
        store.appendReminderChatTurn(dedicatedSid, reminder.title(), reminder.workingDirectory(),
                "assistant", "[Reminder #1] Review PRs", Instant.parse("2026-12-29T09:00:00Z"));
        store.appendReminderChatTurn(dedicatedSid, reminder.title(), reminder.workingDirectory(),
                "assistant", "[Reminder #2] Review PRs", Instant.parse("2026-12-29T10:00:00Z"));
        String body = Files.readString(transcript);
        assertTrue(body.contains("[Reminder #1]"));
        assertTrue(body.contains("[Reminder #2]"));
    }

    @Test
    void inboxStateStorePersistsTriageAndAlerts(@TempDir Path tmp) throws Exception {
        KourierInboxStateStore store = new KourierInboxStateStore(tmp);
        store.setTriage("evt:local:kompile:s1", TriageState.ACKED, 0L);
        assertEquals(TriageState.ACKED, store.loadTriageMap().get("evt:local:kompile:s1").state());

        store.appendAlert(new KourierAlert(
                "alert-1", InboxItemKind.REMINDER_FIRED, Priority.HIGH, "local",
                "Standup", "Time for standup", 1700000000000L, "s1", null, null, null));
        assertEquals(1, store.listAlerts(10).size());
    }

    @Test
    void agentEventIndexClassifiesActiveBlockedAndConcluded(@TempDir Path tmp) {
        long now = System.currentTimeMillis();
        ChatSourceAdapter stubAdapter = new ChatSourceAdapter() {
            @Override public String id() { return "codex"; }
            @Override public String displayName() { return "Codex"; }
            @Override public SourceInfo discover() { return SourceInfo.available("codex", "Codex", tmp.toString(), 3); }

            @Override
            public List<ChatSessionSummary> list() {
                return List.of(
                        new ChatSessionSummary("s-active", "codex", "Build kernel", "codex", 3, now, "/repo/dl4j"),
                        new ChatSessionSummary("s-blocked", "codex", "Deploy prod", "codex", 2, now - 60_000L, "/repo/kompile"),
                        new ChatSessionSummary("s-done", "codex", "Fix tests", "codex", 4, now - 120_000L, "/repo/kompile")
                );
            }

            @Override
            public Optional<SessionLiveState> sessionLiveState(String sessionId) {
                if ("s-active".equals(sessionId)) {
                    return Optional.of(new SessionLiveState("fp-a", now, true, "Codex working"));
                }
                return Optional.of(new SessionLiveState("fp-" + sessionId, now - 60_000L, false, null));
            }

            @Override
            public List<ChatTurn> readTurns(String sessionId) {
                return List.of();
            }

            @Override
            public List<RichTurn> readRichTurns(String sessionId) {
                return switch (sessionId) {
                    case "s-blocked" -> List.of(new RichTurn(
                            "assistant", "Waiting for user approval before running deploy script.", null,
                            List.of(), Instant.ofEpochMilli(now - 60_000L), false));
                    case "s-done" -> List.of(new RichTurn(
                            "assistant", "All 42 unit tests passed and build is green.", null,
                            List.of(), Instant.ofEpochMilli(now - 120_000L), false));
                    default -> List.of(new RichTurn(
                            "assistant", "Compiling shaders...", null,
                            List.of(), Instant.ofEpochMilli(now), true));
                };
            }
        };

        KourierAgentEventIndex index = new KourierAgentEventIndex(tmp, List.of(stubAdapter), 300_000L, 20);
        List<AgentEvent> events = index.refreshAndList("local", 0L, 20);
        assertEquals(3, events.size());

        AgentEvent active = events.stream().filter(e -> e.sessionId().equals("s-active")).findFirst().orElseThrow();
        AgentEvent blocked = events.stream().filter(e -> e.sessionId().equals("s-blocked")).findFirst().orElseThrow();
        AgentEvent done = events.stream().filter(e -> e.sessionId().equals("s-done")).findFirst().orElseThrow();

        assertEquals(AgentStatus.ACTIVE, active.status());
        assertEquals("Codex working", active.activeReason());
        assertTrue(active.summary().contains("Compiling shaders"));
        assertEquals(AgentStatus.BLOCKED, blocked.status());
        assertEquals(BlockedKind.APPROVAL, blocked.blockedKind());
        assertEquals(AgentStatus.CONCLUDED, done.status());
        assertTrue(done.summary().contains("42 unit tests"));

        SessionTailSnapshot tail = index.readLocalTail("codex", "s-active", 10);
        assertTrue(tail.active());
        assertEquals("Codex working", tail.activeReason());
        assertEquals(1, tail.turns().size());
        assertTrue(tail.turns().get(0).content().contains("Compiling shaders"));
    }

    @Test
    void scheduleRunnerWakesHeadlessDedicatedChatAndReusesAcrossRecurringRuns(@TempDir Path tmp) throws Exception {
        KourierScheduleStore store = new KourierScheduleStore(tmp);
        KourierInboxStateStore inbox = new KourierInboxStateStore(tmp);
        java.util.List<String> invokedSessions = new java.util.ArrayList<>();
        java.util.List<Boolean> resumedFlags = new java.util.ArrayList<>();
        java.util.List<String> invokedModels = new java.util.ArrayList<>();
        java.util.List<String> invokedProviders = new java.util.ArrayList<>();

        KourierScheduleRunner.HeadlessTurnExecutor stubExec = req -> {
            invokedSessions.add(req.sessionId());
            resumedFlags.add(req.resumeExisting());
            invokedModels.add(req.model());
            invokedProviders.add(req.provider());
            return new KourierScheduleRunner.HeadlessTurnResult(
                    true, 0, "Pulled 5 morning AI papers for: " + req.prompt(), null);
        };

        try (KourierScheduleRunner runner = new KourierScheduleRunner(tmp, store, inbox, null, stubExec)) {
            ScheduleItem task = store.upsert(new ScheduleItem(
                    null, "Morning AI Digest", ScheduleKind.RECURRING_TASK, ScheduleType.INTERVAL,
                    null, "30m", "UTC", "local", tmp.toString(), null,
                    "Pull top 5 AI papers", ScheduleActionMode.RUN_PROMPT, ScheduleStatus.ACTIVE,
                    "2026-12-29T07:00:00Z", null, null, "2026-12-29T07:30:00Z", 0, null, null, null, null,
                    "anthropic", "claude-haiku-4-5", "researcher", null));

            String dedicatedSid = task.targetSessionId();
            assertNotNull(dedicatedSid);
            assertTrue(dedicatedSid.startsWith("kourier-"));
            assertEquals("anthropic", task.provider());
            assertEquals("claude-haiku-4-5", task.model());
            assertEquals("researcher", task.agent());

            // First due tick wakes the dedicated chat headlessly with configured model/provider
            Instant firstDue = Instant.parse(task.nextFireAt()).plusSeconds(60);
            int fired1 = runner.tickDueSchedules(firstDue, false);
            assertEquals(1, fired1);
            assertEquals(1, invokedSessions.size());
            assertEquals(dedicatedSid, invokedSessions.get(0));
            assertTrue(resumedFlags.get(0));
            assertEquals("claude-haiku-4-5", invokedModels.get(0));
            assertEquals("anthropic", invokedProviders.get(0));

            ScheduleItem after1 = store.findById(task.id()).orElseThrow();
            assertEquals(1, after1.fireCount());
            assertEquals(dedicatedSid, after1.lastResultSessionId());
            assertEquals("claude-haiku-4-5", after1.model());
            assertTrue(after1.lastOutcomeSummary().contains("Pulled 5 morning AI papers"));
            assertEquals(1, inbox.listAlerts(10).size());
            assertEquals(InboxItemKind.SCHEDULE_RUN, inbox.listAlerts(10).get(0).kind());

            // Change the model on the existing schedule and confirm next tick uses the new model in the same chat
            ScheduleItem retargeted = store.upsert(new ScheduleItem(
                    after1.id(), after1.title(), after1.kind(), after1.scheduleType(),
                    after1.dueAt(), after1.schedule(), after1.timezone(), after1.targetPeer(),
                    after1.workingDirectory(), after1.targetSessionId(), after1.prompt(),
                    after1.actionMode(), after1.status(), after1.createdAt(), null,
                    after1.lastFiredAt(), after1.nextFireAt(), after1.fireCount(),
                    after1.lastResultSessionId(), after1.lastOutcomeSummary(),
                    after1.sourceStore(), after1.loopScope(),
                    "gemini", "gemini-4-neon-high", "coder", null));
            assertEquals("gemini-4-neon-high", retargeted.model());

            // Second due tick 31m later reuses the EXACT same dedicated chat with the updated model
            Instant nextDue = Instant.parse(retargeted.nextFireAt()).plusSeconds(60);
            int fired2 = runner.tickDueSchedules(nextDue, false);
            assertEquals(1, fired2);
            assertEquals(2, invokedSessions.size());
            assertEquals(dedicatedSid, invokedSessions.get(1));
            assertEquals("gemini-4-neon-high", invokedModels.get(1));
            assertEquals("gemini", invokedProviders.get(1));
            assertEquals(2, store.findById(task.id()).orElseThrow().fireCount());
            assertEquals(2, store.listRuns(10).size());
        }
    }
}
