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

import ai.kompile.app.services.coding.CodeReviewStore.CodeReview;
import ai.kompile.app.services.coding.CodeReviewStore.CommentInput;
import ai.kompile.app.services.coding.CodeReviewStore.CommentUpdateInput;
import ai.kompile.app.services.coding.CodingFileContextService.FileContextResponse;
import ai.kompile.app.services.coding.CodingFileContextService.NoteMutationResponse;
import ai.kompile.app.services.coding.ConversationDiffsService.ConversationFileGroup;
import ai.kompile.app.services.coding.ConversationDiffsService.ConversationReviewDetail;
import ai.kompile.app.services.coding.ConversationDiffsService.ConversationReviewSummary;
import ai.kompile.app.services.coding.ConversationDiffsService.TranscriptTurnView;
import ai.kompile.app.services.coding.DraftsWebService.DraftCard;
import ai.kompile.app.services.coding.DraftsWebService.DraftDetail;
import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.main.chat.drafts.DraftStore;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftAuthor;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftRevision;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CodingToolsServicesTest {

    @TempDir
    Path tempDir;

    @Test
    void codeReviewStorePersistsDecisionsViewedFilesAndThreadedComments() throws Exception {
        Path legacyDir = tempDir.resolve("home/.kompile/code-reviews");
        String repo = Files.createDirectories(tempDir.resolve("repo")).toString();
        CodeReviewStore store = new CodeReviewStore(legacyDir);

        CodeReview initial = store.getOrEmpty(repo, "session", "sess-123");
        assertEquals(CodeReviewStore.STATUS_OPEN, initial.status);
        assertTrue(initial.comments.isEmpty());
        assertFalse(Files.exists(CodeReviewStore.projectStore(Path.of(repo))), "reading creates nothing");

        store.setFileViewed(repo, "session", "sess-123", "src/App.java", true);
        CommentInput comment = new CommentInput();
        comment.filePath = "src/App.java";
        comment.side = "new";
        comment.lineNumber = 42;
        comment.author = "alice";
        comment.body = "Please add a null check here.";
        CodeReview afterComment = store.addComment(repo, "session", "sess-123", comment);
        assertEquals(1, afterComment.comments.size());
        assertEquals(1, afterComment.unresolvedCommentCount());
        String commentId = afterComment.comments.get(0).id;

        CommentUpdateInput reply = new CommentUpdateInput();
        reply.author = "bob";
        reply.replyBody = "Done in revision 2.";
        reply.resolved = true;
        store.updateComment(repo, "session", "sess-123", commentId, reply);

        CodeReview approved = store.submitDecision(repo, "session", "sess-123", "APPROVED", "LGTM!", "alice");
        assertEquals(CodeReviewStore.STATUS_APPROVED, approved.status);
        assertEquals("LGTM!", approved.summary);
        assertEquals(repo, approved.projectDirectory);
        assertEquals(0, approved.unresolvedCommentCount());
        assertEquals(1, approved.comments.get(0).replies.size());
        assertTrue(approved.viewedFiles.get("src/App.java"));

        try (var files = Files.list(CodeReviewStore.projectStore(Path.of(repo)))) {
            assertEquals(1, files.filter(p -> p.toString().endsWith(".json")).count(),
                    "the review is stored under <project>/.kompile/code-reviews");
        }
        assertFalse(Files.exists(legacyDir), "nothing is written to the home store");

        // Re-open fresh instance from disk to confirm durability
        CodeReviewStore reloaded = new CodeReviewStore(legacyDir);
        CodeReview persisted = reloaded.getOrEmpty(repo, "session", "sess-123");
        assertEquals(CodeReviewStore.STATUS_APPROVED, persisted.status);
        assertEquals(1, persisted.comments.size());
        assertTrue(persisted.comments.get(0).resolved);
        assertEquals(1, reloaded.list(repo, null, "approved").size());

        String otherRepo = Files.createDirectories(tempDir.resolve("other-repo")).toString();
        assertEquals(CodeReviewStore.STATUS_OPEN, reloaded.getOrEmpty(otherRepo, "session", "sess-123").status,
                "another project does not see this project's review");
    }

    @Test
    void codeReviewStoreRequiresAnExistingAbsoluteProjectDirectory() {
        CodeReviewStore store = new CodeReviewStore(tempDir.resolve("legacy"));
        CommentInput comment = new CommentInput();
        comment.body = "hi";
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> store.addComment(null, "session", "s", comment));
        assertTrue(missing.getMessage().contains("projectDirectory is required"), missing.getMessage());
        assertThrows(IllegalArgumentException.class, () -> store.getOrEmpty("relative/repo", "session", "s"));
        assertThrows(IllegalArgumentException.class,
                () -> store.getOrEmpty(tempDir.resolve("does-not-exist").toString(), "session", "s"));
        assertThrows(IllegalArgumentException.class, () -> store.list(" ", null, null));
    }

    @Test
    void legacyHomeReviewsMoveIntoTheirProjectsAndNeverOverwrite() throws Exception {
        Path legacyDir = Files.createDirectories(tempDir.resolve("home/.kompile/code-reviews"));
        Path repoA = Files.createDirectories(tempDir.resolve("repo-a"));
        Path repoB = Files.createDirectories(tempDir.resolve("repo-b"));

        // Legacy files use the same <type>-<hash>.json names as a project store: build them in a scratch
        // project, then copy them into the legacy directory with the project each one should record.
        Path scratch = Files.createDirectories(tempDir.resolve("scratch"));
        CodeReviewStore writer = new CodeReviewStore(tempDir.resolve("unused"));
        writer.submitDecision(scratch.toString(), "session", "assigned", "APPROVED", "for A", "alice");
        writer.submitDecision(scratch.toString(), "draft", "unassigned", "COMMENTED", "no project", "bob");
        writer.submitDecision(scratch.toString(), "session", "conflict", "APPROVED", "legacy copy", "carol");
        writer.submitDecision(scratch.toString(), "session", "gone", "APPROVED", "missing project", "dan");
        ObjectMapper json = new ObjectMapper();
        try (var files = Files.list(CodeReviewStore.projectStore(scratch))) {
            for (Path file : files.toList()) {
                ObjectNode review = (ObjectNode) json.readTree(file.toFile());
                switch (review.path("targetId").asText()) {
                    case "assigned", "conflict" -> review.put("projectDirectory", repoA.toString());
                    case "unassigned" -> review.remove("projectDirectory");
                    case "gone" -> review.put("projectDirectory", tempDir.resolve("deleted-repo").toString());
                    default -> fail("unexpected review " + review);
                }
                json.writeValue(legacyDir.resolve(file.getFileName()).toFile(), review);
            }
        }
        // repo-a already holds its own review of "conflict": the legacy copy must not replace it.
        writer.submitDecision(repoA.toString(), "session", "conflict", "CHANGES_REQUESTED", "project copy", "erin");

        CodeReviewStore store = new CodeReviewStore(legacyDir);
        CodeReview assigned = store.getOrEmpty(repoA.toString(), "session", "assigned");
        assertEquals("for A", assigned.summary, "a legacy review naming its project moves there");
        assertEquals("project copy", store.getOrEmpty(repoA.toString(), "session", "conflict").summary);

        CodeReview adopted = store.getOrEmpty(repoB.toString(), "draft", "unassigned");
        assertEquals("no project", adopted.summary, "a legacy review without a project moves to the asking project");
        assertEquals(repoB.toString(), adopted.projectDirectory);
        assertEquals(CodeReviewStore.STATUS_OPEN, store.getOrEmpty(repoB.toString(), "session", "gone").status,
                "a review recorded for another project is not adopted");

        try (var left = Files.list(legacyDir)) {
            List<String> remaining = left.map(p -> p.getFileName().toString()).sorted().toList();
            assertEquals(2, remaining.size(), "only the conflicting and the missing-project reviews stay: " + remaining);
        }
        assertEquals(2, store.list(repoA.toString(), "session", null).size());
    }

    @Test
    void draftsAndConversationsAggregateDiffIndexAndDraftsBySession() throws Exception {
        Path projectDir = tempDir.resolve("my-project");
        Files.createDirectories(projectDir.resolve("src"));
        Files.writeString(projectDir.resolve("src/Main.java"), "class Main {\n  int x = 1;\n}\n");

        Path diffIndexDir = tempDir.resolve("diff-index");
        DiffIndexService diffIndex = new DiffIndexService(diffIndexDir);
        diffIndex.init();

        DiffIndexEntry e1 = DiffIndexEntry.builder()
                .id("entry-1")
                .agent("claude")
                .source("kompile")
                .sessionId("conv-alpha")
                .projectDirectory(projectDir.toString())
                .filePath(projectDir.resolve("src/Main.java").toString())
                .toolName("edit")
                .diffType("edit")
                .oldString("int x = 1;")
                .newString("int x = 2;")
                .unifiedDiff("--- a/src/Main.java\n+++ b/src/Main.java\n@@ -1,3 +1,3 @@\n class Main {\n-  int x = 1;\n+  int x = 2;\n }\n")
                .timestamp("2026-12-08T10:00:00Z")
                .linesAdded(1)
                .linesRemoved(1)
                .model("claude-sonnet-4")
                .build();
        DiffIndexEntry e2 = DiffIndexEntry.builder()
                .id("entry-2")
                .agent("codex")
                .source("codex")
                .sessionId("conv-beta")
                .projectDirectory(projectDir.toString())
                .filePath(projectDir.resolve("src/Helper.java").toString())
                .toolName("write")
                .diffType("write")
                .newString("class Helper {}\n")
                .unifiedDiff("--- /dev/null\n+++ b/src/Helper.java\n@@ -0,0 +1 @@\n+class Helper {}\n")
                .timestamp("2026-12-08T11:00:00Z")
                .linesAdded(10)
                .linesRemoved(0)
                .model("gpt-5")
                .build();
        diffIndex.upsertEntries(List.of(e1, e2));

        String draftId;
        try (DraftStore draftStore = DraftStore.open(projectDir)) {
            DraftAuthor author = new DraftAuthor("conv-alpha", "claude", "claude-sonnet-4", "explicit");
            DraftRevision rev = draftStore.create(
                    "Refactor Main constant",
                    author,
                    Map.of("src/Main.java", "class Main {\n  int x = 42;\n}\n"),
                    draftStore.projectWorkspace());
            draftId = rev.draftId();
        }

        CodeReviewStore reviewStore = new CodeReviewStore(tempDir.resolve("reviews"));
        DraftsWebService draftsService = new DraftsWebService(diffIndex, reviewStore);
        ConversationDiffsService convService = new ConversationDiffsService(
                diffIndex, draftsService, reviewStore,
                () -> ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(List.of()));

        List<DraftCard> drafts = draftsService.listDrafts(projectDir.toString(), "open", "conv-alpha", null, null, null, null, null);
        assertEquals(1, drafts.size());
        assertEquals(draftId, drafts.get(0).draftId());
        assertEquals("conv-alpha", drafts.get(0).sessionId());

        DraftDetail draftDetail = draftsService.getDraft(draftId, projectDir.toString(), null);
        assertNotNull(draftDetail);
        assertEquals(1, draftDetail.files().size());
        assertTrue(draftDetail.files().get(0).unifiedDiff().contains("+  int x = 42;"));

        DraftDetail compactDraft = draftsService.getDraft(draftId, projectDir.toString(), null, false);
        assertNotNull(compactDraft);
        assertEquals(1, compactDraft.files().size());
        assertTrue(compactDraft.files().get(0).unifiedDiff().contains("+  int x = 42;"));
        assertNull(compactDraft.files().get(0).baseContent(), "includeFullFiles=false omits baseContent when unifiedDiff exists");
        assertNull(compactDraft.files().get(0).workContent(), "includeFullFiles=false omits workContent when unifiedDiff exists");

        // Apply draft and confirm file on disk updates
        Map<String, Object> applied = draftsService.applyDraft(draftId, projectDir.toString(), null, "tester", "conv-alpha");
        assertEquals("applied", applied.get("status"));
        assertTrue(Files.readString(projectDir.resolve("src/Main.java")).contains("int x = 42;"));

        // Revert apply and confirm original content restored
        String applyId = applied.get("applyId").toString();
        Map<String, Object> reverted = draftsService.revertApply(draftId, applyId, projectDir.toString(), "undo", "tester", "conv-alpha");
        assertEquals("reverted", reverted.get("status"));
        assertTrue(Files.readString(projectDir.resolve("src/Main.java")).contains("int x = 1;"));

        // Conversation aggregation + sorting
        List<ConversationReviewSummary> byChanges = convService.listConversations(
                projectDir.toString(), null, null, null, null, null, null, "total_changes", "desc", null);
        assertEquals(2, byChanges.size());
        assertEquals("conv-beta", byChanges.get(0).sessionId());
        assertEquals("conv-alpha", byChanges.get(1).sessionId());
        assertEquals(1, byChanges.get(1).draftCount());

        ConversationReviewDetail detail = convService.getConversation("conv-alpha");
        assertNotNull(detail);
        assertEquals("conv-alpha", detail.summary().sessionId());
        assertEquals(1, detail.files().size());
        assertEquals(1, detail.drafts().size());
    }

    @Test
    void conversationTurnFileCorrelationJuxtaposesTurnsByTimestampAndMention() throws Exception {
        Path projectDir = tempDir.resolve("jux-project");
        Files.createDirectories(projectDir.resolve("src"));
        Path authFile = projectDir.resolve("src/AuthFilter.java");
        Path uiFile = projectDir.resolve("src/DashboardView.ts");
        Files.writeString(authFile, "class AuthFilter {}\n");
        Files.writeString(uiFile, "export class DashboardView {}\n");

        DiffIndexService diffIndex = new DiffIndexService(tempDir.resolve("jux-diff-index"));
        diffIndex.init();
        diffIndex.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("e-auth")
                        .agent("claude")
                        .source("kompile")
                        .sessionId("sess-jux")
                        .projectDirectory(projectDir.toString())
                        .filePath(authFile.toString())
                        .toolName("edit")
                        .diffType("edit")
                        .unifiedDiff("@@ -1 +1 @@\n-class AuthFilter {}\n+class AuthFilter { boolean ok; }\n")
                        .timestamp("2026-12-08T10:01:05Z")
                        .linesAdded(1).linesRemoved(1)
                        .build(),
                DiffIndexEntry.builder()
                        .id("e-ui")
                        .agent("claude")
                        .source("kompile")
                        .sessionId("sess-jux")
                        .projectDirectory(projectDir.toString())
                        .filePath(uiFile.toString())
                        .toolName("edit")
                        .diffType("edit")
                        .unifiedDiff("@@ -1 +1 @@\n-export class DashboardView {}\n+export class DashboardView { title = 'hi'; }\n")
                        .timestamp("2026-12-08T10:05:10Z")
                        .linesAdded(1).linesRemoved(1)
                        .build()
        ));

        ChatSourceAdapter stubAdapter = new ChatSourceAdapter() {
            @Override public String id() { return "kompile"; }
            @Override public String displayName() { return "Kompile"; }
            @Override public ai.kompile.cli.common.chat.sources.SourceInfo discover() { return null; }
            @Override public List<ChatSessionSummary> list() { return List.of(); }
            @Override public List<ChatSessionSummary> list(int limit) { return List.of(); }
            @Override public List<ChatTurn> readTurns(String sessionId) {
                if (!"sess-jux".equals(sessionId)) return List.of();
                return List.of(
                        new ChatTurn("user", "Please tighten bearer token validation.", Instant.parse("2026-12-08T10:00:00Z")),
                        new ChatTurn("assistant", "Updated AuthFilter.java with the bearer check.", Instant.parse("2026-12-08T10:01:00Z")),
                        new ChatTurn("user", "Now update the dashboard header.", Instant.parse("2026-12-08T10:04:00Z")),
                        new ChatTurn("assistant", "Added title to DashboardView.ts.", Instant.parse("2026-12-08T10:05:00Z"))
                );
            }
        };

        CodeReviewStore reviewStore = new CodeReviewStore(tempDir.resolve("jux-reviews"));
        DraftsWebService draftsService = new DraftsWebService(diffIndex, reviewStore);
        ConversationDiffsService convService = new ConversationDiffsService(
                diffIndex, draftsService, reviewStore, () -> ChatSourceRegistry.of(List.of(stubAdapter)));

        ConversationReviewDetail detail = convService.getConversation("sess-jux");
        assertNotNull(detail);
        assertEquals(2, detail.files().size());
        assertEquals(4, detail.turns().size());

        ConversationFileGroup authGroup = detail.files().stream()
                .filter(f -> f.filePath().equals(authFile.toString())).findFirst().orElseThrow();
        ConversationFileGroup uiGroup = detail.files().stream()
                .filter(f -> f.filePath().equals(uiFile.toString())).findFirst().orElseThrow();

        // AuthFilter edit occurred after turn 1 -> includes prompting user turn 0 + assistant turn 1
        assertEquals(List.of(0, 1), authGroup.relatedTurnIndices());
        // DashboardView edit occurred after turn 3 -> includes prompting user turn 2 + assistant turn 3
        assertEquals(List.of(2, 3), uiGroup.relatedTurnIndices());

        TranscriptTurnView turn1 = detail.turns().get(1);
        assertTrue(turn1.touchedFiles().contains(authFile.toString()));
        assertTrue(turn1.relatedEntryIds().contains("e-auth"));
        TranscriptTurnView turn3 = detail.turns().get(3);
        assertTrue(turn3.touchedFiles().contains(uiFile.toString()));
        assertTrue(turn3.relatedEntryIds().contains("e-ui"));
    }

    @Test
    void fileContextServiceReadsAndMutatesNotesIncidentsAndRecentEdits() throws Exception {
        Path projectDir = tempDir.resolve("fc-project");
        Files.createDirectories(projectDir.resolve("src"));
        Files.createDirectories(projectDir.resolve(".kompile/incidents"));
        Path targetFile = projectDir.resolve("src/PaymentGateway.java");
        Files.writeString(targetFile, "class PaymentGateway {\n  void charge() {}\n}\n");

        Files.writeString(projectDir.resolve(".kompile/incidents/INC-pay01.json"), """
                {
                  "id": "INC-pay01",
                  "title": "PaymentGateway retry double-charge regression",
                  "status": "open",
                  "verification": "confirmed",
                  "severity": "high",
                  "invariant": "charge() must enforce idempotency key before posting",
                  "guardrail": { "guidance": "Always preserve idempotency header in PaymentGateway.java" }
                }
                """);

        DiffIndexService diffIndex = new DiffIndexService(tempDir.resolve("fc-diff-index"));
        diffIndex.init();
        diffIndex.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("e-pay-1")
                        .agent("claude")
                        .source("kompile")
                        .sessionId("sess-pay")
                        .projectDirectory(projectDir.toString())
                        .filePath(targetFile.toString())
                        .toolName("edit")
                        .diffType("edit")
                        .timestamp("2026-12-08T12:00:00Z")
                        .linesAdded(5).linesRemoved(2)
                        .build()
        ));

        CodingFileContextService service = new CodingFileContextService(diffIndex);

        FileContextResponse before = service.lookup("src/PaymentGateway.java", projectDir.toString(), "fc-test-proj");
        assertTrue(before.available());
        assertTrue(before.fileExists());
        assertEquals("src/PaymentGateway.java", before.filePath());
        assertEquals(1, before.incidents().size());
        assertEquals("INC-pay01", before.incidents().get(0).id());
        assertEquals(1, before.recentEdits().size());
        assertEquals("sess-pay", before.recentEdits().get(0).sessionId());
        assertTrue(before.rendered().contains("INC-pay01"));
        assertTrue(before.rendered().contains("--- File context (not file contents) ---"));

        // Add durable note and verify persistence in kompile-file-notes/v1 format
        NoteMutationResponse added = service.addNote(
                "src/PaymentGateway.java", projectDir.toString(), "fc-test-proj",
                "Keep idempotency check before HTTP call.", "reviewer", "sess-pay");
        assertNotNull(added.noteId());
        assertEquals(1, added.context().notes().size());
        assertEquals("Keep idempotency check before HTTP call.", added.context().notes().get(0).content());
        assertTrue(added.context().rendered().contains("Keep idempotency check before HTTP call."));

        // Delete note and confirm removal
        NoteMutationResponse deleted = service.deleteNote(
                "src/PaymentGateway.java", projectDir.toString(), "fc-test-proj", added.noteId());
        assertTrue(deleted.context().notes().isEmpty());
    }

    @Test
    void liveEventsServiceDetectsNewDiffsAndIdentifiesChangedSessionsAndFiles() {
        Path diffDir = tempDir.resolve("live-diff-index");
        DiffIndexService diffIndex = new DiffIndexService(diffDir);
        diffIndex.init();

        CodingToolsLiveEventsService live = new CodingToolsLiveEventsService(diffIndex);
        CodingToolsLiveEventsService.LiveDiffEvent initial = live.currentSnapshot(true);
        assertEquals("snapshot", initial.type());
        assertEquals(0, initial.totalEntries());
        assertNull(live.pollOnce(), "No event when nothing changed");

        // Another writer (or same service) persists a new diff entry
        diffIndex.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("live-e1")
                        .agent("claude")
                        .source("kompile")
                        .sessionId("sess-live-1")
                        .projectDirectory(tempDir.toString())
                        .filePath(tempDir.resolve("src/LiveView.ts").toString())
                        .toolName("edit")
                        .diffType("edit")
                        .timestamp("2026-12-09T05:45:00Z")
                        .linesAdded(8).linesRemoved(1)
                        .build()
        ));

        CodingToolsLiveEventsService.LiveDiffEvent update = live.pollOnce();
        assertNotNull(update);
        assertEquals("diff-update", update.type());
        assertTrue(update.revision() > initial.revision());
        assertEquals(1, update.totalEntries());
        assertEquals(1, update.deltaEntries());
        assertTrue(update.changedSessionIds().contains("sess-live-1"));
        assertTrue(update.changedFiles().contains(tempDir.resolve("src/LiveView.ts").toString()));

        // Subsequent poll with no further changes emits nothing
        assertNull(live.pollOnce());
        live.shutdown();
    }

    @Test
    void conversationDetailMetadataOnlyOmitsBodiesAndFileDiffHydratesSingleFile() throws Exception {
        Path projectDir = tempDir.resolve("lazy-project");
        Files.createDirectories(projectDir.resolve("src"));
        Path fileA = projectDir.resolve("src/Alpha.java");
        Path fileB = projectDir.resolve("src/Beta.java");

        DiffIndexService diffIndex = new DiffIndexService(tempDir.resolve("lazy-diff-index"));
        diffIndex.init();
        diffIndex.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("lazy-a")
                        .agent("claude")
                        .source("kompile")
                        .sessionId("sess-lazy")
                        .projectDirectory(projectDir.toString())
                        .filePath(fileA.toString())
                        .toolName("edit")
                        .diffType("edit")
                        .oldString("old alpha")
                        .newString("new alpha")
                        .unifiedDiff("@@ -1 +1 @@\n-old alpha\n+new alpha\n")
                        .timestamp("2026-12-09T01:00:00Z")
                        .linesAdded(1).linesRemoved(1)
                        .build(),
                DiffIndexEntry.builder()
                        .id("lazy-b")
                        .agent("claude")
                        .source("kompile")
                        .sessionId("sess-lazy")
                        .projectDirectory(projectDir.toString())
                        .filePath(fileB.toString())
                        .toolName("write")
                        .diffType("write")
                        .newString("class Beta {}")
                        .unifiedDiff("@@ -0,0 +1 @@\n+class Beta {}\n")
                        .timestamp("2026-12-09T01:05:00Z")
                        .linesAdded(1).linesRemoved(0)
                        .build()
        ));

        CodeReviewStore reviewStore = new CodeReviewStore(tempDir.resolve("lazy-reviews"));
        DraftsWebService draftsService = new DraftsWebService(diffIndex, reviewStore);
        ConversationDiffsService convService = new ConversationDiffsService(
                diffIndex, draftsService, reviewStore, () -> ChatSourceRegistry.of(List.of()));

        ConversationReviewDetail meta = convService.getConversation("sess-lazy", false);
        assertNotNull(meta);
        assertEquals(2, meta.files().size());
        for (ConversationFileGroup fg : meta.files()) {
            assertEquals("", fg.combinedUnifiedDiff(), "includeContent=false must omit combinedUnifiedDiff");
            for (DiffIndexEntry e : fg.entries()) {
                assertNull(e.getUnifiedDiff(), "includeContent=false must omit entry unifiedDiff");
                assertNull(e.getOldString(), "includeContent=false must omit entry oldString");
                assertNull(e.getNewString(), "includeContent=false must omit entry newString");
            }
        }
        ConversationFileGroup betaMeta = meta.files().stream()
                .filter(f -> f.filePath().equals(fileB.toString())).findFirst().orElseThrow();
        assertEquals("ADDED", betaMeta.changeType());

        ConversationDiffsService.ConversationFileDiff fileADiff =
                convService.getConversationFileDiff("sess-lazy", fileA.toString());
        assertNotNull(fileADiff);
        assertEquals(fileA.toString(), fileADiff.filePath());
        assertEquals(1, fileADiff.entries().size());
        assertTrue(fileADiff.combinedUnifiedDiff().contains("+new alpha"));
        assertNull(fileADiff.entries().get(0).getOldString(), "diffOnly hydration strips redundant oldString");
        assertNull(fileADiff.entries().get(0).getNewString(), "diffOnly hydration strips redundant newString");
        assertFalse(fileADiff.combinedTruncated());

        // Compact conversation mode omits duplicated top-level entries and session-constant fields
        ConversationReviewDetail compact = convService.getConversation("sess-lazy", false, true);
        assertNotNull(compact);
        assertTrue(compact.entries().isEmpty(), "compact mode must omit duplicated top-level entries");
        assertEquals(2, compact.files().size());
        for (ConversationFileGroup fg : compact.files()) {
            for (DiffIndexEntry e : fg.entries()) {
                assertNull(e.getConversationTitle(), "compact mode strips repeated conversationTitle");
                assertNull(e.getFilePath(), "compact mode strips parent-duplicated filePath");
            }
        }

        // Deduplicated file-diff mode keeps combinedUnifiedDiff while omitting duplicated per-entry unifiedDiff
        ConversationDiffsService.ConversationFileDiff dedupDiff =
                convService.getConversationFileDiff("sess-lazy", fileA.toString(), false);
        assertNotNull(dedupDiff);
        assertTrue(dedupDiff.combinedUnifiedDiff().contains("+new alpha"));
        assertEquals(1, dedupDiff.entries().size());
        assertNull(dedupDiff.entries().get(0).getUnifiedDiff(),
                "includeEntryDiffs=false must omit duplicated entry unifiedDiff");
    }
}
