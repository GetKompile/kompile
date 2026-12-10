/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.channel.runtime;

import ai.kompile.channel.api.ChannelChatEngine;
import ai.kompile.channel.api.ChannelConnectionRequest;
import ai.kompile.channel.api.ChannelConnectionView;
import ai.kompile.channel.api.ChannelTestRequest;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.gateway.core.gateway.channel.DefaultTelegramApiClient;
import ai.kompile.gateway.core.gateway.channel.EmailClient;
import ai.kompile.gateway.core.gateway.channel.TelegramApiClient;
import ai.kompile.kclaw.gateway.channel.DefaultDiscordApiClient;
import ai.kompile.kclaw.gateway.channel.DefaultSlackApiClient;
import ai.kompile.kclaw.gateway.channel.DefaultWhatsAppApiClient;
import ai.kompile.kclaw.task.KompileCliRunner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end wire-level integration tests for Discord, Slack, WhatsApp, Telegram, and Email
 * running through {@link HarnessChannelService} + {@link HarnessChannelExecutor} against real
 * local RFC-6455 WebSocket and HTTP servers (no mocked transport clients).
 */
class ChannelWireIntegrationTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path tempDir;

    @Test
    void discordWireRoundTripHandlesHelloIdentifyHeartbeat429AndFatal4014() throws Exception {
        List<String> sentPayloads = new CopyOnWriteArrayList<>();
        AtomicInteger postCount = new AtomicInteger();
        CountDownLatch replyDelivered = new CountDownLatch(1);

        HttpServer rest = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        rest.createContext("/users/@me", exchange -> {
            assertEquals("Bot disc-secret-token", exchange.getRequestHeaders().getFirst("Authorization"));
            writeJson(exchange, 200, "{\"id\":\"bot-99\",\"username\":\"kompile-bot\"}");
        });
        rest.createContext("/channels/chan-1/typing", exchange -> writeJson(exchange, 204, ""));
        rest.createContext("/channels/chan-1/messages", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (postCount.incrementAndGet() == 1) {
                exchange.getResponseHeaders().add("Retry-After", "0.1");
                writeJson(exchange, 429, "{\"message\":\"rate limited\",\"retry_after\":0.1}");
                return;
            }
            sentPayloads.add(body);
            writeJson(exchange, 200, "{\"id\":\"m-out-1\"}");
            replyDelivered.countDown();
        });
        rest.start();

        List<String> receivedWsFrames = new CopyOnWriteArrayList<>();
        CountDownLatch identifyReceived = new CountDownLatch(1);
        CountDownLatch heartbeatReceived = new CountDownLatch(1);

        try (TinyWebSocketServer ws = new TinyWebSocketServer((conn, frame) -> {
            receivedWsFrames.add(frame);
            try {
                JsonNode node = MAPPER.readTree(frame);
                int op = node.path("op").asInt(-1);
                if (op == 2) {
                    identifyReceived.countDown();
                    conn.sendText("{\"op\":0,\"s\":1,\"t\":\"READY\",\"d\":{\"session_id\":\"sess-1\","
                            + "\"resume_gateway_url\":\"ws://127.0.0.1\","
                            + "\"user\":{\"id\":\"bot-99\",\"username\":\"kompile-bot\"}}}");
                } else if (op == 1) {
                    heartbeatReceived.countDown();
                    conn.sendText("{\"op\":11,\"d\":null}");
                }
            } catch (Exception ignored) {}
        }, conn -> {
            // Immediately send OP 10 HELLO upon handshake to exercise the onOpen/whenComplete race fix.
            conn.sendText("{\"op\":10,\"d\":{\"heartbeat_interval\":60000}}");
        })) {
            ws.start();
            String apiBase = "http://127.0.0.1:" + rest.getAddress().getPort();
            String gatewayUrl = "ws://127.0.0.1:" + ws.port() + "/?v=10&encoding=json";

            AtomicReference<String> observedPrompt = new AtomicReference<>();
            AtomicReference<KompileCliRunner.RunOptions> observedOptions = new AtomicReference<>();
            HarnessChannelExecutor executor = new HarnessChannelExecutor((prompt, options) -> {
                observedPrompt.set(prompt);
                observedOptions.set(options);
                // Hold the turn briefly while requesting an immediate heartbeat on the WS thread.
                try {
                    ws.broadcast("{\"op\":1,\"d\":null}");
                    assertTrue(heartbeatReceived.await(3, TimeUnit.SECONDS),
                            "Discord WebSocket must stay responsive to heartbeats while an agent turn runs");
                } catch (Exception e) {
                    return new KompileCliRunner.Result(false, "", e.getMessage());
                }
                return new KompileCliRunner.Result(true, "Discord harness reply: " + prompt, null);
            }, () -> true, tempDir.toFile());

            HarnessChannelAdapters.ClientFactory clients = new HarnessChannelAdapters.ClientFactory() {
                @Override
                public DefaultDiscordApiClient discordClient() {
                    return new DefaultDiscordApiClient(
                            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                            MAPPER, apiBase, gatewayUrl);
                }
            };

            try (HarnessChannelService service = new HarnessChannelService(
                    tempDir.resolve("discord-data"), executor, clients, ignored -> null, null)) {
                ChannelConnectionView created = service.create(new ChannelConnectionRequest(
                        "discord-prod", "discord", ChannelChatEngine.KOMPILE_CLI, "coder", "claude-sonnet",
                        Map.of("allowedGuildIds", List.of("guild-1"), "requireMentionInGuilds", true),
                        Map.of("botToken", "disc-secret-token"),
                        true));
                assertTrue(identifyReceived.await(5, TimeUnit.SECONDS), "Discord client must send OP 2 IDENTIFY");
                waitUntil(() -> service.get("discord-prod").runtimeState() == ChannelConnectionView.RuntimeState.RUNNING);
                assertEquals("discord-prod", created.name());

                // Message without mention in guild must be ignored when requireMentionInGuilds=true
                ws.broadcast("{\"op\":0,\"s\":2,\"t\":\"MESSAGE_CREATE\",\"d\":{\"id\":\"m-ignore\","
                        + "\"channel_id\":\"chan-1\",\"guild_id\":\"guild-1\","
                        + "\"author\":{\"id\":\"u1\",\"username\":\"alice\",\"bot\":false},"
                        + "\"content\":\"chatting without mention\"}}");
                // Message WITH bot mention must strip <@bot-99>, run harness turn, survive 429, and reply
                ws.broadcast("{\"op\":0,\"s\":3,\"t\":\"MESSAGE_CREATE\",\"d\":{\"id\":\"m-1\","
                        + "\"channel_id\":\"chan-1\",\"guild_id\":\"guild-1\","
                        + "\"author\":{\"id\":\"u1\",\"username\":\"alice\",\"bot\":false},"
                        + "\"content\":\"<@bot-99> check build status\"}}");

                assertTrue(replyDelivered.await(8, TimeUnit.SECONDS), "Discord REST reply must be delivered after 429 retry");
                assertEquals("check build status", observedPrompt.get());
                assertEquals("coder", observedOptions.get().agentName());
                assertEquals("claude-sonnet", observedOptions.get().model());
                assertTrue(observedOptions.get().sessionId().startsWith("channel-"));
                assertEquals(1, sentPayloads.size());
                assertTrue(sentPayloads.get(0).contains("Discord harness reply: check build status"));

                // Close with Discord fatal 4014 (Disallowed privileged intents) -> must stop & report actionable error
                ws.closeAll(4014, "Disallowed intent(s)");
                waitUntil(() -> service.get("discord-prod").runtimeState() == ChannelConnectionView.RuntimeState.ERROR);
                String err = service.get("discord-prod").lastError();
                assertNotNull(err);
                assertTrue(err.contains("4014") && err.contains("Message Content Intent"),
                        "Expected actionable 4014 guidance, got: " + err);
            }
        } finally {
            rest.stop(0);
        }
    }

    @Test
    void slackSocketModeWireRoundTripHandlesDmFilesArrayAckAndDeduplication() throws Exception {
        List<String> postedMessages = new CopyOnWriteArrayList<>();
        CountDownLatch twoPostsOrOne = new CountDownLatch(1);
        CountDownLatch ackReceived = new CountDownLatch(1);
        AtomicReference<String> ackPayload = new AtomicReference<>();

        try (TinyWebSocketServer ws = new TinyWebSocketServer((conn, frame) -> {
            if (frame.contains("env-dm-1")) {
                ackPayload.set(frame);
                ackReceived.countDown();
            }
        }, conn -> {})) {
            ws.start();

            HttpServer slackApi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            slackApi.createContext("/auth.test", ex -> writeJson(ex, 200, "{\"ok\":true}"));
            slackApi.createContext("/apps.connections.open", ex ->
                    writeJson(ex, 200, "{\"ok\":true,\"url\":\"ws://127.0.0.1:" + ws.port() + "/socket\"}"));
            slackApi.createContext("/conversations.typing", ex -> writeJson(ex, 200, "{\"ok\":true}"));
            slackApi.createContext("/chat.postMessage", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                postedMessages.add(body);
                writeJson(ex, 200, "{\"ok\":true,\"ts\":\"1700.99\"}");
                twoPostsOrOne.countDown();
            });
            slackApi.start();

            String apiBase = "http://127.0.0.1:" + slackApi.getAddress().getPort();
            AtomicInteger turnCount = new AtomicInteger();
            HarnessChannelExecutor executor = new HarnessChannelExecutor((prompt, options) -> {
                turnCount.incrementAndGet();
                return new KompileCliRunner.Result(true, "Slack reply: " + prompt, null);
            }, () -> true, tempDir.toFile());

            HarnessChannelAdapters.ClientFactory clients = new HarnessChannelAdapters.ClientFactory() {
                @Override
                public DefaultSlackApiClient slackClient() {
                    return new DefaultSlackApiClient(
                            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                            MAPPER, apiBase);
                }
            };

            try (HarnessChannelService service = new HarnessChannelService(
                    tempDir.resolve("slack-data"), executor, clients, ignored -> null, null)) {
                service.create(new ChannelConnectionRequest(
                        "slack-team", "slack", ChannelChatEngine.KOMPILE_CLI, "coder", null,
                        Map.of("allowAllInbound", true, "respondToAllMessages", false),
                        Map.of("botToken", "xoxb-test", "appToken", "xapp-test"),
                        true));
                waitUntil(() -> service.get("slack-team").runtimeState() == ChannelConnectionView.RuntimeState.RUNNING);

                // Send a DM (`channel_type: "im"`) containing a JSON ARRAY `"files": [...]`
                // Previously crashed with ClassCastException AND was silently ignored in DM mode!
                ws.broadcast("{\"type\":\"events_api\",\"envelope_id\":\"env-dm-1\",\"payload\":{\"event\":{"
                        + "\"type\":\"message\",\"channel\":\"D12345\",\"channel_type\":\"im\","
                        + "\"user\":\"U1\",\"ts\":\"1700.01\",\"text\":\"review attached log\","
                        + "\"files\":[{\"id\":\"F1\",\"name\":\"app.log\"}]}}}");

                // Duplicate app_mention with the SAME channel+ts must be deduplicated -> only 1 reply!
                ws.broadcast("{\"type\":\"events_api\",\"envelope_id\":\"env-dm-dup\",\"payload\":{\"event\":{"
                        + "\"type\":\"app_mention\",\"channel\":\"D12345\",\"channel_type\":\"im\","
                        + "\"user\":\"U1\",\"ts\":\"1700.01\",\"text\":\"<@U99BOT> review attached log\"}}}");

                assertTrue(ackReceived.await(5, TimeUnit.SECONDS), "Slack envelope must be ACKed");
                assertTrue(ackPayload.get().contains("env-dm-1"));
                assertTrue(twoPostsOrOne.await(5, TimeUnit.SECONDS), "Slack DM reply must be posted");
                Thread.sleep(250L);
                assertEquals(1, turnCount.get(), "Duplicate channel+ts event must execute exactly once");
                assertEquals(1, postedMessages.size());
                assertTrue(postedMessages.get(0).contains("Slack reply: review attached log"));
            } finally {
                slackApi.stop(0);
            }
        }
    }

    @Test
    void whatsAppWebhookSignatureVerificationAndChunkedV22ReplyRoundTrip() throws Exception {
        List<String> sentMessages = new CopyOnWriteArrayList<>();
        CountDownLatch twoChunksDelivered = new CountDownLatch(2);

        HttpServer metaApi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        metaApi.createContext("/1234567890", ex -> {
            if ("GET".equals(ex.getRequestMethod())) {
                writeJson(ex, 200, "{\"id\":\"1234567890\"}");
            } else {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!body.contains("\"status\":\"read\"")) {
                    sentMessages.add(body);
                    twoChunksDelivered.countDown();
                }
                writeJson(ex, 200, "{\"messages\":[{\"id\":\"wamid.out\"}]}");
            }
        });
        metaApi.start();

        String apiBase = "http://127.0.0.1:" + metaApi.getAddress().getPort();
        String longReply = "A".repeat(4500); // forces >4096 chunking
        AtomicInteger turnCount = new AtomicInteger();
        HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> {
                    turnCount.incrementAndGet();
                    return new KompileCliRunner.Result(true, longReply, null);
                },
                () -> true, tempDir.toFile());

        HarnessChannelAdapters.ClientFactory clients = new HarnessChannelAdapters.ClientFactory() {
            @Override
            public DefaultWhatsAppApiClient whatsAppClient() {
                return new DefaultWhatsAppApiClient(
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                        MAPPER, apiBase);
            }
        };

        try (HarnessChannelService service = new HarnessChannelService(
                tempDir.resolve("wa-data"), executor, clients, ignored -> null, null)) {
            service.create(new ChannelConnectionRequest(
                    "wa-biz", "whatsapp", ChannelChatEngine.KOMPILE_CLI, "coder", null,
                    Map.of("phoneNumberId", "1234567890", "allowedPhoneNumbers", List.of("+15551234567")),
                    Map.of("accessToken", "wa-token", "verifyToken", "verify-123", "appSecret", "app-secret-xyz"),
                    true));
            assertEquals(ChannelConnectionView.RuntimeState.RUNNING, service.get("wa-biz").runtimeState());

            // 1. Webhook challenge verification
            assertEquals("challenge-ok", service.verifyWhatsAppWebhook("subscribe", "verify-123", "challenge-ok"));
            assertNull(service.verifyWhatsAppWebhook("subscribe", "wrong", "challenge-ok"));

            // 2. Signed webhook POST with interactive button reply + multi-contact list
            byte[] payload = ("{\"object\":\"whatsapp_business_account\",\"entry\":[{\"changes\":[{\"value\":{"
                    + "\"metadata\":{\"phone_number_id\":\"1234567890\"},"
                    + "\"contacts\":[{\"wa_id\":\"999\",\"profile\":{\"name\":\"Other\"}},"
                    + "{\"wa_id\":\"15551234567\",\"profile\":{\"name\":\"Adam\"}}],"
                    + "\"messages\":[{\"id\":\"wamid.1\",\"from\":\"15551234567\",\"timestamp\":\"1700000000\","
                    + "\"type\":\"interactive\",\"interactive\":{\"button_reply\":{\"id\":\"b1\",\"title\":\"Deploy now\"}}}]"
                    + "}}]}]}").getBytes(StandardCharsets.UTF_8);

            // Tampered signature must be rejected
            assertEquals(HarnessChannelService.WebhookDispatchOutcome.UNAUTHORIZED,
                    service.handleWhatsAppWebhook(payload, "sha256=deadbeef"));

            // Valid HMAC-SHA256 signature must be accepted and deliver 2 chunked replies
            String sig = hmacSha256("app-secret-xyz", payload);
            assertEquals(HarnessChannelService.WebhookDispatchOutcome.ACCEPTED,
                    service.handleWhatsAppWebhook(payload, sig));

            assertTrue(twoChunksDelivered.await(5, TimeUnit.SECONDS), "Long WhatsApp reply must chunk into 2 messages");
            assertEquals(2, sentMessages.size());

            // Duplicate Meta webhook retry with the same wamid must be deduplicated -> still 1 LLM turn!
            assertEquals(HarnessChannelService.WebhookDispatchOutcome.ACCEPTED,
                    service.handleWhatsAppWebhook(payload, sig));
            Thread.sleep(200L);
            assertEquals(1, turnCount.get(), "Duplicate wamid webhook retry must execute exactly once");

            // Also verify outbound sendTextMessage normalizes formatted phone numbers and chunks >4096 chars
            var testRes = service.test("wa-biz", new ChannelTestRequest("+1 (555) 123-4567", "B".repeat(4500)));
            assertTrue(testRes.accepted());
            assertEquals(4, sentMessages.size());
            assertTrue(sentMessages.get(2).contains("\"to\":\"15551234567\""),
                    "Recipient phone number must be normalized to digits-only: " + sentMessages.get(2));
        } finally {
            metaApi.stop(0);
        }
    }

    @Test
    void whatsAppValidationErrorSurfacesMetaGraphErrorDetail() throws Exception {
        HttpServer metaApi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        metaApi.createContext("/9876543210", ex -> writeJson(
                ex, 401, "{\"error\":{\"message\":\"Session has expired\",\"code\":190,\"error_subcode\":463}}"));
        metaApi.start();

        String apiBase = "http://127.0.0.1:" + metaApi.getAddress().getPort();
        DefaultWhatsAppApiClient client = new DefaultWhatsAppApiClient(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                MAPPER, apiBase);
        try {
            assertFalse(client.validateCredentials("expired-token", "9876543210"));
            String error = client.getLastValidationError();
            assertNotNull(error);
            assertTrue(error.contains("HTTP 401"), error);
            assertTrue(error.contains("Session has expired"), error);
            assertTrue(error.contains("190/463"), error);
        } finally {
            metaApi.stop(0);
        }
    }

    @Test
    void telegramPollingWireRoundTripResumesCliSessionOnSecondTurn() throws Exception {
        List<String> sentReplies = new CopyOnWriteArrayList<>();
        CountDownLatch twoReplies = new CountDownLatch(2);
        AtomicInteger pollStage = new AtomicInteger();

        HttpServer tgApi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        tgApi.createContext("/bot", ex -> {
            String path = ex.getRequestURI().getPath();
            String query = ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery();
            if (path.endsWith("/getMe")) {
                writeJson(ex, 200, "{\"ok\":true,\"result\":{\"id\":42,\"username\":\"kompile_harness_bot\"}}");
            } else if (path.endsWith("/getWebhookInfo")) {
                writeJson(ex, 200, "{\"ok\":true,\"result\":{\"url\":\"\",\"pending_update_count\":0}}");
            } else if (path.endsWith("/getUpdates")) {
                String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (query.contains("offset=-1") || reqBody.contains("\"offset\":-1") || reqBody.contains("\"offset\": -1")) {
                    writeJson(ex, 200, "{\"ok\":true,\"result\":[]}");
                    return;
                }
                int stage = pollStage.incrementAndGet();
                if (stage == 1) {
                    writeJson(ex, 200, "{\"ok\":true,\"result\":[{\"update_id\":10,\"message\":{\"message_id\":1,"
                            + "\"chat\":{\"id\":777,\"type\":\"private\"},\"from\":{\"id\":777,\"username\":\"adam\"},"
                            + "\"date\":1700000000,\"text\":\"hello turn 1\"}}]}");
                } else if (stage == 2) {
                    writeJson(ex, 200, "{\"ok\":true,\"result\":[{\"update_id\":11,\"message\":{\"message_id\":2,"
                            + "\"chat\":{\"id\":777,\"type\":\"private\"},\"from\":{\"id\":777,\"username\":\"adam\"},"
                            + "\"date\":1700000001,\"text\":\"hello turn 2\"}}]}");
                } else {
                    writeJson(ex, 200, "{\"ok\":true,\"result\":[]}");
                }
            } else if (path.endsWith("/sendChatAction")) {
                writeJson(ex, 200, "{\"ok\":true,\"result\":true}");
            } else if (path.endsWith("/sendMessage")) {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                sentReplies.add(body);
                writeJson(ex, 200, "{\"ok\":true,\"result\":{\"message_id\":99}}");
                twoReplies.countDown();
            } else {
                writeJson(ex, 404, "{\"ok\":false}");
            }
        });
        tgApi.start();

        String apiBase = "http://127.0.0.1:" + tgApi.getAddress().getPort() + "/bot123:tg-secret";
        List<KompileCliRunner.RunOptions> observedRuns = new CopyOnWriteArrayList<>();
        HarnessChannelExecutor executor = new HarnessChannelExecutor((prompt, options) -> {
            observedRuns.add(options);
            return new KompileCliRunner.Result(true, "TG:" + prompt + ":resume=" + options.resume(), null);
        }, () -> true, tempDir.toFile());

        HarnessChannelAdapters.ClientFactory clients = new HarnessChannelAdapters.ClientFactory() {
            @Override
            public TelegramApiClient telegramClient(String botToken) {
                return new DefaultTelegramApiClient(
                        botToken,
                        apiBase,
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                        MAPPER);
            }
        };

        try (HarnessChannelService service = new HarnessChannelService(
                tempDir.resolve("tg-data"), executor, clients, ignored -> null, null)) {
            service.create(new ChannelConnectionRequest(
                    "tg-ops", "telegram", ChannelChatEngine.KOMPILE_CLI, "coder", null,
                    Map.of("allowedChatIds", List.of(777L)),
                    Map.of("botToken", "123:tg-secret"),
                    true));
            assertTrue(twoReplies.await(8, TimeUnit.SECONDS), "Telegram poller must deliver both turn replies");
            assertEquals(2, observedRuns.size());
            assertFalse(observedRuns.get(0).resume(), "Turn 1 should start a new CLI session (--session-id)");
            assertTrue(observedRuns.get(1).resume(), "Turn 2 must resume the same CLI session (--resume)");
            assertEquals(observedRuns.get(0).sessionId(), observedRuns.get(1).sessionId());
            assertTrue(sentReplies.get(0).contains("TG:hello turn 1:resume=false"));
            assertTrue(sentReplies.get(1).contains("TG:hello turn 2:resume=true"));
        } finally {
            tgApi.stop(0);
        }
    }

    @Test
    void emailHarnessAdapterEnforcesDmarcAndRepliesAndSecretCipherRoundTrips() throws Exception {
        ChannelSecretCipher cipher = new ChannelSecretCipher(tempDir.resolve("cipher-data"), null);
        String encrypted = cipher.encrypt("super-secret-bot-token");
        assertNotEquals("super-secret-bot-token", encrypted);
        ChannelSecretCipher reopened = new ChannelSecretCipher(tempDir.resolve("cipher-data"), null);
        assertEquals("super-secret-bot-token", reopened.decrypt(encrypted));

        List<String> sentReplies = new CopyOnWriteArrayList<>();
        CountDownLatch replied = new CountDownLatch(1);
        AtomicReference<EmailClient.EmailMessageHandler> handlerRef = new AtomicReference<>();

        EmailClient fakeEmailClient = new EmailClient() {
            private volatile boolean up;
            @Override public void start(EmailConfig config) {
                up = true;
                if (handlerRef.get() != null) handlerRef.get().onReady();
            }
            @Override public void stop() { up = false; }
            @Override public boolean isRunning() { return up; }
            @Override public void sendEmail(String to, String subject, String body) { sentReplies.add(to + ":" + body); }
            @Override public void sendReply(String to, String subject, String body, String inReplyTo) {
                sentReplies.add(to + "|" + subject + "|" + body);
                replied.countDown();
            }
            @Override public List<EmailMessage> fetchUnread() { return List.of(); }
            @Override public void markAsRead(String messageId) {}
            @Override public void addMessageHandler(EmailMessageHandler handler) { handlerRef.set(handler); }
            @Override public void removeMessageHandler(EmailMessageHandler handler) { handlerRef.set(null); }
        };

        HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> new KompileCliRunner.Result(true, "Email answer for: " + prompt, null),
                () -> true, tempDir.toFile());

        HarnessChannelAdapters.ClientFactory clients = new HarnessChannelAdapters.ClientFactory() {
            @Override public EmailClient emailClient() { return fakeEmailClient; }
        };

        try (HarnessChannelService service = new HarnessChannelService(
                tempDir.resolve("email-data"), executor, clients, ignored -> null, null)) {
            service.create(new ChannelConnectionRequest(
                    "mail-ops", "email", ChannelChatEngine.KOMPILE_CLI, "coder", null,
                    Map.of(
                            "imapHost", "imap.example.com",
                            "smtpHost", "smtp.example.com",
                            "username", "bot@example.com",
                            "fromAddress", "bot@example.com",
                            "trustedAuthenticationServer", "mx.example.com",
                            "allowedSenders", List.of("alice@example.com")),
                    Map.of("password", "app-pass"),
                    true));
            assertEquals(ChannelConnectionView.RuntimeState.RUNNING, service.get("mail-ops").runtimeState());

            // Unauthenticated sender (DMARC failed) must be ignored
            handlerRef.get().onMessage(new EmailClient.EmailMessage(
                    "<m0@example.com>", "alice@example.com", "Alice", "bot@example.com",
                    "Spoofed", "bad", "bad", null, System.currentTimeMillis(),
                    "alice@example.com", null, null, false, List.of()));
            // Authenticated sender must trigger harness reply
            handlerRef.get().onMessage(new EmailClient.EmailMessage(
                    "<m1@example.com>", "alice@example.com", "Alice", "bot@example.com",
                    "Status", "please report", "please report", null, System.currentTimeMillis(),
                    "alice@example.com", null, null, true, List.of()));

            assertTrue(replied.await(5, TimeUnit.SECONDS), "Authenticated email must receive harness reply");
            assertEquals(1, sentReplies.size());
            assertTrue(sentReplies.get(0).contains("Email answer for: Subject: Status"));
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(50L);
        }
        assertTrue(condition.getAsBoolean(), "Condition did not become true within timeout");
    }

    private static void writeJson(com.sun.net.httpserver.HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, status == 204 ? -1 : bytes.length);
        if (status != 204) {
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        }
        ex.close();
    }

    private static String hmacSha256(String secret, byte[] payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(payload));
    }

    /** Minimal pure-JDK RFC-6455 WebSocket server for deterministic wire-level tests. */
    static final class TinyWebSocketServer implements AutoCloseable {
        @FunctionalInterface interface FrameHandler { void onText(WsConn conn, String text); }
        @FunctionalInterface interface OpenHandler { void onOpen(WsConn conn); }

        private final ServerSocket server;
        private final FrameHandler onText;
        private final OpenHandler onOpen;
        private final List<WsConn> connections = new CopyOnWriteArrayList<>();
        private volatile boolean running = true;

        TinyWebSocketServer(FrameHandler onText, OpenHandler onOpen) throws IOException {
            this.server = new ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"));
            this.onText = onText;
            this.onOpen = onOpen;
        }

        int port() { return server.getLocalPort(); }

        void start() {
            Thread accept = new Thread(() -> {
                while (running) {
                    try {
                        Socket socket = server.accept();
                        Thread client = new Thread(() -> handleClient(socket), "tiny-ws-client");
                        client.setDaemon(true);
                        client.start();
                    } catch (IOException ignored) {
                        if (!running) break;
                    }
                }
            }, "tiny-ws-accept");
            accept.setDaemon(true);
            accept.start();
        }

        void broadcast(String text) {
            connections.forEach(c -> c.sendText(text));
        }

        void closeAll(int code, String reason) {
            connections.forEach(c -> c.sendClose(code, reason));
        }

        private void handleClient(Socket socket) {
            try {
                InputStream in = new BufferedInputStream(socket.getInputStream());
                OutputStream out = socket.getOutputStream();
                String key = readUpgradeKey(in);
                if (key == null) { socket.close(); return; }
                String accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1").digest(
                                (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.UTF_8)));
                String response = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                WsConn conn = new WsConn(socket, out);
                connections.add(conn);
                onOpen.onOpen(conn);

                while (running && !socket.isClosed()) {
                    int b0 = in.read();
                    if (b0 < 0) break;
                    int b1 = in.read();
                    if (b1 < 0) break;
                    int opcode = b0 & 0x0F;
                    boolean masked = (b1 & 0x80) != 0;
                    long len = b1 & 0x7F;
                    if (len == 126) {
                        len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
                    } else if (len == 127) {
                        len = 0;
                        for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xFF);
                    }
                    byte[] mask = masked ? in.readNBytes(4) : null;
                    byte[] payload = in.readNBytes((int) len);
                    if (masked && mask != null) {
                        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                    }
                    if (opcode == 0x8) {
                        conn.sendClose(1000, "bye");
                        break;
                    }
                    if (opcode == 0x1) {
                        onText.onText(conn, new String(payload, StandardCharsets.UTF_8));
                    }
                }
            } catch (Exception ignored) {
                // Socket closed.
            }
        }

        private static String readUpgradeKey(InputStream in) throws IOException {
            ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
            int matched = 0;
            while (matched < 4) {
                int b = in.read();
                if (b < 0) return null;
                headerBytes.write(b);
                if ((matched == 0 || matched == 2) && b == '\r') matched++;
                else if ((matched == 1 || matched == 3) && b == '\n') matched++;
                else matched = (b == '\r') ? 1 : 0;
            }
            for (String line : headerBytes.toString(StandardCharsets.US_ASCII).split("\r\n")) {
                if (line.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                    return line.substring("sec-websocket-key:".length()).trim();
                }
            }
            return null;
        }

        @Override
        public void close() throws IOException {
            running = false;
            for (WsConn c : connections) {
                try { c.socket.close(); } catch (IOException ignored) {}
            }
            server.close();
        }

        static final class WsConn {
            private final Socket socket;
            private final OutputStream out;

            WsConn(Socket socket, OutputStream out) {
                this.socket = socket;
                this.out = out;
            }

            synchronized void sendText(String text) {
                sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
            }

            synchronized void sendClose(int code, String reason) {
                byte[] reasonBytes = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
                byte[] body = new byte[2 + reasonBytes.length];
                body[0] = (byte) ((code >> 8) & 0xFF);
                body[1] = (byte) (code & 0xFF);
                System.arraycopy(reasonBytes, 0, body, 2, reasonBytes.length);
                sendFrame(0x8, body);
                try { socket.close(); } catch (IOException ignored) {}
            }

            private void sendFrame(int opcode, byte[] payload) {
                try {
                    ByteArrayOutputStream frame = new ByteArrayOutputStream();
                    frame.write(0x80 | (opcode & 0x0F));
                    if (payload.length <= 125) {
                        frame.write(payload.length);
                    } else if (payload.length <= 65535) {
                        frame.write(126);
                        frame.write((payload.length >> 8) & 0xFF);
                        frame.write(payload.length & 0xFF);
                    } else {
                        frame.write(127);
                        for (int i = 7; i >= 0; i--) frame.write((int) ((payload.length >> (8 * i)) & 0xFF));
                    }
                    frame.write(payload);
                    out.write(frame.toByteArray());
                    out.flush();
                } catch (IOException ignored) {}
            }
        }
    }
}
