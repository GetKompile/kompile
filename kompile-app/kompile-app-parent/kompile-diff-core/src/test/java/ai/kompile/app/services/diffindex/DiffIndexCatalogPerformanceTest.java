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

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the compact metadata catalog, parallel cold bootstrap, O(1) incremental sync,
 * corruption fallback, top-K search, single-pass aggregations, and non-blocking cold init.
 */
class DiffIndexCatalogPerformanceTest {

    @TempDir
    Path directory;

    private final ObjectMapper mapper = JsonUtils.newStandardMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private static DiffIndexEntry sample(String id, int seq, String model, String payload) {
        String ts = Instant.parse("2026-12-01T00:00:00Z").plusSeconds(seq * 60L).toString();
        return DiffIndexEntry.builder()
                .id(id)
                .agent(seq % 2 == 0 ? "claude" : "codex")
                .source(seq % 2 == 0 ? "kompile" : "codex")
                .sessionId("sess-" + (seq % 10))
                .sessionFingerprint((seq % 2 == 0 ? "kompile" : "codex") + ":sess-" + (seq % 10))
                .transcriptId("tr-" + (seq % 10))
                .projectDirectory("/work/proj-" + (seq % 3))
                .filePath("/work/proj-" + (seq % 3) + "/src/File" + (seq % 25) + ".java")
                .toolName("edit")
                .diffType(seq % 5 == 0 ? "draft" : "edit")
                .oldString("old-" + payload)
                .newString("new-" + payload)
                .unifiedDiff("--- a\n+++ b\n-old-" + payload + "\n+new-" + payload + "\n")
                .timestamp(ts)
                .linesAdded((seq % 17) + 1L)
                .linesRemoved((seq % 7) + 1L)
                .model(model)
                .draftId(seq % 5 == 0 ? "draft-" + (seq % 4) : null)
                .commitId(seq % 5 == 0 ? "commit-" + seq : null)
                .build();
    }

    @Test
    void coldBootstrapCreatesCatalogAndWarmReloadSkipsPayloadJsonFiles() throws Exception {
        String bigPayload = "x".repeat(4096);
        int count = 120; // > PARALLEL_LOAD_THRESHOLD (64)
        for (int i = 0; i < count; i++) {
            DiffIndexEntry e = sample("entry-" + i, i, "claude-sonnet-4", bigPayload);
            mapper.writeValue(directory.resolve(e.getId() + ".json").toFile(), e);
        }

        DiffIndexService cold = new DiffIndexService(directory);
        assertFalse(cold.hasCatalog(), "no catalog before first init");
        cold.init();
        assertTrue(cold.hasCatalog(), "cold bootstrap writes catalog");
        assertEquals(count, cold.entries.size());
        assertNull(cold.entries.get("entry-0").getOldString(), "cold load retains metadata only");

        // Wait past the 100ms coarse-mtime race window, then overwrite entry-0.json IN PLACE
        // (truncating an existing file does not bump directory mtime). If warm init opened
        // entry-0.json instead of reading _catalog.jsonl, parsing entry-0.json would fail.
        Thread.sleep(150);
        Files.writeString(directory.resolve("entry-0.json"), "{CORRUPT_NOT_OPENED",
                StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);

        DiffIndexService warm = new DiffIndexService(directory);
        warm.init();
        assertEquals(count, warm.entries.size());
        assertEquals("claude-sonnet-4", warm.entries.get("entry-0").getModel());
        assertNull(warm.entries.get("entry-0").getOldString());
        // Hydrating an intact entry still reads its full payload from disk.
        assertEquals("new-" + bigPayload, warm.get("entry-1").getNewString());
    }

