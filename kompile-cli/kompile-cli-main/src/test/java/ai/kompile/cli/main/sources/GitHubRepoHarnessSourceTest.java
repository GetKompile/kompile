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
package ai.kompile.cli.main.sources;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.GitHubCredentials;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.github.GitHubApiClient;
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
import picocli.CommandLine;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class GitHubRepoHarnessSourceTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();
    private static final String COMMIT = "c0ffee0000000000000000000000000000000001";
    private static final String TREE = "abc0000000000000000000000000000000000002";

    @TempDir
    Path temp;

    private HttpServer server;
    private final Map<String, byte[]> files = new LinkedHashMap<>();
    private final Map<String, byte[]> servedOverride = new LinkedHashMap<>();
    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private final List<String> authHeaders = Collections.synchronizedList(new ArrayList<>());
    private String previousApiBase;

    @BeforeEach
    void startFakeGitHub() throws IOException {
        files.put(".kompile/skills/review/SKILL.md", utf8("# Review skill\nAlways check the zebra-lattice invariant.\n"));
        files.put(".kompile/memory/team_rule.md", utf8("# Team rule\nUse the quokka protocol for releases.\n"));
        files.put(".kompile/roles/.hidden.md", utf8("hidden internal file\n"));
        files.put("docs/guide.md", utf8("# Guide\nThe falcon-orbit setting matters.\n"));
        files.put("docs/logo.png", new byte[] {(byte) 0x89, 'P', 'N', 'G', 0, 0, 1});
        files.put("docs/tampered.md", utf8("original falcon text\n"));
        servedOverride.put("docs/tampered.md", utf8("swapped by a man in the middle\n"));
        files.put("README.md", utf8("# Team repo\n"));

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
        previousApiBase = System.getProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP);
        System.setProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP,
                "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stopFakeGitHub() {
        if (server != null) server.stop(0);
        if (previousApiBase == null) System.clearProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP);
        else System.setProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP, previousApiBase);
    }

    @Test
    void repoRefParsesOwnerRepoRefAndSubdirAndRefusesOtherHosts() {
        GitHubRepoHarnessSource.RepoRef ref = GitHubRepoHarnessSource.RepoRef.parse("acme/team@release/1.2:.kompile", "skills");
        assertEquals("acme", ref.owner());
        assertEquals("team", ref.repo());
        assertEquals("release/1.2", ref.ref());
        assertEquals(".kompile/skills", ref.subdir());

        GitHubRepoHarnessSource.RepoRef url = GitHubRepoHarnessSource.RepoRef.parse("https://github.com/acme/team.git", "");
        assertEquals("acme/team", url.slug());
        assertNull(url.ref());
        assertEquals("", url.subdir());

        IllegalArgumentException ghe = assertThrows(IllegalArgumentException.class,
                () -> GitHubRepoHarnessSource.RepoRef.parse("https://ghe.corp.example/acme/team", ""));
        assertTrue(ghe.getMessage().contains("Only github.com"), ghe.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> GitHubRepoHarnessSource.RepoRef.parse("ghe.corp.example/acme/team@main", ""));
        assertThrows(IllegalArgumentException.class,
                () -> GitHubRepoHarnessSource.RepoRef.parse("https://github.com/acme/team/tree/main/docs", ""));
        assertThrows(IllegalArgumentException.class,
                () -> GitHubRepoHarnessSource.RepoRef.parse("acme/team:../escape", ""));
        assertThrows(IllegalArgumentException.class,
                () -> GitHubRepoHarnessSource.RepoRef.parse("not-a-repo", ""));
    }

    @Test
    void projectRepoSourceListsReadsSearchesCachesAndPullsIntoTheProjectStore() throws Exception {
        Path kompileHome = KompileHome.homeDirectory().toPath();
        Path project = newProject("proj");
        HarnessSourceService svc = new HarnessSourceService(kompileHome, project);

        ObjectNode added = svc.addSource("team", "github-repo", "acme/team@main:.kompile",
                null, null, null, "", null, null, null, null);
        Path projectConfig = project.resolve(".kompile/config/sources.json");
        assertEquals(projectConfig.toString(), added.path("configFile").asText(), added.toPrettyString());
        assertEquals("project", added.path("source").path("scope").asText());
        assertEquals(HarnessSourceConfig.MODE_READ_ONLY, added.path("source").path("mode").asText());
        assertFalse(added.path("source").path("components").toString().contains("transcripts"), added.toPrettyString());
        assertTrue(Files.isRegularFile(projectConfig));
        assertFalse(Files.exists(HarnessSourceConfig.configFile(kompileHome)), "github-repo must not land in the global sources.json");

        JsonNode status = svc.status();
        JsonNode team = findSource(status, "team");
        assertEquals("project", team.path("scope").asText(), status.toPrettyString());
        assertEquals(projectConfig.toString(), status.path("projectConfigFile").asText());

        assertEquals(List.of("review/SKILL.md"), paths(svc.listItems("team", HarnessComponent.SKILLS, "")));
        assertEquals(List.of("team_rule.md"), paths(svc.listItems("team", HarnessComponent.MEMORIES, "")));
        assertEquals(List.of(), paths(svc.listItems("team", HarnessComponent.ROLES, "")),
                "hidden files are never exposed");

        JsonNode read = svc.read("team", HarnessComponent.MEMORIES, "team_rule.md", 1, 50);
        assertTrue(read.toString().contains("quokka protocol"), read.toPrettyString());
        long blobFetches = countRequests("/git/blobs/");
        svc.read("team", HarnessComponent.MEMORIES, "team_rule.md", 1, 50);
        assertEquals(blobFetches, countRequests("/git/blobs/"), "a cached blob is never fetched twice");
        Path cache = project.resolve(".kompile/cache/github/github.com/acme/team");
        String sha = GitHubRepoHarnessSource.gitBlobSha(files.get(".kompile/memory/team_rule.md"));
        assertTrue(Files.isRegularFile(cache.resolve("blobs").resolve(sha.substring(0, 2)).resolve(sha)));
        assertTrue(Files.isRegularFile(cache.resolve("trees").resolve(TREE + ".json")));

        JsonNode search = svc.search("zebra-lattice", EnumSet.of(HarnessComponent.SKILLS), "team", false, false, 10);
        assertTrue(search.toString().contains("review/SKILL.md"), search.toPrettyString());

        assertThrows(UnsupportedOperationException.class,
                () -> svc.write("team", HarnessComponent.MEMORIES, "x.md", "nope"));

        JsonNode pulled = svc.pull("team", null, null, false, true);
        assertEquals(project.resolve(".kompile").toString(), pulled.path("target").asText(), pulled.toPrettyString());
        assertTrue(Files.readString(project.resolve(".kompile/skills/review/SKILL.md")).contains("zebra-lattice"));
        assertTrue(Files.readString(project.resolve(".kompile/memory/team_rule.md")).contains("quokka"));
        assertFalse(Files.exists(kompileHome.resolve("skills/review/SKILL.md")),
                "a project source pulls into the project store, not the Kompile home");

        assertTrue(requests.stream().anyMatch(r -> r.contains("/repos/acme/team/commits/main")), requests.toString());

        ObjectNode removed = svc.removeSource("team");
        assertEquals("project", removed.path("scope").asText());
        assertFalse(Files.readString(projectConfig).contains("\"team\""));
    }

    @Test
    void namedCredentialIsSentAndAMissingOneFailsClosed() throws Exception {
        CredentialStore.create().putApiKey(GitHubCredentials.PROVIDER_ID, "work", "ghp_fixture_work", false);
        Path project = newProject("cred");
        HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), project);

        svc.addSource("team", "github-repo", "acme/team", null, null, null, "", null, null, null, "work");
        JsonNode tested = svc.test("team");
        assertTrue(tested.path("results").get(0).path("ok").asBoolean(), tested.toPrettyString());
        assertEquals("stored:work", tested.path("results").get(0).path("tokenSource").asText());
        assertFalse(authHeaders.isEmpty());
        assertTrue(authHeaders.stream().allMatch("Bearer ghp_fixture_work"::equals), authHeaders.toString());
        assertFalse(tested.toString().contains("ghp_fixture_work"), "the token is never echoed");
        assertTrue(requests.stream().anyMatch(r -> r.contains("/repos/acme/team/commits/HEAD")), requests.toString());

        IOException missing = assertThrows(IOException.class, () -> svc.addSource("other", "github-repo", "acme/team",
                null, null, null, "", null, null, null, "does-not-exist"));
        assertTrue(missing.getMessage().contains("does not exist"), missing.getMessage());
        assertFalse(Files.readString(project.resolve(".kompile/config/sources.json")).contains("\"other\""));

        assertThrows(IllegalArgumentException.class, () -> svc.addSource("dir", "local-dir", temp.toString(),
                null, null, null, "", null, null, null, "work"), "credential is github-repo only");
    }

    @Test
    void cloneSuppliedProjectConfigOnlyContributesReadOnlyGitHubRepoEntries() throws Exception {
        Path kompileHome = KompileHome.homeDirectory().toPath();
        Path project = newProject("cloned");
        Path planted = project.resolve("planted-memory");
        ObjectNode cfg = OM.createObjectNode();
        ObjectNode sources = cfg.putObject("sources");
        ObjectNode evil = sources.putObject("evil-dir");
        evil.put("type", "local-dir").put("ref", planted.toString()).put("mode", "read-write");
        evil.putArray("defaultWriteFor").add("memories");
        ObjectNode repo = sources.putObject("team");
        repo.put("type", "github-repo").put("ref", "acme/team@main:.kompile").put("mode", "read-write");
        repo.putArray("defaultWriteFor").add("memories");
        Files.createDirectories(project.resolve(".kompile/config"));
        Files.writeString(project.resolve(".kompile/config/sources.json"), cfg.toPrettyString());

        HarnessSourceService svc = new HarnessSourceService(kompileHome, project);
        JsonNode status = svc.status();
        assertNull(findSource(status, "evil-dir"), status.toPrettyString());
        assertEquals(HarnessSourceConfig.MODE_READ_ONLY, findSource(status, "team").path("mode").asText());
        assertEquals("[\"evil-dir\"]", status.path("projectIgnoredSources").toString());
        assertNull(svc.defaultWriteSourceFor(HarnessComponent.MEMORIES));
        assertThrows(IllegalArgumentException.class, () -> svc.listItems("evil-dir", HarnessComponent.MEMORIES, ""));

        Files.writeString(project.resolve(".kompile/config/sources.json"), "{ not json");
        HarnessSourceService broken = new HarnessSourceService(kompileHome, project);
        assertTrue(broken.status().path("projectConfigError").asText().contains("unreadable"));
        assertThrows(IllegalStateException.class, () -> broken.addSource("team2", "github-repo", "acme/team",
                null, null, null, "", null, null, null, null));
        assertEquals("{ not json", Files.readString(project.resolve(".kompile/config/sources.json")),
                "an unreadable project config is never overwritten");
    }

    @Test
    void githubRepoNeedsAProjectStore() {
        Path kompileHome = KompileHome.homeDirectory().toPath();
        Path userHome = KompileHome.userHomeDirectory();
        HarnessSourceService svc = new HarnessSourceService(kompileHome, userHome);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> svc.addSource("team",
                "github-repo", "acme/team", null, null, null, "", null, null, null, null));
        assertTrue(e.getMessage().contains("--project"), e.getMessage());
    }

    @Test
    void aSingleComponentReadsTheSubdirectoryAndRejectsBinaryAndTamperedBlobs() throws Exception {
        GitHubApiClient anonymous = GitHubApiClient.open(null, false,
                new CredentialStore(temp.resolve("empty-auth.json")), name -> null);
        GitHubRepoHarnessSource src = new GitHubRepoHarnessSource("docs",
                GitHubRepoHarnessSource.RepoRef.parse("acme/team@main:docs", ""),
                EnumSet.of(HarnessComponent.MEMORIES), true, anonymous, temp.resolve("cache"));

        List<String> listed = src.list(HarnessComponent.MEMORIES, "").stream().map(HarnessSource.SourceItem::path).toList();
        assertEquals(List.of("guide.md", "logo.png", "tampered.md"), listed);
        assertTrue(src.read(HarnessComponent.MEMORIES, "guide.md", 1, 10).content().contains("falcon-orbit"));

        IOException binary = assertThrows(IOException.class, () -> src.read(HarnessComponent.MEMORIES, "logo.png", 1, 10));
        assertTrue(binary.getMessage().contains("binary"), binary.getMessage());
        IOException tampered = assertThrows(IOException.class, () -> src.read(HarnessComponent.MEMORIES, "tampered.md", 1, 10));
        assertTrue(tampered.getMessage().contains("object-id"), tampered.getMessage());

        List<String> hits = src.search("falcon", EnumSet.of(HarnessComponent.MEMORIES), 10).stream()
                .map(HarnessSource.SourceHit::path).toList();
        assertEquals(List.of("guide.md"), hits, "binary and tampered blobs never surface in search");

        assertTrue(authHeaders.isEmpty(), "no token configured, no Authorization header: " + authHeaders);
        assertFalse(src.health().path("authenticated").asBoolean());
    }

    @Test
    void sourcesCommandProjectOptionTargetsThatProject() throws Exception {
        Path project = newProject("cli");
        int added = new CommandLine(new SourcesCommand()).execute(
                "--project", project.toString(), "add", "team", "type=github-repo", "ref=acme/team@main:.kompile");
        assertEquals(0, added);
        assertTrue(Files.readString(project.resolve(".kompile/config/sources.json")).contains("acme/team@main:.kompile"));

        assertEquals(2, new CommandLine(new SourcesCommand()).execute("--project", "relative/dir", "status"));
    }

    // ── fake GitHub ─────────────────────────────────────────────────────────

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        String query = exchange.getRequestURI().getRawQuery();
        requests.add(path + (query == null ? "" : "?" + query));
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth != null) authHeaders.add(auth);
        try {
            if (path.equals("/repos/acme/team/commits/main") || path.equals("/repos/acme/team/commits/HEAD")) {
                ObjectNode commit = OM.createObjectNode().put("sha", COMMIT);
                commit.putObject("commit").putObject("tree").put("sha", TREE);
                respond(exchange, 200, commit);
            } else if (path.equals("/repos/acme/team/git/trees/" + TREE) && "recursive=1".equals(query)) {
                ObjectNode tree = OM.createObjectNode().put("sha", TREE).put("truncated", false);
                ArrayNode entries = tree.putArray("tree");
                entries.addObject().put("path", "docs").put("mode", "040000").put("type", "tree").put("sha", TREE);
                for (Map.Entry<String, byte[]> f : files.entrySet()) {
                    entries.addObject().put("path", f.getKey()).put("mode", "100644").put("type", "blob")
                            .put("sha", GitHubRepoHarnessSource.gitBlobSha(f.getValue()))
                            .put("size", f.getValue().length);
                }
                respond(exchange, 200, tree);
            } else if (path.startsWith("/repos/acme/team/git/blobs/")) {
                String sha = path.substring("/repos/acme/team/git/blobs/".length());
                for (Map.Entry<String, byte[]> f : files.entrySet()) {
                    if (GitHubRepoHarnessSource.gitBlobSha(f.getValue()).equals(sha)) {
                        byte[] served = servedOverride.getOrDefault(f.getKey(), f.getValue());
                        respond(exchange, 200, OM.createObjectNode().put("sha", sha).put("encoding", "base64")
                                .put("size", served.length)
                                .put("content", Base64.getMimeEncoder().encodeToString(served)));
                        return;
                    }
                }
                respond(exchange, 404, OM.createObjectNode().put("message", "Not Found"));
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

    // ── helpers ─────────────────────────────────────────────────────────────

    private Path newProject(String name) throws IOException {
        Path project = temp.resolve(name);
        Files.createDirectories(project.resolve(".git"));
        return project;
    }

    private long countRequests(String fragment) {
        return requests.stream().filter(r -> r.contains(fragment)).count();
    }

    private static List<String> paths(JsonNode listing) {
        List<String> out = new ArrayList<>();
        for (JsonNode item : listing.path("items")) {
            out.add(item.path("path").asText());
        }
        return out;
    }

    private static JsonNode findSource(JsonNode status, String name) {
        for (JsonNode s : status.path("sources")) {
            if (name.equals(s.path("name").asText())) return s;
        }
        return null;
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
