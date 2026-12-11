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
import ai.kompile.app.services.coding.CodeReviewStore.CommentReply;
import ai.kompile.app.services.coding.CodeReviewStore.GitHubLink;
import ai.kompile.app.services.coding.CodeReviewStore.ReviewComment;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.util.KompileCliLauncher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Imports GitHub pull requests into the project's code reviews and publishes a review back.
 *
 * <p>GitHub calls run through {@code kompile github pr fetch|review}: the CLI resolves the
 * {@code github} credential from {@code ~/.kompile/auth.json}, which this slim persona never reads.
 * An imported PR is a {@code github-pr} review with id {@code owner:repo:number}; its files,
 * patches and GitHub comments are kept as a snapshot next to the review.</p>
 */
@Service
public class GitHubPullRequestService {

    /** Runs one CLI invocation, writing {@code stdin} (may be null) to the process. */
    @FunctionalInterface
    public interface CliRunner {
        CliOutcome run(List<String> args, String stdin, int timeoutSeconds) throws IOException;
    }

    public record CliOutcome(int exitCode, String stdout, String stderr) { }

    static final int FETCH_TIMEOUT_SECONDS = 120;
    static final int PUBLISH_TIMEOUT_SECONDS = 60;
    static final Set<String> EVENTS = Set.of("APPROVE", "REQUEST_CHANGES", "COMMENT");
    private static final Pattern CREDENTIAL_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._@-]{0,63}");
    private static final Pattern TARGET_ID = Pattern.compile("([A-Za-z0-9._-]+):([A-Za-z0-9._-]+):([0-9]+)");
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final CodeReviewStore store;
    private final CliRunner runner;

    @Autowired
    public GitHubPullRequestService(CodeReviewStore store) {
        this(store, GitHubPullRequestService::runInstalledCli);
    }

    public GitHubPullRequestService(CodeReviewStore store, CliRunner runner) {
        this.store = store;
        this.runner = runner;
    }

    /** Imported pull requests of a project (their reviews), newest first. */
    public List<CodeReview> list(String projectDirectory) {
        return store.list(projectDirectory, CodeReviewStore.TYPE_GITHUB_PR, null);
    }

    /**
     * Fetches the pull request ({@code owner/repo#N} or its URL) and stores it in the project:
     * the snapshot, the link and the PR's own review comments. Re-importing refreshes them and
     * keeps local comments.
     */
    public ObjectNode importPullRequest(String projectDirectory, String ref, String credential) throws IOException {
        CodeReviewStore.requireProject(projectDirectory);
        if (ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("ref is required: owner/repo#number or a github.com pull request URL");
        }
        String cleanCredential = credential(credential);
        List<String> args = new ArrayList<>(List.of("github", "pr", "fetch", ref.trim()));
        if (cleanCredential != null) {
            args.add("--credential");
            args.add(cleanCredential);
        }
        JsonNode pr = runJson(args, null, FETCH_TIMEOUT_SECONDS);
        String repo = pr.path("repo").asText("");
        int number = pr.path("number").asInt(0);
        int slash = repo.indexOf('/');
        if (slash <= 0 || number <= 0) {
            throw new IOException("kompile github pr fetch returned no repository/number: " + pr);
        }
        String targetId = repo.substring(0, slash) + ":" + repo.substring(slash + 1) + ":" + number;

        GitHubLink link = new GitHubLink();
        link.repo = repo;
        link.number = number;
        link.title = pr.path("title").asText("");
        link.htmlUrl = pr.path("htmlUrl").asText("");
        link.state = pr.path("state").asText("");
        link.author = pr.path("author").asText("");
        link.baseRef = pr.path("baseRef").asText("");
        link.headRef = pr.path("headRef").asText("");
        link.baseSha = pr.path("baseSha").asText("");
        link.headSha = pr.path("headSha").asText("");
        link.credential = cleanCredential;

        store.saveGitHubSnapshot(projectDirectory, targetId, pr);
        CodeReview review = store.recordGitHubImport(projectDirectory, targetId, link, remoteComments(pr.path("comments")));
        return result(targetId, review, pr);
    }

    public ObjectNode get(String projectDirectory, String targetId) {
        String id = targetId(targetId);
        return result(id, store.getOrEmpty(projectDirectory, CodeReviewStore.TYPE_GITHUB_PR, id),
                store.loadGitHubSnapshot(projectDirectory, id));
    }

    /**
     * Publishes the review to GitHub: the event follows the local decision unless {@code event}
     * is given (APPROVED → APPROVE, CHANGES_REQUESTED → REQUEST_CHANGES, otherwise COMMENT), the
     * body is {@code body} or the decision summary, and every unresolved local inline comment that
     * was not published before is attached. File-level and general comments join the body.
     */
    public ObjectNode publish(String projectDirectory, String targetId, String event, String body) throws IOException {
        String id = targetId(targetId);
        CodeReview review = store.getOrEmpty(projectDirectory, CodeReviewStore.TYPE_GITHUB_PR, id);
        GitHubLink link = review.github;
        if (link == null) {
            throw new IllegalStateException("Import pull request " + id + " before publishing a review.");
        }
        String githubEvent = event != null && !event.isBlank()
                ? event.trim().toUpperCase(Locale.ROOT).replace('-', '_')
                : eventFor(review.status);
        if (!EVENTS.contains(githubEvent)) {
            throw new IllegalArgumentException("event must be APPROVE, REQUEST_CHANGES or COMMENT, got: " + event);
        }
        List<String> alreadyPublished = link.publishedCommentIds == null ? List.of() : link.publishedCommentIds;

        StringBuilder text = new StringBuilder(body != null && !body.isBlank() ? body.strip()
                : review.summary == null ? "" : review.summary.strip());
        ArrayNode inline = MAPPER.createArrayNode();
        List<String> postedIds = new ArrayList<>();
        for (ReviewComment c : review.comments) {
            if (CodeReviewStore.ORIGIN_GITHUB.equals(c.origin) || c.resolved || alreadyPublished.contains(c.id)
                    || c.body == null || c.body.isBlank()) {
                continue;
            }
            boolean onLine = c.filePath != null && c.lineNumber != null && c.lineNumber > 0
                    && ("old".equals(c.side) || "new".equals(c.side));
            if (onLine) {
                inline.addObject()
                        .put("path", c.filePath)
                        .put("line", c.lineNumber)
                        .put("side", "old".equals(c.side) ? "LEFT" : "RIGHT")
                        .put("body", c.body.strip());
            } else {
                if (!text.isEmpty()) text.append("\n\n");
                text.append(c.filePath != null ? "**" + c.filePath + "**: " : "").append(c.body.strip());
            }
            postedIds.add(c.id);
        }
        ObjectNode request = MAPPER.createObjectNode().put("body", text.toString());
        if (link.headSha != null && !link.headSha.isBlank()) request.put("commitId", link.headSha);
        request.set("comments", inline);

        List<String> args = new ArrayList<>(List.of("github", "pr", "review", link.repo + "#" + link.number,
                "--event", githubEvent, "--request", "-"));
        if (link.credential != null && !link.credential.isBlank()) {
            args.add("--credential");
            args.add(link.credential);
        }
        JsonNode posted = runJson(args, MAPPER.writeValueAsString(request), PUBLISH_TIMEOUT_SECONDS);
        CodeReview updated = store.recordGitHubPublish(projectDirectory, id, posted.path("reviewId").asLong(),
                posted.path("htmlUrl").asText(""), posted.path("event").asText(githubEvent), postedIds);
        ObjectNode out = result(id, updated, store.loadGitHubSnapshot(projectDirectory, id));
        out.set("published", posted);
        return out;
    }

    static String eventFor(String status) {
        if (CodeReviewStore.STATUS_APPROVED.equals(status)) return "APPROVE";
        if (CodeReviewStore.STATUS_CHANGES_REQUESTED.equals(status)) return "REQUEST_CHANGES";
        return "COMMENT";
    }

    private ObjectNode result(String targetId, CodeReview review, JsonNode snapshot) {
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("targetId", targetId);
        out.set("review", MAPPER.valueToTree(review));
        out.set("pullRequest", snapshot);
        return out;
    }

    /** GitHub review comments as imported local comments; replies attach to their thread. */
    static List<ReviewComment> remoteComments(JsonNode comments) {
        List<ReviewComment> out = new ArrayList<>();
        Map<Long, ReviewComment> byRemoteId = new HashMap<>();
        for (JsonNode c : comments) {
            long inReplyTo = c.path("inReplyTo").asLong(0);
            ReviewComment parent = inReplyTo > 0 ? byRemoteId.get(inReplyTo) : null;
            if (parent != null) {
                CommentReply reply = new CommentReply();
                reply.id = "gh-" + c.path("id").asLong();
                reply.author = c.path("author").asText("");
                reply.body = c.path("body").asText("");
                reply.createdAt = c.path("createdAt").asText("");
                parent.replies.add(reply);
                continue;
            }
            ReviewComment comment = new ReviewComment();
            comment.id = "gh-" + c.path("id").asLong();
            comment.remoteId = c.path("id").asLong();
            comment.remoteUrl = c.path("htmlUrl").asText("");
            comment.origin = CodeReviewStore.ORIGIN_GITHUB;
            comment.filePath = c.path("path").asText("");
            comment.side = "LEFT".equalsIgnoreCase(c.path("side").asText("")) ? "old" : "new";
            comment.lineNumber = c.hasNonNull("line") ? c.path("line").asInt() : null;
            comment.author = c.path("author").asText("");
            comment.body = c.path("body").asText("");
            comment.createdAt = c.path("createdAt").asText("");
            comment.updatedAt = comment.createdAt;
            comment.replies = new ArrayList<>();
            out.add(comment);
            byRemoteId.put(comment.remoteId, comment);
        }
        return out;
    }

    private JsonNode runJson(List<String> args, String stdin, int timeoutSeconds) throws IOException {
        CliOutcome outcome = runner.run(args, stdin, timeoutSeconds);
        JsonNode node = lastJsonObject(outcome.stdout());
        if (node == null) {
            String detail = outcome.stderr() == null || outcome.stderr().isBlank() ? outcome.stdout() : outcome.stderr();
            throw new IOException("kompile " + String.join(" ", args.subList(0, 3)) + " failed (exit "
                    + outcome.exitCode() + "): " + (detail == null ? "" : detail.strip()));
        }
        if (!node.path("ok").asBoolean(false)) {
            throw new IOException(node.path("error").asText("GitHub request failed"));
        }
        return node;
    }

    /** The CLI prints one JSON object as its last line; earlier lines may be startup notices. */
    static JsonNode lastJsonObject(String stdout) {
        if (stdout == null) return null;
        String[] lines = stdout.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].strip();
            if (!line.startsWith("{")) continue;
            try {
                JsonNode node = MAPPER.readTree(line);
                if (node != null && node.isObject()) return node;
            } catch (IOException notJson) {
                // Keep looking further up.
            }
        }
        return null;
    }

    private static String credential(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim();
        if (!CREDENTIAL_NAME.matcher(clean).matches()) {
            throw new IllegalArgumentException("credential must be a stored credential name, got: " + clean);
        }
        return clean;
    }

    private static String targetId(String raw) {
        if (raw == null || !TARGET_ID.matcher(raw.trim()).matches()) {
            throw new IllegalArgumentException("targetId must be owner:repo:number, got: " + raw);
        }
        return raw.trim();
    }

    private static CliOutcome runInstalledCli(List<String> args, String stdin, int timeoutSeconds) throws IOException {
        List<String> command = new ArrayList<>(KompileCliLauncher.resolve());
        command.addAll(args);
        Process process = new ProcessBuilder(command).redirectErrorStream(false).start();
        CompletableFuture<String> out = drain(process.getInputStream());
        CompletableFuture<String> err = drain(process.getErrorStream());
        try (OutputStream in = process.getOutputStream()) {
            if (stdin != null) in.write(stdin.getBytes(StandardCharsets.UTF_8));
        }
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("kompile " + String.join(" ", args.subList(0, Math.min(3, args.size())))
                        + " timed out after " + timeoutSeconds + "s");
            }
            return new CliOutcome(process.exitValue(), out.get(5, TimeUnit.SECONDS), err.get(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Interrupted running kompile github", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("Could not read kompile github output: " + e.getMessage(), e);
        }
    }

    private static CompletableFuture<String> drain(InputStream stream) {
        return CompletableFuture.supplyAsync(() -> {
            try (InputStream in = stream) {
                ByteArrayOutputStream buffer = new ByteArrayOutputStream();
                in.transferTo(buffer);
                return buffer.toString(StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        });
    }
}
