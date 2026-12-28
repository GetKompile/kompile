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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.ComputerBackend;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ComputerCommandTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    static ComputerBackend fakeBackend(List<String> recorded) {
        return new ComputerBackend() {
            @Override public BackendStatus status() {
                return new BackendStatus(true, "docker:test-sandbox", 1280, 720, "Test sandbox ready");
            }
            @Override public byte[] captureScreenshot() throws IOException {
                BufferedImage img = new BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = img.createGraphics();
                g.setColor(Color.DARK_GRAY);
                g.fillRect(0, 0, 320, 180);
                g.dispose();
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                ImageIO.write(img, "png", baos);
                return baos.toByteArray();
            }
            @Override public void click(int x, int y, MouseButton button, int count) {
                recorded.add("click:" + x + "," + y + ":" + button + ":" + count);
            }
            @Override public void moveMouse(int x, int y) { recorded.add("move:" + x + "," + y); }
            @Override public void drag(int sx, int sy, int ex, int ey) { recorded.add("drag"); }
            @Override public void typeText(String text) { recorded.add("type:" + text); }
            @Override public void pressKey(String keyCombo) { recorded.add("key:" + keyCombo); }
            @Override public void scroll(int x, int y, int dx, int dy) { recorded.add("scroll:" + dy); }
            @Override public void releaseAllInputs() { }
        };
    }

    @Test
    void localStatusScreenshotAndClickWorkCleanly() throws Exception {
        List<String> recorded = new ArrayList<>();
        ComputerBackend backend = fakeBackend(recorded);

        ObjectNode status = ComputerCommand.executeLocal(backend, MAPPER.createObjectNode().put("action", "status"));
        assertTrue(status.path("ok").asBoolean());
        assertTrue(status.path("available").asBoolean());
        assertTrue(status.path("sandboxed").asBoolean());
        assertEquals(1280, status.path("screenWidth").asInt());

        ObjectNode shot = ComputerCommand.executeLocal(backend, MAPPER.createObjectNode().put("action", "screenshot"));
        assertTrue(shot.path("ok").asBoolean());
        assertTrue(shot.path("image").path("dataUrl").asText().startsWith("data:image/"));

        ObjectNode click = ComputerCommand.executeLocal(backend, MAPPER.createObjectNode()
                .put("action", "click")
                .put("x", 500)
                .put("y", 500)
                .put("coord_mode", "normalized-1000"));
        assertTrue(click.path("ok").asBoolean());
        assertEquals(1, recorded.size());
        assertTrue(recorded.get(0).startsWith("click:640,360:LEFT:1"), "got: " + recorded.get(0));
    }

    @Test
    void kompileComputerSubcommandIsRegisteredInMainCommand() {
        StringWriter out = new StringWriter();
        CommandLine cli = new CommandLine(new MainCommand());
        cli.setOut(new PrintWriter(out));
        int rc = cli.execute("computer", "--help");
        assertEquals(0, rc);
        assertTrue(out.toString().contains("screenshot"));
        assertTrue(out.toString().contains("action"));
    }
}
