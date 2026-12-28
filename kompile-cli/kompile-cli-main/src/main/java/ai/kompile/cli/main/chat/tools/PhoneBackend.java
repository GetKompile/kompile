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
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.imageio.ImageIO;
import javax.xml.parsers.DocumentBuilderFactory;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pluggable phone execution backend for {@link PhoneTool}.
 *
 * <p>Ships with two pure-Java implementations (zero shell scripts):
 * <ul>
 *   <li>{@link PortalHttpPhoneBackend}: token-authenticated HTTP bridge to an on-device
 *       Android Accessibility Portal or tethered iOS Portal/WDA endpoint when
 *       {@code KOMPILE_PHONE_PORTAL_URL} is configured.</li>
 *   <li>{@link AdbPhoneBackend}: direct Android Debug Bridge ({@code adb}) control for USB /
 *       Wireless Debugging phones and AndroidWorld/MobileWorld emulators.</li>
 * </ul>
 * </p>
 */
public interface PhoneBackend {

    record BackendStatus(
            boolean available,
            String backendName,
            String deviceId,
            int screenWidth,
            int screenHeight,
            String detail
    ) {}

    record UiElement(
            String ref,
            String role,
            String text,
            String contentDesc,
            int x1,
            int y1,
            int x2,
            int y2,
            boolean clickable,
            boolean editable,
            boolean scrollable
    ) {
        public int centerX() { return (x1 + x2) / 2; }
        public int centerY() { return (y1 + y2) / 2; }
    }

    BackendStatus status();

    byte[] captureScreenshot() throws IOException;

    List<UiElement> dumpUiTree() throws IOException;

    void tap(int x, int y) throws IOException;

    void longPress(int x, int y, int durationMs) throws IOException;

    void swipe(int startX, int startY, int endX, int endY, int durationMs) throws IOException;

    void typeText(String text) throws IOException;

    void pressKey(String keyName) throws IOException;

    void openApp(String packageName) throws IOException;

