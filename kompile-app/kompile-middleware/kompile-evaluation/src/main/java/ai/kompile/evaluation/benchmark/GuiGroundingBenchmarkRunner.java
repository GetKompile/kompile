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
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tier 1 Pure-Java GUI Grounding & Coordinate-Calibration Benchmark Runner.
 *
 * <p>Evaluates whether a vision model + Kompile's resize/rescale pipeline can accurately
 * localize UI targets across multiple screen resolutions (synthetic calibration fixtures,
 * ScreenSpot-Pro, or OSWorld-G JSONL) without Docker or VMs.</p>
 *
 * <p>Supports {@code --arm oracle} (deterministic zero-cost round-trip calibration check),
 * {@code --plan-only} (zero-spend token/USD estimate), {@code --max-cost-usd}, pixel-space
 * and normalized {@code [0..1000]} coordinate modes, and live vision evaluation against
 * Anthropic, OpenAI, OpenRouter, vLLM, Ollama, or Kompile local serving.</p>
 */
public final class GuiGroundingBenchmarkRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final int VISION_TOKENS_PER_IMAGE_ESTIMATE = 1_600;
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
            if ("normalized-1000".equals(norm) || "normalized".equals(norm) || "1000".equals(norm) || "qwen".equals(norm)) {
                return NORMALIZED_1000;
            }
            return PIXEL;
        }
    }

    public record Config(
            String suite,
            Path datasetPath,
            Path fixtureDir,
            Path runsDir,
            String jobName,
            int limit,
            String arm,
            CoordMode coordMode,
            int maxEdgePx,
            int maxTiles,
            int pxPerTile,
            String provider,
            String model,
            String apiBase,
            String credentialName,
            boolean planOnly,
            double maxCostUsd,
            double inputPricePer1M,
            double outputPricePer1M
    ) {
        public static Config defaults(String suite) {
            return new Config(
                    suite,
                    null,
                    Path.of("evals/gui-grounding/fixtures"),
                    Path.of("evals/gui-grounding/runs"),
                    suite + "-run",
                    28,
                    "oracle",
                    CoordMode.PIXEL,
                    1_568,
                    1_568,
                    28,
                    "openai",
                    "gpt-4o-mini",
                    "",
                    "default",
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
        PredictedPoint predict(GuiGroundingFixtureGenerator.GroundingCase testCase,
                               String base64Png,
                               int sentWidth,
                               int sentHeight) throws IOException;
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
            GuiGroundingFixtureGenerator.BBox expectedBBox,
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

    public record Summary(
            String suite,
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

    private GuiGroundingBenchmarkRunner() {
    }

    /** Integer resize preserving aspect ratio under both long-edge and patch-tile caps. */
    public static int[] targetImageSize(int width, int height, int maxEdgePx, int maxTiles, int pxPerTile) {
        if (width <= maxEdgePx && height <= maxEdgePx
                && tileCount(width, height, pxPerTile) <= maxTiles) {
            return new int[]{width, height};
        }
        if (height > width) {
            int[] transposed = targetImageSize(height, width, maxEdgePx, maxTiles, pxPerTile);
            return new int[]{transposed[1], transposed[0]};
        }
        double aspect = (double) width / (double) height;
        int lo = 1;
        int hi = width;
        while (lo + 1 < hi) {
            int midW = (lo + hi) >>> 1;
            int midH = Math.max(1, (int) Math.round(midW / aspect));
            if (midW <= maxEdgePx && tileCount(midW, midH, pxPerTile) <= maxTiles) {
                lo = midW;
            } else {
                hi = midW;
            }
        }
        return new int[]{lo, Math.max(1, (int) Math.round(lo / aspect))};
    }

    private static int tileCount(int w, int h, int pxPerTile) {
        int tx = (w - 1) / pxPerTile + 1;
        int ty = (h - 1) / pxPerTile + 1;
        return tx * ty;
    }

    /** Rescale raw model output coordinates back to native screen pixel space. */
    public static int[] toScreenPixels(double rawX, double rawY,
                                       int sentW, int sentH,
                                       int origW, int origH,
                                       CoordMode mode) {
        int sx;
        int sy;
        if (mode == CoordMode.NORMALIZED_1000) {
            sx = clamp((int) Math.round(rawX * origW / 1000.0), 0, origW - 1);
            sy = clamp((int) Math.round(rawY * origH / 1000.0), 0, origH - 1);
        } else {
            sx = clamp((int) Math.round(rawX * origW / sentW), 0, origW - 1);
            sy = clamp((int) Math.round(rawY * origH / sentH), 0, origH - 1);
        }
        return new int[]{sx, sy};
    }

    /** Parse an (x, y) coordinate pair from JSON, click(x, y), or [x, y] model output. */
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
                    // try next pattern
                }
            }
        }
        return Optional.empty();
    }

    public static Summary run(Config config) throws IOException {
        List<GuiGroundingFixtureGenerator.GroundingCase> cases = config.datasetPath() != null
                ? GuiGroundingFixtureGenerator.loadJsonlDataset(config.datasetPath(), config.limit())
                : GuiGroundingFixtureGenerator.generateSyntheticCalibration(config.fixtureDir(), config.limit());

        long estInputTokens = (long) cases.size() * (VISION_TOKENS_PER_IMAGE_ESTIMATE + PROMPT_TEXT_TOKENS_ESTIMATE);
        long estOutputTokens = (long) cases.size() * OUTPUT_TOKENS_ESTIMATE;
        double estCostUsd = (estInputTokens / 1_000_000.0) * config.inputPricePer1M()
                + (estOutputTokens / 1_000_000.0) * config.outputPricePer1M();

        if (config.planOnly()) {
            System.out.printf(Locale.ROOT,
                    "GUI Grounding Plan (%s, arm=%s, coordMode=%s):%n"
                            + "  cases: %d%n"
                            + "  estimated input tokens: %,d (vision + prompt)%n"
                            + "  estimated output tokens: %,d%n"
                            + "  estimated USD ceiling: $%.4f%n",
                    config.suite(), config.arm(), config.coordMode(),
                    cases.size(), estInputTokens, estOutputTokens, estCostUsd);
            return new Summary(config.suite(), config.arm(), config.coordMode().name(),
                    cases.size(), 0, 0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
                    Map.of(), Map.of(), List.of());
        }

        if (config.maxCostUsd() > 0.0 && !"oracle".equalsIgnoreCase(config.arm()) && estCostUsd > config.maxCostUsd()) {
            throw new IOException(String.format(Locale.ROOT,
                    "Estimated cost $%.4f exceeds --max-cost-usd $%.4f (aborting before API calls)",
                    estCostUsd, config.maxCostUsd()));
        }

        GroundingPredictor predictor = buildPredictor(config);
        Summary summary = evaluateCases(config, cases, predictor);
        writeReports(config, summary);
        return summary;
    }

    public static Summary evaluateCases(Config config,
                                        List<GuiGroundingFixtureGenerator.GroundingCase> cases,
                                        GroundingPredictor predictor) throws IOException {
        List<CaseOutcome> outcomes = new ArrayList<>(cases.size());
        Map<String, int[]> byRes = new LinkedHashMap<>();
        Map<String, int[]> byCat = new LinkedHashMap<>();
        List<Double> errors = new ArrayList<>();
        double sumDx = 0.0;
        double sumDy = 0.0;
        int parsedCount = 0;
        int hitCount = 0;

        for (GuiGroundingFixtureGenerator.GroundingCase tc : cases) {
            BufferedImage src = ImageIO.read(tc.imagePath().toFile());
            if (src == null) {
                outcomes.add(new CaseOutcome(tc.id(), tc.app(), tc.category(), tc.resolutionKey(),
                        tc.imageWidth(), tc.imageHeight(), 0, 0, tc.bbox(),
                        false, -1, -1, false, Double.NaN, 0, 0, 0, "Could not read image: " + tc.imagePath()));
                continue;
            }
            int[] sentDims = targetImageSize(src.getWidth(), src.getHeight(),
                    config.maxEdgePx(), config.maxTiles(), config.pxPerTile());
            String base64 = resizeAndEncodePng(src, sentDims[0], sentDims[1]);

            long start = System.currentTimeMillis();
            try {
                PredictedPoint pt = predictor.predict(tc, base64, sentDims[0], sentDims[1]);
                long latency = System.currentTimeMillis() - start;
                if (pt == null) {
                    outcomes.add(new CaseOutcome(tc.id(), tc.app(), tc.category(), tc.resolutionKey(),
                            tc.imageWidth(), tc.imageHeight(), sentDims[0], sentDims[1], tc.bbox(),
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
                        tc.imageWidth(), tc.imageHeight(), sentDims[0], sentDims[1], tc.bbox(),
                        true, pt.screenX(), pt.screenY(), hit, dist, dx, dy, latency, null));
            } catch (Exception e) {
                long latency = System.currentTimeMillis() - start;
                outcomes.add(new CaseOutcome(tc.id(), tc.app(), tc.category(), tc.resolutionKey(),
                        tc.imageWidth(), tc.imageHeight(), sentDims[0], sentDims[1], tc.bbox(),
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

        return new Summary(config.suite(), config.arm(), config.coordMode().name(),
                total, parsedCount, hitCount, parseRate, hitRate,
                meanErr, p95Err, meanDx, meanDy, hitByRes, hitByCat, List.copyOf(outcomes));
    }

    /** Oracle predictor: projects ground-truth center into model space, then rescales back to verify 0-drift pipeline. */
    public static GroundingPredictor oraclePredictor(CoordMode mode) {
        return (tc, base64Png, sentW, sentH) -> {
            double modelX;
            double modelY;
            if (mode == CoordMode.NORMALIZED_1000) {
                modelX = (tc.bbox().centerX() * 1000.0) / tc.imageWidth();
                modelY = (tc.bbox().centerY() * 1000.0) / tc.imageHeight();
            } else {
                modelX = Math.round((double) tc.bbox().centerX() * sentW / tc.imageWidth());
                modelY = Math.round((double) tc.bbox().centerY() * sentH / tc.imageHeight());
            }
            int[] screen = toScreenPixels(modelX, modelY, sentW, sentH, tc.imageWidth(), tc.imageHeight(), mode);
            return new PredictedPoint(modelX, modelY, screen[0], screen[1],
                    String.format(Locale.ROOT, "{\"x\": %.1f, \"y\": %.1f}", modelX, modelY));
        };
    }

    private static GroundingPredictor buildPredictor(Config config) throws IOException {
        if ("oracle".equalsIgnoreCase(config.arm())) {
            return oraclePredictor(config.coordMode());
        }
        String provider = config.provider() == null ? "openai" : config.provider().trim().toLowerCase(Locale.ROOT);
        String apiKey = resolveApiKey(provider, config.credentialName());
        String baseUrl = resolveBaseUrl(provider, config.apiBase());
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();

        return (tc, base64Png, sentW, sentH) -> {
            String prompt = config.coordMode() == CoordMode.NORMALIZED_1000
                    ? "Locate the UI element described below in this screenshot. Respond ONLY with JSON {\"x\": <0-1000>, \"y\": <0-1000>} using normalized [0, 1000] coordinates.\nTarget: " + tc.instruction()
                    : String.format(Locale.ROOT,
                    "Locate the UI element described below in this %dx%d screenshot. Respond ONLY with JSON {\"x\": <int>, \"y\": <int>} in image pixel coordinates.\nTarget: %s",
                    sentW, sentH, tc.instruction());

            String responseText = "anthropic".equals(provider)
                    ? callAnthropicVision(http, baseUrl, apiKey, config.model(), prompt, base64Png)
                    : callOpenAiCompatVision(http, baseUrl, apiKey, config.model(), prompt, base64Png);

            Optional<double[]> coords = parseCoordinates(responseText);
            if (coords.isEmpty()) return null;
            double[] xy = coords.get();
            int[] screen = toScreenPixels(xy[0], xy[1], sentW, sentH, tc.imageWidth(), tc.imageHeight(), config.coordMode());
            return new PredictedPoint(xy[0], xy[1], screen[0], screen[1], responseText);
        };
    }

    private static String callAnthropicVision(HttpClient http, String baseUrl, String apiKey,
                                              String model, String prompt, String base64Png) throws IOException {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", model);
        body.put("max_tokens", 128);
        body.put("temperature", 0);
        ArrayNode messages = body.putArray("messages");
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        ArrayNode content = user.putArray("content");
        ObjectNode img = content.addObject();
        img.put("type", "image");
        ObjectNode src = img.putObject("source");
        src.put("type", "base64");
        src.put("media_type", "image/png");
        src.put("data", base64Png);
        content.addObject().put("type", "text").put("text", prompt);

        HttpRequest req = HttpRequest.newBuilder(URI.create(stripTrailingSlash(baseUrl) + "/v1/messages"))
                .timeout(Duration.ofSeconds(90))
                .header("content-type", "application/json")
                .header("anthropic-version", "2023-06-01")
                .header("x-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                .build();
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("Anthropic HTTP " + resp.statusCode() + ": " + resp.body());
            }
            JsonNode root = MAPPER.readTree(resp.body());
            StringBuilder out = new StringBuilder();
            for (JsonNode block : root.path("content")) {
                if ("text".equals(block.path("type").asText())) {
                    out.append(block.path("text").asText());
                }
            }
            return out.toString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for Anthropic vision response", e);
        }
    }

    private static String callOpenAiCompatVision(HttpClient http, String baseUrl, String apiKey,
                                                 String model, String prompt, String base64Png) throws IOException {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", model);
        body.put("max_tokens", 128);
        body.put("temperature", 0);
        ArrayNode messages = body.putArray("messages");
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        ArrayNode content = user.putArray("content");
        ObjectNode img = content.addObject();
        img.put("type", "image_url");
        img.putObject("image_url").put("url", "data:image/png;base64," + base64Png);
        content.addObject().put("type", "text").put("text", prompt);

        String endpoint = stripTrailingSlash(baseUrl);
        if (!endpoint.endsWith("/chat/completions")) {
            endpoint = endpoint.endsWith("/v1") ? endpoint + "/chat/completions" : endpoint + "/v1/chat/completions";
        }
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofSeconds(90))
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
        if (apiKey != null && !apiKey.isBlank()) {
            rb.header("authorization", "Bearer " + apiKey);
        }
        try {
            HttpResponse<String> resp = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("Vision endpoint HTTP " + resp.statusCode() + ": " + resp.body());
            }
            JsonNode root = MAPPER.readTree(resp.body());
            return root.path("choices").path(0).path("message").path("content").asText("");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for vision response", e);
        }
    }

    private static String resolveApiKey(String provider, String credentialName) throws IOException {
        String envName = switch (provider) {
            case "anthropic" -> "ANTHROPIC_API_KEY";
            case "openrouter" -> "OPENROUTER_API_KEY";
            case "gemini" -> "GEMINI_API_KEY";
            case "ollama", "vllm", "kompile-local" -> "OPENAI_API_KEY";
            default -> "OPENAI_API_KEY";
        };
        return KompileCredentialResolver.resolve(provider, envName, credentialName, true)
                .map(KompileCredentialResolver.ResolvedSecret::secret)
                .orElse("");
    }

    private static String resolveBaseUrl(String provider, String explicit) {
        if (explicit != null && !explicit.isBlank()) return explicit.trim();
        return switch (provider) {
            case "anthropic" -> "https://api.anthropic.com";
            case "openrouter" -> "https://openrouter.ai/api/v1";
            case "ollama" -> "http://localhost:11434/v1";
            case "vllm" -> "http://localhost:8000/v1";
            default -> "https://api.openai.com/v1";
        };
    }

    private static String resizeAndEncodePng(BufferedImage source, int targetW, int targetH) throws IOException {
        BufferedImage prepared = source;
        if (source.getWidth() != targetW || source.getHeight() != targetH) {
            prepared = new BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = prepared.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.drawImage(source, 0, 0, targetW, targetH, null);
            } finally {
                g.dispose();
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(prepared, "png", baos);
        return Base64.getEncoder().encodeToString(baos.toByteArray());
    }

    private static void writeReports(Config config, Summary summary) throws IOException {
        Files.createDirectories(config.runsDir());
        Path jsonOut = config.runsDir().resolve(config.jobName() + ".json");
        Path mdOut = config.runsDir().resolve(config.jobName() + ".md");
        MAPPER.writeValue(jsonOut.toFile(), summary);

        StringBuilder md = new StringBuilder();
        md.append("# GUI Grounding Evaluation — ").append(summary.suite()).append("\n\n");
        md.append("- **Arm:** `").append(summary.arm()).append("`\n");
        md.append("- **Coordinate Mode:** `").append(summary.coordMode()).append("`\n");
        md.append(String.format(Locale.ROOT, "- **Hit Rate:** %.1f%% (%d / %d)\n",
                summary.hitRate() * 100.0, summary.hitCount(), summary.totalCases()));
        md.append(String.format(Locale.ROOT, "- **Parse Rate:** %.1f%% (%d / %d)\n",
                summary.parseRate() * 100.0, summary.parsedCount(), summary.totalCases()));
        md.append(String.format(Locale.ROOT, "- **Pixel Error:** mean=%.2f px, p95=%.2f px\n",
                summary.meanPixelError(), summary.p95PixelError()));
        md.append(String.format(Locale.ROOT, "- **Signed Drift Bias:** dx=%+.2f px, dy=%+.2f px\n\n",
                summary.meanDriftDx(), summary.meanDriftDy()));

        if (!summary.hitRateByResolution().isEmpty()) {
            md.append("## Hit Rate by Resolution\n\n| Resolution | Hit Rate |\n|---|---|\n");
            for (var entry : summary.hitRateByResolution().entrySet()) {
                md.append(String.format(Locale.ROOT, "| %s | %.1f%% |\n", entry.getKey(), entry.getValue() * 100.0));
            }
            md.append("\n");
        }
        if (!summary.hitRateByCategory().isEmpty()) {
            md.append("## Hit Rate by Widget Category\n\n| Category | Hit Rate |\n|---|---|\n");
            for (var entry : summary.hitRateByCategory().entrySet()) {
                md.append(String.format(Locale.ROOT, "| %s | %.1f%% |\n", entry.getKey(), entry.getValue() * 100.0));
            }
        }
        Files.writeString(mdOut, md.toString(), StandardCharsets.UTF_8);
        System.out.printf(Locale.ROOT,
                "GUI Grounding [%s / %s]: hit=%.1f%% (%d/%d) parse=%.1f%% meanErr=%.2fpx drift=(%+.2f,%+.2f) -> %s%n",
                summary.suite(), summary.arm(), summary.hitRate() * 100.0, summary.hitCount(), summary.totalCases(),
                summary.parseRate() * 100.0, summary.meanPixelError(), summary.meanDriftDx(), summary.meanDriftDy(), mdOut);
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
