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

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Iterator;

/**
 * Deterministic screenshot resizer, encoder, and bijective coordinate mapper for
 * computer-use agents.
 *
 * <p>Vision encoders cap both the long edge (e.g. 1568 px on Anthropic) and total
 * patch/tile count (e.g. 1568 tiles of 28x28 px). Sending an oversized screenshot
 * forces server-side resizing into a coordinate space the client never observed,
 * introducing systematic click drift. Pre-resizing here keeps the model's observed
 * coordinate space exact and maps model clicks back to native screen pixels.</p>
 */
public final class ScreenshotCodec {

    public static final int DEFAULT_MIN_SCREENSHOT_BYTES = 1_024;

    public record Profile(int maxEdgePx, int maxTiles, int pxPerTile, float jpegQuality, boolean preferJpeg) {
        /** Matches Anthropic's vision encoder budget (1568px long edge, 1568 tiles at 28x28). */
        public static final Profile ANTHROPIC = new Profile(1_568, 1_568, 28, 0.85f, true);
        /** General high-resolution profile for OpenAI / Gemini / Qwen3-VL / EvoCUA / Fara1.5. */
        public static final Profile GENERAL = new Profile(1_920, 2_560, 28, 0.85f, true);
        /** Lossless PNG profile for crisp small-text UI fixtures / OCR / synthetic evals. */
        public static final Profile LOSSLESS_ANTHROPIC = new Profile(1_568, 1_568, 28, 1.0f, false);
    }

    public record Size(int width, int height) {}

    public record Point(int x, int y) {}

    public record EncodedScreenshot(
            String mimeType,
            String base64Data,
            int originalWidth,
            int originalHeight,
            int sentWidth,
            int sentHeight,
            int encodedBytes
    ) {
        public ToolResult.ImageContent toImageContent(String path) {
            return new ToolResult.ImageContent(mimeType, base64Data, path, sentWidth, sentHeight);
        }
    }

    public static final class ScreenshotTooSmallException extends IOException {
        public ScreenshotTooSmallException(String message) {
            super(message);
        }
    }

    private ScreenshotCodec() {
    }

    /** Integer ceil(px / pxPerTile). */
    public static int tilesForAxis(int px, int pxPerTile) {
        if (px <= 0) return 0;
        return (px - 1) / pxPerTile + 1;
    }

    /** Total patch/tile count for an image of dimensions {@code width x height}. */
    public static int tileCount(int width, int height, int pxPerTile) {
        return tilesForAxis(width, pxPerTile) * tilesForAxis(height, pxPerTile);
    }

