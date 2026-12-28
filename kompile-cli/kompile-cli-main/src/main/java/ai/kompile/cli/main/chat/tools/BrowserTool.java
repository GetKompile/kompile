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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
        /** Chrome 111+ requires HTTP PUT for {@code /json/new}; defaults to {@link #httpGet} for mocks. */
        default String httpPut(String url) throws IOException { return httpGet(url); }
        JsonNode sendCommand(int port, String targetId, String method, JsonNode params) throws IOException;
        default void close() {}
    }

    private record ViewportMapping(int origWidth, int origHeight, int sentWidth, int sentHeight) {}

    private final CdpClient cdp;
    private final AtomicReference<ViewportMapping> lastViewport = new AtomicReference<>();
    private final AtomicReference<String> pinnedTargetId = new AtomicReference<>();
    private final ThreadLocal<String> requestTargetOverride = new ThreadLocal<>();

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
                + "'launch' spawns Chrome/Chromium/Edge/Brave with CDP on port 9222 (persistent ~/.kompile/browser-profile, safe TMPDIR, works on Linux/macOS/Windows) if not already connected, "
                + "'tabs' lists open browser tabs (skipping extension offscreen docs), "
                + "'switch_tab' activates and pins a tab by target_id or url/title substring, "
                + "'new_tab' opens and pins a new tab, "
                + "'close_tab' closes a tab by target_id (or active tab), "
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
                + "'batch' executes an ordered array of browser actions in one turn.";
    }

    @Override
    public String compactHint() {
        return "Browser CDP automation: 'launch' spawns Chrome/Edge/Brave if not connected; 'tabs'/'switch_tab'/'new_tab'/'close_tab' manage tabs; prefer 'snapshot' (@e1 refs) + 'click'/'type' over pixels.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        props.putObject("action").put("type", "string")
                .put("description", "Action: status, launch, tabs, switch_tab, new_tab, close_tab, open, snapshot, screenshot, get_content, evaluate, click, click_xy, type, key, scroll, wait, batch");
        props.putObject("url").put("type", "string")
                .put("description", "URL to navigate to (for open, new_tab, launch) or URL/title substring to match (for switch_tab)");
        props.putObject("target_id").put("type", "string")
                .put("description", "Optional CDP tab target ID (from 'tabs') for switch_tab, close_tab, or targeting a specific tab");
        props.putObject("headless").put("type", "boolean")
                .put("description", "Run launched browser headless (for launch; default false when desktop display is available)");
        props.putObject("user_data_dir").put("type", "string")
                .put("description", "Optional browser profile directory (for launch; default ~/.kompile/browser-profile)");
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
        String explicitTarget = params == null ? "" : params.path("target_id").asText("");
        String prevOverride = requestTargetOverride.get();
        if (!explicitTarget.isBlank()) {
            requestTargetOverride.set(explicitTarget.trim());
        }
        try {
            return executeActionInternal(action, params, cdpPort, context);
        } finally {
            if (prevOverride == null) {
                requestTargetOverride.remove();
            } else {
                requestTargetOverride.set(prevOverride);
            }
        }
    }

    private ToolResult executeActionInternal(String action, JsonNode params, int cdpPort, ToolContext context) {
        switch (action) {
            case "status":
                return checkStatus(cdpPort);

            case "launch": {
                String url = params.path("url").asText("");
                if (!url.isBlank()) {
                    String domainErr = checkDomainAllowlist(url);
                    if (domainErr != null) return ToolResult.error(domainErr);
                }
                boolean headless = params.has("headless")
                        ? params.path("headless").asBoolean(false)
                        : !hasDesktopDisplay();
                String userDataDir = params.path("user_data_dir").asText("");
                return launchBrowser(cdpPort, url, headless, userDataDir);
            }

            case "tabs":
                return listTabs(cdpPort);

            case "switch_tab": {
                String targetId = params.path("target_id").asText("");
                String urlMatch = params.path("url").asText("");
                if (targetId.isBlank() && urlMatch.isBlank()) {
                    return ToolResult.error("target_id or url is required for switch_tab action");
                }
                return switchTab(cdpPort, targetId, urlMatch);
            }

            case "new_tab": {
                String url = params.path("url").asText("about:blank");
                if (!url.isBlank() && !"about:blank".equalsIgnoreCase(url)) {
                    String domainErr = checkDomainAllowlist(url);
                    if (domainErr != null) return ToolResult.error(domainErr);
                }
                return openNewTab(cdpPort, url);
            }

            case "close_tab": {
                String targetId = params.path("target_id").asText("");
                return closeTab(cdpPort, targetId);
            }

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
                                + "el.focus(); "
                                + "const val = '" + escapeJs(text) + "'; "
                                + "if (el.isContentEditable) { document.execCommand('selectAll', false, null); document.execCommand('insertText', false, val); } "
                                + "else { const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype; "
                                + "  const desc = Object.getOwnPropertyDescriptor(proto, 'value'); "
                                + "  if (desc && desc.set) desc.set.call(el, val); else el.value = val; } "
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
                        + ". Use: status, launch, tabs, switch_tab, new_tab, close_tab, open, snapshot, screenshot, get_content, evaluate, click, click_xy, type, key, scroll, wait, batch");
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
                            + "Call browser with action=\"launch\" to start Chrome/Chromium/Edge/Brave automatically, "
                            + "or start Chrome manually with:\n"
                            + "  TMPDIR=/tmp google-chrome --remote-debugging-port=" + port + "\n"
                            + "Or set KOMPILE_CDP_PORT env var for a different port.\n"
                            + "Error: " + e.getMessage());
        }
    }

    private ToolResult launchBrowser(int port, String url, boolean headless, String userDataDir) {
        try {
            String existing = cdp.httpGet("http://localhost:" + port + "/json/version");
            if (url != null && !url.isBlank()) {
                openNewTab(port, url);
            }
            return ToolResult.success("browser: already connected",
                    "Browser is already reachable on CDP port " + port + "\n" + existing);
        } catch (Exception ignored) {
            // Not running on this port yet — launch a Chromium-family browser below.
        }

        String binary = discoverBrowserBinary();
        if (binary == null) {
            return ToolResult.error("Could not find Chrome, Chromium, Edge, or Brave on this machine. "
                    + "Install a Chromium-based browser or set KOMPILE_BROWSER_BINARY.");
        }

        Path profileDir;
        try {
            profileDir = (userDataDir != null && !userDataDir.isBlank())
                    ? Path.of(userDataDir.trim()).toAbsolutePath().normalize()
                    : KompileHome.homeDirectory().toPath().resolve("browser-profile");
            Files.createDirectories(profileDir);
        } catch (IOException e) {
            return ToolResult.error("Could not create browser profile directory: " + e.getMessage());
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(binary);
        cmd.add("--remote-debugging-port=" + port);
        cmd.add("--remote-allow-origins=*");
        cmd.add("--user-data-dir=" + profileDir);
        cmd.add("--no-first-run");
        cmd.add("--no-default-browser-check");
        if (headless) {
            cmd.add("--headless=new");
        }
        if (url != null && !url.isBlank()) {
            cmd.add(url.trim());
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            Map<String, String> env = pb.environment();
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (!os.contains("win")) {
                // Chrome binds $TMPDIR/.com.google.Chrome.XXXXXX/SingletonSocket; Unix sun_path is 108 bytes.
                // Long Kompile session TMPDIR paths cause SIGTRAP (exit 133), so clamp to /tmp when long.
                String curTmp = env.get("TMPDIR");
                if (curTmp == null || curTmp.length() > 60) {
                    env.put("TMPDIR", "/tmp");
                    env.put("TMP", "/tmp");
                    env.put("TEMP", "/tmp");
                }
            }
            Process proc = pb.start();

            long deadline = System.currentTimeMillis() + 8_000L;
            String lastErr = "";
            while (System.currentTimeMillis() < deadline) {
                try {
                    String version = cdp.httpGet("http://localhost:" + port + "/json/version");
                    return ToolResult.success("browser: launched",
                            "Launched " + binary + " on CDP port " + port
                                    + " (profile: " + profileDir + (headless ? ", headless" : "") + ")\n"
                                    + version);
                } catch (Exception pollErr) {
                    lastErr = pollErr.getMessage();
                    if (!proc.isAlive()) {
                        return ToolResult.error("Browser exited immediately (exit " + proc.exitValue()
                                + ") running " + binary + ": " + lastErr);
                    }
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return ToolResult.error("Interrupted waiting for browser CDP on port " + port);
                    }
                }
            }
            return ToolResult.error("Launched " + binary + " but CDP port " + port
                    + " did not respond within 8s: " + lastErr);
        } catch (IOException e) {
            return ToolResult.error("Failed to launch browser (" + binary + "): " + e.getMessage());
        }
    }

    static boolean hasDesktopDisplay() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win") || os.contains("mac") || os.contains("darwin")) {
            return !"true".equalsIgnoreCase(System.getenv("CI"));
        }
        String display = System.getenv("DISPLAY");
        String wayland = System.getenv("WAYLAND_DISPLAY");
        return (display != null && !display.isBlank()) || (wayland != null && !wayland.isBlank());
    }

    static String discoverBrowserBinary() {
        String override = System.getProperty("kompile.browser.binary");
        if (override == null || override.isBlank()) override = System.getenv("KOMPILE_BROWSER_BINARY");
        if (override != null && !override.isBlank() && Files.isExecutable(Path.of(override.trim()))) {
            return override.trim();
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        List<String> candidates = browserBinaryCandidates(os, System.getenv());
        for (String candidate : candidates) {
            if (candidate == null || candidate.isBlank()) continue;
            Path p = Path.of(candidate);
            if (p.isAbsolute()) {
                if (Files.isRegularFile(p) && (os.contains("win") || Files.isExecutable(p))) {
                    return p.toString();
                }
            } else {
                String found = findOnPath(candidate, os.contains("win"));
                if (found != null) return found;
            }
        }
        return null;
    }

    static List<String> browserBinaryCandidates(String osLower, Map<String, String> env) {
        List<String> out = new ArrayList<>();
        if (osLower.contains("mac") || osLower.contains("darwin")) {
            out.add("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome");
            out.add("/Applications/Chromium.app/Contents/MacOS/Chromium");
            out.add("/Applications/Brave Browser.app/Contents/MacOS/Brave Browser");
            out.add("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge");
            out.add("google-chrome");
            out.add("chromium");
        } else if (osLower.contains("win")) {
            for (String rootKey : List.of("PROGRAMFILES", "PROGRAMFILES(X86)", "LOCALAPPDATA")) {
                String root = env == null ? null : env.get(rootKey);
                if (root == null || root.isBlank()) continue;
                out.add(root + "\\Google\\Chrome\\Application\\chrome.exe");
                out.add(root + "\\BraveSoftware\\Brave-Browser\\Application\\brave.exe");
                out.add(root + "\\Microsoft\\Edge\\Application\\msedge.exe");
                out.add(root + "\\Chromium\\Application\\chrome.exe");
            }
            out.add("chrome.exe");
            out.add("msedge.exe");
        } else {
            out.add("google-chrome");
            out.add("google-chrome-stable");
            out.add("chromium");
            out.add("chromium-browser");
            out.add("brave-browser");
            out.add("microsoft-edge");
            out.add("/usr/bin/google-chrome");
            out.add("/usr/bin/chromium");
            out.add("/usr/bin/chromium-browser");
            out.add("/snap/bin/chromium");
        }
        return out;
    }

    private static String findOnPath(String executable, boolean windows) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) return null;
        for (String dir : pathEnv.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            Path p = Path.of(dir, executable);
            if (Files.isRegularFile(p) && (windows || Files.isExecutable(p))) {
                return p.toString();
            }
        }
        return null;
    }

    private ToolResult listTabs(int port) {
        try {
            JsonNode arr = fetchTargets(port);
            if (arr == null) return ToolResult.error("No browser targets returned on port " + port);
            String activeId = resolveTargetId(port, arr);
            StringBuilder sb = new StringBuilder();
            int idx = 0;
            for (JsonNode entry : arr) {
                if (!isUserPageTarget(entry)) continue;
                String id = entry.path("id").asText("");
                String title = entry.path("title").asText("").replace('\n', ' ').trim();
                String url = entry.path("url").asText("");
                String marker = id.equals(activeId) ? "*" : " ";
                sb.append(String.format("%s [%d] %s | %s | %s%n", marker, idx++, id, title, url));
            }
            if (idx == 0) {
                return ToolResult.success("browser: tabs (0)", "No open web tabs found. Use action=\"new_tab\" to open one.");
            }
            return ToolResult.success("browser: tabs (" + idx + ")", sb.toString().stripTrailing());
        } catch (Exception e) {
            return ToolResult.error("Failed to list browser tabs: " + e.getMessage());
        }
    }

    private ToolResult switchTab(int port, String targetId, String urlMatch) {
        try {
            JsonNode arr = fetchTargets(port);
            if (arr == null) return ToolResult.error("No browser targets returned on port " + port);
            String needle = urlMatch == null ? "" : urlMatch.trim().toLowerCase(Locale.ROOT);
            JsonNode matched = null;
            for (JsonNode entry : arr) {
                if (!isUserPageTarget(entry)) continue;
                String id = entry.path("id").asText("");
                if (targetId != null && !targetId.isBlank()) {
                    if (id.equals(targetId.trim()) || id.startsWith(targetId.trim())) {
                        matched = entry;
                        break;
                    }
                } else if (!needle.isEmpty()) {
                    String u = entry.path("url").asText("").toLowerCase(Locale.ROOT);
                    String t = entry.path("title").asText("").toLowerCase(Locale.ROOT);
                    if (u.contains(needle) || t.contains(needle)) {
                        matched = entry;
                        break;
                    }
                }
            }
            if (matched == null) {
                return ToolResult.error("No matching open tab found (target_id=" + targetId + ", url=" + urlMatch
                        + "). Call action=\"tabs\" to inspect open tabs.");
            }
            String id = matched.path("id").asText("");
            try {
                cdp.httpGet("http://localhost:" + port + "/json/activate/" + id);
            } catch (IOException ignored) {
                // Pinning still routes CDP WebSocket commands directly to this target.
            }
            pinnedTargetId.set(id);
            return ToolResult.success("browser: switched tab",
                    "Active tab pinned: " + id + " | " + matched.path("title").asText("") + " | " + matched.path("url").asText(""));
        } catch (Exception e) {
            return ToolResult.error("Failed to switch tab: " + e.getMessage());
        }
    }

    private ToolResult openNewTab(int port, String url) {
        try {
            String targetUrl = (url == null || url.isBlank()) ? "about:blank" : url.trim();
            String resp = cdp.httpPut("http://localhost:" + port + "/json/new?"
                    + URLEncoder.encode(targetUrl, StandardCharsets.UTF_8));
            JsonNode created = MAPPER.readTree(resp);
            String id = created.path("id").asText("");
            if (!id.isBlank()) {
                pinnedTargetId.set(id);
            }
            return ToolResult.success("browser: new tab",
                    "Opened and pinned tab " + id + ": " + targetUrl);
        } catch (Exception e) {
            return ToolResult.error("Failed to open new tab: " + e.getMessage());
        }
    }

    private ToolResult closeTab(int port, String explicitId) {
        try {
            String id = (explicitId != null && !explicitId.isBlank()) ? explicitId.trim() : firstPageTargetId(port);
            if (id == null || id.isBlank()) return ToolResult.error("No browser tab to close");
            cdp.httpGet("http://localhost:" + port + "/json/close/" + id);
            if (id.equals(pinnedTargetId.get())) {
                pinnedTargetId.set(null);
            }
            return ToolResult.success("browser: closed tab", "Closed tab: " + id);
        } catch (Exception e) {
            return ToolResult.error("Failed to close tab: " + e.getMessage());
        }
    }

    private ToolResult navigateTo(int port, String url) {
        try {
            String targetId = firstPageTargetId(port);
            if (targetId == null) {
                cdp.httpPut("http://localhost:" + port + "/json/new?" + URLEncoder.encode(url, StandardCharsets.UTF_8));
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

    private JsonNode fetchTargets(int port) throws IOException {
        String targetsJson = cdp.httpGet("http://localhost:" + port + "/json");
        JsonNode arr = MAPPER.readTree(targetsJson);
        return arr != null && arr.isArray() ? arr : null;
    }

    static boolean isUserPageTarget(JsonNode entry) {
        if (entry == null || !"page".equals(entry.path("type").asText(""))) return false;
        String id = entry.path("id").asText("");
        if (id.isBlank()) return false;
        String url = entry.path("url").asText("").toLowerCase(Locale.ROOT);
        return !url.startsWith("chrome-extension://")
                && !url.startsWith("devtools://")
                && !url.startsWith("chrome-untrusted://")
                && !url.startsWith("edge-extension://");
    }

    private String resolveTargetId(int port, JsonNode arr) {
        if (arr == null || !arr.isArray()) return null;
        String override = requestTargetOverride.get();
        if (override != null && !override.isBlank()) {
            for (JsonNode entry : arr) {
                String id = entry.path("id").asText("");
                if (id.equals(override) || id.startsWith(override)) return id;
            }
        }
        String pinned = pinnedTargetId.get();
        if (pinned != null && !pinned.isBlank()) {
            for (JsonNode entry : arr) {
                if (pinned.equals(entry.path("id").asText(""))) return pinned;
            }
            pinnedTargetId.compareAndSet(pinned, null);
        }
        String firstHttp = null;
        String firstUserPage = null;
        String anyPage = null;
        String fallback = null;
        for (JsonNode entry : arr) {
            String id = entry.path("id").asText(null);
            if (id == null || id.isBlank()) continue;
            String type = entry.path("type").asText("");
            String url = entry.path("url").asText("").toLowerCase(Locale.ROOT);
            if (isUserPageTarget(entry)) {
                if (firstUserPage == null) firstUserPage = id;
                if (firstHttp == null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    firstHttp = id;
                }
            } else if ("page".equals(type) && anyPage == null) {
                anyPage = id;
            }
            if (fallback == null) fallback = id;
        }
        if (firstHttp != null) return firstHttp;
        if (firstUserPage != null) return firstUserPage;
        if (anyPage != null) return anyPage;
        return fallback;
    }

    private String firstPageTargetId(int port) throws IOException {
        return resolveTargetId(port, fetchTargets(port));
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
            return sendHttp(url, "GET");
        }

        @Override
        public String httpPut(String url) throws IOException {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(HTTP_TIMEOUT_MS))
                    .PUT(HttpRequest.BodyPublishers.noBody())
                    .build();
            try {
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 405) {
                    return httpGet(url);
                }
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("CDP HTTP " + resp.statusCode() + " from " + url);
                }
                return resp.body();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted calling " + url, e);
            }
        }

        private String sendHttp(String url, String method) throws IOException {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(HTTP_TIMEOUT_MS))
                    .method(method, HttpRequest.BodyPublishers.noBody())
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
