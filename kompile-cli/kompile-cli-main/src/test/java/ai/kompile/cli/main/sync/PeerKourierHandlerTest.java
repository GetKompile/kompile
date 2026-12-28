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
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PeerKourierHandlerTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void handlesSnapshotScheduleUpsertActionAndInboxAck(@TempDir Path tmp) {
        PeerKourierHandler handler = new PeerKourierHandler(tmp, null, true);

        ScheduleItem item = new ScheduleItem(
                null, "Nightly digest", ScheduleKind.RECURRING_TASK, ScheduleType.CRON,
                null, "0 22 * * *", "UTC", "spark", "/repo/kompile", null,
                "Summarize builds", ScheduleActionMode.RUN_PROMPT, ScheduleStatus.ACTIVE,
                null, null, null, null, 0, null, null, null, null);
        ObjectNode upsertReq = SyncProtocol.request(1, PeerKourierHandler.OP_SCHEDULE_UPSERT);
        upsertReq.set("schedule", MAPPER.valueToTree(item));
        ObjectNode upsertRes = handler.handle(upsertReq);
        assertTrue(upsertRes.path("ok").asBoolean());
        String id = upsertRes.path("schedule").path("id").asText();
        assertFalse(id.isBlank());

        ObjectNode snapReq = SyncProtocol.request(2, PeerKourierHandler.OP_SNAPSHOT)
                .put("peerName", "spark").put("limit", 50);
        ObjectNode snapRes = handler.handle(snapReq);
        assertTrue(snapRes.path("ok").asBoolean());
        assertEquals(1, snapRes.path("schedules").size());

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
