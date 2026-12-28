/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.MainCommand;
import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PhoneToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static byte[] renderSolidPng(int w, int h, Color bg, Color fg) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(bg);
            g.fillRect(0, 0, w, h);
            if (fg != null) {
                g.setColor(fg);
                g.fillRect(w / 4, h / 4, w / 2, h / 6);
            }
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    @Test
    void parseAndroidHierarchyXmlProducesRefsAndCenters() throws Exception {
        String xml = """
                <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
                <hierarchy rotation="0">
                  <node index="0" text="" class="android.widget.FrameLayout" bounds="[0,0][1080,2400]" clickable="false" scrollable="false">
                    <node index="1" text="Wi-Fi" content-desc="Wi-Fi settings" class="android.widget.Button" bounds="[100,400][980,540]" clickable="true" scrollable="false"/>
                    <node index="2" text="" content-desc="Search" class="android.widget.EditText" bounds="[80,180][1000,280]" clickable="true" scrollable="false"/>
                    <node index="3" text="" class="android.view.View" bounds="[0,0][0,0]" clickable="false" scrollable="false"/>
                  </node>
                </hierarchy>
                """;
        List<PhoneBackend.UiElement> elements = PhoneBackend.parseAndroidHierarchyXml(xml);
        assertEquals(2, elements.size(), "Expected 2 interactive/labeled elements, got " + elements);
        assertEquals("@e1", elements.get(0).ref());
        assertEquals("Button", elements.get(0).role());
        assertEquals("Wi-Fi", elements.get(0).text());
        assertEquals(540, elements.get(0).centerX());
        assertEquals(470, elements.get(0).centerY());
        assertEquals("@e2", elements.get(1).ref());
        assertTrue(elements.get(1).editable());
    }

    @Test
    void flagSecureBlackFrameDetectorDistinguishesBlackFromRealUi() throws Exception {
        byte[] black = renderSolidPng(360, 800, Color.BLACK, null);
        byte[] normal = renderSolidPng(360, 800, new Color(245, 247, 250), new Color(33, 150, 243));

        assertTrue(PhoneBackend.isLikelySecureBlackScreen(black), "Solid black frame must trigger FLAG_SECURE warning");
        assertFalse(PhoneBackend.isLikelySecureBlackScreen(normal), "Normal UI frame must not trigger FLAG_SECURE warning");
    }

    @Test
    void phoneToolSnapshotTapSwipeTakeoverAndFlagSecureWarning(@TempDir Path tempDir) throws Exception {
        byte[] normalFrame = renderSolidPng(1080, 2400, new Color(240, 244, 248), new Color(25, 118, 210));
        byte[] blackFrame = renderSolidPng(1080, 2400, Color.BLACK, null);
        List<String> calls = new ArrayList<>();
        final boolean[] returnBlack = {false};

        PhoneBackend fakeBackend = new PhoneBackend() {
            @Override
            public BackendStatus status() {
                return new BackendStatus(true, "fake-adb", "emulator-5554", 1080, 2400, "ready");
            }

            @Override
            public byte[] captureScreenshot() {
                return returnBlack[0] ? blackFrame : normalFrame;
            }

            @Override
            public List<UiElement> dumpUiTree() {
                return List.of(
                        new UiElement("@e1", "Button", "Continue", "", 200, 1800, 880, 1960, true, false, false),
                        new UiElement("@e2", "EditText", "", "Email", 100, 600, 980, 720, true, true, false)
                );
            }

            @Override public void tap(int x, int y) { calls.add("tap:" + x + "," + y); }
            @Override public void longPress(int x, int y, int d) { calls.add("long_press:" + x + "," + y); }
            @Override public void swipe(int x1, int y1, int x2, int y2, int d) { calls.add("swipe:" + x1 + "," + y1 + "->" + x2 + "," + y2); }
            @Override public void typeText(String text) { calls.add("type:" + text); }
            @Override public void pressKey(String key) { calls.add("key:" + key); }
            @Override public void openApp(String pkg) { calls.add("open:" + pkg); }
        };

        PhoneTool tool = new PhoneTool(fakeBackend);
        PermissionService perms = new PermissionService();
        perms.setUserOverride("phone", PermissionService.PermissionLevel.ALLOW);
        ToolContext ctx = new ToolContext("test-session", null, perms, tempDir, null);

        // 1. Snapshot returns @eN tree + inline portrait screenshot
        ObjectNode snapArgs = MAPPER.createObjectNode().put("action", "snapshot");
        ToolResult snap = tool.execute(snapArgs, ctx);
        assertFalse(snap.isError(), snap.getOutput());
        assertTrue(snap.getOutput().contains("@e1 [Button] \"Continue\""), snap.getOutput());
        assertTrue(snap.hasImages(), "Snapshot must attach inline screenshot");

        // 2. Tap by @e1 ref maps to exact element center (540, 1880)
        ObjectNode tapArgs = MAPPER.createObjectNode().put("action", "tap").put("ref", "@e1").put("with_screenshot", false);
        ToolResult tap = tool.execute(tapArgs, ctx);
        assertFalse(tap.isError(), tap.getOutput());
        assertTrue(calls.contains("tap:540,1880"), "calls=" + calls);

        // 3. Swipe by direction="up" scrolls vertically
        ObjectNode swipeArgs = MAPPER.createObjectNode().put("action", "swipe").put("direction", "up").put("with_screenshot", false);
        ToolResult swipe = tool.execute(swipeArgs, ctx);
        assertFalse(swipe.isError(), swipe.getOutput());
        assertTrue(calls.stream().anyMatch(c -> c.startsWith("swipe:")), "calls=" + calls);

        // 4. FLAG_SECURE black screenshot emits explicit takeover warning
        returnBlack[0] = true;
        ToolResult secureShot = tool.execute(MAPPER.createObjectNode().put("action", "screenshot"), ctx);
        assertFalse(secureShot.isError());
        assertTrue(secureShot.getOutput().contains("FLAG_SECURE"), secureShot.getOutput());
        assertTrue(secureShot.getOutput().contains("takeover"), secureShot.getOutput());

        // 5. Explicit takeover action pauses for human
        ToolResult takeover = tool.execute(MAPPER.createObjectNode()
                .put("action", "takeover").put("reason", "Bank 2FA confirmation"), ctx);
        assertFalse(takeover.isError());
        assertTrue(takeover.getOutput().contains("HUMAN TAKEOVER REQUIRED"), takeover.getOutput());
    }

    @Test
    void phoneToolPermissionDefaultsToAskAndPhoneCommandIsRegistered() {
        PermissionService perms = new PermissionService();
        assertEquals(PermissionService.PermissionLevel.ASK, perms.defaultLevels().get("phone"),
                "phone permission must default to ASK");

        CommandLine cli = new CommandLine(new MainCommand());
        assertTrue(cli.getSubcommands().containsKey("phone"),
                "kompile phone subcommand must be registered on MainCommand");
    }

    @Test
    void resolveAdbBinaryFindsAndroidSdkAcrossOsConventions(@TempDir Path tempDir) throws Exception {
        // Linux ~/Android/Sdk/platform-tools/adb
        Path linuxAdb = tempDir.resolve("Android/Sdk/platform-tools/adb");
        java.nio.file.Files.createDirectories(linuxAdb.getParent());
        java.nio.file.Files.writeString(linuxAdb, "#!/bin/sh\n");
        linuxAdb.toFile().setExecutable(true);
        assertEquals(linuxAdb.toString(), PhoneBackend.AdbPhoneBackend.resolveAdbBinary(
                "linux", java.util.Map.of(), tempDir));

        // macOS ~/Library/Android/sdk/platform-tools/adb
        Path macAdb = tempDir.resolve("Library/Android/sdk/platform-tools/adb");
        java.nio.file.Files.createDirectories(macAdb.getParent());
        java.nio.file.Files.writeString(macAdb, "#!/bin/sh\n");
        macAdb.toFile().setExecutable(true);
        assertEquals(macAdb.toString(), PhoneBackend.AdbPhoneBackend.resolveAdbBinary(
                "mac os x", java.util.Map.of(), tempDir));

        // Explicit ANDROID_HOME takes priority over home fallback
        Path customSdkAdb = tempDir.resolve("custom-sdk/platform-tools/adb");
        java.nio.file.Files.createDirectories(customSdkAdb.getParent());
        java.nio.file.Files.writeString(customSdkAdb, "#!/bin/sh\n");
        customSdkAdb.toFile().setExecutable(true);
        assertEquals(customSdkAdb.toString(), PhoneBackend.AdbPhoneBackend.resolveAdbBinary(
                "linux", java.util.Map.of("ANDROID_HOME", tempDir.resolve("custom-sdk").toString()), tempDir));

        // Windows %LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe
        Path winLocalAppData = tempDir.resolve("localappdata");
        Path winAdb = winLocalAppData.resolve("Android/Sdk/platform-tools/adb.exe");
        java.nio.file.Files.createDirectories(winAdb.getParent());
        java.nio.file.Files.writeString(winAdb, "MZ");
        assertEquals(winAdb.toString(), PhoneBackend.AdbPhoneBackend.resolveAdbBinary(
                "windows 11", java.util.Map.of("LOCALAPPDATA", winLocalAppData.toString()), tempDir));
    }
}
