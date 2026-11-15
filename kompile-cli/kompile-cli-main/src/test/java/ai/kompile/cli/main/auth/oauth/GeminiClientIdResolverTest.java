/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth.oauth;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link GeminiClientIdResolver} resolves the Code Assist registration at run time:
 * the oauth-clients store (probe-validated, stale entries purged), gemini-cli's
 * published client, then the user's own prompt. No registration is embedded here —
 * every literal below is structurally fake.
 */
@TemporaryUserHome
class GeminiClientIdResolverTest {
    private static final String PROVIDER = GeminiCodeAssistOAuthFlow.PROVIDER_ID;
    private static final String ID_ENV = GeminiCodeAssistOAuthFlow.CLIENT_ID_ENV;
    private static final String SECRET_ENV = GeminiCodeAssistOAuthFlow.CLIENT_SECRET_ENV;
    private static final String DISPLAY = "Google Gemini";

    private static final String FAKE_ID =
            "1234567890-testtesttesttesttesttest0123.apps.googleusercontent.com";
    private static final String FAKE_SECRET = "GOCSPX-test-secret-0123456789";
    private static final String OTHER_ID =
            "0987654321-otherrrrrrrrrrrrrrrrrrrrrrrrrr0987.apps.googleusercontent.com";
    private static final String OTHER_SECRET = "GOCSPX-other-secret-9876543210";

    @BeforeEach
    void noRegistrationFromTheEnvironment() throws IOException {
        assumeTrue(System.getenv(ID_ENV) == null && System.getenv(SECRET_ENV) == null,
                "a registration in the environment would mask the stored one");
        OAuthClientSettings.create().remove(PROVIDER);
    }

    @Test
    void staleStoredPairIsPurgedAndTheFailureNamesTheRemainingSources() throws IOException {
        OAuthClientSettings.create().put(PROVIDER,
                new OAuthClientSettings.ClientCredentials(FAKE_ID, FAKE_SECRET, null));

        IOException failure = assertThrows(IOException.class, () ->
                resolve(transport(rejectsTokens(), "")));

        assertTrue(failure.getMessage().contains("kompile auth login " + PROVIDER),
                failure.getMessage());
        assertTrue(failure.getMessage().contains("was rejected by Google"),
                failure.getMessage());
        assertFalse(OAuthClientSettings.create().read(PROVIDER) != null
                        && FAKE_ID.equals(OAuthClientSettings.create().read(PROVIDER).clientId()),
                "the stale entry is purged so the next rung self-heals");
    }

    @Test
    void theArtifactPairIsProbedValidatedAndCached() throws IOException {
        GeminiClientIdResolver.Resolved resolved = resolve(transport(
                acceptsPairs(), "const OAUTH_CLIENT_ID = '" + FAKE_ID + "';\n"
                        + "const OAUTH_CLIENT_SECRET = '" + FAKE_SECRET + "';\n"));

        assertEquals(FAKE_ID, resolved.clientId());
        assertEquals(FAKE_SECRET, resolved.clientSecret());
        assertEquals(GeminiClientIdResolver.Source.GEMINI_CLI_ARTIFACT, resolved.source());
        var cached = OAuthClientSettings.create().read(PROVIDER);
        assertNotNull(cached, "a validated pull is cached so later logins work offline");
        assertEquals(FAKE_ID, cached.clientId());
        assertEquals(FAKE_SECRET, cached.clientSecret());
    }

    @Test
    void noExtractionFromABrokenArtifactFallsThroughToTheActionableError() {
        IOException failure = assertThrows(IOException.class, () ->
                resolve(transport(acceptsPairs(), "export const nothing = 'here';\n")));

        assertTrue(failure.getMessage().contains("needs a Google OAuth registration"),
                failure.getMessage());
    }

    @Test
    void thePromptRungPersistsTheAnsweredPair() throws IOException {
        RecordingInteraction interaction = new RecordingInteraction(FAKE_ID, FAKE_SECRET);
        GeminiClientIdResolver.Resolved resolved =
                resolve(transport(acceptsPairs(), ""), interaction);

        assertEquals(FAKE_ID, resolved.clientId());
        assertEquals(GeminiClientIdResolver.Source.PROMPTED, resolved.source());
        var saved = OAuthClientSettings.create().read(PROVIDER);
        assertNotNull(saved, "a validated prompt answer is persisted");
        assertEquals(FAKE_SECRET, saved.clientSecret());
    }

