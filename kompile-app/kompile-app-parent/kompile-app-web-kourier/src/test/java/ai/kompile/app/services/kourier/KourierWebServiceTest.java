/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.kourier;

import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.common.kourier.KourierAgentEventIndex;
import ai.kompile.cli.common.kourier.KourierInboxStateStore;
import ai.kompile.cli.common.kourier.KourierModels.*;
import ai.kompile.cli.common.kourier.KourierScheduleStore;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class KourierWebServiceTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void aggregatesLocalAndRemotePeersIntoOverviewInboxAndCalendar(@TempDir Path tmp) throws Exception {
        long now = System.currentTimeMillis();
        // Configure one paired peer on disk
        Path peersDir = tmp.resolve("sync").resolve("peers");
        Files.createDirectories(peersDir);
        Files.writeString(peersDir.resolve("dgx-spark.json"),
                "{\"address\":\"tls://10.0.0.5:7337\",\"hostname\":\"dgx-spark\",\"inboundOnly\":false}");

        AgentEvent remoteBlocked = new AgentEvent(
                "evt:dgx-spark:claude-code:r-1", "dgx-spark", "r-1", "claude-code", "Claude Code",
                "/workspace/dl4j", "dl4j", "CUDA kernel benchmark", AgentStatus.BLOCKED,
                BlockedKind.APPROVAL, "Waiting for user approval on benchmark run",
                "Waiting for user approval on benchmark run", 5, now - 120_000L, now - 120_000L,
                "claude-opus", "claude-code", "fp-r1");
        ScheduleItem remoteSchedule = new ScheduleItem(
                "ksc-r1", "Nightly GPU sweep", ScheduleKind.RECURRING_TASK, ScheduleType.CRON,
                null, "0 2 * * *", "UTC", "dgx-spark", "/workspace/dl4j", null,
                "Run GPU suite", ScheduleActionMode.RUN_PROMPT, ScheduleStatus.ACTIVE,
                "2026-12-28T00:00:00Z", "2026-12-28T00:00:00Z", null, "2026-12-29T02:00:00Z",
                0, null, null, "kourier", null);

        KourierPeerBridge bridge = new KourierPeerBridge(tmp, (args, timeout) -> {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("ok", true);
            var peers = root.putArray("peers");
            ObjectNode p = peers.addObject();
            p.put("ok", true);
            p.put("peer", "dgx-spark");
            p.put("reachable", true);
            p.put("inboundOnly", false);
            p.put("address", "tls://10.0.0.5:7337");
            p.put("hostname", "dgx-spark");
            p.putArray("events").add(MAPPER.valueToTree(remoteBlocked));
            p.putArray("schedules").add(MAPPER.valueToTree(remoteSchedule));
            p.putArray("runs");
            p.putArray("alerts");
            p.putArray("coordinationMessages");
            p.putArray("channelInbox");
            return root;
        });

        ChatSourceAdapter localAdapter = new ChatSourceAdapter() {
            @Override public String id() { return "kompile"; }
            @Override public String displayName() { return "Kompile"; }
            @Override public SourceInfo discover() { return SourceInfo.available("kompile", "Kompile", tmp.toString(), 1); }
            @Override public List<ChatSessionSummary> list() {
                return List.of(new ChatSessionSummary("loc-1", "kompile", "Kourier build", "kompile", 2, now - 30_000L, "/repo/kompile"));
            }
            @Override public Optional<SessionLiveState> sessionLiveState(String sessionId) {
                return Optional.of(new SessionLiveState("fp-loc-1", now - 30_000L, false, null));
            }
            @Override public List<ChatTurn> readTurns(String sessionId) { return List.of(); }
            @Override public List<RichTurn> readRichTurns(String sessionId) {
                return List.of(new RichTurn("assistant", "Completed Kourier module wiring and tests passed.",
                        null, List.of(), Instant.ofEpochMilli(now - 30_000L), false));
            }
        };

        KourierAggregationService service = new KourierAggregationService(
                tmp,
                new KourierAgentEventIndex(tmp, List.of(localAdapter), 300_000L, 20),
                new KourierScheduleStore(tmp),
                new KourierInboxStateStore(tmp),
                bridge);
        KourierScheduleDispatcher dispatcher = new KourierScheduleDispatcher(service);

        ScheduleItem localReminder = service.upsertSchedule(new ScheduleItem(
                null, "Ship Kourier", ScheduleKind.REMINDER, ScheduleType.ONCE,
                Instant.ofEpochMilli(now + 3_600_000L).toString(), null, "UTC", "local",
                "/repo/kompile", null, "Verify UI + backend", ScheduleActionMode.NOTIFY_INBOX,
                ScheduleStatus.ACTIVE, null, null, null, null, 0, null, null, null, null));
        assertNotNull(localReminder.id());

        OverviewSnapshot snap = service.overview(Set.of(), true);
        assertEquals(2, snap.peers().size());
        assertEquals(1, snap.blockedAgents().size());
        assertEquals("dgx-spark", snap.blockedAgents().get(0).peer());
        assertEquals(1, snap.concludedAgents().size());
        assertEquals("local", snap.concludedAgents().get(0).peer());
        assertEquals(2, snap.activeScheduleCount());

        // Trigger reminder immediately and verify it lands in inbox + runs
        assertTrue(dispatcher.runNow(localReminder.id()).isPresent());
        List<InboxItem> inbox = service.listInbox(Set.of(), null, false, null);
        assertTrue(inbox.stream().anyMatch(i -> i.kind() == InboxItemKind.BLOCKED_AGENT && "dgx-spark".equals(i.peer())));
        assertTrue(inbox.stream().anyMatch(i -> i.kind() == InboxItemKind.CONCLUDED_AGENT && "local".equals(i.peer())));
        assertTrue(inbox.stream().anyMatch(i -> i.kind() == InboxItemKind.REMINDER_FIRED));

        // Triage blocked alert -> ACKED
        service.triageInbox(remoteBlocked.eventId(), "local", null, TriageState.ACKED, 0L);
        List<InboxItem> afterAck = service.listInbox(Set.of(), null, false, null);
        assertEquals(TriageState.ACKED, afterAck.stream()
                .filter(i -> i.id().equals(remoteBlocked.eventId())).findFirst().orElseThrow().triageState());

        // Calendar includes events + projected future schedules
        List<CalendarEntry> cal = service.listCalendar(now - 86_400_000L, now + 3L * 86_400_000L, Set.of());
        assertTrue(cal.stream().anyMatch(c -> c.kind() == CalendarEntryKind.AGENT_BLOCKED));
        assertTrue(cal.stream().anyMatch(c -> c.kind() == CalendarEntryKind.AGENT_CONCLUDED));
        assertTrue(cal.stream().anyMatch(c -> c.kind() == CalendarEntryKind.RECURRING_TASK && c.projected()));
    }
}
