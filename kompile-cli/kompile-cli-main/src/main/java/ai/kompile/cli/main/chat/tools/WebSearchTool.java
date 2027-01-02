/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Web search tool that provides search capability to the agent chat system.
 * Uses multiple search strategies with fallback:
 * 1. SearXNG metasearch JSON API, configured by SEARXNG_URL (or SEARXNG_BASE_URL)
 *    or the stored {@value #SEARXNG_PROVIDER} credential ({@code kompile auth login searxng})
 * 2. Brave Search API, keyed by BRAVE_API_KEY or the stored {@value #BRAVE_PROVIDER} credential
 *    ({@code kompile auth login brave})
 * 3. DuckDuckGo HTML search (public, no API key required)
 * 4. Google search via curl (fallback)
 */
public class WebSearchTool implements CliTool {

    /** Credential-store provider id of the Brave Search API key. */
    static final String BRAVE_PROVIDER = "brave";
    /** Credential-store provider id of the SearXNG instance URL/credential. */
    static final String SEARXNG_PROVIDER = "searxng";
    private static final Set<String> VALID_TIME_RANGES = Set.of("day", "month", "year");
    private static final int TIMEOUT_SECONDS = 30;
    private static final int MAX_RESULTS = 10;
    private static final int DEFAULT_RESULTS = 5;
    private static final String USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private final Function<String, String> environment;
    private final Supplier<CredentialStore> credentialStoreSupplier;

    public WebSearchTool() {
        this(System::getenv, CredentialStore::create);
    }

    WebSearchTool(Function<String, String> environment, Supplier<CredentialStore> credentialStoreSupplier) {
        this.environment = environment != null ? environment : System::getenv;
        this.credentialStoreSupplier = credentialStoreSupplier != null
                ? credentialStoreSupplier
                : CredentialStore::create;
    }

    @Override
    public String id() { return "websearch"; }

    @Override
    public String description() {
        return "Search the web for information using a query string. Returns a list of results " +
                "with titles, URLs, and snippets. Useful for finding documentation, looking up " +
                "error messages, researching libraries, or getting current information. " +
                "Supports SearXNG metasearch (SEARXNG_URL, or kompile auth login searxng) " +
                "and Brave Search API (BRAVE_API_KEY, or kompile auth login brave).";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode query = props.putObject("query");
        query.put("type", "string");
        query.put("description", "The search query");

        ObjectNode count = props.putObject("count");
        count.put("type", "integer");
        count.put("description", "Number of results to return (default 5, max 10)");

        ObjectNode provider = props.putObject("provider");
        provider.put("type", "string");
        ArrayNode providerEnum = provider.putArray("enum");
        providerEnum.add("auto").add("searxng").add("brave").add("duckduckgo").add("google");
        provider.put("description", "Search backend (default auto: tries configured SearXNG/Brave, then DuckDuckGo/Google)");

        ObjectNode categories = props.putObject("categories");
        categories.put("type", "string");
        categories.put("description", "Comma-separated SearXNG categories (e.g. general, it, news, science)");

        ObjectNode engines = props.putObject("engines");
        engines.put("type", "string");
        engines.put("description", "Comma-separated SearXNG upstream engines (e.g. google, duckduckgo, github)");

        ObjectNode timeRange = props.putObject("time_range");
        timeRange.put("type", "string");
        ArrayNode timeRangeEnum = timeRange.putArray("enum");
        timeRangeEnum.add("day").add("month").add("year");
        timeRange.put("description", "Filter results by recency (day, month, year)");

        ObjectNode language = props.putObject("language");
        language.put("type", "string");
        language.put("description", "SearXNG language code (e.g. en, en-US, all)");

        schema.putArray("required").add("query");
        return schema;
    }

    @Override
    public String permissionKey() { return "websearch"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.NETWORK; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Web search");

        String query = params.path("query").asText("");
        if (query.isEmpty()) {
            return ToolResult.error("query is required");
        }

        int count = params.path("count").asInt(DEFAULT_RESULTS);
        count = Math.max(1, Math.min(count, MAX_RESULTS));

        String requestedProvider = normalizeProvider(params.path("provider").asText("auto"));
        if (requestedProvider == null) {
            return ToolResult.error("Unknown search provider: " + params.path("provider").asText("")
                    + " (expected auto, searxng, brave, duckduckgo, or google)");
        }

        String categories = blankToNull(params.path("categories").asText(""));
        String engines = blankToNull(params.path("engines").asText(""));
        String language = blankToNull(params.path("language").asText(""));
        String timeRange = blankToNull(params.path("time_range").asText(""));
        if (timeRange != null) {
            timeRange = timeRange.toLowerCase(Locale.ROOT);
            if (!VALID_TIME_RANGES.contains(timeRange)) {
                return ToolResult.error("Invalid time_range: " + timeRange + " (expected day, month, or year)");
            }
        }

        boolean auto = "auto".equals(requestedProvider);
        CredentialStore store = credentialStoreSupplier.get();

        // Each backend's outcome: an empty answer and a refused request are not the same.
        List<String> outcomes = new ArrayList<>();
        boolean anyAnswered = false;

        // Try SearXNG metasearch API first when configured or explicitly requested
        if (auto || SEARXNG_PROVIDER.equals(requestedProvider)) {
            SearxngConfig searxng = searxngConfig(environment, store);
            if (searxng != null) {
                try {
                    SearxngSearchOutcome outcome = searchSearxng(
                            query, count, searxng, categories, engines, language, timeRange);
                    if (!outcome.results.isEmpty()) {
                        return formatResults(query, outcome.results, "SearXNG");
                    }
                    anyAnswered = true;
                    outcomes.add(outcome.unresponsiveEngines.isEmpty()
                            ? "SearXNG: no results"
                            : "SearXNG: no results (unresponsive engines: "
                                    + String.join(", ", outcome.unresponsiveEngines) + ")");
                } catch (Exception e) {
                    outcomes.add("SearXNG: " + e.getMessage());
                }
            } else {
                outcomes.add("SearXNG: not configured (set SEARXNG_URL, or run kompile auth login searxng)");
            }
        }

        // Try Brave Search API if key is available or explicitly requested
        if (auto || BRAVE_PROVIDER.equals(requestedProvider)) {
            String braveApiKey = braveApiKey(environment, store);
            if (braveApiKey != null && !braveApiKey.isEmpty()) {
                try {
                    List<SearchResult> results = searchBrave(query, count, braveApiKey, timeRange);
                    if (!results.isEmpty()) {
                        return formatResults(query, results, "Brave Search");
                    }
                    anyAnswered = true;
                    outcomes.add("Brave Search: no results");
                } catch (Exception e) {
                    outcomes.add("Brave Search: " + e.getMessage());
                }
            } else {
                outcomes.add("Brave Search: not configured (kompile auth login brave, or set BRAVE_API_KEY)");
            }
        }

        // Try DuckDuckGo HTML search
        if (auto || "duckduckgo".equals(requestedProvider)) {
            try {
                List<SearchResult> results = searchDuckDuckGo(query, count);
                if (!results.isEmpty()) {
                    return formatResults(query, results, "DuckDuckGo");
                }
                anyAnswered = true;
                outcomes.add("DuckDuckGo: no results");
            } catch (Exception e) {
                outcomes.add("DuckDuckGo: " + e.getMessage());
            }
        }

        // Fallback: Google search via curl
        if (auto || "google".equals(requestedProvider)) {
            try {
                List<SearchResult> results = searchGoogleViaCurl(query, count);
                if (!results.isEmpty()) {
                    return formatResults(query, results, "Google");
                }
                anyAnswered = true;
                outcomes.add("Google: no results");
            } catch (Exception e) {
                outcomes.add("Google: " + e.getMessage());
            }
        }

        return ToolResult.error((anyAnswered ? "No search results found for: " + query
                : "Web search is unavailable: no backend answered \"" + query + "\"")
                + "\n- " + String.join("\n- ", outcomes)
                + (anyAnswered ? "" : "\nConfigure SearXNG (set SEARXNG_URL or run `kompile auth login searxng`) "
                        + "or the Brave Search API (`kompile auth login brave` or set BRAVE_API_KEY), "
                        + "or use another search tool."));
    }

    private static String normalizeProvider(String raw) {
        if (raw == null || raw.isBlank()) return "auto";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "auto", "searxng", "brave", "duckduckgo", "google" -> lower;
            case "searx" -> "searxng";
            case "ddg" -> "duckduckgo";
            default -> null;
        };
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** Resolved SearXNG instance settings. */
    record SearxngConfig(String baseUrl, String authToken) {}

    /**
     * Resolve SearXNG configuration: SEARXNG_URL / SEARXNG_BASE_URL win over the stored
     * {@value #SEARXNG_PROVIDER} credential; returns null when nothing is configured.
     */
    static SearxngConfig searxngConfig(Function<String, String> environment, CredentialStore store) {
        String envUrl = blankToNull(environment.apply("SEARXNG_URL"));
        if (envUrl == null) {
            envUrl = blankToNull(environment.apply("SEARXNG_BASE_URL"));
        }
        String envToken = blankToNull(environment.apply("SEARXNG_API_KEY"));
        if (envToken == null) {
            envToken = blankToNull(environment.apply("SEARXNG_AUTH_TOKEN"));
        }

        String storedUrl = null;
        String storedToken = null;
        if (store != null) {
            try {
                ManagedCredential credential = store.read(SEARXNG_PROVIDER);
                String metadataUrl = credential == null ? null : firstNonBlank(
                        credential.getMetadata("url"),
                        credential.getMetadata("baseUrl"),
                        credential.getMetadata("base_url"),
                        credential.getMetadata("host"));
                String resolved = blankToNull(store.resolveApiKey(SEARXNG_PROVIDER, environment));
                if (metadataUrl != null) {
                    storedUrl = metadataUrl;
                    if (resolved != null && !looksLikeHttpUrl(resolved)) {
                        storedToken = resolved;
                    }
                } else if (resolved != null) {
                    storedUrl = resolved;
                }
            } catch (Exception unreadable) {
                // Ignore unreadable store; fall back to env if present.
            }
        }

        String effectiveUrl = envUrl != null ? envUrl : storedUrl;
        if (effectiveUrl == null) {
            return null;
        }
        String effectiveToken = envToken != null ? envToken : storedToken;
        return new SearxngConfig(effectiveUrl, effectiveToken);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            String trimmed = blankToNull(value);
            if (trimmed != null) return trimmed;
        }
        return null;
    }

    private static boolean looksLikeHttpUrl(String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    /**
     * Normalize a SearXNG base URL into its {@code /search} endpoint URI and extract
     * any embedded Basic-auth userinfo so {@link HttpClient} can send an Authorization header.
     */
    static SearxngEndpoint resolveSearxngEndpoint(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("SearXNG URL is blank");
        }
        URI parsed;
        try {
            parsed = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid SearXNG URL '" + rawUrl + "': " + e.getMessage(), e);
        }
        String scheme = parsed.getScheme() == null ? "" : parsed.getScheme().toLowerCase(Locale.ROOT);
        if ((!"http".equals(scheme) && !"https".equals(scheme))
                || parsed.getHost() == null || parsed.getHost().isBlank()) {
            throw new IllegalArgumentException("Invalid SearXNG URL '" + rawUrl
                    + "' (expected http:// or https:// with a host)");
        }
        String path = parsed.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            path = "/search";
        } else {
            while (path.endsWith("/") && path.length() > 1) {
                path = path.substring(0, path.length() - 1);
            }
            if ("/".equals(path)) {
                path = "/search";
            } else if (!path.endsWith("/search")) {
                path = path + "/search";
            }
        }
        try {
            URI endpoint = new URI(scheme, null, parsed.getHost(), parsed.getPort(), path, null, null);
            return new SearxngEndpoint(endpoint, parsed.getRawUserInfo());
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid SearXNG URL '" + rawUrl + "': " + e.getMessage(), e);
        }
    }

    record SearxngEndpoint(URI searchUri, String rawUserInfo) {}

    private static URI buildSearxngQueryUri(
            URI baseEndpoint,
            String query,
            String categories,
            String engines,
            String language,
            String timeRange) {
        StringBuilder qs = new StringBuilder();
        qs.append("q=").append(URLEncoder.encode(query, StandardCharsets.UTF_8));
        qs.append("&format=json");
        if (categories != null) {
            qs.append("&categories=").append(URLEncoder.encode(categories, StandardCharsets.UTF_8));
        }
        if (engines != null) {
            qs.append("&engines=").append(URLEncoder.encode(engines, StandardCharsets.UTF_8));
        }
        if (language != null) {
            qs.append("&language=").append(URLEncoder.encode(language, StandardCharsets.UTF_8));
        }
        if (timeRange != null) {
            qs.append("&time_range=").append(URLEncoder.encode(timeRange, StandardCharsets.UTF_8));
        }
        return URI.create(baseEndpoint.toString() + "?" + qs);
    }

    /**
     * Search using a SearXNG instance's JSON Search API ({@code GET /search?q=...&format=json}).
     */
    private SearxngSearchOutcome searchSearxng(
            String query,
            int count,
            SearxngConfig config,
            String categories,
            String engines,
            String language,
            String timeRange) throws Exception {
        SearxngEndpoint endpoint = resolveSearxngEndpoint(config.baseUrl());
        URI uri = buildSearxngQueryUri(endpoint.searchUri(), query, categories, engines, language, timeRange);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(uri)
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                // No Accept-Encoding: java.net.http never decompresses, so a gzip body would not parse.
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .GET();

        if (config.authToken() != null && !config.authToken().isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + config.authToken());
        } else if (endpoint.rawUserInfo() != null && !endpoint.rawUserInfo().isBlank()) {
            String decodedUserInfo = URLDecoder.decode(endpoint.rawUserInfo(), StandardCharsets.UTF_8);
            String basic = Base64.getEncoder().encodeToString(decodedUserInfo.getBytes(StandardCharsets.UTF_8));
            reqBuilder.header("Authorization", "Basic " + basic);
        }

        HttpResponse<String> response = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        if (status == 403) {
            throw new RuntimeException("SearXNG returned HTTP 403 Forbidden "
                    + "(ensure 'json' is enabled under search.formats in settings.yml)");
        }
        if (status == 401) {
            throw new RuntimeException("SearXNG returned HTTP 401 Unauthorized "
                    + "(check SEARXNG_API_KEY or instance authentication)");
        }
        if (status == 429) {
            throw new RuntimeException("SearXNG returned HTTP 429 Too Many Requests (rate limited by instance)");
        }
        if (status >= 400) {
            throw new RuntimeException("SearXNG returned HTTP " + status);
        }

        return parseSearxngJson(response.body(), count);
    }

    private SearxngSearchOutcome parseSearxngJson(String body, int count) {
        ObjectMapper om = JsonUtils.standardMapper();
        JsonNode root;
        try {
            root = om.readTree(body);
        } catch (Exception e) {
            throw new RuntimeException("SearXNG returned non-JSON response "
                    + "(verify SEARXNG_URL points to a SearXNG instance with format=json enabled)", e);
        }
        if (root == null || !root.isObject()) {
            throw new RuntimeException("SearXNG returned unexpected JSON payload (expected JSON object)");
        }

        List<SearchResult> results = new ArrayList<>();
        JsonNode items = root.path("results");
        if (items.isArray()) {
            for (int i = 0; i < items.size() && results.size() < count; i++) {
                JsonNode item = items.get(i);
                String title = cleanHtml(item.path("title").asText(""));
                String url = item.path("url").asText("").trim();
                String snippet = cleanHtml(item.path("content").asText(""));
                if (snippet.isEmpty()) {
                    snippet = cleanHtml(item.path("metadata").asText(""));
                }
                if (title.isEmpty() || url.isEmpty()) {
                    continue;
                }
                List<String> resultEngines = extractSearxngEngines(item);
                results.add(new SearchResult(title, url, snippet, resultEngines));
            }
        }

        // Fall back to SearXNG direct answers (e.g. calculator/instant answerers) if main results are empty
        if (results.isEmpty()) {
            JsonNode answers = root.path("answers");
            if (answers.isArray()) {
                for (int i = 0; i < answers.size() && results.size() < count; i++) {
                    JsonNode ans = answers.get(i);
                    String text = ans.isTextual()
                            ? cleanHtml(ans.asText(""))
                            : cleanHtml(ans.path("answer").asText(""));
                    String url = ans.isObject() ? ans.path("url").asText("").trim() : "";
                    if (!text.isEmpty()) {
                        results.add(new SearchResult("Answer", url, text, List.of()));
                    }
                }
            }
        }

        List<String> unresponsive = new ArrayList<>();
        JsonNode unresponsiveNode = root.path("unresponsive_engines");
        if (unresponsiveNode.isArray()) {
            for (JsonNode entry : unresponsiveNode) {
                String name = entry.isArray() && !entry.isEmpty()
                        ? entry.get(0).asText("")
                        : entry.asText("");
                if (!name.isBlank()) {
                    unresponsive.add(name.trim());
                }
            }
        }

        return new SearxngSearchOutcome(results, unresponsive);
    }

    private static List<String> extractSearxngEngines(JsonNode item) {
        Set<String> engineNames = new LinkedHashSet<>();
        JsonNode enginesNode = item.path("engines");
        if (enginesNode.isArray()) {
            for (JsonNode engine : enginesNode) {
                String name = engine.asText("").trim();
                if (!name.isEmpty()) {
                    engineNames.add(name);
                }
            }
        }
        String single = item.path("engine").asText("").trim();
        if (!single.isEmpty()) {
            engineNames.add(single);
        }
        return List.copyOf(engineNames);
    }

    private record SearxngSearchOutcome(List<SearchResult> results, List<String> unresponsiveEngines) {}

    /** The Brave key: the environment wins, then the stored credential; null when neither is set. */
    static String braveApiKey(Function<String, String> environment, CredentialStore store) {
        String fromEnv = environment.apply("BRAVE_API_KEY");
        if (fromEnv != null && !fromEnv.isBlank()) return fromEnv.strip();
        if (store == null) return null;
        try {
            String stored = store.resolveApiKey(BRAVE_PROVIDER, environment);
            return stored == null || stored.isBlank() ? null : stored.strip();
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * Why a scraped results page holds no results when it is not a results page at all: a bot
     * challenge or a JavaScript wall. Null for a real (possibly empty) results page.
     */
    static String blockedReason(String backend, int status, String html) {
        String body = html == null ? "" : html;
        if ("DuckDuckGo".equals(backend) && !body.contains("result__a")
                && (status == 202 || body.contains("anomaly-modal") || body.contains("challenge-form"))) {
            return "refused with a bot challenge (HTTP " + status + "), not a results page";
        }
        if ("Google".equals(backend) && !body.contains("/url?q=")
                && (body.contains("enablejs") || body.contains("/sorry/") || body.contains("unusual traffic"))) {
            return "returned its JavaScript-required or unusual-traffic page, not results";
        }
        return null;
    }

    /**
     * Search using Brave Search API.
     */
    private List<SearchResult> searchBrave(String query, int count, String apiKey, String timeRange) throws Exception {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        StringBuilder requestUrl = new StringBuilder("https://api.search.brave.com/res/v1/web/search?q=")
                .append(encoded).append("&count=").append(count);
        if (timeRange != null) {
            String freshness = switch (timeRange) {
                case "day" -> "pd";
                case "month" -> "pm";
                case "year" -> "py";
                default -> null;
            };
            if (freshness != null) {
                requestUrl.append("&freshness=").append(freshness);
            }
        }
        URI uri = URI.create(requestUrl.toString());

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .header("Accept", "application/json")
                // No Accept-Encoding: java.net.http never decompresses, so a gzip body would not parse.
                .header("X-Subscription-Token", apiKey)
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
            throw new RuntimeException("Brave API returned HTTP " + response.statusCode());
        }

        List<SearchResult> results = new ArrayList<>();
        ObjectMapper om = JsonUtils.standardMapper();
        JsonNode root = om.readTree(response.body());
        JsonNode webResults = root.path("web").path("results");

        if (webResults.isArray()) {
            for (int i = 0; i < webResults.size() && results.size() < count; i++) {
                JsonNode item = webResults.get(i);
                String title = item.path("title").asText("");
                String url = item.path("url").asText("");
                String snippet = item.path("description").asText("");
                if (!title.isEmpty() && !url.isEmpty()) {
                    results.add(new SearchResult(title, url, cleanHtml(snippet)));
                }
            }
        }

        return results;
    }

    /**
     * Search using DuckDuckGo HTML endpoint (no API key required).
     */
    private List<SearchResult> searchDuckDuckGo(String query, int count) throws Exception {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        URI uri = URI.create("https://html.duckduckgo.com/html/?q=" + encoded);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.5")
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
            throw new RuntimeException("DuckDuckGo returned HTTP " + response.statusCode());
        }
        String blocked = blockedReason("DuckDuckGo", response.statusCode(), response.body());
        if (blocked != null) throw new RuntimeException(blocked);

        return parseDuckDuckGoHtml(response.body(), count);
    }

    /**
     * Parse DuckDuckGo HTML search results.
     * Results are contained in div.result elements with:
     * - a.result__a for title and URL
     * - a.result__snippet for the snippet text
     */
    private List<SearchResult> parseDuckDuckGoHtml(String html, int count) {
        List<SearchResult> results = new ArrayList<>();

        // Pattern to match result blocks - each result has a result__a link and result__snippet
        Pattern resultLinkPattern = Pattern.compile(
                "<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
        Pattern snippetPattern = Pattern.compile(
                "<a[^>]*class=\"result__snippet\"[^>]*>(.*?)</a>",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
        // Also try td.result__snippet for some result layouts
        Pattern snippetTdPattern = Pattern.compile(
                "<td[^>]*class=\"result__snippet\"[^>]*>(.*?)</td>",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

        Matcher linkMatcher = resultLinkPattern.matcher(html);
        Matcher snippetMatcher = snippetPattern.matcher(html);
        Matcher snippetTdMatcher = snippetTdPattern.matcher(html);

        // Collect all snippets (from both patterns) in order
        List<String> snippets = new ArrayList<>();
        List<Integer> snippetPositions = new ArrayList<>();

        while (snippetMatcher.find()) {
            snippets.add(cleanHtml(snippetMatcher.group(1)));
            snippetPositions.add(snippetMatcher.start());
        }
        while (snippetTdMatcher.find()) {
            snippets.add(cleanHtml(snippetTdMatcher.group(1)));
            snippetPositions.add(snippetTdMatcher.start());
        }

        int snippetIdx = 0;
        while (linkMatcher.find() && results.size() < count) {
            String url = linkMatcher.group(1);
            String title = cleanHtml(linkMatcher.group(2));

            if (title.isEmpty() || url.isEmpty()) {
                continue;
            }

            // Resolve DuckDuckGo redirect URLs
            url = resolveDdgUrl(url);

            // Skip DuckDuckGo internal links
            if (url.contains("duckduckgo.com") && !url.contains("duckduckgo.com/l/")) {
                continue;
            }

            // Find the nearest snippet after this link
            String snippet = "";
            int linkPos = linkMatcher.start();
            for (int i = snippetIdx; i < snippetPositions.size(); i++) {
                if (snippetPositions.get(i) > linkPos) {
                    snippet = snippets.get(i);
                    snippetIdx = i + 1;
                    break;
                }
            }

            results.add(new SearchResult(title, url, snippet));
        }

        return results;
    }

    /**
     * Resolve DuckDuckGo redirect URLs to the actual destination.
     */
    private String resolveDdgUrl(String url) {
        // DuckDuckGo uses redirect links like //duckduckgo.com/l/?uddg=<encoded_url>&...
        if (url.contains("duckduckgo.com/l/")) {
            Pattern uddgPattern = Pattern.compile("[?&]uddg=([^&]+)");
            Matcher m = uddgPattern.matcher(url);
            if (m.find()) {
                try {
                    return URLDecoder.decode(m.group(1), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    // Return original URL if decode fails
                }
            }
        }
        // Handle protocol-relative URLs
        if (url.startsWith("//")) {
            return "https:" + url;
        }
        return url;
    }

    /**
     * Fallback: Search Google by shelling out to curl and parsing the HTML.
     */
    private List<SearchResult> searchGoogleViaCurl(String query, int count) throws Exception {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        String url = "https://www.google.com/search?q=" + encoded + "&num=" + count;

        ProcessBuilder pb = new ProcessBuilder(
                "curl", "-sL",
                "-H", "User-Agent: " + USER_AGENT,
                "-H", "Accept: text/html",
                "-H", "Accept-Language: en-US,en;q=0.5",
                "--max-time", String.valueOf(TIMEOUT_SECONDS),
                url
        );
        pb.redirectErrorStream(true);
        Process process = pb.start();

        StringBuilder output = new StringBuilder();
        try (var reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append("\n");
            }
        }

        process.waitFor(TIMEOUT_SECONDS + 5, TimeUnit.SECONDS);
        if (process.exitValue() != 0) {
            throw new RuntimeException("curl exited with code " + process.exitValue());
        }
        String blocked = blockedReason("Google", 200, output.toString());
        if (blocked != null) throw new RuntimeException(blocked);

        return parseGoogleHtml(output.toString(), count);
    }

    /**
     * Parse Google search results HTML.
     * Google results typically have <h3> tags for titles and <a href="/url?q=..."> for links.
     */
    private List<SearchResult> parseGoogleHtml(String html, int count) {
        List<SearchResult> results = new ArrayList<>();

        // Google wraps results in <a href="/url?q=ACTUAL_URL&..."><h3>Title</h3></a>
        Pattern resultPattern = Pattern.compile(
                "<a[^>]*href=\"/url\\?q=([^&\"]+)[^\"]*\"[^>]*>.*?<h3[^>]*>(.*?)</h3>",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

        Matcher matcher = resultPattern.matcher(html);
        while (matcher.find() && results.size() < count) {
            String url;
            try {
                url = URLDecoder.decode(matcher.group(1), StandardCharsets.UTF_8);
            } catch (Exception e) {
                url = matcher.group(1);
            }
            String title = cleanHtml(matcher.group(2));

            if (title.isEmpty() || url.isEmpty()) {
                continue;
            }

            // Try to find a snippet near this result
            String snippet = extractGoogleSnippet(html, matcher.end());

            results.add(new SearchResult(title, url, snippet));
        }

        return results;
    }

    /**
     * Extract a snippet from Google HTML near the given position.
     */
    private String extractGoogleSnippet(String html, int startPos) {
        // Look for text in <span> tags near the result (Google puts snippets in spans)
        int searchEnd = Math.min(startPos + 2000, html.length());
        String region = html.substring(startPos, searchEnd);

        // Google often uses <span class="...">snippet text</span> patterns after the title
        Pattern spanPattern = Pattern.compile(
                "<span[^>]*>((?:(?!</span>).){40,300})</span>",
                Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
        Matcher m = spanPattern.matcher(region);
        if (m.find()) {
            String snippet = cleanHtml(m.group(1));
            if (snippet.length() > 30 && !snippet.contains("<") && !snippet.contains("{")) {
                return snippet;
            }
        }

        return "";
    }

    /**
     * Strip HTML tags and decode common entities.
     */
    private String cleanHtml(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        // Remove HTML tags
        text = text.replaceAll("<[^>]+>", "");
        // Decode common entities
        text = text.replace("&amp;", "&");
        text = text.replace("&lt;", "<");
        text = text.replace("&gt;", ">");
        text = text.replace("&quot;", "\"");
        text = text.replace("&#39;", "'");
        text = text.replace("&nbsp;", " ");
        text = text.replace("&#x27;", "'");
        text = text.replace("&#x2F;", "/");
        // Clean up whitespace
        text = text.replaceAll("\\s+", " ").trim();
        return text;
    }

    /**
     * Format search results into a readable string for the LLM.
     */
    private ToolResult formatResults(String query, List<SearchResult> results, String source) {
        StringBuilder sb = new StringBuilder();
        sb.append("Search results for: ").append(query).append("\n");
        sb.append("Source: ").append(source).append("\n\n");

        for (int i = 0; i < results.size(); i++) {
            SearchResult r = results.get(i);
            sb.append(i + 1).append(". ").append(r.title).append("\n");
            if (!r.url.isEmpty()) {
                sb.append("   URL: ").append(r.url).append("\n");
            }
            if (!r.engines.isEmpty()) {
                sb.append("   Engines: ").append(String.join(", ", r.engines)).append("\n");
            }
            if (!r.snippet.isEmpty()) {
                sb.append("   ").append(r.snippet).append("\n");
            }
            sb.append("\n");
        }

        return ToolResult.success("websearch: " + query,
                sb.toString().trim(),
                Map.of("resultCount", results.size(), "source", source));
    }

    /**
     * Internal representation of a single search result.
     */
    private static class SearchResult {
        final String title;
        final String url;
        final String snippet;
        final List<String> engines;

        SearchResult(String title, String url, String snippet) {
            this(title, url, snippet, List.of());
        }

        SearchResult(String title, String url, String snippet, List<String> engines) {
            this.title = title;
            this.url = url;
            this.snippet = snippet;
            this.engines = engines == null ? List.of() : engines;
        }
    }
}
