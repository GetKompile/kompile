/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth.oauth;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.CredentialStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * OAuth 2.1 client for arbitrary custom MCP servers.
 *
 * <p>Reuses the existing managed credential machinery ({@link CredentialStore},
 * {@link ManagedCredential}, {@link OAuthSupport}) so MCP server tokens live in the
 * same locked, POSIX-private {@code ~/.kompile/auth.json} store as provider logins,
 * with the same serialized refresh path.</p>
 *
 * <p>Flow per MCP authorization spec: resource metadata discovery
 * (RFC 9728), authorization server metadata (RFC 8414), optional dynamic client
 * registration (RFC 7591), then browser Authorization Code + PKCE (S256).</p>
 */
public final class McpServerAuthManager {
    public static final String PROVIDER_PREFIX = "mcp-server-";
    private static final String CALLBACK_PATH = "/mcp/oauth/callback";
    private static final long REFRESH_SKEW_MILLIS = TimeUnit.MINUTES.toMillis(5);

    private final CredentialStore store;
    private final OAuthSupport.HttpTransport http;
    private final String callbackHost;
    private final boolean httpsOnly;
    private final Consumer<URI> browserOpener;

    public McpServerAuthManager(CredentialStore store) {
        this(store, OAuthSupport.defaultTransport(), OAuthSupport.callbackHost(), true,
                McpServerAuthManager::openBrowserBestEffort);
    }

    McpServerAuthManager(CredentialStore store, OAuthSupport.HttpTransport http,
                         String callbackHost, boolean httpsOnly) {
        this(store, http, callbackHost, httpsOnly, uri -> { });
    }

    McpServerAuthManager(CredentialStore store, OAuthSupport.HttpTransport http,
                         String callbackHost, boolean httpsOnly,
                         Consumer<URI> browserOpener) {
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.http = java.util.Objects.requireNonNull(http, "http");
        this.callbackHost = callbackHost == null || callbackHost.isBlank()
                ? "127.0.0.1" : callbackHost.trim();
        this.httpsOnly = httpsOnly;
        this.browserOpener = browserOpener == null ? uri -> { } : browserOpener;
    }

    public static String providerIdFor(String serverName) {
        return PROVIDER_PREFIX + serverName.toLowerCase(Locale.ROOT);
    }

    public boolean hasCredential(String serverName) throws IOException {
        return store.read(providerIdFor(serverName)) != null;
    }

    /** True when a stored token exists and is not past its expiry (with skew). */
    public boolean hasValidCredential(String serverName) throws IOException {
        ManagedCredential credential = store.read(providerIdFor(serverName));
        return credential != null && credential.isOAuth()
                && credential.getExpires() > System.currentTimeMillis() + REFRESH_SKEW_MILLIS;
    }

