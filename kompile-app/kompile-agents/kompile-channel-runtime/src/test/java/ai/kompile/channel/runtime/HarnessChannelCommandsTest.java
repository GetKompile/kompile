/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.channel.runtime;

import ai.kompile.channel.api.ChannelChatEngine;
import ai.kompile.channel.api.ChannelConnectionRequest;
import ai.kompile.cli.common.chat.SessionChannelInbox;
import ai.kompile.cli.common.chat.sources.CliLiveEventLog;
import ai.kompile.cli.common.kourier.KourierModels;
import ai.kompile.cli.common.kourier.KourierScheduleStore;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.gateway.core.gateway.channel.ChannelAdapter;
import ai.kompile.gateway.core.gateway.channel.EmailClient;
import ai.kompile.kclaw.gateway.channel.DefaultWhatsAppApiClient;
import ai.kompile.kclaw.task.KompileCliRunner;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class HarnessChannelCommandsTest {

    @TempDir
    Path tempDir;

    @Test
    void supportsInChannelCommandsWorkspaceSwitchInstanceAttachAndSessionReset() throws Exception {
        Path repoA = Files.createDirectory(tempDir.resolve("repo-a"));
        Path repoB = Files.createDirectory(tempDir.resolve("repo-b"));

        InstanceInfo instB = new InstanceInfo(
                "chat-repo-b", "chat-harness", 8081, ProcessHandle.current().pid(),
                "kompile-chat-harness.jar", repoB.toString(), Instant.now());

        List<KompileCliRunner.RunOptions> runs = new CopyOnWriteArrayList<>();
        List<String> replies = new CopyOnWriteArrayList<>();

        ChannelAdapter.MessageResponder responder = new ChannelAdapter.MessageResponder() {
            @Override public void reply(ChannelAdapter.OutgoingMessage message) { replies.add(message.content()); }
            @Override public void replyError(String error) { replies.add("ERR:" + error); }
            @Override public void typing() {}
        };

        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> {
                    runs.add(options);
                    return new KompileCliRunner.Result(true, "ok:" + prompt, null);
                },
                () -> true,
                tempDir.toFile(),
                () -> List.of(instB))) {

            // 1. /help
            send(executor, responder, "conn1", repoA.toString(), null, "/help");
            assertTrue(replies.get(replies.size() - 1).contains("/instances"));

            // 2. /status reflects connection workingDirectory
            send(executor, responder, "conn1", repoA.toString(), null, "/status");
            String status1 = replies.get(replies.size() - 1);
            assertTrue(status1.contains(repoA.toString()));
            assertTrue(status1.contains("1 live registered"));

            // 3. /instances lists registered harness instances
            send(executor, responder, "conn1", repoA.toString(), null, "/instances");
            assertTrue(replies.get(replies.size() - 1).contains("chat-repo-b"));

            // 4. /use chat-repo-b switches workspace to repoB
            send(executor, responder, "conn1", repoA.toString(), null, "/use chat-repo-b");
            assertTrue(replies.get(replies.size() - 1).contains("Attached to harness instance 'chat-repo-b'"));

            // 5. /agent + /model overrides
            send(executor, responder, "conn1", repoA.toString(), null, "/agent researcher");
            send(executor, responder, "conn1", repoA.toString(), null, "/model claude-opus");

            // 6. Regular chat turn picks up repoB, researcher, claude-opus, resume=false
            send(executor, responder, "conn1", repoA.toString(), null, "summarize git status");
            assertEquals(1, runs.size());
            assertEquals(repoB.toFile(), runs.get(0).workingDirectory());
            assertEquals("researcher", runs.get(0).agentName());
            assertEquals("claude-opus", runs.get(0).model());
            assertFalse(runs.get(0).resume());
            String firstSession = runs.get(0).sessionId();

            // 7. Second chat turn resumes the same session
            send(executor, responder, "conn1", repoA.toString(), null, "follow up");
            assertEquals(2, runs.size());
            assertTrue(runs.get(1).resume());
            assertEquals(firstSession, runs.get(1).sessionId());

            // 8. /new resets session epoch -> fresh sessionId & resume=false
            send(executor, responder, "conn1", repoA.toString(), null, "/new");
            send(executor, responder, "conn1", repoA.toString(), null, "fresh topic");
            assertEquals(3, runs.size());
            assertFalse(runs.get(2).resume());
            assertNotEquals(firstSession, runs.get(2).sessionId());

            // 9. /cd back to repoA + email-style Subject wrapper command
            send(executor, responder, "conn1", repoA.toString(), null, "Subject: cmd\n\n/cd " + repoA);
            assertTrue(replies.get(replies.size() - 1).contains(repoA.toString()));
            send(executor, responder, "conn1", repoA.toString(), null, "check pom");
            assertEquals(repoA.toFile(), runs.get(3).workingDirectory());
        }
    }

    @Test
    void supportsBangPrefixAliasesForSlackAndDiscord() throws Exception {
        Path repoA = Files.createDirectory(tempDir.resolve("bang-a"));
        List<String> prompts = new CopyOnWriteArrayList<>();
        List<KompileCliRunner.RunOptions> runs = new CopyOnWriteArrayList<>();
        List<String> replies = new CopyOnWriteArrayList<>();

        ChannelAdapter.MessageResponder responder = new ChannelAdapter.MessageResponder() {
            @Override public void reply(ChannelAdapter.OutgoingMessage message) { replies.add(message.content()); }
            @Override public void replyError(String error) { replies.add("ERR:" + error); }
            @Override public void typing() {}
        };

        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> {
                    prompts.add(prompt);
                    runs.add(options);
                    return new KompileCliRunner.Result(true, "ok:" + prompt, null);
                },
                () -> true,
                tempDir.toFile(),
                List::of)) {

            send(executor, responder, "slack1", null, null, "!help");
            assertTrue(replies.get(replies.size() - 1).contains("!status"));

            send(executor, responder, "slack1", null, null, "!agent planner");
            send(executor, responder, "slack1", null, null, "!model gpt-5");
            send(executor, responder, "slack1", null, null, "!cd " + repoA);
            send(executor, responder, "slack1", null, null, "!status");
            String status = replies.get(replies.size() - 1);
            assertTrue(status.contains("planner"));
            assertTrue(status.contains("gpt-5"));
            assertTrue(status.contains(repoA.toString()));

            // Unknown !command is forwarded normally to the harness agent
            send(executor, responder, "slack1", null, null, "!explain this error");
            assertEquals(1, prompts.size());
            assertEquals("!explain this error", prompts.get(0));
            assertEquals("planner", runs.get(0).agentName());
            assertEquals("gpt-5", runs.get(0).model());
            assertEquals(repoA.toFile(), runs.get(0).workingDirectory());
        }
    }

    @Test
    void persistsSessionsAndOverridesAcrossRestart() throws Exception {
        Path repoA = Files.createDirectory(tempDir.resolve("persist-a"));
        Path stateFile = tempDir.resolve("kclaw/harness-channel-sessions.json");
        List<KompileCliRunner.RunOptions> runs = new CopyOnWriteArrayList<>();
        List<String> replies = new CopyOnWriteArrayList<>();

        ChannelAdapter.MessageResponder responder = new ChannelAdapter.MessageResponder() {
            @Override public void reply(ChannelAdapter.OutgoingMessage message) { replies.add(message.content()); }
            @Override public void replyError(String error) { replies.add("ERR:" + error); }
            @Override public void typing() {}
        };

        String firstSession;
        try (HarnessChannelExecutor first = new HarnessChannelExecutor(
                (prompt, options) -> {
                    runs.add(options);
                    return new KompileCliRunner.Result(true, "ok:" + prompt, null);
                },
                () -> true,
                tempDir.toFile(),
                List::of,
                stateFile,
                HarnessChannelExecutor.DEFAULT_TYPING_INTERVAL_MS)) {
            send(first, responder, "disc1", null, null, "!agent architect");
            send(first, responder, "disc1", null, null, "!model claude-sonnet");
            send(first, responder, "disc1", null, null, "!cd " + repoA);
            send(first, responder, "disc1", null, null, "!new");
            send(first, responder, "disc1", null, null, "turn one");
            assertEquals(1, runs.size());
            assertFalse(runs.get(0).resume());
            firstSession = runs.get(0).sessionId();
        }
        assertTrue(Files.isRegularFile(stateFile));

        try (HarnessChannelExecutor restarted = new HarnessChannelExecutor(
                (prompt, options) -> {
                    runs.add(options);
                    return new KompileCliRunner.Result(true, "ok:" + prompt, null);
                },
                () -> true,
                tempDir.toFile(),
                List::of,
                stateFile,
                HarnessChannelExecutor.DEFAULT_TYPING_INTERVAL_MS)) {
            send(restarted, responder, "disc1", null, null, "turn two after restart");
            assertEquals(2, runs.size());
            assertTrue(runs.get(1).resume());
            assertEquals(firstSession, runs.get(1).sessionId());
            assertEquals("architect", runs.get(1).agentName());
            assertEquals("claude-sonnet", runs.get(1).model());
            assertEquals(repoA.toFile(), runs.get(1).workingDirectory());
        }
    }

    @Test
    void refreshesTypingIndicatorDuringSlowTurn() throws Exception {
        AtomicInteger typingTicks = new AtomicInteger(0);
        List<String> replies = new CopyOnWriteArrayList<>();

        ChannelAdapter.MessageResponder responder = new ChannelAdapter.MessageResponder() {
            @Override public void reply(ChannelAdapter.OutgoingMessage message) { replies.add(message.content()); }
            @Override public void replyError(String error) { replies.add("ERR:" + error); }
            @Override public void typing() { typingTicks.incrementAndGet(); }
        };

        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> {
                    try {
                        Thread.sleep(110L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new KompileCliRunner.Result(true, "done", null);
                },
                () -> true,
                tempDir.toFile(),
                List::of,
                null,
                25L)) {
            send(executor, responder, "disc-slow", null, null, "long task");
            int afterTurn = typingTicks.get();
            assertTrue(afterTurn >= 3, "Expected initial typing + periodic keepalive ticks, got " + afterTurn);
            Thread.sleep(70L);
            assertEquals(afterTurn, typingTicks.get(), "Typing keepalive must stop after turn completes");
            assertEquals(List.of("done"), replies);
        }
    }

    @Test
    void webhookServerVerifiesWhatsAppChallengeAndSignedPayload() throws Exception {
        Path dataDir = Files.createDirectory(tempDir.resolve("wa-data"));
        HttpServer mockMeta = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockMeta.createContext("/", ex -> {
            byte[] ok = "{\"id\":\"1234567890\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
        });
        mockMeta.start();
        String apiBase = "http://127.0.0.1:" + mockMeta.getAddress().getPort();
        HarnessChannelAdapters.ClientFactory clients = new HarnessChannelAdapters.ClientFactory() {
            @Override
            public DefaultWhatsAppApiClient whatsAppClient() {
                return new DefaultWhatsAppApiClient(
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                        JsonUtils.standardMapper(),
                        apiBase);
            }
        };

        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> new KompileCliRunner.Result(true, "ok", null),
                () -> true,
                tempDir.toFile());
             HarnessChannelService service = new HarnessChannelService(
                     dataDir, executor, clients, ignored -> null, null);
             HarnessWebhookServer server = new HarnessWebhookServer(service, "127.0.0.1", 0)) {

            service.create(new ChannelConnectionRequest(
                    "wa-smoke",
                    "whatsapp",
                    ChannelChatEngine.KOMPILE_CLI,
                    "coder",
                    null,
                    Map.of("phoneNumberId", "1234567890", "allowAllInbound", true),
                    Map.of(
                            "accessToken", "test-wa-token",
                            "verifyToken", "verify-me-123",
                            "appSecret", "super-secret-key"),
                    true));
            server.start();

            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<String> health = http.send(
                    HttpRequest.newBuilder(URI.create(server.baseUrl() + "/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());
            assertEquals("ok", health.body());

            HttpResponse<String> okVerify = http.send(
                    HttpRequest.newBuilder(URI.create(server.whatsAppWebhookUrl()
                            + "?hub.mode=subscribe&hub.verify_token=verify-me-123&hub.challenge=ch42")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, okVerify.statusCode());
            assertEquals("ch42", okVerify.body());

            HttpResponse<String> badVerify = http.send(
                    HttpRequest.newBuilder(URI.create(server.whatsAppWebhookUrl()
                            + "?hub.mode=subscribe&hub.verify_token=wrong&hub.challenge=ch42")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, badVerify.statusCode());

            String payload = "{\"object\":\"whatsapp_business_account\",\"entry\":[]}";
            HttpResponse<String> badSig = http.send(
                    HttpRequest.newBuilder(URI.create(server.whatsAppWebhookUrl()))
                            .header("Content-Type", "application/json")
                            .header("X-Hub-Signature-256", "sha256=deadbeef")
                            .POST(HttpRequest.BodyPublishers.ofString(payload))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, badSig.statusCode());

            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec("super-secret-key".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String sig = "sha256=" + HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
            HttpResponse<String> okPost = http.send(
                    HttpRequest.newBuilder(URI.create(server.whatsAppWebhookUrl()))
                            .header("Content-Type", "application/json")
                            .header("X-Hub-Signature-256", sig)
                            .POST(HttpRequest.BodyPublishers.ofString(payload))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, okPost.statusCode());
        } finally {
            mockMeta.stop(0);
        }
    }

    @Test
    void attachesToLiveInteractiveCliChatAndSavedWebChat() throws Exception {
        Path conversationsDir = Files.createDirectory(tempDir.resolve("conversations"));
        Path repoSaved = Files.createDirectory(tempDir.resolve("saved-repo"));
        Path stateFile = tempDir.resolve("kclaw/harness-channel-sessions.json");

        // 1. Live interactive CLI chat listener
        SessionChannelInbox.registerListener(conversationsDir, "live-chat-1");
        List<SessionChannelInbox.Request> liveReceived = new CopyOnWriteArrayList<>();
        Thread liveReplSim = new Thread(() -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                List<SessionChannelInbox.Request> pending =
                        SessionChannelInbox.claimPendingRequests(conversationsDir, "live-chat-1");
                for (SessionChannelInbox.Request req : pending) {
                    liveReceived.add(req);
                    try {
                        SessionChannelInbox.writeResponse(
                                conversationsDir, "live-chat-1", req.requestId(),
                                true, "live-reply:" + req.prompt(), null);
                    } catch (Exception ignored) {}
                }
                if (!liveReceived.isEmpty()) return;
                try { Thread.sleep(25L); } catch (InterruptedException e) { return; }
            }
        }, "sim-live-repl");
        liveReplSim.setDaemon(true);
        liveReplSim.start();

        // 2. Saved/web Kompile chat transcript
        Files.writeString(conversationsDir.resolve("saved-chat-2.txt"),
                "──── Conversation: saved-chat-2 ────\n"
                        + "Started: 2026-12-10 10:00:00\n"
                        + "Directory: " + repoSaved + "\n"
                        + "[title] Release Checklist\n\n"
                        + "──────────────────────────────────\n\n"
                        + "> hello\n\n"
                        + "hi there\n",
                StandardCharsets.UTF_8);

        List<KompileCliRunner.RunOptions> cliRuns = new CopyOnWriteArrayList<>();
        List<String> replies = new CopyOnWriteArrayList<>();
        ChannelAdapter.MessageResponder responder = new ChannelAdapter.MessageResponder() {
            @Override public void reply(ChannelAdapter.OutgoingMessage message) { replies.add(message.content()); }
            @Override public void replyError(String error) { replies.add("ERR:" + error); }
            @Override public void typing() {}
        };

        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> {
                    cliRuns.add(options);
                    return new KompileCliRunner.Result(true, "cli-reply:" + prompt, null);
                },
                () -> true,
                tempDir.toFile(),
                List::of,
                stateFile,
                conversationsDir,
                HarnessChannelExecutor.DEFAULT_TYPING_INTERVAL_MS)) {

            // !sessions lists both the live interactive chat and the saved/web chat
            send(executor, responder, "slack-eng", null, null, "!sessions");
            String sessionsList = replies.get(replies.size() - 1);
            assertTrue(sessionsList.contains("live-chat-1"));
            assertTrue(sessionsList.contains("LIVE interactive CLI"));
            assertTrue(sessionsList.contains("saved-chat-2"));

            // !attach live-chat-1 delivers straight through SessionChannelInbox (no kompile exec spawn)
            send(executor, responder, "slack-eng", null, null, "!attach live-chat-1");
            assertTrue(replies.get(replies.size() - 1).contains("LIVE interactive CLI"));
            send(executor, responder, "slack-eng", null, null, "check the build");
            assertEquals("live-reply:check the build", replies.get(replies.size() - 1));
            assertEquals(1, liveReceived.size());
            assertTrue(cliRuns.isEmpty(), "Live interactive chat should handle turn via inbox, not kompile exec");

            // !attach saved-chat-2 resumes that transcript via kompile exec with channel attribution + live event log
            send(executor, responder, "slack-eng", null, null, "!attach saved-chat-2");
            send(executor, responder, "slack-eng", null, null, "continue release");
            assertEquals(1, cliRuns.size());
            assertEquals("saved-chat-2", cliRuns.get(0).sessionId());
            assertTrue(cliRuns.get(0).resume());
            assertEquals("cli-reply:[slack-eng:alice] continue release", replies.get(replies.size() - 1));
            Path liveEvents = CliLiveEventLog.logFile(conversationsDir, "saved-chat-2");
            assertTrue(Files.isRegularFile(liveEvents),
                    "Attached web/saved session must emit live-events.jsonl so Web Harness appends the incoming user message");
            String liveJsonl = Files.readString(liveEvents, StandardCharsets.UTF_8);
            assertTrue(liveJsonl.contains("[slack-eng:alice] continue release"), liveJsonl);
            assertTrue(liveJsonl.contains("\"type\":\"turn_end\""), liveJsonl);

            // !detach returns to the channel's own dedicated session
            send(executor, responder, "slack-eng", null, null, "!detach");
            send(executor, responder, "slack-eng", null, null, "back to channel");
            assertEquals(2, cliRuns.size());
            assertTrue(cliRuns.get(1).sessionId().startsWith("channel-"));
            assertFalse(cliRuns.get(1).resume());

            // Session UUID pasted into harnessInstance (with sessionId blank) still routes to that session
            send(executor, responder, "slack-eng", null, "saved-chat-2", "routed via harnessInstance");
            assertEquals(3, cliRuns.size());
            assertEquals("saved-chat-2", cliRuns.get(2).sessionId());
            assertTrue(cliRuns.get(2).resume());
        } finally {
            SessionChannelInbox.unregisterListener(conversationsDir, "live-chat-1");
        }
    }

    @Test
    void supportsMultipleConcurrentConnectionsPerProvider() throws Exception {
        Path dataDir = Files.createDirectory(tempDir.resolve("multi-data"));
        HttpServer mockMeta = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockMeta.createContext("/", ex -> {
            byte[] ok = "{\"id\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, ok.length);
            ex.getResponseBody().write(ok);
            ex.close();
        });
        mockMeta.start();
        String apiBase = "http://127.0.0.1:" + mockMeta.getAddress().getPort();

        List<EmailClient.EmailConfig> startedEmailConfigs = new CopyOnWriteArrayList<>();
        HarnessChannelAdapters.ClientFactory clients = new HarnessChannelAdapters.ClientFactory() {
            @Override
            public DefaultWhatsAppApiClient whatsAppClient() {
                return new DefaultWhatsAppApiClient(
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                        JsonUtils.standardMapper(),
                        apiBase);
            }

            @Override
            public EmailClient emailClient() {
                return new EmailClient() {
                    private volatile boolean running;
                    @Override public void start(EmailConfig config) { startedEmailConfigs.add(config); running = true; }
                    @Override public void stop() { running = false; }
                    @Override public boolean isRunning() { return running; }
                    @Override public List<EmailMessage> fetchUnread() { return List.of(); }
                    @Override public void markAsRead(String messageId) {}
                    @Override public void sendEmail(String to, String subject, String body) {}
                    @Override public void sendReply(String to, String subject, String body, String replyToMessageId) {}
                    @Override public void addMessageHandler(EmailMessageHandler handler) {}
                    @Override public void removeMessageHandler(EmailMessageHandler handler) {}
                };
            }
        };

        CountDownLatch salesHit = new CountDownLatch(1);
        CountDownLatch supportHit = new CountDownLatch(1);
        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> {
                    if (prompt.contains("from-sales")) salesHit.countDown();
                    if (prompt.contains("from-support")) supportHit.countDown();
                    return new KompileCliRunner.Result(true, "ok:" + prompt, null);
                },
                () -> true,
                tempDir.toFile());
             HarnessChannelService service = new HarnessChannelService(
                     dataDir, executor, clients, ignored -> null, null);
             HarnessWebhookServer webhook = new HarnessWebhookServer(service, "127.0.0.1", 0)) {

            // Two Email connections with distinct accounts and IMAP folders
            service.create(new ChannelConnectionRequest(
                    "email-work", "email", ChannelChatEngine.KOMPILE_CLI, "coder", null,
                    Map.of("imapHost", "imap.work.test", "smtpHost", "smtp.work.test",
                            "username", "work@test", "fromAddress", "work@test",
                            "trustedAuthenticationServer", "mx.work.test", "imapFolder", "INBOX"),
                    Map.of("password", "pw1"), true));
            service.create(new ChannelConnectionRequest(
                    "email-alerts", "email", ChannelChatEngine.KOMPILE_CLI, "coder", null,
                    Map.of("imapHost", "imap.ops.test", "smtpHost", "smtp.ops.test",
                            "username", "ops@test", "fromAddress", "ops@test",
                            "trustedAuthenticationServer", "mx.ops.test", "imapFolder", "Alerts"),
                    Map.of("password", "pw2"), true));

            assertEquals(2, startedEmailConfigs.size());
            assertTrue(startedEmailConfigs.stream().anyMatch(c -> "INBOX".equals(c.effectiveImapFolder())));
            assertTrue(startedEmailConfigs.stream().anyMatch(c -> "Alerts".equals(c.effectiveImapFolder())));

            // Two WhatsApp connections sharing one webhook URL routed by phoneNumberId & verifyToken
            service.create(new ChannelConnectionRequest(
                    "wa-sales", "whatsapp", ChannelChatEngine.KOMPILE_CLI, "coder", null,
                    Map.of("phoneNumberId", "1111111111", "allowAllInbound", true),
                    Map.of("accessToken", "tok1", "verifyToken", "verify-sales", "appSecret", "sec-sales"), true));
            service.create(new ChannelConnectionRequest(
                    "wa-support", "whatsapp", ChannelChatEngine.KOMPILE_CLI, "coder", null,
                    Map.of("phoneNumberId", "2222222222", "allowAllInbound", true),
                    Map.of("accessToken", "tok2", "verifyToken", "verify-support", "appSecret", "sec-support"), true));
            webhook.start();

            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<String> v1 = http.send(HttpRequest.newBuilder(URI.create(
                    webhook.whatsAppWebhookUrl() + "?hub.mode=subscribe&hub.verify_token=verify-sales&hub.challenge=c1")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> v2 = http.send(HttpRequest.newBuilder(URI.create(
                    webhook.whatsAppWebhookUrl() + "?hub.mode=subscribe&hub.verify_token=verify-support&hub.challenge=c2")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals("c1", v1.body());
            assertEquals("c2", v2.body());

            String salesPayload = "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"changes\":[{\"value\":{"
                    + "\"metadata\":{\"phone_number_id\":\"1111111111\"},"
                    + "\"messages\":[{\"id\":\"w1\",\"from\":\"15550001\",\"timestamp\":\"1700000000\",\"type\":\"text\",\"text\":{\"body\":\"from-sales\"}}]"
                    + "}}]}]}";
            String supportPayload = "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"changes\":[{\"value\":{"
                    + "\"metadata\":{\"phone_number_id\":\"2222222222\"},"
                    + "\"messages\":[{\"id\":\"w2\",\"from\":\"15550002\",\"timestamp\":\"1700000000\",\"type\":\"text\",\"text\":{\"body\":\"from-support\"}}]"
                    + "}}]}]}";

            assertEquals(200, postSigned(http, webhook.whatsAppWebhookUrl(), salesPayload, "sec-sales"));
            assertEquals(200, postSigned(http, webhook.whatsAppWebhookUrl(), supportPayload, "sec-support"));
            assertTrue(salesHit.await(5, TimeUnit.SECONDS));
            assertTrue(supportHit.await(5, TimeUnit.SECONDS));
            assertEquals(4, service.list().size());
        } finally {
            mockMeta.stop(0);
        }
    }

    @Test
    void routesEmailReplyWithKourierChatTagToMatchingScheduleSessionAndWorkspace() throws Exception {
        Path kompileHome = Files.createDirectory(tempDir.resolve("kourier-home"));
        Path conversationsDir = Files.createDirectory(kompileHome.resolve("conversations"));
        Path evalsRepo = Files.createDirectory(tempDir.resolve("evals-repo"));
        Path defaultRepo = Files.createDirectory(tempDir.resolve("default-repo"));
        Path stateFile = kompileHome.resolve("kclaw/harness-channel-sessions.json");

        KourierScheduleStore store = new KourierScheduleStore(kompileHome);
        KourierModels.ScheduleItem schedule = store.upsert(new KourierModels.ScheduleItem(
                "ksc-52a83bd7",
                "Agent Evals Watch",
                KourierModels.ScheduleKind.RECURRING_TASK,
                KourierModels.ScheduleType.CRON,
                null,
                "40 3 * * *",
                "Asia/Tokyo",
                KourierModels.LOCAL_PEER,
                evalsRepo.toString(),
                "kourier-ksc-52a83bd7",
                "Watch agent evals",
                KourierModels.ScheduleActionMode.RUN_PROMPT,
                KourierModels.ScheduleStatus.ACTIVE,
                null, null, null, null, 0, null, null,
                KourierScheduleStore.SOURCE_KOURIER,
                null, null, null, null, null));
        assertEquals("kourier-ksc-52a83bd7", schedule.targetSessionId());

        List<KompileCliRunner.RunOptions> runs = new CopyOnWriteArrayList<>();
        List<String> replies = new CopyOnWriteArrayList<>();
        ChannelAdapter.MessageResponder responder = new ChannelAdapter.MessageResponder() {
            @Override public void reply(ChannelAdapter.OutgoingMessage message) { replies.add(message.content()); }
            @Override public void replyError(String error) { replies.add("ERR:" + error); }
            @Override public void typing() {}
        };

        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, options) -> {
                    runs.add(options);
                    return new KompileCliRunner.Result(true, "routed:" + options.sessionId(), null);
                },
                () -> true,
                defaultRepo.toFile(),
                List::of,
                stateFile,
                conversationsDir,
                HarnessChannelExecutor.DEFAULT_TYPING_INTERVAL_MS)) {

            // 1. Replying to a morning digest referencing kourier-ksc-52a83bd7 routes directly to that Kourier session & repo
            ChannelAdapter.IncomingMessage digestReply = new ChannelAdapter.IncomingMessage(
                    "email-1", "agibsonccc@gmail.com", "Adam",
                    "Subject: Re: [Daily Agent Evals — 2026-12-29]\n\nApprove #1 and start implementing\n\n> Chat ID: kourier-ksc-52a83bd7",
                    "email", System.currentTimeMillis(), "orig-1",
                    Map.of("subject", "Re: [Daily Agent Evals — 2026-12-29]", "reply_to", "agibsonccc@gmail.com"));
            executor.dispatch("email", "coder", null, defaultRepo.toString(), null, "default-pinned-session",
                    digestReply, responder).get(5, TimeUnit.SECONDS);

            assertEquals(1, runs.size());
            assertEquals("kourier-ksc-52a83bd7", runs.get(0).sessionId());
            assertTrue(runs.get(0).resume());
            assertEquals(evalsRepo.toFile(), runs.get(0).workingDirectory());
            assertEquals("routed:kourier-ksc-52a83bd7", replies.get(replies.size() - 1));

            // 2. Unknown / unregistered kourier-ksc tag is NOT hijacked; falls back to the pinned connection session
            ChannelAdapter.IncomingMessage spoofed = new ChannelAdapter.IncomingMessage(
                    "email-2", "agibsonccc@gmail.com", "Adam",
                    "Subject: Test\n\nCheck kourier-ksc-deadbeef",
                    "email", System.currentTimeMillis(), null,
                    Map.of("subject", "Test"));
            executor.dispatch("email", "coder", null, defaultRepo.toString(), null, "default-pinned-session",
                    spoofed, responder).get(5, TimeUnit.SECONDS);

            assertEquals(2, runs.size());
            assertEquals("default-pinned-session", runs.get(1).sessionId());
            assertEquals(defaultRepo.toFile(), runs.get(1).workingDirectory());
        }
    }

    @Test
    void persistentChatLauncherImmediatelyRepliesWithLiveChatLinkAndDeliversCompletion() throws Exception {
        Path evalsRepo = Files.createDirectories(tempDir.resolve("kompile-repo"));
        Path homeDir = Files.createDirectories(tempDir.resolve("kompile-home-persistent"));
        Path convDir = Files.createDirectories(homeDir.resolve("conversations"));
        KourierScheduleStore store = new KourierScheduleStore(homeDir);
        store.upsert(new KourierModels.ScheduleItem(
                "ksc-52a83bd7",
                "Agent Evals Watch",
                KourierModels.ScheduleKind.RECURRING_TASK,
                KourierModels.ScheduleType.CRON,
                null, "40 3 * * *", "Asia/Tokyo", "local",
                evalsRepo.toString(), "kourier-ksc-52a83bd7",
                "Review evals", KourierModels.ScheduleActionMode.RUN_PROMPT,
                KourierModels.ScheduleStatus.ACTIVE,
                null, null, null, null, 0, null, null, null, null));

        List<String> replies = new CopyOnWriteArrayList<>();
        AtomicInteger tempExecCalls = new AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<KompileCliRunner.Result>> completionHook =
                new java.util.concurrent.atomic.AtomicReference<>();

        ChannelAdapter.MessageResponder responder = new ChannelAdapter.MessageResponder() {
            @Override public void reply(ChannelAdapter.OutgoingMessage message) { replies.add(message.content()); }
            @Override public void replyError(String error) { replies.add("ERROR:" + error); }
            @Override public void typing() {}
        };

        try (HarnessChannelExecutor executor = new HarnessChannelExecutor(
                (prompt, opts) -> {
                    tempExecCalls.incrementAndGet();
                    return new KompileCliRunner.Result(true, "temp-exec-should-not-run", null);
                },
                () -> true,
                tempDir.toFile(),
                List::of,
                homeDir.resolve("state.json"),
                convDir,
                0L)) {
            executor.setPersistentChatLauncher((sessionId, title, prompt, agentName, model, workDir, onComplete) -> {
                completionHook.set(onComplete);
                return new HarnessChannelExecutor.PersistentChatLaunch(
                        "harness-live-1",
                        sessionId,
                        workDir,
                        "https://fedora.tail883e56.ts.net:8081/#/chat?autoConnect=1&peer=local&source=kompile&sessionId=" + sessionId);
            });

            ChannelAdapter.IncomingMessage digestReply = new ChannelAdapter.IncomingMessage(
                    "email-10", "agibsonccc@gmail.com", "Adam",
                    "Subject: Re: [Kourier] Agent Evals Watch\n\nPlease implement the benchmark\n\nChat: kourier-ksc-52a83bd7",
                    "email", System.currentTimeMillis(), "orig-10",
                    Map.of("subject", "Re: [Kourier] Agent Evals Watch", "reply_to", "agibsonccc@gmail.com"));

            executor.dispatch("email", "coder", null, tempDir.toString(), null, "default-session",
                    digestReply, responder).get(5, TimeUnit.SECONDS);

            assertEquals(0, tempExecCalls.get(), "Should launch persistent chat instead of temp kompile exec");
            assertEquals(1, replies.size(), "Should immediately reply with running persistent chat link");
            assertTrue(replies.get(0).contains("running persistent chat"));
            assertTrue(replies.get(0).contains("https://fedora.tail883e56.ts.net:8081/#/chat?autoConnect=1&peer=local&source=kompile&sessionId=kourier-ksc-52a83bd7"));
            assertTrue(replies.get(0).contains("no timeout"));
            assertNotNull(completionHook.get());

            // Simulate the persistent chat completing later (arbitrary duration)
            completionHook.get().accept(new KompileCliRunner.Result(true, "Implemented and verified the benchmark.", null));
            assertEquals(2, replies.size());
            assertTrue(replies.get(1).contains("Implemented and verified the benchmark."));
            assertTrue(replies.get(1).contains("sessionId=kourier-ksc-52a83bd7"));
        }
    }

    private static int postSigned(HttpClient http, String url, String payload, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = "sha256=" + HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        HttpResponse<String> res = http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .header("Content-Type", "application/json")
                        .header("X-Hub-Signature-256", sig)
                        .POST(HttpRequest.BodyPublishers.ofString(payload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return res.statusCode();
    }

    private static void send(
            HarnessChannelExecutor executor,
            ChannelAdapter.MessageResponder responder,
            String conn,
            String workDir,
            String instance,
            String text) throws Exception {
        ChannelAdapter.IncomingMessage msg = new ChannelAdapter.IncomingMessage(
                "m-" + System.nanoTime(), "u1", "alice", text, "c1",
                System.currentTimeMillis(), null, Map.of());
        executor.dispatch(conn, "coder", null, workDir, instance, msg, responder)
                .get(5, TimeUnit.SECONDS);
    }
}
