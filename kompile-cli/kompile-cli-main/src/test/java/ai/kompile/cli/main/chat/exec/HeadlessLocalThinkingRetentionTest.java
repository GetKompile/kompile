/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn;
import ai.kompile.cli.common.chat.sources.adapters.KompileAdapter;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
@Timeout(30)
class HeadlessLocalThinkingRetentionTest {

    @TempDir
    Path project;

    @BeforeEach
    void optOutOfMemoryMandate() throws Exception {
        EnforcerConfig config = new EnforcerConfig();
        config.setMemoryBeforeResponse(false);
        config.save(project);
    }

    @Test
    void localModelChatRetainsThinkingInTranscriptTurnsAcrossMultipleTurns() throws Exception {
        AtomicInteger callCount = new AtomicInteger();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/llm/chat/stream", exchange -> {
            try {
                int n = callCount.incrementAndGet();
                String sse = n == 1
                        ? "event: delta\ndata: {\"text\":\"<think>First local thought</think>First answer\"}\n\n"
                                + "event: done\ndata: {\"rawText\":\"<think>First local thought</think>First answer\","
                                + "\"content\":\"First answer\",\"reasoningContent\":\"First local thought\","
                                + "\"toolCalls\":[],\"parseErrors\":[],\"finishReason\":\"completed\","
                                + "\"promptTokens\":12,\"completionTokens\":8,\"totalTokens\":20}\n\n"
                        : "event: delta\ndata: {\"text\":\"<think>Second local thought</think>Second answer\"}\n\n"
                                + "event: done\ndata: {\"rawText\":\"<think>Second local thought</think>Second answer\","
                                + "\"content\":\"Second answer\",\"reasoningContent\":\"Second local thought\","
                                + "\"toolCalls\":[],\"parseErrors\":[],\"finishReason\":\"completed\","
                                + "\"promptTokens\":18,\"completionTokens\":9,\"totalTokens\":27}\n\n";
                byte[] resp = sse.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            String sessionId = "local-thinking-" + UUID.randomUUID();

            ChatConfig cfg1 = new ChatConfig("kompile-local", null, "qwen3-local", baseUrl);
            List<HeadlessRunEvent> events1 = new CopyOnWriteArrayList<>();
            HeadlessAgentRunner.Options opts1 = new HeadlessAgentRunner.Options(
                    "First question", sessionId, true, null, null,
                    HeadlessAgentRunner.OutputMode.JSON, project, 0, null, null, null,
                    events1::add, cfg1, null, false, false, null, true)
                    .withWebInput(new WebChatInput(WebChatInput.VERSION, "First question", "", sessionId))
                    .withSessionStateStore(new ChatSessionStateStore(project.resolve("web-state")));
            HeadlessAgentRunner.Result res1 = new HeadlessAgentRunner().run(opts1);
            assertEquals(0, res1.exitCode(), events1.toString());
            assertEquals("First answer", res1.text());
            String streamedThinking1 = events1.stream()
                    .filter(e -> e.type() == HeadlessRunEvent.Type.THINKING_DELTA)
                    .map(HeadlessRunEvent::text)
                    .collect(Collectors.joining());
            assertEquals("First local thought", streamedThinking1);

            ChatConfig cfg2 = new ChatConfig("kompile-local", null, "qwen3-local", baseUrl);
            List<HeadlessRunEvent> events2 = new CopyOnWriteArrayList<>();
            HeadlessAgentRunner.Options opts2 = new HeadlessAgentRunner.Options(
                    "Second question", sessionId, true, null, null,
                    HeadlessAgentRunner.OutputMode.JSON, project, 0, null, null, null,
                    events2::add, cfg2, null, false, false, null, true)
                    .withWebInput(new WebChatInput(WebChatInput.VERSION, "Second question", "", sessionId))
                    .withSessionStateStore(new ChatSessionStateStore(project.resolve("web-state")));
            HeadlessAgentRunner.Result res2 = new HeadlessAgentRunner().run(opts2);
            assertEquals(0, res2.exitCode(), events2.toString());
            assertEquals("Second answer", res2.text());

            Path conversationsDir = KompileHome.homeDirectory().toPath().resolve("conversations");
            KompileAdapter adapter = new KompileAdapter(conversationsDir);
            List<RichTurn> richTurns = adapter.readRichTurns(sessionId);

            assertEquals(4, richTurns.size(), "Expected two user/assistant turn pairs");
            assertEquals("First answer", richTurns.get(1).content());
            assertEquals("First local thought", richTurns.get(1).thinking());
            assertEquals("Second answer", richTurns.get(3).content());
            assertEquals("Second local thought", richTurns.get(3).thinking());
            assertTrue(adapter.readTurns(sessionId).stream()
                    .noneMatch(t -> t.content().contains("local thought")),
                    "Model-facing plain turns must stay free of persisted thinking");
        } finally {
            server.stop(0);
        }
    }
}
