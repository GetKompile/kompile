/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.mcp;

import ai.kompile.cli.main.chat.tools.McpToolResultSerializer;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class McpToolImageRoundTripTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void inboundMcpImageResultPopulatesTypedToolImagesAndOutboundSerializerEmitsImageBlock() throws Exception {
        System.setProperty("java.awt.headless", "true");
        BufferedImage img = new BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.BLUE);
        g.fillRect(0, 0, 320, 200);
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        String b64 = Base64.getEncoder().encodeToString(baos.toByteArray());

        ObjectNode mcpWire = MAPPER.createObjectNode();
        ArrayNode content = mcpWire.putArray("content");
        content.addObject().put("type", "text").put("text", "Desktop screenshot captured");
        content.addObject().put("type", "image").put("mimeType", "image/png").put("data", b64);
        mcpWire.put("isError", false);

        McpBundleToolLoader.RemoteCallResult parsed = McpBundleToolLoader.renderResult(mcpWire);
        assertFalse(parsed.error());
        assertEquals("Desktop screenshot captured", parsed.content());
        assertEquals(1, parsed.images().size());
        ToolResult.ImageContent image = parsed.images().get(0);
        assertEquals(320, image.width());
        assertEquals(200, image.height());
        assertFalse(image.base64Data().isBlank());

        // Round-trip outbound through McpToolResultSerializer
        ToolResult toolResult = ToolResult.success("computer: screenshot", parsed.content())
                .withImages(parsed.images());
        ObjectNode outbound = McpToolResultSerializer.toMcpCallResult(MAPPER, toolResult);
        JsonNode outContent = outbound.path("content");
        assertEquals(2, outContent.size());
        assertEquals("text", outContent.get(0).path("type").asText());
        assertEquals("image", outContent.get(1).path("type").asText());
        assertEquals(image.mimeType(), outContent.get(1).path("mimeType").asText());
        assertEquals(image.base64Data(), outContent.get(1).path("data").asText());
    }

    @Test
    void toolResultWithImagesPreservesOriginalImmutability() {
        ToolResult plain = ToolResult.success("title", "hello");
        assertFalse(plain.hasImages());

        ToolResult withImg = plain.withImages(List.of(new ToolResult.ImageContent("image/jpeg", "abc", "/tmp/a.jpg", 640, 480)));
        assertFalse(plain.hasImages());
        assertTrue(withImg.hasImages());
        assertEquals(1, withImg.getImages().size());
        assertEquals(640, withImg.getImages().get(0).width());
    }
}