    /**
     * Largest {@code (w, h)} preserving aspect ratio that satisfies both
     * {@code max(w, h) <= profile.maxEdgePx()} and
     * {@code tileCount(w, h, profile.pxPerTile()) <= profile.maxTiles()}.
     * Returns the input unchanged when already within budget.
     */
    public static Size targetSize(int width, int height, Profile profile) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Image dimensions must be positive: " + width + "x" + height);
        }
        Profile p = profile != null ? profile : Profile.ANTHROPIC;
        if (width <= p.maxEdgePx() && height <= p.maxEdgePx()
                && tileCount(width, height, p.pxPerTile()) <= p.maxTiles()) {
            return new Size(width, height);
        }
        if (height > width) {
            Size transposed = targetSize(height, width, p);
            return new Size(transposed.height(), transposed.width());
        }
        double aspect = (double) width / (double) height;
        int lo = 1;
        int hi = width;
        while (lo + 1 < hi) {
            int midW = (lo + hi) >>> 1;
            int midH = Math.max(1, (int) Math.round(midW / aspect));
            if (midW <= p.maxEdgePx() && tileCount(midW, midH, p.pxPerTile()) <= p.maxTiles()) {
                lo = midW;
            } else {
                hi = midW;
            }
        }
        int finalH = Math.max(1, (int) Math.round(lo / aspect));
        return new Size(lo, finalH);
    }

    /** Decode, resize to {@code profile}, encode, and enforce {@code minBytes}. */
    public static EncodedScreenshot encode(byte[] rawBytes, Profile profile, int minBytes) throws IOException {
        if (rawBytes == null || rawBytes.length == 0) {
            throw new ScreenshotTooSmallException("Screenshot payload is empty");
        }
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(rawBytes));
        if (img == null) {
            throw new IOException("Unsupported or corrupt image payload (" + rawBytes.length + " bytes)");
        }
        return encode(img, profile, minBytes);
    }

    /** Resize a {@link BufferedImage} to {@code profile}, encode, and enforce {@code minBytes}. */
    public static EncodedScreenshot encode(BufferedImage source, Profile profile, int minBytes) throws IOException {
        if (source == null) {
            throw new IllegalArgumentException("source image is null");
        }
        Profile p = profile != null ? profile : Profile.ANTHROPIC;
        int origW = source.getWidth();
        int origH = source.getHeight();
        Size target = targetSize(origW, origH, p);

        BufferedImage prepared;
        if (target.width() != origW || target.height() != origH || (p.preferJpeg() && source.getColorModel().hasAlpha())) {
            int imageType = p.preferJpeg() ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB;
            prepared = new BufferedImage(target.width(), target.height(), imageType);
            Graphics2D g = prepared.createGraphics();
            try {
                if (p.preferJpeg()) {
                    g.setColor(Color.WHITE);
                    g.fillRect(0, 0, target.width(), target.height());
                }
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.drawImage(source, 0, 0, target.width(), target.height(), null);
            } finally {
                g.dispose();
            }
        } else {
            prepared = source;
        }

        byte[] encoded;
        String mimeType;
        if (p.preferJpeg()) {
            encoded = encodeJpeg(prepared, p.jpegQuality());
            mimeType = "image/jpeg";
        } else {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(prepared, "png", baos);
            encoded = baos.toByteArray();
            mimeType = "image/png";
        }

        if (minBytes > 0 && encoded.length < minBytes) {
            throw new ScreenshotTooSmallException(
                    "Encoded screenshot is " + encoded.length + " bytes (< " + minBytes
                            + "). This usually means screen capture permission is missing or the capture is blank.");
        }

        return new EncodedScreenshot(
                mimeType,
                Base64.getEncoder().encodeToString(encoded),
                origW,
                origH,
                target.width(),
                target.height(),
                encoded.length
        );
    }

    /** Map model coordinates from the resized image space back to original screen pixels. */
    public static Point rescaleToScreen(int modelX, int modelY, int sentW, int sentH, int origW, int origH) {
        if (sentW <= 0 || sentH <= 0 || origW <= 0 || origH <= 0) {
            throw new IllegalArgumentException("Dimensions must be positive");
        }
        int sx = clamp((int) Math.round((double) modelX * origW / sentW), 0, origW - 1);
        int sy = clamp((int) Math.round((double) modelY * origH / sentH), 0, origH - 1);
        return new Point(sx, sy);
    }

    /** Map Qwen3-VL / EvoCUA / OpenCUA / UI-TARS normalized [0..1000] coordinates to native screen pixels. */
    public static Point fromNormalized1000(double normX, double normY, int origW, int origH) {
        if (origW <= 0 || origH <= 0) {
            throw new IllegalArgumentException("Dimensions must be positive");
        }
        int sx = clamp((int) Math.round(normX * origW / 1000.0), 0, origW - 1);
        int sy = clamp((int) Math.round(normY * origH / 1000.0), 0, origH - 1);
        return new Point(sx, sy);
    }

    /** Map native screen pixels into the resized image coordinate space (useful for overlays & oracle checks). */
    public static Point scaleToModel(int screenX, int screenY, int origW, int origH, int sentW, int sentH) {
        if (sentW <= 0 || sentH <= 0 || origW <= 0 || origH <= 0) {
            throw new IllegalArgumentException("Dimensions must be positive");
        }
        int mx = clamp((int) Math.round((double) screenX * sentW / origW), 0, sentW - 1);
        int my = clamp((int) Math.round((double) screenY * sentH / origH), 0, sentH - 1);
        return new Point(mx, my);
    }

    private static byte[] encodeJpeg(BufferedImage rgb, float quality) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            ImageIO.write(rgb, "jpg", baos);
            return baos.toByteArray();
        }
        ImageWriter writer = writers.next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(baos)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(Math.max(0.1f, Math.min(1.0f, quality)));
            }
            writer.write(null, new IIOImage(rgb, null, null), param);
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
