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

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Native pure-Java browser automation tool over Chrome DevTools Protocol (CDP).
 *
 * <p>Uses JDK 17's built-in {@link HttpClient} and {@link WebSocket} with a persistent
 * session per page target (zero external {@code websocat}/{@code python3} shell-outs).
 * Supports structured accessibility/interactive DOM snapshots with stable {@code @eN}
 * element refs, inline rescaled screenshots via {@link ScreenshotCodec}, real CDP mouse
 * and keyboard input ({@code click_xy}, {@code key}, {@code scroll}), batched multi-step
 * execution ({@code batch}), and optional domain allowlisting via
 * {@code KOMPILE_BROWSER_ALLOWED_DOMAINS} / {@code -Dkompile.browser.allowedDomains}.</p>
 */
public class BrowserTool implements CliTool {

    private static final int DEFAULT_CDP_PORT = 9222;
    private static final int HTTP_TIMEOUT_MS = 10_000;
    private static final int CDP_COMMAND_TIMEOUT_SECONDS = 30;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private static final String A11Y_SNAPSHOT_JS = """
            (() => {
              const sel = 'a,button,input,textarea,select,[role="button"],[role="link"],[role="tab"],[role="checkbox"],[role="radio"],[role="menuitem"],[role="textbox"],[contenteditable="true"]';
              const els = Array.from(document.querySelectorAll(sel));
              const items = [];
              let idx = 1;
              for (const el of els) {
                const rect = el.getBoundingClientRect();
                if (!rect || rect.width < 2 || rect.height < 2) continue;
                const style = window.getComputedStyle(el);
                if (style.visibility === 'hidden' || style.display === 'none' || parseFloat(style.opacity || '1') === 0) continue;
                const ref = '@e' + (idx++);
                el.setAttribute('data-kompile-ref', ref);
                const tag = el.tagName.toLowerCase();
                const role = el.getAttribute('role') || (tag === 'input' ? ('input/' + (el.type || 'text')) : tag);
                const label = (el.getAttribute('aria-label') || el.innerText || el.placeholder || el.value || el.title || '').replace(/\\s+/g, ' ').trim().slice(0, 80);
                const cx = Math.round(rect.left + rect.width / 2);
                const cy = Math.round(rect.top + rect.height / 2);
                items.push({ ref, role, label, cx, cy, w: Math.round(rect.width), h: Math.round(rect.height),
                             val: (tag === 'input' || tag === 'textarea' || tag === 'select') ? String(el.value || '').slice(0, 60) : '' });
                if (items.length >= 120) break;
              }
              return JSON.stringify({ url: location.href, title: document.title, vw: window.innerWidth, vh: window.innerHeight, elements: items });
            })()
            """;

    /** Pluggable CDP transport (default: {@link JdkCdpClient}; injectable in unit tests). */
    public interface CdpClient {
        String httpGet(String url) throws IOException;
        JsonNode sendCommand(int port, String targetId, String method, JsonNode params) throws IOException;
        default void close() {}
    }

    private record ViewportMapping(int origWidth, int origHeight, int sentWidth, int sentHeight) {}

    private final CdpClient cdp;
    private final AtomicReference<ViewportMapping> lastViewport = new AtomicReference<>();

    public BrowserTool() {
        this(new JdkCdpClient());
    }

    public BrowserTool(CdpClient cdpClient) {
        this.cdp = cdpClient != null ? cdpClient : new JdkCdpClient();
    }

    @Override
    public String id() { return "browser"; }