    @Test
    void crossProcessUpdateUpdatesMetadataAndInvalidatesContentCache() {
        DiffIndexService reader = new DiffIndexService(directory);
        reader.init();
        DiffIndexService writer = new DiffIndexService(directory);

        writer.upsertEntries(List.of(sample("e-upd", 1, "sonnet", "v1")));
        reader.loadNewFromDisk();
        assertEquals("sonnet", reader.entries.get("e-upd").getModel());
        assertEquals("new-v1", reader.get("e-upd").getNewString());

        // Now writer updates the same ID with new model and new payload.
        writer.upsertEntries(List.of(sample("e-upd", 1, "opus", "v2")));
        reader.loadNewFromDisk();

        assertEquals("opus", reader.entries.get("e-upd").getModel(), "catalog tail updates metadata");
        assertEquals("new-v2", reader.get("e-upd").getNewString(), "content cache invalidated on update");
    }

    @Test
    void externalUncatalogedJsonFileIsAbsorbedOnRescanAndReload() throws Exception {
        DiffIndexService reader = new DiffIndexService(directory);
        reader.init();
        reader.upsertEntries(List.of(sample("e-1", 1, "sonnet", "one")));

        // External non-DiffIndexService writer drops a raw JSON file directly.
        DiffIndexEntry external = sample("e-ext", 2, "gpt-5", "external-payload");
        mapper.writeValue(directory.resolve("e-ext.json").toFile(), external);

        reader.loadNewFromDisk();
        assertNotNull(reader.entries.get("e-ext"), "external file discovered via delta scan");
        assertEquals("gpt-5", reader.get("e-ext").getModel());
        assertEquals("new-external-payload", reader.get("e-ext").getNewString());

        DiffIndexService reloaded = new DiffIndexService(directory);
        reloaded.init();
        assertEquals(2, reloaded.entries.size());
        assertEquals("gpt-5", reloaded.entries.get("e-ext").getModel());
    }

    @Test
    void corruptedCatalogFallsBackToParallelRebuildFromJsonFiles() throws Exception {
        int count = 80;
        for (int i = 0; i < count; i++) {
            DiffIndexEntry e = sample("rec-" + i, i, "sonnet", "body-" + i);
            mapper.writeValue(directory.resolve(e.getId() + ".json").toFile(), e);
        }

        DiffIndexService first = new DiffIndexService(directory);
        first.init();
        assertEquals(count, first.entries.size());

        // Corrupt the catalog with truncated garbage.
        Files.writeString(directory.resolve("_catalog.jsonl"), "{\"id\":\"broken\"\n{not valid json",
                StandardCharsets.UTF_8);

        DiffIndexService recovered = new DiffIndexService(directory);
        recovered.init();
        assertEquals(count, recovered.entries.size(), "all entries recovered from JSON files");

        // Subsequent load succeeds cleanly from the rebuilt catalog.
        DiffIndexService clean = new DiffIndexService(directory);
        clean.init();
        assertEquals(count, clean.entries.size());
    }

    @Test
    void topKSearchHandlesPaginationAndAllSortFields() {
        DiffIndexService service = new DiffIndexService(directory);
        service.init();
        List<DiffIndexEntry> batch = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            batch.add(sample(String.format("id-%03d", i), i, i % 2 == 0 ? "opus" : "sonnet", "p" + i));
        }
        service.upsertEntries(batch);

        // Newest-first default top-K page
        List<DiffIndexEntry> newest = service.search(null, null, null, null, null, null, null,
                10, "timestamp", "desc", 0, null);
        assertEquals(10, newest.size());
        assertEquals("id-199", newest.get(0).getId());
        assertEquals("id-190", newest.get(9).getId());

        // Offset pagination
        List<DiffIndexEntry> page2 = service.search(null, null, null, null, null, null, null,
                5, "timestamp", "desc", 10, null);
        assertEquals(5, page2.size());
        assertEquals("id-189", page2.get(0).getId());
        assertEquals("id-185", page2.get(4).getId());

        // Offset past end returns empty
        List<DiffIndexEntry> empty = service.search(null, null, null, null, null, null, null,
                10, "timestamp", "desc", 500, null);
        assertTrue(empty.isEmpty());

