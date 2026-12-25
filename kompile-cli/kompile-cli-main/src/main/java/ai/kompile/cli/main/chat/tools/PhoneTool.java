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

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Native mobile phone-use tool for Android (Accessibility Portal / ADB) and tethered iOS Portal.
 *
 * <p>Provides {@code status}, {@code snapshot} (accessibility tree with {@code @eN} refs +
 * optional inline portrait screenshot), {@code screenshot}, {@code tap} (by {@code @eN} ref or
 * coordinates), {@code long_press}, {@code swipe}, {@code type}, {@code key}, {@code open_app},
 * {@code wait}, and {@code takeover} (human-in-the-loop pause for login/2FA/FLAG_SECURE screens).
 * Gated behind {@code PermissionService} {@code "phone" = ASK} by default.</p>
 */
public class PhoneTool implements CliTool {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private record ScreenDims(int origW, int origH, int sentW, int sentH) {}

    private final PhoneBackend backend;
    private final AtomicReference<ScreenDims> lastScreen = new AtomicReference<>();
    private final Map<String, PhoneBackend.UiElement> lastRefs = new ConcurrentHashMap<>();

    public PhoneTool() {
        this(PhoneBackend.createDefault());
    }

    public PhoneTool(PhoneBackend backend) {
        this.backend = backend != null ? backend : PhoneBackend.createDefault();
    }

    @Override
    public String id() { return "phone"; }

    @Override
    public String permissionKey() { return "phone"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.DESTRUCTIVE; }

    @Override
    public String description() {
        return "Native mobile phone-use tool (Android ADB / Wireless Debugging or Accessibility Portal / tethered iOS Portal). "
                + "Actions: 'status', 'snapshot' (returns @e1..@e120 accessibility tree + optional inline screenshot), "
                + "'screenshot', 'tap' (ref='@e3' OR x,y), 'long_press', 'swipe' (x,y -> end_x,end_y OR direction='up'|'down'|'left'|'right'), "
                + "'type' (text), 'key' (HOME, BACK, RECENTS, ENTER, DEL, TAB), 'open_app' (package), 'wait' (ms), "
                + "and 'takeover' (pause for user login/2FA/banking FLAG_SECURE screens). "
                + "Requires explicit 'phone' permission approval.";
    }

    @Override
    public String compactHint() {
        return "Mobile phone use: snapshot (@eN UI tree + screenshot), tap/long_press/swipe/type/key/open_app/takeover. Requires 'phone' permission.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("action").put("type", "string")
                .put("description", "Action: status, snapshot, screenshot, tap, long_press, swipe, type, key, open_app, wait, takeover");
        props.putObject("ref").put("type", "string").put("description", "Element ref from snapshot, e.g. @e3");
        props.putObject("x").put("type", "number").put("description", "X coordinate");
        props.putObject("y").put("type", "number").put("description", "Y coordinate");
        props.putObject("end_x").put("type", "number").put("description", "Swipe end X");
        props.putObject("end_y").put("type", "number").put("description", "Swipe end Y");
        props.putObject("direction").put("type", "string").put("description", "Swipe direction: up, down, left, right");
        props.putObject("duration_ms").put("type", "integer").put("description", "Swipe or long_press duration in ms");
        props.putObject("text").put("type", "string").put("description", "Text to type or takeover reason");
        props.putObject("key").put("type", "string").put("description", "Hardware/system key: HOME, BACK, RECENTS, ENTER, DEL");
        props.putObject("package").put("type", "string").put("description", "App package name for open_app");
        props.putObject("coord_mode").put("type", "string").put("description", "pixel (default) or normalized-1000");
        props.putObject("include_screenshot").put("type", "boolean").put("description", "Attach screenshot on snapshot (default true)");
        props.putObject("ms").put("type", "integer").put("description", "Wait duration in milliseconds");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params == null ? "" : params.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (context != null && !"status".equals(action) && !"takeover".equals(action)) {
            context.checkPermission(permissionKey(), "Mobile phone control (" + action + ")");
        }
        long startMs = System.currentTimeMillis();
        ToolResult result = executeAction(action, params);
        long latencyMs = System.currentTimeMillis() - startMs;
        PhoneBackend.BackendStatus st = backend.status();
        String target = (st.deviceId() != null && !st.deviceId().isBlank()) ? st.deviceId() : "phone";
        ComputerReplayStore.recordToolInvocation(
                context, ComputerUseEvent.Surface.PHONE, target,
                st.backendName(), "agent", action, params, result, latencyMs);
        return result;
    }

