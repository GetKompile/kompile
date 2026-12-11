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
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.GitHubCredentials;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.install.ArtifactSourceCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class GitHubPullRequestsTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    private HttpServer server;
    private String previousApiBase;
    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private final List<String> authHeaders = Collections.synchronizedList(new ArrayList<>());
    private volatile JsonNode lastPostBody;
    private volatile int reviewStatus = 200;

    @BeforeEach
    void startFakeGitHub() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
        previousApiBase = System.getProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP);
        System.setProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP, "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stopFakeGitHub() {
        if (server != null) server.stop(0);
        if (previousApiBase == null) System.clearProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP);
        else System.setProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP, previousApiBase);
    }

    @Test
    void pullRefAcceptsShortAndUrlFormsAndRefusesOtherHosts() {
        assertEquals("acme/team#7", GitHubPullRequests.PullRef.parse("acme/team#7").toString());
        assertEquals("acme/team#7", GitHubPullRequests.PullRef.parse("acme/team/pull/7").toString());
        assertEquals("acme/team#7", GitHubPullRequests.PullRef.parse("https://github.com/acme/team/pull/7/files").toString());
        assertThrows(IllegalArgumentException.class,
                () -> GitHubPullRequests.PullRef.parse("https://ghe.corp.example/acme/team/pull/7"));
        assertThrows(IllegalArgumentException.class, () -> GitHubPullRequests.PullRef.parse("acme/team#0"));
        assertThrows(IllegalArgumentException.class, () -> GitHubPullRequests.PullRef.parse("acme#7"));
    }

    @Test
    void fetchReturnsMetadataFilesCommentsAndReviews() throws Exception {
        ObjectNode pr = GitHubPullRequests.fetch(anonymous(), GitHubPullRequests.PullRef.parse("acme/team#7"));
        assertEquals("Add zebra lattice", pr.path("title").asText());
        assertEquals("abc123", pr.path("headSha").asText());
        assertEquals(2, pr.path("files").size());
        assertEquals("src/a.txt", pr.path("files").get(0).path("path").asText());
        assertTrue(pr.path("files").get(0).path("patch").asText().startsWith("@@"));
        assertFalse(pr.path("files").get(1).path("patchAvailable").asBoolean(), "binary files carry no patch");
        assertFalse(pr.path("filesTruncated").asBoolean());
        assertEquals(1, pr.path("comments").size());
        assertEquals(3, pr.path("comments").get(0).path("line").asInt());
        assertEquals("RIGHT", pr.path("comments").get(0).path("side").asText());
        assertEquals("COMMENTED", pr.path("reviews").get(0).path("state").asText());
        assertFalse(pr.path("authenticated").asBoolean());
        assertTrue(authHeaders.isEmpty(), authHeaders.toString());
    }

    @Test
    void publishSendsEventBodyAndMappedInlineCommentsWithTheStoredToken() throws Exception {
        CredentialStore store = new CredentialStore(temp.resolve("auth.json"));
        store.putApiKey(GitHubCredentials.PROVIDER_ID, "work", "ghp_fixture_review", true);
        GitHubApiClient client = GitHubApiClient.open("work", true, store, name -> null);

        ObjectNode request = OM.createObjectNode().put("body", "Looks close; two fixes.").put("commitId", "abc123");
        ArrayNode comments = request.putArray("comments");
        comments.addObject().put("path", "src/a.txt").put("line", 3).put("side", "new").put("body", "Rename this.");
        comments.addObject().put("path", "src/a.txt").put("line", 1).put("side", "old").put("startLine", 0).put("body", "Why removed?");
        comments.addObject().put("path", "src/a.txt").put("line", 9).put("side", "RIGHT").put("startLine", 7).put("body", "Range.");

        ObjectNode result = GitHubPullRequests.publishReview(client, GitHubPullRequests.PullRef.parse("acme/team#7"),
                "request-changes", request);
        assertEquals(555L, result.path("reviewId").asLong());
        assertEquals("CHANGES_REQUESTED", result.path("state").asText());
        assertEquals(3, result.path("commentCount").asInt());

        assertEquals("REQUEST_CHANGES", lastPostBody.path("event").asText());
        assertEquals("abc123", lastPostBody.path("commit_id").asText());
        assertEquals("Looks close; two fixes.", lastPostBody.path("body").asText());
        assertEquals("RIGHT", lastPostBody.path("comments").get(0).path("side").asText());
        assertEquals("LEFT", lastPostBody.path("comments").get(1).path("side").asText());
        assertFalse(lastPostBody.path("comments").get(1).has("start_line"));
        assertEquals(7, lastPostBody.path("comments").get(2).path("start_line").asInt());
        assertTrue(authHeaders.contains("Bearer ghp_fixture_review"), authHeaders.toString());
        assertFalse(result.toString().contains("ghp_fixture_review"));
    }

    @Test
    void publishValidatesBeforeCallingGitHubAndSurfacesGitHubErrors() throws Exception {
        GitHubApiClient client = GitHubApiClient.open(null, false, new CredentialStore(temp.resolve("auth.json")), n -> null);
        GitHubPullRequests.PullRef ref = GitHubPullRequests.PullRef.parse("acme/team#7");
        assertThrows(IllegalArgumentException.class,
                () -> GitHubPullRequests.publishReview(client, ref, "REQUEST_CHANGES", OM.createObjectNode()));
        assertThrows(IllegalArgumentException.class,
                () -> GitHubPullRequests.publishReview(client, ref, "COMMENT", OM.createObjectNode()));
        assertThrows(IllegalArgumentException.class,
                () -> GitHubPullRequests.publishReview(client, ref, "MERGE", OM.createObjectNode().put("body", "x")));
        assertTrue(requests.stream().noneMatch(r -> r.startsWith("POST")), "invalid reviews never reach GitHub");

        reviewStatus = 422;
        IOException own = assertThrows(IOException.class,
                () -> GitHubPullRequests.publishReview(client, ref, "APPROVE", OM.createObjectNode()));
        assertTrue(own.getMessage().contains("Can not approve your own pull request"), own.getMessage());

        IOException noToken = assertThrows(IOException.class, () -> GitHubApiClient.open(null, true,
                new CredentialStore(temp.resolve("empty.json")), n -> null));
        assertTrue(noToken.getMessage().contains("No GitHub credential is configured"), noToken.getMessage());
    }

    @Test
    void commandPrintsJsonErrorsAndReadsTheRequestFromStdin() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int exit = GitHubCommand.run(new PrintStream(bytes, true, StandardCharsets.UTF_8), () -> {
            throw new IllegalArgumentException("bad ref");
        });
        assertEquals(1, exit);
        JsonNode err = OM.readTree(bytes.toString(StandardCharsets.UTF_8));
        assertFalse(err.path("ok").asBoolean(true));
        assertEquals("bad ref", err.path("error").asText());

        JsonNode request = GitHubCommand.readRequest("-",
                new ByteArrayInputStream("{\"body\":\"hi\"}".getBytes(StandardCharsets.UTF_8)));
        assertEquals("hi", request.path("body").asText());
        assertThrows(IOException.class, () -> GitHubCommand.readRequest("-",
                new ByteArrayInputStream("[1,2]".getBytes(StandardCharsets.UTF_8))));
        assertEquals(0, GitHubCommand.readRequest(null, new ByteArrayInputStream(new byte[0])).size());
    }

    private GitHubApiClient anonymous() throws IOException {
        return GitHubApiClient.open(null, false, new CredentialStore(temp.resolve("anon-auth.json")), name -> null);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getRawPath();
        String query = exchange.getRequestURI().getRawQuery();
        requests.add(method + " " + path + (query == null ? "" : "?" + query));
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth != null) authHeaders.add(auth);
        try {
            String base = "/repos/acme/team/pulls/7";
            if ("POST".equals(method) && path.equals(base + "/reviews")) {
                lastPostBody = OM.readTree(exchange.getRequestBody());
                if (reviewStatus != 200) {
                    respond(exchange, reviewStatus, OM.createObjectNode().put("message",
                            "Unprocessable Entity: Can not approve your own pull request"));
                } else {
                    respond(exchange, 200, OM.createObjectNode().put("id", 555).put("state", "CHANGES_REQUESTED")
                            .put("html_url", "https://github.com/acme/team/pull/7#pullrequestreview-555"));
                }
            } else if (path.equals(base)) {
                ObjectNode pr = OM.createObjectNode().put("title", "Add zebra lattice").put("body", "Body")
                        .put("state", "open").put("html_url", "https://github.com/acme/team/pull/7")
                        .put("additions", 3).put("deletions", 1).put("changed_files", 2);
                pr.putObject("user").put("login", "octo");
                pr.putObject("base").put("ref", "main").put("sha", "base000");
                pr.putObject("head").put("ref", "feature").put("sha", "abc123");
                respond(exchange, 200, pr);
            } else if (path.equals(base + "/files")) {
                ArrayNode files = OM.createArrayNode();
                files.addObject().put("filename", "src/a.txt").put("status", "modified").put("additions", 3)
                        .put("deletions", 1).put("patch", "@@ -1,2 +1,4 @@\n-old\n+new\n+more\n+lines");
                files.addObject().put("filename", "logo.png").put("status", "added");
                respond(exchange, 200, files);
            } else if (path.equals(base + "/comments")) {
                ArrayNode comments = OM.createArrayNode();
                ObjectNode c = comments.addObject().put("id", 11).put("path", "src/a.txt").put("line", 3)
                        .put("side", "RIGHT").put("body", "nit").put("commit_id", "abc123");
                c.putObject("user").put("login", "reviewer");
                respond(exchange, 200, comments);
            } else if (path.equals(base + "/reviews")) {
                ArrayNode reviews = OM.createArrayNode();
                ObjectNode r = reviews.addObject().put("id", 21).put("state", "COMMENTED").put("body", "");
                r.putObject("user").put("login", "reviewer");
                respond(exchange, 200, reviews);
            } else {
                respond(exchange, 404, OM.createObjectNode().put("message", "Not Found"));
            }
        } finally {
            exchange.close();
        }
    }

    private static void respond(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = OM.writeValueAsBytes(body);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

}