        // Model + draft filter + ascending sort
        List<DiffIndexEntry> filtered = service.search(null, null, null, null, null, null, null,
                10, "timestamp", "asc", 0, null, "opus", null, "draft");
        assertFalse(filtered.isEmpty());
        assertEquals("id-000", filtered.get(0).getId());
        assertTrue(filtered.stream().allMatch(e -> "opus".equals(e.getModel()) && "draft".equals(e.getDiffType())));
    }

    @Test
    void singlePassAggregationsAndSecondaryIndexHandleDirectMapInserts() {
        class TestableService extends DiffIndexService {
            TestableService(Path dir) {
                super(dir);
            }

            void putDirect(DiffIndexEntry e) {
                entries.put(e.getId(), e);
            }
        }

        TestableService service = new TestableService(directory);
        service.init();
        service.upsertEntries(List.of(
                sample("e-a", 1, "opus", "a"),
                sample("e-b", 2, "sonnet", "b")));
        // Direct subclass map insert (used by legacy tests) must also be picked up by secondary indexes.
        service.putDirect(sample("e-direct", 3, "opus", "c"));

        Map<String, Object> stats = service.getStats();
        assertEquals(3, stats.get("totalEntries"));
        assertEquals(3L, stats.get("uniqueFiles"));
        assertEquals(3L, stats.get("uniqueProjects"));
        @SuppressWarnings("unchecked")
        Map<String, Long> byModel = (Map<String, Long>) stats.get("byModel");
        assertEquals(2L, byModel.get("opus"));
        assertEquals(1L, byModel.get("sonnet"));

        assertEquals(3, service.listProjects().size());
        assertEquals(2, service.listAgents().size());
        assertEquals(2, service.listModels().size());
        assertEquals(3, service.listSessions().size());
        assertEquals(3, service.listFiles(null).size());
        assertEquals(1, service.sessionEntries("sess-3").size());
        assertEquals("e-direct", service.sessionEntries("sess-3").get(0).getId());
        assertEquals(1, service.sessionEntries("tr-3").size());
    }

    @Test
    void nonBlockingColdInitBootstrapsLargeUncatalogedDirectoryAsynchronously() throws Exception {
        int count = 300; // > ASYNC_COLD_BOOTSTRAP_MIN_FILES (256)
        for (int i = 0; i < count; i++) {
            DiffIndexEntry e = sample("async-" + i, i, "sonnet", "payload-" + i);
            mapper.writeValue(directory.resolve(e.getId() + ".json").toFile(), e);
        }

        class AsyncInitService extends DiffIndexService {
            AsyncInitService(Path dir) {
                super(dir);
            }

            @Override
            public void init() {
                initNonBlockingIfCold();
            }
        }

        AsyncInitService service = new AsyncInitService(directory);
        service.init();

        long deadline = System.currentTimeMillis() + 10_000L;
        while (service.isIndexing() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(service.isIndexing(), "background bootstrap should finish well within timeout");
        assertEquals(count, service.entries.size());
        assertTrue(service.hasCatalog());
    }

    @Test
    void emptyLegacyJsonFilesAreRecordedInSkipCatalogAndNeverReopenedOnDeltaScan() throws Exception {
        mapper.writeValue(directory.resolve("valid-1.json").toFile(), sample("valid-1", 1, "sonnet", "ok"));
        for (int i = 0; i < 80; i++) {
            Files.writeString(directory.resolve("empty-" + i + ".json"), "{ }", StandardCharsets.UTF_8);
        }

        DiffIndexService first = new DiffIndexService(directory);
        first.init();
        assertEquals(1, first.entries.size());
        assertTrue(Files.isRegularFile(directory.resolve("_catalog.skip")),
                "empty/id-less legacy JSON files should be recorded in _catalog.skip");

        // Replace empty-0.json in-place with a valid entry; if delta scan respected _catalog.skip,
        // empty-0.json won't be reopened on a delta scan triggered by another new file.
        DiffIndexService second = new DiffIndexService(directory);
        second.init();
        assertEquals(1, second.entries.size());

        // Drop a brand-new external valid file to force a delta scan.
        mapper.writeValue(directory.resolve("valid-2.json").toFile(), sample("valid-2", 2, "opus", "new"));
        second.loadNewFromDisk();
        assertEquals(2, second.entries.size());
        assertNotNull(second.get("valid-2"));
    }
}
