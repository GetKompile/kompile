package ai.kompile.cli.main.chat.tools;

import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import java.util.concurrent.atomic.AtomicInteger;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DiffIndexToolTest {

    @TempDir
    Path workDir;

    private ObjectMapper objectMapper;
    private ToolContext context;
    private FakeBackend backend;
    private DiffIndexTool tool;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        AgentConfig agent = AgentConfig.builder("coder")
                .enabledTools(Set.of("*"))
                .build();
        context = new ToolContext(
                "diff-index-test",
                agent,
                new PermissionService(),
                workDir,
                new ToolRegistry(objectMapper));
        backend = new FakeBackend();
        tool = new DiffIndexTool(objectMapper, backend);
    }

    @Test
    void schemaAdvertisesContentSearchAndLookupActions() {
        assertEquals("diff_index", tool.id());
        assertTrue(tool.description().contains("old text"));
        assertTrue(tool.description().contains("unified diffs"));
        assertTrue(tool.description().contains("current directory project"));

        JsonNode schema = tool.parameterSchema();
        assertTrue(schema.path("required").toString().contains("action"));
        assertTrue(schema.path("properties").has("query"));
        assertTrue(schema.path("properties").has("file_path"));
        assertTrue(schema.path("properties").has("offset"));
        assertTrue(schema.path("properties").path("action").path("enum").toString().contains("refresh"));
        assertTrue(schema.path("properties").path("scope").path("enum").toString().contains("global"));
        assertTrue(schema.path("properties").has("include_content"));
        assertTrue(schema.path("properties").path("sort_by").path("enum").toString().contains("total_changes"));
        assertTrue(schema.path("properties").path("sort_dir").path("enum").toString().contains("asc"));
        assertTrue(schema.path("properties").path("action").path("enum").toString().contains("search"));
        assertTrue(schema.path("properties").path("action").path("enum").toString().contains("get"));
    }

    @Test
    void searchBuildsEncodedFiltersAndReturnsMatchingSnippet() throws Exception {
        backend.body = """
                [{
                  "id": "edit-1",
                  "agent": "codex",
                  "source": "codex",
                  "projectDirectory": "/work/my project",
                  "filePath": "src/main/App.java",
                  "sessionId": "session-1",
                  "toolName": "edit",
                  "diffType": "edit",
                  "linesAdded": 1,
                  "linesRemoved": 1,
                  "timestamp": "2026-08-10T01:02:03Z",
                  "oldString": "return oldValue;",
                  "newString": "return needle value;",
                  "unifiedDiff": "@@ -1 +1 @@\\n-return oldValue;\\n+return needle value;"
                }]
                """;

        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "search");
        params.put("query", "needle value");
        params.put("file_path", "src/**/*.java");
        params.put("project", "my project");
        params.put("agent", "codex");
        params.put("since", "2026-08-01");
        params.put("sort_by", "lines_added");
        params.put("sort_dir", "asc");
        params.put("limit", 7);

        ToolResult result = tool.execute(params, context);

        assertFalse(result.isError(), result.getOutput());
        assertTrue(backend.lastPath.startsWith("/api/diff-index/search?"));
        assertTrue(backend.lastPath.contains("contentQuery=needle%20value"));
        assertTrue(backend.lastPath.contains("projectDirectory=my%20project"));
        assertTrue(backend.lastPath.contains("filePath=src%2F**%2F*.java"));
        assertTrue(backend.lastPath.contains("agent=codex"));
        assertTrue(backend.lastPath.contains("since=2026-08-01"));
        assertTrue(backend.lastPath.contains("sortBy=lines_added"));
        assertTrue(backend.lastPath.contains("sortDir=asc"));
        assertTrue(backend.lastPath.contains("limit=8"));
        assertTrue(result.getOutput().contains("sorted by lines_added asc"));
        assertTrue(result.getOutput().contains("src/main/App.java"));
        assertTrue(result.getOutput().contains("edit-1"));
        assertTrue(result.getOutput().contains("+return needle value;"));
        assertTrue(result.getOutput().contains("Use action=get"));
        assertEquals(1, result.getMetadata().get("count"));
        assertEquals("lines_added", result.getMetadata().get("sort_by"));
        assertEquals("asc", result.getMetadata().get("sort_dir"));
    }

    @Test
    void searchCanIncludeFullEditContent() throws Exception {
        backend.body = """
                [{
                  "id": "edit-2",
                  "filePath": "README.md",
                  "oldString": "before",
                  "newString": "after",
                  "unifiedDiff": "-before\\n+after"
                }]
                """;

        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "search");
        params.put("include_content", true);

        ToolResult result = tool.execute(params, context);

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("old text:\nbefore"));
        assertTrue(result.getOutput().contains("new text:\nafter"));
        assertTrue(result.getOutput().contains("unified diff:\n-before"));
        assertFalse(result.getOutput().contains("Use action=get"));
    }

    @Test
    void getRequiresIdWithoutCallingBackend() throws Exception {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "get");

        ToolResult result = tool.execute(params, context);

        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("id is required"));
        assertNull(backend.lastPath);
    }

    @Test
    void getEncodesEntryIdAndReturnsFullJson() throws Exception {
        backend.body = """
                {
                  "id": "session/edit 3",
                  "filePath": "src/App.java",
                  "oldString": "old",
                  "newString": "new",
                  "unifiedDiff": "-old\\n+new"
                }
                """;

        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "get");
        params.put("id", "session/edit 3");

        ToolResult result = tool.execute(params, context);

        assertFalse(result.isError(), result.getOutput());
        assertEquals("/api/diff-index/entries/session%2Fedit%203", backend.lastPath);
        assertTrue(result.getOutput().contains("\"unifiedDiff\""));
        assertTrue(result.getOutput().contains("-old\\n+new"));
    }

    @Test
    void rejectsOutOfRangeLimitBeforeCallingBackend() throws Exception {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "search");
        params.put("limit", 101);

        ToolResult result = tool.execute(params, context);

        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("between 1 and 100"));
        assertNull(backend.lastPath);
    }

    @Test
    void searchUsesNewestFirstDefaults() throws Exception {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "search");

        ToolResult result = tool.execute(params, context);

        assertFalse(result.isError(), result.getOutput());
        assertTrue(backend.lastPath.contains("sortBy=timestamp"));
        assertTrue(backend.lastPath.contains("sortDir=desc"));
        assertEquals("timestamp", result.getMetadata().get("sort_by"));
        assertEquals("desc", result.getMetadata().get("sort_dir"));
        assertFalse(result.getMetadata().containsKey("indexing"), "Remote arrays do not reveal indexing state");
    }

    @Test
    void localBackendDefaultsToNearestDirectoryProject() throws Exception {
        Path projectRoot = workDir.resolve("directory-project");
        Path nested = projectRoot.resolve("modules/cli");
        Files.createDirectories(nested);
        Files.writeString(projectRoot.resolve("kompile.project.json"), "{}");
        context = new ToolContext(
                "diff-index-test", context.getAgent(), context.getPermissionService(), nested,
                context.getToolRegistry());
        backend.local = true;

        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "stats");
        ToolResult result = tool.execute(params, context);

        assertFalse(result.isError(), result.getOutput());
        assertNotNull(backend.lastScope);
        assertEquals("project", backend.lastScope.name());
        assertEquals(projectRoot.toAbsolutePath().normalize(), backend.lastScope.projectRoot());
        assertEquals(projectRoot.toAbsolutePath().normalize().toString(),
                result.getMetadata().get("project_root"));
    }

    @Test
    void localBackendUsesGlobalIndexOnlyWhenExplicitlyRequested() throws Exception {
        backend.local = true;
        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "stats");
        params.put("scope", "global");

        ToolResult result = tool.execute(params, context);

        assertFalse(result.isError(), result.getOutput());
        assertNotNull(backend.lastScope);
        assertEquals("global", backend.lastScope.name());
        assertNull(backend.lastScope.projectRoot());
        assertEquals("global", result.getMetadata().get("scope"));
    }

    @Test
    void rejectsUnknownScopeBeforeCallingBackend() throws Exception {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "search");
        params.put("scope", "workspace");

        ToolResult result = tool.execute(params, context);

        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("scope must be"));
        assertNull(backend.lastPath);
    }

    @Test
    void rejectsUnsupportedSortBeforeCallingBackend() throws Exception {
        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "search");
        params.put("sort_by", "owner");

        ToolResult badField = tool.execute(params, context);

        assertTrue(badField.isError());
        assertTrue(badField.getOutput().contains("sort_by must be one of"));
        assertNull(backend.lastPath);

        params.put("sort_by", "timestamp");
        params.put("sort_dir", "sideways");
        ToolResult badDirection = tool.execute(params, context);

        assertTrue(badDirection.isError());
        assertTrue(badDirection.getOutput().contains("sort_dir must be"));
        assertNull(backend.lastPath);
    }

    @Test
    void reportsUnavailableExplicitRemoteWithoutClaimingAServiceIsRequired() throws Exception {
        backend.available = false;
        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "stats");

        ToolResult result = tool.execute(params, context);

        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("explicitly configured remote"));
        assertFalse(result.getOutput().contains("requires a running"));
    }

    @Test
    void localGatewayQueriesPersistedIndexWithoutAnAdminService() throws Exception {
        Path indexDir = workDir.resolve(".kompile/agent-state/diff-index");
        Files.createDirectories(indexDir);
        DiffIndexEntry entry = DiffIndexEntry.builder()
                .id("local-1")
                .agent("codex")
                .source("codex")
                .sessionId("stdio-session")
                .sessionFingerprint("codex:stdio-session")
                .projectDirectory(workDir.toString())
                .filePath("src/Offline.java")
                .toolName("edit")
                .diffType("edit")
                .oldString("central service")
                .newString("stdio local")
                .unifiedDiff("-central service\n+stdio local")
                .timestamp("2026-08-11T00:00:00Z")
                .linesAdded(1)
                .linesRemoved(1)
                .build();
        objectMapper.writeValue(indexDir.resolve("local-1.json").toFile(), entry);

        tool = new DiffIndexTool(null, objectMapper);
        ObjectNode params = objectMapper.createObjectNode();
        params.put("action", "search");
        params.put("query", "stdio local");

        ToolResult result = tool.execute(params, context);

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("src/Offline.java"));
        assertTrue(result.getOutput().contains("local-1"));
        assertFalse(result.getOutput().contains("admin service"));
        assertEquals("project", result.getMetadata().get("scope"));
        assertEquals(workDir.toAbsolutePath().normalize().toString(),
                result.getMetadata().get("project_root"));
    }

    @Test
    void localGatewayCanReadTheExplicitGlobalIndex() throws Exception {
        Path isolatedHome = workDir.resolve("home");
        Path indexDir = isolatedHome.resolve(".kompile/agent-state/diff-index");
        Files.createDirectories(indexDir);
        DiffIndexEntry entry = DiffIndexEntry.builder()
                .id("global-1")
                .agent("codex")
                .source("codex")
                .sessionId("global-session")
                .sessionFingerprint("codex:global-session")
                .projectDirectory("/another/project")
                .filePath("src/Global.java")
                .toolName("edit")
                .diffType("edit")
                .newString("cross-project history")
                .unifiedDiff("+cross-project history")
                .timestamp("2026-08-11T00:00:00Z")
                .linesAdded(1)
                .build();
        objectMapper.writeValue(indexDir.resolve("global-1.json").toFile(), entry);

        String previousHome = System.getProperty("user.home");
        try {
            System.setProperty("user.home", isolatedHome.toString());
            tool = new DiffIndexTool(null, objectMapper);
            ObjectNode params = objectMapper.createObjectNode();
            params.put("action", "search");
            params.put("scope", "global");
            params.put("query", "cross-project history");

            ToolResult result = tool.execute(params, context);

            assertFalse(result.isError(), result.getOutput());
            assertTrue(result.getOutput().contains("src/Global.java"));
            assertEquals("global", result.getMetadata().get("scope"));
        } finally {
            if (previousHome == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", previousHome);
            }
        }
    }

    @Test
    void searchPagesBeyondHundredWithLookaheadAndVisibleContinuation() throws Exception {
        var entries = objectMapper.createArrayNode();
        for (int i = 0; i < 101; i++) entries.addObject().put("id", "edit-" + i).put("filePath", "F" + i);
        backend.body = entries.toString();
        var params = objectMapper.createObjectNode().put("action", "search").put("limit", 100).put("offset", 100);
        ToolResult result = tool.execute(params, context);
        assertFalse(result.isError(), result.getOutput());
        assertTrue(backend.lastPath.contains("limit=101"));
        assertTrue(backend.lastPath.contains("offset=100"));
        assertEquals(100, result.getMetadata().get("count"));
        assertEquals(true, result.getMetadata().get("has_more"));
        assertEquals(200, result.getMetadata().get("next_offset"));
        assertTrue(result.getOutput().contains("offset=200"));
        assertTrue(result.getOutput().contains("## 101."));
        assertFalse(result.getOutput().contains("id: edit-100\n"));
        backend.body = "[{\"id\":\"last\",\"filePath\":\"Last.java\"}]";
        params.put("offset", 200);
        result = tool.execute(params, context);
        assertEquals(false, result.getMetadata().get("has_more"));
        assertFalse(result.getMetadata().containsKey("next_offset"));
    }

    @Test
    void sessionUsesPagedSearchAndAcceptsWorkerTranscriptId() throws Exception {
        var params = objectMapper.createObjectNode().put("action", "session")
                .put("session_id", "agent worker").put("limit", 2).put("offset", 7);
        ToolResult result = tool.execute(params, context);
        assertFalse(result.isError(), result.getOutput());
        assertTrue(backend.lastPath.contains("sessionId=agent%20worker"));
        assertTrue(backend.lastPath.contains("offset=7"));
        assertTrue(backend.lastPath.contains("limit=3"));
        assertEquals("session", result.getMetadata().get("action"));
    }

    @Test
    void rejectsNegativeOffsetAndShowsInProgressIndexingWithoutFalseCompleteness() throws Exception {
        var params = objectMapper.createObjectNode().put("action", "search").put("offset", -1);
        assertTrue(tool.execute(params, context).isError());
        assertNull(backend.lastPath);
        params.put("offset", 0);
        backend.body = "{\"entries\":[],\"indexing\":true}";
        ToolResult result = tool.execute(params, context);
        assertFalse(result.isError(), result.getOutput());
        assertEquals(true, result.getMetadata().get("indexing"));
        assertTrue(result.getOutput().contains("results may be incomplete"));
    }

    @Test
    void localGatewayEvictsIdleScopesToFreeMemory() throws Exception {
        var clock = new java.util.concurrent.atomic.AtomicLong(1_000L);
        var created = new AtomicInteger();
        var refreshDone = new java.util.concurrent.CountDownLatch(1);
        var gateway = new DiffIndexTool.LocalBackendGateway(
                objectMapper,
                scope -> {
                    created.incrementAndGet();
                    return new DiffIndexService(workDir.resolve("idx-" + created.get())) {
                        @Override
                        public void reindexAll(Path workingDirectory) {
                            refreshDone.countDown();
                        }
                    };
                },
                Duration.ofSeconds(10),
                clock::get);

        var scope = DiffIndexTool.RequestScope.project(workDir);
        gateway.get("/api/diff-index/stats", Duration.ofSeconds(5), scope);
        assertTrue(refreshDone.await(5, java.util.concurrent.TimeUnit.SECONDS));
        // Wait for the refresh thread's finally block to clear state.refreshing.
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline && gateway.evictIdle() == 0) {
            if (clock.get() == 1_000L) {
                assertEquals(1, gateway.cachedScopeCount());
                clock.addAndGet(Duration.ofSeconds(15).toNanos());
            } else {
                Thread.sleep(10);
            }
        }
        assertEquals(0, gateway.cachedScopeCount(), "idle scope must be evicted after idle threshold");
    }

    @Test
    void localRefreshRescansAfterStartupInsteadOfFreezingIndexForProcessLifetime() throws Exception {
        var scans = new AtomicInteger();
        DiffIndexService service = new DiffIndexService(workDir.resolve("refresh-index")) {
            @Override
            public void reindexAll(Path project) { scans.incrementAndGet(); }
        };
        var gateway = new DiffIndexTool.LocalBackendGateway(objectMapper, service);
        var scope = DiffIndexTool.RequestScope.project(workDir);
        gateway.get("/api/diff-index/stats", Duration.ofSeconds(5), scope);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (objectMapper.readTree(gateway.get("/api/diff-index/stats",
                    Duration.ofSeconds(5), scope).body()).path("indexing").asBoolean()) Thread.sleep(5);
        });
        assertEquals(1, scans.get());
        gateway.get("/api/diff-index/refresh", Duration.ofSeconds(5), scope);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (scans.get() < 2) Thread.sleep(5);
        });
        assertEquals(2, scans.get());
    }

    private static final class FakeBackend implements DiffIndexTool.BackendGateway {
        private boolean available = true;
        private int statusCode = 200;
        private String body = "[]";
        private String lastPath;
        private boolean local;
        private DiffIndexTool.RequestScope lastScope;

        @Override
        public boolean isAvailable(String path) {
            return available;
        }

        @Override
        public boolean isLocal() {
            return local;
        }

        @Override
        public DiffIndexTool.BackendResponse get(
                String path, Duration timeout, DiffIndexTool.RequestScope scope) {
            lastPath = path;
            lastScope = scope;
            return new DiffIndexTool.BackendResponse(statusCode, body, null);
        }
    }
}
