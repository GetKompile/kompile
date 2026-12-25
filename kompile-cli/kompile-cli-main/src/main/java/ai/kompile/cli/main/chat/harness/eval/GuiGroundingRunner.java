/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.tools.ScreenshotCodec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native in-process Tier 1 Computer-Use GUI Grounding & Coordinate-Calibration runner
 * for {@code kompile eval gui-grounding} and {@code kompile eval builtin run gui-grounding}.
 *
 * <p>Runs directly inside the {@code kompile} binary/CLI with zero shell scripts, zero Docker,
 * zero Python, and zero Maven checkout. Drives any vision model configured in Kompile
 * (Anthropic, OpenAI, Gemini, OpenRouter, Ollama, vLLM, or {@code kompile-local}) directly
 * through {@link DirectLlmClient} + {@link ChatConfig} and {@link ScreenshotCodec}.</p>
 */
public final class GuiGroundingRunner {

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final int VISION_TOKENS_PER_IMAGE_ESTIMATE = DirectLlmClient.IMAGE_TOKEN_ESTIMATE;
    private static final int PROMPT_TEXT_TOKENS_ESTIMATE = 120;
    private static final int OUTPUT_TOKENS_ESTIMATE = 48;

    private static final Pattern JSON_XY = Pattern.compile(
            "\"x\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?)\\s*,\\s*\"y\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern CLICK_CALL_XY = Pattern.compile(
            "(?:click|point|tap|move)[^0-9-]*\\(?\\s*(-?[0-9]+(?:\\.[0-9]+)?)\\s*,\\s*(-?[0-9]+(?:\\.[0-9]+)?)\\s*\\)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PAIR_XY = Pattern.compile(
            "[\\[\\(]\\s*(-?[0-9]+(?:\\.[0-9]+)?)\\s*,\\s*(-?[0-9]+(?:\\.[0-9]+)?)\\s*[\\]\\)]");

    public enum CoordMode {
        PIXEL,
        NORMALIZED_1000;

        public static CoordMode parse(String raw) {
            if (raw == null || raw.isBlank()) return PIXEL;
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            if ("normalized-1000".equals(norm) || "normalized".equals(norm)
                    || "1000".equals(norm) || "qwen".equals(norm)) {
                return NORMALIZED_1000;
            }
            return PIXEL;
        }
    }

    public record BBox(int x1, int y1, int x2, int y2) {
        public boolean contains(int x, int y) {
            return x >= x1 && x <= x2 && y >= y1 && y <= y2;
        }
        public int centerX() { return (x1 + x2) / 2; }
        public int centerY() { return (y1 + y2) / 2; }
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

    public record Config(
            String suite,
            Path datasetPath,
            Path fixtureDir,
            Path runsDir,
            String jobName,
            int limit,
            List<String> arms,
            CoordMode coordMode,
            ScreenshotCodec.Profile codecProfile,
            String provider,
            String model,
            String auth,
            String credential,
            String effort,
            String apiBase,
            boolean planOnly,
            double maxCostUsd,
            double inputPricePer1M,
            double outputPricePer1M
    ) {
        public static Config defaults(String suite) {
            String s = (suite == null || suite.isBlank()) ? "gui-grounding" : suite;
            return new Config(
                    s,
                    null,
                    defaultFixturesDirectory(),
                    defaultRunsDirectory(),
                    s + "-run",
                    28,
                    List.of("oracle"),
                    CoordMode.PIXEL,
                    ScreenshotCodec.Profile.LOSSLESS_ANTHROPIC,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    false,
                    0.0,
                    0.0,
                    0.0
            );
        }
    }

    public record PredictedPoint(double rawX, double rawY, int screenX, int screenY, String rawResponse) {}

    @FunctionalInterface
    public interface GroundingPredictor {
        PredictedPoint predict(GroundingCase testCase,
                               ScreenshotCodec.EncodedScreenshot encoded) throws IOException;
    }

    public record CaseOutcome(
            String id,
            String app,
            String category,
            String resolution,
            int origWidth,
            int origHeight,
            int sentWidth,
            int sentHeight,
            BBox expectedBBox,
            boolean parsed,
            int predictedScreenX,
            int predictedScreenY,
            boolean hit,
            double pixelError,
            int driftDx,
            int driftDy,
            long latencyMs,
            String error
    ) {}