    /**
     * Resolve an access token for tool calls, refreshing with the stored refresh
     * token when the access token is near expiry. Returns null when not logged in.
     */
    public String resolveAccessToken(String serverName) throws IOException {
        String providerId = providerIdFor(serverName);
        ManagedCredential credential = store.read(providerId);
        if (credential == null || !credential.isOAuth()) {
            return null;
        }
        if (credential.getExpires() > System.currentTimeMillis() + REFRESH_SKEW_MILLIS) {
            return credential.getAccess();
        }
        String refresh = credential.getRefresh();
        if (refresh == null || refresh.isBlank()) {
            return credential.getAccess();
        }
        String tokenEndpoint = credential.getMetadata("tokenEndpoint");
        String clientId = credential.getMetadata("clientId");
        String clientSecret = credential.getMetadata("clientSecret");
        String redirectUri = credential.getMetadata("redirectUri");
        String resource = credential.getMetadata("resource");
        String registrationEndpoint = credential.getMetadata("registrationEndpoint");
        if (clientId == null || clientId.isBlank() || tokenEndpoint == null || tokenEndpoint.isBlank()) {
            return credential.getAccess();
        }
        try {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("grant_type", "refresh_token");
            fields.put("client_id", clientId);
            fields.put("refresh_token", refresh);
            if (clientSecret != null && !clientSecret.isBlank()) {
                fields.put("client_secret", clientSecret);
            }
            if (resource != null && !resource.isBlank()) {
                fields.put("resource", resource);
            }
            OAuthSupport.Response response = http.send(new OAuthSupport.Request(
                    "POST",
                    URI.create(tokenEndpoint),
                    Map.of("Content-Type", "application/x-www-form-urlencoded"),
                    OAuthSupport.form(fields)));
            OAuthSupport.requireSuccess(response, serverName + " token refresh");
            JsonNode body = OAuthSupport.json(response, serverName + " token refresh");
            String access = OAuthSupport.requiredText(body, "access_token",
                    serverName + " token refresh");
            String nextRefresh = OAuthSupport.optionalText(body, "refresh_token");
            if (nextRefresh == null || nextRefresh.isBlank()) nextRefresh = refresh;
            long expires = body.has("expires_in")
                    ? OAuthSupport.expiryFromNow(
                            OAuthSupport.requiredPositiveLong(body, "expires_in",
                                    serverName + " token refresh"),
                            REFRESH_SKEW_MILLIS)
                    : Long.MAX_VALUE;
            ManagedCredential refreshed = credential(access, nextRefresh, expires,
                    clientId, clientSecret, tokenEndpoint, registrationEndpoint,
                    redirectUri, resource);
            store.put(providerId, refreshed);
            return access;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while refreshing MCP token for "
                    + serverName, e);
        }
    }

    /**
     * Run the browser Authorization Code + PKCE flow against the server's
     * authorization metadata. Discovers RFC 9728 Protected Resource Metadata
     * and RFC 8414 Authorization Server Metadata, registers a client when a
     * registration endpoint is advertised (using the exact bound callback
     * redirect URI), and stores the resulting tokens.
     */
    public ManagedCredential login(String serverName, String serverUrl,
                                   String scopeOverride, boolean manual,
                                   java.io.PrintStream out)
            throws IOException, InterruptedException {
        DiscoveredMetadata discovered = discoverMetadata(serverUrl);
        JsonNode metadata = discovered.authServer();
        String authorizationEndpoint = text(metadata, "authorization_endpoint");
        String tokenEndpoint = text(metadata, "token_endpoint");
        if (authorizationEndpoint == null || tokenEndpoint == null) {
            throw new IOException("Authorization server metadata for " + serverUrl
                    + " did not include authorization/token endpoints");
        }
        String registrationEndpoint = text(metadata, "registration_endpoint");
        String scope = resolveScope(scopeOverride, discovered);

        OAuthSupport.Pkce pkce = OAuthSupport.generatePkce();
        String state = OAuthSupport.randomState();
        String redirectUri;
        OAuthSupport.CallbackServer callback = null;
        if (manual) {
            redirectUri = "http://127.0.0.1:" + OAuthSupport.FIXED_CALLBACK_PORT + CALLBACK_PATH;
        } else {
            callback = OAuthSupport.CallbackServer.start(callbackHost, callbackHost,
                    0, CALLBACK_PATH, state);
            redirectUri = callback.redirectUri().toString();
        }
        try {
            String clientId;
            String clientSecret = null;
            ManagedCredential existing = store.read(providerIdFor(serverName));
            boolean canReuseExisting = existing != null
                    && existing.getMetadata("clientId") != null
                    && !existing.getMetadata("clientId").isBlank()
                    && (registrationEndpoint == null
                            || redirectUri.equals(existing.getMetadata("redirectUri")));
            if (canReuseExisting) {
                clientId = existing.getMetadata("clientId");
                clientSecret = existing.getMetadata("clientSecret");
            } else if (registrationEndpoint != null) {
                ObjectNode registration = registerClient(
                        registrationEndpoint, serverName, redirectUri, scope);
                clientId = text(registration, "client_id");
                clientSecret = text(registration, "client_secret");
                if (clientId == null || clientId.isBlank()) {
                    throw new IOException("Dynamic client registration for " + serverName
                            + " returned no client_id");
                }
            } else {
                throw new IOException("Server " + serverUrl + " advertises no registration_endpoint"
                        + " and no client is registered for '" + serverName
                        + "'. Register a client manually or use --bearer-token-env-var.");
            }

            URI authorizeUri = OAuthSupport.uriWithQuery(authorizationEndpoint, mapOf(
                    "response_type", "code",
                    "client_id", clientId,
                    "redirect_uri", redirectUri,
                    "scope", scope,
                    "resource", discovered.resourceUri(),
                    "state", state,
                    "code_challenge", pkce.challenge(),
                    "code_challenge_method", "S256"));
            out.println("Authorize Kompile to access MCP server '" + serverName + "':");
            out.println(authorizeUri);
            if (manual) {
                out.print("Paste the redirected URL or authorization code: ");
                out.flush();
                String line = new java.io.BufferedReader(
                        new java.io.InputStreamReader(System.in, StandardCharsets.UTF_8))
                        .readLine();
                OAuthSupport.AuthorizationInput input =
                        OAuthSupport.parseAuthorizationInput(line);
                return exchangeAndStore(serverName, tokenEndpoint, registrationEndpoint,
                        clientId, clientSecret, input.code(), pkce.verifier(),
                        redirectUri, discovered.resourceUri());
            }
            browserOpener.accept(authorizeUri);
            OAuthSupport.AuthorizationInput authorization =
                    callback.await(java.time.Duration.ofMinutes(5));
            return exchangeAndStore(serverName, tokenEndpoint, registrationEndpoint,
                    clientId, clientSecret, authorization.code(), pkce.verifier(),
                    redirectUri, discovered.resourceUri());
        } finally {
            if (callback != null) callback.close();
        }
    }

    public boolean logout(String serverName) throws IOException {
        String providerId = providerIdFor(serverName);
        if (store.read(providerId) == null) return false;
        return store.delete(providerId);
    }

    private ManagedCredential exchangeAndStore(
            String serverName, String tokenEndpoint, String registrationEndpoint,
            String clientId, String clientSecret, String code, String verifier,
            String redirectUri, String resource) throws IOException, InterruptedException {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("grant_type", "authorization_code");
        fields.put("client_id", clientId);
        fields.put("code", code);
        fields.put("code_verifier", verifier);
        fields.put("redirect_uri", redirectUri);
        if (clientSecret != null && !clientSecret.isBlank()) {
            fields.put("client_secret", clientSecret);
        }
        if (resource != null && !resource.isBlank()) {
            fields.put("resource", resource);
        }
        OAuthSupport.Response response = http.send(new OAuthSupport.Request(
                "POST", URI.create(tokenEndpoint),
                Map.of("Content-Type", "application/x-www-form-urlencoded"),
                OAuthSupport.form(fields)));
        OAuthSupport.requireSuccess(response, serverName + " token exchange");
        JsonNode body = OAuthSupport.json(response, serverName + " token exchange");
        String access = OAuthSupport.requiredText(body, "access_token",
                serverName + " token exchange");
        String refresh = OAuthSupport.optionalText(body, "refresh_token");
        long expires = body.has("expires_in")
                ? OAuthSupport.expiryFromNow(OAuthSupport.requiredPositiveLong(
                        body, "expires_in", serverName + " token exchange"), REFRESH_SKEW_MILLIS)
                : Long.MAX_VALUE;
        ManagedCredential credential = credential(access,
                refresh == null ? "" : refresh, expires, clientId, clientSecret,
                tokenEndpoint, registrationEndpoint, redirectUri, resource);
        store.put(providerIdFor(serverName), credential);
        return credential;
    }

    private record DiscoveredMetadata(
            JsonNode authServer, List<String> resourceScopes, String resourceUri) {
    }

    private static String resolveScope(String scopeOverride, DiscoveredMetadata discovered) {
        if (scopeOverride != null && !scopeOverride.isBlank()) {
            return scopeOverride.trim();
        }
        if (discovered.resourceScopes() != null && !discovered.resourceScopes().isEmpty()) {
            return String.join(" ", discovered.resourceScopes());
        }
        List<String> asScopes = stringList(discovered.authServer(), "scopes_supported");
        if (!asScopes.isEmpty()) {
            return String.join(" ", asScopes);
        }
        return null;
    }

    private DiscoveredMetadata discoverMetadata(String serverUrl) throws IOException {
        URI uri = URI.create(serverUrl);
        String origin = uri.getScheme() + "://" + uri.getRawAuthority();
        String rawPath = uri.getRawPath() == null ? "" : stripTrailingSlash(uri.getRawPath());
        if ("/".equals(rawPath)) rawPath = "";

        IOException lastFailure = null;
        // 1. RFC 9728 Protected Resource Metadata (path-scoped first, then origin root).
        List<String> prmCandidates = new java.util.ArrayList<>();
        if (!rawPath.isEmpty()) {
            prmCandidates.add(origin + "/.well-known/oauth-protected-resource" + rawPath);
        }
        prmCandidates.add(origin + "/.well-known/oauth-protected-resource");

        for (String candidate : prmCandidates) {
            try {
                OAuthSupport.Response response = http.send(
                        new OAuthSupport.Request("GET", URI.create(candidate), Map.of(), null));
                if (response.success()) {
                    JsonNode prm = OAuthSupport.json(response, "protected resource metadata");
                    String authorizationServer = firstString(prm, "authorization_servers");
                    if (authorizationServer != null) {
                        JsonNode asMeta = fetchAuthorizationServerMetadata(authorizationServer);
                        if (asMeta != null) {
                            return new DiscoveredMetadata(
                                    asMeta,
                                    stringList(prm, "scopes_supported"),
                                    text(prm, "resource"));
                        }
                    }
                }
            } catch (IOException e) {
                lastFailure = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted during MCP protected resource discovery", e);
            }
        }

        // 2. Fallback: RFC 8414 / OIDC authorization server metadata directly on the server.
        List<String> asCandidates = new java.util.ArrayList<>();
        if (!rawPath.isEmpty()) {
            asCandidates.add(origin + "/.well-known/oauth-authorization-server" + rawPath);
        }
        asCandidates.add(origin + "/.well-known/oauth-authorization-server");
        asCandidates.add(origin + "/.well-known/openid-configuration");
        if (!rawPath.isEmpty()) {
            asCandidates.add(origin + rawPath + "/.well-known/oauth-authorization-server");
        }

        for (String candidate : asCandidates) {
            try {
                OAuthSupport.Response response = http.send(
                        new OAuthSupport.Request("GET", URI.create(candidate), Map.of(), null));
                if (response.success()) {
                    JsonNode body = OAuthSupport.json(response, "authorization metadata");
                    if (body.has("authorization_endpoint")) {
                        return new DiscoveredMetadata(body, List.of(), null);
                    }
                    String authorizationServer = firstString(body, "authorization_servers");
                    if (authorizationServer != null) {
                        JsonNode asMeta = fetchAuthorizationServerMetadata(authorizationServer);
                        if (asMeta != null) {
                            return new DiscoveredMetadata(
                                    asMeta,
                                    stringList(body, "scopes_supported"),
                                    text(body, "resource"));
                        }
                    }
                }
            } catch (IOException e) {
                lastFailure = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted during MCP metadata discovery", e);
            }
        }
        throw new IOException("Could not discover OAuth metadata for " + serverUrl
                + (lastFailure == null ? "" : ": " + lastFailure.getMessage()), lastFailure);
    }

    private JsonNode fetchAuthorizationServerMetadata(String authorizationServer)
            throws IOException, InterruptedException {
        URI asUri = URI.create(stripTrailingSlash(authorizationServer));
        String asOrigin = asUri.getScheme() + "://" + asUri.getRawAuthority();
        String asPath = asUri.getRawPath() == null ? "" : stripTrailingSlash(asUri.getRawPath());
        if ("/".equals(asPath)) asPath = "";

        List<String> candidates = new java.util.ArrayList<>();
        if (!asPath.isEmpty()) {
            candidates.add(asOrigin + "/.well-known/oauth-authorization-server" + asPath);
            candidates.add(asOrigin + "/.well-known/openid-configuration" + asPath);
            candidates.add(asOrigin + asPath + "/.well-known/openid-configuration");
        }
        candidates.add(asOrigin + "/.well-known/oauth-authorization-server");
        candidates.add(asOrigin + "/.well-known/openid-configuration");

        for (String candidate : candidates) {
            OAuthSupport.Response response = http.send(
                    new OAuthSupport.Request("GET", URI.create(candidate), Map.of(), null));
            if (response.success()) {
                JsonNode body = OAuthSupport.json(response, "authorization metadata");
                if (body.has("authorization_endpoint")) {
                    return body;
                }
            }
        }
        return null;
    }

    private ObjectNode registerClient(String registrationEndpoint, String serverName,
                                      String redirectUri, String scope)
            throws IOException, InterruptedException {
        ObjectNode request = OAuthSupport.MAPPER.createObjectNode();
        request.put("client_name", "Kompile CLI (" + serverName + ")");
        request.putArray("redirect_uris").add(redirectUri);
        ArrayNode grantTypes = request.putArray("grant_types");
        grantTypes.add("authorization_code");
        grantTypes.add("refresh_token");
        request.putArray("response_types").add("code");
        request.put("token_endpoint_auth_method", "none");
        if (scope != null && !scope.isBlank()) {
            request.put("scope", scope);
        }
        OAuthSupport.Response response = http.send(new OAuthSupport.Request(
                "POST", URI.create(registrationEndpoint),
                Map.of("Content-Type", "application/json"),
                OAuthSupport.MAPPER.writeValueAsString(request)));
        OAuthSupport.requireSuccess(response, serverName + " dynamic client registration");
        JsonNode body = OAuthSupport.json(response, serverName + " client registration");
        return (ObjectNode) body;
    }

    private static ManagedCredential credential(
            String access, String refresh, long expires, String clientId,
            String clientSecret, String tokenEndpoint, String registrationEndpoint,
            String redirectUri, String resource) {
        Map<String, String> metadata = new LinkedHashMap<>();
        if (clientId != null && !clientId.isBlank()) metadata.put("clientId", clientId);
        if (clientSecret != null && !clientSecret.isBlank()) metadata.put("clientSecret", clientSecret);
        if (tokenEndpoint != null && !tokenEndpoint.isBlank()) metadata.put("tokenEndpoint", tokenEndpoint);
        if (registrationEndpoint != null && !registrationEndpoint.isBlank()) {
            metadata.put("registrationEndpoint", registrationEndpoint);
        }
        if (redirectUri != null && !redirectUri.isBlank()) metadata.put("redirectUri", redirectUri);
        if (resource != null && !resource.isBlank()) metadata.put("resource", resource);
        return ManagedCredential.oauth(access, refresh, expires, metadata);
    }

    private static void openBrowserBestEffort(URI uri) {
        if (uri == null) return;
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        ProcessBuilder pb;
        if (os.contains("mac")) {
            pb = new ProcessBuilder("open", uri.toString());
        } else if (os.contains("win")) {
            pb = new ProcessBuilder("cmd", "/c", "start", "", uri.toString());
        } else {
            pb = new ProcessBuilder("xdg-open", uri.toString());
        }
        try {
            pb.redirectErrorStream(true).start();
        } catch (IOException ignored) {
            // Headless environment or missing browser helper; the URL is already printed.
        }
    }

    private static String stripTrailingSlash(String value) {
        return value.endsWith("/") && value.length() > 1
                ? value.substring(0, value.length() - 1) : value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() && !value.textValue().isBlank()
                ? value.textValue() : null;
    }

    private static String firstString(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value != null && value.isArray() && !value.isEmpty()
                && value.get(0).isTextual()) {
            return value.get(0).asText();
        }
        return null;
    }

    private static java.util.List<String> stringList(JsonNode node, String field) {
        java.util.List<String> values = new java.util.ArrayList<>();
        JsonNode value = node == null ? null : node.get(field);
        if (value != null && value.isArray()) {
            value.forEach(entry -> {
                if (entry.isTextual()) values.add(entry.asText());
            });
        }
        return values;
    }

    private static Map<String, String> mapOf(String... pairs) {
        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (pairs[i + 1] != null) result.put(pairs[i], pairs[i + 1]);
        }
        return result;
    }

    static String urlDecode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }
}
