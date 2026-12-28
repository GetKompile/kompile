/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DirectLlmClientToolImageTest {

    private static final String FAKE_PNG_B64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";

    private static DirectLlmClient newClient(String provider, String model) {
        ChatConfig cfg = new ChatConfig();
        cfg.setProvider(provider);
        cfg.setModel(model);
        return new DirectLlmClient(cfg, new ObjectMapper());
    }

    private static ToolCallResultInput screenshotResult(String callId, String name, String path) {
        AttachmentInput img = new AttachmentInput(path, "image/png", true, FAKE_PNG_B64, null);
        return new ToolCallResultInput(callId, name, "Captured " + path, false, List.of(img));
    }

    @Test
    void anthropicToolResultEmitsImageBlockInsideContentArray() {
        DirectLlmClient client = newClient("anthropic", "claude-sonnet-4-5");
        ArrayNode messages = client.buildAnthropicMessages(null,
                List.of(screenshotResult("toolu_1", "browser", "/tmp/shot1.png")), List.of());

        assertEquals(1, messages.size());
        JsonNode toolResultBlock = messages.get(0).path("content").get(0);
        assertEquals("tool_result", toolResultBlock.path("type").asText());
        assertEquals("toolu_1", toolResultBlock.path("tool_use_id").asText());
        JsonNode inner = toolResultBlock.path("content");
        assertTrue(inner.isArray(), "Anthropic tool_result with image must use array content");
        assertEquals("image", inner.get(0).path("type").asText());
        assertEquals("base64", inner.get(0).path("source").path("type").asText());
        assertEquals("image/png", inner.get(0).path("source").path("media_type").asText());
        assertEquals(FAKE_PNG_B64, inner.get(0).path("source").path("data").asText());
        assertEquals("text", inner.get(1).path("type").asText());
    }

    @Test
    void openAiResponsesFunctionCallOutputEmitsInputImageArray() {
        DirectLlmClient client = newClient("openai", "gpt-5.4");
        DirectLlmClient.ResponsesHistoryLinks links =
                new DirectLlmClient.ResponsesHistoryLinks(Set.of("call_1"), Set.of());
        List<ObjectNode> items = client.prepareResponsesToolResultItems(
                List.of(screenshotResult("call_1", "browser", "/tmp/shot1.png")), links);

        assertEquals(1, items.size());
        ObjectNode out = items.get(0);
        assertEquals("function_call_output", out.path("type").asText());
        assertEquals("call_1", out.path("call_id").asText());
        assertTrue(out.path("output").isArray());
        assertEquals("input_image", out.path("output").get(0).path("type").asText());
        assertTrue(out.path("output").get(0).path("image_url").asText().startsWith("data:image/png;base64,"));
        assertEquals("input_text", out.path("output").get(1).path("type").asText());
    }

    @Test
    void openAiChatCompletionsEmitsToolTextPlusSyntheticUserImageCarrier() {
        DirectLlmClient client = newClient("openai", "gpt-4o");
        ArrayNode messages = client.buildOpenAiMessages(null, "sys",
                List.of(screenshotResult("call_2", "browser", "/tmp/shot2.png")), List.of());

        // system + tool + synthetic user carrier
        assertEquals(3, messages.size());
        assertEquals("tool", messages.get(1).path("role").asText());
        assertEquals("Captured /tmp/shot2.png", messages.get(1).path("content").asText());

        JsonNode carrier = messages.get(2);
        assertEquals("user", carrier.path("role").asText());
        assertTrue(carrier.path("content").get(0).path("text").asText().startsWith(DirectLlmClient.TOOL_IMAGE_CARRIER_PREFIX));
        assertEquals("image_url", carrier.path("content").get(1).path("type").asText());
        assertTrue(carrier.path("content").get(1).path("image_url").path("url").asText().startsWith("data:image/png;base64,"));
    }

    @Test
    void piAiAndKompileLocalServingCarryToolImages() {
        DirectLlmClient piClient = newClient("pi", "qwen3-vl");
        ArrayNode piMsgs = piClient.buildPiMessages(null, List.of(),
                List.of(screenshotResult("call_3", "computer", "/tmp/shot3.png")));
        assertEquals("toolResult", piMsgs.get(0).path("role").asText());
        assertEquals("text", piMsgs.get(0).path("content").get(0).path("type").asText());
        assertEquals("image", piMsgs.get(0).path("content").get(1).path("type").asText());
        assertEquals(FAKE_PNG_B64, piMsgs.get(0).path("content").get(1).path("data").asText());

        DirectLlmClient localClient = newClient("kompile-local", "Qwen3-VL-8B");
        ArrayNode localMsgs = localClient.buildKompileServingMessages(null, "sys",
                List.of(screenshotResult("call_4", "computer", "/tmp/shot4.png")), List.of());
        assertEquals("tool", localMsgs.get(1).path("role").asText());
        assertEquals(1, localMsgs.get(1).path("images").size());
        assertEquals(FAKE_PNG_B64, localMsgs.get(1).path("images").get(0).path("base64Data").asText());
    }

    @Test
    void pruneToolImagesKeepsNewestNAndReplacesOlderWithTextStubs() {
        ObjectMapper om = new ObjectMapper();
        ArrayNode messages = om.createArrayNode();
        for (int i = 1; i <= 6; i++) {
            ObjectNode userMsg = messages.addObject();
            userMsg.put("role", "user");
            ArrayNode content = userMsg.putArray("content");
            ObjectNode tr = content.addObject();
            tr.put("type", "tool_result");
            tr.put("tool_use_id", "call_" + i);
            ArrayNode trContent = tr.putArray("content");
            ObjectNode img = trContent.addObject();
            img.put("type", "image");
            img.putObject("source").put("type", "base64").put("media_type", "image/png").put("data", FAKE_PNG_B64);
            trContent.addObject().put("type", "text").put("text", "step " + i);
        }

        ArrayNode pruned = DirectLlmClient.pruneToolImages(messages, 2);
        assertEquals(6, pruned.size());
        // First 4 replaced with text stub, last 2 kept intact
        for (int i = 0; i < 4; i++) {
            JsonNode firstBlock = pruned.get(i).path("content").get(0).path("content").get(0);
            assertEquals("text", firstBlock.path("type").asText(), "Image " + i + " should be pruned");
            assertTrue(firstBlock.path("text").asText().contains("omitted"));
        }
        for (int i = 4; i < 6; i++) {
            JsonNode firstBlock = pruned.get(i).path("content").get(0).path("content").get(0);
            assertEquals("image", firstBlock.path("type").asText(), "Image " + i + " should be retained");
        }
        // Original array must remain unmutated
        assertEquals("image", messages.get(0).path("content").get(0).path("content").get(0).path("type").asText());
    }
}
