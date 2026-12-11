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
import ai.kompile.app.services.coding.CodeReviewStore.ReviewComment;
import ai.kompile.app.services.coding.GitHubPullRequestService.CliOutcome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitHubPullRequestServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PR = "acme:widgets:7";

    @TempDir
    Path tempDir;

    private String repo;
    private CodeReviewStore store;
    private FakeGitHubCli cli;
    private GitHubPullRequestService service;

    @BeforeEach
    void setUp() throws IOException {
        repo = Files.createDirectories(tempDir.resolve("repo")).toString();
        store = new CodeReviewStore(tempDir.resolve("home/.kompile/code-reviews"));
        cli = new FakeGitHubCli();
        service = new GitHubPullRequestService(store, cli);
    }

    @Test
    void importStoresTheSnapshotTheLinkAndThreadedGitHubComments() throws Exception {
        ObjectNode result = service.importPullRequest(repo, "https://github.com/acme/widgets/pull/7", "work");

        assertEquals(List.of("github", "pr", "fetch", "https://github.com/acme/widgets/pull/7", "--credential", "work"),
                cli.calls.get(0));
        assertNull(cli.stdins.get(0), "fetch sends nothing on stdin");
        assertEquals(PR, result.path("targetId").asText());
        assertEquals("Add widget", result.path("pullRequest").path("title").asText());

        CodeReview review = store.getOrEmpty(repo, CodeReviewStore.TYPE_GITHUB_PR, PR);
        assertEquals("acme/widgets", review.github.repo);
        assertEquals(7, review.github.number);
        assertEquals("bbb222", review.github.headSha);
        assertEquals("work", review.github.credential, "the credential NAME is kept for publishing, never a token");
        assertEquals("GITHUB_IMPORT", review.events.get(review.events.size() - 1).type);

        assertEquals(2, review.comments.size(), "the reply joins its thread instead of becoming a comment");
        ReviewComment thread = comment(review, "gh-101");
        assertEquals(CodeReviewStore.ORIGIN_GITHUB, thread.origin);
        assertEquals(101L, thread.remoteId);
        assertEquals("https://github.com/acme/widgets/pull/7#discussion_r101", thread.remoteUrl);
        assertEquals("new", thread.side);
        assertEquals(2, thread.lineNumber);
        assertEquals("dave", thread.author);
        assertEquals(1, thread.replies.size());
        assertEquals("gh-102", thread.replies.get(0).id);
        assertEquals("Because.", thread.replies.get(0).body);
        assertEquals("old", comment(review, "gh-103").side, "GitHub LEFT is the old side");

        Path snapshot = CodeReviewStore.githubSnapshotFile(Path.of(repo), PR);
        assertTrue(Files.isRegularFile(snapshot), "snapshot kept beside the review: " + snapshot);
        assertEquals("src/Widget.java",
                store.loadGitHubSnapshot(repo, PR).path("files").get(0).path("path").asText());
        assertEquals(1, service.list(repo).size(), "the snapshot directory is never listed as a review");
        assertEquals(1, store.list(repo, null, null).size());
        assertEquals("Add widget", service.get(repo, PR).path("pullRequest").path("title").asText());
    }

    @Test
    void reimportKeepsLocalCommentsAndResolvedStateAndImportedCommentsStayReadOnly() throws Exception {
        service.importPullRequest(repo, "acme/widgets#7", null);
        assertEquals(List.of("github", "pr", "fetch", "acme/widgets#7"), cli.calls.get(0), "no credential flag without one");

        CommentInput local = new CommentInput();
        local.filePath = "src/Widget.java";
        local.side = "new";
        local.lineNumber = 3;
        local.body = "Name this better.";
        String localId = store.addComment(repo, "github-pr", PR, local).comments.get(2).id;
        CommentUpdateInput resolve = new CommentUpdateInput();
        resolve.resolved = true;
        store.updateComment(repo, "github-pr", PR, "gh-101", resolve);

        CommentUpdateInput edit = new CommentUpdateInput();
        edit.body = "rewritten";
        IllegalArgumentException editRefused = assertThrows(IllegalArgumentException.class,
                () -> store.updateComment(repo, "github-pr", PR, "gh-101", edit));
        assertTrue(editRefused.getMessage().contains("imported from GitHub"), editRefused.getMessage());
        assertTrue(editRefused.getMessage().contains("#discussion_r101"), "points at the comment on GitHub");
        CommentUpdateInput reply = new CommentUpdateInput();
        reply.replyBody = "a local reply would never reach GitHub";
        assertThrows(IllegalArgumentException.class, () -> store.updateComment(repo, "github-pr", PR, "gh-101", reply));
        assertThrows(IllegalArgumentException.class, () -> store.deleteComment(repo, "github-pr", PR, "gh-103"));

        ArrayNode remote = (ArrayNode) cli.pullRequest.get("comments");
        remote.remove(2);
        remote.addObject()
                .put("id", 104).put("path", "src/Widget.java").put("side", "RIGHT").put("line", 3)
                .put("body", "New remark").put("author", "frank").put("createdAt", "2026-12-03T00:00:00Z");
        service.importPullRequest(repo, "acme/widgets#7", null);

        CodeReview review = store.getOrEmpty(repo, CodeReviewStore.TYPE_GITHUB_PR, PR);
        assertEquals("Name this better.", comment(review, localId).body, "local comments survive a re-import");
        assertTrue(comment(review, "gh-101").resolved, "the local resolved state survives a re-import");
        assertEquals("Why this?", comment(review, "gh-101").body);
        assertFalse(review.comments.stream().anyMatch(c -> "gh-103".equals(c.id)), "a comment gone from GitHub is dropped");
        assertEquals("New remark", comment(review, "gh-104").body);
        assertEquals(3, review.comments.size());
    }

    @Test
    void publishFollowsTheDecisionAttachesLocalCommentsAndNeverPostsThemTwice() throws Exception {
        service.importPullRequest(repo, "acme/widgets#7", "work");
        store.submitDecision(repo, "github-pr", PR, "CHANGES_REQUESTED", "Needs work", "alice");
        String newSide = addComment("src/Widget.java", "new", 3, "Rename this.");
        String oldSide = addComment("src/Widget.java", "old", 1, "Keep the old guard.");
        String fileLevel = addComment("src/Widget.java", null, null, "File-level note.");
        String general = addComment(null, null, null, "General note.");
        String resolved = addComment("src/Widget.java", "new", 2, "Already handled.");
        CommentUpdateInput resolve = new CommentUpdateInput();
        resolve.resolved = true;
        store.updateComment(repo, "github-pr", PR, resolved, resolve);

        ObjectNode result = service.publish(repo, PR, null, null);

        assertEquals(List.of("github", "pr", "review", "acme/widgets#7", "--event", "REQUEST_CHANGES",
                "--request", "-", "--credential", "work"), cli.calls.get(1));
        JsonNode request = MAPPER.readTree(cli.stdins.get(1));
        assertEquals("Needs work\n\n**src/Widget.java**: File-level note.\n\nGeneral note.", request.path("body").asText());
        assertEquals("bbb222", request.path("commitId").asText(), "the review is pinned to the imported head");
        JsonNode inline = request.path("comments");
        assertEquals(2, inline.size(), "only unresolved local line comments go inline; imported ones are never re-posted");
        assertEquals("src/Widget.java", inline.get(0).path("path").asText());
        assertEquals(3, inline.get(0).path("line").asInt());
        assertEquals("RIGHT", inline.get(0).path("side").asText());
        assertEquals("Rename this.", inline.get(0).path("body").asText());
        assertEquals(1, inline.get(1).path("line").asInt());
        assertEquals("LEFT", inline.get(1).path("side").asText());

        assertEquals(502, result.path("published").path("reviewId").asInt());
        CodeReview review = store.getOrEmpty(repo, CodeReviewStore.TYPE_GITHUB_PR, PR);
        assertEquals(502L, review.github.lastPublishedReviewId);
        assertEquals("REQUEST_CHANGES", review.github.lastPublishedEvent);
        assertEquals("https://github.com/acme/widgets/pull/7#pullrequestreview-502", review.github.lastPublishedUrl);
        assertEquals(List.of(newSide, oldSide, fileLevel, general), review.github.publishedCommentIds);
        assertEquals("GITHUB_PUBLISH", review.events.get(review.events.size() - 1).type);

        service.importPullRequest(repo, "acme/widgets#7", "work");
        assertEquals(502L, store.getOrEmpty(repo, CodeReviewStore.TYPE_GITHUB_PR, PR).github.lastPublishedReviewId,
                "a re-import keeps what was already published");

        service.publish(repo, PR, "comment", "Follow-up");
        assertEquals("COMMENT", cli.calls.get(3).get(5), "an explicit event overrides the decision");
        JsonNode second = MAPPER.readTree(cli.stdins.get(3));
        assertEquals("Follow-up", second.path("body").asText(), "published comments are not repeated in the body");
        assertEquals(0, second.path("comments").size(), "published comments are not posted twice");
    }

    @Test
    void invalidRequestsAreRefusedBeforeTheCliRuns() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> service.importPullRequest(repo, "  ", null));
        assertThrows(IllegalArgumentException.class, () -> service.importPullRequest(repo, "acme/widgets#7", "bad name!"));
        assertThrows(IllegalArgumentException.class, () -> service.importPullRequest("relative/repo", "acme/widgets#7", null));
        assertThrows(IllegalArgumentException.class, () -> service.get(repo, "acme/widgets#7"));
        assertThrows(IllegalArgumentException.class, () -> service.publish(repo, "acme:widgets", null, null));
        assertTrue(cli.calls.isEmpty(), "nothing reached the CLI: " + cli.calls);

        IllegalStateException notImported = assertThrows(IllegalStateException.class,
                () -> service.publish(repo, PR, null, null));
        assertTrue(notImported.getMessage().contains("Import pull request"), notImported.getMessage());

        service.importPullRequest(repo, "acme/widgets#7", null);
        assertThrows(IllegalArgumentException.class, () -> service.publish(repo, PR, "MERGE", null));
        assertEquals(1, cli.calls.size(), "an invalid event never reaches GitHub");
    }

    @Test
    void cliFailuresSurfaceTheirCause() {
        cli.failure = new CliOutcome(1, "{\"ok\":false,\"error\":\"GitHub rejected the token (HTTP 401)\"}", "");
        IOException rejected = assertThrows(IOException.class, () -> service.importPullRequest(repo, "acme/widgets#7", null));
        assertEquals("GitHub rejected the token (HTTP 401)", rejected.getMessage());

        cli.failure = new CliOutcome(127, "", "No Kompile CLI found; set KOMPILE_CLI_BINARY");
        IOException missing = assertThrows(IOException.class, () -> service.importPullRequest(repo, "acme/widgets#7", null));
        assertTrue(missing.getMessage().contains("exit 127"), missing.getMessage());
        assertTrue(missing.getMessage().contains("No Kompile CLI found"), missing.getMessage());

        cli.failure = new CliOutcome(0, "{\"ok\":true,\"repo\":\"\",\"number\":0}", "");
        assertThrows(IOException.class, () -> service.importPullRequest(repo, "acme/widgets#7", null));
        assertTrue(store.list(repo, null, null).isEmpty(), "a failed import stores nothing");
    }

    @Test
    void decisionsMapToGitHubEventsAndTheLastJsonLineIsTheResult() {
        assertEquals("APPROVE", GitHubPullRequestService.eventFor(CodeReviewStore.STATUS_APPROVED));
        assertEquals("REQUEST_CHANGES", GitHubPullRequestService.eventFor(CodeReviewStore.STATUS_CHANGES_REQUESTED));
        assertEquals("COMMENT", GitHubPullRequestService.eventFor(CodeReviewStore.STATUS_OPEN));
        assertEquals("COMMENT", GitHubPullRequestService.eventFor(CodeReviewStore.STATUS_COMMENTED));

        assertEquals(2, GitHubPullRequestService.lastJsonObject("{\"n\":1}\nnotice\n{\"n\":2}\n").path("n").asInt());
        assertEquals(1, GitHubPullRequestService.lastJsonObject("{\"n\":1}\n{not json\n").path("n").asInt());
        assertNull(GitHubPullRequestService.lastJsonObject("plain text only"));
        assertNull(GitHubPullRequestService.lastJsonObject(null));
    }

    private String addComment(String filePath, String side, Integer line, String body) {
        CommentInput input = new CommentInput();
        input.filePath = filePath;
        input.side = side;
        input.lineNumber = line;
        input.body = body;
        List<ReviewComment> comments = store.addComment(repo, "github-pr", PR, input).comments;
        return comments.get(comments.size() - 1).id;
    }

    private static ReviewComment comment(CodeReview review, String id) {
        return review.comments.stream().filter(c -> id.equals(c.id)).findFirst()
                .orElseThrow(() -> new AssertionError("no comment " + id + " in " + review.comments.size() + " comments"));
    }
}