    @Test
    void networkDownKeepsTheStoredPairRatherThanPurgingIt() throws IOException {
        OAuthClientSettings.create().put(PROVIDER,
                new OAuthClientSettings.ClientCredentials(FAKE_ID, FAKE_SECRET, null));

        GeminiClientIdResolver.Resolved resolved = resolve(request -> {
            throw new IOException("no network");
        });

        assertEquals(FAKE_ID, resolved.clientId());
        var saved = OAuthClientSettings.create().read(PROVIDER);
        assertNotNull(saved, "unvalidated does not mean invalid: the entry survives");
    }

    @Test
    void resolveRefreshPinsTheConsentingClientId() throws IOException {
        OAuthClientSettings.create().put(PROVIDER,
                new OAuthClientSettings.ClientCredentials(FAKE_ID, FAKE_SECRET, null));

        GeminiClientIdResolver.Resolved refreshed = refresh(transport(
                acceptsPairs(), "const OAUTH_CLIENT_ID = '" + OTHER_ID + "';\n"
                        + "const OAUTH_CLIENT_SECRET = '" + OTHER_SECRET + "';\n"),
                FAKE_ID);

        assertEquals(FAKE_ID, refreshed.clientId(), "the id the token was granted under stays");
        assertEquals(FAKE_SECRET, refreshed.clientSecret());
    }

    @Test
    void resolveRefreshWithoutThePinnedSecretFailsActionably() throws IOException {
        IOException failure = assertThrows(IOException.class, () ->
                refresh(transport(rejectsTokens(),
                        "const OAUTH_CLIENT_ID = '" + OTHER_ID + "';\n"
                                + "const OAUTH_CLIENT_SECRET = '" + OTHER_SECRET + "';\n"),
                        FAKE_ID));

        assertTrue(failure.getMessage().contains("kompile auth login " + PROVIDER),
                failure.getMessage());
        assertTrue(failure.getMessage().contains(SECRET_ENV), failure.getMessage());
    }

    private GeminiClientIdResolver.Resolved resolve(OAuthSupport.HttpTransport http)
            throws IOException {
        return resolve(http, null);
    }

    private GeminiClientIdResolver.Resolved resolve(OAuthSupport.HttpTransport http,
                                                    OAuthProviderFlow.Interaction interaction)
            throws IOException {
        return new GeminiClientIdResolver(http).resolve(
                ID_ENV, SECRET_ENV, PROVIDER, DISPLAY, interaction);
    }

    private GeminiClientIdResolver.Resolved refresh(OAuthSupport.HttpTransport http,
                                                    String pinnedId) throws IOException {
        return new GeminiClientIdResolver(http).resolveRefresh(
                pinnedId, ID_ENV, SECRET_ENV, PROVIDER, DISPLAY);
    }

    /** 400 = the probe's registered-pair answer; everything else 404. */
    private static OAuthSupport.HttpTransport acceptsPairs() {
        return request ->
                probeQuestion(request, "token")
                        ? new OAuthSupport.Response(400, "{\"error\":\"invalid_request\"}")
                        : new OAuthSupport.Response(404, "");
    }

    /** 401 on every token probe: unregistered id or wrong secret. */
    private static OAuthSupport.HttpTransport rejectsTokens() {
        return request ->
                probeQuestion(request, "token")
                        ? new OAuthSupport.Response(401, "{\"error\":\"invalid_client\"}")
                        : new OAuthSupport.Response(404, "");
    }

    /** A token POST without an authorization code is the registration probe. */
    private static boolean probeQuestion(OAuthSupport.Request request, String what) {
        return request.uri().toString().contains("/" + what)
                && "POST".equals(request.method())
                && !String.valueOf(request.body()).contains("&code=");
    }

    private static OAuthSupport.HttpTransport transport(
            OAuthSupport.HttpTransport probeTransport, String artifactBody) {
        return request -> {
            if (probeQuestion(request, "token")) {
                return probeTransport.send(request);
            }
            if (request.uri().getHost() != null
                    && request.uri().getHost().startsWith("raw.githubusercontent.com")
                    && !artifactBody.isEmpty()) {
                return new OAuthSupport.Response(200, artifactBody);
            }
            return new OAuthSupport.Response(404, "");
        };
    }

    private static final class RecordingInteraction implements OAuthProviderFlow.Interaction {
        private final String clientId;
        private final String clientSecret;

        RecordingInteraction(String clientId, String clientSecret) {
            this.clientId = clientId;
            this.clientSecret = clientSecret;
        }

        public void info(String message) {
        }

        public void authorizationUrl(java.net.URI url, String instructions) {
        }

        public void deviceCode(String userCode, java.net.URI verificationUri,
                               Integer intervalSeconds, Integer expiresInSeconds) {
        }

        public String prompt(String message) throws IOException {
            if (message.contains("client id")) {
                return clientId;
            }
            throw new IOException("unexpected prompt: " + message);
        }

        public String secret(String message) throws IOException {
            return clientSecret;
        }
    }
}
