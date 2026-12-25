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

import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Native desktop computer-use tool for Kompile Chat and MCP.
 *
 * <p>Provides {@code screenshot}, {@code zoom} (native-resolution crop for tiny UI elements),
 * {@code click}, {@code double_click}, {@code right_click}, {@code move}, {@code drag},
 * {@code type}, {@code key}, {@code scroll}, {@code wait}, and {@code batch}.
 * Automatically pre-resizes screenshots via {@link ScreenshotCodec} and maps model
 * coordinates (pixel or {@code normalized-1000}) back to native screen space.
 * Gated by {@code PermissionService} {@code "computer" = ASK} by default and always
 * releases held keys/buttons on abort or failure.</p>
 */
public class ComputerTool implements CliTool {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private record ScreenState(byte[] rawPng, int origW, int origH, int sentW, int sentH) {}

    private final ComputerBackend backend;
    private final AtomicReference<ScreenState> lastScreen = new AtomicReference<>();

    public ComputerTool() {
        this(ComputerBackend.createDefault());
    }

    public ComputerTool(ComputerBackend backend) {
        this.backend = backend != null ? backend : ComputerBackend.createDefault();
    }

    @Override
    public String id() { return "computer"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.DESTRUCTIVE; }

    @Override
    public String description() {
        return "Native desktop computer-use tool (sandboxed Docker X11 when KOMPILE_COMPUTER_SANDBOX_CONTAINER is set, "
                + "else host desktop with explicit permission approval). Actions: "
                + "'status', 'screenshot' (returns inline rescaled image), "
                + "'zoom' (native-resolution crop of region x,y,width,height for tiny text/icons), "
                + "'click', 'double_click', 'right_click', 'move', 'drag' (x,y -> end_x,end_y), "
                + "'type' (text), 'key' (e.g. Enter, Tab, Ctrl+c, Cmd+l), "
                + "'scroll' (x,y,delta_x,delta_y), 'wait' (ms), and 'batch' (ordered actions[] in one turn). "
                + "Coordinates are automatically rescaled from the last screenshot's space (or normalized-1000 when coord_mode='normalized-1000').";
    }