    @Override
    public String description() {
        return "Native browser automation tool over Chrome DevTools Protocol (CDP). Actions: "
                + "'status' checks browser availability, "
                + "'open' navigates to a URL (enforces KOMPILE_BROWSER_ALLOWED_DOMAINS if set), "
                + "'snapshot' returns a compact interactive accessibility/DOM ref list (@e1, @e2, ...) and optional inline screenshot, "
                + "'screenshot' captures an inline rescaled screenshot (and saves PNG to file), "
                + "'get_content' gets page text or HTML, "
                + "'evaluate' runs JavaScript in the page, "
                + "'click' clicks a @eN ref or CSS selector, "
                + "'click_xy' dispatches a real mouse click at (x, y) coordinates (auto-rescaled from last screenshot), "
                + "'type' types text into a @eN ref or CSS selector (or focused element via CDP if omitted), "
                + "'key' sends a keyboard key press (Enter, Tab, Escape, Backspace, ArrowDown, etc.), "
                + "'scroll' dispatches a mouse wheel scroll at (x, y) by (delta_x, delta_y), "
                + "'wait' waits for a @eN ref or CSS selector, "
                + "'batch' executes an ordered array of browser actions in one turn. "
                + "Requires Chrome/Chromium with --remote-debugging-port=9222 (or KOMPILE_CDP_PORT).";
    }