    /** Detect likely Android FLAG_SECURE blank/black screenshots (banking, password managers, 2FA). */
    static boolean isLikelySecureBlackScreen(byte[] imageBytes) {
        if (imageBytes == null || imageBytes.length == 0) return false;
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(imageBytes));
            if (img == null || img.getWidth() < 8 || img.getHeight() < 8) return false;
            int w = img.getWidth();
            int h = img.getHeight();
            int stepX = Math.max(1, w / 24);
            int stepY = Math.max(1, h / 24);
            int total = 0;
            int black = 0;
            for (int y = 0; y < h; y += stepY) {
                for (int x = 0; x < w; x += stepX) {
                    int rgb = img.getRGB(x, y);
                    int r = (rgb >> 16) & 0xFF;
                    int g = (rgb >> 8) & 0xFF;
                    int b = rgb & 0xFF;
                    total++;
                    if (r <= 2 && g <= 2 && b <= 2) black++;
                }
            }
            return total > 0 && ((double) black / total) >= 0.99;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Parse Android {@code uiautomator dump} XML into bounded {@code @e1..@e120} interactive elements. */
    static List<UiElement> parseAndroidHierarchyXml(String xml) throws IOException {
        if (xml == null || xml.isBlank()) return List.of();
        int xmlStart = xml.indexOf("<?xml");
        if (xmlStart < 0) xmlStart = xml.indexOf("<hierarchy");
        if (xmlStart < 0) return List.of();
        int xmlEnd = xml.lastIndexOf("</hierarchy>");
        String clean = xmlEnd > xmlStart ? xml.substring(xmlStart, xmlEnd + "</hierarchy>".length()) : xml.substring(xmlStart);

        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setExpandEntityReferences(false);
            Document doc = dbf.newDocumentBuilder().parse(new ByteArrayInputStream(clean.getBytes(StandardCharsets.UTF_8)));
            NodeList nodes = doc.getElementsByTagName("node");
            Pattern boundsPat = Pattern.compile("\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]");
            List<UiElement> out = new ArrayList<>();
            int refIdx = 1;
            for (int i = 0; i < nodes.getLength() && out.size() < 120; i++) {
                if (!(nodes.item(i) instanceof Element el)) continue;
                boolean clickable = "true".equals(el.getAttribute("clickable"));
                boolean editable = el.getAttribute("class").contains("EditText")
                        || "true".equals(el.getAttribute("focusable")) && el.getAttribute("class").contains("Text");
                boolean scrollable = "true".equals(el.getAttribute("scrollable"));
                String text = el.getAttribute("text").trim();
                String desc = el.getAttribute("content-desc").trim();
                if (!clickable && !editable && !scrollable && text.isEmpty() && desc.isEmpty()) continue;

                Matcher m = boundsPat.matcher(el.getAttribute("bounds"));
                if (!m.matches()) continue;
                int x1 = Integer.parseInt(m.group(1));
                int y1 = Integer.parseInt(m.group(2));
                int x2 = Integer.parseInt(m.group(3));
                int y2 = Integer.parseInt(m.group(4));
                if (x2 <= x1 || y2 <= y1) continue;

                String cls = el.getAttribute("class");
                int dot = cls.lastIndexOf('.');
                String shortRole = dot >= 0 ? cls.substring(dot + 1) : cls;
                out.add(new UiElement(
                        "@e" + (refIdx++), shortRole, text, desc, x1, y1, x2, y2,
                        clickable, editable, scrollable));
            }
            return List.copyOf(out);
        } catch (Exception e) {
            throw new IOException("Failed to parse Android UI hierarchy XML: " + e.getMessage(), e);
        }
    }

    static PhoneBackend createDefault() {
        String portalUrl = System.getProperty("kompile.phone.portalUrl");
        if (portalUrl == null || portalUrl.isBlank()) portalUrl = System.getenv("KOMPILE_PHONE_PORTAL_URL");
        if (portalUrl != null && !portalUrl.isBlank()) {
            String token = System.getProperty("kompile.phone.portalToken");
            if (token == null || token.isBlank()) token = System.getenv("KOMPILE_PHONE_PORTAL_TOKEN");
            return new PortalHttpPhoneBackend(portalUrl.trim(), token);
        }
        String serial = System.getProperty("kompile.phone.adbSerial");
        if (serial == null || serial.isBlank()) serial = System.getenv("KOMPILE_PHONE_ADB_SERIAL");
        return new AdbPhoneBackend(serial);
    }

    /** Direct Android Debug Bridge backend for USB / Wireless Debugging phones & emulators. */
    final class AdbPhoneBackend implements PhoneBackend {
        private static final Pattern WM_SIZE = Pattern.compile("(\\d+)x(\\d+)");
        private final String serial;

        public AdbPhoneBackend(String serial) {
            this.serial = (serial == null || serial.isBlank()) ? null : serial.trim();
        }

        @Override
        public BackendStatus status() {
            try {
                String devices = runAdbText(List.of("devices"), 5);
                String activeSerial = serial;
                if (activeSerial == null) {
                    for (String line : devices.split("\\R")) {
                        String t = line.trim();
                        if (t.endsWith("\tdevice") || t.contains("\tdevice")) {
                            activeSerial = t.split("\\s+")[0];
                            break;
                        }
                    }
                }
                if (activeSerial == null) {
                    return new BackendStatus(false, "adb", "", 0, 0,
                            "No connected Android device/emulator found via `adb devices`.");
                }
                String sizeOut = runDeviceShellText(activeSerial, List.of("wm", "size"), 5);
                int w = 0, h = 0;
                Matcher m = WM_SIZE.matcher(sizeOut);
                while (m.find()) {
                    w = Integer.parseInt(m.group(1));
                    h = Integer.parseInt(m.group(2));
                }
                return new BackendStatus(true, "adb", activeSerial, w, h,
                        "ADB device " + activeSerial + (w > 0 ? " (" + w + "x" + h + ")" : ""));
            } catch (Exception e) {
                return new BackendStatus(false, "adb", serial == null ? "" : serial, 0, 0,
                        "ADB unavailable: " + e.getMessage());
            }
        }

        @Override
        public byte[] captureScreenshot() throws IOException {
            List<String> cmd = adbPrefix();
            cmd.addAll(List.of("exec-out", "screencap", "-p"));
            byte[] png = runBytes(cmd, 15);
            if (png.length < 32) throw new IOException("Empty screenshot from adb screencap");
            return png;
        }

        @Override
        public List<UiElement> dumpUiTree() throws IOException {
            String xml = runDeviceShellText(serial, List.of("uiautomator", "dump", "/dev/tty"), 15);
            return parseAndroidHierarchyXml(xml);
        }

        @Override
        public void tap(int x, int y) throws IOException {
            runDeviceShellText(serial, List.of("input", "tap", Integer.toString(x), Integer.toString(y)), 10);
        }

        @Override
        public void longPress(int x, int y, int durationMs) throws IOException {
            int ms = Math.max(300, Math.min(durationMs, 5000));
            runDeviceShellText(serial, List.of("input", "swipe",
                    Integer.toString(x), Integer.toString(y),
                    Integer.toString(x), Integer.toString(y),
                    Integer.toString(ms)), 10);
        }

        @Override
        public void swipe(int sx, int sy, int ex, int ey, int durationMs) throws IOException {
            int ms = Math.max(100, Math.min(durationMs, 5000));
            runDeviceShellText(serial, List.of("input", "swipe",
                    Integer.toString(sx), Integer.toString(sy),
                    Integer.toString(ex), Integer.toString(ey),
                    Integer.toString(ms)), 10);
        }

        @Override
        public void typeText(String text) throws IOException {
            if (text == null || text.isEmpty()) return;
            boolean pureAsciiSimple = text.chars().allMatch(c -> c >= 0x20 && c <= 0x7E
                    && c != '"' && c != '\'' && c != '\\' && c != '$' && c != '`' && c != '&' && c != ';');
            if (pureAsciiSimple) {
                String escaped = text.replace(" ", "%s");
                runDeviceShellText(serial, List.of("input", "text", escaped), 10);
            } else {
                // Unicode / special chars via ADBKeyBoard IME broadcast (base64-safe)
                String b64 = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
                runDeviceShellText(serial, List.of("am", "broadcast", "-a", "ADB_INPUT_B64", "--es", "msg", b64), 10);
            }
        }

        @Override
        public void pressKey(String keyName) throws IOException {
            String code = mapAndroidKeycode(keyName);
            runDeviceShellText(serial, List.of("input", "keyevent", code), 10);
        }

        @Override
        public void openApp(String packageName) throws IOException {
            if (packageName == null || !packageName.matches("[A-Za-z0-9._-]{2,160}")) {
                throw new IllegalArgumentException("Invalid Android package name: " + packageName);
            }
            runDeviceShellText(serial, List.of("monkey", "-p", packageName, "-c",
                    "android.intent.category.LAUNCHER", "1"), 10);
        }

        static String resolveAdbBinary() {
            return resolveAdbBinary(
                    System.getProperty("os.name", "").toLowerCase(Locale.ROOT),
                    System.getenv(),
                    Path.of(System.getProperty("user.home", ".")));
        }

        static String resolveAdbBinary(String osLower, java.util.Map<String, String> env, Path userHome) {
            boolean windows = osLower != null && osLower.contains("win");
            String exe = windows ? "adb.exe" : "adb";

            String prop = System.getProperty("kompile.phone.adbPath");
            if (prop != null && !prop.isBlank() && Files.isRegularFile(Path.of(prop.trim()))) {
                return prop.trim();
            }
            if (env != null) {
                String envOverride = env.get("KOMPILE_PHONE_ADB_PATH");
                if (envOverride != null && !envOverride.isBlank() && Files.isRegularFile(Path.of(envOverride.trim()))) {
                    return envOverride.trim();
                }
                String pathEnv = env.get("PATH");
                if (pathEnv != null && !pathEnv.isBlank()) {
                    for (String dir : pathEnv.split(File.pathSeparator)) {
                        if (dir.isBlank()) continue;
                        Path p = Path.of(dir, exe);
                        if (Files.isRegularFile(p) && (windows || Files.isExecutable(p))) {
                            return p.toString();
                        }
                    }
                }
            }

            List<Path> sdkCandidates = new ArrayList<>();
            if (env != null) {
                for (String sdkVar : List.of("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
                    String root = env.get(sdkVar);
                    if (root != null && !root.isBlank()) {
                        sdkCandidates.add(Path.of(root.trim(), "platform-tools", exe));
                    }
                }
            }
            if (windows) {
                String localAppData = env == null ? null : env.get("LOCALAPPDATA");
                if (localAppData != null && !localAppData.isBlank()) {
                    sdkCandidates.add(Path.of(localAppData.trim(), "Android", "Sdk", "platform-tools", exe));
                }
            } else if (osLower != null && (osLower.contains("mac") || osLower.contains("darwin"))) {
                if (userHome != null) {
                    sdkCandidates.add(userHome.resolve("Library/Android/sdk/platform-tools/" + exe));
                }
                sdkCandidates.add(Path.of("/opt/homebrew/bin/adb"));
                sdkCandidates.add(Path.of("/usr/local/bin/adb"));
            } else {
                if (userHome != null) {
                    sdkCandidates.add(userHome.resolve("Android/Sdk/platform-tools/" + exe));
                }
                sdkCandidates.add(Path.of("/usr/bin/adb"));
                sdkCandidates.add(Path.of("/usr/local/bin/adb"));
            }
            for (Path candidate : sdkCandidates) {
                if (Files.isRegularFile(candidate) && (windows || Files.isExecutable(candidate))) {
                    return candidate.toString();
                }
            }
            return exe;
        }

        private List<String> adbPrefix() {
            List<String> cmd = new ArrayList<>();
            cmd.add(resolveAdbBinary());
            if (serial != null) {
                cmd.add("-s");
                cmd.add(serial);
            }
            return cmd;
        }

        private String runAdbText(List<String> args, int timeoutSec) throws IOException {
            List<String> cmd = new ArrayList<>();
            cmd.add(resolveAdbBinary());
            cmd.addAll(args);
            return new String(runBytes(cmd, timeoutSec), StandardCharsets.UTF_8);
        }

        private String runDeviceShellText(String targetSerial, List<String> shellArgs, int timeoutSec) throws IOException {
            List<String> cmd = new ArrayList<>();
            cmd.add(resolveAdbBinary());
            if (targetSerial != null && !targetSerial.isBlank()) {
                cmd.add("-s");
                cmd.add(targetSerial);
            }
            cmd.add("shell");
            cmd.addAll(shellArgs);
            return new String(runBytes(cmd, timeoutSec), StandardCharsets.UTF_8);
        }

        private static byte[] runBytes(List<String> cmd, int timeoutSec) throws IOException {
            Process proc = new ProcessBuilder(cmd).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread tOut = drain(proc.getInputStream(), out);
            Thread tErr = drain(proc.getErrorStream(), err);
            try {
                if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                    throw new IOException("ADB command timed out after " + timeoutSec + "s");
                }
                tOut.join(2000);
                tErr.join(2000);
                if (proc.exitValue() != 0) {
                    throw new IOException("ADB failed (exit " + proc.exitValue() + "): "
                            + err.toString(StandardCharsets.UTF_8).trim());
                }
                return out.toByteArray();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                proc.destroyForcibly();
                throw new IOException("Interrupted running adb", ie);
            }
        }

        private static Thread drain(InputStream in, ByteArrayOutputStream out) {
            Thread t = new Thread(() -> {
                try {
                    in.transferTo(out);
                } catch (IOException ignored) {
                }
            }, "adb-drain");
            t.setDaemon(true);
            t.start();
            return t;
        }

        static String mapAndroidKeycode(String raw) {
            if (raw == null || raw.isBlank()) return "KEYCODE_ENTER";
            String norm = raw.trim().toUpperCase(Locale.ROOT);
            if (norm.startsWith("KEYCODE_")) return norm;
            return switch (norm) {
                case "HOME" -> "KEYCODE_HOME";
                case "BACK", "ESCAPE", "ESC" -> "KEYCODE_BACK";
                case "RECENTS", "APP_SWITCH", "OVERVIEW" -> "KEYCODE_APP_SWITCH";
                case "ENTER", "RETURN" -> "KEYCODE_ENTER";
                case "TAB" -> "KEYCODE_TAB";
                case "DEL", "BACKSPACE", "DELETE" -> "KEYCODE_DEL";
                case "VOLUME_UP" -> "KEYCODE_VOLUME_UP";
                case "VOLUME_DOWN" -> "KEYCODE_VOLUME_DOWN";
                case "POWER" -> "KEYCODE_POWER";
                default -> "KEYCODE_" + norm.replace('-', '_');
            };
        }
    }

    /** Token-authenticated HTTP backend for on-device Android Accessibility Portal or iOS Portal/WDA. */
    final class PortalHttpPhoneBackend implements PhoneBackend {
        private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
        private final String baseUrl;
        private final String token;
        private final HttpClient http;

        public PortalHttpPhoneBackend(String baseUrl, String token) {
            this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            this.token = token == null ? "" : token.trim();
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        }

        @Override
        public BackendStatus status() {
            try {
                JsonNode res = getJson("/status");
                return new BackendStatus(
                        res.path("available").asBoolean(true),
                        "portal:" + res.path("platform").asText("mobile"),
                        res.path("deviceId").asText(baseUrl),
                        res.path("screenWidth").asInt(0),
                        res.path("screenHeight").asInt(0),
                        res.path("detail").asText("Connected to phone portal at " + baseUrl));
            } catch (Exception e) {
                return new BackendStatus(false, "portal", baseUrl, 0, 0,
                        "Phone portal unreachable at " + baseUrl + ": " + e.getMessage());
            }
        }

        @Override
        public byte[] captureScreenshot() throws IOException {
            JsonNode res = getJson("/screenshot");
            String b64 = res.path("base64").asText(res.path("dataUrl").asText(""));
            int comma = b64.indexOf(',');
            if (comma > 0) b64 = b64.substring(comma + 1);
            if (b64.isBlank()) throw new IOException("Phone portal returned empty screenshot");
            return Base64.getDecoder().decode(b64.strip());
        }

        @Override
        public List<UiElement> dumpUiTree() throws IOException {
            JsonNode res = getJson("/tree");
            List<UiElement> out = new ArrayList<>();
            JsonNode elements = res.path("elements");
            if (elements.isArray()) {
                int idx = 1;
                for (JsonNode el : elements) {
                    out.add(new UiElement(
                            el.path("ref").asText("@e" + (idx++)),
                            el.path("role").asText("View"),
                            el.path("text").asText(""),
                            el.path("contentDesc").asText(""),
                            el.path("x1").asInt(0), el.path("y1").asInt(0),
                            el.path("x2").asInt(0), el.path("y2").asInt(0),
                            el.path("clickable").asBoolean(false),
                            el.path("editable").asBoolean(false),
                            el.path("scrollable").asBoolean(false)));
                }
            }
            return List.copyOf(out);
        }

        @Override
        public void tap(int x, int y) throws IOException {
            postJson("/action", MAPPER.createObjectNode().put("action", "tap").put("x", x).put("y", y));
        }

        @Override
        public void longPress(int x, int y, int durationMs) throws IOException {
            postJson("/action", MAPPER.createObjectNode()
                    .put("action", "long_press").put("x", x).put("y", y).put("durationMs", durationMs));
        }

        @Override
        public void swipe(int sx, int sy, int ex, int ey, int durationMs) throws IOException {
            postJson("/action", MAPPER.createObjectNode()
                    .put("action", "swipe").put("x", sx).put("y", sy)
                    .put("end_x", ex).put("end_y", ey).put("durationMs", durationMs));
        }

        @Override
        public void typeText(String text) throws IOException {
            postJson("/action", MAPPER.createObjectNode().put("action", "type").put("text", text));
        }

        @Override
        public void pressKey(String keyName) throws IOException {
            postJson("/action", MAPPER.createObjectNode().put("action", "key").put("key", keyName));
        }

        @Override
        public void openApp(String packageName) throws IOException {
            postJson("/action", MAPPER.createObjectNode().put("action", "open_app").put("package", packageName));
        }

        private JsonNode getJson(String path) throws IOException {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(15))
                    .GET();
            if (!token.isEmpty()) b.header("Authorization", "Bearer " + token);
            return send(b.build());
        }

        private JsonNode postJson(String path, ObjectNode body) throws IOException {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
            if (!token.isEmpty()) b.header("Authorization", "Bearer " + token);
            return send(b.build());
        }

        private JsonNode send(HttpRequest req) throws IOException {
            try {
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("Phone portal HTTP " + resp.statusCode() + ": " + resp.body());
                }
                return MAPPER.readTree(resp.body());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted calling phone portal", ie);
            }
        }
    }
}
