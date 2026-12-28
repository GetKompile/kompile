/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness;

import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LoopDetectorVisualStallTest {

    private static final ObjectMapper OM = new ObjectMapper();

    private static ToolResult.ImageContent makePatternImage(boolean variantB) throws Exception {
        System.setProperty("java.awt.headless", "true");
        BufferedImage img = new BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        if (!variantB) {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 320, 200);
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, 160, 200);
            g.setColor(Color.DARK_GRAY);
            g.fillRect(160, 0, 160, 100);
        } else {
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, 320, 200);
            g.setColor(Color.WHITE);
            g.fillRect(160, 0, 160, 200);
            g.setColor(Color.LIGHT_GRAY);
            g.fillRect(0, 100, 160, 100);
        }
        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return new ToolResult.ImageContent("image/png",
                Base64.getEncoder().encodeToString(baos.toByteArray()), "shot.png", 320, 200);
    }

    @Test
    void unchangedScreenTriggersWarnAt3AndTerminateAt5EvenWithDistinctCoordinates() throws Exception {
        ToolResult.ImageContent screenA = makePatternImage(false);
        ToolResult.ImageContent screenB = makePatternImage(true);
        LoopDetector detector = new LoopDetector();

        // First screenshot establishes baseline (streak=0)
        assertEquals(LoopDetector.Action.PROCEED, detector.afterToolResult(
                "computer", OM.createObjectNode().put("action", "click").put("x", 10), "ok-0", false, List.of(screenA)).action());
        // 1st and 2nd unchanged screenshots
        assertEquals(LoopDetector.Action.PROCEED, detector.afterToolResult(
                "computer", OM.createObjectNode().put("action", "click").put("x", 15), "ok-1", false, List.of(screenA)).action());
        assertEquals(LoopDetector.Action.PROCEED, detector.afterToolResult(
                "computer", OM.createObjectNode().put("action", "click").put("x", 20), "ok-2", false, List.of(screenA)).action());

        // 3rd consecutive unchanged screenshot -> WARN
        LoopDetector.Verdict warn = detector.afterToolResult(
                "computer", OM.createObjectNode().put("action", "click").put("x", 25), "ok-3", false, List.of(screenA));
        assertEquals(LoopDetector.Action.WARN, warn.action());
        assertTrue(warn.notice().contains("visually unchanged"));

        // Screen changes -> streak resets
        assertEquals(LoopDetector.Action.PROCEED, detector.afterToolResult(
                "computer", OM.createObjectNode().put("action", "click").put("x", 30), "ok-4", false, List.of(screenB)).action());

        // 5 consecutive unchanged screenshots on screenB -> TERMINATE
        LoopDetector.Verdict v = LoopDetector.Verdict.PROCEED;
        for (int i = 1; i <= 5; i++) {
            v = detector.afterToolResult(
                    "computer", OM.createObjectNode().put("action", "click").put("x", 100 + i), "ok-b-" + i, false, List.of(screenB));
        }
        assertEquals(LoopDetector.Action.TERMINATE, v.action());
        assertTrue(detector.isTerminated());
    }
}
