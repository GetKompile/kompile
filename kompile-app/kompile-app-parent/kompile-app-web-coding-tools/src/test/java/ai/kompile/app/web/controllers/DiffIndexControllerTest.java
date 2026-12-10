/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.diffindex.ConversationTitleResolver;
import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.app.services.diffindex.TranscriptContextResponse;
import ai.kompile.app.services.diffindex.TranscriptContextService;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiffIndexControllerTest {

    @TempDir
    Path directory;

    @Test
    void syncFromDiskDebouncedInvokesLoadNewFromDiskAndDebouncesBurst() {
        AtomicInteger syncCalls = new AtomicInteger();
        DiffIndexService service = new DiffIndexService(directory) {
            @Override
            public void loadNewFromDisk() {
                syncCalls.incrementAndGet();
                super.loadNewFromDisk();
            }
        };
        service.init();

        DiffIndexController controller = new DiffIndexController(service);
        controller.getStats();
        controller.listProjects();
        controller.listAgents();
        controller.listModels();
        controller.search(null, null, null, null, null, null, null, 20, null, null, null, null, null, null, null, null, null, false);

        assertEquals(1, syncCalls.get(),
                "parallel UI startup burst should trigger exactly one debounced loadNewFromDisk() call");
    }

    @Test
    void searchMetadataOnlyOmitsDiffPayloadsWhileGetEntryHydratesOnDemand() {
        DiffIndexService service = new DiffIndexService(directory);
        service.init();
        service.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("entry-large")
                        .agent("claude")
                        .source("kompile")
                        .sessionId("session-1")
                        .projectDirectory("/repo")
                        .filePath("/repo/Large.java")
                        .toolName("edit")
                        .diffType("edit")
                        .oldString("old body")
                        .newString("new body")
                        .unifiedDiff("@@ -1,1 +1,1 @@\n-old body\n+new body\n")
                        .timestamp("2026-12-09T03:00:00Z")
                        .linesAdded(1)
                        .linesRemoved(1)
                        .build()
        ));

        DiffIndexController controller = new DiffIndexController(service);

        List<DiffIndexEntry> light = controller.search(
                null, null, null, null, null, null, null, 20, null, null, null, null, null, null, null, null, null, false)
                .getBody();
        assertNotNull(light);
        assertEquals(1, light.size());
        assertEquals("entry-large", light.get(0).getId());
        assertNull(light.get(0).getUnifiedDiff(), "includeContent=false must omit unifiedDiff");
        assertNull(light.get(0).getOldString(), "includeContent=false must omit oldString");
        assertNull(light.get(0).getNewString(), "includeContent=false must omit newString");

        DiffIndexEntry compactDetail = controller.getEntry("entry-large", true).getBody();
        assertNotNull(compactDetail);
        assertNotNull(compactDetail.getUnifiedDiff());
        assertNull(compactDetail.getOldString(), "diffOnly=true omits redundant oldString when unifiedDiff exists");
        assertNull(compactDetail.getNewString(), "diffOnly=true omits redundant newString when unifiedDiff exists");

        DiffIndexEntry fullDetail = controller.getEntry("entry-large", false).getBody();
        assertNotNull(fullDetail);
        assertEquals("old body", fullDetail.getOldString());
        assertEquals("new body", fullDetail.getNewString());
    }

    @Test
    void entryAndSessionTranscriptContextEndpointsReturnAnchoredWindow() {
        String sessionId = "99999999-aaaa-4bbb-8ccc-dddddddddddd";
        Instant base = Instant.parse("2026-12-08T14:00:00Z");
        List<ChatTurn> turns = List.of(
                new ChatTurn("user", "Inspect Foo.java", base),
                new ChatTurn("assistant", "Reading Foo.java", base.plusSeconds(10)),
                new ChatTurn("user", "Update Foo.java to handle nulls", base.plusSeconds(20)),
                new ChatTurn("assistant", "Edited Foo.java to add null check.", base.plusSeconds(30)),
                new ChatTurn("user", "Run the tests please", base.plusSeconds(40))
        );

        ChatSourceAdapter adapter = new ChatSourceAdapter() {
            @Override public String id() { return "kompile"; }
            @Override public String displayName() { return "Kompile"; }
            @Override public SourceInfo discover() { return new SourceInfo("kompile", "Kompile", "/tmp", 1, true, null); }
            @Override public List<ChatSessionSummary> list() {
                return List.of(new ChatSessionSummary(sessionId, "kompile", "Fix Foo Null Check", "claude", turns.size(), 1000L));
            }
            @Override public List<ChatTurn> readTurns(String id) {
                return sessionId.equals(id) ? turns : List.of();
            }
            @Override public String resolveTitle(String id) {
                return sessionId.equals(id) ? "Fix Foo Null Check" : id;
            }
        };
        ChatSourceRegistry registry = ChatSourceRegistry.of(List.of(adapter));
        ConversationTitleResolver titleResolver = new ConversationTitleResolver(() -> registry);

        DiffIndexService service = new DiffIndexService(directory);
        service.setTitleResolver(titleResolver);
        service.setTranscriptContextService(new TranscriptContextService(service, titleResolver, () -> registry));
        service.init();
        service.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("entry-foo").agent("claude").source("kompile").sessionId(sessionId)
                        .projectDirectory("/repo").filePath("/repo/Foo.java")
                        .toolName("edit").diffType("edit").oldString("a").newString("b")
                        .timestamp(base.plusSeconds(31).toString())
                        .linesAdded(4).linesRemoved(1)
                        .build()
        ));

        DiffIndexController controller = new DiffIndexController(service);

        ResponseEntity<TranscriptContextResponse> entryResp =
                controller.getEntryTranscriptContext("entry-foo", 1, 1, null, null);
        assertEquals(200, entryResp.getStatusCode().value());
        TranscriptContextResponse body = entryResp.getBody();
        assertNotNull(body);
        assertTrue(body.available());
        assertEquals("Fix Foo Null Check", body.conversationTitle());
        assertEquals(3, body.anchorTurnIndex());
        assertEquals(2, body.precedingPromptIndex());
        assertEquals(3, body.turns().size());
        assertTrue(body.hasEarlier());
        assertEquals(false, body.hasLater());

        ResponseEntity<TranscriptContextResponse> sessionResp =
                controller.getSessionTranscriptContext(sessionId, null, base.plusSeconds(31).toString(), "/repo/Foo.java", "kompile", 2, 2, null, null);
        assertEquals(200, sessionResp.getStatusCode().value());
        assertNotNull(sessionResp.getBody());
        assertTrue(sessionResp.getBody().available());
        assertEquals(3, sessionResp.getBody().anchorTurnIndex());
    }
}
