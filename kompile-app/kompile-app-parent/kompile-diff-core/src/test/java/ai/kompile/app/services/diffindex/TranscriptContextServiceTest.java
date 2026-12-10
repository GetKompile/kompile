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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TranscriptContextServiceTest {

    @TempDir
    Path directory;

    private static ChatSourceAdapter stubAdapter(String id,
                                                 Map<String, List<ChatTurn>> transcripts,
                                                 Map<String, String> titles) {
        return new ChatSourceAdapter() {
            @Override public String id() { return id; }
            @Override public String displayName() { return id; }
            @Override public SourceInfo discover() {
                return new SourceInfo(id, id, "/tmp", transcripts.size(), true, null);
            }
            @Override public List<ChatSessionSummary> list() {
                List<ChatSessionSummary> out = new ArrayList<>();
                titles.forEach((sid, title) ->
                        out.add(new ChatSessionSummary(sid, id, title, "claude",
                                transcripts.getOrDefault(sid, List.of()).size(), 1000L)));
                return out;
            }
            @Override public List<ChatTurn> readTurns(String sessionId) {
                return transcripts.getOrDefault(sessionId, List.of());
            }
            @Override public String resolveTitle(String sessionId) {
                return titles.getOrDefault(sessionId, sessionId);
            }
        };
    }

    @Test
    void anchorsToExactTurnInLongTranscriptAndPagesEarlierAndLater() {
        String sessionId = "11111111-2222-4333-8444-555555555555";
        Instant base = Instant.parse("2026-12-08T10:00:00Z");

        // Build a 260-turn transcript (exceeds the old 200-turn tail cap)
        List<ChatTurn> turns = new ArrayList<>();
        for (int i = 0; i < 260; i++) {
            String role = (i % 2 == 0) ? "user" : "assistant";
            String content = (i == 41)
                    ? "Updating DiffIndexService.java to add compact catalog metadata."
                    : "Turn message #" + i;
            turns.add(new ChatTurn(role, content, base.plusSeconds(i * 10L)));
        }

        ChatSourceAdapter adapter = stubAdapter("kompile",
                Map.of(sessionId, turns),
                Map.of(sessionId, "Long Refactoring Session"));
        ChatSourceRegistry registry = ChatSourceRegistry.of(List.of(adapter));
        ConversationTitleResolver titleResolver = new ConversationTitleResolver(() -> registry);

        DiffIndexService diffIndex = new DiffIndexService(directory);
        diffIndex.setTitleResolver(titleResolver);
        diffIndex.setTranscriptContextService(new TranscriptContextService(diffIndex, titleResolver, () -> registry));
        diffIndex.init();

        // Diff occurred right around turn #41 (base + 412s)
        diffIndex.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("entry-41").agent("claude").source("kompile").sessionId(sessionId)
                        .projectDirectory("/repo").filePath("/repo/src/DiffIndexService.java")
                        .toolName("edit").diffType("edit").oldString("old").newString("new")
                        .timestamp(base.plusSeconds(412).toString())
                        .linesAdded(12).linesRemoved(4)
                        .build(),
                DiffIndexEntry.builder()
                        .id("entry-43").agent("claude").source("kompile").sessionId(sessionId)
                        .projectDirectory("/repo").filePath("/repo/src/OtherFile.java")
                        .toolName("edit").diffType("edit").oldString("a").newString("b")
                        .timestamp(base.plusSeconds(431).toString())
                        .linesAdded(3).linesRemoved(1)
                        .build()
        ));

        TranscriptContextResponse centered = diffIndex.transcriptContextService()
                .forEntry("entry-41", 3, 3, null, null);

        assertTrue(centered.available());
        assertEquals("Long Refactoring Session", centered.conversationTitle());
        assertEquals(260, centered.totalTurns());
        assertEquals(41, centered.anchorTurnIndex());
        assertEquals(40, centered.precedingPromptIndex());
        assertEquals("timestamp_file", centered.anchorReason());
        assertEquals(38, centered.windowStart());
        assertEquals(44, centered.windowEnd());
        assertTrue(centered.hasEarlier());
        assertTrue(centered.hasLater());
        assertEquals(7, centered.turns().size());

        TranscriptContextTurn anchorTurn = centered.turns().stream()
                .filter(TranscriptContextTurn::anchor).findFirst().orElseThrow();
        assertEquals(41, anchorTurn.index());
        assertTrue(anchorTurn.relatedEntryIds().contains("entry-41"));
        assertTrue(anchorTurn.touchedFiles().contains("/repo/src/DiffIndexService.java"));

        TranscriptContextTurn promptTurn = centered.turns().stream()
                .filter(TranscriptContextTurn::precedingPrompt).findFirst().orElseThrow();
        assertEquals(40, promptTurn.index());
        assertEquals("user", promptTurn.role());

        // Neighboring edit at turn #43 should also be correlated in the window
        TranscriptContextTurn turn43 = centered.turns().stream()
                .filter(t -> t.index() == 43).findFirst().orElseThrow();
        assertTrue(turn43.relatedEntryIds().contains("entry-43"));
        assertTrue(turn43.touchedFiles().contains("/repo/src/OtherFile.java"));

        // Page earlier (startIndex=30, count=8) -> turns 30..37
        TranscriptContextResponse earlier = diffIndex.transcriptContextService()
                .forEntry("entry-41", null, null, 30, 8);
        assertTrue(earlier.available());
        assertEquals(30, earlier.windowStart());
        assertEquals(37, earlier.windowEnd());
        assertEquals(8, earlier.turns().size());
        assertTrue(earlier.hasEarlier());
        assertTrue(earlier.hasLater());

        // Page to the very start -> hasEarlier becomes false
        TranscriptContextResponse atStart = diffIndex.transcriptContextService()
                .forEntry("entry-41", null, null, 0, 5);
        assertEquals(0, atStart.windowStart());
        assertEquals(4, atStart.windowEnd());
        assertFalse(atStart.hasEarlier());
        assertTrue(atStart.hasLater());
    }

    @Test
    void fallsBackToFileMentionWhenTurnsLackTimestamps() {
        String sessionId = "22222222-3333-4444-8555-666666666666";
        List<ChatTurn> turns = List.of(
                new ChatTurn("user", "Please inspect the scheduler."),
                new ChatTurn("assistant", "Checking Scheduler.java now."),
                new ChatTurn("user", "Now fix TokenBucket.java."),
                new ChatTurn("assistant", "Applied fix to TokenBucket.java to prevent starvation."),
                new ChatTurn("user", "Thanks!")
        );

        ChatSourceAdapter adapter = stubAdapter("claude-code",
                Map.of(sessionId, turns),
                Map.of(sessionId, "Fix TokenBucket"));
        ChatSourceRegistry registry = ChatSourceRegistry.of(List.of(adapter));
        ConversationTitleResolver titleResolver = new ConversationTitleResolver(() -> registry);

        DiffIndexService diffIndex = new DiffIndexService(directory);
        diffIndex.setTitleResolver(titleResolver);
        diffIndex.setTranscriptContextService(new TranscriptContextService(diffIndex, titleResolver, () -> registry));
        diffIndex.init();

        diffIndex.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("e-no-ts").agent("claude").source("claude").sessionId(sessionId)
                        .projectDirectory("/repo").filePath("/repo/TokenBucket.java")
                        .toolName("edit").diffType("edit").oldString("a").newString("b")
                        .timestamp("2026-12-08T12:00:00Z")
                        .linesAdded(2).linesRemoved(1)
                        .build()
        ));

        TranscriptContextResponse res = diffIndex.transcriptContextService()
                .forEntry("e-no-ts", 2, 2, null, null);
        assertTrue(res.available());
        assertEquals(3, res.anchorTurnIndex());
        assertEquals(2, res.precedingPromptIndex());
        assertEquals("file_mention", res.anchorReason());
    }

    @Test
    void prefersWorkerTranscriptIdWhenPresentAndHandlesMissingTranscript() {
        String parentSession = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
        String workerTranscript = "worker-transcript-999";

        List<ChatTurn> workerTurns = List.of(
                new ChatTurn("user", "Implement helper in WorkerHelper.java"),
                new ChatTurn("assistant", "Wrote WorkerHelper.java with unit tests.")
        );

        ChatSourceAdapter adapter = stubAdapter("kompile",
                Map.of(workerTranscript, workerTurns),
                Map.of(parentSession, "Parent Swarm Task"));
        ChatSourceRegistry registry = ChatSourceRegistry.of(List.of(adapter));
        ConversationTitleResolver titleResolver = new ConversationTitleResolver(() -> registry);

        DiffIndexService diffIndex = new DiffIndexService(directory);
        diffIndex.setTitleResolver(titleResolver);
        diffIndex.setTranscriptContextService(new TranscriptContextService(diffIndex, titleResolver, () -> registry));
        diffIndex.init();

        diffIndex.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("e-worker").agent("kompile").source("kompile")
                        .sessionId(parentSession).transcriptId(workerTranscript)
                        .projectDirectory("/repo").filePath("/repo/WorkerHelper.java")
                        .toolName("write").diffType("write").newString("class WorkerHelper {}")
                        .linesAdded(1).linesRemoved(0)
                        .build()
        ));

        TranscriptContextResponse workerRes = diffIndex.transcriptContextService()
                .forEntry("e-worker", 4, 4, null, null);
        assertTrue(workerRes.available());
        assertEquals(workerTranscript, workerRes.transcriptId());
        assertEquals(parentSession, workerRes.sessionId());
        assertEquals(1, workerRes.anchorTurnIndex());

        TranscriptContextResponse missingRes = diffIndex.transcriptContextService()
                .forSession("nonexistent-session", null, null, null, null, 4, 4, null, null);
        assertFalse(missingRes.available());
        assertNotNull(missingRes.unavailableReason());
        assertTrue(missingRes.turns().isEmpty());
    }

    @Test
    void forSessionAndCorrelationUseMetadataOnlySessionEntriesWithoutHydratingAllDiffs() {
        String sessionId = "cccccccc-dddd-4eee-8fff-111111111111";
        Instant t0 = Instant.parse("2026-12-09T02:00:00Z");
        List<ChatTurn> turns = List.of(
                new ChatTurn("user", "Edit Alpha.java and Beta.java", t0),
                new ChatTurn("assistant", "Updated Alpha.java and Beta.java", t0.plusSeconds(10))
        );

        ChatSourceAdapter adapter = stubAdapter("kompile",
                Map.of(sessionId, turns),
                Map.of(sessionId, "Metadata-Only Session Lookup"));
        ChatSourceRegistry registry = ChatSourceRegistry.of(List.of(adapter));
        ConversationTitleResolver titleResolver = new ConversationTitleResolver(() -> registry);

        java.util.concurrent.atomic.AtomicInteger fullHydrateCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger metaCalls = new java.util.concurrent.atomic.AtomicInteger();
        DiffIndexService diffIndex = new DiffIndexService(directory) {
            @Override
            public List<DiffIndexEntry> sessionEntries(String sid, boolean includeContent) {
                if (includeContent) {
                    fullHydrateCalls.incrementAndGet();
                } else {
                    metaCalls.incrementAndGet();
                }
                return super.sessionEntries(sid, includeContent);
            }
        };
        diffIndex.setTitleResolver(titleResolver);
        diffIndex.setTranscriptContextService(new TranscriptContextService(diffIndex, titleResolver, () -> registry));
        diffIndex.init();

        diffIndex.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("m-1").agent("claude").source("kompile").sessionId(sessionId)
                        .projectDirectory("/repo").filePath("/repo/Alpha.java")
                        .toolName("edit").diffType("edit").unifiedDiff("@@ -1 +1 @@\n-a\n+b\n")
                        .timestamp(t0.plusSeconds(12).toString()).linesAdded(1).linesRemoved(1)
                        .build(),
                DiffIndexEntry.builder()
                        .id("m-2").agent("claude").source("kompile").sessionId(sessionId)
                        .projectDirectory("/repo").filePath("/repo/Beta.java")
                        .toolName("edit").diffType("edit").unifiedDiff("@@ -1 +1 @@\n-c\n+d\n")
                        .timestamp(t0.plusSeconds(14).toString()).linesAdded(1).linesRemoved(1)
                        .build()
        ));

        TranscriptContextResponse res = diffIndex.transcriptContextService()
                .forSession(sessionId, null, t0.plusSeconds(12).toString(), "/repo/Alpha.java", "kompile", 4, 4, null, null);
        assertTrue(res.available());
        assertEquals(0, fullHydrateCalls.get(), "TranscriptContextService must never full-hydrate all session entries");
        assertTrue(metaCalls.get() >= 2, "Expected metadata-only sessionEntries calls for anchor pick and window correlation");
    }
}
