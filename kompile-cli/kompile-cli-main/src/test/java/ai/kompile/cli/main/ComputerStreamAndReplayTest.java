/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main;

import ai.kompile.cli.main.chat.tools.ComputerBackend;
import ai.kompile.cli.main.chat.tools.ComputerReplayStore;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ComputerStreamAndReplayTest {

    @TempDir
    Path temp;

    private static byte[] renderSolidPng(Color bg, Color bar, int barX) throws IOException {
        BufferedImage img = new BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(bg);
        g.fillRect(0, 0, 320, 180);
        g.setColor(bar);
        g.fillRect(barX, 20, 80, 140);
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }

    @Test
    void replayStoreDeduplicatesIdenticalFramesByDHashAndGuardsPaths() throws Exception {
        ComputerReplayStore store = new ComputerReplayStore(temp.resolve("replays"));
        byte[] frameA = renderSolidPng(Color.BLACK, Color.WHITE, 20);
        byte[] frameB = renderSolidPng(Color.BLACK, Color.WHITE, 200);

        ObjectNode ev1 = store.appendEvent("sess-1", new ComputerReplayStore.EventInput(
                "local", "docker:box", "agent", "screenshot",
                null, null, null, null, null, "Captured", "image/png", frameA, 320, 180));
        ObjectNode ev2 = store.appendEvent("sess-1", new ComputerReplayStore.EventInput(
                "local", "docker:box", "agent", "click",
                500.0, 500.0, "normalized-1000", null, null, "Clicked", "image/png", frameA, 320, 180));
        ObjectNode ev3 = store.appendEvent("sess-1", new ComputerReplayStore.EventInput(
                "local", "docker:box", "agent", "screenshot",
                null, null, null, null, null, "Updated", "image/png", frameB, 320, 180));

        assertEquals("f-00001.png", ev1.path("frameFile").asText());
        assertEquals("f-00001.png", ev2.path("frameFile").asText(), "identical frame must reuse f-00001.png");
        assertEquals("f-00002.png", ev3.path("frameFile").asText(), "visually changed frame must create f-00002.png");

        ObjectNode loaded = store.loadRecording("sess-1");
        assertEquals(3, loaded.path("meta").path("eventCount").asInt());
        assertEquals(2, loaded.path("meta").path("uniqueFrames").asInt());
        assertEquals(3, loaded.path("events").size());

        Path framePath = store.resolveFramePath("sess-1", "f-00002.png");
        assertTrue(Files.isRegularFile(framePath));

        // Path traversal rejected
        assertThrows(IllegalArgumentException.class, () -> store.loadRecording("../escape"));
        assertThrows(IllegalArgumentException.class, () -> store.resolveFramePath("sess-1", "../meta.json"));

        assertTrue(store.listRecordings().path("recordings").size() == 1);
        assertTrue(store.deleteRecording("sess-1").path("deleted").asBoolean());
        assertEquals(0, store.listRecordings().path("recordings").size());
    }

    @Test
    void streamLocalMjpegWritesMultipartFramesAndRecordsChangedFrames() throws Exception {
        ComputerReplayStore store = new ComputerReplayStore(temp.resolve("stream-replays"));
        byte[] frame1 = renderSolidPng(Color.BLACK, Color.WHITE, 20);
        byte[] frame2 = renderSolidPng(Color.BLACK, Color.WHITE, 200);
        AtomicInteger calls = new AtomicInteger();

        ComputerBackend backend = new ComputerBackend() {
            @Override public BackendStatus status() {
                return new BackendStatus(true, "docker:live", 320, 180, "Ready");
            }
            @Override public byte[] captureScreenshot() {
                return calls.getAndIncrement() == 0 ? frame1 : frame2;
            }
            @Override public void moveMouse(int x, int y) { }
            @Override public void click(int x, int y, MouseButton button, int count) { }
            @Override public void drag(int sx, int sy, int ex, int ey) { }
            @Override public void scroll(int x, int y, int dx, int dy) { }
            @Override public void typeText(String text) { }
            @Override public void pressKey(String keySpec) { }
            @Override public void releaseAllInputs() { }
        };

        ByteArrayOutputStream mjpeg = new ByteArrayOutputStream();
        int emitted = ComputerCommand.streamLocalMjpeg(backend, mjpeg, 10, 2, "live-rec-1", store);
        assertEquals(2, emitted);

        String ascii = mjpeg.toString(StandardCharsets.ISO_8859_1);
        assertTrue(ascii.contains("--" + ComputerCommand.MJPEG_BOUNDARY + "\r\n"));
        assertTrue(ascii.contains("Content-Type: image/"));
        assertTrue(ascii.contains("Content-Length: "));

        ObjectNode replay = store.loadRecording("live-rec-1");
        assertEquals(2, replay.path("meta").path("eventCount").asInt());
        assertEquals(2, replay.path("meta").path("uniqueFrames").asInt());
    }
}