    public record ArmSummary(
            String arm,
            String coordMode,
            int totalCases,
            int parsedCount,
            int hitCount,
            double parseRate,
            double hitRate,
            double meanPixelError,
            double p95PixelError,
            double meanDriftDx,
            double meanDriftDy,
            Map<String, Double> hitRateByResolution,
            Map<String, Double> hitRateByCategory,
            List<CaseOutcome> outcomes
    ) {}

    public record RunReport(
            String suite,
            String jobName,
            String timestamp,
            boolean planOnly,
            long estimatedInputTokens,
            long estimatedOutputTokens,
            double estimatedCostUsd,
            List<ArmSummary> arms,
            Path compareJsonPath,
            Path compareMdPath
    ) {}

    private record ResolutionSpec(String label, int width, int height, double scale) {}
    private record TargetWidget(String id, String app, String category, String instruction, BBox bbox) {}

    private static final List<ResolutionSpec> CALIBRATION_RESOLUTIONS = List.of(
            new ResolutionSpec("1280x800", 1280, 800, 1.0),
            new ResolutionSpec("1920x1080", 1920, 1080, 1.25),
            new ResolutionSpec("2560x1600", 2560, 1600, 1.75),
            new ResolutionSpec("1366x768", 1366, 768, 1.0)
    );

    private static final List<ResolutionSpec> MOBILE_CALIBRATION_RESOLUTIONS = List.of(
            new ResolutionSpec("1080x2400", 1080, 2400, 2.2),
            new ResolutionSpec("390x844", 390, 844, 0.85)
    );

    private GuiGroundingRunner() {
    }

    public static Path defaultRunsDirectory() {
        return KompileHome.homeDirectory().toPath().resolve("evals").resolve("runs").resolve("computer-use");
    }

    public static Path defaultFixturesDirectory() {
        return KompileHome.homeDirectory().toPath().resolve("evals").resolve("fixtures").resolve("gui-grounding");
    }

    /** Generate deterministic synthetic multi-resolution desktop calibration fixtures. */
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

    /** Load ScreenSpot-Pro / OSWorld-G style JSONL annotations (pixel or normalized [0..1] bboxes). */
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

