/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth.oauth;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.CredentialStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpServerAuthManagerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void discoversProtectedResourceMetadataRegistersWithArrayFieldsAndExactRedirectAndRefreshesViaTokenEndpoint()
            throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth.json"));
        AtomicReference<JsonNode> dcrBody = new AtomicReference<>();
        AtomicReference<String> tokenRequestBody = new AtomicReference<>();
        AtomicReference<URI> refreshTargetUri = new AtomicReference<>();
        AtomicReference<String> refreshBody = new AtomicReference<>();
        AtomicReference<URI> openedAuthorizeUri = new AtomicReference<>();

        OAuthSupport.HttpTransport transport = request -> {
            String url = request.uri().toString();
            if ("GET".equals(request.method())
                    && "https://mcp.posthog.test/.well-known/oauth-protected-resource/mcp".equals(url)) {
                return new OAuthSupport.Response(200, """
                        {
                          "resource": "https://mcp.posthog.test/mcp",
                          "authorization_servers": ["https://oauth.posthog.test"],
                          "scopes_supported": ["openid", "group.product_analytics:read", "group.web_analytics:read"]
                        }
                        """);
            }
            if ("GET".equals(request.method())
                    && "https://oauth.posthog.test/.well-known/oauth-authorization-server".equals(url)) {
                return new OAuthSupport.Response(200, """
                        {
                          "issuer": "https://oauth.posthog.test",
                          "authorization_endpoint": "https://oauth.posthog.test/oauth/authorize/",
                          "token_endpoint": "https://oauth.posthog.test/oauth/token/",
                          "registration_endpoint": "https://oauth.posthog.test/oauth/register/",
                          "scopes_supported": ["openid", "ema_issuer:manage"]
                        }
                        """);
            }
            if ("POST".equals(request.method())
                    && "https://oauth.posthog.test/oauth/register/".equals(url)) {
                dcrBody.set(MAPPER.readTree(request.body()));
                return new OAuthSupport.Response(201, """
                        {
                          "client_id": "dcr-client-123",
                          "client_secret": "dcr-secret-456"
                        }
                        """);
            }
            if ("POST".equals(request.method())
                    && "https://oauth.posthog.test/oauth/token/".equals(url)) {
                if (request.body().contains("grant_type=authorization_code")) {
                    tokenRequestBody.set(request.body());
                    return new OAuthSupport.Response(200, """
                            {
                              "access_token": "access-initial",
                              "refresh_token": "refresh-initial",
                              "expires_in": 60
                            }
                            """);
                }
                if (request.body().contains("grant_type=refresh_token")) {
                    refreshTargetUri.set(request.uri());
                    refreshBody.set(request.body());
                    return new OAuthSupport.Response(200, """
                            {
                              "access_token": "access-refreshed",
                              "refresh_token": "refresh-rotated",
                              "expires_in": 3600
                            }
                            """);
                }
            }
            return new OAuthSupport.Response(404, "{}");
        };

        CompletableFuture<Void> browserCallback = new CompletableFuture<>();
        McpServerAuthManager manager = new McpServerAuthManager(
                store, transport, "127.0.0.1", true, uri -> {
                    openedAuthorizeUri.set(uri);
                    CompletableFuture.runAsync(() -> {
                        try {
                            Map<String, String> query = parseQuery(uri.getRawQuery());
                            String redirect = query.get("redirect_uri");
                            String state = query.get("state");
                            URI callback = URI.create(redirect + "?code=auth-code-xyz&state=" + state);
                            HttpClient.newHttpClient().send(
                                    HttpRequest.newBuilder(callback).GET().build(),
                                    HttpResponse.BodyHandlers.discarding());
                            browserCallback.complete(null);
                        } catch (Exception e) {
                            browserCallback.completeExceptionally(e);
                        }
                    });
                });

        PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        ManagedCredential cred = manager.login(
                "posthog", "https://mcp.posthog.test/mcp?readonly=true", null, false, out);
        browserCallback.join();

        assertEquals("access-initial", cred.getAccess());
        assertEquals("https://oauth.posthog.test/oauth/token/", cred.getMetadata("tokenEndpoint"));
        assertEquals("dcr-client-123", cred.getMetadata("clientId"));
        assertEquals("dcr-secret-456", cred.getMetadata("clientSecret"));
        assertEquals("https://mcp.posthog.test/mcp", cred.getMetadata("resource"));

        // Verify RFC 7591 DCR used JSON arrays and exact live redirect_uri matching /authorize.
        JsonNode dcr = dcrBody.get();
        assertNotNull(dcr);
        assertTrue(dcr.path("grant_types").isArray(), "grant_types must be a JSON array per RFC 7591");
        assertEquals("authorization_code", dcr.path("grant_types").get(0).asText());
        assertEquals("refresh_token", dcr.path("grant_types").get(1).asText());
        assertTrue(dcr.path("response_types").isArray(), "response_types must be a JSON array per RFC 7591");
        assertEquals("code", dcr.path("response_types").get(0).asText());

        Map<String, String> authQuery = parseQuery(openedAuthorizeUri.get().getRawQuery());
        String registeredRedirect = dcr.path("redirect_uris").get(0).asText();
        assertEquals(registeredRedirect, authQuery.get("redirect_uri"),
                "DCR redirect_uri must match live /authorize redirect_uri");
        assertTrue(registeredRedirect.startsWith("http://127.0.0.1:")
                && !registeredRedirect.contains(":0/"),
                "DCR redirect_uri must use the bound non-zero callback port: " + registeredRedirect);
        assertEquals("openid group.product_analytics:read group.web_analytics:read",
                authQuery.get("scope"), "PRM scopes_supported must be parsed as array and preferred over AS scopes");
        assertEquals("https://mcp.posthog.test/mcp", authQuery.get("resource"));

        Map<String, String> exchangeFields = parseQuery(tokenRequestBody.get());
        assertEquals(registeredRedirect, exchangeFields.get("redirect_uri"));
        assertEquals("dcr-secret-456", exchangeFields.get("client_secret"));
        assertEquals("https://mcp.posthog.test/mcp", exchangeFields.get("resource"));

        // expires_in was 60s (< 5m refresh skew), so resolveAccessToken must refresh via token_endpoint.
        String refreshedAccess = manager.resolveAccessToken("posthog");
        assertEquals("access-refreshed", refreshedAccess);
        assertEquals(URI.create("https://oauth.posthog.test/oauth/token/"), refreshTargetUri.get(),
                "Token refresh must POST to token_endpoint, never registration_endpoint");
        Map<String, String> refreshFields = parseQuery(refreshBody.get());
        assertEquals("refresh_token", refreshFields.get("grant_type"));
        assertEquals("refresh-initial", refreshFields.get("refresh_token"));
        assertEquals("dcr-client-123", refreshFields.get("client_id"));
        assertEquals("dcr-secret-456", refreshFields.get("client_secret"));
        assertEquals("https://mcp.posthog.test/mcp", refreshFields.get("resource"));
    }

    @Test
    void omitsScopeWhenMetadataDeclaresNoScopesSupported() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth-no-scope.json"));
        AtomicReference<JsonNode> dcrBody = new AtomicReference<>();
        AtomicReference<URI> openedAuthorizeUri = new AtomicReference<>();

        OAuthSupport.HttpTransport transport = request -> {
            String url = request.uri().toString();
            if ("GET".equals(request.method())
                    && "https://mcp.minimal.test/.well-known/oauth-authorization-server".equals(url)) {
                return new OAuthSupport.Response(200, """
                        {
                          "authorization_endpoint": "https://mcp.minimal.test/authorize",
                          "token_endpoint": "https://mcp.minimal.test/token",
                          "registration_endpoint": "https://mcp.minimal.test/register"
                        }
                        """);
            }
            if ("POST".equals(request.method())
                    && "https://mcp.minimal.test/register".equals(url)) {
                dcrBody.set(MAPPER.readTree(request.body()));
                return new OAuthSupport.Response(201, "{\"client_id\":\"minimal-client\"}");
            }
            if ("POST".equals(request.method())
                    && "https://mcp.minimal.test/token".equals(url)) {
                return new OAuthSupport.Response(200, "{\"access_token\":\"tok-min\",\"expires_in\":3600}");
            }
            return new OAuthSupport.Response(404, "{}");
        };

        McpServerAuthManager manager = new McpServerAuthManager(
                store, transport, "127.0.0.1", true, uri -> {
                    openedAuthorizeUri.set(uri);
                    CompletableFuture.runAsync(() -> {
                        try {
                            Map<String, String> query = parseQuery(uri.getRawQuery());
                            URI callback = URI.create(
                                    query.get("redirect_uri") + "?code=c1&state=" + query.get("state"));
                            HttpClient.newHttpClient().send(
                                    HttpRequest.newBuilder(callback).GET().build(),
                                    HttpResponse.BodyHandlers.discarding());
                        } catch (Exception ignored) { }
                    });
                });

        PrintStream out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        manager.login("minimal", "https://mcp.minimal.test/mcp", null, false, out);

        assertFalse(dcrBody.get().has("scope"),
                "Should not invent bogus mcp:read mcp:write scope when server omits scopes_supported");
        assertNull(parseQuery(openedAuthorizeUri.get().getRawQuery()).get("scope"));
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return map;
        for (String pair : raw.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                map.put(URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }
}
