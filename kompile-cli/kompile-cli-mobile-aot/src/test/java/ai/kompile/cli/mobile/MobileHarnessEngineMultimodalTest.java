/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mobile;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MobileHarnessEngineMultimodalTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private String originalUserHome;
    private MobileHarnessEngine engine;

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        engine = new MobileHarnessEngine(tempDir.resolve("home"), tempDir.resolve("work"), "");
    }

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
        if (originalUserHome != null) {
            System.setProperty("user.home", originalUserHome);
        }
    }

    private static String makePngBase64(Color bg, Color fg) throws Exception {
        BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(bg);
            g.fillRect(0, 0, 64, 64);
            g.setColor(fg);
            g.fillRect(10, 10, 44, 20);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    @Test
    void localToolImagesForwardIntoToolCallResultInput() throws Exception {
        String pngB64 = makePngBase64(Color.DARK_GRAY, Color.CYAN);
        ToolResult res = new ToolResult(
                "screenshot",
                "Captured 1080x2400",
                Map.of(),
                false,
                List.of(new ToolResult.ImageContent("image/png", pngB64, "screen.png", 1080, 2400)));

        ToolCallResultInput input = MobileHarnessEngine.fromLocalToolResult("call-1", "phone", res);
        assertEquals("call-1", input.callId);
        assertEquals("phone", input.name);
        assertEquals("Captured 1080x2400", input.output);
        assertFalse(input.isError);
        assertTrue(input.hasImageAttachments());
        assertEquals(1, input.attachments.size());
        assertEquals("image/png", input.attachments.get(0).mimeType());
        assertEquals(pngB64, input.attachments.get(0).base64Data());
        assertEquals("screen.png", input.attachments.get(0).path());
    }

    @Test
    void hostToolKompileImagesJsonParsedAndUnwrapped() throws Exception {
        String pngB64 = makePngBase64(Color.BLUE, Color.WHITE);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("output", "Snapshot: @e1 [Button] Settings");
        ArrayNode imgs = payload.putArray("_kompileImages");
        imgs.addObject()
                .put("mimeType", "image/jpeg")
                .put("base64Data", pngB64)
                .put("filename", "phone-screen.jpg");

        ToolCallResultInput input = MobileHarnessEngine.parseHostToolResult(
                "call-2", "phone", MAPPER.writeValueAsString(payload), false);
        assertEquals("Snapshot: @e1 [Button] Settings", input.output);
        assertTrue(input.hasImageAttachments());
        assertEquals(1, input.attachments.size());
        assertEquals("image/jpeg", input.attachments.get(0).mimeType());
        assertEquals("phone-screen.jpg", input.attachments.get(0).path());
        assertEquals(pngB64, input.attachments.get(0).base64Data());
    }

    @Test
    void visualStallTrackerDetectsThreeIdenticalFramesAndResetsOnChange() throws Exception {
        String frameA = makePngBase64(Color.BLACK, Color.GREEN);
        String frameB = makePngBase64(Color.WHITE, Color.RED);

        MobileHarnessEngine.MobileVisualStallTracker tracker = new MobileHarnessEngine.MobileVisualStallTracker();
        AttachmentInput attA = new AttachmentInput("a.png", "image/png", true, frameA, null);
        AttachmentInput attB = new AttachmentInput("b.png", "image/png", true, frameB, null);

        assertEquals(1, tracker.observe(List.of(attA)));
        assertEquals(2, tracker.observe(List.of(attA)));
        assertEquals(3, tracker.observe(List.of(attA)));
        assertEquals(1, tracker.observe(List.of(attB)));

        // Non-PNG raw bytes still track exact identity via SHA-256 fallback (AOT-safe).
        String rawB64 = Base64.getEncoder().encodeToString("opaque-frame-bytes".getBytes(StandardCharsets.UTF_8));
        AttachmentInput rawAtt = new AttachmentInput("raw.bin", "image/jpeg", true, rawB64, null);
        MobileHarnessEngine.MobileVisualStallTracker fallbackTracker = new MobileHarnessEngine.MobileVisualStallTracker();
        assertEquals(1, fallbackTracker.observe(List.of(rawAtt)));
        assertEquals(2, fallbackTracker.observe(List.of(rawAtt)));
        assertEquals(3, fallbackTracker.observe(List.of(rawAtt)));
    }

    @Test
    void hostToolImagesAndVisualStallEscalationFlowEndToEnd() throws Exception {
        String sameFrameB64 = makePngBase64(Color.DARK_GRAY, Color.ORANGE);
        AtomicInteger llmRequests = new AtomicInteger(0);
        List<String> capturedBodies = new CopyOnWriteArrayList<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedBodies.add(reqBody);
            int callNo = llmRequests.incrementAndGet();

            String sse;
            if (callNo <= 3) {
                String callId = "call_phone_" + callNo;
                sse = "data: {\"id\":\"c" + callNo + "\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\","
                        + "\"tool_calls\":[{\"index\":0,\"id\":\"" + callId + "\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"phone\",\"arguments\":\"{\\\"action\\\":\\\"snapshot\\\"}\"}}]}}]}\n\n"
                        + "data: {\"id\":\"c" + callNo + "\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n"
                        + "data: [DONE]\n\n";
            } else {
                sse = "data: {\"id\":\"c4\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Escalation noted.\"}}]}\n\n"
                        + "data: {\"id\":\"c4\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
            }
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            ObjectNode saveKey = MAPPER.createObjectNode()
                    .put("provider", "openai")
                    .put("credentialName", "default")
                    .put("apiKey", "sk-test-mobile-multimodal")
                    .put("activate", true);
            assertTrue(MAPPER.readTree(engine.callJson("auth.api_key", MAPPER.writeValueAsString(saveKey)))
                    .path("ok").asBoolean());

            ObjectNode startParams = MAPPER.createObjectNode();
            startParams.put("message", "Inspect the phone screen.");
            startParams.put("provider", "openai");
            startParams.put("model", "gpt-4o-mini");
            startParams.put("baseUrl", "http://127.0.0.1:" + port + "/v1");
            startParams.put("enableTools", true);
            ArrayNode hostTools = startParams.putArray("hostTools");
            ObjectNode phoneDef = hostTools.addObject();
            phoneDef.put("name", "phone");
            phoneDef.put("description", "Android accessibility phone tool");
            phoneDef.putObject("inputSchema").put("type", "object");

            JsonNode started = MAPPER.readTree(engine.startChatTurn(MAPPER.writeValueAsString(startParams)));
            assertTrue(started.path("ok").asBoolean(), started.toPrettyString());
            String turnId = started.path("turnId").asText();

            List<JsonNode> allEvents = new ArrayList<>();
            long deadline = System.currentTimeMillis() + 15_000L;
            boolean finished = false;
            while (!finished && System.currentTimeMillis() < deadline) {
                JsonNode polled = MAPPER.readTree(engine.pollChatEvents(turnId, 200));
                assertTrue(polled.path("ok").asBoolean(), polled.toPrettyString());
                for (JsonNode ev : polled.path("events")) {
                    allEvents.add(ev);
                    if ("host_tool_call".equals(ev.path("type").asText())) {
                        String callId = ev.path("callId").asText();
                        ObjectNode hostRes = MAPPER.createObjectNode();
                        hostRes.put("output", "Phone screen: Settings");
                        hostRes.putArray("_kompileImages").addObject()
                                .put("mimeType", "image/png")
                                .put("base64Data", sameFrameB64)
                                .put("filename", "phone.png");
                        engine.submitHostToolResult(turnId, callId, MAPPER.writeValueAsString(hostRes), false);
                    }
                }
                finished = polled.path("finished").asBoolean(false);
            }
            assertTrue(finished, "Turn did not finish in time; events=" + allEvents);

            // 1. Verify follow-up LLM request carried the multimodal image data URL from the host tool.
            assertTrue(capturedBodies.size() >= 2, "Expected >= 2 LLM calls, got " + capturedBodies.size());
            assertTrue(capturedBodies.get(1).contains("data:image/png;base64,"),
                    "Follow-up LLM request did not contain host tool image attachment: " + capturedBodies.get(1));

            // 2. Verify tool_result events carry imageCount=1 and inline images array.
            long toolResultsWithImages = allEvents.stream()
                    .filter(ev -> "tool_result".equals(ev.path("type").asText())
                            && ev.path("imageCount").asInt(0) == 1
                            && ev.path("images").size() == 1)
                    .count();
            assertEquals(3, toolResultsWithImages, "Expected 3 multimodal tool_result events; events=" + allEvents);

            // 3. Verify 3 identical screenshots triggered Device-Peer Hybrid Escalation event.
            JsonNode escalation = allEvents.stream()
                    .filter(ev -> "escalation_recommended".equals(ev.path("type").asText()))
                    .findFirst()
                    .orElse(null);
            assertNotNull(escalation, "Expected escalation_recommended event after 3 unchanged screenshots; events=" + allEvents);
            assertEquals("visual_stall", escalation.path("reason").asText());
            assertEquals("peer", escalation.path("suggestedTarget").asText());
            assertEquals(3, escalation.path("unchangedCount").asInt());
        } finally {
            server.stop(0);
        }
    }
}
