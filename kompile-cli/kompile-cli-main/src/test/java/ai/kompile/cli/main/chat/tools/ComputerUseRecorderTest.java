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

import ai.kompile.cli.main.ComputerCommand;
import ai.kompile.cli.main.chat.harness.eval.GuiGroundingRunner;
import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ComputerUseRecorderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static byte[] renderPng(int w, int h, Color bg, Color fg) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(bg);
            g.fillRect(0, 0, w, h);
            if (fg != null) {
                g.setColor(fg);
                g.fillRect(w / 5, h / 5, w / 2, h / 5);
            }
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    @Test
    void redactorMasksSecretsPasswordsOtpsAndDropsFlagSecureAndMetadataOnlyFrames() throws Exception {
        byte[] frame = renderPng(320, 240, Color.DARK_GRAY, Color.CYAN);

        // 1. Password field input completely redacted
        ComputerUseEvent pwEvent = ComputerUseEvent.builder(ComputerUseEvent.Surface.BROWSER, "type")
                .ref("input[name=password]")
                .text("SuperSecretPass123!")
                .image("image/png", frame, 320, 240)
                .build();
        ComputerUseEvent sanitizedPw = ComputerUseRecorder.Redactor.sanitize(pwEvent, ComputerUseRecorder.RecordingMode.FULL);
        assertEquals("[REDACTED_INPUT]", sanitizedPw.text());
        assertTrue(sanitizedPw.redacted());
        assertTrue(sanitizedPw.hasImage(), "Non-FLAG_SECURE frame stays in FULL mode");

        // 2. API key scrubbed from generic type text; OTP code scrubbed from output
        ComputerUseEvent tokenEvent = ComputerUseEvent.builder(ComputerUseEvent.Surface.DESKTOP, "type")
                .text("Use sk-live-secretkey1234567890")
                .output("Typed text")
                .build();
        ComputerUseEvent sanitizedToken = ComputerUseRecorder.Redactor.sanitize(tokenEvent, ComputerUseRecorder.RecordingMode.FULL);
        assertTrue(sanitizedToken.text().contains("[REDACTED_SECRET]"), sanitizedToken.text());
        assertFalse(sanitizedToken.text().contains("sk-live-"));

        ComputerUseEvent otpEvent = ComputerUseEvent.builder(ComputerUseEvent.Surface.PHONE, "snapshot")
                .output("Your OTP verification code is 482910")
                .build();
        ComputerUseEvent sanitizedOtp = ComputerUseRecorder.Redactor.sanitize(otpEvent, ComputerUseRecorder.RecordingMode.FULL);
        assertTrue(sanitizedOtp.output().contains("[REDACTED_CODE]"), sanitizedOtp.output());
        assertFalse(sanitizedOtp.output().contains("482910"));

        // 3. FLAG_SECURE drops image bytes even in FULL mode
        ComputerUseEvent secureEvent = ComputerUseEvent.builder(ComputerUseEvent.Surface.PHONE, "screenshot")
                .flagSecure(true)
                .image("image/png", frame, 320, 240)
                .build();
        ComputerUseEvent sanitizedSecure = ComputerUseRecorder.Redactor.sanitize(secureEvent, ComputerUseRecorder.RecordingMode.FULL);
        assertFalse(sanitizedSecure.hasImage(), "FLAG_SECURE must drop image bytes");
        assertTrue(sanitizedSecure.redacted());

        // 4. METADATA_ONLY mode drops image bytes while keeping metadata
        ComputerUseEvent metaOnly = ComputerUseRecorder.Redactor.sanitize(pwEvent, ComputerUseRecorder.RecordingMode.METADATA_ONLY);
        assertFalse(metaOnly.hasImage(), "METADATA_ONLY mode must drop image bytes");
    }

    @Test
    void compositeRecorderFansOutAndIsolatesFailingSinks() {
        List<ComputerUseEvent> captured = new ArrayList<>();
        ComputerUseRecorder failing = ev -> { throw new RuntimeException("sink boom"); };
        ComputerUseRecorder good = captured::add;
        ComputerUseRecorder composite = new ComputerUseRecorder.Composite(List.of(failing, good));

        composite.record(ComputerUseEvent.builder(ComputerUseEvent.Surface.DESKTOP, "click").x(10.0).y(20.0).build());
        assertEquals(1, captured.size());
        assertEquals("click", captured.get(0).action());
    }

    @Test
    void computerAndPhoneToolsEmitStandardizedV1EventsThroughToolContextAndExportToGrounding(@TempDir Path tempDir) throws Exception {
        ComputerReplayStore store = new ComputerReplayStore(tempDir.resolve("replays"), ComputerUseRecorder.RecordingMode.FULL);
        byte[] desktopShot = renderPng(640, 400, new Color(240, 244, 248), new Color(33, 150, 243));
        byte[] phoneNormal = renderPng(360, 800, new Color(250, 250, 252), new Color(76, 175, 80));
        byte[] phoneBlack = renderPng(360, 800, Color.BLACK, null);

        PermissionService perms = new PermissionService();
        perms.setUserOverride("computer", PermissionService.PermissionLevel.ALLOW);
        perms.setUserOverride("phone", PermissionService.PermissionLevel.ALLOW);

        ToolContext ctx = new ToolContext("std-sess-1", null, perms, tempDir, null);
        ctx.setComputerUseRecorder(store);
        ctx.setActiveModelMetadata("gemini", "gemini-4-carbon-low");

        // Desktop surface via ComputerTool
        ComputerBackend fakeDesktop = new ComputerBackend() {
            @Override public BackendStatus status() { return new BackendStatus(true, "fake-x11", 640, 400, "ok"); }
            @Override public byte[] captureScreenshot() { return desktopShot; }
            @Override public void click(int x, int y, MouseButton b, int count) {}
            @Override public void moveMouse(int x, int y) {}
            @Override public void drag(int x1, int y1, int x2, int y2) {}
            @Override public void typeText(String text) {}
            @Override public void pressKey(String key) {}
            @Override public void scroll(int x, int y, int dx, int dy) {}
            @Override public void releaseAllInputs() {}
        };
        ComputerTool computerTool = new ComputerTool(fakeDesktop);
        assertFalse(computerTool.execute(MAPPER.createObjectNode().put("action", "screenshot"), ctx).isError());
        assertFalse(computerTool.execute(MAPPER.createObjectNode()
                .put("action", "click").put("x", 320).put("y", 200), ctx).isError());

        // Phone surface via PhoneTool (normal + FLAG_SECURE black screen)
        final boolean[] black = {false};
        PhoneBackend fakePhone = new PhoneBackend() {
            @Override public BackendStatus status() { return new BackendStatus(true, "fake-adb", "pixel-8a", 360, 800, "ok"); }
            @Override public byte[] captureScreenshot() { return black[0] ? phoneBlack : phoneNormal; }
            @Override public List<UiElement> dumpUiTree() {
                return List.of(new UiElement("@e1", "Button", "Pay", "", 60, 600, 300, 680, true, false, false));
            }
            @Override public void tap(int x, int y) {}
            @Override public void longPress(int x, int y, int d) {}
            @Override public void swipe(int x1, int y1, int x2, int y2, int d) {}
            @Override public void typeText(String text) {}
            @Override public void pressKey(String key) {}
            @Override public void openApp(String pkg) {}
        };
        PhoneTool phoneTool = new PhoneTool(fakePhone);
        assertFalse(phoneTool.execute(MAPPER.createObjectNode().put("action", "snapshot"), ctx).isError());
        assertFalse(phoneTool.execute(MAPPER.createObjectNode().put("action", "tap").put("ref", "@e1"), ctx).isError());
        black[0] = true;
        assertFalse(phoneTool.execute(MAPPER.createObjectNode().put("action", "screenshot"), ctx).isError());

        // Surface-filtered listing
        JsonNode allRecs = store.listRecordings("all").path("recordings");
        assertEquals(2, allRecs.size(), "Expected separate desktop (agent-*) and phone (phone-*) recordings");
        assertEquals(1, store.listRecordings("desktop").path("recordings").size());
        assertEquals(1, store.listRecordings("phone").path("recordings").size());
        assertEquals(0, store.listRecordings("browser").path("recordings").size());

        // Verify v1 schema fields on phone recording (including FLAG_SECURE frame scrubbing)
        ObjectNode phoneRec = store.loadRecording("phone-std-sess-1");
        assertEquals("phone", phoneRec.path("meta").path("surface").asText());
        assertEquals("gemini", phoneRec.path("meta").path("provider").asText());
        assertEquals("gemini-4-carbon-low", phoneRec.path("meta").path("model").asText());
        JsonNode phoneEvents = phoneRec.path("events");
        assertEquals(3, phoneEvents.size());
        assertEquals("@e1", phoneEvents.get(1).path("ref").asText());
        assertTrue(phoneEvents.get(2).path("flagSecure").asBoolean());
        assertTrue(phoneEvents.get(2).path("redacted").asBoolean());
        assertFalse(phoneEvents.get(2).has("frameFile"), "FLAG_SECURE event must not store or inherit a screenshot frame");

        // Export desktop recording to GuiGroundingRunner-compatible JSONL and run oracle grounding over it!
        Path groundingJsonl = tempDir.resolve("exported-grounding.jsonl");
        ObjectNode exported = store.exportRecording("agent-std-sess-1", "grounding", groundingJsonl);
        assertTrue(exported.path("ok").asBoolean());
        assertEquals(1, exported.path("exportedCount").asInt());
        assertTrue(Files.isRegularFile(groundingJsonl));

        GuiGroundingRunner.Config cfg = new GuiGroundingRunner.Config(
                "gui-grounding", groundingJsonl, tempDir.resolve("fixtures"), tempDir.resolve("runs"),
                "recorded-grounding", 10, List.of("oracle"), GuiGroundingRunner.CoordMode.PIXEL,
                ScreenshotCodec.Profile.LOSSLESS_ANTHROPIC,
                null, null, null, null, null, null, false, 0.0, 0.0, 0.0);
        GuiGroundingRunner.RunReport report = GuiGroundingRunner.run(cfg, Map.of());
        assertEquals(1, report.arms().get(0).totalCases());
        assertEquals(1.0, report.arms().get(0).hitRate(), 1e-6);

        // Verify Picocli `kompile computer replay export` subcommand is wired
        CommandLine cli = new CommandLine(new ComputerCommand());
        assertTrue(cli.getSubcommands().get("replay").getSubcommands().containsKey("export"));
    }
}
