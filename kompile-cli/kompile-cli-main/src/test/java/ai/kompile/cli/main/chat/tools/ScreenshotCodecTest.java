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

import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.*;

class ScreenshotCodecTest {

    @Test
    void targetSizePreservesAspectRatioAndRespectsAnthropicEdgeAndTileCaps() {
        // 2560x1600 Retina 16:10 exceeds both 1568px edge and 1568 tiles at 28x28
        ScreenshotCodec.Size retina = ScreenshotCodec.targetSize(2560, 1600, ScreenshotCodec.Profile.ANTHROPIC);
        assertTrue(retina.width() <= 1568);
        assertTrue(retina.height() <= 1568);
        assertTrue(ScreenshotCodec.tileCount(retina.width(), retina.height(), 28) <= 1568);
        assertEquals(2560.0 / 1600.0, (double) retina.width() / retina.height(), 0.02);

        // 1920x1080 16:9
        ScreenshotCodec.Size fhd = ScreenshotCodec.targetSize(1920, 1080, ScreenshotCodec.Profile.ANTHROPIC);
        assertTrue(fhd.width() <= 1568);
        assertTrue(ScreenshotCodec.tileCount(fhd.width(), fhd.height(), 28) <= 1568);

        // Small image passes through unchanged
        ScreenshotCodec.Size small = ScreenshotCodec.targetSize(800, 600, ScreenshotCodec.Profile.ANTHROPIC);
        assertEquals(800, small.width());
        assertEquals(600, small.height());

        // Portrait orientation transposes cleanly
        ScreenshotCodec.Size portrait = ScreenshotCodec.targetSize(1600, 2560, ScreenshotCodec.Profile.ANTHROPIC);
        assertEquals(retina.height(), portrait.width());
        assertEquals(retina.width(), portrait.height());
    }

    @Test
    void rescaleRoundTripHasSubTwoPixelErrorAcrossResolutions() {
        int[][] cases = {
                {1280, 800, 1140, 720},
                {1920, 1080, 1800, 990},
                {2560, 1600, 2320, 1480},
                {1366, 768, 683, 384}
        };
        for (int[] c : cases) {
            int origW = c[0], origH = c[1], sx = c[2], sy = c[3];
            ScreenshotCodec.Size sent = ScreenshotCodec.targetSize(origW, origH, ScreenshotCodec.Profile.ANTHROPIC);
            ScreenshotCodec.Point model = ScreenshotCodec.scaleToModel(sx, sy, origW, origH, sent.width(), sent.height());
            ScreenshotCodec.Point back = ScreenshotCodec.rescaleToScreen(model.x(), model.y(), sent.width(), sent.height(), origW, origH);
            assertTrue(Math.abs(back.x() - sx) <= 2, "X drift too large for " + origW + "x" + origH);
            assertTrue(Math.abs(back.y() - sy) <= 2, "Y drift too large for " + origW + "x" + origH);
        }
    }

    @Test
    void normalized1000MapsAccuratelyAndClampsBounds() {
        ScreenshotCodec.Point center = ScreenshotCodec.fromNormalized1000(500.0, 500.0, 1920, 1080);
        assertEquals(960, center.x());
        assertEquals(540, center.y());

        ScreenshotCodec.Point edge = ScreenshotCodec.fromNormalized1000(1050.0, -20.0, 1920, 1080);
        assertEquals(1919, edge.x());
        assertEquals(0, edge.y());
    }

    @Test
    void encodeProducesValidJpegAndEnforcesMinBytesSanityGuard() throws Exception {
        System.setProperty("java.awt.headless", "true");
        BufferedImage img = new BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.DARK_GRAY);
        g.fillRect(0, 0, 1920, 1080);
        g.setColor(Color.CYAN);
        for (int i = 0; i < 40; i++) {
            g.drawRect(i * 40, i * 20, 120, 60);
        }
        g.dispose();

        ScreenshotCodec.EncodedScreenshot encoded =
                ScreenshotCodec.encode(img, ScreenshotCodec.Profile.ANTHROPIC, ScreenshotCodec.DEFAULT_MIN_SCREENSHOT_BYTES);
        assertEquals("image/jpeg", encoded.mimeType());
        assertEquals(1920, encoded.originalWidth());
        assertEquals(1080, encoded.originalHeight());
        assertTrue(encoded.sentWidth() <= 1568);
        assertFalse(encoded.base64Data().isBlank());

        // Tiny solid image below absurdly high minBytes must fail fast
        BufferedImage blank = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
        assertThrows(ScreenshotCodec.ScreenshotTooSmallException.class,
                () -> ScreenshotCodec.encode(blank, ScreenshotCodec.Profile.ANTHROPIC, 50_000));
    }
}