    private ToolResult executeAction(String action, JsonNode params) {
        String coordMode = params == null ? "pixel" : params.path("coord_mode").asText("pixel");

        try {
            switch (action) {
                case "status": {
                    PhoneBackend.BackendStatus st = backend.status();
                    return ToolResult.success("phone: " + (st.available() ? "ready" : "unavailable"),
                            "Backend: " + st.backendName()
                                    + "\nDevice: " + st.deviceId()
                                    + "\nAvailable: " + st.available()
                                    + (st.screenWidth() > 0 ? "\nScreen: " + st.screenWidth() + "x" + st.screenHeight() : "")
                                    + "\nDetail: " + st.detail());
                }

                case "screenshot":
                    return captureEncodedScreenshot("phone: screenshot", "");

                case "snapshot": {
                    List<PhoneBackend.UiElement> tree = backend.dumpUiTree();
                    lastRefs.clear();
                    StringBuilder sb = new StringBuilder();
                    sb.append("Phone UI Snapshot (").append(tree.size()).append(" interactive elements):\n");
                    for (PhoneBackend.UiElement el : tree) {
                        lastRefs.put(el.ref(), el);
                        sb.append(el.ref()).append(" [").append(el.role()).append("]");
                        if (!el.text().isEmpty()) sb.append(" \"").append(el.text()).append("\"");
                        if (!el.contentDesc().isEmpty() && !el.contentDesc().equals(el.text())) {
                            sb.append(" desc=\"").append(el.contentDesc()).append("\"");
                        }
                        sb.append(" bounds=(").append(el.x1()).append(",").append(el.y1())
                                .append("..").append(el.x2()).append(",").append(el.y2()).append(")");
                        if (el.editable()) sb.append(" [editable]");
                        if (el.scrollable()) sb.append(" [scrollable]");
                        sb.append('\n');
                    }
                    boolean withShot = params == null || params.path("include_screenshot").asBoolean(true);
                    if (withShot) {
                        return captureEncodedScreenshot("phone: snapshot (" + tree.size() + " elements)", sb.toString().stripTrailing());
                    }
                    return ToolResult.success("phone: snapshot (" + tree.size() + " elements)", sb.toString().stripTrailing());
                }

                case "tap":
                case "long_press": {
                    int[] xy = resolveTargetCoords(params, coordMode);
                    if ("long_press".equals(action)) {
                        int ms = params.path("duration_ms").asInt(800);
                        backend.longPress(xy[0], xy[1], ms);
                        return ToolResult.success("phone: long_press", "Long-pressed (" + xy[0] + ", " + xy[1] + ") for " + ms + "ms");
                    }
                    backend.tap(xy[0], xy[1]);
                    return ToolResult.success("phone: tap", "Tapped (" + xy[0] + ", " + xy[1] + ")");
                }

                case "swipe": {
                    int ms = params.path("duration_ms").asInt(350);
                    String dir = params.path("direction").asText("").trim().toLowerCase(Locale.ROOT);
                    int sx, sy, ex, ey;
                    if (!dir.isEmpty()) {
                        int[] dims = resolveScreenSize();
                        int w = dims[0], h = dims[1];
                        switch (dir) {
                            case "up" -> { sx = w / 2; sy = (int) (h * 0.78); ex = w / 2; ey = (int) (h * 0.22); }
                            case "down" -> { sx = w / 2; sy = (int) (h * 0.25); ex = w / 2; ey = (int) (h * 0.78); }
                            case "left" -> { sx = (int) (w * 0.82); sy = h / 2; ex = (int) (w * 0.18); ey = h / 2; }
                            case "right" -> { sx = (int) (w * 0.18); sy = h / 2; ex = (int) (w * 0.82); ey = h / 2; }
                            default -> { return ToolResult.error("Unsupported swipe direction: " + dir); }
                        }
                    } else if (params.has("x") && params.has("y") && params.has("end_x") && params.has("end_y")) {
                        int[] p1 = mapPoint(params.path("x").asDouble(), params.path("y").asDouble(), coordMode);
                        int[] p2 = mapPoint(params.path("end_x").asDouble(), params.path("end_y").asDouble(), coordMode);
                        sx = p1[0]; sy = p1[1]; ex = p2[0]; ey = p2[1];
                    } else {
                        return ToolResult.error("swipe requires either direction (up|down|left|right) or x,y,end_x,end_y");
                    }
                    backend.swipe(sx, sy, ex, ey, ms);
                    return ToolResult.success("phone: swipe", "Swiped (" + sx + "," + sy + ") -> (" + ex + "," + ey + ")");
                }

                case "type": {
                    String text = params.path("text").asText("");
                    if (text.isEmpty()) return ToolResult.error("text is required for type");
                    backend.typeText(text);
                    return ToolResult.success("phone: type", "Typed " + text.length() + " characters");
                }

                case "key": {
                    String key = params.path("key").asText("");
                    if (key.isBlank()) return ToolResult.error("key is required (HOME, BACK, RECENTS, ENTER, DEL)");
                    backend.pressKey(key);
                    return ToolResult.success("phone: key", "Pressed key: " + key);
                }

                case "open_app": {
                    String pkg = params.path("package").asText("");
                    if (pkg.isBlank()) return ToolResult.error("package is required for open_app");
                    backend.openApp(pkg);
                    return ToolResult.success("phone: open_app", "Launched app: " + pkg);
                }

                case "wait": {
                    int ms = Math.max(50, Math.min(params.path("ms").asInt(1000), 15_000));
                    Thread.sleep(ms);
                    return ToolResult.success("phone: wait", "Waited " + ms + "ms");
                }

                case "takeover": {
                    String reason = params.path("text").asText("Sensitive screen (login, 2FA, payment, or FLAG_SECURE) detected.");
                    return ToolResult.success("phone: human takeover requested",
                            "[HUMAN TAKEOVER REQUIRED] " + reason
                                    + "\nPlease complete this step directly on the phone, then tell the assistant to continue.");
                }

                default:
                    return ToolResult.error("Unsupported phone action: " + action);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return ToolResult.error("Phone action interrupted");
        } catch (Exception e) {
            return ToolResult.error("Phone action '" + action + "' failed: " + e.getMessage());
        }
    }

    private ToolResult captureEncodedScreenshot(String title, String prefixText) throws IOException {
        byte[] raw = backend.captureScreenshot();
        boolean secureBlack = PhoneBackend.isLikelySecureBlackScreen(raw);
        ScreenshotCodec.EncodedScreenshot enc = ScreenshotCodec.encode(raw, ScreenshotCodec.Profile.ANTHROPIC, 0);
        lastScreen.set(new ScreenDims(enc.originalWidth(), enc.originalHeight(), enc.sentWidth(), enc.sentHeight()));
        StringBuilder out = new StringBuilder();
        if (prefixText != null && !prefixText.isBlank()) {
            out.append(prefixText).append('\n');
        }
        out.append("Screenshot captured: native ")
                .append(enc.originalWidth()).append("x").append(enc.originalHeight())
                .append(", encoded ").append(enc.sentWidth()).append("x").append(enc.sentHeight())
                .append(" (").append(enc.mimeType()).append(")");
        if (secureBlack) {
            out.append("\n[FLAG_SECURE DETECTED] Screen appears completely black (banking/password/DRM protected window). ")
                    .append("Do NOT tap blindly — call action='takeover' so the user can handle this screen safely.");
        }
        return ToolResult.success(title, out.toString())
                .withImages(List.of(enc.toImageContent("phone-screenshot")));
    }

    private int[] resolveTargetCoords(JsonNode params, String coordMode) {
        String ref = params.path("ref").asText("").trim();
        if (!ref.isEmpty()) {
            PhoneBackend.UiElement el = lastRefs.get(ref);
            if (el == null) {
                throw new IllegalArgumentException("Unknown element ref '" + ref + "'. Run snapshot first.");
            }
            return new int[]{el.centerX(), el.centerY()};
        }
        if (!params.has("x") || !params.has("y")) {
            throw new IllegalArgumentException("Either ref (e.g. @e3) or x and y coordinates are required");
        }
        return mapPoint(params.path("x").asDouble(), params.path("y").asDouble(), coordMode);
    }

    private int[] resolveScreenSize() {
        ScreenDims s = lastScreen.get();
        if (s != null && s.origW() > 0 && s.origH() > 0) return new int[]{s.origW(), s.origH()};
        PhoneBackend.BackendStatus st = backend.status();
        int w = st.screenWidth() > 0 ? st.screenWidth() : 1080;
        int h = st.screenHeight() > 0 ? st.screenHeight() : 2400;
        return new int[]{w, h};
    }

    private int[] mapPoint(double rawX, double rawY, String coordMode) {
        ScreenDims s = lastScreen.get();
        if ("normalized-1000".equalsIgnoreCase(coordMode) || "normalized".equalsIgnoreCase(coordMode)) {
            int[] dims = resolveScreenSize();
            ScreenshotCodec.Point p = ScreenshotCodec.fromNormalized1000(rawX, rawY, dims[0], dims[1]);
            return new int[]{p.x(), p.y()};
        }
        if (s != null && s.sentW() > 0 && s.sentH() > 0) {
            ScreenshotCodec.Point p = ScreenshotCodec.rescaleToScreen(
                    (int) Math.round(rawX), (int) Math.round(rawY),
                    s.sentW(), s.sentH(), s.origW(), s.origH());
            return new int[]{p.x(), p.y()};
        }
        return new int[]{(int) Math.round(rawX), (int) Math.round(rawY)};
    }
}
