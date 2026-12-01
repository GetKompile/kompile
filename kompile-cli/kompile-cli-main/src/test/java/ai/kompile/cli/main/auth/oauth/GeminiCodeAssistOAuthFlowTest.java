/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth.oauth;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link GeminiCodeAssistOAuthFlow} resolves its registration at run time — the
 * environment, the {@code oauth-clients.json} store, or gemini-cli's published
 * client (see {@link GeminiClientIdResolver}); Kompile ships no registration.
 */
@TemporaryUserHome
class GeminiCodeAssistOAuthFlowTest {
    private static final OAuthProviderFlow.LoginOptions MANUAL =
            new OAuthProviderFlow.LoginOptions("browser", true, null, null);

    /** A structurally valid but fake registration for the artifact stub. */
    private static final String FAKE_CLIENT_ID =
            "1234567890-testtesttesttesttesttest0123.apps.googleusercontent.com";
    private static final String FAKE_CLIENT_SECRET =
            "GOCSPX-test-secret-0123456789";
    private static final String ARTIFACT_BODY = "export const OAUTH_CLIENT_ID = '"
            + FAKE_CLIENT_ID + "';\nexport const OAUTH_CLIENT_SECRET = '"
            + FAKE_CLIENT_SECRET + "';\n";

    @BeforeEach
    void noRegistrationFromTheEnvironment() throws IOException {
        assumeTrue(System.getenv(GeminiCodeAssistOAuthFlow.CLIENT_ID_ENV) == null
                        && System.getenv(GeminiCodeAssistOAuthFlow.CLIENT_SECRET_ENV) == null,
                "a registration in the environment would mask the stored one");
        OAuthClientSettings.create().remove(GeminiCodeAssistOAuthFlow.PROVIDER_ID);
    }

    @Test
    void withoutAnySourceTheLoginStopsBeforeTheConsentPage() {
        List<OAuthSupport.Request> requests = new ArrayList<>();
        GeminiCodeAssistOAuthFlow flow = new GeminiCodeAssistOAuthFlow(request -> {
            requests.add(request);
            return new OAuthSupport.Response(404, "");
        });
        Interaction interaction = new Interaction(null); // the client-id prompt cancels

        IOException failure = assertThrows(IOException.class, () -> flow.login(MANUAL, interaction));

        assertTrue(failure.getMessage().contains("kompile auth login gemini"), failure.getMessage());
        assertTrue(interaction.authorizationUrls.isEmpty(), "no consent page without a registration");
        assertTrue(requests.stream()
                        .noneMatch(request -> request.uri().getHost() != null
                                && request.uri().getHost().endsWith("accounts.google.com")),
                "the authorization endpoint is never contacted without a registration");
    }

    @Test
    void aRejectedEnteredRegistrationFailsFastAndNamesTheFix() {
        List<OAuthSupport.Request> requests = new ArrayList<>();
        // The artifact rung is empty and the entered pair is unregistered.
        GeminiCodeAssistOAuthFlow flow = new GeminiCodeAssistOAuthFlow(request -> {
            requests.add(request);
            if (isTokenProbe(request)) {
                return new OAuthSupport.Response(401, "{\"error\":\"invalid_client\"}");
            }
            return new OAuthSupport.Response(404, "");
        });
        Interaction interaction = new Interaction(FAKE_CLIENT_ID).withSecret(FAKE_CLIENT_SECRET);

        IOException failure = assertThrows(IOException.class, () -> flow.login(MANUAL, interaction));

        assertTrue(failure.getMessage().contains("was rejected by Google"), failure.getMessage());
        assertTrue(interaction.authorizationUrls.isEmpty(), "a rejected pair opens no consent page");
    }

