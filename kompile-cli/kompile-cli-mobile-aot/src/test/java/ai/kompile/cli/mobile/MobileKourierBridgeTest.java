/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mobile;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.sync.PeerService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies embedded mobile Kourier RPCs ({@code kourier.*}) and Tailscale/hostname peer address normalization.
 */
class MobileKourierBridgeTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    private JsonNode call(MobileHarnessEngine engine, String method, String paramsJson) throws Exception {
        return MAPPER.readTree(engine.callJson(method, paramsJson));
    }

    @Test
    void normalizesTailscaleAndManualPeerAddresses() {
        assertEquals("tls://fedora.tail883e56.ts.net:7337",
                PeerService.normalizePeerAddress("fedora.tail883e56.ts.net", "", 7337));
        assertEquals("tls://fedora.tail883e56.ts.net:9443",
                PeerService.normalizePeerAddress("fedora.tail883e56.ts.net:9443", "", 7337));
        assertEquals("tls://100.64.0.12:7337",
                PeerService.normalizePeerAddress("100.64.0.12", "", 7337));
        assertEquals("tls://100.64.0.12:7337",
                PeerService.normalizePeerAddress("https://100.64.0.12:7337/", "", 7337));
        assertEquals("tls://spark.tail123.ts.net:7337",
                PeerService.normalizePeerAddress("", "spark.tail123.ts.net", 7337));
        assertEquals("tls://[fd7a:115c:a1e0::1]:7337",
                PeerService.normalizePeerAddress("fd7a:115c:a1e0::1", "", 7337));
    }

    @Test
    void supportsKourierSnapshotScheduleLifecycleAndInboxTriage() throws Exception {
        Path home = Files.createDirectories(temp.resolve("home-kourier"));
        Path work = Files.createDirectories(temp.resolve("work-kourier"));
        try (MobileHarnessEngine engine = new MobileHarnessEngine(home, work, "")) {
            // Empty initial snapshot succeeds cleanly with zero peers
            JsonNode empty = call(engine, "kourier.snapshot", "{}");
            assertTrue(empty.path("ok").asBoolean(), empty.toString());
            assertEquals(0, empty.path("totalPeerCount").asInt());
            assertEquals(0, empty.path("connectedPeerCount").asInt());

            // Create a local reminder / recurring task
            JsonNode created = call(engine, "kourier.schedule_upsert", """
                    {
                      "peer": "local",
                      "title": "Morning standup check",
                      "kind": "RECURRING_TASK",
                      "scheduleType": "CRON",
                      "schedule": "0 9 * * *",
                      "timezone": "UTC",
                      "prompt": "Summarize overnight peer agent runs",
                      "provider": "anthropic",
                      "model": "claude-haiku-4-5"
                    }
                    """);
            assertTrue(created.path("ok").asBoolean(), created.toString());
            String schedId = created.path("schedule").path("id").asText();
            assertFalse(schedId.isBlank());
            assertEquals("claude-haiku-4-5", created.path("schedule").path("model").asText());

            // Pause -> Resume -> Run Now (emits local alert into inbox!)
            JsonNode paused = call(engine, "kourier.schedule_action",
                    "{\"peer\":\"local\",\"scheduleId\":\"" + schedId + "\",\"scheduleAction\":\"pause\"}");
            assertTrue(paused.path("ok").asBoolean());
            assertEquals("PAUSED", paused.path("schedule").path("status").asText());

            JsonNode resumed = call(engine, "kourier.schedule_action",
                    "{\"peer\":\"local\",\"scheduleId\":\"" + schedId + "\",\"scheduleAction\":\"resume\"}");
            assertTrue(resumed.path("ok").asBoolean());
            assertEquals("ACTIVE", resumed.path("schedule").path("status").asText());

            JsonNode triggered = call(engine, "kourier.schedule_action",
                    "{\"peer\":\"local\",\"scheduleId\":\"" + schedId + "\",\"scheduleAction\":\"run-now\"}");
            assertTrue(triggered.path("ok").asBoolean());

            // Snapshot now surfaces the schedule AND the fired reminder alert in inbox
            JsonNode snap = call(engine, "kourier.snapshot", "{}");
            assertTrue(snap.path("ok").asBoolean());
            assertEquals(1, snap.path("schedules").size());
            assertEquals(1, snap.path("inbox").size());
            assertEquals(1, snap.path("unreadCount").asInt());
            String alertId = snap.path("inbox").get(0).path("id").asText();
            assertEquals("REMINDER_FIRED", snap.path("inbox").get(0).path("kind").asText());

            // Ack the inbox item -> unreadCount drops to 0
            JsonNode acked = call(engine, "kourier.inbox_ack",
                    "{\"peer\":\"local\",\"itemId\":\"" + alertId + "\",\"state\":\"ACKED\"}");
            assertTrue(acked.path("ok").asBoolean());
            JsonNode afterAck = call(engine, "kourier.snapshot", "{}");
            assertEquals(0, afterAck.path("unreadCount").asInt());
            assertEquals("ACKED", afterAck.path("inbox").get(0).path("triageState").asText());

            // Archive removes it from active inbox list
            JsonNode archived = call(engine, "kourier.inbox_ack",
                    "{\"peer\":\"local\",\"itemId\":\"" + alertId + "\",\"state\":\"ARCHIVED\"}");
            assertTrue(archived.path("ok").asBoolean());
            JsonNode afterArchive = call(engine, "kourier.snapshot", "{}");
            assertEquals(0, afterArchive.path("inbox").size());

            // Models query succeeds even with zero peers
            JsonNode models = call(engine, "kourier.models", "{}");
            assertTrue(models.path("ok").asBoolean());
            assertTrue(models.path("models").isArray());

            // Delete schedule
            JsonNode deleted = call(engine, "kourier.schedule_action",
                    "{\"peer\":\"local\",\"scheduleId\":\"" + schedId + "\",\"scheduleAction\":\"delete\"}");
            assertTrue(deleted.path("ok").asBoolean());
            assertTrue(deleted.path("deleted").asBoolean());
        }
    }
}
