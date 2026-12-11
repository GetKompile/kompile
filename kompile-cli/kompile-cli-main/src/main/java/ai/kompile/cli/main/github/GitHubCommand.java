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
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;

/**
 * {@code kompile github pr fetch|review}: GitHub pull-request access for the code-review tool.
 * Both print one JSON object ({@code ok:false} plus {@code error} on failure, exit 1), so the
 * Coding Tools persona drives them without reading {@code ~/.kompile/auth.json}.
 */
@Command(name = "github",
        mixinStandardHelpOptions = true,
        description = "GitHub pull requests for code review (uses the github credential from `kompile auth login github`).",
        subcommands = {GitHubCommand.Pr.class})
public final class GitHubCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    /** Largest review request read from a file or stdin. */
    static final int MAX_REQUEST_BYTES = 4 * 1024 * 1024;

    @Override
    public Integer call() {
        System.out.println("Usage: kompile github pr fetch <owner/repo#N> | kompile github pr review <owner/repo#N> --event ...");
        return 2;
    }

    @Command(name = "pr",
            mixinStandardHelpOptions = true,
            description = "Read a pull request or publish a review to it.",
            subcommands = {Fetch.class, Review.class})
    public static final class Pr implements Callable<Integer> {
        @Override
        public Integer call() {
            System.out.println("Usage: kompile github pr fetch|review <owner/repo#N> ...");
            return 2;
        }
    }

    @Command(name = "fetch",
            mixinStandardHelpOptions = true,
            description = "Print a pull request, its changed files with patches, review comments and reviews as JSON.")
    public static final class Fetch implements Callable<Integer> {
        @Parameters(index = "0", description = "owner/repo#N or https://github.com/owner/repo/pull/N")
        String ref;

        @Option(names = "--credential", description = "Stored github credential name (default: active, then GITHUB_TOKEN/GH_TOKEN)")
        String credential;

        @Option(names = "--json", hidden = true, description = "Accepted for symmetry; output is always JSON")
        boolean json;

        @Override
        public Integer call() {
            return run(System.out, () -> GitHubPullRequests.fetch(
                    GitHubApiClient.open(credential, false), GitHubPullRequests.PullRef.parse(ref)));
        }
    }

    @Command(name = "review",
            mixinStandardHelpOptions = true,
            description = "Publish a review (APPROVE, REQUEST_CHANGES or COMMENT) with inline comments; needs a token.")
    public static final class Review implements Callable<Integer> {
        @Parameters(index = "0", description = "owner/repo#N or https://github.com/owner/repo/pull/N")
        String ref;

        @Option(names = "--event", required = true, description = "APPROVE, REQUEST_CHANGES or COMMENT")
        String event;

        @Option(names = "--request", description = "JSON file with body, commitId and comments, or - for stdin")
        String request;

        @Option(names = "--credential", description = "Stored github credential name (default: active, then GITHUB_TOKEN/GH_TOKEN)")
        String credential;

        @Option(names = "--json", hidden = true, description = "Accepted for symmetry; output is always JSON")
        boolean json;

        @Override
        public Integer call() {
            return run(System.out, () -> GitHubPullRequests.publishReview(
                    GitHubApiClient.open(credential, true), GitHubPullRequests.PullRef.parse(ref),
                    event, readRequest(request, System.in)));
        }
    }

    interface JsonAction {
        JsonNode run() throws IOException;
    }

    static int run(PrintStream out, JsonAction action) {
        try {
            out.println(MAPPER.writeValueAsString(action.run()));
            return 0;
        } catch (IOException | RuntimeException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            out.println(MAPPER.createObjectNode().put("ok", false).put("error", message).toString());
            return 1;
        }
    }

    static JsonNode readRequest(String source, InputStream stdin) throws IOException {
        if (source == null || source.isBlank()) {
            return MAPPER.createObjectNode();
        }
        byte[] bytes;
        if ("-".equals(source.trim())) {
            bytes = stdin.readNBytes(MAX_REQUEST_BYTES + 1);
        } else {
            Path file = Path.of(source.trim());
            if (Files.size(file) > MAX_REQUEST_BYTES) {
                throw new IOException("Review request " + file + " is larger than " + MAX_REQUEST_BYTES + " bytes.");
            }
            bytes = Files.readAllBytes(file);
        }
        if (bytes.length > MAX_REQUEST_BYTES) {
            throw new IOException("Review request is larger than " + MAX_REQUEST_BYTES + " bytes.");
        }
        JsonNode node = MAPPER.readTree(new String(bytes, StandardCharsets.UTF_8));
        if (node == null || !node.isObject()) {
            throw new IOException("Review request must be a JSON object.");
        }
        return node;
    }
}
