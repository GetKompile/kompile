/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.ChatMemory;
import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for production {@link ChronologicalMemoryTimeline}, {@link MemoryObserverService},
 * and their integration with {@link MemoryTool} and {@link ChatMemory}.
 * Uses zero real models/encoders (safe for fast policy Surefire runs).
 */
class ChronologicalMemoryTimelineTest {

    private static final ObjectMapper OM = new ObjectMapper();

    @Test
    void materializesThreeTierLayoutAndSelectsDateRangeShards(@TempDir Path workDir) throws Exception {
        Path memDir = workDir.resolve(".kompile").resolve("memory");
        List<ChronologicalMemoryTimeline.SessionEntry> sessions = List.of(
                new ChronologicalMemoryTimeline.SessionEntry(1, "sess_a", "2024-08-05", List.of(
                        new ChronologicalMemoryTimeline.TurnEntry("D1:1", "user",
                                "We moved the PostgreSQL cluster port from 5432 to 5444 on August 5, 2024."),
                        new ChronologicalMemoryTimeline.TurnEntry("D1:2", "assistant",
                                "Noted port 5444."))),
                new ChronologicalMemoryTimeline.SessionEntry(2, "sess_b", "2024-11-05", List.of(
                        new ChronologicalMemoryTimeline.TurnEntry("D2:1", "user",
                                "We upgraded Redis to 7.4 and set maxmemory=16gb on November 5, 2024.")))
        );

        var mat = ChronologicalMemoryTimeline.materialize(memDir, sessions);
        assertEquals(2, mat.sessionsWritten());
        assertEquals(1, mat.userShardsWritten());
        assertTrue(Files.isRegularFile(memDir.resolve("session_timeline.md")));
        assertTrue(Files.isRegularFile(memDir.resolve("u0001_timeline.md")));
        assertTrue(Files.isRegularFile(memDir.resolve("s0001_sess_a.md")));

        // Date-range selection over user timeline shards (zero LLM)
        String augOnly = ChronologicalMemoryTimeline.selectTemporalShards(
                memDir, "What port change happened on August 5, 2024?", 4_000);
        assertTrue(augOnly.contains("5444"), "Expected Aug 5 entry, got: " + augOnly);
        assertFalse(augOnly.contains("Redis to 7.4"), "Should exclude Nov 5 entry");

        // Observer + Reflector consolidation with refusal retry
        AtomicInteger calls = new AtomicInteger();
        var obsRes = MemoryObserverService.consolidate(memDir, sessions, prompt -> {
            if (calls.getAndIncrement() == 0) {
                return "I can't write the observational log because this is not a git repository.";
            }
            return "- [2024-08-05 | S1] [UPDATE] PostgreSQL port changed 5432 -> 5444\n"
                    + "- [2024-11-05 | S2] Redis upgraded to 7.4 (maxmemory=16gb)";
        });
        assertEquals(2, obsRes.sessionsObserved());
        assertEquals(1, obsRes.windowsWritten());
        assertEquals(2, calls.get(), "Expected refusal retry");
        assertTrue(Files.isRegularFile(memDir.resolve("o0001_obs.md")));
        assertTrue(Files.isRegularFile(memDir.resolve("observations_master.md")));

        // Date-range selection prefers dated observation shards once consolidated
        String novObs = ChronologicalMemoryTimeline.selectTemporalShards(
                memDir, "What happened around 2024-11-05?", 4_000);
        assertTrue(novObs.contains("Redis upgraded to 7.4"), "Expected observation shard, got: " + novObs);
    }

    @Test
    void memoryToolTimelineObserveAndTemporalRecallWorkEndToEnd(@TempDir Path workDir) throws Exception {
        MemoryTool tool = new MemoryTool();
        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        ToolContext ctx = new ToolContext("sess-live-1", null, perms, workDir, null);

        // 1. Append a dated turn via action=timeline
        ObjectNode appendArgs = OM.createObjectNode();
        appendArgs.put("action", "timeline");
        appendArgs.put("scope", "project");
        appendArgs.put("name", "user");
        appendArgs.put("description", "2025-03-14");
        appendArgs.put("content", "Deployment window locked to 2025-03-14 02:00 UTC for region eu-central-1.");
        ToolResult appendRes = tool.execute(appendArgs, ctx);
        assertFalse(appendRes.isError(), appendRes.getOutput());

        // 2. Recall with temporal date cue automatically augments with temporal window
        ObjectNode recallArgs = OM.createObjectNode();
        recallArgs.put("action", "recall");
        recallArgs.put("scope", "project");
        recallArgs.put("query", "What was scheduled on March 14, 2025?");
        ToolResult recallRes = tool.execute(recallArgs, ctx);
        assertFalse(recallRes.isError(), recallRes.getOutput());
        assertTrue(recallRes.getOutput().contains("eu-central-1"), recallRes.getOutput());
        assertEquals(Boolean.TRUE, recallRes.getMetadata().get("temporalBoost"));

        // 3. Opt-in observe action without completer reports $0 status cleanly
        ObjectNode obsArgs = OM.createObjectNode();
        obsArgs.put("action", "observe");
        obsArgs.put("scope", "project");
        ToolResult statusRes = tool.execute(obsArgs, ctx);
        assertFalse(statusRes.isError(), statusRes.getOutput());
        assertTrue(statusRes.getOutput().contains("opt-in"));

        // 4. Opt-in observe action WITH completer distills shards
        tool.setObserverCompleter(prompt -> "- [2025-03-14 | S1] Deployment window 02:00 UTC eu-central-1");
        ToolResult runRes = tool.execute(obsArgs, ctx);
        assertFalse(runRes.isError(), runRes.getOutput());
        assertTrue(runRes.getOutput().contains("Observed 1 session shards"));

        // 5. ChatMemory enriches temporal queries with [Chronological memory]
        ChatMemory chatMemory = new ChatMemory(null, "sess-live-2", true, workDir);
        chatMemory.setTranscriptSearchEnabled(false);
        String ctxBlock = chatMemory.buildMemoryContext("What happened on 2025-03-14?");
        assertNotNull(ctxBlock);
        assertTrue(ctxBlock.contains("[Chronological memory]"), ctxBlock);
        assertTrue(ctxBlock.contains("eu-central-1"), ctxBlock);
    }
}