    @Override
    public String compactHint() {
        return "Browser CDP automation: prefer 'snapshot' (@e1 refs) + 'click'/'type' over pixels; 'screenshot' returns inline image; 'click_xy'/'key'/'scroll'/'batch' supported.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        props.putObject("action").put("type", "string")
                .put("description", "Action: status, open, snapshot, screenshot, get_content, evaluate, click, click_xy, type, key, scroll, wait, batch");
        props.putObject("url").put("type", "string")
                .put("description", "URL to navigate to (for open)");
        props.putObject("selector").put("type", "string")
                .put("description", "Element ref (@e1 from snapshot) or CSS selector (for click, type, wait)");
        props.putObject("text").put("type", "string")
                .put("description", "Text to type (for type)");
        props.putObject("key").put("type", "string")
                .put("description", "Key name for key action (e.g. Enter, Tab, Escape, Backspace, ArrowDown)");
        props.putObject("x").put("type", "number")
                .put("description", "X coordinate (for click_xy, scroll)");
        props.putObject("y").put("type", "number")
                .put("description", "Y coordinate (for click_xy, scroll)");
        props.putObject("button").put("type", "string")
                .put("description", "Mouse button for click_xy: left (default), right, middle");
        props.putObject("click_count").put("type", "integer")
                .put("description", "Click count for click_xy: 1 (default) or 2 for double-click");
        props.putObject("coord_mode").put("type", "string")
                .put("description", "Coordinate space for click_xy/scroll: pixel (default, auto-rescaled from last screenshot) or normalized-1000");
        props.putObject("delta_x").put("type", "number")
                .put("description", "Horizontal scroll delta in pixels (for scroll, default 0)");
        props.putObject("delta_y").put("type", "number")
                .put("description", "Vertical scroll delta in pixels (for scroll, default 400)");
        props.putObject("include_screenshot").put("type", "boolean")
                .put("description", "Attach an inline screenshot alongside snapshot output (default false)");
        props.putObject("expression").put("type", "string")
                .put("description", "JavaScript expression (for evaluate)");
        props.putObject("output_path").put("type", "string")
                .put("description", "Output PNG file path (for screenshot)");
        props.putObject("format").put("type", "string")
                .put("description", "Content format for get_content: text (default) or html");
        props.putObject("timeout").put("type", "integer")
                .put("description", "Timeout in ms (for wait, default 5000)");
        ObjectNode actionsProp = props.putObject("actions");
        actionsProp.put("type", "array");
        actionsProp.put("description", "Ordered list of browser action parameter objects to execute in one turn (for batch)");
        actionsProp.putObject("items").put("type", "object");

        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() { return "browser"; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        if (context != null) {
            context.checkPermission(permissionKey(), "Browser automation");
        }
        int cdpPort = resolveCdpPort();
        String action = params == null ? "" : params.path("action").asText("");
        long startMs = System.currentTimeMillis();
        ToolResult result = executeAction(params, cdpPort, context);
        long latencyMs = System.currentTimeMillis() - startMs;
        ComputerReplayStore.recordToolInvocation(
                context, ComputerUseEvent.Surface.BROWSER, "local",
                "cdp:" + cdpPort, "agent", action, params, result, latencyMs);
        return result;
    }

    private ToolResult executeAction(JsonNode params, int cdpPort, ToolContext context) {
        String action = params == null ? "" : params.path("action").asText("");
        switch (action) {
            case "status":
                return checkStatus(cdpPort);

            case "open": {
                String url = params.path("url").asText("");
                if (url.isEmpty()) return ToolResult.error("url is required for open action");
                String domainErr = checkDomainAllowlist(url);
                if (domainErr != null) return ToolResult.error(domainErr);
                return navigateTo(cdpPort, url);
            }

            case "snapshot": {
                boolean includeShot = params.path("include_screenshot").asBoolean(false);
                return takeSnapshot(cdpPort, includeShot);
            }

            case "screenshot": {
                String outputPath = params.path("output_path").asText("");
                if (outputPath.isBlank()) {
                    try {
                        outputPath = SessionTmpPaths.createTempFile("kompile-screenshot-", ".png").toString();
                    } catch (IOException e) {
                        return ToolResult.error("Could not create the screenshot file: " + e.getMessage());
                    }
                }
                return takeScreenshot(cdpPort, outputPath);
            }

            case "get_content": {
                String format = params.path("format").asText("text");
                return getContent(cdpPort, format);
            }

            case "evaluate": {
                String expression = params.path("expression").asText("");
                if (expression.isEmpty()) return ToolResult.error("expression is required for evaluate action");
                return evaluateJs(cdpPort, expression);
            }

            case "click": {
                String selector = resolveSelector(params.path("selector").asText(""));
                if (selector.isEmpty()) return ToolResult.error("selector (or @eN ref) is required for click action");
                return evaluateJs(cdpPort,
                        "(() => { const el = document.querySelector('" + escapeJs(selector) + "'); "
                                + "if (!el) return 'Element not found: " + escapeJs(selector) + "'; "
                                + "el.scrollIntoView({block:'center',inline:'center'}); el.click(); return 'clicked'; })()");
            }

            case "click_xy": {
                if (!params.has("x") || !params.has("y")) {
                    return ToolResult.error("x and y coordinates are required for click_xy action");
                }
                double rawX = params.path("x").asDouble();
                double rawY = params.path("y").asDouble();
                String button = params.path("button").asText("left");
                int clickCount = Math.max(1, Math.min(3, params.path("click_count").asInt(1)));
                String coordMode = params.path("coord_mode").asText("pixel");
                return dispatchClickXy(cdpPort, rawX, rawY, button, clickCount, coordMode);
            }

            case "type": {
                String rawSel = params.path("selector").asText("");
                String text = params.path("text").asText("");
                if (rawSel.isBlank()) {
                    return dispatchInsertText(cdpPort, text);
                }
                String selector = resolveSelector(rawSel);
                return evaluateJs(cdpPort,
                        "(() => { const el = document.querySelector('" + escapeJs(selector) + "'); "
                                + "if (!el) return 'Element not found: " + escapeJs(selector) + "'; "
                                + "el.focus(); el.value = '" + escapeJs(text) + "'; "
                                + "el.dispatchEvent(new Event('input', {bubbles: true})); "
                                + "el.dispatchEvent(new Event('change', {bubbles: true})); "
                                + "return 'typed'; })()");
            }

            case "key": {
                String key = params.path("key").asText("");
                if (key.isEmpty()) return ToolResult.error("key is required for key action");
                return dispatchKey(cdpPort, key);
            }

            case "scroll": {
                double rawX = params.path("x").asDouble(400);
                double rawY = params.path("y").asDouble(400);
                double dx = params.path("delta_x").asDouble(0);
                double dy = params.path("delta_y").asDouble(400);
                String coordMode = params.path("coord_mode").asText("pixel");
                return dispatchScroll(cdpPort, rawX, rawY, dx, dy, coordMode);
            }

            case "wait": {
                String selector = resolveSelector(params.path("selector").asText(""));
                int timeout = params.path("timeout").asInt(5000);
                if (selector.isEmpty()) return ToolResult.error("selector is required for wait action");
                return evaluateJs(cdpPort,
                        "new Promise((resolve, reject) => { "
                                + "const el = document.querySelector('" + escapeJs(selector) + "'); "
                                + "if (el) { resolve('found'); return; } "
                                + "const obs = new MutationObserver(() => { "
                                + "  if (document.querySelector('" + escapeJs(selector) + "')) { obs.disconnect(); resolve('found'); } "
                                + "}); "
                                + "obs.observe(document.body, {childList: true, subtree: true}); "
                                + "setTimeout(() => { obs.disconnect(); reject('timeout'); }, " + timeout + "); "
                                + "})", true);
            }

            case "batch": {
                JsonNode actions = params.path("actions");
                if (!actions.isArray() || actions.isEmpty()) {
                    return ToolResult.error("actions array is required for batch action");
                }
                return executeBatch(cdpPort, (ArrayNode) actions, context);
            }

            default:
                return ToolResult.error("Unknown action: " + action
                        + ". Use: status, open, snapshot, screenshot, get_content, evaluate, click, click_xy, type, key, scroll, wait, batch");
        }
    }

    // ── Ref & Domain Helpers ──────────────────────────────────────────────

    /** Resolve {@code @e12} snapshot refs into their stamped DOM attribute selector. */
    static String resolveSelector(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.matches("^@e[0-9]+$")) {
            return "[data-kompile-ref=\"" + trimmed + "\"]";
        }
        return trimmed;
    }

