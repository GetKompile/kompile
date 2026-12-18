/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.pipeline.serving.batch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BatchPipelineRunnerTest {

    @TempDir
    Path tempDir;

    @Test
    void loadsJsonlAndJsonArrayInputs() throws Exception {
        Path jsonl = tempDir.resolve("items.jsonl");
        Files.writeString(jsonl,
                "{\"customId\":\"a1\",\"input\":{\"prompt\":\"cat\"}}\n"
                        + "{\"custom_id\":\"a2\",\"prompt\":\"dog\"}\n"
                        + "{\"prompt\":\"bird\"}\n",
                StandardCharsets.UTF_8);

        List<BatchInputItem> fromJsonl = BatchJobStore.loadInputItems(jsonl);
        assertEquals(3, fromJsonl.size());
        assertEquals("a1", fromJsonl.get(0).customId());
        assertEquals("cat", fromJsonl.get(0).input().get("prompt"));
        assertEquals("a2", fromJsonl.get(1).customId());
        assertEquals("dog", fromJsonl.get(1).input().get("prompt"));
        assertEquals("item-000003", fromJsonl.get(2).customId());

        Path jsonArr = tempDir.resolve("items.json");
        Files.writeString(jsonArr,
                "[{\"id\":\"x1\",\"input\":{\"text\":\"one\"}},{\"id\":\"x2\",\"text\":\"two\"}]",
                StandardCharsets.UTF_8);
        List<BatchInputItem> fromArr = BatchJobStore.loadInputItems(jsonArr);
        assertEquals(2, fromArr.size());
        assertEquals("x1", fromArr.get(0).customId());
        assertEquals("two", fromArr.get(1).input().get("text"));
    }

    @Test
    void runsCheckpointedBatchWithRetriesAndResume() throws Exception {
        BatchJobStore store = new BatchJobStore(tempDir.resolve("batches"));
        BatchPipelineRunner runner = new BatchPipelineRunner(store);

        List<BatchInputItem> items = List.of(
                new BatchInputItem("req-1", Map.of("prompt", "sunset")),
                new BatchInputItem("req-2", Map.of("prompt", "flaky")),
                new BatchInputItem("req-3", Map.of("prompt", "fail-first-run")));

        AtomicInteger flakyAttempts = new AtomicInteger();
        List<String> executedIds = new ArrayList<>();

        BatchPipelineRunner.Options opts1 = new BatchPipelineRunner.Options(
                "batch-media-1", "image-gen-v1", 1L, "/tmp/in.jsonl", 2, true, 1, false);
        BatchJobManifest first = runner.run(items, opts1, item -> {
            executedIds.add(item.customId());
            if ("req-2".equals(item.customId()) && flakyAttempts.incrementAndGet() == 1) {
                throw new IllegalStateException("transient error");
            }
            if ("req-3".equals(item.customId())) {
                throw new IllegalStateException("permanent error on run 1");
            }
            return Map.of("artifact", item.customId() + ".png");
        }, new AtomicBoolean(false), null);

        assertEquals(BatchJobManifest.Status.PARTIAL_FAILURE, first.getStatus());
        assertEquals(3, first.getTotalItems());
        assertEquals(2, first.getCompletedItems());
        assertEquals(1, first.getFailedItems());
        assertEquals(2, store.readResults("batch-media-1").size());
        assertEquals(1, store.readErrors("batch-media-1").size());

        // Resume: req-1 and req-2 must be skipped; only req-3 executes
        List<String> resumedIds = new ArrayList<>();
        BatchPipelineRunner.Options opts2 = new BatchPipelineRunner.Options(
                "batch-media-1", "image-gen-v1", 1L, "/tmp/in.jsonl", 2, true, 0, true);
        BatchJobManifest resumed = runner.run(items, opts2, item -> {
            resumedIds.add(item.customId());
            return Map.of("artifact", item.customId() + ".png");
        }, new AtomicBoolean(false), null);

        assertEquals(List.of("req-3"), resumedIds);
        assertEquals(BatchJobManifest.Status.COMPLETED, resumed.getStatus());
        assertEquals(3, resumed.getCompletedItems());
        assertEquals(2, resumed.getSkippedItems());
        assertEquals(0, resumed.getFailedItems());
        assertEquals(3, store.readResults("batch-media-1").size());
    }

    @Test
    void respectsFailFastAndCancellation() throws Exception {
        BatchJobStore store = new BatchJobStore(tempDir.resolve("batches-ff"));
        BatchPipelineRunner runner = new BatchPipelineRunner(store);

        List<BatchInputItem> items = List.of(
                new BatchInputItem("i1", Map.of("text", "ok")),
                new BatchInputItem("i2", Map.of("text", "boom")),
                new BatchInputItem("i3", Map.of("text", "never")));

        AtomicInteger count = new AtomicInteger();
        BatchPipelineRunner.Options ffOpts = new BatchPipelineRunner.Options(
                "batch-ff", "p1", 1L, null, 4, false, 0, false);
        BatchJobManifest ff = runner.run(items, ffOpts, item -> {
            count.incrementAndGet();
            if ("i2".equals(item.customId())) {
                throw new RuntimeException("boom");
            }
            return Map.of("ok", true);
        }, new AtomicBoolean(false), null);

        assertEquals(2, count.get());
        assertEquals(BatchJobManifest.Status.PARTIAL_FAILURE, ff.getStatus());
        assertEquals(1, ff.getCompletedItems());
        assertEquals(1, ff.getFailedItems());

        AtomicBoolean cancel = new AtomicBoolean(false);
        BatchPipelineRunner.Options cancelOpts = new BatchPipelineRunner.Options(
                "batch-cancel", "p1", 1L, null, 1, true, 0, false);
        BatchJobManifest cancelled = runner.run(items, cancelOpts, item -> {
            cancel.set(true);
            return Map.of("ok", true);
        }, cancel, null);

        assertEquals(BatchJobManifest.Status.CANCELLED, cancelled.getStatus());
        assertEquals(1, cancelled.getCompletedItems());
    }
}
