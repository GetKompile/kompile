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

import ai.kompile.app.services.coding.GitHubPullRequestService.CliOutcome;
import ai.kompile.app.services.coding.GitHubPullRequestService.CliRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Stands in for {@code kompile github pr fetch|review}: records every call with its stdin and
 * answers like the CLI does, a startup notice and then one JSON object on the last line.
 */
public final class FakeGitHubCli implements CliRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public final List<List<String>> calls = new ArrayList<>();
    public final List<String> stdins = new ArrayList<>();
    /** What {@code github pr fetch} returns. */
    public ObjectNode pullRequest = pullRequest();
    /** When set, every call returns this instead. */
    public CliOutcome failure;

    @Override
    public CliOutcome run(List<String> args, String stdin, int timeoutSeconds) throws IOException {
        calls.add(List.copyOf(args));
        stdins.add(stdin);
        if (failure != null) {
            return failure;
        }
        if ("fetch".equals(args.get(2))) {
            return new CliOutcome(0, "Kompile CLI starting\n" + MAPPER.writeValueAsString(pullRequest) + "\n", "");
        }
        int reviewId = 500 + calls.size();
        ObjectNode posted = MAPPER.createObjectNode()
                .put("ok", true)
                .put("reviewId", reviewId)
                .put("htmlUrl", "https://github.com/acme/widgets/pull/7#pullrequestreview-" + reviewId)
                .put("event", args.get(args.indexOf("--event") + 1));
        return new CliOutcome(0, MAPPER.writeValueAsString(posted), "");
    }

    /** acme/widgets#7 with one changed file, a two-comment thread on the new side and one comment on the old side. */
    public static ObjectNode pullRequest() {
        try {
            return (ObjectNode) MAPPER.readTree("""
                    {
                      "ok": true, "ref": "acme/widgets#7", "repo": "acme/widgets", "number": 7,
                      "title": "Add widget", "state": "open", "author": "carol",
                      "htmlUrl": "https://github.com/acme/widgets/pull/7",
                      "baseRef": "main", "baseSha": "aaa111", "headRef": "feature/widget", "headSha": "bbb222",
                      "files": [
                        {"path": "src/Widget.java", "status": "modified", "additions": 2, "deletions": 1,
                         "patch": "@@ -1,2 +1,3 @@\\n line\\n-old\\n+new\\n+more", "patchAvailable": true}
                      ],
                      "comments": [
                        {"id": 101, "path": "src/Widget.java", "side": "RIGHT", "line": 2, "body": "Why this?",
                         "author": "dave", "createdAt": "2026-12-01T00:00:00Z",
                         "htmlUrl": "https://github.com/acme/widgets/pull/7#discussion_r101"},
                        {"id": 102, "path": "src/Widget.java", "side": "RIGHT", "line": 2, "body": "Because.",
                         "author": "carol", "createdAt": "2026-12-01T01:00:00Z", "inReplyTo": 101},
                        {"id": 103, "path": "src/Widget.java", "side": "LEFT", "line": 1, "body": "Old code was fine",
                         "author": "erin", "createdAt": "2026-12-02T00:00:00Z"}
                      ],
                      "reviews": []
                    }
                    """);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
