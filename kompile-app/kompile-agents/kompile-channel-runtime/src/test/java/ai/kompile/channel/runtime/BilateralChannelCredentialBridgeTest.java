/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.channel.runtime;

import ai.kompile.channel.api.ChannelChatEngine;
import ai.kompile.channel.api.ChannelConnectionRequest;
import ai.kompile.channel.api.ChannelConnectionView;
import ai.kompile.channel.api.ChannelProviderAuthView;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.kclaw.gateway.channel.DefaultDiscordApiClient;
import ai.kompile.kclaw.gateway.channel.DefaultSlackApiClient;
import ai.kompile.kclaw.task.KompileCliRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BilateralChannelCredentialBridgeTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path tempDir;

    @Test
    void slackChannelReusesIntegrationOAuthTokenWithoutExplicitBotTokenOrEnvVars() throws Exception {
        Files.writeString(tempDir.resolve("auth.json"), """
                {
                  "version": 2,
                  "providers": {
                    "slack": {
                      "active": "workspace",
                      "credentials": {
                        "workspace": {
                          "type": "oauth",
                          "access": "xoxb-from-integrations-oauth",
                          "refresh": "",
                          "expires": 4102444800000
                        }
                      }
                    }
                  }
                }
                """);

        AtomicReference<String> authTestHeader = new AtomicReference<>();
        HttpServer slackApi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slackApi.createContext("/auth.test", exchange -> {
            authTestHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"ok\":true,\"user_id\":\"U123\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        slackApi.createContext("/apps.connections.open", exchange -> {
            byte[] body = "{\"ok\":false,\"error\":\"test_stop\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        slackApi.start();

        try {
            String apiBase = "http://127.0.0.1:" + slackApi.getAddress().getPort();
            HarnessChannelExecutor executor = new HarnessChannelExecutor(
                    (prompt, options) -> new KompileCliRunner.Result(true, "ok", null),
                    () -> true,
                    tempDir.toFile());
            HarnessChannelAdapters.ClientFactory clients = new HarnessChannelAdapters.ClientFactory() {
                @Override
                public DefaultSlackApiClient slackClient() {
                    return new DefaultSlackApiClient(
                            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                            MAPPER,
                            apiBase);
                }
            };

            try (HarnessChannelService service = new HarnessChannelService(
                    tempDir, executor, clients, ignored -> null, null)) {
                ChannelProviderAuthView authView = service.providerAuth("slack");
                assertEquals("integration:slack:workspace", authView.credentialSources().get("botToken"));
                assertFalse(authView.missingCredentialFields().contains("botToken"));
                assertFalse(authView.credentialSources().containsKey("appToken"));

                // Create Slack channel supplying ONLY appToken; botToken comes automatically from Integrations.
                ChannelConnectionView created = service.create(new ChannelConnectionRequest(
                        "slack-shared",
                        "slack",
                        ChannelChatEngine.KOMPILE_CLI,
                        "coder",
                        null,
                        Map.of("allowAllInbound", true),
                        Map.of("appToken", "xapp-1-only-channel-app-token"),
                        true));

                assertEquals("slack-shared", created.name());
                assertTrue(created.configuredSecrets().contains("botToken"));
                assertTrue(created.configuredSecrets().contains("appToken"));
                assertEquals("Bearer xoxb-from-integrations-oauth", authTestHeader.get());
            }
        } finally {
            slackApi.stop(0);
        }
    }

    @Test
    void discordAndEmailChannelsReuseIntegrationCredentialsAndExplicitSecretWins() throws Exception {
        Files.writeString(tempDir.resolve("auth.json"), """
                {
                  "version": 2,
                  "providers": {
                    "discord": {
                      "active": "default",
                      "credentials": {
                        "default": {
                          "type": "api_key",
                          "key": "discord-token-from-integrations"
                        }
                      }
                    },
                    "email": {
                      "active": "gmail",
                      "credentials": {
                        "gmail": {
                          "type": "api_key",
                          "key": "email-app-password-from-integrations",
                          "username": "alice@example.com",
                          "host": "imap.gmail.com",
                          "port": "993"
                        }
                      }
                    }
                  }
                }
                """);

        SharedIntegrationCredentialReader reader = new SharedIntegrationCredentialReader(tempDir, MAPPER);
        SharedIntegrationCredentialReader.SharedCredential discord = reader.readForChannelProvider("discord");
        assertEquals("discord-token-from-integrations", discord.secrets().get("botToken"));

        SharedIntegrationCredentialReader.SharedCredential email = reader.readForChannelProvider("email");
        assertEquals("email-app-password-from-integrations", email.secrets().get("password"));
        assertEquals("alice@example.com", email.defaultSettings().get("username"));
        assertEquals("imap.gmail.com", email.defaultSettings().get("imapHost"));
        assertEquals(993, email.defaultSettings().get("imapPort"));

        AtomicReference<String> lastDiscordAuth = new AtomicReference<>();
        HttpServer discordApi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        discordApi.createContext("/users/@me", exchange -> {
            lastDiscordAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"id\":\"bot-1\",\"username\":\"kompile\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        discordApi.start();

        try {
            String apiBase = "http://127.0.0.1:" + discordApi.getAddress().getPort();
            HarnessChannelExecutor executor = new HarnessChannelExecutor(
                    (prompt, options) -> new KompileCliRunner.Result(true, "ok", null),
                    () -> true,
                    tempDir.toFile());
            HarnessChannelAdapters.ClientFactory clients = new HarnessChannelAdapters.ClientFactory() {
                @Override
                public DefaultDiscordApiClient discordClient() {
                    return new DefaultDiscordApiClient(
                            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                            MAPPER,
                            apiBase,
                            "ws://127.0.0.1:1/unused");
                }
            };

            try (HarnessChannelService service = new HarnessChannelService(
                    tempDir, executor, clients, ignored -> null, null)) {
                service.create(new ChannelConnectionRequest(
                        "discord-override",
                        "discord",
                        ChannelChatEngine.KOMPILE_CLI,
                        "coder",
                        null,
                        Map.of("allowAllInbound", true),
                        Map.of("botToken", "explicit-channel-discord-token"),
                        true));
                assertEquals("Bot explicit-channel-discord-token", lastDiscordAuth.get());

                service.create(new ChannelConnectionRequest(
                        "discord-shared",
                        "discord",
                        ChannelChatEngine.KOMPILE_CLI,
                        "coder",
                        null,
                        Map.of("allowAllInbound", true),
                        Map.of(),
                        true));
                assertEquals("Bot discord-token-from-integrations", lastDiscordAuth.get());
            }
        } finally {
            discordApi.stop(0);
        }
    }
}