    /** Check optional {@code KOMPILE_BROWSER_ALLOWED_DOMAINS} / {@code -Dkompile.browser.allowedDomains}. */
    public static String checkDomainAllowlist(String urlStr) {
        String allow = System.getProperty("kompile.browser.allowedDomains");
        if (allow == null || allow.isBlank()) {
            allow = System.getenv("KOMPILE_BROWSER_ALLOWED_DOMAINS");
        }
        if (allow == null || allow.isBlank()) return null;
        try {
            URI uri = URI.create(urlStr.trim());
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return "Blocked navigation to URL without hostname under domain allowlist: " + urlStr;
            }
            String normHost = host.toLowerCase(Locale.ROOT);
            for (String entry : allow.split(",")) {
                String rule = entry.trim().toLowerCase(Locale.ROOT);
                if (rule.isEmpty()) continue;
                if (rule.equals("*") || normHost.equals(rule)
                        || (rule.startsWith(".") && normHost.endsWith(rule))
                        || (!rule.startsWith(".") && normHost.endsWith("." + rule))) {
                    return null;
                }
            }
            return "Blocked navigation to '" + host + "': not in allowed browser domains (" + allow + ")";
        } catch (IllegalArgumentException e) {
            return "Invalid URL: " + urlStr;
        }
    }

    private int[] resolvePageCoordinates(double rawX, double rawY, String coordMode) {
        ViewportMapping vp = lastViewport.get();
        if (vp == null) {
            return new int[]{(int) Math.round(rawX), (int) Math.round(rawY)};
        }
        if ("normalized-1000".equalsIgnoreCase(coordMode) || "normalized".equalsIgnoreCase(coordMode)) {
            ScreenshotCodec.Point p = ScreenshotCodec.fromNormalized1000(rawX, rawY, vp.origWidth(), vp.origHeight());
            return new int[]{p.x(), p.y()};
        }
        ScreenshotCodec.Point p = ScreenshotCodec.rescaleToScreen(
                (int) Math.round(rawX), (int) Math.round(rawY),
                vp.sentWidth(), vp.sentHeight(), vp.origWidth(), vp.origHeight());
        return new int[]{p.x(), p.y()};
    }

    // ── CDP Operations ────────────────────────────────────────────────────

    private ToolResult checkStatus(int port) {
        try {
            String response = cdp.httpGet("http://localhost:" + port + "/json/version");
            return ToolResult.success("browser: connected",
                    "Browser is available via CDP on port " + port + "\n" + response);
        } catch (Exception e) {
            return ToolResult.success("browser: not connected",
                    "No browser detected on CDP port " + port + ". "
                            + "Start Chrome/Chromium with:\n"
                            + "  chromium --headless --remote-debugging-port=" + port + "\n"
                            + "Or set KOMPILE_CDP_PORT env var for a different port.\n"
                            + "Error: " + e.getMessage());
        }
    }

    private ToolResult navigateTo(int port, String url) {
        try {
            String targetId = firstPageTargetId(port);
            if (targetId == null) {
                cdp.httpGet("http://localhost:" + port + "/json/new?" + URLEncoder.encode(url, StandardCharsets.UTF_8));
                return ToolResult.success("browser: opened", "Opened new tab: " + url);
            }
            ObjectNode params = MAPPER.createObjectNode().put("url", url);
            cdp.sendCommand(port, targetId, "Page.navigate", params);
            return ToolResult.success("browser: navigated", "Navigated to: " + url);
        } catch (Exception e) {
            return ToolResult.error("Navigation failed: " + e.getMessage());
        }
    }

    private ToolResult takeSnapshot(int port, boolean includeScreenshot) {
        ToolResult jsRes = evaluateJs(port, A11Y_SNAPSHOT_JS);
        if (jsRes.isError()) return jsRes;
        StringBuilder sb = new StringBuilder();
        try {
            JsonNode snap = MAPPER.readTree(jsRes.getOutput());
            sb.append("URL: ").append(snap.path("url").asText("")).append('\n');
            sb.append("Title: ").append(snap.path("title").asText("")).append('\n');
            sb.append("Viewport: ").append(snap.path("vw").asInt()).append("x").append(snap.path("vh").asInt()).append('\n');
            JsonNode elements = snap.path("elements");
            sb.append("Interactive elements (").append(elements.size()).append("):\n");
            for (JsonNode el : elements) {
                sb.append("  ").append(el.path("ref").asText())
                        .append(" [").append(el.path("role").asText()).append("] ");
                String label = el.path("label").asText("");
                if (!label.isEmpty()) sb.append('"').append(label).append("\" ");
                String val = el.path("val").asText("");
                if (!val.isEmpty()) sb.append("value=\"").append(val).append("\" ");
                sb.append("@(").append(el.path("cx").asInt()).append(',').append(el.path("cy").asInt()).append(") ")
                        .append(el.path("w").asInt()).append('x').append(el.path("h").asInt()).append('\n');
            }
        } catch (Exception e) {
            sb.append(jsRes.getOutput());
        }

        ToolResult base = ToolResult.success("browser: snapshot", sb.toString().stripTrailing());
        if (includeScreenshot) {
            try {
                String path = SessionTmpPaths.createTempFile("kompile-snapshot-", ".png").toString();
                ToolResult shot = takeScreenshot(port, path);
                if (!shot.isError() && shot.hasImages()) {
                    return ToolResult.success("browser: snapshot",
                            base.getOutput() + "\n" + shot.getOutput()).withImages(shot.getImages());
                }
            } catch (IOException ignored) {
                // Return text snapshot even if optional screenshot failed
            }
        }
        return base;
    }

    private ToolResult takeScreenshot(int port, String outputPath) {
        try {
            String targetId = firstPageTargetId(port);
            if (targetId == null) return ToolResult.error("No browser page open");

            JsonNode res = cdp.sendCommand(port, targetId, "Page.captureScreenshot", MAPPER.createObjectNode());
            String data = res.path("result").path("data").asText(null);
            if (data == null || data.isBlank()) {
                return ToolResult.error("Failed to capture screenshot: " + res);
            }
            byte[] imageBytes = Base64.getDecoder().decode(data);
            Files.write(Paths.get(outputPath), imageBytes);
            ToolResult.ImageContent inlineImage;
            String dimsSummary = "";
            try {
                ScreenshotCodec.EncodedScreenshot encoded = ScreenshotCodec.encode(
                        imageBytes, ScreenshotCodec.Profile.ANTHROPIC, 0);
                inlineImage = encoded.toImageContent(outputPath);
                lastViewport.set(new ViewportMapping(
                        encoded.originalWidth(), encoded.originalHeight(),
                        encoded.sentWidth(), encoded.sentHeight()));
                dimsSummary = String.format(" [%dx%d -> %dx%d %s]",
                        encoded.originalWidth(), encoded.originalHeight(),
                        encoded.sentWidth(), encoded.sentHeight(), encoded.mimeType());
            } catch (Exception ignored) {
                inlineImage = new ToolResult.ImageContent("image/png", data, outputPath);
            }
            return ToolResult.success("browser: screenshot",
                    "Screenshot saved to " + outputPath + " (" + imageBytes.length + " bytes)" + dimsSummary)
                    .withImages(List.of(inlineImage));
        } catch (Exception e) {
            return ToolResult.error("Screenshot failed: " + e.getMessage());
        }
    }

    private ToolResult dispatchClickXy(int port, double rawX, double rawY,
                                       String button, int clickCount, String coordMode) {
        try {
            String targetId = firstPageTargetId(port);
            if (targetId == null) return ToolResult.error("No browser page open");
            int[] xy = resolvePageCoordinates(rawX, rawY, coordMode);
            String btn = switch (button == null ? "left" : button.toLowerCase(Locale.ROOT)) {
                case "right" -> "right";
                case "middle" -> "middle";
                default -> "left";
            };
            cdp.sendCommand(port, targetId, "Input.dispatchMouseEvent",
                    MAPPER.createObjectNode().put("type", "mouseMoved").put("x", xy[0]).put("y", xy[1]));
            for (int c = 1; c <= clickCount; c++) {
                cdp.sendCommand(port, targetId, "Input.dispatchMouseEvent",
                        MAPPER.createObjectNode().put("type", "mousePressed")
                                .put("x", xy[0]).put("y", xy[1]).put("button", btn).put("clickCount", c));
                cdp.sendCommand(port, targetId, "Input.dispatchMouseEvent",
                        MAPPER.createObjectNode().put("type", "mouseReleased")
                                .put("x", xy[0]).put("y", xy[1]).put("button", btn).put("clickCount", c));
            }
            return ToolResult.success("browser: click_xy",
                    "Dispatched " + btn + " click (x" + clickCount + ") at (" + xy[0] + ", " + xy[1] + ")");
        } catch (Exception e) {
            return ToolResult.error("click_xy failed: " + e.getMessage());
        }
    }

    private ToolResult dispatchScroll(int port, double rawX, double rawY,
                                      double deltaX, double deltaY, String coordMode) {
        try {
            String targetId = firstPageTargetId(port);
            if (targetId == null) return ToolResult.error("No browser page open");
            int[] xy = resolvePageCoordinates(rawX, rawY, coordMode);
            ObjectNode p = MAPPER.createObjectNode()
                    .put("type", "mouseWheel")
                    .put("x", xy[0])
                    .put("y", xy[1])
                    .put("deltaX", deltaX)
                    .put("deltaY", deltaY);
            cdp.sendCommand(port, targetId, "Input.dispatchMouseEvent", p);
            return ToolResult.success("browser: scroll",
                    "Scrolled by (" + deltaX + ", " + deltaY + ") at (" + xy[0] + ", " + xy[1] + ")");
        } catch (Exception e) {
            return ToolResult.error("Scroll failed: " + e.getMessage());
        }
    }

    private ToolResult dispatchInsertText(int port, String text) {
        try {
            String targetId = firstPageTargetId(port);
            if (targetId == null) return ToolResult.error("No browser page open");
            cdp.sendCommand(port, targetId, "Input.insertText",
                    MAPPER.createObjectNode().put("text", text));
            return ToolResult.success("browser: type", "Inserted " + text.length() + " chars into focused element");
        } catch (Exception e) {
            return ToolResult.error("Type failed: " + e.getMessage());
        }
    }

    private ToolResult dispatchKey(int port, String key) {
        try {
            String targetId = firstPageTargetId(port);
            if (targetId == null) return ToolResult.error("No browser page open");
            cdp.sendCommand(port, targetId, "Input.dispatchKeyEvent",
                    MAPPER.createObjectNode().put("type", "rawKeyDown").put("key", key));
            cdp.sendCommand(port, targetId, "Input.dispatchKeyEvent",
                    MAPPER.createObjectNode().put("type", "keyUp").put("key", key));
            return ToolResult.success("browser: key", "Pressed key: " + key);
        } catch (Exception e) {
            return ToolResult.error("Key dispatch failed: " + e.getMessage());
        }
    }

    private ToolResult executeBatch(int port, ArrayNode actions, ToolContext context) {
        StringBuilder log = new StringBuilder();
        List<ToolResult.ImageContent> finalImages = List.of();
        for (int i = 0; i < actions.size(); i++) {
            if (context != null && context.isAborted()) {
                return ToolResult.error("Batch aborted after " + i + " steps");
            }
            JsonNode step = actions.get(i);
            if (step == null || !step.isObject() || "batch".equals(step.path("action").asText())) {
                return ToolResult.error("Invalid step at index " + i + " in batch");
            }
            ToolResult res = executeAction(step, port, context);
            log.append(i + 1).append(". ").append(step.path("action").asText()).append(": ")
                    .append(res.getOutput()).append('\n');
            if (res.hasImages()) {
                finalImages = res.getImages();
            }
            if (res.isError()) {
                return ToolResult.error("Batch stopped at step " + (i + 1) + ":\n" + log);
            }
        }
        return ToolResult.success("browser: batch (" + actions.size() + " steps)", log.toString().stripTrailing())
                .withImages(finalImages);
    }

    private ToolResult getContent(int port, String format) {
        String js = "text".equals(format)
                ? "document.body.innerText"
                : "document.documentElement.outerHTML";
        return evaluateJs(port, js);
    }

    private ToolResult evaluateJs(int port, String expression) {
        return evaluateJs(port, expression, false);
    }

    private ToolResult evaluateJs(int port, String expression, boolean awaitPromise) {
        try {
            String targetId = firstPageTargetId(port);
            if (targetId == null) return ToolResult.error("No browser page open");

            ObjectNode params = MAPPER.createObjectNode()
                    .put("expression", expression)
                    .put("returnByValue", true)
                    .put("awaitPromise", awaitPromise);
            JsonNode res = cdp.sendCommand(port, targetId, "Runtime.evaluate", params);
            JsonNode resultObj = res.path("result");
            JsonNode ex = resultObj.path("exceptionDetails");
            if (!ex.isMissingNode() && !ex.isNull()) {
                String msg = ex.path("exception").path("description").asText(ex.path("text").asText("JS error"));
                return ToolResult.error("JS Error: " + msg);
            }
            JsonNode val = resultObj.path("result").path("value");
            if (!val.isMissingNode() && !val.isNull()) {
                return ToolResult.success("browser: evaluate", val.isTextual() ? val.asText() : val.toString());
            }
            return ToolResult.success("browser: evaluate", resultObj.toString());
        } catch (Exception e) {
            return ToolResult.error("Evaluate failed: " + e.getMessage());
        }
    }

    private String firstPageTargetId(int port) throws IOException {
        String targetsJson = cdp.httpGet("http://localhost:" + port + "/json");
        JsonNode arr = MAPPER.readTree(targetsJson);
        if (!arr.isArray()) return null;
        String fallback = null;
        for (JsonNode entry : arr) {
            String id = entry.path("id").asText(null);
            if (id == null || id.isBlank()) continue;
            if ("page".equals(entry.path("type").asText(""))) return id;
            if (fallback == null) fallback = id;
        }
        return fallback;
    }

    private static int resolveCdpPort() {
        String raw = System.getProperty("kompile.browser.cdpPort");
        if (raw == null || raw.isBlank()) raw = System.getenv("KOMPILE_CDP_PORT");
        if (raw != null && !raw.isBlank()) {
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return DEFAULT_CDP_PORT;
    }

    private static String escapeJs(String s) {
        return s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "");
    }

    // ── Pure JDK 17 Persistent WebSocket CDP Client ───────────────────────

    static final class JdkCdpClient implements CdpClient {
        private final HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(HTTP_TIMEOUT_MS))
                .build();
        private final AtomicInteger nextId = new AtomicInteger(1);
        private final Object wsLock = new Object();
        private volatile String activeWsUrl;
        private volatile WebSocket activeSocket;
        private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();

        @Override
        public String httpGet(String url) throws IOException {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(HTTP_TIMEOUT_MS))
                    .GET()
                    .build();
            try {
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("CDP HTTP " + resp.statusCode() + " from " + url);
                }
                return resp.body();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted calling " + url, e);
            }
        }

        @Override
        public JsonNode sendCommand(int port, String targetId, String method, JsonNode params) throws IOException {
            String wsUrl = "ws://localhost:" + port + "/devtools/page/" + targetId;
            WebSocket ws = ensureConnected(wsUrl);
            int id = nextId.getAndIncrement();
            CompletableFuture<JsonNode> fut = new CompletableFuture<>();
            pending.put(id, fut);
            try {
                ObjectNode payload = MAPPER.createObjectNode();
                payload.put("id", id);
                payload.put("method", method);
                payload.set("params", params != null ? params : MAPPER.createObjectNode());
                ws.sendText(MAPPER.writeValueAsString(payload), true)
                        .get(CDP_COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                JsonNode response = fut.get(CDP_COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (response.has("error")) {
                    throw new IOException("CDP error (" + method + "): " + response.get("error"));
                }
                return response;
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                close();
                throw new IOException("CDP command " + method + " failed: " + e.getMessage(), e);
            } finally {
                pending.remove(id);
            }
        }

        private WebSocket ensureConnected(String wsUrl) throws IOException {
            synchronized (wsLock) {
                if (activeSocket != null && !activeSocket.isOutputClosed() && !activeSocket.isInputClosed()
                        && wsUrl.equals(activeWsUrl)) {
                    return activeSocket;
                }
                close();
                StringBuilder frameBuf = new StringBuilder();
                WebSocket.Listener listener = new WebSocket.Listener() {
                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        frameBuf.append(data);
                        if (last) {
                            String complete = frameBuf.toString();
                            frameBuf.setLength(0);
                            try {
                                JsonNode msg = MAPPER.readTree(complete);
                                if (msg.has("id")) {
                                    CompletableFuture<JsonNode> f = pending.remove(msg.get("id").asInt());
                                    if (f != null) f.complete(msg);
                                }
                            } catch (Exception ignored) {
                            }
                        }
                        webSocket.request(1);
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override
                    public void onError(WebSocket webSocket, Throwable error) {
                        failPending(error);
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        failPending(new IOException("CDP WebSocket closed: " + statusCode + " " + reason));
                        return CompletableFuture.completedFuture(null);
                    }
                };
                try {
                    activeSocket = http.newWebSocketBuilder()
                            .connectTimeout(Duration.ofMillis(HTTP_TIMEOUT_MS))
                            .buildAsync(URI.create(wsUrl), listener)
                            .get(HTTP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    activeWsUrl = wsUrl;
                    return activeSocket;
                } catch (Exception e) {
                    throw new IOException("Could not connect to CDP WebSocket " + wsUrl + ": " + e.getMessage(), e);
                }
            }
        }

        private void failPending(Throwable err) {
            for (var entry : new ArrayList<>(pending.entrySet())) {
                if (pending.remove(entry.getKey(), entry.getValue())) {
                    entry.getValue().completeExceptionally(err);
                }
            }
        }

        @Override
        public void close() {
            synchronized (wsLock) {
                WebSocket ws = activeSocket;
                activeSocket = null;
                activeWsUrl = null;
                if (ws != null) {
                    try {
                        ws.abort();
                    } catch (Exception ignored) {
                    }
                }
                failPending(new IOException("CDP client closed"));
            }
        }
    }
}
