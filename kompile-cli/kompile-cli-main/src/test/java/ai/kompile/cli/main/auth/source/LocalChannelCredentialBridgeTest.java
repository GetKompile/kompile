/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.auth.source;

import ai.kompile.channel.api.ChannelChatEngine;
import ai.kompile.channel.runtime.ChannelSecretCipher;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.oauth.OAuthClientSettings;
import ai.kompile.cli.main.chat.tools.IntegrationsTool;
import ai.kompile.kclaw.gateway.integration.ChannelConnectionStore;
import ai.kompile.kclaw.gateway.integration.StoredChannelConnection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalChannelCredentialBridgeTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path tempDir;

    @Test
    void slackDiscordAndEmailChannelConnectionsAreResolvedByIntegrationsAndSourceCrawls() throws Exception {
        ChannelSecretCipher cipher = new ChannelSecretCipher(tempDir, null);
        ChannelConnectionStore channelStore = new ChannelConnectionStore(
                tempDir.resolve("kclaw").resolve("channel-connections.json"), MAPPER);

        Instant now = Instant.now();
        channelStore.save(new StoredChannelConnection(
                UUID.randomUUID(), "slack-main", "slack", ChannelChatEngine.KOMPILE_CLI,
                "coder", null, true, Map.of(),
                Map.of(
                        "botToken", cipher.encrypt("xoxb-from-slack-channel"),
                        "appToken", cipher.encrypt("xapp-from-slack-channel")),
                now, now));
        channelStore.save(new StoredChannelConnection(
                UUID.randomUUID(), "discord-main", "discord", ChannelChatEngine.KOMPILE_CLI,
                "coder", null, true, Map.of(),
                Map.of("botToken", cipher.encrypt("disc-token-from-channel")),
                now, now));
        channelStore.save(new StoredChannelConnection(
                UUID.randomUUID(), "email-main", "email", ChannelChatEngine.KOMPILE_CLI,
                "coder", null, true,
                Map.of("username", "alice@example.com", "imapHost", "imap.gmail.com", "imapPort", 993),
                Map.of("password", cipher.encrypt("app-pass-from-channel")),
                now, now));

        CredentialStore credStore = new CredentialStore(tempDir.resolve("auth.json"));
        SourceCredentialResolver resolver = SourceCredentialResolver.forStore(credStore);

        Map<String, Object> slackProps = new LinkedHashMap<>();
        resolver.resolveStoredCredentials("SLACK", slackProps);
        assertEquals("xoxb-from-slack-channel", slackProps.get("slackToken"));

        Map<String, Object> discordProps = new LinkedHashMap<>();
        resolver.resolveStoredCredentials("DISCORD", discordProps);
        assertEquals("disc-token-from-channel", discordProps.get("botToken"));

        Map<String, Object> emailProps = new LinkedHashMap<>();
        resolver.resolveStoredCredentials("EMAIL", emailProps);
        assertEquals("app-pass-from-channel", emailProps.get("password"));
        assertEquals("alice@example.com", emailProps.get("username"));
        assertEquals("imap.gmail.com", emailProps.get("host"));
        assertEquals(993, emailProps.get("port"));

        // Explicit --from-channel-connection also resolves locally without needing admin :8080.
        Map<String, Object> namedProps = new LinkedHashMap<>();
        namedProps.put("fromChannelConnection", "slack-main");
        resolver.resolveStoredCredentials("SLACK_HISTORY", namedProps);
        assertEquals("xoxb-from-slack-channel", namedProps.get("slackToken"));

        // IntegrationsTool (integrations action=status) also reports slack/discord/email as connected.
        IntegrationsTool tool = new IntegrationsTool(
                credStore,
                new OAuthClientSettings(tempDir.resolve("config").resolve("oauth-clients.json")),
                new ObsidianVaultRegistry(tempDir.resolve("config").resolve("obsidian.json"), credStore),
                () -> { throw new IllegalStateException("offline"); });
        String toolOutput = tool.execute(MAPPER.createObjectNode().put("action", "status"), null).getOutput();
        JsonNode statusJson = MAPPER.readTree(toolOutput);
        boolean slackConnected = false;
        for (JsonNode n : statusJson.path("oauthIntegrations")) {
            if ("slack".equals(n.path("provider").asText())) {
                slackConnected = n.path("connected").asBoolean();
                assertEquals("channel:slack-main", n.path("activeCredential").asText());
            }
        }
        assertTrue(slackConnected);
        boolean discordConnected = false;
        boolean emailConnected = false;
        for (JsonNode n : statusJson.path("tokenIntegrations")) {
            if ("discord".equals(n.path("provider").asText())) {
                discordConnected = n.path("connected").asBoolean();
                assertEquals("channel:discord-main", n.path("activeCredential").asText());
            }
            if ("email".equals(n.path("provider").asText())) {
                emailConnected = n.path("connected").asBoolean();
                assertEquals("channel:email-main", n.path("activeCredential").asText());
            }
        }
        assertTrue(discordConnected);
        assertTrue(emailConnected);
    }
}