    /** Parse (x, y) coordinates from JSON, click(x, y), or [x, y] model output. */
    public static Optional<double[]> parseCoordinates(String responseText) {
        if (responseText == null || responseText.isBlank()) return Optional.empty();
        for (Pattern p : List.of(JSON_XY, CLICK_CALL_XY, PAIR_XY)) {
            Matcher m = p.matcher(responseText);
            if (m.find()) {
                try {
                    return Optional.of(new double[]{
                            Double.parseDouble(m.group(1)),
                            Double.parseDouble(m.group(2))
                    });
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return Optional.empty();
    }

    /** Rescale raw model coordinates back to native screen pixel coordinates via {@link ScreenshotCodec}. */
    public static ScreenshotCodec.Point toScreenPoint(double rawX, double rawY,
                                                      int sentW, int sentH,
                                                      int origW, int origH,
                                                      CoordMode mode) {
        if (mode == CoordMode.NORMALIZED_1000) {
            return ScreenshotCodec.fromNormalized1000(rawX, rawY, origW, origH);
        }
        return ScreenshotCodec.rescaleToScreen(
                (int) Math.round(rawX), (int) Math.round(rawY), sentW, sentH, origW, origH);
    }

    public static RunReport run(Config config) throws IOException {
        return run(config, null);
    }

    /** Generate deterministic synthetic multi-resolution portrait mobile calibration fixtures. */
    public static List<GroundingCase> generateMobileSyntheticCalibration(Path outputDir, int limit) throws IOException {
        System.setProperty("java.awt.headless", "true");
        Files.createDirectories(outputDir);
        List<GroundingCase> all = new ArrayList<>();
        for (ResolutionSpec res : MOBILE_CALIBRATION_RESOLUTIONS) {
            Path imgPath = outputDir.resolve("mobile-calibration-" + res.label() + ".png");
            List<TargetWidget> widgets = renderMobileFixture(res, imgPath);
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

    private static List<TargetWidget> renderMobileFixture(ResolutionSpec res, Path outPath) throws IOException {
        int w = res.width();
        int h = res.height();
        double s = res.scale();
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        List<TargetWidget> widgets = new ArrayList<>();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            g.setColor(new Color(248, 250, 252));
            g.fillRect(0, 0, w, h);

            int statusH = (int) Math.round(28 * s);
            int topBarH = (int) Math.round(56 * s);
            int pad = (int) Math.round(16 * s);

            // Status bar + Top app bar
            g.setColor(new Color(15, 23, 42));
            g.fillRect(0, 0, w, statusH + topBarH);
            g.setColor(Color.WHITE);
            g.setFont(new Font("SansSerif", Font.BOLD, (int) Math.max(12, Math.round(16 * s))));
            g.drawString("Kompile Mobile", pad + (int) Math.round(44 * s), statusH + (int) Math.round(34 * s));

            // 1. Back button (top-left)
            int backSize = (int) Math.round(36 * s);
            BBox backBox = new BBox(pad, statusH + (int) Math.round(10 * s), pad + backSize, statusH + (int) Math.round(10 * s) + backSize);
            g.setColor(new Color(51, 65, 85));
            g.fillRoundRect(backBox.x1(), backBox.y1(), backSize, backSize, 12, 12);
            g.setColor(Color.WHITE);
            g.drawString("<", backBox.x1() + (int) Math.round(12 * s), backBox.y2() - (int) Math.round(11 * s));
            widgets.add(new TargetWidget("back-btn", "mobile-app", "icon", "Tap the back arrow button at the top left", backBox));

            // 2. Search input bar
            int searchY = statusH + topBarH + pad;
            int searchH = (int) Math.round(44 * s);
            BBox searchBox = new BBox(pad, searchY, w - pad, searchY + searchH);
            g.setColor(Color.WHITE);
            g.fillRoundRect(searchBox.x1(), searchBox.y1(), searchBox.x2() - searchBox.x1(), searchH, 16, 16);
            g.setColor(new Color(148, 163, 184));
            g.drawRoundRect(searchBox.x1(), searchBox.y1(), searchBox.x2() - searchBox.x1(), searchH, 16, 16);
            g.setColor(new Color(100, 116, 139));
            g.drawString("Search messages & apps...", searchBox.x1() + pad, searchBox.y1() + (int) Math.round(28 * s));
            widgets.add(new TargetWidget("search-field", "mobile-app", "input", "Tap the Search messages & apps input field", searchBox));

            // 3. Notification toggle switch
            int row1Y = searchBox.y2() + (int) Math.round(24 * s);
            int rowH = (int) Math.round(54 * s);
            g.setColor(Color.WHITE);
            g.fillRoundRect(pad, row1Y, w - 2 * pad, rowH, 14, 14);
            g.setColor(new Color(15, 23, 42));
            g.drawString("Wi-Fi Sync", pad * 2, row1Y + (int) Math.round(32 * s));
            int toggleW = (int) Math.round(52 * s);
            int toggleH = (int) Math.round(28 * s);
            BBox toggleBox = new BBox(w - pad * 2 - toggleW, row1Y + (rowH - toggleH) / 2, w - pad * 2, row1Y + (rowH + toggleH) / 2);
            g.setColor(new Color(37, 99, 235));
            g.fillRoundRect(toggleBox.x1(), toggleBox.y1(), toggleW, toggleH, toggleH, toggleH);
            widgets.add(new TargetWidget("wifi-toggle", "mobile-settings", "toggle", "Tap the Wi-Fi Sync toggle switch on the right", toggleBox));

            // 4. Primary CTA button in card
            int cardY = row1Y + rowH + (int) Math.round(24 * s);
            int cardH = (int) Math.round(130 * s);
            g.setColor(Color.WHITE);
            g.fillRoundRect(pad, cardY, w - 2 * pad, cardH, 16, 16);
            g.setColor(new Color(15, 23, 42));
            g.drawString("Pending Update Ready", pad * 2, cardY + (int) Math.round(36 * s));
            int btnW = (int) Math.round(150 * s);
            int btnH = (int) Math.round(42 * s);
            BBox installBox = new BBox(pad * 2, cardY + (int) Math.round(68 * s), pad * 2 + btnW, cardY + (int) Math.round(68 * s) + btnH);
            g.setColor(new Color(16, 185, 129));
            g.fillRoundRect(installBox.x1(), installBox.y1(), btnW, btnH, 12, 12);
            g.setColor(Color.WHITE);
            g.drawString("Install Now", installBox.x1() + (int) Math.round(24 * s), installBox.y1() + (int) Math.round(27 * s));
            widgets.add(new TargetWidget("install-btn", "mobile-app", "button", "Tap the green Install Now button", installBox));

            // 5. Floating Action Button (bottom-right above nav bar)
            int navH = (int) Math.round(64 * s);
            int fabSize = (int) Math.round(56 * s);
            BBox fabBox = new BBox(w - pad - fabSize, h - navH - pad - fabSize, w - pad, h - navH - pad);
            g.setColor(new Color(37, 99, 235));
            g.fillOval(fabBox.x1(), fabBox.y1(), fabSize, fabSize);
            g.setColor(Color.WHITE);
            g.drawString("+", fabBox.centerX() - (int) Math.round(6 * s), fabBox.centerY() + (int) Math.round(6 * s));
            widgets.add(new TargetWidget("compose-fab", "mobile-app", "fab", "Tap the blue floating + compose button near the bottom right", fabBox));

            // 6 & 7. Bottom navigation bar tabs (Chat, Peers, Settings)
            g.setColor(Color.WHITE);
            g.fillRect(0, h - navH, w, navH);
            g.setColor(new Color(226, 232, 240));
            g.drawLine(0, h - navH, w, h - navH);
            int tabW = w / 3;
            String[] tabs = {"Chat", "Peers", "Settings"};
            for (int i = 0; i < tabs.length; i++) {
                BBox tabBox = new BBox(i * tabW + pad / 2, h - navH + (int) Math.round(8 * s),
                        (i + 1) * tabW - pad / 2, h - (int) Math.round(8 * s));
                g.setColor(i == 1 ? new Color(37, 99, 235) : new Color(71, 85, 105));
                g.drawString(tabs[i], tabBox.centerX() - (int) Math.round(22 * s), tabBox.centerY() + (int) Math.round(5 * s));
                if (i == 1) {
                    widgets.add(new TargetWidget("nav-peers", "mobile-nav", "tab", "Tap the Peers tab in the bottom navigation bar", tabBox));
                } else if (i == 2) {
                    widgets.add(new TargetWidget("nav-settings", "mobile-nav", "tab", "Tap the Settings tab in the bottom navigation bar", tabBox));
                }
            }
        } finally {
            g.dispose();
        }
        ImageIO.write(img, "png", outPath.toFile());
        return widgets;
    }

    public static RunReport run(Config config, Map<String, GroundingPredictor> customPredictors) throws IOException {
        boolean mobileSuite = config.suite() != null && (
                config.suite().toLowerCase(Locale.ROOT).contains("mobile")
                        || config.suite().toLowerCase(Locale.ROOT).contains("phone")
                        || config.suite().toLowerCase(Locale.ROOT).contains("android"));
        List<GroundingCase> cases = config.datasetPath() != null
                ? loadJsonlDataset(config.datasetPath(), config.limit())
                : (mobileSuite
                        ? generateMobileSyntheticCalibration(config.fixtureDir(), config.limit())
                        : generateSyntheticCalibration(config.fixtureDir(), config.limit()));

        List<String> arms = (config.arms() == null || config.arms().isEmpty())
                ? List.of("oracle") : config.arms();

        long liveArms = arms.stream().filter(a -> !"oracle".equalsIgnoreCase(a)).count();
        long estInputTokens = Math.max(1L, liveArms) * cases.size()
                * (VISION_TOKENS_PER_IMAGE_ESTIMATE + PROMPT_TEXT_TOKENS_ESTIMATE);
        long estOutputTokens = Math.max(1L, liveArms) * cases.size() * OUTPUT_TOKENS_ESTIMATE;
        double estCostUsd = (estInputTokens / 1_000_000.0) * config.inputPricePer1M()
                + (estOutputTokens / 1_000_000.0) * config.outputPricePer1M();

        if (config.planOnly()) {
            return new RunReport(config.suite(), config.jobName(), Instant.now().toString(),
                    true, estInputTokens, estOutputTokens, estCostUsd, List.of(), null, null);
        }

        if (config.maxCostUsd() > 0.0 && liveArms > 0 && estCostUsd > config.maxCostUsd()) {
            throw new IOException(String.format(Locale.ROOT,
                    "Estimated cost $%.4f exceeds --max-cost-usd $%.4f (aborting before model calls)",
                    estCostUsd, config.maxCostUsd()));
        }

        List<ArmSummary> armSummaries = new ArrayList<>();
        for (String arm : arms) {
            GroundingPredictor predictor = (customPredictors != null && customPredictors.containsKey(arm))
                    ? customPredictors.get(arm)
                    : buildPredictor(arm, config);
            armSummaries.add(evaluateArm(arm, config, cases, predictor));
        }

        Path compareJsonPath = null;
        Path compareMdPath = null;
        if (config.runsDir() != null && config.jobName() != null && !config.jobName().isBlank()) {
            Files.createDirectories(config.runsDir());
            compareJsonPath = config.runsDir().resolve(config.jobName() + "-compare.json");
            compareMdPath = config.runsDir().resolve(config.jobName() + "-compare.md");
            writeCompareReports(config, armSummaries, compareJsonPath, compareMdPath);
        }

        return new RunReport(config.suite(), config.jobName(), Instant.now().toString(),
                false, estInputTokens, estOutputTokens, estCostUsd,
                List.copyOf(armSummaries), compareJsonPath, compareMdPath);
    }

    public static ArmSummary evaluateArm(String arm, Config config,
                                         List<GroundingCase> cases,
                                         GroundingPredictor predictor) throws IOException {
        List<CaseOutcome> outcomes = new ArrayList<>(cases.size());
        Map<String, int[]> byRes = new LinkedHashMap<>();
        Map<String, int[]> byCat = new LinkedHashMap<>();
        List<Double> errors = new ArrayList<>();
        double sumDx = 0.0;
        double sumDy = 0.0;
        int parsedCount = 0;
        int hitCount = 0;

        for (GroundingCase tc : cases) {
            BufferedImage src = ImageIO.read(tc.imagePath().toFile());
            if (src == null) {
                outcomes.add(new CaseOutcome(tc.id(), tc.app(), tc.category(), tc.resolutionKey(),
                        tc.imageWidth(), tc.imageHeight(), 0, 0, tc.bbox(),
                        false, -1, -1, false, Double.NaN, 0, 0, 0, "Could not read image: " + tc.imagePath()));
                continue;
            }
            ScreenshotCodec.EncodedScreenshot encoded = ScreenshotCodec.encode(src, config.codecProfile(), 0);
            long start = System.currentTimeMillis();
            try {
                PredictedPoint pt = predictor.predict(tc, encoded);
                long latency = System.currentTimeMillis() - start;
                if (pt == null) {
                    outcomes.add(new CaseOutcome(tc.id(), tc.app(), tc.category(), tc.resolutionKey(),
                            tc.imageWidth(), tc.imageHeight(), encoded.sentWidth(), encoded.sentHeight(), tc.bbox(),
                            false, -1, -1, false, Double.NaN, 0, 0, latency, "Unparseable coordinates"));
                    byRes.computeIfAbsent(tc.resolutionKey(), k -> new int[2])[1]++;
                    byCat.computeIfAbsent(tc.category(), k -> new int[2])[1]++;
                    continue;
                }
                parsedCount++;
                boolean hit = tc.bbox().contains(pt.screenX(), pt.screenY());
                if (hit) hitCount++;
                int dx = pt.screenX() - tc.bbox().centerX();
                int dy = pt.screenY() - tc.bbox().centerY();
                double dist = Math.hypot(dx, dy);
                errors.add(dist);
                sumDx += dx;
                sumDy += dy;

                int[] rStat = byRes.computeIfAbsent(tc.resolutionKey(), k -> new int[2]);
                if (hit) rStat[0]++;
                rStat[1]++;
                int[] cStat = byCat.computeIfAbsent(tc.category(), k -> new int[2]);
                if (hit) cStat[0]++;
                cStat[1]++;

                outcomes.add(new CaseOutcome(tc.id(), tc.app(), tc.category(), tc.resolutionKey(),
                        tc.imageWidth(), tc.imageHeight(), encoded.sentWidth(), encoded.sentHeight(), tc.bbox(),
                        true, pt.screenX(), pt.screenY(), hit, dist, dx, dy, latency, null));
            } catch (Exception e) {
                long latency = System.currentTimeMillis() - start;
                outcomes.add(new CaseOutcome(tc.id(), tc.app(), tc.category(), tc.resolutionKey(),
                        tc.imageWidth(), tc.imageHeight(), encoded.sentWidth(), encoded.sentHeight(), tc.bbox(),
                        false, -1, -1, false, Double.NaN, 0, 0, latency, e.getMessage()));
                byRes.computeIfAbsent(tc.resolutionKey(), k -> new int[2])[1]++;
                byCat.computeIfAbsent(tc.category(), k -> new int[2])[1]++;
            }
        }

        int total = cases.size();
        double parseRate = total == 0 ? 0.0 : (double) parsedCount / total;
        double hitRate = total == 0 ? 0.0 : (double) hitCount / total;
        double meanErr = errors.isEmpty() ? 0.0 : errors.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        double p95Err = 0.0;
        if (!errors.isEmpty()) {
            Collections.sort(errors);
            int p95Idx = Math.min(errors.size() - 1, (int) Math.ceil(errors.size() * 0.95) - 1);
            p95Err = errors.get(Math.max(0, p95Idx));
        }
        double meanDx = parsedCount == 0 ? 0.0 : sumDx / parsedCount;
        double meanDy = parsedCount == 0 ? 0.0 : sumDy / parsedCount;

        Map<String, Double> hitByRes = new LinkedHashMap<>();
        byRes.forEach((k, v) -> hitByRes.put(k, v[1] == 0 ? 0.0 : (double) v[0] / v[1]));
        Map<String, Double> hitByCat = new LinkedHashMap<>();
        byCat.forEach((k, v) -> hitByCat.put(k, v[1] == 0 ? 0.0 : (double) v[0] / v[1]));

        return new ArmSummary(arm, config.coordMode().name(),
                total, parsedCount, hitCount, parseRate, hitRate,
                meanErr, p95Err, meanDx, meanDy, hitByRes, hitByCat, List.copyOf(outcomes));
    }

    /** Oracle predictor verifying zero-drift round-trip resize/rescale through {@link ScreenshotCodec}. */
    public static GroundingPredictor oraclePredictor(CoordMode mode) {
        return (tc, encoded) -> {
            double modelX;
            double modelY;
            if (mode == CoordMode.NORMALIZED_1000) {
                modelX = (tc.bbox().centerX() * 1000.0) / tc.imageWidth();
                modelY = (tc.bbox().centerY() * 1000.0) / tc.imageHeight();
            } else {
                ScreenshotCodec.Point scaled = ScreenshotCodec.scaleToModel(
                        tc.bbox().centerX(), tc.bbox().centerY(),
                        tc.imageWidth(), tc.imageHeight(),
                        encoded.sentWidth(), encoded.sentHeight());
                modelX = scaled.x();
                modelY = scaled.y();
            }
            ScreenshotCodec.Point screen = toScreenPoint(
                    modelX, modelY, encoded.sentWidth(), encoded.sentHeight(),
                    tc.imageWidth(), tc.imageHeight(), mode);
            return new PredictedPoint(modelX, modelY, screen.x(), screen.y(),
                    String.format(Locale.ROOT, "{\"x\": %.1f, \"y\": %.1f}", modelX, modelY));
        };
    }

    /**
     * Native in-process Kompile {@link DirectLlmClient} predictor supporting every provider,
     * OAuth/API credential, and {@code kompile-local} VLM configured in Kompile.
     */
    private static GroundingPredictor buildPredictor(String arm, Config config) {
        if ("oracle".equalsIgnoreCase(arm)) {
            return oraclePredictor(config.coordMode());
        }
        return (tc, encoded) -> {
            ChatConfig cfg = buildChatConfig(config);
            DirectLlmClient client = new DirectLlmClient(cfg, JsonUtils.standardMapper());
            String systemPrompt = "You are a precise GUI element grounding model. Return ONLY valid JSON with keys x and y.";
            String prompt = config.coordMode() == CoordMode.NORMALIZED_1000
                    ? "Locate the UI element described below in this screenshot. Respond ONLY with JSON {\"x\": <0-1000>, \"y\": <0-1000>} using normalized [0, 1000] coordinates.\nTarget: " + tc.instruction()
                    : String.format(Locale.ROOT,
                    "Locate the UI element described below in this %dx%d screenshot. Respond ONLY with JSON {\"x\": <int>, \"y\": <int>} in image pixel coordinates.\nTarget: %s",
                    encoded.sentWidth(), encoded.sentHeight(), tc.instruction());

            AttachmentInput img = new AttachmentInput(
                    tc.imagePath().toString(), encoded.mimeType(), true, encoded.base64Data(), null);
            String modelOverride = (config.model() != null && !config.model().isBlank()) ? config.model().trim() : null;
            DirectLlmClient.StreamResult res = client.streamChat(
                    prompt, systemPrompt, null, null, modelOverride, List.of(img));
            if (res == null) {
                throw new IOException("Null response from DirectLlmClient");
            }
            if (res.failed) {
                throw new IOException(res.failureMessage != null ? res.failureMessage : "DirectLlmClient failure");
            }
            String responseText = res.text == null ? "" : res.text;
            Optional<double[]> coords = parseCoordinates(responseText);
            if (coords.isEmpty()) return null;
            double[] xy = coords.get();
            ScreenshotCodec.Point screen = toScreenPoint(
                    xy[0], xy[1], encoded.sentWidth(), encoded.sentHeight(),
                    tc.imageWidth(), tc.imageHeight(), config.coordMode());
            return new PredictedPoint(xy[0], xy[1], screen.x(), screen.y(), responseText);
        };
    }

    private static ChatConfig buildChatConfig(Config config) {
        ChatConfig cfg = ChatConfig.loadOrFromEnv();
        if (cfg == null) cfg = new ChatConfig();
        if (config.provider() != null && !config.provider().isBlank()) {
            cfg.setProvider("local".equalsIgnoreCase(config.provider().trim())
                    ? "kompile-local" : config.provider().trim());
        }
        if (config.model() != null && !config.model().isBlank()) {
            cfg.setModel(config.model().trim());
        }
        if (config.auth() != null && !config.auth().isBlank()) {
            cfg.setAuthenticationMethod(config.auth().trim());
        }
        if (config.credential() != null && !config.credential().isBlank()) {
            cfg.setCredentialName(config.credential().trim());
        }
        if (config.effort() != null && !config.effort().isBlank()) {
            cfg.setThinking(config.effort().trim());
        }
        if (config.apiBase() != null && !config.apiBase().isBlank()) {
            cfg.setBaseUrl(config.apiBase().trim());
        }
        return cfg;
    }

    private static void writeCompareReports(Config config, List<ArmSummary> arms,
                                            Path compareJsonPath, Path compareMdPath) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("track", config.suite());
        root.put("family", "computer-use");
        root.put("jobName", config.jobName());
        root.put("timestamp", Instant.now().toString());
        root.put("baseline", arms.isEmpty() ? "oracle" : arms.get(0).arm());
        root.put("coordMode", config.coordMode().name());
        ArrayNode armsArr = root.putArray("arms");
        for (ArmSummary a : arms) {
            armsArr.add(MAPPER.valueToTree(a));
        }
        Files.writeString(compareJsonPath, MAPPER.writeValueAsString(root), StandardCharsets.UTF_8);

        StringBuilder md = new StringBuilder();
        md.append("# GUI Grounding Evaluation — ").append(config.suite()).append("\n\n");
        md.append("| Arm | Coord Mode | Hit Rate | Parse Rate | Mean Err (px) | P95 Err (px) | Drift (dx, dy) |\n");
        md.append("|---|---|---|---|---|---|---|\n");
        for (ArmSummary a : arms) {
            md.append(String.format(Locale.ROOT,
                    "| `%s` | `%s` | %.1f%% (%d/%d) | %.1f%% | %.2f | %.2f | (%+.2f, %+.2f) |\n",
                    a.arm(), a.coordMode(), a.hitRate() * 100.0, a.hitCount(), a.totalCases(),
                    a.parseRate() * 100.0, a.meanPixelError(), a.p95PixelError(),
                    a.meanDriftDx(), a.meanDriftDy()));
        }
        md.append("\n");
        for (ArmSummary a : arms) {
            if (!a.hitRateByResolution().isEmpty()) {
                md.append("## ").append(a.arm()).append(" — By Resolution\n\n| Resolution | Hit Rate |\n|---|---|\n");
                for (var e : a.hitRateByResolution().entrySet()) {
                    md.append(String.format(Locale.ROOT, "| %s | %.1f%% |\n", e.getKey(), e.getValue() * 100.0));
                }
                md.append("\n");
            }
        }
        Files.writeString(compareMdPath, md.toString(), StandardCharsets.UTF_8);
    }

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

            g.setColor(new Color(242, 245, 249));
            g.fillRect(0, 0, w, h);

            int topH = (int) Math.round(52 * s);
            int sideW = (int) Math.round(210 * s);

            g.setColor(new Color(30, 41, 59));
            g.fillRect(0, 0, w, topH);

            Font titleFont = new Font(Font.SANS_SERIF, Font.BOLD, Math.max(13, (int) Math.round(15 * s)));
            Font uiFont = new Font(Font.SANS_SERIF, Font.PLAIN, Math.max(12, (int) Math.round(13 * s)));
            Font boldFont = new Font(Font.SANS_SERIF, Font.BOLD, Math.max(12, (int) Math.round(13 * s)));

            g.setFont(titleFont);
            g.setColor(Color.WHITE);
            g.drawString("Kompile Workspace", (int) Math.round(18 * s), (int) Math.round(32 * s));

            int btnY = (int) Math.round(10 * s);
            int btnH = (int) Math.round(32 * s);
            int runX = (int) Math.round(240 * s);
            int runW = (int) Math.round(112 * s);
            drawButton(g, runX, btnY, runW, btnH, "Run Build", new Color(37, 99, 235), Color.WHITE, boldFont);
            widgets.add(new TargetWidget("toolbar-run-build", "workspace", "button",
                    "Click the blue 'Run Build' button in the top toolbar",
                    new BBox(runX, btnY, runX + runW, btnY + btnH)));

            int expX = runX + runW + (int) Math.round(14 * s);
            int expW = (int) Math.round(118 * s);
            drawButton(g, expX, btnY, expW, btnH, "Export CSV", new Color(71, 85, 105), Color.WHITE, uiFont);
            widgets.add(new TargetWidget("toolbar-export-csv", "workspace", "button",
                    "Click the 'Export CSV' button in the top toolbar",
                    new BBox(expX, btnY, expX + expW, btnY + btnH)));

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
                    widgets.add(new TargetWidget("sidebar-evaluations", "workspace", "nav",
                            "Click the 'Evaluations' item in the left sidebar",
                            new BBox(x, y, x + nw, y + navH)));
                }
            }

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
            widgets.add(new TargetWidget("search-input", "workspace", "input",
                    "Click inside the 'Search benchmark runs...' text input box",
                    new BBox(contentX, searchY, contentX + searchW, searchY + searchH)));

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
                        widgets.add(new TargetWidget("table-cell-fara-score", "table", "cell",
                                "Click the table cell showing '63.4%' in the Fara1.5-9B row",
                                new BBox(cx, cy, cx + colW, cy + rowH)));
                    }
                }
            }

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
