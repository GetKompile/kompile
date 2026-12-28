/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ToolCallJsonImageTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void emitsInlineImagesForSuccessfulToolResult() {
        ToolResult.ImageContent img = new ToolResult.ImageContent(
                "image/png", "iVBORw0KGgo=", "/tmp/screen.png", 1280, 720);
        ToolResult result = ToolResult.success("Captured screenshot").withImages(List.of(img));

        ObjectNode detail = ToolCallJson.detail(mapper, "computer",
                "{\"action\":\"click\",\"x\":640,\"y\":360}", result);

        JsonNode images = detail.path("images");
        assertTrue(images.isArray());
        assertEquals(1, images.size());
        JsonNode first = images.get(0);
        assertEquals("image/png", first.path("mimeType").asText());
        assertEquals("data:image/png;base64,iVBORw0KGgo=", first.path("dataUrl").asText());
        assertEquals("/tmp/screen.png", first.path("path").asText());
        assertEquals(1280, first.path("width").asInt());
        assertEquals(720, first.path("height").asInt());
    }

    @Test
    void omitsImagesOnErrorAndSkipsOversizedPayloads() {
        ToolResult.ImageContent small = new ToolResult.ImageContent("image/jpeg", "/9j/4AAQ", null, 800, 600);
        ToolResult errorResult = ToolResult.error("Permission denied").withImages(List.of(small));
        ObjectNode errDetail = ToolCallJson.detail(mapper, "computer", "{\"action\":\"screenshot\"}", errorResult);
        assertFalse(errDetail.has("images"));

        String hugeBase64 = "A".repeat(3_000_001);
        ToolResult.ImageContent oversized = new ToolResult.ImageContent("image/png", hugeBase64, null, 1920, 1080);
        ToolResult hugeResult = ToolResult.success("Huge screenshot").withImages(List.of(oversized));
        ObjectNode hugeDetail = ToolCallJson.detail(mapper, "computer", "{\"action\":\"screenshot\"}", hugeResult);
        assertFalse(hugeDetail.has("images"));
    }
}