    @Override
    public String compactHint() {
        return "Desktop computer use: screenshot/zoom return inline images; click/double_click/right_click/drag/type/key/scroll/batch auto-rescale coordinates. Requires 'computer' permission.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        props.putObject("action").put("type", "string")
                .put("description", "Action: status, screenshot, zoom, click, double_click, right_click, move, drag, type, key, scroll, wait, batch");
        props.putObject("x").put("type", "number").put("description", "X coordinate");
        props.putObject("y").put("type", "number").put("description", "Y coordinate");
        props.putObject("end_x").put("type", "number").put("description", "Target X coordinate (for drag)");
        props.putObject("end_y").put("type", "number").put("description", "Target Y coordinate (for drag)");
        props.putObject("width").put("type", "number").put("description", "Crop width (for zoom)");
        props.putObject("height").put("type", "number").put("description", "Crop height (for zoom)");
        props.putObject("button").put("type", "string").put("description", "Mouse button: left (default), right, middle");
        props.putObject("click_count").put("type", "integer").put("description", "Click count (1 or 2)");
        props.putObject("coord_mode").put("type", "string")
                .put("description", "Coordinate space: pixel (default, auto-rescaled from last screenshot) or normalized-1000");
        props.putObject("text").put("type", "string").put("description", "Text to type (for type)");
        props.putObject("key").put("type", "string").put("description", "Key or shortcut (e.g. Enter, Ctrl+c, Cmd+l)");
        props.putObject("delta_x").put("type", "number").put("description", "Horizontal scroll delta (default 0)");
        props.putObject("delta_y").put("type", "number").put("description", "Vertical scroll delta (default 300)");
        props.putObject("ms").put("type", "integer").put("description", "Wait duration in ms (capped at 10000)");
        ObjectNode actionsProp = props.putObject("actions");
        actionsProp.put("type", "array");
        actionsProp.put("description", "Ordered array of action objects to execute in one turn (for batch)");
        actionsProp.putObject("items").put("type", "object");

        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() { return "computer"; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params == null ? "" : params.path("action").asText("");
        if (context != null && !"status".equals(action)) {
            context.checkPermission(permissionKey(), "Desktop computer control (" + action + ")");
        }
        long startMs = System.currentTimeMillis();
        try {
            ToolResult result = executeAction(params, context);
            long latencyMs = System.currentTimeMillis() - startMs;
            ComputerReplayStore.recordToolInvocation(
                    context, ComputerUseEvent.Surface.DESKTOP, "local",
                    backend.status().backendName(), "agent", action, params, result, latencyMs);
            return result;
        } catch (RuntimeException e) {
            backend.releaseAllInputs();
            throw e;
        }
    }

    private ToolResult executeAction(JsonNode params, ToolContext context) {
        String action = params == null ? "" : params.path("action").asText("");
        String coordMode = params == null ? "pixel" : params.path("coord_mode").asText("pixel");
        try {
            switch (action) {
                case "status": {
                    ComputerBackend.BackendStatus st = backend.status();
                    return ToolResult.success("computer: " + (st.available() ? "ready" : "unavailable"),
                            "Backend: " + st.backendName()
                                    + "\nAvailable: " + st.available()
                                    + (st.screenWidth() > 0 ? "\nScreen: " + st.screenWidth() + "x" + st.screenHeight() : "")
                                    + "\nDetail: " + st.detail());
                }

                case "screenshot":
                    return captureAndEncodeScreenshot();

                case "zoom": {
                    if (!params.has("x") || !params.has("y") || !params.has("width") || !params.has("height")) {
                        return ToolResult.error("x, y, width, and height are required for zoom action");
                    }
                    return captureZoomCrop(
                            params.path("x").asDouble(),
                            params.path("y").asDouble(),
                            params.path("width").asDouble(),
                            params.path("height").asDouble(),
                            coordMode);
                }

                case "click":
                case "double_click":
                case "right_click": {
                    if (!params.has("x") || !params.has("y")) {
                        return ToolResult.error("x and y are required for " + action);
                    }
                    int[] xy = mapPoint(params.path("x").asDouble(), params.path("y").asDouble(), coordMode);
                    ComputerBackend.MouseButton btn = "right_click".equals(action)
                            ? ComputerBackend.MouseButton.RIGHT
                            : ComputerBackend.MouseButton.parse(params.path("button").asText("left"));
                    int count = "double_click".equals(action)
                            ? 2
                            : Math.max(1, Math.min(3, params.path("click_count").asInt(1)));
                    backend.click(xy[0], xy[1], btn, count);
                    return ToolResult.success("computer: " + action,
                            "Clicked " + btn.name().toLowerCase() + " (x" + count + ") at (" + xy[0] + ", " + xy[1] + ")");
                }

                case "move": {
                    if (!params.has("x") || !params.has("y")) {
                        return ToolResult.error("x and y are required for move");
                    }
                    int[] xy = mapPoint(params.path("x").asDouble(), params.path("y").asDouble(), coordMode);
                    backend.moveMouse(xy[0], xy[1]);
                    return ToolResult.success("computer: move", "Moved pointer to (" + xy[0] + ", " + xy[1] + ")");
                }

                case "drag": {
                    if (!params.has("x") || !params.has("y") || !params.has("end_x") || !params.has("end_y")) {
                        return ToolResult.error("x, y, end_x, and end_y are required for drag");
                    }
                    int[] start = mapPoint(params.path("x").asDouble(), params.path("y").asDouble(), coordMode);
                    int[] end = mapPoint(params.path("end_x").asDouble(), params.path("end_y").asDouble(), coordMode);
                    backend.drag(start[0], start[1], end[0], end[1]);
                    return ToolResult.success("computer: drag",
                            "Dragged from (" + start[0] + ", " + start[1] + ") to (" + end[0] + ", " + end[1] + ")");
                }

                case "type": {
                    String text = params.path("text").asText("");
                    if (text.isEmpty()) return ToolResult.error("text is required for type");
                    backend.typeText(text);
                    return ToolResult.success("computer: type", "Typed " + text.length() + " characters");
                }

                case "key": {
                    String key = params.path("key").asText("");
                    if (key.isEmpty()) return ToolResult.error("key is required for key");
                    backend.pressKey(key);
                    return ToolResult.success("computer: key", "Pressed key: " + key);
                }

                case "scroll": {
                    int[] xy = mapPoint(params.path("x").asDouble(400), params.path("y").asDouble(400), coordMode);
                    int dx = (int) Math.round(params.path("delta_x").asDouble(0));
                    int dy = (int) Math.round(params.path("delta_y").asDouble(300));
                    backend.scroll(xy[0], xy[1], dx, dy);
                    return ToolResult.success("computer: scroll",
                            "Scrolled (" + dx + ", " + dy + ") at (" + xy[0] + ", " + xy[1] + ")");
                }

                case "wait": {
                    long ms = Math.max(0L, Math.min(10_000L, params.path("ms").asLong(500L)));
                    Thread.sleep(ms);
                    return ToolResult.success("computer: wait", "Waited " + ms + " ms");
                }

                case "batch": {
                    JsonNode actions = params.path("actions");
                    if (!actions.isArray() || actions.isEmpty()) {
                        return ToolResult.error("actions array is required for batch");
                    }
                    return executeBatch((ArrayNode) actions, context);
                }

                default:
                    return ToolResult.error("Unknown computer action: " + action
                            + ". Use: status, screenshot, zoom, click, double_click, right_click, move, drag, type, key, scroll, wait, batch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            backend.releaseAllInputs();
            return ToolResult.error("Computer action interrupted");
        } catch (Exception e) {
            backend.releaseAllInputs();
            return ToolResult.error("Computer action '" + action + "' failed: " + e.getMessage());
        }
    }

    private ToolResult captureAndEncodeScreenshot() throws IOException {
        byte[] raw = backend.captureScreenshot();
        ScreenshotCodec.EncodedScreenshot encoded =
                ScreenshotCodec.encode(raw, ScreenshotCodec.Profile.ANTHROPIC, 0);
        lastScreen.set(new ScreenState(raw, encoded.originalWidth(), encoded.originalHeight(),
                encoded.sentWidth(), encoded.sentHeight()));
        Path saved = SessionTmpPaths.createTempFile("kompile-desktop-", ".png");
        Files.write(saved, raw);
        String msg = String.format("Desktop screenshot saved to %s [%dx%d -> %dx%d %s]",
                saved, encoded.originalWidth(), encoded.originalHeight(),
                encoded.sentWidth(), encoded.sentHeight(), encoded.mimeType());
        return ToolResult.success("computer: screenshot", msg)
                .withImages(List.of(encoded.toImageContent(saved.toString())));
    }

    private ToolResult captureZoomCrop(double rawX, double rawY, double rawW, double rawH, String coordMode)
            throws IOException {
        ScreenState state = lastScreen.get();
        if (state == null) {
            captureAndEncodeScreenshot();
            state = lastScreen.get();
        }
        BufferedImage full = ImageIO.read(new ByteArrayInputStream(state.rawPng()));
        if (full == null) return ToolResult.error("Could not decode cached screenshot for zoom");

        int[] topLeft = mapPoint(rawX, rawY, coordMode);
        int cropW;
        int cropH;
        if ("normalized-1000".equalsIgnoreCase(coordMode) || "normalized".equalsIgnoreCase(coordMode)) {
            cropW = Math.max(16, (int) Math.round(rawW * state.origW() / 1000.0));
            cropH = Math.max(16, (int) Math.round(rawH * state.origH() / 1000.0));
        } else {
            cropW = Math.max(16, (int) Math.round(rawW * state.origW() / state.sentW()));
            cropH = Math.max(16, (int) Math.round(rawH * state.origH() / state.sentH()));
        }
        int cx = Math.max(0, Math.min(full.getWidth() - 1, topLeft[0]));
        int cy = Math.max(0, Math.min(full.getHeight() - 1, topLeft[1]));
        int cw = Math.min(cropW, full.getWidth() - cx);
        int ch = Math.min(cropH, full.getHeight() - cy);
        BufferedImage crop = full.getSubimage(cx, cy, Math.max(1, cw), Math.max(1, ch));
        ScreenshotCodec.EncodedScreenshot encoded =
                ScreenshotCodec.encode(crop, ScreenshotCodec.Profile.LOSSLESS_ANTHROPIC, 0);
        return ToolResult.success("computer: zoom",
                String.format("Zoomed region (%d,%d %dx%d) native resolution", cx, cy, cw, ch))
                .withImages(List.of(encoded.toImageContent("desktop-zoom")));
    }

    private ToolResult executeBatch(ArrayNode actions, ToolContext context) {
        StringBuilder log = new StringBuilder();
        List<ToolResult.ImageContent> finalImages = List.of();
        for (int i = 0; i < actions.size(); i++) {
            if (context != null && context.isAborted()) {
                backend.releaseAllInputs();
                return ToolResult.error("Computer batch aborted after " + i + " steps");
            }
            JsonNode step = actions.get(i);
            if (step == null || !step.isObject() || "batch".equals(step.path("action").asText())) {
                return ToolResult.error("Invalid step at index " + i + " in batch");
            }
            ToolResult res = executeAction(step, context);
            log.append(i + 1).append(". ").append(step.path("action").asText()).append(": ")
                    .append(res.getOutput()).append('\n');
            if (res.hasImages()) finalImages = res.getImages();
            if (res.isError()) {
                backend.releaseAllInputs();
                return ToolResult.error("Batch stopped at step " + (i + 1) + ":\n" + log);
            }
        }
        return ToolResult.success("computer: batch (" + actions.size() + " steps)", log.toString().stripTrailing())
                .withImages(finalImages);
    }

    private int[] mapPoint(double rawX, double rawY, String coordMode) {
        ScreenState s = lastScreen.get();
        if ("normalized-1000".equalsIgnoreCase(coordMode) || "normalized".equalsIgnoreCase(coordMode)) {
            int origW = s != null ? s.origW() : backend.status().screenWidth();
            int origH = s != null ? s.origH() : backend.status().screenHeight();
            if (origW > 0 && origH > 0) {
                ScreenshotCodec.Point p = ScreenshotCodec.fromNormalized1000(rawX, rawY, origW, origH);
                return new int[]{p.x(), p.y()};
            }
        }
        if (s == null) {
            return new int[]{(int) Math.round(rawX), (int) Math.round(rawY)};
        }
        ScreenshotCodec.Point p = ScreenshotCodec.rescaleToScreen(
                (int) Math.round(rawX), (int) Math.round(rawY),
                s.sentW(), s.sentH(), s.origW(), s.origH());
        return new int[]{p.x(), p.y()};
    }
}
