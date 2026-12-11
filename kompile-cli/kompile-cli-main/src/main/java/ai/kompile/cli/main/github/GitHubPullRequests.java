/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.github;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a GitHub pull request (metadata, changed files with patches, review comments, reviews)
 * and publishes a review to it, for the code-review tool. Output is plain JSON, so an app persona
 * can drive it through {@code kompile github pr} without ever holding the token.
 */
public final class GitHubPullRequests {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int PAGE_SIZE = 100;
    /** GitHub lists at most 3000 files per pull request; 10 pages keeps a fetch bounded. */
    static final int MAX_PAGES = 10;
    static final Set<String> EVENTS = Set.of("APPROVE", "REQUEST_CHANGES", "COMMENT");

    private static final Pattern SHORT_REF = Pattern.compile(
            "^([A-Za-z0-9._-]+)/([A-Za-z0-9._-]+?)(?:\\.git)?(?:#|/pull/|/pulls/)([0-9]+)$");

    /** {@code owner/repo#number}. */
    public record PullRef(String owner, String repo, int number) {

        public String slug() {
            return owner + "/" + repo;
        }

        @Override
        public String toString() {
            return slug() + "#" + number;
        }

        String apiPath() {
            return "/repos/" + owner + "/" + repo + "/pulls/" + number;
        }

