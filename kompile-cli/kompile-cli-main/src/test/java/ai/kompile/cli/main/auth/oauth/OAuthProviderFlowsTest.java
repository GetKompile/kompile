package ai.kompile.cli.main.auth.oauth;

import ai.kompile.cli.common.auth.ManagedCredential;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class OAuthProviderFlowsTest {
    private static final OAuthProviderFlow.LoginOptions MANUAL_BROWSER =
            new OAuthProviderFlow.LoginOptions("browser", true, null, null);

    @TempDir
    Path tempDir;

    @Test
    void openAiCodexBrowserPkceExchangesCodeAndExtractsAccount() throws Exception {
        QueueTransport transport = new QueueTransport(json(200, """
                {"access_token":"%s","refresh_token":"refresh","expires_in":3600}
                """.formatted(openAiJwt("account-123"))));
        TestInteraction interaction = new TestInteraction("manual-code");
        OpenAiCodexOAuthFlow flow = new OpenAiCodexOAuthFlow(transport, immediatePoller(), "test-client");

        ManagedCredential credential = flow.login(MANUAL_BROWSER, interaction);

        assertEquals("account-123", credential.getMetadata("accountId"));
        assertTrue(interaction.authorizationUri.toString().contains("code_challenge="));
        assertTrue(transport.requests.get(0).body().contains("code=manual-code"));
        OAuthProviderFlow.RequestAuth auth = flow.toRequestAuth(credential);
        assertEquals("account-123", auth.headers().get("chatgpt-account-id"));
        assertEquals("https://chatgpt.com/backend-api", auth.baseUrl());
    }

    @Test
    void openAiCodexDeviceFlowPollsAndExchangesDeviceAuthorization() throws Exception {
        QueueTransport transport = new QueueTransport(
                json(200, """
                        {"device_auth_id":"device-id","user_code":"USER-CODE","interval":0}
                        """),
                json(403, "{}"),
                json(200, """
                        {"authorization_code":"authorization-code","code_verifier":"server-verifier"}
                        """),
                json(200, """
                        {"access_token":"%s","refresh_token":"refresh","expires_in":3600}
                        """.formatted(openAiJwt("account-device"))));
        TestInteraction interaction = new TestInteraction(null);
        OpenAiCodexOAuthFlow flow = new OpenAiCodexOAuthFlow(transport, immediatePoller(), "test-client");

        ManagedCredential credential = flow.login(
                new OAuthProviderFlow.LoginOptions("device", false, null, null),
                interaction);

        assertEquals("USER-CODE", interaction.deviceUserCode);
        assertEquals("account-device", credential.getMetadata("accountId"));
        assertEquals(4, transport.requests.size());
        assertTrue(transport.requests.get(3).body().contains("server-verifier"));
    }

    @Test
    void anthropicOauthIsTheClaudeCodeSetupTokenWhileItsApiKeyStaysManaged() {
        // Anthropic's OAuth is the Claude Code setup-token flow, stored under its own
        // claude-code provider, so the anthropic id stays the API-key route's alone.
        OAuthProviderRegistry registry = new OAuthProviderRegistry();
        assertTrue(registry.find("anthropic").isEmpty());
        assertEquals(ClaudeCodeOAuthFlow.PROVIDER_ID, registry.oauthProviderForVendor("anthropic").orElseThrow());
        assertFalse(registry.isOAuthOnly("anthropic"));
        // The API-key route is unchanged.
        assertTrue(registry.supportsApiKey("anthropic"));
        // Every other flow keeps its managed OAuth.
        assertEquals("openai-codex", registry.oauthProviderForVendor("openai").orElseThrow());

        try (var in = OAuthProviderFlow.class.getClassLoader().getResourceAsStream(
                "META-INF/services/" + OAuthProviderFlow.class.getName())) {
            assertNotNull(in, "missing OAuthProviderFlow service registration");
            String registration = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertFalse(registration.contains("AnthropicOAuthFlow"),
                    "stale AnthropicOAuthFlow registration would break ServiceLoader");
        } catch (IOException e) {
            throw new AssertionError("unreadable OAuthProviderFlow service registration", e);
        }
    }

    @Test
    void githubCopilotDeviceFlowSupportsEnterpriseAndDerivesProxyBaseUrl() throws Exception {
        long expiresAt = System.currentTimeMillis() / 1000L + 3600L;
        QueueTransport transport = new QueueTransport(
                // The configured client id is validated against the device endpoint
                // before the pairing starts (a rejected id never opens a browser).
                json(200, deviceJson("PROBE")),
                json(200, deviceJson("GITHUB-CODE")),
                json(200, """
                        {"access_token":"github-access"}
                        """),
                json(200, """
                        {"token":"tid=x;proxy-ep=proxy.enterprise.example.test;exp=y",
                         "expires_at":%d}
                        """.formatted(expiresAt)),
                githubUser());
        TestInteraction interaction = new TestInteraction(null);
        GitHubCopilotOAuthFlow flow = new GitHubCopilotOAuthFlow(transport, immediatePoller(), "test-client");

        ManagedCredential credential = flow.login(
                new OAuthProviderFlow.LoginOptions(
                        "device", false, "github.example.test", null),
                interaction);
        OAuthProviderFlow.RequestAuth auth = flow.toRequestAuth(credential);

        assertEquals("github.example.test", credential.getMetadata("enterpriseDomain"));
        assertEquals("https://api.enterprise.example.test", auth.baseUrl());
        assertEquals("vscode-chat", auth.headers().get("Copilot-Integration-Id"));
        assertEquals("GITHUB-CODE", interaction.deviceUserCode);
        assertTrue(transport.requests.get(1).body().contains("client_id=test-client"));
        assertEquals("https://api.github.example.test/copilot_internal/v2/token",
                transport.requests.get(3).uri().toString());
        // The sign-in records the GitHub account it belongs to: the numeric id stays the
        // same across the half-hourly Copilot token re-issues; the login is for display.
        assertEquals("https://api.github.example.test/user", transport.requests.get(4).uri().toString());
        assertEquals("Bearer github-access", transport.requests.get(4).headers().get("Authorization"));
        assertEquals("583231", credential.getMetadata("accountId"));
        assertEquals("octocat", credential.getMetadata("login"));
    }

    @Test
    void xaiDeviceFlowStoresRefreshableSubscriptionToken() throws Exception {
        QueueTransport transport = new QueueTransport(
                json(200, """
                        {"device_code":"device","user_code":"XAI-CODE",
                         "verification_uri":"https://auth.x.ai/device",
                         "interval":1,"expires_in":600}
                        """),
                json(200, """
                        {"access_token":"xai-access","refresh_token":"xai-refresh","expires_in":3600}
                        """));
        TestInteraction interaction = new TestInteraction(null);
        XaiOAuthFlow flow = new XaiOAuthFlow(transport, immediatePoller(), "test-client");

        ManagedCredential credential = flow.login(
                new OAuthProviderFlow.LoginOptions("device", false, null, null),
                interaction);

        assertEquals("xai-refresh", credential.getRefresh());
        assertEquals("https://api.x.ai/v1", flow.toRequestAuth(credential).baseUrl());
        assertEquals("XAI-CODE", interaction.deviceUserCode);
    }

    @Test
    void refreshPreservesExistingRefreshTokenWhenProviderDoesNotRotateIt() throws Exception {
        QueueTransport openAiTransport = new QueueTransport(json(200, """
                {"access_token":"%s","expires_in":3600}
                """.formatted(openAiJwt("refreshed-account"))));
        OpenAiCodexOAuthFlow openAi = new OpenAiCodexOAuthFlow(openAiTransport, immediatePoller(), "test-client");
        ManagedCredential openAiRefreshed = openAi.refresh(ManagedCredential.oauth(
                "old-openai-access",
                "old-openai-refresh",
                1L,
                Map.of("accountId", "old-account")));
        assertEquals("old-openai-refresh", openAiRefreshed.getRefresh());

        // A credential stored before it named its account looks the account up once, on refresh.
        QueueTransport radiusTransport = new QueueTransport(json(200, """
                {"access_token":"new-radius-access","expires_in":3600}
                """), json(200, """
                {"ok":true,"actor":{"principal_id":"prn_7","principal_kind":"user","features":[]},
                 "organization":{"id":"org_42","name":"Acme","slug":null,"role":"owner"},"scopes":[]}
                """));
        RadiusOAuthFlow radius = new RadiusOAuthFlow(radiusTransport, immediatePoller(), "test-client");
        ManagedCredential radiusRefreshed = radius.refresh(ManagedCredential.oauth(
                "old-radius-access",
                "old-radius-refresh",
                1L,
                Map.of("gateway", "https://radius.test")));
        assertEquals("old-radius-refresh", radiusRefreshed.getRefresh());
        assertEquals("https://radius.test", radiusRefreshed.getMetadata("gateway"));
        assertEquals("https://radius.test/v1/context", radiusTransport.requests.get(1).uri().toString());
        assertEquals("Bearer new-radius-access", radiusTransport.requests.get(1).headers().get("Authorization"));
        assertEquals("org_42", radiusRefreshed.getMetadata("accountId"));
        assertEquals("prn_7", radiusRefreshed.getMetadata("subject"));
        // Once it names one, a refresh keeps it: one token request, no lookup.
        QueueTransport second = new QueueTransport(json(200, """
                {"access_token":"newer-radius-access","expires_in":3600}
                """));
        ManagedCredential again = new RadiusOAuthFlow(second, immediatePoller(), "test-client").refresh(radiusRefreshed);
        assertEquals(1, second.requests.size());
        assertEquals("org_42", again.getMetadata("accountId"));
        assertEquals("prn_7", again.getMetadata("subject"));
    }

    @Test
    void openRouterBrowserPkceStoresPermanentOauthMintedKey() throws Exception {
        QueueTransport transport = new QueueTransport(json(200, """
                {"key":"openrouter-key"}
                """));
        TestInteraction interaction = new TestInteraction(
                "http://127.0.0.1/callback?code=openrouter-code");
        OpenRouterOAuthFlow flow = new OpenRouterOAuthFlow(transport);

        ManagedCredential credential = flow.login(MANUAL_BROWSER, interaction);

        assertEquals("openrouter-key", credential.getAccess());
        assertEquals("", credential.getRefresh());
        assertEquals(Long.MAX_VALUE, credential.getExpires());
        assertTrue(interaction.authorizationUri.toString().contains("callback_url="));
    }

    @Test
    void radiusBrowserFlowDiscoversEndpointAndStoresGatewayMetadata() throws Exception {
        QueueTransport transport = new QueueTransport(
                json(200, """
                        {"authorizationEndpoint":"https://login.radius.test/authorize"}
                        """),
                json(200, """
                        {"access_token":"radius-access","refresh_token":"radius-refresh",
                         "expires_in":3600,"scope":"gateway offline_access"}
                        """),
                // The context lookup is best effort: a failure leaves the login unattributed, not failed.
                json(403, """
                        {"ok":false,"error":"forbidden"}
                        """));
        TestInteraction interaction = new TestInteraction("radius-code");
        RadiusOAuthFlow flow = new RadiusOAuthFlow(transport, immediatePoller(), "test-client");

        ManagedCredential credential = flow.login(
                new OAuthProviderFlow.LoginOptions(
                        "browser", true, null, "https://radius.test/"),
                interaction);

        assertEquals("https://radius.test", credential.getMetadata("gateway"));
        assertNull(credential.getMetadata("accountId"));
        assertTrue(interaction.authorizationUri.toString().startsWith(
                "https://login.radius.test/authorize"));
        assertEquals("https://radius.test", flow.toRequestAuth(credential).baseUrl());
    }

    @Test
    void googleLoginFailureIncludesConsentScreenScopeHint() {
        // A consent-time failure (e.g. Google's "Error 400: invalid_request" page) never
        // yields a code; the error must tell the user which console settings to fix.
        TestInteraction interaction = new TestInteraction(
                "http://127.0.0.1:1456/oauth/callback?error=invalid_request&error_description=nope");
        GoogleOAuthFlow flow = new GoogleOAuthFlow(request -> {
            throw new AssertionError("no HTTP without an authorization code");
        }, "test-client");

        IOException error = assertThrows(IOException.class,
                () -> flow.login(MANUAL_BROWSER, interaction));

        assertTrue(error.getMessage().contains("consent screen"));
        assertTrue(error.getMessage().contains("KOMPILE_GOOGLE_SCOPES"));
    }

    @Test
    void googleBrowserPkceStoresRefreshTokenAndClientMetadata() throws Exception {
        QueueTransport transport = new QueueTransport(json(200, """
                {"access_token":"ya29.google-access","refresh_token":"1//google-refresh",
                 "expires_in":3600,"scope":"https://www.googleapis.com/auth/gmail.readonly"}
                """));
        TestInteraction interaction = new TestInteraction("google-code");
        GoogleOAuthFlow flow = new GoogleOAuthFlow(transport, "test-client");

        ManagedCredential credential = flow.login(MANUAL_BROWSER, interaction);

        assertEquals("1//google-refresh", credential.getRefresh());
        assertTrue(interaction.authorizationUri.toString().contains("access_type=offline"));
        assertTrue(interaction.authorizationUri.toString().contains("prompt=consent"));
        assertTrue(transport.requests.get(0).body().contains("code=google-code"));
        assertTrue(transport.requests.get(0).body().contains("code_verifier="));
        assertEquals("test-client", credential.getMetadata("clientId"));
        assertEquals("ya29.google-access", flow.toRequestAuth(credential).token());
    }

    @Test
    void googleRefreshOmitsRedirectAndKeepsClientMetadata() throws Exception {
        QueueTransport transport = new QueueTransport(json(200, """
                {"access_token":"ya29.new-access","refresh_token":"1//rotated",
                 "expires_in":3600}
                """));
        GoogleOAuthFlow flow = new GoogleOAuthFlow(transport, "test-client");

        ManagedCredential refreshed = flow.refresh(ManagedCredential.oauth(
                "ya29.old", "1//old-refresh", 1L));

        assertEquals("1//rotated", refreshed.getRefresh());
        String body = transport.requests.get(0).body();
        assertTrue(body.contains("grant_type=refresh_token"));
        assertFalse(body.contains("redirect_uri="));
        assertEquals("test-client", refreshed.getMetadata("clientId"));
    }

    @Test
    void googleBrowserPkceAndRefreshSendClientSecretWhenConfigured() throws Exception {
        QueueTransport transport = new QueueTransport(
                json(200, """
                        {"access_token":"ya29.google-access","refresh_token":"1//google-refresh",
                         "expires_in":3600,"scope":"https://www.googleapis.com/auth/drive.readonly"}
                        """),
                json(200, """
                        {"access_token":"ya29.google-refreshed","expires_in":3600}
                        """));
        GoogleOAuthFlow flow = new GoogleOAuthFlow(transport, "test-client", "synthetic-google-client-secret");

        ManagedCredential credential = flow.login(MANUAL_BROWSER, new TestInteraction("google-code"));
        String exchangeBody = transport.requests.get(0).body();
        assertTrue(exchangeBody.contains("client_id=test-client"));
        assertTrue(exchangeBody.contains("client_secret=synthetic-google-client-secret"));

        ManagedCredential refreshed = flow.refresh(credential);
        String refreshBody = transport.requests.get(1).body();
        assertTrue(refreshBody.contains("grant_type=refresh_token"));
        assertTrue(refreshBody.contains("client_secret=synthetic-google-client-secret"));
        assertEquals("ya29.google-refreshed", refreshed.getAccess());
    }

    @Test
    void googleMissingClientSecretErrorExplainsHowToSaveSecret() {
        QueueTransport transport = new QueueTransport(json(400, """
                {"error":"invalid_request","error_description":"client_secret is missing."}
                """));
        GoogleOAuthFlow flow = new GoogleOAuthFlow(transport, "test-client");

        IOException error = assertThrows(IOException.class,
                () -> flow.login(MANUAL_BROWSER, new TestInteraction("google-code")));
        assertTrue(error.getMessage().contains("Client Secret"));
        assertTrue(error.getMessage().contains("Kompile Integrations"));
    }

    @Test
    void googleLoginRequiresConfiguredClientId() throws Throwable {
        withoutConfiguredClients("KOMPILE_GOOGLE_CLIENT_ID", () -> {
            GoogleOAuthFlow flow = new GoogleOAuthFlow(request -> {
                throw new AssertionError("no HTTP before client id exists");
            }, null);

            IOException error = assertThrows(IOException.class,
                    () -> flow.login(MANUAL_BROWSER, new TestInteraction("code")));
            assertTrue(error.getMessage().contains("KOMPILE_GOOGLE_CLIENT_ID"));
        });
    }

    @Test
    void microsoftDeviceFlowStoresTenantAndClientMetadata() throws Exception {
        QueueTransport transport = new QueueTransport(
                json(200, """
                        {"device_code":"ms-device","user_code":"MS-CODE",
                         "verification_uri":"https://microsoft.com/devicelogin",
                         "interval":1,"expires_in":600}
                        """),
                json(200, """
                        {"access_token":"ms-access","refresh_token":"ms-refresh",
                         "expires_in":3600}
                        """));
        TestInteraction interaction = new TestInteraction(null);
        MicrosoftOAuthFlow flow = new MicrosoftOAuthFlow(transport, immediatePoller(), "ms-client");

        ManagedCredential credential = flow.login(
                new OAuthProviderFlow.LoginOptions("device", false, null, null),
                interaction);

        assertEquals("MS-CODE", interaction.deviceUserCode);
        assertEquals("ms-refresh", credential.getRefresh());
        assertEquals("ms-client", credential.getMetadata("clientId"));
        assertEquals("common", credential.getMetadata("tenant"));
        assertTrue(transport.requests.get(0).uri().toString().contains("/common/"));
        assertEquals("ms-access", flow.toRequestAuth(credential).token());
    }

    @Test
    void microsoftBrowserUsesEnterpriseTenantOption() throws Exception {
        QueueTransport transport = new QueueTransport(json(200, """
                {"access_token":"ms-access","refresh_token":"ms-refresh","expires_in":3600}
                """));
        TestInteraction interaction = new TestInteraction("ms-code");
        MicrosoftOAuthFlow flow = new MicrosoftOAuthFlow(transport, immediatePoller(), "ms-client");

        flow.login(new OAuthProviderFlow.LoginOptions(
                "browser", true, "contoso.onmicrosoft.com", null), interaction);

        assertTrue(interaction.authorizationUri.toString()
                .startsWith("https://login.microsoftonline.com/contoso.onmicrosoft.com/"));
    }

    @Test
    void radiusDeviceFlowHandlesPendingThenCompletes() throws Exception {
        QueueTransport transport = new QueueTransport(
                json(200, """
                        {"device_code":"radius-device","user_code":"RADIUS-CODE",
                         "verification_uri":"https://radius.test/device",
                         "interval":1,"expires_in":600}
                        """),
                json(400, """
                        {"error":"authorization_pending"}
                        """),
                json(200, """
                        {"access_token":"radius-access","refresh_token":"radius-refresh",
                         "expires_in":3600}
                        """),
                json(200, """
                        {"ok":true,"actor":{"principal_id":"prn_svc","principal_kind":"service_account","features":[]},
                         "organization":{"id":"org_9","name":"Ops","slug":"ops","role":"member"},"scopes":[]}
                        """));
        TestInteraction interaction = new TestInteraction(null);
        RadiusOAuthFlow flow = new RadiusOAuthFlow(transport, immediatePoller(), "test-client");

        ManagedCredential credential = flow.login(
                new OAuthProviderFlow.LoginOptions(
                        "device", false, null, "https://radius.test"),
                interaction);

        assertEquals("radius-access", credential.getAccess());
        assertEquals("RADIUS-CODE", interaction.deviceUserCode);
        assertEquals(4, transport.requests.size());
        assertEquals("org_9", credential.getMetadata("accountId"));
        assertEquals("prn_svc", credential.getMetadata("subject"));
    }

    @Test
    void notionBrowserFlowExchangesCodeForNonExpiringIntegrationToken() throws Exception {
        QueueTransport transport = new QueueTransport(json(200, """
                {"access_token":"ntn_notion-token","token_type":"bearer",
                 "workspace_id":"ws-123","workspace_name":"Acme"}
                """));
        TestInteraction interaction = new TestInteraction("notion-code");
        NotionOAuthFlow flow = new NotionOAuthFlow(transport, "notion-client", "notion-secret");

        ManagedCredential credential = flow.login(MANUAL_BROWSER, interaction);

        assertEquals("ntn_notion-token", credential.getAccess());
        assertEquals("", credential.getRefresh());
        assertEquals(Long.MAX_VALUE, credential.getExpires());
        assertEquals("ws-123", credential.getMetadata("workspaceId"));
        String request = transport.requests.get(0).body();
        assertTrue(request.contains("notion-code"));
        assertEquals("Basic bm90aW9uLWNsaWVudDpub3Rpb24tc2VjcmV0",
                transport.requests.get(0).headers().get("Authorization"));
        assertEquals("https://api.notion.com/v1", flow.toRequestAuth(credential).baseUrl());
    }

    @Test
    void notionLoginRequiresClientCredentials() throws Throwable {
        withoutConfiguredClients("KOMPILE_NOTION_CLIENT_ID", () -> {
            NotionOAuthFlow flow = new NotionOAuthFlow(request -> {
                throw new AssertionError("no HTTP before credentials exist");
            }, null, null);

            IOException error = assertThrows(IOException.class,
                    () -> flow.login(MANUAL_BROWSER, new TestInteraction("code")));
            assertTrue(error.getMessage().contains("KOMPILE_NOTION_CLIENT_ID"));
        });
    }

    @Test
    void redditBrowserFlowStoresRefreshableTokenWithBasicAuth() throws Exception {
        QueueTransport transport = new QueueTransport(json(200, """
                {"access_token":"reddit-access","refresh_token":"reddit-refresh",
                 "expires_in":3600,"scope":"identity read"}
                """));
        TestInteraction interaction = new TestInteraction("reddit-code");
        RedditOAuthFlow flow = new RedditOAuthFlow(transport, "reddit-client", "reddit-secret");

        ManagedCredential credential = flow.login(MANUAL_BROWSER, interaction);

        assertEquals("reddit-refresh", credential.getRefresh());
        assertTrue(interaction.authorizationUri.toString().contains("duration=permanent"));
        assertTrue(interaction.authorizationUri.toString().contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A1456%2Foauth%2Fcallback"));
        assertEquals("Basic cmVkZGl0LWNsaWVudDpyZWRkaXQtc2VjcmV0",
                transport.requests.get(0).headers().get("Authorization"));
        assertEquals(RedditOAuthFlow.USER_AGENT,
                transport.requests.get(0).headers().get("User-Agent"));

        QueueTransport refreshTransport = new QueueTransport(json(200, """
                {"access_token":"reddit-new","refresh_token":"reddit-refresh",
                 "expires_in":3600}
                """));
        ManagedCredential refreshed = new RedditOAuthFlow(
                refreshTransport, "reddit-client", "reddit-secret").refresh(credential);
        assertTrue(refreshTransport.requests.get(0).body().contains("grant_type=refresh_token"));
        assertEquals(RedditOAuthFlow.USER_AGENT,
                refreshTransport.requests.get(0).headers().get("User-Agent"));
        assertEquals("reddit-new", refreshed.getAccess());
    }

    @Test
    void slackBrowserFlowExchangesCodeForBotTokenAndStoresTeamMetadata() throws Exception {
        QueueTransport transport = new QueueTransport(json(200, """
                {"ok":true,"access_token":"xoxb-slack-token","scope":"channels:read,users:read",
                 "team":{"id":"T123","name":"Acme"}}
                """));
        TestInteraction interaction = new TestInteraction("slack-code");
        SlackOAuthFlow flow = new SlackOAuthFlow(transport, "slack-client", "slack-secret");

        ManagedCredential credential = flow.login(MANUAL_BROWSER, interaction);

        assertEquals("xoxb-slack-token", credential.getAccess());
        assertEquals("T123", credential.getMetadata("teamId"));
        assertEquals("Acme", credential.getMetadata("teamName"));
        assertEquals("slack-client", credential.getMetadata("clientId"));
        assertTrue(interaction.authorizationUri.toString().contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A1456%2Foauth%2Fcallback"));
        assertEquals("https://slack.com/api", flow.toRequestAuth(credential).baseUrl());
    }

    @Test
    void googleAndMicrosoftDefaultScopesCoverDocsCalendarAndPureGraph() {
        assertTrue(GoogleOAuthFlow.DEFAULT_SCOPES.contains("documents.readonly"));
        assertTrue(GoogleOAuthFlow.DEFAULT_SCOPES.contains("calendar.readonly"));
        assertTrue(MicrosoftOAuthFlow.DEFAULT_SCOPES.contains("Files.Read"));
        assertTrue(MicrosoftOAuthFlow.DEFAULT_SCOPES.contains("Sites.Read.All"));
        assertFalse(MicrosoftOAuthFlow.DEFAULT_SCOPES.contains("outlook.office365.com"),
                "Microsoft Entra v2 default scopes must not mix Graph and Outlook resources");
    }

    @Test
    void atlassianBrowserFlowResolvesCloudIdAndStoresClientMetadata() throws Exception {
        QueueTransport transport = new QueueTransport(
                json(200, """
                        {"access_token":"atlas-access","refresh_token":"atlas-refresh",
                         "expires_in":3600,"scope":"read:jira-work offline_access"}
                        """),
                json(200, """
                        [{"id":"cloud-1","name":"acme.atlassian.net","scopes":[]}]
                        """));
        TestInteraction interaction = new TestInteraction("atlassian-code");
        AtlassianOAuthFlow flow = new AtlassianOAuthFlow(transport, "atlas-client", "atlas-secret");

        ManagedCredential credential = flow.login(MANUAL_BROWSER, interaction);

        assertEquals("atlas-refresh", credential.getRefresh());
        assertEquals("atlas-client", credential.getMetadata("clientId"));
        assertEquals("cloud-1", credential.getMetadata("cloudId"));
        assertEquals("acme.atlassian.net", credential.getMetadata("cloudName"));
        assertTrue(transport.requests.get(1).headers().get("Authorization")
                .endsWith("atlas-access"));
        assertEquals("https://api.atlassian.com", flow.toRequestAuth(credential).baseUrl());
    }

    @Test
    void atlassianLoginRequiresClientCredentials() throws Throwable {
        withoutConfiguredClients("KOMPILE_ATLASSIAN_CLIENT_ID", () -> {
            AtlassianOAuthFlow flow = new AtlassianOAuthFlow(request -> {
                throw new AssertionError("no HTTP before credentials exist");
            }, null, null);

            IOException error = assertThrows(IOException.class,
                    () -> flow.login(MANUAL_BROWSER, new TestInteraction("code")));
            assertTrue(error.getMessage().contains("KOMPILE_ATLASSIAN_CLIENT_ID"));
        });
    }

    @Test
    void openAiCodexLoginAndRefreshUseDefaultPublicClientIdWithoutPrompting() throws Throwable {
        withoutConfiguredClients(OpenAiCodexOAuthFlow.CLIENT_ID_ENV, () -> {
            QueueTransport transport = new QueueTransport(
                    json(200, """
                            {"device_auth_id":"device-id","user_code":"USER-CODE","interval":0}
                            """),
                    json(200, """
                            {"authorization_code":"authorization-code","code_verifier":"server-verifier"}
                            """),
                    json(200, """
                            {"access_token":"%s","refresh_token":"refresh-1","expires_in":3600}
                            """.formatted(openAiJwt("account-default"))),
                    json(200, """
                            {"access_token":"%s","refresh_token":"refresh-2","expires_in":3600}
                            """.formatted(openAiJwt("account-default"))));
            OAuthProviderFlow.Interaction noPromptInteraction = new OAuthProviderFlow.Interaction() {
                @Override
                public void info(String message) {
                }

                @Override
                public void authorizationUrl(URI url, String instructions) {
                }

                @Override
                public void deviceCode(String userCode, URI verificationUri, Integer intervalSeconds, Integer timeoutSeconds) {
                }

                @Override
                public String prompt(String label) {
                    throw new AssertionError("OpenAI Codex must not prompt for a client id: " + label);
                }
            };
            OpenAiCodexOAuthFlow flow = new OpenAiCodexOAuthFlow(transport, immediatePoller(), null);

            ManagedCredential credential = flow.login(
                    new OAuthProviderFlow.LoginOptions("device", false, null, null),
                    noPromptInteraction);
            assertEquals("account-default", credential.getMetadata("accountId"));
            assertTrue(transport.requests.get(0).body().contains(OpenAiCodexOAuthFlow.DEFAULT_CLIENT_ID),
                    transport.requests.get(0).body());
            assertTrue(transport.requests.get(2).body().contains("client_id=" + OpenAiCodexOAuthFlow.DEFAULT_CLIENT_ID),
                    transport.requests.get(2).body());

            ManagedCredential refreshed = flow.refresh(credential);
            assertEquals("refresh-2", refreshed.getRefresh());
            assertTrue(transport.requests.get(3).body().contains("client_id=" + OpenAiCodexOAuthFlow.DEFAULT_CLIENT_ID),
                    transport.requests.get(3).body());
        });
    }

    @Test
    void publicClientFlowsRequireAConfiguredClientId() throws Throwable {
        OAuthSupport.HttpTransport noHttp = request -> {
            throw new AssertionError("no HTTP before a client id exists");
        };
        Map<String, OAuthProviderFlow> flows = Map.of(
                XaiOAuthFlow.CLIENT_ID_ENV, new XaiOAuthFlow(noHttp, immediatePoller(), null),
                RadiusOAuthFlow.CLIENT_ID_ENV, new RadiusOAuthFlow(noHttp, immediatePoller(), null));
        for (Map.Entry<String, OAuthProviderFlow> entry : flows.entrySet()) {
            withoutConfiguredClients(entry.getKey(), () -> {
                // An interaction that answers nothing still cancels: prompting is
                // an offer, never a silent skip of the registration requirement.
                IOException error = assertThrows(IOException.class, () -> entry.getValue().login(
                        new OAuthProviderFlow.LoginOptions("device", false, null, null),
                        new TestInteraction(null)));
                assertTrue(error.getMessage().contains(entry.getKey()), error.getMessage());
            });
        }
        // Copilot resolves its id at run time (the store, the environment, GitHub's
        // own published client, the documented default), so an unreachable network
        // degrades into the actionable message instead of a transport assertion.
        GitHubCopilotOAuthFlow copilot = new GitHubCopilotOAuthFlow(request -> {
            throw new IOException("artifact fetch unavailable");
        }, immediatePoller(), null);
        withoutConfiguredClients(GitHubCopilotOAuthFlow.CLIENT_ID_ENV, () -> {
            IOException error = assertThrows(IOException.class, () -> copilot.login(
                    new OAuthProviderFlow.LoginOptions("device", false, null, null),
                    new TestInteraction(null)));
            assertTrue(error.getMessage().contains(GitHubCopilotOAuthFlow.CLIENT_ID_ENV),
                    error.getMessage());
            assertTrue(error.getMessage().contains("published GitHub client"), error.getMessage());
        });
    }

    /**
     * The wizard-driven Copilot login: with nothing configured, the client id is
     * pulled from GitHub's own published client, validated against the device
     * endpoint before the pairing opens, and cached so the SECOND login — and every
     * token refresh — resolves silently.
     */
    @Test
    void copilotLoginPullsAndCachesTheClientFromGitHubOwnPublishedClient() throws Throwable {
        withoutConfiguredClients(GitHubCopilotOAuthFlow.CLIENT_ID_ENV, () -> {
            QueueTransport transport = new QueueTransport(
                    json(200, "var app={id:\"Iv1.b507a08c87ecfe98\"};"),
                    json(200, deviceJson("PROBE")),
                    json(200, deviceJson("COPILOT-CODE")),
                    json(200, "{\"access_token\":\"gh-token\",\"refresh_token\":\"gh-refresh\"}"),
                    json(200, copilotExchange()), githubUser());
            GitHubCopilotOAuthFlow flow = new GitHubCopilotOAuthFlow(transport, immediatePoller(), null);

            flow.login(new OAuthProviderFlow.LoginOptions("device", false, null, null),
                    new TestInteraction(null));

            assertTrue(transport.requests.get(0).uri().toString()
                            .startsWith("https://raw.githubusercontent.com/github/copilot.vim/"),
                    transport.requests.get(0).uri().toString());
            // The pulled id was probed before the pairing…
            assertTrue(transport.requests.get(1).body().contains("client_id=Iv1.b507a08c87ecfe98"),
                    transport.requests.get(1).body());
            // …rode the pairing…
            assertTrue(transport.requests.get(2).body().contains("client_id=Iv1.b507a08c87ecfe98"),
                    transport.requests.get(2).body());
            // …and was cached, so a second login resolves silently (no artifact fetch).
            assertEquals("Iv1.b507a08c87ecfe98", OAuthClientSettings.create()
                    .read(GitHubCopilotOAuthFlow.PROVIDER_ID).clientId());
            QueueTransport second = new QueueTransport(
                    json(200, deviceJson("PROBE-2")),
                    json(200, deviceJson("COPILOT-2")),
                    json(200, "{\"access_token\":\"gh-token2\"}"),
                    json(200, copilotExchange()), githubUser());
            GitHubCopilotOAuthFlow secondFlow = new GitHubCopilotOAuthFlow(second, immediatePoller(), null);
            secondFlow.login(new OAuthProviderFlow.LoginOptions("device", false, null, null),
                    new TestInteraction(null));
            assertTrue(second.requests.get(0).body().contains("client_id=Iv1.b507a08c87ecfe98"));
            assertTrue(second.requests.get(1).body().contains("client_id=Iv1.b507a08c87ecfe98"));
        });
    }

    /**
     * When GitHub's published client cannot be fetched, the documented default is
     * tried (and validated) before the user is asked; a prompted id is itself
     * validated against the device endpoint — a rejected answer never opens a
     * doomed pairing — and a valid one is persisted for later logins.
     */
    @Test
    void copilotLoginValidatesThenPersistsAPromptedClientWhenTheArtifactIsUnreadable() throws Throwable {
        withoutConfiguredClients(GitHubCopilotOAuthFlow.CLIENT_ID_ENV, () -> {
            QueueTransport transport = new QueueTransport(
                    json(500, "gone"),                       // release bundle
                    json(500, "gone"),                       // main bundle
                    json(404, "{\"error\":\"Not Found\"}"),  // documented default rejected
                    json(200, deviceJson("PROBE-TYPED")),    // prompted id validated
                    json(200, deviceJson("COPILOT-CODE")),   // pairing
                    json(200, "{\"access_token\":\"gh-token\"}"),
                    json(200, copilotExchange()), githubUser());
            GitHubCopilotOAuthFlow flow = new GitHubCopilotOAuthFlow(transport, immediatePoller(), null);

            flow.login(new OAuthProviderFlow.LoginOptions("device", false, null, null),
                    new TestInteraction("prompted-client"));

            assertTrue(transport.requests.get(3).body().contains("client_id=prompted-client"),
                    transport.requests.get(3).body());
            assertTrue(transport.requests.get(4).body().contains("client_id=prompted-client"),
                    transport.requests.get(4).body());
            assertEquals("prompted-client", OAuthClientSettings.create()
                    .read(GitHubCopilotOAuthFlow.PROVIDER_ID).clientId());
        });
    }

    /** A prompted id GitHub does not know fails fast instead of stranding the pairing. */
    @Test
    void copilotLoginRejectsAnUnknownPromptedClientBeforePairing() throws Throwable {
        withoutConfiguredClients(GitHubCopilotOAuthFlow.CLIENT_ID_ENV, () -> {
            QueueTransport transport = new QueueTransport(
                    json(500, "gone"),                       // release bundle
                    json(500, "gone"),                       // main bundle
                    json(404, "{\"error\":\"Not Found\"}"),  // documented default rejected
                    json(404, "{\"error\":\"Not Found\"}")); // prompted id rejected
            GitHubCopilotOAuthFlow flow = new GitHubCopilotOAuthFlow(transport, immediatePoller(), null);

            IOException error = assertThrows(IOException.class, () -> flow.login(
                    new OAuthProviderFlow.LoginOptions("device", false, null, null),
                    new TestInteraction("typo-client")));

            assertTrue(error.getMessage().contains("typo-client"), error.getMessage());
            assertTrue(error.getMessage().contains("HTTP 404"), error.getMessage());
            assertTrue(OAuthClientSettings.create().read(GitHubCopilotOAuthFlow.PROVIDER_ID) == null,
                    "a rejected id must not be persisted");
        });
    }

    /**
     * A stale stored id — one GitHub rotated away — is detected by the validation
     * probe, purged, and replaced by the freshly pulled published id in the same
     * login, so no user action is required.
     */
    @Test
    void copilotSelfHealsAStaleStoredClientFromThePublishedClient() throws Throwable {
        withoutConfiguredClients(GitHubCopilotOAuthFlow.CLIENT_ID_ENV, () -> {
            OAuthClientSettings.create().put(GitHubCopilotOAuthFlow.PROVIDER_ID,
                    new OAuthClientSettings.ClientCredentials("stale-client", null, null));
            QueueTransport transport = new QueueTransport(
                    json(404, "{\"error\":\"Not Found\"}"),  // stored id no longer exists
                    json(200, "var app={id:\"Iv1.b507a08c87ecfe98\"};"),
                    json(200, deviceJson("PROBE")),
                    json(200, deviceJson("COPILOT-CODE")),
                    json(200, "{\"access_token\":\"gh-token\"}"),
                    json(200, copilotExchange()), githubUser());
            GitHubCopilotOAuthFlow flow = new GitHubCopilotOAuthFlow(transport, immediatePoller(), null);

            flow.login(new OAuthProviderFlow.LoginOptions("device", false, null, null),
                    new TestInteraction(null));

            assertEquals("Iv1.b507a08c87ecfe98", OAuthClientSettings.create()
                    .read(GitHubCopilotOAuthFlow.PROVIDER_ID).clientId());
            assertTrue(transport.requests.get(3).body().contains("client_id=Iv1.b507a08c87ecfe98"),
                    transport.requests.get(3).body());
        });
    }

    /**
     * The flow-level heal covers the race where a stored id validates but GitHub
     * stops accepting it before the pairing starts: purge, re-resolve, pair once.
     */
    @Test
    void copilotLoginHealsWhenAStoredClientVanishesBeforePairing() throws Throwable {
        withoutConfiguredClients(GitHubCopilotOAuthFlow.CLIENT_ID_ENV, () -> {
            OAuthClientSettings.create().put(GitHubCopilotOAuthFlow.PROVIDER_ID,
                    new OAuthClientSettings.ClientCredentials("vanishing-client", null, null));
            QueueTransport transport = new QueueTransport(
                    json(200, deviceJson("PROBE-STORED")),   // stored id validates…
                    json(404, "{\"error\":\"Not Found\"}"),  // …but the pairing start fails
                    json(200, "var app={id:\"Iv1.b507a08c87ecfe98\"};"),
                    json(200, deviceJson("PROBE-FRESH")),
                    json(200, deviceJson("COPILOT-CODE")),
                    json(200, "{\"access_token\":\"gh-token\"}"),
                    json(200, copilotExchange()), githubUser());
            GitHubCopilotOAuthFlow flow = new GitHubCopilotOAuthFlow(transport, immediatePoller(), null);

            flow.login(new OAuthProviderFlow.LoginOptions("device", false, null, null),
                    new TestInteraction(null));

            assertTrue(transport.requests.get(1).body().contains("client_id=vanishing-client"),
                    transport.requests.get(1).body());
            assertTrue(transport.requests.get(4).body().contains("client_id=Iv1.b507a08c87ecfe98"),
                    transport.requests.get(4).body());
            assertEquals("Iv1.b507a08c87ecfe98", OAuthClientSettings.create()
                    .read(GitHubCopilotOAuthFlow.PROVIDER_ID).clientId());
        });
    }

    /**
     * The documented default is the offline bridge, not persisted state: when the
     * artifact moved and the default still validates, the login proceeds without
     * caching the default — the next login re-attempts the artifact first.
     */
    @Test
    void copilotFallsBackToTheDocumentedClientWithoutPersistingIt() throws Throwable {
        withoutConfiguredClients(GitHubCopilotOAuthFlow.CLIENT_ID_ENV, () -> {
            QueueTransport transport = new QueueTransport(
                    json(404, "gone"),                       // release bundle moved
                    json(404, "gone"),                       // main bundle moved
                    json(200, deviceJson("PROBE-FALLBACK")), // documented default still valid
                    json(200, deviceJson("COPILOT-CODE")),
                    json(200, "{\"access_token\":\"gh-token\"}"),
                    json(200, copilotExchange()), githubUser());
            GitHubCopilotOAuthFlow flow = new GitHubCopilotOAuthFlow(transport, immediatePoller(), null);

            flow.login(new OAuthProviderFlow.LoginOptions("device", false, null, null),
                    new TestInteraction(null));

            assertTrue(transport.requests.get(3).body()
                    .contains("client_id=" + CopilotClientIdResolver.DOCUMENTED_FALLBACK_CLIENT_ID),
                    transport.requests.get(3).body());
            assertNull(OAuthClientSettings.create().read(GitHubCopilotOAuthFlow.PROVIDER_ID),
                    "the documented default is a per-login bridge, never stored state");
        });
    }

    @Test
    void publicClientFlowReadsClientIdFromTheOAuthClientsStore() throws Throwable {
        withoutConfiguredClients(XaiOAuthFlow.CLIENT_ID_ENV, () -> {
            OAuthClientSettings.create().put(XaiOAuthFlow.PROVIDER_ID,
                    new OAuthClientSettings.ClientCredentials("stored-client", null, null));
            QueueTransport transport = new QueueTransport(
                    json(200, """
                            {"device_code":"device","user_code":"XAI-CODE",
                             "verification_uri":"https://auth.x.ai/device",
                             "interval":1,"expires_in":600}
                            """),
                    json(200, """
                            {"access_token":"xai-access","refresh_token":"xai-refresh","expires_in":3600}
                            """));
            XaiOAuthFlow flow = new XaiOAuthFlow(transport, immediatePoller(), null);

            flow.login(new OAuthProviderFlow.LoginOptions("device", false, null, null),
                    new TestInteraction(null));

            assertTrue(transport.requests.get(0).body().contains("client_id=stored-client"));
            assertTrue(transport.requests.get(1).body().contains("client_id=stored-client"));
        });
    }

    /**
     * Client registrations are read from ~/.kompile/config/oauth-clients.json: the
     * developer's real registrations must not reach a no-client-configured test.
     */
    private void withoutConfiguredClients(String clientIdEnvironment, Executable body) throws Throwable {
        assumeTrue(System.getenv(clientIdEnvironment) == null,
                clientIdEnvironment + " configures a client in this environment");
        String originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try {
            body.execute();
        } finally {
            System.setProperty("user.home", originalHome);
        }
    }

    @Test
    void codexAcceptsIdTokenIdentityWithOpaqueAccessAndPreservesItOnRefresh() throws Exception {
        String idPayload = """
                {"sub":"user-1","iss":"https://auth.openai.com","email":"user@example.test","exp":1,
                 "https://api.openai.com/auth":{"chatgpt_account_id":"account-123"}}
                """;
        String idToken = "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString(
                idPayload.getBytes(StandardCharsets.UTF_8)) + ".signature";
        QueueTransport transport = new QueueTransport(
                json(200, """
                        {"access_token":"opaque-old","id_token":"%s","refresh_token":"r1","expires_in":3600}
                        """.formatted(idToken)),
                json(200, """
                        {"access_token":"opaque-new","expires_in":3600}
                        """));
        OpenAiCodexOAuthFlow flow = new OpenAiCodexOAuthFlow(transport, immediatePoller(), "test-client");
        ManagedCredential login = flow.login(MANUAL_BROWSER, new TestInteraction("code"));
        ManagedCredential refreshed = flow.refresh(login);
        assertEquals("user-1", refreshed.getMetadata("subject"));
        assertEquals("account-123", flow.toRequestAuth(refreshed).headers().get("chatgpt-account-id"));
        assertEquals("r1", refreshed.getRefresh());
        assertTrue(refreshed.getExpires() > System.currentTimeMillis(), "ID token expiry is not access expiry");
        assertFalse(refreshed.getMetadata().containsValue(idToken));
    }

    @Test
    void copilotRejectsExpiredOrOverflowingAbsoluteExpiry() {
        for (long expiry : new long[]{1L, Long.MAX_VALUE}) {
            GitHubCopilotOAuthFlow flow = new GitHubCopilotOAuthFlow(new QueueTransport(json(200,
                    "{\"token\":\"session\",\"expires_at\":" + expiry + "}")), immediatePoller(), "test-client");
            assertThrows(IOException.class, () -> flow.refresh(
                    ManagedCredential.oauth("old", "github-token", 1L)));
        }
    }

    @Test
    void legacyCodexRejectsTokenAtExpiryRatherThanOneMinuteAfter() throws Exception {
        String token = openAiJwt("account", System.currentTimeMillis() / 1000L);
        assertThrows(IOException.class, () -> OpenAiCodexOAuthFlow.toRequestAuthFromAccessToken(token));
    }

    private static OAuthSupport.DeviceCodePoller immediatePoller() {
        return new OAuthSupport.DeviceCodePoller(millis -> {
        }, System::currentTimeMillis);
    }

    private static OAuthSupport.Response json(int status, String body) {
        return new OAuthSupport.Response(status, body);
    }

    /** A device-authorization response; the probe and the pairing share its shape. */
    private static String deviceJson(String userCode) {
        return """
                {"device_code":"device-%s","user_code":"%s",
                 "verification_uri":"https://github.com/login/device",
                 "interval":1,"expires_in":600}
                """.formatted(userCode, userCode);
    }

    private static String copilotExchange() {
        return "{\"token\":\"copilot-session\",\"expires_at\":9999999999,\"tracking_id\":\"track\"}";
    }

    /** GitHub's {@code GET /user} for the signed-in account. */
    private static OAuthSupport.Response githubUser() {
        return json(200, "{\"id\":583231,\"login\":\"octocat\",\"type\":\"User\"}");
    }

    @Test
    void legacyCodexAccessTokenRejectedWhenExpiredWithActionableMessage() throws Exception {
        long expired = System.currentTimeMillis() / 1000L - 3600L;
        String token = openAiJwt("account-123", expired);

        IOException error = assertThrows(IOException.class,
                () -> OpenAiCodexOAuthFlow.toRequestAuthFromAccessToken(token));

        assertTrue(error.getMessage().contains("expired"));
        assertTrue(error.getMessage().contains("kompile auth login openai --oauth"));
        // Shape detection is unchanged: the credential picker keeps labeling legacy tokens.
        assertTrue(OpenAiCodexOAuthFlow.isLegacyAccessToken(token));
    }

    @Test
    void legacyCodexAccessTokenAcceptedWhenNotExpired() throws Exception {
        long live = System.currentTimeMillis() / 1000L + 3600L;

        OAuthProviderFlow.RequestAuth auth =
                OpenAiCodexOAuthFlow.toRequestAuthFromAccessToken(openAiJwt("account-123", live));

        assertEquals("account-123", auth.headers().get("chatgpt-account-id"));
        assertTrue(auth.oauth());
    }

    private static String openAiJwt(String accountId) throws Exception {
        return openAiJwt(accountId, null);
    }

    private static String openAiJwt(String accountId, Long expiresAtSeconds) throws Exception {
        ObjectNode payload = OAuthSupport.MAPPER.createObjectNode();
        payload.putObject("https://api.openai.com/auth")
                .put("chatgpt_account_id", accountId);
        if (expiresAtSeconds != null) {
            payload.put("exp", expiresAtSeconds);
        }
        String header = Base64.getUrlEncoder().withoutPadding().encodeToString(
                "{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8));
        String encodedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString(
                OAuthSupport.MAPPER.writeValueAsBytes(payload));
        return header + "." + encodedPayload + ".signature";
    }

    private static final class QueueTransport implements OAuthSupport.HttpTransport {
        private final Deque<OAuthSupport.Response> responses = new ArrayDeque<>();
        private final List<OAuthSupport.Request> requests = new ArrayList<>();

        private QueueTransport(OAuthSupport.Response... responses) {
            this.responses.addAll(List.of(responses));
        }

        @Override
        public OAuthSupport.Response send(OAuthSupport.Request request) {
            requests.add(request);
            if (responses.isEmpty()) {
                fail("Unexpected OAuth HTTP request: " + request.uri());
            }
            return responses.removeFirst();
        }
    }

    private static final class TestInteraction implements OAuthProviderFlow.Interaction {
        private final String promptResponse;
        private URI authorizationUri;
        private String deviceUserCode;

        private TestInteraction(String promptResponse) {
            this.promptResponse = promptResponse;
        }

        @Override
        public void info(String message) {
        }

        @Override
        public void authorizationUrl(URI url, String instructions) {
            authorizationUri = url;
        }

        @Override
        public void deviceCode(
                String userCode,
                URI verificationUri,
                Integer intervalSeconds,
                Integer expiresInSeconds) {
            deviceUserCode = userCode;
        }

        @Override
        public String prompt(String message) {
            return promptResponse;
        }
    }
}
