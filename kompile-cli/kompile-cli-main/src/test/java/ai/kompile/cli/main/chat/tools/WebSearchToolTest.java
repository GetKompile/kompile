package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class WebSearchToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ToolContext toolContext() {
        AgentConfig agent = AgentConfig.builder("websearch-test").enabledTools(Set.of("*")).build();
        PermissionService permissions = new PermissionService();
        permissions.setUserOverride("websearch", PermissionService.PermissionLevel.ALLOW);
        return new ToolContext("websearch-test", agent, permissions, Paths.get("."), new ToolRegistry(MAPPER));
    }

    @Test
    void theBraveKeyComesFromTheEnvironmentElseTheStoredBraveCredential() throws Exception {
        CredentialStore store = CredentialStore.create();
        assertNull(WebSearchTool.braveApiKey(Map.<String, String>of()::get, store), "nothing configured");

        store.putApiKey(WebSearchTool.BRAVE_PROVIDER, "stored-test-key");
        assertEquals("stored-test-key", WebSearchTool.braveApiKey(Map.<String, String>of()::get, store));
        assertEquals("env-test-key",
                WebSearchTool.braveApiKey(Map.of("BRAVE_API_KEY", "env-test-key")::get, store), "the environment wins");
    }

    @Test
    void searxngConfigResolvesFromEnvironmentOrStoredCredential() throws Exception {
        CredentialStore store = CredentialStore.create();
        assertNull(WebSearchTool.searxngConfig(Map.<String, String>of()::get, store), "nothing configured");

        store.putApiKey(WebSearchTool.SEARXNG_PROVIDER, "https://stored.searx.example");
        WebSearchTool.SearxngConfig stored = WebSearchTool.searxngConfig(Map.<String, String>of()::get, store);
        assertNotNull(stored);
        assertEquals("https://stored.searx.example", stored.baseUrl());
        assertNull(stored.authToken());

        WebSearchTool.SearxngConfig fromBaseUrl = WebSearchTool.searxngConfig(
                Map.of("SEARXNG_BASE_URL", "https://base.searx.example")::get, store);
        assertNotNull(fromBaseUrl);
        assertEquals("https://base.searx.example", fromBaseUrl.baseUrl());

        WebSearchTool.SearxngConfig fromEnv = WebSearchTool.searxngConfig(
                Map.of("SEARXNG_URL", "https://env.searx.example",
                        "SEARXNG_BASE_URL", "https://base.searx.example",
                        "SEARXNG_API_KEY", "secret-token")::get,
                store);
        assertNotNull(fromEnv);
        assertEquals("https://env.searx.example", fromEnv.baseUrl(), "SEARXNG_URL wins over SEARXNG_BASE_URL and store");
        assertEquals("secret-token", fromEnv.authToken());

        store.put(WebSearchTool.SEARXNG_PROVIDER,
                ManagedCredential.apiKey("stored-bearer", Map.of("url", "https://meta.searx.example")));
        WebSearchTool.SearxngConfig fromMetadata = WebSearchTool.searxngConfig(Map.<String, String>of()::get, store);
        assertNotNull(fromMetadata);
        assertEquals("https://meta.searx.example", fromMetadata.baseUrl());
        assertEquals("stored-bearer", fromMetadata.authToken());
    }

    @Test
    void searxngEndpointNormalizesRootSubpathExistingSearchAndUserInfo() {
        assertEquals("http://localhost:8080/search",
                WebSearchTool.resolveSearxngEndpoint("http://localhost:8080").searchUri().toString());
        assertEquals("https://searx.example.org/search",
                WebSearchTool.resolveSearxngEndpoint("https://searx.example.org/").searchUri().toString());
        assertEquals("https://searx.example.org/search",
                WebSearchTool.resolveSearxngEndpoint("https://searx.example.org/search").searchUri().toString());
        assertEquals("https://searx.example.org/searxng/search",
                WebSearchTool.resolveSearxngEndpoint("https://searx.example.org/searxng/").searchUri().toString());

        WebSearchTool.SearxngEndpoint withAuth =
                WebSearchTool.resolveSearxngEndpoint("https://alice:s3cr3t@searx.example.org/search");
        assertEquals("https://searx.example.org/search", withAuth.searchUri().toString());
        assertEquals("alice:s3cr3t", withAuth.rawUserInfo());

        assertThrows(IllegalArgumentException.class, () -> WebSearchTool.resolveSearxngEndpoint("ftp://searx.example.org"));
        assertThrows(IllegalArgumentException.class, () -> WebSearchTool.resolveSearxngEndpoint("not a url"));
    }

    @Test
    void searxngExecutesJsonMetasearchWithParamsAuthAndEngineAttribution() throws Exception {
        AtomicReference<String> capturedQuery = new AtomicReference<>();
        AtomicReference<String> capturedPath = new AtomicReference<>();
        AtomicReference<String> capturedAuth = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/search", exchange -> {
            capturedPath.set(exchange.getRequestURI().getPath());
            capturedQuery.set(exchange.getRequestURI().getRawQuery());
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] payload = ("""
                    {
                      "query": "searxng api",
                      "results": [
                        {
                          "title": "Search API &amp; Docs",
                          "url": "https://docs.searxng.org/dev/search_api.html",
                          "content": "SearXNG <b>metasearch</b> JSON API.",
                          "engines": ["duckduckgo", "google"],
                          "engine": "duckduckgo"
                        },
                        {
                          "title": "SearXNG GitHub",
                          "url": "https://github.com/searxng/searxng",
                          "content": "Privacy-respecting metasearch engine.",
                          "engine": "github"
                        },
                        {
                          "title": "Ignored third result beyond count=2",
                          "url": "https://example.org/3",
                          "content": "Should not be returned."
                        }
                      ]
                    }
                    """).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            WebSearchTool tool = new WebSearchTool(
                    Map.of("SEARXNG_URL", baseUrl, "SEARXNG_API_KEY", "tok-123")::get,
                    CredentialStore::create);

            ObjectNode params = MAPPER.createObjectNode();
            params.put("query", "searxng api");
            params.put("count", 2);
            params.put("categories", "general,it");
            params.put("engines", "duckduckgo,google");
            params.put("time_range", "month");
            params.put("language", "en");

            ToolResult result = tool.execute(params, toolContext());
            assertFalse(result.isError(), result.getOutput());
            assertEquals("SearXNG", result.getMetadata().get("source"));
            assertEquals(2, result.getMetadata().get("resultCount"));
            assertEquals("/search", capturedPath.get());
            assertEquals("Bearer tok-123", capturedAuth.get());
            assertTrue(capturedQuery.get().contains("q=searxng+api"));
            assertTrue(capturedQuery.get().contains("format=json"));
            assertTrue(capturedQuery.get().contains("categories=general%2Cit"));
            assertTrue(capturedQuery.get().contains("engines=duckduckgo%2Cgoogle"));
            assertTrue(capturedQuery.get().contains("time_range=month"));
            assertTrue(capturedQuery.get().contains("language=en"));

            assertTrue(result.getOutput().contains("Source: SearXNG"));
            assertTrue(result.getOutput().contains("1. Search API & Docs"));
            assertTrue(result.getOutput().contains("URL: https://docs.searxng.org/dev/search_api.html"));
            assertTrue(result.getOutput().contains("Engines: duckduckgo, google"));
            assertTrue(result.getOutput().contains("SearXNG metasearch JSON API."));
            assertTrue(result.getOutput().contains("2. SearXNG GitHub"));
            assertFalse(result.getOutput().contains("Ignored third result"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void searxngSupportsBasicAuthFromUrlUserInfoAndDirectAnswersFallback() throws Exception {
        AtomicReference<String> capturedAuth = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/search", exchange -> {
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] payload = ("""
                    {
                      "query": "2+2",
                      "results": [],
                      "answers": [{"answer": "4", "url": ""}]
                    }
                    """).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://user:pass@127.0.0.1:" + server.getAddress().getPort();
            WebSearchTool tool = new WebSearchTool(
                    Map.of("SEARXNG_URL", baseUrl)::get,
                    CredentialStore::create);

            ObjectNode params = MAPPER.createObjectNode();
            params.put("query", "2+2");
            params.put("provider", "searxng");

            ToolResult result = tool.execute(params, toolContext());
            assertFalse(result.isError(), result.getOutput());
            assertEquals("Basic " + Base64.getEncoder().encodeToString("user:pass".getBytes(StandardCharsets.UTF_8)),
                    capturedAuth.get());
            assertTrue(result.getOutput().contains("1. Answer"));
            assertTrue(result.getOutput().contains("4"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void searxng403AndUnresponsiveEnginesAndExplicitProviderErrorsAreActionable() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/forbidden/search", exchange -> {
            byte[] payload = "Forbidden".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(403, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.createContext("/empty/search", exchange -> {
            byte[] payload = ("""
                    {
                      "query": "nothing",
                      "results": [],
                      "unresponsive_engines": [["google", "CAPTCHA"], ["bing", "timeout"]]
                    }
                    """).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();

            WebSearchTool forbiddenTool = new WebSearchTool(
                    Map.of("SEARXNG_URL", "http://127.0.0.1:" + port + "/forbidden")::get,
                    CredentialStore::create);
            ObjectNode params = MAPPER.createObjectNode();
            params.put("query", "test");
            params.put("provider", "searxng");
            ToolResult forbidden = forbiddenTool.execute(params, toolContext());
            assertTrue(forbidden.isError());
            assertTrue(forbidden.getOutput().contains("403"), forbidden.getOutput());
            assertTrue(forbidden.getOutput().contains("settings.yml"), forbidden.getOutput());

            WebSearchTool emptyTool = new WebSearchTool(
                    Map.of("SEARXNG_URL", "http://127.0.0.1:" + port + "/empty")::get,
                    CredentialStore::create);
            ToolResult empty = emptyTool.execute(params, toolContext());
            assertTrue(empty.isError());
            assertTrue(empty.getOutput().contains("No search results found"), empty.getOutput());
            assertTrue(empty.getOutput().contains("google, bing"), empty.getOutput());

            WebSearchTool unconfiguredTool = new WebSearchTool(Map.<String, String>of()::get, CredentialStore::create);
            ToolResult unconfigured = unconfiguredTool.execute(params, toolContext());
            assertTrue(unconfigured.isError());
            assertTrue(unconfigured.getOutput().contains("SEARXNG_URL"), unconfigured.getOutput());
            assertTrue(unconfigured.getOutput().contains("kompile auth login searxng"), unconfigured.getOutput());

            ObjectNode invalidProvider = MAPPER.createObjectNode();
            invalidProvider.put("query", "test");
            invalidProvider.put("provider", "nonexistent");
            assertTrue(unconfiguredTool.execute(invalidProvider, toolContext()).isError());

            ObjectNode invalidTimeRange = MAPPER.createObjectNode();
            invalidTimeRange.put("query", "test");
            invalidTimeRange.put("time_range", "decade");
            assertTrue(unconfiguredTool.execute(invalidTimeRange, toolContext()).isError());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aBotChallengeOrJavaScriptWallIsReportedAsBlockedNotAsNoResults() {
        // Measured 2026-11-22: DuckDuckGo's html and lite endpoints answer HTTP 202 with an
        // "anomaly" challenge page; Google answers 200 with its JavaScript-required page.
        String challenge = "<html><title>DuckDuckGo</title><div class=\"anomaly-modal__title\">"
                + "Unfortunately, bots use DuckDuckGo too.</div><form id=\"challenge-form\"></form></html>";
        String reason = WebSearchTool.blockedReason("DuckDuckGo", 202, challenge);
        assertNotNull(reason);
        assertTrue(reason.contains("bot challenge") && reason.contains("202"), reason);

        String jsWall = "<html><title>Google Search</title><noscript><meta content=\"0;url=/httpservice/retry/enablejs\">"
                + "</noscript></html>";
        assertNotNull(WebSearchTool.blockedReason("Google", 200, jsWall));
    }

    @Test
    void aRealResultsPageEvenAnEmptyOneIsNotBlocked() {
        String results = "<a rel=\"nofollow\" class=\"result__a\" href=\"//duckduckgo.com/l/?uddg=https%3A%2F%2Fopentelemetry.io\">"
                + "OpenTelemetry</a>";
        assertNull(WebSearchTool.blockedReason("DuckDuckGo", 200, results));
        assertNull(WebSearchTool.blockedReason("DuckDuckGo", 200, "<html><div class=\"no-results\">No results.</div></html>"));
        assertNull(WebSearchTool.blockedReason("Google", 200, "<a href=\"/url?q=https://opentelemetry.io&amp;sa=U\"><h3>OTel</h3></a>"));
    }
}
