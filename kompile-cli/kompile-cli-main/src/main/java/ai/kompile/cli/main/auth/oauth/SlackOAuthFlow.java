/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, 2.0.
 */
package ai.kompile.cli.main.auth.oauth;

import ai.kompile.cli.common.auth.ManagedCredential;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Slack OAuth v2 for Kompile-managed local crawls (Slack channels and history).
 *
 * <p>Uses Slack's {@code oauth/v2/authorize} and {@code oauth.v2.access} endpoints with a fixed
 * loopback callback URI ({@code http://127.0.0.1:1456/oauth/callback}, overridable via
 * {@code KOMPILE_SLACK_REDIRECT_URI}). Requires a Slack app client id and secret via
 * {@code KOMPILE_SLACK_CLIENT_ID} / {@code KOMPILE_SLACK_CLIENT_SECRET} or the local
 * {@code oauth-clients.json} store.</p>
 */
public final class SlackOAuthFlow implements OAuthProviderFlow {
    static final String PROVIDER_ID = "slack";
    static final String CLIENT_ID_ENV = "KOMPILE_SLACK_CLIENT_ID";
    static final String CLIENT_SECRET_ENV = "KOMPILE_SLACK_CLIENT_SECRET";
    static final String REDIRECT_URI_ENV = "KOMPILE_SLACK_REDIRECT_URI";
    static final String SCOPES_ENV = "KOMPILE_SLACK_SCOPES";

    private static final String AUTHORIZATION_ENDPOINT =
            "https://slack.com/oauth/v2/authorize";
    private static final String TOKEN_ENDPOINT =
            "https://slack.com/api/oauth.v2.access";
    private static final String REVOKE_ENDPOINT =
            "https://slack.com/api/auth.revoke";
    static final String DEFAULT_SCOPES =
            "channels:history,channels:read,groups:history,groups:read,users:read";

    private final OAuthSupport.HttpTransport http;
    private final String configuredClientId;
    private final String configuredClientSecret;

    public SlackOAuthFlow() {
        this(OAuthSupport.defaultTransport(), null, null);
    }

    SlackOAuthFlow(OAuthSupport.HttpTransport http) {
        this(http, null, null);
    }

    /** Test/distribution hook: pins credentials instead of reading the environment. */
    SlackOAuthFlow(OAuthSupport.HttpTransport http, String clientId, String clientSecret) {
        this.http = http;
        this.configuredClientId = clientId;
        this.configuredClientSecret = clientSecret;
    }

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    @Override
    public String displayName() {
        return "Slack";
    }

    @Override
    public boolean supportsApiKey() {
        return false;
    }

    @Override
    public List<LoginMethod> loginMethods() {
        return List.of(new LoginMethod("browser", "Browser login"));
    }

    @Override
    public String defaultLoginMethod() {
        return "browser";
    }

    @Override
    public ManagedCredential login(LoginOptions options, Interaction interaction)
            throws IOException, InterruptedException {
        if (!"browser".equals(options.methodOr(defaultLoginMethod()))) {
            throw new IOException("Unsupported Slack login method: "
                    + options.methodOr(defaultLoginMethod()));
        }
        String clientId = clientId();
        String clientSecret = clientSecret();

        String state = OAuthSupport.randomState();
        OAuthSupport.CallbackServer callback = null;
        boolean manual = options.manual();
        URI callbackUri = OAuthSupport.resolveFixedRedirectUri(REDIRECT_URI_ENV);
        if (!manual) {
            try {
                callback = OAuthSupport.startFixedCallback(callbackUri, state);
                callbackUri = callback.redirectUri();
            } catch (IOException e) {
                manual = true;
                interaction.info("Could not bind callback listener on " + callbackUri
                        + "; switching to manual code entry.");
            }
        }

        URI authorizeUri = OAuthSupport.uriWithQuery(AUTHORIZATION_ENDPOINT, Map.of(
                "client_id", clientId,
                "redirect_uri", callbackUri.toString(),
                "scope", requestedScopes(),
                "state", state));
        interaction.authorizationUrl(
                authorizeUri,
                manual
                        ? "Complete sign-in, then paste the final redirect URL or authorization code."
                        : "Complete sign-in in your browser; the local callback will finish automatically.");

        try {
            OAuthSupport.AuthorizationInput authorization;
            if (manual) {
                authorization = OAuthSupport.parseAuthorizationInput(
                        interaction.prompt("Paste the authorization code or final redirect URL:"));
                if (authorization.state() != null && !state.equals(authorization.state())) {
                    throw new IOException("OAuth state mismatch");
                }
            } else {
                authorization = callback.await(Duration.ofMinutes(5));
            }
            if (authorization.code() == null || authorization.code().isBlank()) {
                throw new IOException("Slack login returned no authorization code");
            }
            return tokenRequest(Map.of(
                    "client_id", clientId,
                    "client_secret", clientSecret,
                    "code", authorization.code(),
                    "redirect_uri", callbackUri.toString()), null);
        } finally {
            if (callback != null) {
                callback.close();
            }
        }
    }

    @Override
    public ManagedCredential refresh(ManagedCredential credential)
            throws IOException, InterruptedException {
        if (credential.getRefresh() == null || credential.getRefresh().isBlank()) {
            return credential;
        }
        String clientId = credential.getMetadata("clientId");
        if (clientId == null || clientId.isBlank()) {
            clientId = clientId();
        }
        return tokenRequest(Map.of(
                "grant_type", "refresh_token",
                "client_id", clientId,
                "client_secret", clientSecret(),
                "refresh_token", credential.getRefresh()), credential);
    }

    @Override
    public boolean revoke(String accessToken, String refreshToken)
            throws IOException, InterruptedException {
        if (accessToken == null || accessToken.isBlank()) {
            return true;
        }
        http.send(new OAuthSupport.Request(
                "POST",
                URI.create(REVOKE_ENDPOINT),
                Map.of(
                        "Content-Type", "application/x-www-form-urlencoded",
                        "Authorization", "Bearer " + accessToken),
                ""));
        return true;
    }

    @Override
    public RequestAuth toRequestAuth(ManagedCredential credential) {
        return RequestAuth.oauth(
                credential.getAccess(),
                "https://slack.com/api",
                Map.of("Authorization", "Bearer " + credential.getAccess()));
    }

    private ManagedCredential tokenRequest(Map<String, String> fields, ManagedCredential previous)
            throws IOException, InterruptedException {
        OAuthSupport.Response response = http.send(new OAuthSupport.Request(
                "POST",
                URI.create(TOKEN_ENDPOINT),
                Map.of(
                        "Accept", "application/json",
                        "Content-Type", "application/x-www-form-urlencoded"),
                OAuthSupport.form(fields)));
        OAuthSupport.requireSuccess(response, "Slack OAuth token request");
        JsonNode body = OAuthSupport.json(response, "Slack OAuth token request");
        if (!body.path("ok").asBoolean(false)) {
            String error = OAuthSupport.optionalText(body, "error");
            throw new IOException("Slack OAuth token request failed: "
                    + (error == null ? "unknown_error" : error));
        }
        String access = OAuthSupport.requiredText(body, "access_token", "Slack OAuth token request");
        String refresh = OAuthSupport.optionalText(body, "refresh_token");
        if (refresh == null && previous != null) {
            refresh = previous.getRefresh();
        }
        long expires = body.has("expires_in") && body.get("expires_in").asLong(0L) > 0L
                ? OAuthSupport.expiryFromNow(body.get("expires_in").asLong(), 0L)
                : Long.MAX_VALUE;
        Map<String, String> metadata = new LinkedHashMap<>(
                previous == null ? Map.of() : previous.getMetadata());
        metadata.put("clientId", fields.get("client_id"));
        String scope = OAuthSupport.optionalText(body, "scope");
        if (scope != null) {
            metadata.put("scope", scope);
        }
        JsonNode team = body.path("team");
        if (team.isObject()) {
            String teamId = OAuthSupport.optionalText(team, "id");
            String teamName = OAuthSupport.optionalText(team, "name");
            if (teamId != null) metadata.put("teamId", teamId);
            if (teamName != null) metadata.put("teamName", teamName);
        }
        return ManagedCredential.oauth(access, refresh == null ? "" : refresh, expires, metadata);
    }

    private static String requestedScopes() {
        String configured = System.getenv(SCOPES_ENV);
        return configured == null || configured.isBlank() ? DEFAULT_SCOPES : configured.trim();
    }

    private String clientId() throws IOException {
        if (configuredClientId != null && !configuredClientId.isBlank()) {
            return configuredClientId.trim();
        }
        String stored = storedClientField("clientId");
        if (stored != null) {
            return stored;
        }
        String configured = System.getenv(CLIENT_ID_ENV);
        if (configured == null || configured.isBlank()) {
            throw new IOException("Slack OAuth requires a Slack app client id and secret. "
                    + "Run `kompile auth login slack` and follow the prompt, or set "
                    + CLIENT_ID_ENV + " and " + CLIENT_SECRET_ENV
                    + " (api.slack.com/apps > OAuth & Permissions, redirect URI "
                    + OAuthSupport.resolveFixedRedirectUri(REDIRECT_URI_ENV)
                    + "; override with " + REDIRECT_URI_ENV + ").");
        }
        return configured.trim();
    }

    private String clientSecret() throws IOException {
        if (configuredClientSecret != null && !configuredClientSecret.isBlank()) {
            return configuredClientSecret.trim();
        }
        String stored = storedClientField("clientSecret");
        if (stored != null) {
            return stored;
        }
        String configured = System.getenv(CLIENT_SECRET_ENV);
        if (configured == null || configured.isBlank()) {
            throw new IOException("Slack OAuth requires the Slack app client secret. "
                    + "Run `kompile auth login slack` and follow the prompt, or set "
                    + CLIENT_SECRET_ENV + " (api.slack.com/apps > Basic Information > Client Secret).");
        }
        return configured.trim();
    }

    String storedClientField(String field) {
        try {
            OAuthClientSettings.ClientCredentials credentials =
                    OAuthClientSettings.create().read(PROVIDER_ID);
            if (credentials == null) {
                return null;
            }
            return switch (field) {
                case "clientId" -> credentials.clientId();
                case "clientSecret" -> credentials.clientSecret();
                case "tenantId" -> credentials.tenantId();
                default -> null;
            };
        } catch (IOException unreadable) {
            return null;
        }
    }
}
