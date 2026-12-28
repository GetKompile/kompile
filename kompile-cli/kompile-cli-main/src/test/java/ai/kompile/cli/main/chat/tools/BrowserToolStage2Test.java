/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BrowserToolStage2Test {

    private static final ObjectMapper OM = new ObjectMapper();

    private static String makePngBase64(int w, int h) throws Exception {
        System.setProperty("java.awt.headless", "true");
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.DARK_GRAY);
        g.fillRect(0, 0, w, h);
        g.setColor(Color.ORANGE);
        g.fillRect(20, 20, w / 3, h / 3);
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return Base64.getEncoder().encodeToString(baos.toByteArray());
    }

    private static final class MockCdp implements BrowserTool.CdpClient {
        final List<String> commands = new ArrayList<>();
        final List<JsonNode> params = new ArrayList<>();
        String screenshotB64;

        @Override
        public String httpGet(String url) {
            if (url.endsWith("/json/version")) {
                return "{\"Browser\":\"Chromium/Test\"}";
            }
            return "[{\"id\":\"page-1\",\"type\":\"page\",\"url\":\"https://example.com\"}]";
        }

        @Override
        public JsonNode sendCommand(int port, String targetId, String method, JsonNode p) {
            commands.add(method);
            params.add(p);
            ObjectNode root = OM.createObjectNode();
            ObjectNode result = root.putObject("result");
            if ("Page.captureScreenshot".equals(method)) {
                result.put("data", screenshotB64);
            } else if ("Runtime.evaluate".equals(method)) {
                String expr = p.path("expression").asText("");
                ObjectNode inner = result.putObject("result");
                if (expr.contains("data-kompile-ref") && expr.contains("elements")) {
                    inner.put("value", "{\"url\":\"https://example.com\",\"title\":\"Test\",\"vw\":1920,\"vh\":1080,"
                            + "\"elements\":[{\"ref\":\"@e1\",\"role\":\"button\",\"label\":\"Sign In\",\"cx\":640,\"cy\":420,\"w\":120,\"h\":36,\"val\":\"\"}]}");
                } else {
                    inner.put("value", "ok");
                }
            }
            return root;
        }
    }

    @Test
    void snapshotReturnsRefsAndClickResolvesAtRefSelector() throws Exception {
        MockCdp cdp = new MockCdp();
        BrowserTool tool = new BrowserTool(cdp);

        ToolResult snap = tool.execute(OM.createObjectNode().put("action", "snapshot"), null);
        assertFalse(snap.isError());
        assertTrue(snap.getOutput().contains("@e1 [button] \"Sign In\" @(640,420)"));

        ToolResult click = tool.execute(OM.createObjectNode().put("action", "click").put("selector", "@e1"), null);
        assertFalse(click.isError());
        String clickExpr = cdp.params.get(cdp.params.size() - 1).path("expression").asText();
        assertTrue(clickExpr.contains("[data-kompile-ref=\"@e1\"]"), "Expected @e1 ref selector, got: " + clickExpr);
    }

    @Test
    void screenshotTracksViewportAndClickXyRescalesModelCoordsToNativePixels(@TempDir Path tempDir) throws Exception {
        MockCdp cdp = new MockCdp();
        cdp.screenshotB64 = makePngBase64(2560, 1600);
        BrowserTool tool = new BrowserTool(cdp);

        Path shotPath = tempDir.resolve("page.png");
        ToolResult shot = tool.execute(OM.createObjectNode()
                .put("action", "screenshot").put("output_path", shotPath.toString()), null);
        assertFalse(shot.isError());
        assertTrue(shot.hasImages());
        int sentW = shot.getImages().get(0).width();
        int sentH = shot.getImages().get(0).height();
        assertTrue(sentW < 2560, "2560x1600 should be downscaled to vision budget");

        // Click center in model image space -> should map near (1280, 800) in native page space
        ToolResult click = tool.execute(OM.createObjectNode()
                .put("action", "click_xy")
                .put("x", sentW / 2)
                .put("y", sentH / 2), null);
        assertFalse(click.isError());
        JsonNode mousePressed = cdp.params.stream()
                .filter(p -> "mousePressed".equals(p.path("type").asText()))
                .findFirst().orElseThrow();
        assertTrue(Math.abs(mousePressed.path("x").asInt() - 1280) <= 3);
        assertTrue(Math.abs(mousePressed.path("y").asInt() - 800) <= 3);

        // Normalized-1000 click at (500, 500) -> (1280, 800)
        ToolResult normClick = tool.execute(OM.createObjectNode()
                .put("action", "click_xy")
                .put("x", 500).put("y", 500)
                .put("coord_mode", "normalized-1000"), null);
        assertFalse(normClick.isError());
        assertTrue(normClick.getOutput().contains("(1280, 800)"));
    }

    @Test
    void domainAllowlistBlocksDisallowedHostsAndAllowsPermittedOnes() throws Exception {
        String prev = System.getProperty("kompile.browser.allowedDomains");
        try {
            System.setProperty("kompile.browser.allowedDomains", "example.com,.trusted.local");
            MockCdp cdp = new MockCdp();
            BrowserTool tool = new BrowserTool(cdp);

            ToolResult blocked = tool.execute(OM.createObjectNode().put("action", "open").put("url", "https://evil.org/phish"), null);
            assertTrue(blocked.isError());
            assertTrue(blocked.getOutput().contains("Blocked navigation"));

            ToolResult ok = tool.execute(OM.createObjectNode().put("action", "open").put("url", "https://app.trusted.local/home"), null);
            assertFalse(ok.isError());
            assertTrue(cdp.commands.contains("Page.navigate"));
        } finally {
            if (prev == null) System.clearProperty("kompile.browser.allowedDomains");
            else System.setProperty("kompile.browser.allowedDomains", prev);
        }
    }

    @Test
    void batchExecutesStepsInOrderAndPropagatesFinalScreenshot() throws Exception {
        MockCdp cdp = new MockCdp();
        cdp.screenshotB64 = makePngBase64(1280, 800);
        BrowserTool tool = new BrowserTool(cdp);

        ObjectNode req = OM.createObjectNode().put("action", "batch");
        ArrayNode actions = req.putArray("actions");
        actions.addObject().put("action", "type").put("text", "hello");
        actions.addObject().put("action", "key").put("key", "Enter");
        actions.addObject().put("action", "scroll").put("delta_y", 300);
        actions.addObject().put("action", "screenshot");

        ToolResult res = tool.execute(req, null);
        assertFalse(res.isError(), res.getOutput());
        assertTrue(res.hasImages(), "Batch should propagate inline screenshot");
        assertTrue(cdp.commands.contains("Input.insertText"));
        assertTrue(cdp.commands.contains("Input.dispatchKeyEvent"));
        assertTrue(cdp.commands.contains("Page.captureScreenshot"));
    }
}