        /** Accepts {@code owner/repo#N}, {@code owner/repo/pull/N} and {@code https://github.com/owner/repo/pull/N[/...]}. */
        public static PullRef parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException(usage(raw));
            }
            String spec = raw.trim();
            String lower = spec.toLowerCase(Locale.ROOT);
            if (lower.startsWith("https://") || lower.startsWith("http://")) {
                URI uri;
                try {
                    uri = URI.create(spec);
                } catch (IllegalArgumentException bad) {
                    throw new IllegalArgumentException(usage(raw), bad);
                }
                if (!GitHubApiClient.isGitHubHost(uri.getHost())) {
                    throw new IllegalArgumentException("Only github.com pull requests are supported (got host '"
                            + uri.getHost() + "').");
                }
                spec = uri.getRawPath() == null ? "" : uri.getRawPath();
                while (spec.startsWith("/")) spec = spec.substring(1);
                String[] parts = spec.split("/");
                if (parts.length >= 4 && ("pull".equals(parts[2]) || "pulls".equals(parts[2]))) {
                    spec = parts[0] + "/" + parts[1] + "#" + parts[3];
                }
            }
            Matcher m = SHORT_REF.matcher(spec);
            if (!m.matches()) {
                throw new IllegalArgumentException(usage(raw));
            }
            int number;
            try {
                number = Integer.parseInt(m.group(3));
            } catch (NumberFormatException tooLarge) {
                throw new IllegalArgumentException(usage(raw), tooLarge);
            }
            if (number <= 0) {
                throw new IllegalArgumentException(usage(raw));
            }
            return new PullRef(m.group(1), m.group(2), number);
        }

        private static String usage(String raw) {
            return "Pull request must be <owner>/<repo>#<number> or https://github.com/<owner>/<repo>/pull/<number>, got: " + raw;
        }
    }

    private GitHubPullRequests() {
    }

    /** The pull request, its changed files (with patches), review comments and reviews. */
    public static ObjectNode fetch(GitHubApiClient client, PullRef ref) throws IOException {
        JsonNode pr = client.get(ref.apiPath());
        ObjectNode out = MAPPER.createObjectNode()
                .put("ok", true)
                .put("ref", ref.toString())
                .put("repo", ref.slug())
                .put("number", ref.number())
                .put("title", pr.path("title").asText(""))
                .put("body", pr.path("body").asText(""))
                .put("state", pr.path("state").asText(""))
                .put("draft", pr.path("draft").asBoolean(false))
                .put("merged", pr.path("merged").asBoolean(false))
                .put("author", pr.path("user").path("login").asText(""))
                .put("htmlUrl", pr.path("html_url").asText(""))
                .put("baseRef", pr.path("base").path("ref").asText(""))
                .put("baseSha", pr.path("base").path("sha").asText(""))
                .put("headRef", pr.path("head").path("ref").asText(""))
                .put("headSha", pr.path("head").path("sha").asText(""))
                .put("additions", pr.path("additions").asInt(0))
                .put("deletions", pr.path("deletions").asInt(0))
                .put("changedFiles", pr.path("changed_files").asInt(0))
                .put("createdAt", pr.path("created_at").asText(""))
                .put("updatedAt", pr.path("updated_at").asText(""))
                .put("authenticated", client.authenticated())
                .put("tokenSource", client.tokenSource());

        ArrayNode files = out.putArray("files");
        boolean filesTruncated = pages(client, ref.apiPath() + "/files", file -> files.addObject()
                .put("path", file.path("filename").asText(""))
                .put("previousPath", file.path("previous_filename").asText(""))
                .put("status", file.path("status").asText(""))
                .put("additions", file.path("additions").asInt(0))
                .put("deletions", file.path("deletions").asInt(0))
                .put("patch", file.path("patch").asText(""))
                .put("patchAvailable", file.hasNonNull("patch")));
        out.put("filesTruncated", filesTruncated);

        ArrayNode comments = out.putArray("comments");
        pages(client, ref.apiPath() + "/comments", c -> {
            ObjectNode node = comments.addObject()
                    .put("id", c.path("id").asLong())
                    .put("path", c.path("path").asText(""))
                    .put("side", c.path("side").asText(""))
                    .put("body", c.path("body").asText(""))
                    .put("author", c.path("user").path("login").asText(""))
                    .put("createdAt", c.path("created_at").asText(""))
                    .put("htmlUrl", c.path("html_url").asText(""))
                    .put("commitId", c.path("commit_id").asText(""));
            if (c.hasNonNull("line")) node.put("line", c.path("line").asInt());
            if (c.hasNonNull("start_line")) node.put("startLine", c.path("start_line").asInt());
            if (c.hasNonNull("in_reply_to_id")) node.put("inReplyTo", c.path("in_reply_to_id").asLong());
        });

        ArrayNode reviews = out.putArray("reviews");
        pages(client, ref.apiPath() + "/reviews", r -> reviews.addObject()
                .put("id", r.path("id").asLong())
                .put("state", r.path("state").asText(""))
                .put("author", r.path("user").path("login").asText(""))
                .put("body", r.path("body").asText(""))
                .put("submittedAt", r.path("submitted_at").asText(""))
                .put("htmlUrl", r.path("html_url").asText("")));
        return out;
    }

    /**
     * Publishes one review. {@code request} carries {@code body}, optional {@code commitId} and
     * {@code comments} ({@code path}, {@code line}, {@code side} LEFT|RIGHT, optional
     * {@code startLine}/{@code startSide}, {@code body}).
     */
    public static ObjectNode publishReview(GitHubApiClient client, PullRef ref, String event, JsonNode request)
            throws IOException {
        String normalizedEvent = event == null ? "" : event.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        if (!EVENTS.contains(normalizedEvent)) {
            throw new IllegalArgumentException("event must be APPROVE, REQUEST_CHANGES or COMMENT, got: " + event);
        }
        JsonNode req = request == null ? MAPPER.createObjectNode() : request;
        String body = req.path("body").asText("").strip();
        ObjectNode payload = MAPPER.createObjectNode().put("event", normalizedEvent);
        if (!body.isEmpty()) payload.put("body", body);
        String commitId = req.path("commitId").asText("").trim();
        if (!commitId.isEmpty()) payload.put("commit_id", commitId);
        ArrayNode comments = payload.putArray("comments");
        for (JsonNode c : req.path("comments")) {
            String path = c.path("path").asText("").trim();
            String text = c.path("body").asText("").strip();
            int line = c.path("line").asInt(0);
            if (path.isEmpty() || text.isEmpty() || line <= 0) {
                throw new IllegalArgumentException("Every inline comment needs path, a positive line and body: " + c);
            }
            String side = side(c.path("side").asText("RIGHT"));
            ObjectNode comment = comments.addObject().put("path", path).put("line", line).put("side", side).put("body", text);
            int startLine = c.path("startLine").asInt(0);
            if (startLine > 0 && startLine < line) {
                comment.put("start_line", startLine).put("start_side", side(c.path("startSide").asText(side)));
            }
        }
        if ("REQUEST_CHANGES".equals(normalizedEvent) && body.isEmpty()) {
            throw new IllegalArgumentException("Requesting changes needs a review body.");
        }
        if ("COMMENT".equals(normalizedEvent) && body.isEmpty() && comments.isEmpty()) {
            throw new IllegalArgumentException("A comment review needs a body or at least one inline comment.");
        }
        JsonNode created = client.post(ref.apiPath() + "/reviews", payload);
        return MAPPER.createObjectNode()
                .put("ok", true)
                .put("ref", ref.toString())
                .put("reviewId", created.path("id").asLong())
                .put("state", created.path("state").asText(""))
                .put("htmlUrl", created.path("html_url").asText(""))
                .put("submittedAt", created.path("submitted_at").asText(""))
                .put("commentCount", comments.size())
                .put("event", normalizedEvent);
    }

    private static String side(String raw) {
        String s = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return switch (s) {
            case "LEFT", "OLD", "BASE" -> "LEFT";
            case "", "RIGHT", "NEW", "HEAD" -> "RIGHT";
            default -> throw new IllegalArgumentException("Comment side must be LEFT or RIGHT, got: " + raw);
        };
    }

    private interface ItemSink {
        void accept(JsonNode item);
    }

    /** Walks a paginated list endpoint; true when it stopped at {@link #MAX_PAGES} with more left. */
    private static boolean pages(GitHubApiClient client, String path, ItemSink sink) throws IOException {
        for (int page = 1; page <= MAX_PAGES; page++) {
            JsonNode items = client.get(path + "?per_page=" + PAGE_SIZE + "&page=" + page);
            if (!items.isArray()) {
                throw new IOException("GitHub returned a non-list for " + path);
            }
            for (JsonNode item : items) {
                sink.accept(item);
            }
            if (items.size() < PAGE_SIZE) {
                return false;
            }
        }
        return true;
    }
}
