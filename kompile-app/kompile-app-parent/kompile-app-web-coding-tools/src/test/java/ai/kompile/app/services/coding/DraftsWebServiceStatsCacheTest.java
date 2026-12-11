/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.coding;

import ai.kompile.app.services.coding.DraftsWebService.DraftCard;
import ai.kompile.app.services.coding.DraftsWebService.DraftDetail;
import ai.kompile.cli.main.chat.drafts.DraftStore;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftAuthor;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftRevision;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Draft line stats are persisted per head commit, so a restart lists a big draft store without
 * re-reading every draft's content, and apply counts come from apply metadata alone.
 */
class DraftsWebServiceStatsCacheTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DraftAuthor AUTHOR = new DraftAuthor("conv-1", "claude", "opus", "explicit");

    @TempDir
    Path tempDir;

    private Path project;
    private CodeReviewStore reviews;

    @BeforeEach
    void setUp() throws Exception {
        project = Files.createDirectories(tempDir.resolve("project"));
        Files.writeString(project.resolve("Main.java"), "class Main {\n  int x = 1;\n}\n");
        reviews = new CodeReviewStore(tempDir.resolve("legacy-reviews"));
    }

    @Test
    void lineStatsArePersistedReusedAfterARestartAndRecomputedWhenUnreadable() throws Exception {
        DraftRevision rev = createDraft();
        Path cache = DraftsWebService.diffStatCacheFile(project);

        DraftCard first = onlyCard(new DraftsWebService(null, reviews));
        assertEquals(1, first.linesAdded());
        assertEquals(1, first.linesRemoved());
        assertEquals(0, first.appliesCount());
        assertTrue(Files.isRegularFile(cache), "stats persisted under .kompile/cache/drafts: " + cache);
        JsonNode persisted = MAPPER.readTree(cache.toFile());
        assertEquals(1, persisted.path("version").asInt());
        assertEquals(List.of(1L, 1L), stat(persisted, rev.commitId()));

        // A new service is a restart: the persisted value is used instead of re-reading the draft.
        ObjectNode planted = MAPPER.createObjectNode().put("version", 1);
        planted.putObject("stats").putArray(rev.commitId()).add(7).add(3);
        MAPPER.writeValue(cache.toFile(), planted);
        DraftCard restarted = onlyCard(new DraftsWebService(null, reviews));
        assertEquals(7, restarted.linesAdded());
        assertEquals(3, restarted.linesRemoved());

        // A corrupt file is ignored, the stats are recomputed and the file is rewritten.
        Files.writeString(cache, "{not json");
        DraftCard recovered = onlyCard(new DraftsWebService(null, reviews));
        assertEquals(1, recovered.linesAdded());
        assertEquals(1, recovered.linesRemoved());
        assertEquals(List.of(1L, 1L), stat(MAPPER.readTree(cache.toFile()), rev.commitId()));

        // Another format version is ignored too.
        ObjectNode future = MAPPER.createObjectNode().put("version", 99);
        future.putObject("stats").putArray(rev.commitId()).add(50).add(50);
        MAPPER.writeValue(cache.toFile(), future);
        assertEquals(1, onlyCard(new DraftsWebService(null, reviews)).linesAdded());
    }

    @Test
    void theStatsFileKeepsOnlyCurrentHeads() throws Exception {
        DraftRevision rev = createDraft();
        onlyCard(new DraftsWebService(null, reviews));

        DraftRevision revised;
        try (DraftStore store = DraftStore.open(project)) {
            revised = store.revise(rev.draftId(), rev.commitId(), "more", AUTHOR,
                    Map.of("Main.java", "class Main {\n  int x = 42;\n  int y = 2;\n}\n"), List.of(),
                    store.projectWorkspace());
        }
        DraftCard card = onlyCard(new DraftsWebService(null, reviews));
        assertEquals(2, card.linesAdded());
        assertEquals(1, card.linesRemoved());

        JsonNode file = MAPPER.readTree(DraftsWebService.diffStatCacheFile(project).toFile());
        assertEquals(List.of(2L, 1L), stat(file, revised.commitId()));
        assertFalse(file.path("stats").has(rev.commitId()), "the superseded head is pruned");
        assertEquals(1, file.path("stats").size());
    }

    @Test
    void applyCountsAndDetailPathsComeFromApplyMetadata() throws Exception {
        DraftRevision rev = createDraft();
        try (DraftStore store = DraftStore.open(project)) {
            store.apply(rev.draftId(), null, AUTHOR, store.projectWorkspace());
        }
        DraftsWebService service = new DraftsWebService(null, reviews);

        DraftCard card = onlyCard(service);
        assertEquals(1, card.appliesCount());
        assertEquals(DraftStore.STATUS_APPLIED, card.status());

        DraftDetail detail = service.getDraft(rev.draftId(), project.toString(), null);
        assertEquals(1, detail.applies().size());
        assertEquals(List.of("Main.java"), detail.applies().get(0).paths());
        assertFalse(detail.applies().get(0).reverted());
        assertEquals(rev.commitId(), detail.applies().get(0).draftCommit());
    }

    private DraftRevision createDraft() throws Exception {
        try (DraftStore store = DraftStore.open(project)) {
            return store.create("Bump x", AUTHOR, Map.of("Main.java", "class Main {\n  int x = 42;\n}\n"),
                    store.projectWorkspace());
        }
    }

    private DraftCard onlyCard(DraftsWebService service) {
        List<DraftCard> cards = service.listDrafts(project.toString(), null, null, null, null, null, null, null);
        assertEquals(1, cards.size(), "cards: " + cards);
        return cards.get(0);
    }

    private static List<Long> stat(JsonNode file, String commit) {
        JsonNode v = file.path("stats").path(commit);
        return List.of(v.path(0).asLong(-1), v.path(1).asLong(-1));
    }
}
