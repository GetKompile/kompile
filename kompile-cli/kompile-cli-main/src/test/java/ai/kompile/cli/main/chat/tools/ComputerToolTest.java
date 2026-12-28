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

import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ComputerToolTest {

    private static final ObjectMapper OM = new ObjectMapper();

    private static byte[] makeDesktopPng(int w, int h) throws IOException {
        System.setProperty("java.awt.headless", "true");
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.setColor(Color.BLUE);
        g.fillRect(100, 100, 300, 120);
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }

    private static final class MockBackend implements ComputerBackend {
        byte[] png;
        final List<String> events = new ArrayList<>();
        int releaseCount = 0;
        boolean failOnKey = false;

        @Override
        public BackendStatus status() {
            return new BackendStatus(true, "mock-desktop", 2560, 1600, "ready");
        }

        @Override
        public byte[] captureScreenshot() {
            events.add("screenshot");
            return png;
        }

        @Override
        public void moveMouse(int x, int y) {
            events.add("move:" + x + "," + y);
        }

        @Override
        public void click(int x, int y, MouseButton button, int clickCount) {
            events.add("click:" + button + ":" + clickCount + ":" + x + "," + y);
        }

        @Override
        public void drag(int sx, int sy, int ex, int ey) {
            events.add("drag:" + sx + "," + sy + "->" + ex + "," + ey);
        }

        @Override
        public void scroll(int x, int y, int dx, int dy) {
            events.add("scroll:" + x + "," + y + ":" + dx + "," + dy);
        }

        @Override
        public void typeText(String text) {
            events.add("type:" + text);
        }

        @Override
        public void pressKey(String keySpec) throws IOException {
            if (failOnKey) throw new IOException("simulated key error");
            events.add("key:" + keySpec);
        }

        @Override
        public void releaseAllInputs() {
            releaseCount++;
        }
    }

    @Test
    void computerPermissionDefaultsToAsk() {
        PermissionService ps = new PermissionService();
        assertEquals(PermissionService.PermissionLevel.ASK, ps.defaultLevels().get("computer"));
    }

    @Test
    void screenshotZoomAndCoordinateRescalingWorkEndToEnd() throws Exception {
        MockBackend backend = new MockBackend();
        backend.png = makeDesktopPng(2560, 1600);
        ComputerTool tool = new ComputerTool(backend);

        ToolResult shot = tool.execute(OM.createObjectNode().put("action", "screenshot"), null);
        assertFalse(shot.isError());
        assertTrue(shot.hasImages());
        int sentW = shot.getImages().get(0).width();
        int sentH = shot.getImages().get(0).height();

        // Click at model center -> native ~(1280, 800) within <= 2px rounding tolerance
        ToolResult click = tool.execute(OM.createObjectNode()
                .put("action", "double_click").put("x", sentW / 2).put("y", sentH / 2), null);
        assertFalse(click.isError());
        String doubleClickEvent = backend.events.stream()
                .filter(e -> e.startsWith("click:LEFT:2:"))
                .findFirst().orElseThrow();
        String[] coords = doubleClickEvent.substring("click:LEFT:2:".length()).split(",");
        assertTrue(Math.abs(Integer.parseInt(coords[0]) - 1280) <= 2, "event=" + doubleClickEvent);
        assertTrue(Math.abs(Integer.parseInt(coords[1]) - 800) <= 2, "event=" + doubleClickEvent);

        // Normalized-1000 right_click at (250, 500) -> (640, 800)
        ToolResult rclick = tool.execute(OM.createObjectNode()
                .put("action", "right_click").put("x", 250).put("y", 500)
                .put("coord_mode", "normalized-1000"), null);
        assertFalse(rclick.isError());
        assertTrue(backend.events.contains("click:RIGHT:1:640,800"));

        // Zoom crop produces lossless inline image
        ToolResult zoom = tool.execute(OM.createObjectNode()
                .put("action", "zoom").put("x", 50).put("y", 50).put("width", 200).put("height", 150), null);
        assertFalse(zoom.isError());
        assertTrue(zoom.hasImages());
        assertEquals("image/png", zoom.getImages().get(0).mimeType());
    }

    @Test
    void batchFailureReleasesHeldInputs() throws Exception {
        MockBackend backend = new MockBackend();
        backend.png = makeDesktopPng(1280, 800);
        backend.failOnKey = true;
        ComputerTool tool = new ComputerTool(backend);

        ObjectNode req = OM.createObjectNode().put("action", "batch");
        ArrayNode steps = req.putArray("actions");
        steps.addObject().put("action", "type").put("text", "abc");
        steps.addObject().put("action", "key").put("key", "Enter");

        ToolResult res = tool.execute(req, null);
        assertTrue(res.isError());
        assertTrue(backend.releaseCount >= 1, "releaseAllInputs must be invoked on failure");
    }

    @Test
    void nativeOsDesktopBackendDetectsAllPlatforms() {
        var macDriver = ComputerBackend.NativeOsDesktopBackend.detectDriver(
                "Mac OS X", java.util.Map.of(), bin -> bin.equals("screencapture") || bin.equals("osascript"));
        assertEquals(ComputerBackend.NativeOsDesktopBackend.OsDriver.MACOS, macDriver);

        var winDriver = ComputerBackend.NativeOsDesktopBackend.detectDriver(
                "Windows 11", java.util.Map.of(), bin -> false);
        assertEquals(ComputerBackend.NativeOsDesktopBackend.OsDriver.WINDOWS, winDriver);

        var waylandDriver = ComputerBackend.NativeOsDesktopBackend.detectDriver(
                "Linux", java.util.Map.of("WAYLAND_DISPLAY", "wayland-0"),
                bin -> bin.equals("grim") || bin.equals("ydotool"));
        assertEquals(ComputerBackend.NativeOsDesktopBackend.OsDriver.LINUX_WAYLAND, waylandDriver);

        var x11Driver = ComputerBackend.NativeOsDesktopBackend.detectDriver(
                "Linux", java.util.Map.of("DISPLAY", ":1"),
                bin -> bin.equals("xdotool") || bin.equals("scrot"));
        assertEquals(ComputerBackend.NativeOsDesktopBackend.OsDriver.LINUX_X11, x11Driver);

        var missingTools = ComputerBackend.NativeOsDesktopBackend.detectDriver(
                "Linux", java.util.Map.of("DISPLAY", ":1"), bin -> false);
        assertEquals(ComputerBackend.NativeOsDesktopBackend.OsDriver.UNAVAILABLE, missingTools);
    }

    @Test
    void nativeOsDesktopBackendKeyMappingsAndPngHeaderReaderWork() throws Exception {
        assertEquals("ctrl+shift+T", ComputerBackend.NativeOsDesktopBackend.mapXdotoolKey("Ctrl+Shift+T"));
        assertEquals("Return", ComputerBackend.NativeOsDesktopBackend.mapXdotoolKey("Enter"));
        assertEquals("BackSpace", ComputerBackend.NativeOsDesktopBackend.mapXdotoolKey("Backspace"));

        assertEquals("^a", ComputerBackend.NativeOsDesktopBackend.mapSendKeys("Ctrl+a"));
        assertEquals("%{F4}", ComputerBackend.NativeOsDesktopBackend.mapSendKeys("Alt+F4"));
        assertEquals("hello {+} {^} {ENTER}world",
                ComputerBackend.NativeOsDesktopBackend.escapeSendKeysLiteral("hello + ^ \nworld"));

        assertEquals(List.of("29:1", "46:1", "46:0", "29:0"),
                ComputerBackend.NativeOsDesktopBackend.mapYdotoolKeySequence("Ctrl+c"));
        assertEquals("tell application \"System Events\" to key code 36",
                ComputerBackend.NativeOsDesktopBackend.buildMacOsKeyAppleScript("Enter"));
        assertEquals("tell application \"System Events\" to keystroke \"l\" using {command down}",
                ComputerBackend.NativeOsDesktopBackend.buildMacOsKeyAppleScript("Cmd+l"));

        byte[] png = makeDesktopPng(640, 360);
        int[] dims = ComputerBackend.NativeOsDesktopBackend.readPngDimensions(png);
        assertNotNull(dims);
        assertEquals(640, dims[0]);
        assertEquals(360, dims[1]);
    }

    @Test
    void backgroundProcessManagerIdentifiesChromiumBrowsersForTmpdirClamp() {
        assertTrue(BackgroundProcessManager.isChromiumBrowserCommand("google-chrome --remote-debugging-port=9222"));
        assertTrue(BackgroundProcessManager.isChromiumBrowserCommand("/usr/bin/chromium-browser --headless"));
        assertTrue(BackgroundProcessManager.isChromiumBrowserCommand("microsoft-edge https://example.com"));
        assertFalse(BackgroundProcessManager.isChromiumBrowserCommand("mvn test"));
        assertFalse(BackgroundProcessManager.isChromiumBrowserCommand(null));
    }
}
