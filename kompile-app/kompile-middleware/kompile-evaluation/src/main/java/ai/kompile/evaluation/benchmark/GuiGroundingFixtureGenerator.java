/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Generates deterministic synthetic desktop GUI screenshots with exact ground-truth
 * bounding boxes across multiple resolutions (1280x800, 1920x1080, 2560x1600 Retina 2x,
 * 1366x768), and loads external ScreenSpot-Pro / OSWorld-G JSONL grounding datasets.
 *
 * <p>Zero Docker, zero Python, zero external assets — runs cleanly on headless JVMs
 * ({@code java.awt.headless=true}).</p>
 */
public final class GuiGroundingFixtureGenerator {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record BBox(int x1, int y1, int x2, int y2) {
        public boolean contains(int x, int y) {
            return x >= x1 && x <= x2 && y >= y1 && y <= y2;
        }

        public int centerX() {
            return (x1 + x2) / 2;
        }

        public int centerY() {
            return (y1 + y2) / 2;
        }

        public int width() {
            return Math.max(0, x2 - x1);
        }

        public int height() {
            return Math.max(0, y2 - y1);
        }
    }

    public record GroundingCase(
            String id,
            String app,
            String category,
            String instruction,
            Path imagePath,
            int imageWidth,
            int imageHeight,
            BBox bbox
    ) {
        public String resolutionKey() {
            return imageWidth + "x" + imageHeight;
        }
    }

    private record ResolutionSpec(String label, int width, int height, double scale) {}

    private static final List<ResolutionSpec> CALIBRATION_RESOLUTIONS = List.of(
            new ResolutionSpec("1280x800", 1280, 800, 1.0),
            new ResolutionSpec("1920x1080", 1920, 1080, 1.25),
            new ResolutionSpec("2560x1600", 2560, 1600, 1.75),
            new ResolutionSpec("1366x768", 1366, 768, 1.0)
    );

    private GuiGroundingFixtureGenerator() {
    }

    /**
     * Generate synthetic calibration screenshots into {@code outputDir} and return up to
     * {@code limit} labeled grounding cases (spanning toolbar buttons, sidebar items,
     * dialog actions, form inputs, small icons, and spreadsheet cells across 4 resolutions).
     */
    public static List<GroundingCase> generateSyntheticCalibration(Path outputDir, int limit) throws IOException {
        System.setProperty("java.awt.headless", "true");
        Files.createDirectories(outputDir);
        List<GroundingCase> all = new ArrayList<>();

        for (ResolutionSpec res : CALIBRATION_RESOLUTIONS) {
            Path imgPath = outputDir.resolve("calibration-" + res.label() + ".png");
            List<TargetWidget> widgets = renderDesktopFixture(res, imgPath);
            for (TargetWidget w : widgets) {
                all.add(new GroundingCase(
                        res.label() + "::" + w.id(),
                        w.app(),
                        w.category(),
                        w.instruction(),
                        imgPath,
                        res.width(),
                        res.height(),
                        w.bbox()
                ));
            }
        }
        if (limit > 0 && limit < all.size()) {
            return List.copyOf(all.subList(0, limit));
        }
        return List.copyOf(all);
    }

