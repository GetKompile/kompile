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

import ai.kompile.app.services.diffindex.ConversationTitleResolver;
import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.app.web.controllers.CodeReviewController;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.main.chat.drafts.DraftStore;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftAuthor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConversationUuidAndTitleSearchTest {

    @TempDir
    Path tempDir;

    @Test
    void codeReviewsDraftsAndConversationsSearchByUuidAndTitleAndShowTitle() throws Exception {
        String uuidAlpha = "aa11bb22-cc33-44dd-88ee-001122334455";
        String uuidOlder = "ff99ee88-7766-4555-9444-aabbccddeeff";

        Path projectDir = tempDir.resolve("repo");
        Files.createDirectories(projectDir.resolve("src"));
        Files.writeString(projectDir.resolve("src/App.java"), "class App {}\n");

        ChatSourceAdapter adapter = new ChatSourceAdapter() {
            @Override public String id() { return "kompile"; }
            @Override public String displayName() { return "Kompile"; }
            @Override public SourceInfo discover() { return new SourceInfo("kompile", "Kompile", "/tmp", 1, true, null); }
            @Override public List<ChatSessionSummary> list() {
                return List.of(new ChatSessionSummary(uuidAlpha, "kompile", "Refactor Authentication Flow", "claude", 8, 2000L));
            }
            @Override public List<ChatTurn> readTurns(String sessionId) { return List.of(); }
            @Override public String resolveTitle(String sessionId) {
                if (uuidOlder.equals(sessionId)) return "Legacy Billing Migration";
                if (uuidAlpha.equals(sessionId)) return "Refactor Authentication Flow";
                return sessionId;
            }
        };

        DiffIndexService diffIndex = new DiffIndexService(tempDir.resolve("diff-index"));
        diffIndex.setTitleResolver(new ConversationTitleResolver(() -> ChatSourceRegistry.of(List.of(adapter))));
        diffIndex.init();
        diffIndex.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("d1").agent("claude").source("kompile").sessionId(uuidAlpha)
                        .projectDirectory(projectDir.toString())
                        .filePath(projectDir.resolve("src/App.java").toString())
                        .toolName("edit").diffType("edit").oldString("a").newString("b")
                        .timestamp("2026-12-08T10:00:00Z").linesAdded(2).linesRemoved(1)
                        .build(),
                DiffIndexEntry.builder()
                        .id("d2").agent("codex").source("kompile").sessionId(uuidOlder)
                        .projectDirectory(projectDir.toString())
                        .filePath(projectDir.resolve("src/App.java").toString())
                        .toolName("edit").diffType("edit").oldString("b").newString("c")
                        .timestamp("2026-12-08T11:00:00Z").linesAdded(4).linesRemoved(0)
                        .build()
        ));

        try (DraftStore store = DraftStore.open(projectDir)) {
            DraftAuthor author = new DraftAuthor(uuidAlpha, "claude", "claude-sonnet-4", "explicit");
            store.create("Auth token draft", author,
                    Map.of("src/App.java", "class App { int a; }\n"),
                    store.projectWorkspace());
        }

        CodeReviewStore reviewStore = new CodeReviewStore(tempDir.resolve("reviews"));
        reviewStore.submitDecision(projectDir.toString(), "session", uuidAlpha, "APPROVED", "Looks solid", "alice");

        DraftsWebService draftsService = new DraftsWebService(diffIndex, reviewStore);
        ConversationDiffsService convService = new ConversationDiffsService(
                diffIndex, draftsService, reviewStore, () -> ChatSourceRegistry.of(List.of(adapter)));

        // Search conversations by title
        var byTitle = convService.listConversations(null, null, null, null, null, null,
                "authentication flow", null, null, null, 50);
        assertEquals(1, byTitle.size());
        assertEquals(uuidAlpha, byTitle.get(0).sessionId());
        assertEquals("Refactor Authentication Flow", byTitle.get(0).title());

        // Search older conversation (not in adapter.list()) by UUID prefix -> still resolves real title!
        var byUuidPrefix = convService.listConversations(null, null, null, null, null, null,
                null, "ff99ee88", null, null, 50);
        assertEquals(1, byUuidPrefix.size());
        assertEquals(uuidOlder, byUuidPrefix.get(0).sessionId());
        assertEquals("Legacy Billing Migration", byUuidPrefix.get(0).title());

        // Direct detail lookup by unique UUID prefix resolves full UUID & real title
        var detail = convService.getConversation("ff99ee88");
        assertNotNull(detail);
        assertEquals(uuidOlder, detail.summary().sessionId());
        assertEquals("Legacy Billing Migration", detail.summary().title());

        // Drafts include conversationTitle and match by conversation title OR partial UUID
        var draftsByTitle = draftsService.listDrafts(projectDir.toString(), null, "Authentication",
                null, null, null, null, null);
        assertEquals(1, draftsByTitle.size());
        assertEquals("Refactor Authentication Flow", draftsByTitle.get(0).conversationTitle());

        var draftsByPartialUuid = draftsService.listDrafts(projectDir.toString(), null, "aa11bb22",
                null, null, null, null, null);
        assertEquals(1, draftsByPartialUuid.size());

        // CodeReviewController filters session reviews by UUID prefix or conversation title
        CodeReviewController reviewController = new CodeReviewController(reviewStore, diffIndex);
        String project = projectDir.toString();
        assertEquals(1, reviews(reviewController.list("session", null, project, null, "Authentication")).size());
        assertEquals(1, reviews(reviewController.list("session", null, project, "aa11bb22", null)).size());
        assertEquals(0, reviews(reviewController.list("session", null, project, null, "nonexistent")).size());
        assertEquals(400, reviewController.list("session", null, null, null, null).getStatusCode().value(),
                "listing without a project is refused, never answered from ~/.kompile");

        // The conversation listing finds the session's review in the project it touched.
        var approved = convService.listConversations(null, null, null, null, "APPROVED", null,
                null, null, null, null, 50);
        assertEquals(List.of(uuidAlpha), approved.stream().map(c -> c.sessionId()).toList());
    }

    @SuppressWarnings("unchecked")
    private static List<CodeReviewStore.CodeReview> reviews(ResponseEntity<?> response) {
        assertEquals(200, response.getStatusCode().value(), String.valueOf(response.getBody()));
        return (List<CodeReviewStore.CodeReview>) response.getBody();
    }
}