    @Test
    void theStoredRegistrationIsTheOneSentToGoogle() throws Exception {
        OAuthClientSettings.create().put(GeminiCodeAssistOAuthFlow.PROVIDER_ID,
                new OAuthClientSettings.ClientCredentials("test-client.apps.googleusercontent.com",
                        "test-client-secret", null));
        List<OAuthSupport.Request> requests = new ArrayList<>();
        GeminiCodeAssistOAuthFlow flow = new GeminiCodeAssistOAuthFlow(request -> {
            requests.add(request);
            if (isTokenProbe(request)) {
                // The stored-pair probe: a registered pair missing its code.
                return new OAuthSupport.Response(400, "{\"error\":\"invalid_request\"}");
            }
            if (request.uri().toString().contains("/token")) {
                return new OAuthSupport.Response(200, "{\"access_token\":\"access-1\","
                        + "\"refresh_token\":\"refresh-1\",\"expires_in\":3600}");
            }
            return new OAuthSupport.Response(200, "{\"id\":\"104512345678901234567\",\"email\":\"someone@example.com\"}");
        });
        Interaction interaction = new Interaction("auth-code-1");

        ManagedCredential credential = flow.login(MANUAL, interaction);

        // The Google account id is the login's identity: usage is attributed to it.
        assertEquals("104512345678901234567", credential.getMetadata("subject"));
        assertEquals("someone@example.com", credential.getMetadata("email"));
        assertEquals(1, interaction.authorizationUrls.size());
        assertTrue(interaction.authorizationUrls.get(0).getQuery()
                .contains("client_id=test-client.apps.googleusercontent.com"));
        // Request 0 is the stored-pair probe; request 1 is the code exchange.
        OAuthSupport.Request token = requests.get(1);
        assertTrue(token.uri().toString().contains("/token"), token.uri().toString());
        assertTrue(token.body().contains("client_id=test-client.apps.googleusercontent.com"), token.body());
        assertTrue(token.body().contains("client_secret=test-client-secret"), token.body());
        assertTrue(token.body().contains("code=auth-code-1"), token.body());
        assertEquals("access-1", credential.getAccess());
        assertEquals("test-client.apps.googleusercontent.com", credential.getMetadata("clientId"));
    }

    @Test
    void thePublishedGeminiCliRegistrationIsFetchedValidatedAndCached() throws Exception {
        List<OAuthSupport.Request> requests = new ArrayList<>();
        GeminiCodeAssistOAuthFlow flow = new GeminiCodeAssistOAuthFlow(request -> {
            requests.add(request);
            if (isTokenProbe(request)) {
                return new OAuthSupport.Response(400, "{\"error\":\"invalid_request\"}");
            }
            if (request.method().equals("GET")
                    && request.uri().getHost().startsWith("raw.githubusercontent.com")) {
                return new OAuthSupport.Response(200, ARTIFACT_BODY);
            }
            if (request.uri().toString().contains("/token")) {
                return new OAuthSupport.Response(200, "{\"access_token\":\"access-1\","
                        + "\"refresh_token\":\"refresh-1\",\"expires_in\":3600}");
            }
            return new OAuthSupport.Response(200, "{\"email\":\"someone@example.com\"}");
        });
        Interaction interaction = new Interaction("auth-code-1");

        ManagedCredential credential = flow.login(MANUAL, interaction);

        assertEquals(FAKE_CLIENT_ID, credential.getMetadata("clientId"));
        OAuthClientSettings.ClientCredentials cached = OAuthClientSettings.create()
                .read(GeminiCodeAssistOAuthFlow.PROVIDER_ID);
        assertNotNull(cached, "the fetched registration is cached to the store");
        assertEquals(FAKE_CLIENT_ID, cached.clientId());
        assertEquals(FAKE_CLIENT_SECRET, cached.clientSecret());
    }

    /** The stored-pair/entered-pair probe: a token POST without an authorization code. */
    private static boolean isTokenProbe(OAuthSupport.Request request) {
        return request.uri().toString().contains("/token")
                && request.body() != null
                && request.body().contains("grant_type=authorization_code")
                && !request.body().contains("code=");
    }

    /** Captures the consent URL and answers the manual-code prompt. */
    private static final class Interaction implements OAuthProviderFlow.Interaction {
        final List<URI> authorizationUrls = new ArrayList<>();
        private String secretAnswer;
        private final String clientIdAnswer;
        private final String codeAnswer;

        /** One value may serve both prompts; null cancels the registration prompt. */
        Interaction(String promptAnswer) {
            this.clientIdAnswer = promptAnswer;
            this.codeAnswer = promptAnswer;
        }

        Interaction withSecret(String secret) {
            this.secretAnswer = secret;
            return this;
        }

        @Override
        public void info(String message) {
        }

        @Override
        public void authorizationUrl(URI url, String instructions) {
            authorizationUrls.add(url);
        }

        @Override
        public void deviceCode(String userCode, URI verificationUri,
                               Integer intervalSeconds, Integer expiresInSeconds) {
        }

        @Override
        public String prompt(String message) {
            return message.contains("client id") ? clientIdAnswer : codeAnswer;
        }

        @Override
        public String secret(String message) {
            return secretAnswer;
        }
    }
}
