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
import ai.kompile.cli.main.install.ArtifactSourceCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.function.Function;

/**
 * Minimal GitHub REST client shared by the {@code github-repo} harness source and the code-review
 * pull-request commands.
 *
 * <p>The token comes from {@link GitHubCredentials} ({@code ~/.kompile/auth.json} provider
 * {@code github}, then {@code GITHUB_TOKEN}/{@code GH_TOKEN}); it is never logged or echoed. Without
 * a token, public repositories still work at GitHub's anonymous rate limit.</p>
 *
 * <p>Only github.com is supported: stored GitHub credentials carry no host, so sending one to any
 * other host (a GitHub Enterprise server, or whatever a cloned project's config names) would leak
 * it. The {@value ArtifactSourceCatalog#GITHUB_API_BASE_PROP} system property overrides the API
 * base for tests, which point it at a loopback server — the only place plain HTTP is accepted.</p>
 */
public final class GitHubApiClient {

    public static final String DEFAULT_HOST = "github.com";

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final String DEFAULT_API_BASE = "https://api.github.com";

    private final String apiBase;
    private final GitHubCredentials.Token token;
    private final HttpClient http;

    private GitHubApiClient(String apiBase, GitHubCredentials.Token token) {
        this.apiBase = apiBase;
        this.token = token;
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    /**
     * Opens a client using the named stored credential, else the active one, else the
     * environment. A named credential that does not exist fails closed; with
     * {@code requireToken} a missing token fails closed too.
     */
    public static GitHubApiClient open(String credentialName, boolean requireToken) throws IOException {
        return open(credentialName, requireToken, CredentialStore.create(), System::getenv);
    }

    public static GitHubApiClient open(String credentialName,
                                       boolean requireToken,
                                       CredentialStore store,
                                       Function<String, String> environment) throws IOException {
        GitHubCredentials.Token token = requireToken
                ? GitHubCredentials.require(store, credentialName, environment)
                : GitHubCredentials.resolve(store, credentialName, environment).orElse(null);
        return new GitHubApiClient(apiBase(), token);
    }

    static String apiBase() throws IOException {
        String override = System.getProperty(ArtifactSourceCatalog.GITHUB_API_BASE_PROP);
        String base = override != null && !override.isBlank() ? override.trim() : DEFAULT_API_BASE;
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        URI uri = URI.create(base);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String uriHost = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        boolean loopback = "127.0.0.1".equals(uriHost) || "localhost".equals(uriHost);
        if (!"https".equals(scheme) && !("http".equals(scheme) && loopback)) {
            throw new IOException("Refusing non-HTTPS GitHub API base: " + base);
        }
        return base;
    }

    /** True for github.com and its aliases; every other host is refused. */
    public static boolean isGitHubHost(String host) {
        if (host == null || host.isBlank()) {
            return true;
        }
        String clean = host.trim().toLowerCase(Locale.ROOT);
        return DEFAULT_HOST.equals(clean) || "www.github.com".equals(clean) || "api.github.com".equals(clean);
    }

    public String host() {
        return DEFAULT_HOST;
    }

    public boolean authenticated() {
        return token != null;
    }

    /** Non-secret label naming where the token came from ({@code stored:<name>}, {@code env:GITHUB_TOKEN}), or {@code none}. */
    public String tokenSource() {
        return token == null ? "none" : token.source();
    }

    public JsonNode get(String path) throws IOException {
        return send("GET", path, null);
    }

    public JsonNode post(String path, JsonNode body) throws IOException {
        return send("POST", path, body);
    }

    private JsonNode send(String method, String path, JsonNode body) throws IOException {
        String rel = path.startsWith("/") ? path : "/" + path;
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(apiBase + rel))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "kompile-cli");
        if (token != null) {
            req.header("Authorization", "Bearer " + token.value());
        }
        if (body != null) {
            req.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body), StandardCharsets.UTF_8));
        } else {
            req.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<String> resp;
        try {
            resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted calling GitHub " + method + " " + rel, e);
        }
        int status = resp.statusCode();
        if (status >= 200 && status < 300) {
            String text = resp.body();
            return text == null || text.isBlank() ? MAPPER.createObjectNode() : MAPPER.readTree(text);
        }
        throw new IOException(describeFailure(method, rel, status, resp));
    }

    private String describeFailure(String method, String rel, int status, HttpResponse<String> resp) {
        String message = "";
        try {
            JsonNode err = MAPPER.readTree(resp.body() == null ? "" : resp.body());
            if (err != null) {
                message = err.path("message").asText("");
            }
        } catch (IOException ignored) {
            // Non-JSON error bodies keep only the status.
        }
        String detail = message.isBlank() ? "" : " (" + message + ")";
        String where = "GitHub " + method + " " + rel;
        boolean rateLimited = "0".equals(resp.headers().firstValue("x-ratelimit-remaining").orElse(""));
        if (status == 401) {
            return where + ": HTTP 401" + detail + " — the token from " + tokenSource()
                    + " was rejected. " + GitHubCredentials.LOGIN_HINT;
        }
        if ((status == 403 || status == 429) && rateLimited) {
            return where + ": HTTP " + status + " rate limit exceeded" + detail
                    + (token == null ? ". Anonymous requests are limited to 60 per hour. " + GitHubCredentials.LOGIN_HINT : ".");
        }
        if (status == 403) {
            return where + ": HTTP 403" + detail + " — the token from " + tokenSource()
                    + " lacks access (repository contents need read access; publishing a review needs pull-request write access).";
        }
        if (status == 404) {
            return where + ": HTTP 404" + detail
                    + (token == null
                    ? " — not found, or private. Private repositories need a token. " + GitHubCredentials.LOGIN_HINT
                    : " — not found, or the token from " + tokenSource() + " cannot see it.");
        }
        return where + ": HTTP " + status + detail;
    }

    /** Percent-encodes a path segment while keeping {@code /} (branch names may contain it). */
    public static String encodePath(String raw) {
        StringBuilder sb = new StringBuilder();
        for (byte b : raw.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~' || c == '/') {
                sb.append((char) c);
            } else {
                sb.append('%').append(String.format(Locale.ROOT, "%02X", c));
            }
        }
        return sb.toString();
    }
}