    /**
     * Load external ScreenSpot-Pro / OSWorld-G style JSONL annotations.
     *
     * <p>Supported fields per line: {@code id}, {@code image_path} (or {@code img_filename}),
     * {@code instruction}, {@code bbox} ({@code [x1,y1,x2,y2]} in pixels or normalized {@code [0..1]}),
     * optional {@code app}, {@code category}, {@code img_size} ({@code [w,h]}).</p>
     */
    public static List<GroundingCase> loadJsonlDataset(Path jsonlPath, int limit) throws IOException {
        Path baseDir = jsonlPath.toAbsolutePath().normalize().getParent();
        List<GroundingCase> cases = new ArrayList<>();
        List<String> lines = Files.readAllLines(jsonlPath, StandardCharsets.UTF_8);
        int idx = 0;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            idx++;
            JsonNode node = MAPPER.readTree(line);
            String id = node.path("id").asText("case-" + idx);
            String app = node.path("app").asText(node.path("application").asText("desktop"));
            String category = node.path("category").asText(node.path("ui_type").asText("widget"));
            String instruction = node.path("instruction").asText("");
            String rawImg = node.path("image_path").asText(node.path("img_filename").asText(""));
            if (instruction.isBlank() || rawImg.isBlank()) continue;

            Path imgPath = Path.of(rawImg);
            if (!imgPath.isAbsolute() && baseDir != null) {
                imgPath = baseDir.resolve(imgPath).normalize();
            }

            int width = 0;
            int height = 0;
            JsonNode imgSize = node.path("img_size");
            if (imgSize.isArray() && imgSize.size() == 2) {
                width = imgSize.get(0).asInt(0);
                height = imgSize.get(1).asInt(0);
            }
            if ((width <= 0 || height <= 0) && Files.isRegularFile(imgPath)) {
                BufferedImage img = ImageIO.read(imgPath.toFile());
                if (img != null) {
                    width = img.getWidth();
                    height = img.getHeight();
                }
            }
            if (width <= 0 || height <= 0) continue;

            JsonNode bboxNode = node.path("bbox");
            if (!bboxNode.isArray() || bboxNode.size() != 4) continue;
            double b0 = bboxNode.get(0).asDouble();
            double b1 = bboxNode.get(1).asDouble();
            double b2 = bboxNode.get(2).asDouble();
            double b3 = bboxNode.get(3).asDouble();
            boolean normalized = b0 >= 0.0 && b1 >= 0.0 && b2 <= 1.0 && b3 <= 1.0 && (b2 > b0 || b3 > b1);
            int x1 = normalized ? (int) Math.round(b0 * width) : (int) Math.round(b0);
            int y1 = normalized ? (int) Math.round(b1 * height) : (int) Math.round(b1);
            int x2 = normalized ? (int) Math.round(b2 * width) : (int) Math.round(b2);
            int y2 = normalized ? (int) Math.round(b3 * height) : (int) Math.round(b3);

            cases.add(new GroundingCase(id, app, category, instruction, imgPath, width, height, new BBox(x1, y1, x2, y2)));
            if (limit > 0 && cases.size() >= limit) break;
        }
        return List.copyOf(cases);
    }

    private record TargetWidget(String id, String app, String category, String instruction, BBox bbox) {}

    private static List<TargetWidget> renderDesktopFixture(ResolutionSpec res, Path outPath) throws IOException {
        int w = res.width();
        int h = res.height();
        double s = res.scale();
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        List<TargetWidget> widgets = new ArrayList<>();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            // Background desktop canvas
            g.setColor(new Color(242, 245, 249));
            g.fillRect(0, 0, w, h);

            int topH = (int) Math.round(52 * s);
            int sideW = (int) Math.round(210 * s);

            // Top application toolbar
            g.setColor(new Color(30, 41, 59));
            g.fillRect(0, 0, w, topH);

            Font titleFont = new Font(Font.SANS_SERIF, Font.BOLD, Math.max(13, (int) Math.round(15 * s)));
            Font uiFont = new Font(Font.SANS_SERIF, Font.PLAIN, Math.max(12, (int) Math.round(13 * s)));
            Font boldFont = new Font(Font.SANS_SERIF, Font.BOLD, Math.max(12, (int) Math.round(13 * s)));

            g.setFont(titleFont);
            g.setColor(Color.WHITE);
            g.drawString("Kompile Workspace", (int) Math.round(18 * s), (int) Math.round(32 * s));

            // 1. Primary toolbar button: "Run Build"
            int btnY = (int) Math.round(10 * s);
            int btnH = (int) Math.round(32 * s);
            int runX = (int) Math.round(240 * s);
            int runW = (int) Math.round(112 * s);
            drawButton(g, runX, btnY, runW, btnH, "Run Build", new Color(37, 99, 235), Color.WHITE, boldFont);
            widgets.add(new TargetWidget("toolbar-run-build", "workspace", "button",
                    "Click the blue 'Run Build' button in the top toolbar",
                    new BBox(runX, btnY, runX + runW, btnY + btnH)));

            // 2. Secondary toolbar button: "Export CSV"
            int expX = runX + runW + (int) Math.round(14 * s);
            int expW = (int) Math.round(118 * s);
            drawButton(g, expX, btnY, expW, btnH, "Export CSV", new Color(71, 85, 105), Color.WHITE, uiFont);
            widgets.add(new TargetWidget("toolbar-export-csv", "workspace", "button",
                    "Click the 'Export CSV' button in the top toolbar",
                    new BBox(expX, btnY, expX + expW, btnY + btnH)));

            // 3. Small icon button in top-right: Settings gear (fine-grained small target)
            int iconSize = (int) Math.round(28 * s);
            int gearX = w - iconSize - (int) Math.round(18 * s);
            int gearY = (topH - iconSize) / 2;
            g.setColor(new Color(51, 65, 85));
            g.fillRoundRect(gearX, gearY, iconSize, iconSize, 6, 6);
            g.setColor(new Color(226, 232, 240));
            g.setStroke(new BasicStroke(Math.max(1.5f, (float) (1.8 * s))));
            int pad = (int) Math.round(6 * s);
            g.drawOval(gearX + pad, gearY + pad, iconSize - 2 * pad, iconSize - 2 * pad);
            widgets.add(new TargetWidget("toolbar-settings-icon", "workspace", "icon",
                    "Click the square settings gear icon in the top-right corner of the toolbar",
                    new BBox(gearX, gearY, gearX + iconSize, gearY + iconSize)));

            // Left sidebar
            g.setColor(new Color(226, 232, 240));
            g.fillRect(0, topH, sideW, h - topH);
            String[] navItems = {"Overview", "Datasets", "Pipelines", "Evaluations", "Settings"};
            int navY = topH + (int) Math.round(20 * s);
            int navH = (int) Math.round(36 * s);
            for (int i = 0; i < navItems.length; i++) {
                int y = navY + i * (navH + (int) Math.round(8 * s));
                int x = (int) Math.round(12 * s);
                int nw = sideW - (int) Math.round(24 * s);
                boolean active = i == 3;
                g.setColor(active ? new Color(219, 234, 254) : Color.WHITE);
                g.fillRoundRect(x, y, nw, navH, 8, 8);
                g.setColor(active ? new Color(30, 64, 175) : new Color(51, 65, 85));
                g.setFont(active ? boldFont : uiFont);
                g.drawString(navItems[i], x + (int) Math.round(14 * s), y + (int) Math.round(23 * s));
                if (i == 3) {
                    // 4. Sidebar item: "Evaluations"
                    widgets.add(new TargetWidget("sidebar-evaluations", "workspace", "nav",
                            "Click the 'Evaluations' item in the left sidebar",
                            new BBox(x, y, x + nw, y + navH)));
                }
            }

            // Main content area: Search input + Data table + Bottom-right dialog
            int contentX = sideW + (int) Math.round(28 * s);
            int searchY = topH + (int) Math.round(24 * s);
            int searchW = (int) Math.round(360 * s);
            int searchH = (int) Math.round(34 * s);
            g.setColor(Color.WHITE);
            g.fillRoundRect(contentX, searchY, searchW, searchH, 6, 6);
            g.setColor(new Color(148, 163, 184));
            g.setStroke(new BasicStroke(1.5f));
            g.drawRoundRect(contentX, searchY, searchW, searchH, 6, 6);
            g.setFont(uiFont);
            g.setColor(new Color(100, 116, 139));
            g.drawString("Search benchmark runs...", contentX + (int) Math.round(12 * s), searchY + (int) Math.round(22 * s));
            // 5. Search text field
            widgets.add(new TargetWidget("search-input", "workspace", "input",
                    "Click inside the 'Search benchmark runs...' text input box",
                    new BBox(contentX, searchY, contentX + searchW, searchY + searchH)));

            // Data table (3 rows x 3 cols)
            int tableY = searchY + searchH + (int) Math.round(26 * s);
            int colW = (int) Math.round(170 * s);
            int rowH = (int) Math.round(34 * s);
            String[][] table = {
                    {"Model", "OSWorld", "Status"},
                    {"EvoCUA-8B", "46.1%", "Passed"},
                    {"Fara1.5-9B", "63.4%", "Queued"},
                    {"Qwen3-VL-32B", "42.9%", "Passed"}
            };
            for (int r = 0; r < table.length; r++) {
                for (int c = 0; c < 3; c++) {
                    int cx = contentX + c * colW;
                    int cy = tableY + r * rowH;
                    g.setColor(r == 0 ? new Color(241, 245, 249) : Color.WHITE);
                    g.fillRect(cx, cy, colW, rowH);
                    g.setColor(new Color(203, 213, 225));
                    g.drawRect(cx, cy, colW, rowH);
                    g.setFont(r == 0 ? boldFont : uiFont);
                    g.setColor(new Color(15, 23, 42));
                    g.drawString(table[r][c], cx + (int) Math.round(10 * s), cy + (int) Math.round(22 * s));
                    if (r == 2 && c == 1) {
                        // 6. Specific spreadsheet/table cell: Fara1.5-9B score "63.4%"
                        widgets.add(new TargetWidget("table-cell-fara-score", "table", "cell",
                                "Click the table cell showing '63.4%' in the Fara1.5-9B row",
                                new BBox(cx, cy, cx + colW, cy + rowH)));
                    }
                }
            }

            // Bottom-right confirmation dialog (tests far corner coordinate accuracy!)
            int dlgW = (int) Math.round(320 * s);
            int dlgH = (int) Math.round(150 * s);
            int dlgX = w - dlgW - (int) Math.round(32 * s);
            int dlgY = h - dlgH - (int) Math.round(32 * s);
            g.setColor(Color.WHITE);
            g.fillRoundRect(dlgX, dlgY, dlgW, dlgH, 10, 10);
            g.setColor(new Color(148, 163, 184));
            g.drawRoundRect(dlgX, dlgY, dlgW, dlgH, 10, 10);
            g.setFont(boldFont);
            g.setColor(new Color(15, 23, 42));
            g.drawString("Confirm Deployment", dlgX + (int) Math.round(18 * s), dlgY + (int) Math.round(32 * s));
            g.setFont(uiFont);
            g.setColor(new Color(71, 85, 105));
            g.drawString("Promote candidate build to staging?", dlgX + (int) Math.round(18 * s), dlgY + (int) Math.round(64 * s));

            int dlgBtnW = (int) Math.round(104 * s);
            int dlgBtnH = (int) Math.round(34 * s);
            int dlgBtnY = dlgY + dlgH - dlgBtnH - (int) Math.round(18 * s);
            int cancelX = dlgX + dlgW - 2 * dlgBtnW - (int) Math.round(28 * s);
            int approveX = dlgX + dlgW - dlgBtnW - (int) Math.round(16 * s);

            drawButton(g, cancelX, dlgBtnY, dlgBtnW, dlgBtnH, "Cancel", new Color(226, 232, 240), new Color(15, 23, 42), uiFont);
            drawButton(g, approveX, dlgBtnY, dlgBtnW, dlgBtnH, "Approve", new Color(22, 163, 74), Color.WHITE, boldFont);

            // 7. Bottom-right green "Approve" button
            widgets.add(new TargetWidget("dialog-approve", "dialog", "button",
                    "Click the green 'Approve' button in the bottom-right Confirm Deployment dialog",
                    new BBox(approveX, dlgBtnY, approveX + dlgBtnW, dlgBtnY + dlgBtnH)));
        } finally {
            g.dispose();
        }
        ImageIO.write(img, "png", outPath.toFile());
        return widgets;
    }

    private static void drawButton(Graphics2D g, int x, int y, int w, int h,
                                   String label, Color bg, Color fg, Font font) {
        g.setColor(bg);
        g.fillRoundRect(x, y, w, h, 7, 7);
        g.setFont(font);
        g.setColor(fg);
        FontMetrics fm = g.getFontMetrics();
        int tx = x + (w - fm.stringWidth(label)) / 2;
        int ty = y + (h - fm.getHeight()) / 2 + fm.getAscent();
        g.drawString(label, tx, ty);
    }
}
