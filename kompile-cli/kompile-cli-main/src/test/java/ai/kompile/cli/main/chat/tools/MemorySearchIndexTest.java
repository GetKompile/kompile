/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ranking order of the SQLite memory index: relevance first, then newest file first.
 * Every query path used to be either unordered (LIKE and by-type fallbacks followed
 * insertion order, so a {@code LIMIT} dropped the newest) or ordered by relevance alone.
 */
class MemorySearchIndexTest {

    @TempDir
    Path memDir;

    @Test
    void equallyRelevantMemoriesComeNewestFirst() throws Exception {
        // Three files match the query equally well; mtime is the only thing that
        // distinguishes them. The oldest was indexed first, so insertion order would
        // put it first and a top_k of 2 would drop the newest.
        write("oldest.md", "project", "Deployment notes about the release train.", minutesAgo(30));
        write("middle.md", "project", "Rollback notes about the release train.", minutesAgo(20));
        write("newest.md", "project", "Hotfix notes about the release train.", minutesAgo(1));

        List<String> files = files(search("release train", null, 2));
        assertEquals(List.of("newest.md", "middle.md"), files,
                "ties break newest first and the cut drops the oldest");
    }

    @Test
    void relevantBeatsRecentButRecentBeatsEquallyRelevant() throws Exception {
        // The older file mentions the term far more often, so BM25 must keep it first
        // despite being older; the other two tie and are ordered by recency.
        write("dense-old.md", "project",
                "Graph replay. Graph replay. Graph replay. Graph replay. Graph replay. "
                        + "Graph replay. Graph replay. Graph replay.", minutesAgo(60));
        write("sparse-new.md", "project", "Graph replay once.", minutesAgo(2));
        write("sparse-mid.md", "project", "Graph replay again.", minutesAgo(10));

        List<String> files = files(search("graph replay", null, 3));
        assertEquals("dense-old.md", files.get(0), "relevance outranks recency");
        assertEquals("sparse-new.md", files.get(1), "then recency decides");
    }

    @Test
    void likeFallbackIsNewestFirst() throws Exception {
        // FTS5 matches whole tokens only, so a mid-word fragment ("eploy" inside
        // "deployment") finds nothing there and falls back to LIKE, where every row
        // scores 0: the order must then come entirely from file modification time.
        // The shortest body is the oldest, so a relevance-like order would also fail.
        write("a-first.md", "project", "deployment notes", minutesAgo(40));
        write("b-second.md", "project", "more deployment notes", minutesAgo(3));
        write("c-third.md", "project", "even more deployment notes", minutesAgo(15));

        List<String> files = files(search("eploy", null, 2));
        assertEquals(List.of("b-second.md", "c-third.md"), files,
                "LIKE fallback is newest first, not insertion order");
    }

    @Test
    void typeOnlyListingIsNewestFirst() throws Exception {
        write("old-feedback.md", "feedback", "Older guidance.", minutesAgo(50));
        write("new-feedback.md", "feedback", "Newer guidance.", minutesAgo(5));

        List<String> files = files(search("", "feedback", 10));
        assertEquals(List.of("new-feedback.md", "old-feedback.md"), files);
    }

    @Test
    void resultsCarryLastModifiedForUpstreamTiebreaks() throws Exception {
        long stamp = minutesAgo(7);
        write("one.md", "project", "A unique zanzibar note.", stamp);

        Map<String, Object> result = search("zanzibar", null, 1).get(0);
        assertEquals(stamp, ((Number) result.get("last_modified")).longValue());
    }

    // ---------------------------------------------------------------- helpers

    private List<Map<String, Object>> search(String query, String type, int max) throws Exception {
        try (MemorySearchIndex index = new MemorySearchIndex(memDir)) {
            index.open();
            return index.search(query, type, max);
        }
    }

    private static List<String> files(List<Map<String, Object>> results) {
        return results.stream().map(r -> String.valueOf(r.get("file"))).toList();
    }

    private void write(String name, String type, String body, long modifiedMillis) throws IOException {
        Path file = memDir.resolve(name);
        Files.writeString(file, "---\nname: " + name + "\ntype: " + type + "\n---\n" + body + "\n",
                StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(modifiedMillis));
    }

    private static long minutesAgo(int minutes) {
        return System.currentTimeMillis() - minutes * 60_000L;
    }

    @Test
    void queryThatMatchesNothingReturnsEmpty() throws Exception {
        write("x.md", "project", "unrelated", minutesAgo(1));
        assertTrue(search("nonexistenttoken", null, 5).isEmpty());
    }

    @Test
    void naturalLanguageQuestionMatchesInflectedVerbsAndIgnoresStopwords() throws Exception {
        // Reproduces LoCoMo cat1 miss: "What did Caroline research?" must match "researching"
        // and not get swamped by stopwords ("what", "did") in unrelated sessions.
        write("noise.md", "project", "What did Caroline do today? Caroline talked about what she did.", minutesAgo(1));
        write("target.md", "project", "Caroline has been researching adoption agencies since June.", minutesAgo(10));

        List<String> files = files(search("What did Caroline research?", null, 2));
        assertEquals("target.md", files.get(0),
                "Inflected 'researching' must outrank stopword-heavy noise session");
    }

    @Test
    void searchTypesQueriesAllowedTypesInOnePassAndExcludesUntypedDocs() throws Exception {
        write("proj.md", "project", "Startup latency analysis for chat.", minutesAgo(10));
        write("fb.md", "feedback", "Startup latency rule for chat.", minutesAgo(5));
        Files.writeString(memDir.resolve("MEMORY.md"), "# Index\nStartup latency note.\n", StandardCharsets.UTF_8);

        List<Map<String, Object>> matches;
        try (MemorySearchIndex index = new MemorySearchIndex(memDir)) {
            index.open();
            matches = index.searchTypes("startup latency", List.of("user", "feedback", "project", "reference"), 10);
        }
        List<String> files = files(matches);
        assertTrue(files.contains("proj.md"), files.toString());
        assertTrue(files.contains("fb.md"), files.toString());
        assertTrue(!files.contains("MEMORY.md"), "untyped MEMORY.md must be excluded: " + files);
    }

    @Test
    void openWithoutSyncRecordsUsageCountersWithoutRescanning() throws Exception {
        write("tracked.md", "project", "Tracked recall entry.", minutesAgo(5));
        try (MemorySearchIndex index = new MemorySearchIndex(memDir)) {
            index.open();
        }
        try (MemorySearchIndex index = new MemorySearchIndex(memDir)) {
            index.openWithoutSync();
            index.recordRecalled(List.of("tracked.md"));
        }
        List<Map<String, Object>> after = search("tracked recall", "project", 5);
        assertEquals(1, after.size());
        assertEquals(1, ((Number) after.get(0).get("times_recalled")).intValue());
    }
}
