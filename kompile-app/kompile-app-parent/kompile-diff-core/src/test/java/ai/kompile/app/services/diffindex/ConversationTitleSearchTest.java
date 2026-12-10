/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.diffindex;

import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConversationTitleSearchTest {

    @TempDir
    Path directory;

    private static ChatSourceAdapter stubAdapter(List<ChatSessionSummary> listed, Map<String, String> byIdTitles) {
        return new ChatSourceAdapter() {
            @Override public String id() { return "kompile"; }
            @Override public String displayName() { return "Kompile"; }
            @Override public SourceInfo discover() { return new SourceInfo("kompile", "Kompile", "/tmp", listed.size(), true, null); }
            @Override public List<ChatSessionSummary> list() { return listed; }
            @Override public List<ChatTurn> readTurns(String sessionId) { return List.of(); }
            @Override public String resolveTitle(String sessionId) {
                return byIdTitles.getOrDefault(sessionId, sessionId);
            }
        };
    }

    @Test
    void searchAndSessionsSupportFullUuidPartialUuidAndConversationTitle() {
        String uuidA = "b298f24a-449a-4aaa-bfe3-51b03ffd7c6e";
        String uuidB = "7c11aa22-9988-4777-8666-1234567890ab";

        ChatSourceAdapter adapter = stubAdapter(
                List.of(new ChatSessionSummary(uuidA, "kompile", "Optimize Diff Index Loading", "claude", 12, 1000L)),
                Map.of(uuidB, "Fix CUDA Memory Leak") // not in list(), only via resolveTitle()
        );
        ConversationTitleResolver resolver = new ConversationTitleResolver(() -> ChatSourceRegistry.of(List.of(adapter)));

        DiffIndexService service = new DiffIndexService(directory);
        service.setTitleResolver(resolver);
        service.init();

        service.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("e1").agent("claude").source("kompile").sessionId(uuidA)
                        .projectDirectory("/repo").filePath("/repo/DiffIndexService.java")
                        .toolName("edit").diffType("edit").oldString("a").newString("b")
                        .timestamp("2026-12-08T10:00:00Z").linesAdded(5).linesRemoved(1)
                        .build(),
                DiffIndexEntry.builder()
                        .id("e2").agent("codex").source("kompile").sessionId(uuidB)
                        .projectDirectory("/repo").filePath("/repo/CudaAllocator.java")
                        .toolName("edit").diffType("edit").oldString("x").newString("y")
                        .timestamp("2026-12-08T11:00:00Z").linesAdded(10).linesRemoved(2)
                        .build()
        ));

        // 1. Search by conversation title
        List<DiffIndexEntry> byTitle = service.search(
                null, null, null, null, null, null, null, 20, null, null, 0,
                null, null, null, null, "diff index loading");
        assertEquals(1, byTitle.size());
        assertEquals("e1", byTitle.get(0).getId());
        assertEquals("Optimize Diff Index Loading", byTitle.get(0).getConversationTitle());

        // 2. Search by partial UUID prefix via conversationQuery -> resolves title via adapter.resolveTitle()
        List<DiffIndexEntry> byPartialUuid = service.search(
                null, null, null, null, null, null, null, 20, null, null, 0,
                null, null, null, null, "7c11aa22");
        assertEquals(1, byPartialUuid.size());
        assertEquals("e2", byPartialUuid.get(0).getId());
        assertEquals("Fix CUDA Memory Leak", byPartialUuid.get(0).getConversationTitle());

        // 3. Search by partial UUID via sessionId param
        List<DiffIndexEntry> bySessionPrefix = service.search(
                null, null, null, null, null, null, null, 20, null, null, 0,
                "b298f24a", null, null, null, null);
        assertEquals(1, bySessionPrefix.size());
        assertEquals("e1", bySessionPrefix.get(0).getId());

        // 4. sessionEntries() resolves unique UUID prefix and enriches title
        List<DiffIndexEntry> sessionHits = service.sessionEntries("7c11aa22");
        assertEquals(1, sessionHits.size());
        assertEquals("Fix CUDA Memory Leak", sessionHits.get(0).getConversationTitle());

        // 5. listSessions(query) filters by title or UUID and includes conversationTitle
        List<Map<String, Object>> sessionsByTitle = service.listSessions("diff index");
        assertEquals(1, sessionsByTitle.size());
        assertEquals(uuidA, sessionsByTitle.get(0).get("sessionId"));
        assertEquals("Optimize Diff Index Loading", sessionsByTitle.get(0).get("conversationTitle"));

        List<Map<String, Object>> sessionsByUuid = service.listSessions("7c11aa22");
        assertEquals(1, sessionsByUuid.size());
        assertEquals(uuidB, sessionsByUuid.get(0).get("sessionId"));
    }

    @Test
    void resolverNeverEchoesRawUuidAsTitle() {
        String uuid = "11111111-2222-3333-4444-555555555555";
        ChatSourceAdapter adapter = stubAdapter(
                List.of(new ChatSessionSummary(uuid, "kompile", uuid, "claude", 1, 100L)),
                Map.of());
        ConversationTitleResolver resolver = new ConversationTitleResolver(() -> ChatSourceRegistry.of(List.of(adapter)));
        assertNull(resolver.resolveTitle(uuid), "echoed UUID must not be treated as a human title");
    }
}
