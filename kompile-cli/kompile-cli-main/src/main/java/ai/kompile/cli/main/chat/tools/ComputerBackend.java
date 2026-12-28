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

import javax.imageio.ImageIO;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Pluggable desktop execution backend for {@link ComputerTool}.
 *
 * <p>Ships with three built-in implementations (zero external SDK or shell-script installs):
 * <ul>
 *   <li>{@link DockerDesktopBackend}: isolated X11/Xvfb container via {@code docker exec}
 *       when {@code KOMPILE_COMPUTER_SANDBOX_CONTAINER} is set (recommended default for safety).</li>
 *   <li>{@link NativeOsDesktopBackend}: OS-native desktop driver (macOS {@code screencapture} + JXA
 *       CoreGraphics, Windows PowerShell Win32, Linux Wayland {@code grim}+{@code ydotool},
 *       Linux X11 {@code xdotool}+{@code import}/{@code maim}/{@code scrot}/{@code gnome-screenshot}).
 *       Works without {@code java.awt.Robot}, including inside {@code -Djava.awt.headless=true}
 *       GraalVM native images.</li>
 *   <li>{@link LocalRobotBackend}: JVM fallback via {@link Robot} when running on a non-headless
 *       JVM on Linux X11 without native CLI tools installed (explicitly gated behind
 *       {@code PermissionService} {@code "computer" = ASK} and guarded by stuck-key/button release).</li>
 * </ul>
 * </p>
 */
public interface ComputerBackend {

    enum MouseButton {
        LEFT, RIGHT, MIDDLE;

        public static MouseButton parse(String raw) {
            if (raw == null) return LEFT;
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "right" -> RIGHT;
                case "middle" -> MIDDLE;
                default -> LEFT;
            };
        }
    }

    record BackendStatus(boolean available, String backendName, int screenWidth, int screenHeight, String detail) {}

    BackendStatus status();

    byte[] captureScreenshot() throws IOException;

    void moveMouse(int x, int y) throws IOException;

    void click(int x, int y, MouseButton button, int clickCount) throws IOException;

    void drag(int startX, int startY, int endX, int endY) throws IOException;

    void scroll(int x, int y, int deltaX, int deltaY) throws IOException;

    void typeText(String text) throws IOException;

    void pressKey(String keySpec) throws IOException;

    /** Release any held modifier keys or mouse buttons on error, abort, or shutdown. */
    void releaseAllInputs();

    /**
     * Select desktop backend in priority order:
     * <ol>
     *   <li>Sandboxed Docker X11 container when {@code KOMPILE_COMPUTER_SANDBOX_CONTAINER} is set.</li>
     *   <li>Explicit override {@code KOMPILE_COMPUTER_BACKEND=robot|native}.</li>
     *   <li>{@link NativeOsDesktopBackend} when native OS drivers are available (macOS, Windows,
     *       Linux Wayland, Linux X11) — works inside {@code -Djava.awt.headless=true} native images.</li>
     *   <li>{@link LocalRobotBackend} fallback on non-headless JVMs.</li>
     * </ol>
     */
    static ComputerBackend createDefault() {
        String container = System.getProperty("kompile.computer.sandboxContainer");
        if (container == null || container.isBlank()) {
            container = System.getenv("KOMPILE_COMPUTER_SANDBOX_CONTAINER");
        }
        if (container != null && !container.isBlank()) {
            String display = System.getProperty("kompile.computer.sandboxDisplay",
                    System.getenv().getOrDefault("KOMPILE_COMPUTER_SANDBOX_DISPLAY", ":99"));
            return new DockerDesktopBackend(container.trim(), display.trim());
        }
        String override = System.getProperty("kompile.computer.backend");
        if (override == null || override.isBlank()) {
            override = System.getenv("KOMPILE_COMPUTER_BACKEND");
        }
        if ("robot".equalsIgnoreCase(override)) {
            return new LocalRobotBackend();
        }
        NativeOsDesktopBackend nativeBackend = NativeOsDesktopBackend.createIfAvailable("native".equalsIgnoreCase(override));
        if (nativeBackend != null) {
            return nativeBackend;
        }
        return new LocalRobotBackend();
    }

    // ── Local Cross-Platform java.awt.Robot Backend ───────────────────────

    final class LocalRobotBackend implements ComputerBackend {
        private volatile Robot robot;
        private final Set<Integer> heldButtons = ConcurrentHashMap.newKeySet();
        private final Set<Integer> heldKeys = ConcurrentHashMap.newKeySet();
        private volatile boolean shutdownHookRegistered;

        private synchronized Robot ensureRobot() throws IOException {
            if (GraphicsEnvironment.isHeadless()) {
                throw new IOException("Desktop control unavailable: JVM is running in headless mode. "
                        + "Set KOMPILE_COMPUTER_SANDBOX_CONTAINER to target a sandboxed X11 desktop container, "
                        + "or attach an MCP desktop driver (e.g. cua-driver mcp).");
            }
            if (robot == null) {
                try {
                    robot = new Robot();
                    robot.setAutoDelay(15);
                    if (!shutdownHookRegistered) {
                        shutdownHookRegistered = true;
                        Runtime.getRuntime().addShutdownHook(new Thread(this::releaseAllInputs, "kompile-computer-cleanup"));
                    }
                } catch (Exception e) {
                    throw new IOException("Could not initialize native desktop Robot: " + e.getMessage(), e);
                }
            }
            return robot;
        }

        @Override
        public BackendStatus status() {
            if (GraphicsEnvironment.isHeadless()) {
                return new BackendStatus(false, "local-robot", 0, 0,
                        "Headless JVM — install xdotool + scrot/imagemagick (X11) or grim + ydotool (Wayland), "
                                + "or set KOMPILE_COMPUTER_SANDBOX_CONTAINER");
            }
            var dim = Toolkit.getDefaultToolkit().getScreenSize();
            String sessionType = System.getenv("XDG_SESSION_TYPE");
            String note = "wayland".equalsIgnoreCase(sessionType)
                    ? " (Wayland session detected — Robot may only see XWayland windows; install grim + ydotool for native Wayland)"
                    : "";
            return new BackendStatus(true, "local-robot", dim.width, dim.height,
                    "Native desktop ready (" + dim.width + "x" + dim.height + ")" + note);
        }

        @Override
        public byte[] captureScreenshot() throws IOException {
            Robot r = ensureRobot();
            var dim = Toolkit.getDefaultToolkit().getScreenSize();
            BufferedImage shot = r.createScreenCapture(new Rectangle(0, 0, dim.width, dim.height));
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ImageIO.write(shot, "png", baos);
            return baos.toByteArray();
        }

        @Override
        public void moveMouse(int x, int y) throws IOException {
            ensureRobot().mouseMove(x, y);
        }

        @Override
        public void click(int x, int y, MouseButton button, int clickCount) throws IOException {
            Robot r = ensureRobot();
            int mask = toMask(button);
            r.mouseMove(x, y);
            try {
                for (int i = 0; i < Math.max(1, clickCount); i++) {
                    heldButtons.add(mask);
                    r.mousePress(mask);
                    r.mouseRelease(mask);
                    heldButtons.remove(mask);
                }
            } finally {
                releaseHeldButtons(r);
            }
        }

        @Override
        public void drag(int startX, int startY, int endX, int endY) throws IOException {
            Robot r = ensureRobot();
            int mask = InputEvent.BUTTON1_DOWN_MASK;
            r.mouseMove(startX, startY);
            try {
                heldButtons.add(mask);
                r.mousePress(mask);
                int steps = 12;
                for (int i = 1; i <= steps; i++) {
                    int nx = startX + (endX - startX) * i / steps;
                    int ny = startY + (endY - startY) * i / steps;
                    r.mouseMove(nx, ny);
                }
                r.mouseRelease(mask);
                heldButtons.remove(mask);
            } finally {
                releaseHeldButtons(r);
            }
        }

        @Override
        public void scroll(int x, int y, int deltaX, int deltaY) throws IOException {
            Robot r = ensureRobot();
            r.mouseMove(x, y);
            int notches = (int) Math.round(deltaY / 100.0);
            if (notches == 0 && deltaY != 0) notches = deltaY > 0 ? 1 : -1;
            if (notches != 0) {
                r.mouseWheel(notches);
            }
        }

        @Override
        public void typeText(String text) throws IOException {
            Robot r = ensureRobot();
            for (int i = 0; i < text.length(); i++) {
                typeChar(r, text.charAt(i));
            }
        }

        @Override
        public void pressKey(String keySpec) throws IOException {
            Robot r = ensureRobot();
            String[] parts = keySpec.split("\\+");
            List<Integer> codes = new ArrayList<>();
            for (String part : parts) {
                int code = mapKeyCode(part.trim());
                if (code == KeyEvent.VK_UNDEFINED) {
                    throw new IOException("Unsupported key token: " + part);
                }
                codes.add(code);
            }
            try {
                for (int code : codes) {
                    heldKeys.add(code);
                    r.keyPress(code);
                }
                for (int i = codes.size() - 1; i >= 0; i--) {
                    int code = codes.get(i);
                    r.keyRelease(code);
                    heldKeys.remove(code);
                }
            } finally {
                releaseHeldKeys(r);
            }
        }

        @Override
        public void releaseAllInputs() {
            Robot r = this.robot;
            if (r == null) return;
            releaseHeldButtons(r);
            releaseHeldKeys(r);
        }

        private void releaseHeldButtons(Robot r) {
            for (Integer mask : new ArrayList<>(heldButtons)) {
                try {
                    r.mouseRelease(mask);
                } catch (Exception ignored) {
                } finally {
                    heldButtons.remove(mask);
                }
            }
        }

        private void releaseHeldKeys(Robot r) {
            for (Integer code : new ArrayList<>(heldKeys)) {
                try {
                    r.keyRelease(code);
                } catch (Exception ignored) {
                } finally {
                    heldKeys.remove(code);
                }
            }
        }

        private static int toMask(MouseButton button) {
            return switch (button) {
                case RIGHT -> InputEvent.BUTTON3_DOWN_MASK;
                case MIDDLE -> InputEvent.BUTTON2_DOWN_MASK;
                case LEFT -> InputEvent.BUTTON1_DOWN_MASK;
            };
        }

        private void typeChar(Robot r, char ch) throws IOException {
            if (ch == '\n') {
                pressKey("Enter");
                return;
            }
            if (ch == '\t') {
                pressKey("Tab");
                return;
            }
            boolean shift = Character.isUpperCase(ch) || "~!@#$%^&*()_+{}|:\"<>?".indexOf(ch) >= 0;
            int code = KeyEvent.getExtendedKeyCodeForChar(ch);
            if (code == KeyEvent.VK_UNDEFINED) return;
            try {
                if (shift) {
                    heldKeys.add(KeyEvent.VK_SHIFT);
                    r.keyPress(KeyEvent.VK_SHIFT);
                }
                heldKeys.add(code);
                r.keyPress(code);
                r.keyRelease(code);
                heldKeys.remove(code);
            } finally {
                if (shift) {
                    r.keyRelease(KeyEvent.VK_SHIFT);
                    heldKeys.remove(KeyEvent.VK_SHIFT);
                }
            }
        }

        static int mapKeyCode(String token) {
            String k = token.toLowerCase(Locale.ROOT);
            return switch (k) {
                case "ctrl", "control" -> KeyEvent.VK_CONTROL;
                case "shift" -> KeyEvent.VK_SHIFT;
                case "alt", "option" -> KeyEvent.VK_ALT;
                case "meta", "cmd", "command", "super" -> KeyEvent.VK_META;
                case "enter", "return" -> KeyEvent.VK_ENTER;
                case "tab" -> KeyEvent.VK_TAB;
                case "esc", "escape" -> KeyEvent.VK_ESCAPE;
                case "backspace", "bs" -> KeyEvent.VK_BACK_SPACE;
                case "delete", "del" -> KeyEvent.VK_DELETE;
                case "space" -> KeyEvent.VK_SPACE;
                case "up", "arrowup" -> KeyEvent.VK_UP;
                case "down", "arrowdown" -> KeyEvent.VK_DOWN;
                case "left", "arrowleft" -> KeyEvent.VK_LEFT;
                case "right", "arrowright" -> KeyEvent.VK_RIGHT;
                case "home" -> KeyEvent.VK_HOME;
                case "end" -> KeyEvent.VK_END;
                case "pageup", "page_up" -> KeyEvent.VK_PAGE_UP;
                case "pagedown", "page_down" -> KeyEvent.VK_PAGE_DOWN;
                default -> token.length() == 1 ? KeyEvent.getExtendedKeyCodeForChar(token.charAt(0)) : KeyEvent.VK_UNDEFINED;
            };
        }
    }

    // ── Sandboxed Docker X11/Xvfb Container Backend ───────────────────────

    final class DockerDesktopBackend implements ComputerBackend {
        private final String containerId;
        private final String display;

        public DockerDesktopBackend(String containerId, String display) {
            this.containerId = containerId;
            this.display = (display == null || display.isBlank()) ? ":99" : display;
        }

        @Override
        public BackendStatus status() {
            try {
                String out = runDockerText("xdotool", "getdisplaygeometry");
                String[] parts = out.trim().split("\\s+");
                int w = parts.length >= 2 ? Integer.parseInt(parts[0]) : 0;
                int h = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
                return new BackendStatus(true, "docker-x11:" + containerId, w, h,
                        "Sandboxed X11 container '" + containerId + "' (" + w + "x" + h + ", DISPLAY=" + display + ")");
            } catch (Exception e) {
                return new BackendStatus(false, "docker-x11:" + containerId, 0, 0,
                        "Sandboxed container '" + containerId + "' unreachable: " + e.getMessage());
            }
        }

        @Override
        public byte[] captureScreenshot() throws IOException {
            return runDockerBytes("import", "-window", "root", "png:-");
        }

        @Override
        public void moveMouse(int x, int y) throws IOException {
            runDockerText("xdotool", "mousemove", "--sync", String.valueOf(x), String.valueOf(y));
        }

        @Override
        public void click(int x, int y, MouseButton button, int clickCount) throws IOException {
            String btn = switch (button) {
                case RIGHT -> "3";
                case MIDDLE -> "2";
                case LEFT -> "1";
            };
            runDockerText("xdotool", "mousemove", "--sync", String.valueOf(x), String.valueOf(y),
                    "click", "--repeat", String.valueOf(Math.max(1, clickCount)), btn);
        }

        @Override
        public void drag(int startX, int startY, int endX, int endY) throws IOException {
            runDockerText("xdotool", "mousemove", "--sync", String.valueOf(startX), String.valueOf(startY),
                    "mousedown", "1", "mousemove", "--sync", String.valueOf(endX), String.valueOf(endY), "mouseup", "1");
        }

        @Override
        public void scroll(int x, int y, int deltaX, int deltaY) throws IOException {
            String btn = deltaY >= 0 ? "5" : "4";
            int clicks = Math.max(1, Math.min(20, (int) Math.round(Math.abs(deltaY) / 100.0)));
            runDockerText("xdotool", "mousemove", "--sync", String.valueOf(x), String.valueOf(y),
                    "click", "--repeat", String.valueOf(clicks), btn);
        }

        @Override
        public void typeText(String text) throws IOException {
            runDockerText("xdotool", "type", "--clearmodifiers", "--delay", "12", "--", text);
        }

        @Override
        public void pressKey(String keySpec) throws IOException {
            runDockerText("xdotool", "key", "--clearmodifiers", NativeOsDesktopBackend.mapXdotoolKey(keySpec));
        }

        @Override
        public void releaseAllInputs() {
            try {
                runDockerText("xdotool", "mouseup", "1", "mouseup", "2", "mouseup", "3",
                        "keyup", "Shift_L", "Control_L", "Alt_L", "Super_L");
            } catch (Exception ignored) {
            }
        }

        private String runDockerText(String... innerCmd) throws IOException {
            return new String(runDockerBytes(innerCmd), StandardCharsets.UTF_8);
        }

        private byte[] runDockerBytes(String... innerCmd) throws IOException {
            List<String> cmd = new ArrayList<>();
            cmd.add("docker");
            cmd.add("exec");
            cmd.add("-e");
            cmd.add("DISPLAY=" + display);
            cmd.add(containerId);
            cmd.addAll(List.of(innerCmd));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            Process proc = pb.start();
            try {
                byte[] stdout = proc.getInputStream().readAllBytes();
                byte[] stderr = proc.getErrorStream().readAllBytes();
                if (!proc.waitFor(20, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                    throw new IOException("docker exec timed out");
                }
                if (proc.exitValue() != 0) {
                    throw new IOException("docker exec failed (" + proc.exitValue() + "): "
                            + new String(stderr, StandardCharsets.UTF_8).trim());
                }
                return stdout;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                proc.destroyForcibly();
                throw new IOException("Interrupted executing in sandbox container", e);
            }
        }
    }

    // ── Zero-AWT Native OS Desktop Backend (GraalVM AOT & Wayland safe) ──

    /**
     * Native OS desktop driver that avoids {@code java.awt.Robot} entirely so it works inside
     * {@code -Djava.awt.headless=true} GraalVM native images and on Wayland/macOS/Windows hosts.
     */
    final class NativeOsDesktopBackend implements ComputerBackend {

        enum OsDriver {
            MACOS,
            WINDOWS,
            LINUX_WAYLAND,
            LINUX_X11,
            UNAVAILABLE
        }

        private final OsDriver driver;
        private final String x11ScreenshotTool; // import | maim | scrot | gnome-screenshot | null
        private final boolean hasWtype;
        private final String unavailableReason;
        private volatile int lastScreenshotWidth;
        private volatile int lastScreenshotHeight;
        private volatile int macLogicalWidth;
        private volatile int macLogicalHeight;

        NativeOsDesktopBackend(OsDriver driver, String x11ScreenshotTool, boolean hasWtype, String unavailableReason) {
            this.driver = driver;
            this.x11ScreenshotTool = x11ScreenshotTool;
            this.hasWtype = hasWtype;
            this.unavailableReason = unavailableReason;
        }

        /**
         * Returns a {@link NativeOsDesktopBackend} when native OS drivers are available (or when
         * forced / running headless on a graphical Linux session so actionable diagnostics surface
         * instead of a generic {@code HeadlessException}). Returns {@code null} when a non-headless
         * JVM should fall back to {@link LocalRobotBackend}.
         */
        static NativeOsDesktopBackend createIfAvailable(boolean forced) {
            String osName = System.getProperty("os.name", "");
            Map<String, String> env = System.getenv();
            Predicate<String> hasBin = NativeOsDesktopBackend::hasBinaryOnPath;
            OsDriver detected = detectDriver(osName, env, hasBin);
            if (detected == OsDriver.MACOS || detected == OsDriver.WINDOWS) {
                return new NativeOsDesktopBackend(detected, null, false, null);
            }
            if (detected == OsDriver.LINUX_WAYLAND) {
                return new NativeOsDesktopBackend(detected, null, hasBin.test("wtype"), null);
            }
            if (detected == OsDriver.LINUX_X11) {
                return new NativeOsDesktopBackend(detected, pickX11ScreenshotTool(hasBin), false, null);
            }
            // If we are on a headless JVM/native-image (where LocalRobotBackend cannot work) or
            // native mode was explicitly requested, surface a clear OS-specific install diagnostic.
            boolean headless = GraphicsEnvironment.isHeadless();
            String display = env.get("DISPLAY");
            String wayland = env.get("WAYLAND_DISPLAY");
            String sessionType = env.get("XDG_SESSION_TYPE");
            boolean hasGraphicalSession = (display != null && !display.isBlank())
                    || (wayland != null && !wayland.isBlank())
                    || "wayland".equalsIgnoreCase(sessionType)
                    || "x11".equalsIgnoreCase(sessionType);
            if (forced || (headless && hasGraphicalSession)) {
                String reason = buildUnavailableReason(osName, env, hasBin);
                return new NativeOsDesktopBackend(OsDriver.UNAVAILABLE, null, false, reason);
            }
            return null;
        }

        static OsDriver detectDriver(String osName, Map<String, String> env, Predicate<String> hasBin) {
            String osLower = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
            if (osLower.contains("mac") || osLower.contains("darwin")) {
                return hasBin.test("screencapture") && hasBin.test("osascript")
                        ? OsDriver.MACOS : OsDriver.UNAVAILABLE;
            }
            if (osLower.contains("win")) {
                return OsDriver.WINDOWS;
            }
            String waylandDisplay = env == null ? null : env.get("WAYLAND_DISPLAY");
            String xdgSession = env == null ? null : env.get("XDG_SESSION_TYPE");
            String xDisplay = env == null ? null : env.get("DISPLAY");
            boolean isWayland = (waylandDisplay != null && !waylandDisplay.isBlank())
                    || "wayland".equalsIgnoreCase(xdgSession);
            if (isWayland && hasBin.test("grim") && hasBin.test("ydotool")) {
                return OsDriver.LINUX_WAYLAND;
            }
            if (xDisplay != null && !xDisplay.isBlank()
                    && hasBin.test("xdotool")
                    && pickX11ScreenshotTool(hasBin) != null) {
                return OsDriver.LINUX_X11;
            }
            return OsDriver.UNAVAILABLE;
        }

        static String pickX11ScreenshotTool(Predicate<String> hasBin) {
            for (String tool : List.of("import", "maim", "scrot", "gnome-screenshot")) {
                if (hasBin.test(tool)) return tool;
            }
            return null;
        }

        private static String buildUnavailableReason(String osName, Map<String, String> env, Predicate<String> hasBin) {
            String wayland = env == null ? null : env.get("WAYLAND_DISPLAY");
            String xdg = env == null ? null : env.get("XDG_SESSION_TYPE");
            boolean isWayland = (wayland != null && !wayland.isBlank()) || "wayland".equalsIgnoreCase(xdg);
            if (isWayland) {
                List<String> missing = new ArrayList<>();
                if (!hasBin.test("grim")) missing.add("grim");
                if (!hasBin.test("ydotool")) missing.add("ydotool");
                return "Linux Wayland desktop detected, but missing native tools: " + String.join(", ", missing)
                        + ". Install them (e.g. `sudo apt install grim ydotool wtype`) or set KOMPILE_COMPUTER_SANDBOX_CONTAINER.";
            }
            List<String> missing = new ArrayList<>();
            if (!hasBin.test("xdotool")) missing.add("xdotool");
            if (pickX11ScreenshotTool(hasBin) == null) missing.add("scrot (or imagemagick/maim/gnome-screenshot)");
            return "Linux X11 desktop detected (DISPLAY=" + (env == null ? "" : env.getOrDefault("DISPLAY", ""))
                    + "), but missing native tools: " + String.join(", ", missing)
                    + ". Install them (e.g. `sudo apt install xdotool scrot`) or set KOMPILE_COMPUTER_SANDBOX_CONTAINER.";
        }

        OsDriver driver() {
            return driver;
        }

        @Override
        public BackendStatus status() {
            return switch (driver) {
                case MACOS -> macStatus();
                case WINDOWS -> windowsStatus();
                case LINUX_WAYLAND -> new BackendStatus(true, "native-wayland",
                        lastScreenshotWidth, lastScreenshotHeight,
                        "Native Linux Wayland desktop ready (grim + ydotool" + (hasWtype ? " + wtype" : "") + ")");
                case LINUX_X11 -> x11Status();
                case UNAVAILABLE -> new BackendStatus(false, "native-unavailable", 0, 0,
                        unavailableReason != null ? unavailableReason
                                : "Native desktop driver unavailable; set KOMPILE_COMPUTER_SANDBOX_CONTAINER.");
            };
        }

        @Override
        public byte[] captureScreenshot() throws IOException {
            byte[] png = switch (driver) {
                case MACOS -> macCaptureScreenshot();
                case WINDOWS -> windowsCaptureScreenshot();
                case LINUX_WAYLAND -> runBytes(List.of("grim", "-"), Map.of(), 15);
                case LINUX_X11 -> x11CaptureScreenshot();
                case UNAVAILABLE -> throw new IOException(unavailableReason != null ? unavailableReason
                        : "Native desktop driver unavailable.");
            };
            int[] dims = readPngDimensions(png);
            if (dims != null) {
                lastScreenshotWidth = dims[0];
                lastScreenshotHeight = dims[1];
            }
            return png;
        }

        @Override
        public void moveMouse(int x, int y) throws IOException {
            switch (driver) {
                case MACOS -> {
                    int[] pt = toMacLogicalPoint(x, y);
                    runMacJxa("ObjC.import('CoreGraphics');"
                            + "var p = $.CGPointMake(" + pt[0] + "," + pt[1] + ");"
                            + "var ev = $.CGEventCreateMouseEvent(null, $.kCGEventMouseMoved, p, $.kCGMouseButtonLeft);"
                            + "$.CGEventPost($.kCGHIDEventTap, ev);", Map.of());
                }
                case WINDOWS -> runPowerShell(WIN32_PREAMBLE + "[KWin32]::SetCursorPos(" + x + "," + y + ") | Out-Null;", Map.of());
                case LINUX_WAYLAND -> runText(List.of("ydotool", "mousemove", "--absolute",
                        "-x", String.valueOf(x), "-y", String.valueOf(y)), Map.of(), 10);
                case LINUX_X11 -> runText(List.of("xdotool", "mousemove", "--sync",
                        String.valueOf(x), String.valueOf(y)), Map.of(), 10);
                case UNAVAILABLE -> throw new IOException(unavailableReason);
            }
        }

        @Override
        public void click(int x, int y, MouseButton button, int clickCount) throws IOException {
            int count = Math.max(1, clickCount);
            switch (driver) {
                case MACOS -> {
                    int[] pt = toMacLogicalPoint(x, y);
                    runMacJxa(buildMacOsJxaClickScript(pt[0], pt[1], button, count), Map.of());
                }
                case WINDOWS -> runPowerShell(buildWindowsClickScript(x, y, button, count), Map.of());
                case LINUX_WAYLAND -> {
                    String btnHex = switch (button) {
                        case RIGHT -> "0xC1";
                        case MIDDLE -> "0xC2";
                        case LEFT -> "0xC0";
                    };
                    runText(List.of("ydotool", "mousemove", "--absolute",
                            "-x", String.valueOf(x), "-y", String.valueOf(y)), Map.of(), 10);
                    runText(List.of("ydotool", "click", "--repeat", String.valueOf(count), btnHex), Map.of(), 10);
                }
                case LINUX_X11 -> {
                    String btn = switch (button) {
                        case RIGHT -> "3";
                        case MIDDLE -> "2";
                        case LEFT -> "1";
                    };
                    runText(List.of("xdotool", "mousemove", "--sync", String.valueOf(x), String.valueOf(y),
                            "click", "--repeat", String.valueOf(count), btn), Map.of(), 10);
                }
                case UNAVAILABLE -> throw new IOException(unavailableReason);
            }
        }

        @Override
        public void drag(int startX, int startY, int endX, int endY) throws IOException {
            switch (driver) {
                case MACOS -> {
                    int[] p1 = toMacLogicalPoint(startX, startY);
                    int[] p2 = toMacLogicalPoint(endX, endY);
                    runMacJxa("ObjC.import('CoreGraphics');"
                            + "var p1=$.CGPointMake(" + p1[0] + "," + p1[1] + ");"
                            + "var p2=$.CGPointMake(" + p2[0] + "," + p2[1] + ");"
                            + "$.CGEventPost($.kCGHIDEventTap, $.CGEventCreateMouseEvent(null, $.kCGEventLeftMouseDown, p1, $.kCGMouseButtonLeft));"
                            + "for (var i=1;i<=10;i++){"
                            + "  var px=" + p1[0] + "+(" + (p2[0] - p1[0]) + "*i/10);"
                            + "  var py=" + p1[1] + "+(" + (p2[1] - p1[1]) + "*i/10);"
                            + "  $.CGEventPost($.kCGHIDEventTap, $.CGEventCreateMouseEvent(null, $.kCGEventLeftMouseDragged, $.CGPointMake(px,py), $.kCGMouseButtonLeft));"
                            + "  delay(0.015);"
                            + "}"
                            + "$.CGEventPost($.kCGHIDEventTap, $.CGEventCreateMouseEvent(null, $.kCGEventLeftMouseUp, p2, $.kCGMouseButtonLeft));",
                            Map.of());
                }
                case WINDOWS -> runPowerShell(WIN32_PREAMBLE
                        + "[KWin32]::SetCursorPos(" + startX + "," + startY + ") | Out-Null;"
                        + "[KWin32]::mouse_event(0x0002,0,0,0,0);"
                        + "for($i=1;$i -le 10;$i++){"
                        + "  [KWin32]::SetCursorPos([int](" + startX + "+(" + (endX - startX) + "*$i/10)),[int](" + startY + "+(" + (endY - startY) + "*$i/10))) | Out-Null;"
                        + "  Start-Sleep -Milliseconds 15;"
                        + "}"
                        + "[KWin32]::mouse_event(0x0004,0,0,0,0);", Map.of());
                case LINUX_WAYLAND -> {
                    runText(List.of("ydotool", "mousemove", "--absolute",
                            "-x", String.valueOf(startX), "-y", String.valueOf(startY)), Map.of(), 10);
                    runText(List.of("ydotool", "click", "0x40"), Map.of(), 10);
                    runText(List.of("ydotool", "mousemove", "--absolute",
                            "-x", String.valueOf(endX), "-y", String.valueOf(endY)), Map.of(), 10);
                    runText(List.of("ydotool", "click", "0x80"), Map.of(), 10);
                }
                case LINUX_X11 -> runText(List.of("xdotool", "mousemove", "--sync",
                        String.valueOf(startX), String.valueOf(startY),
                        "mousedown", "1", "mousemove", "--sync",
                        String.valueOf(endX), String.valueOf(endY), "mouseup", "1"), Map.of(), 10);
                case UNAVAILABLE -> throw new IOException(unavailableReason);
            }
        }

        @Override
        public void scroll(int x, int y, int deltaX, int deltaY) throws IOException {
            switch (driver) {
                case MACOS -> {
                    int[] pt = toMacLogicalPoint(x, y);
                    // Positive deltaY scrolls down; macOS CGEvent scroll uses negative for down.
                    int macDy = -deltaY;
                    int macDx = -deltaX;
                    runMacJxa("ObjC.import('CoreGraphics');"
                            + "var p=$.CGPointMake(" + pt[0] + "," + pt[1] + ");"
                            + "$.CGEventPost($.kCGHIDEventTap, $.CGEventCreateMouseEvent(null, $.kCGEventMouseMoved, p, $.kCGMouseButtonLeft));"
                            + "var ev=$.CGEventCreateScrollWheelEvent(null, $.kCGScrollEventUnitPixel, 2, " + macDy + ", " + macDx + ");"
                            + "$.CGEventPost($.kCGHIDEventTap, ev);", Map.of());
                }
                case WINDOWS -> {
                    int wheelDelta = -deltaY; // Windows MOUSEEVENTF_WHEEL: negative = scroll down
                    runPowerShell(WIN32_PREAMBLE
                            + "[KWin32]::SetCursorPos(" + x + "," + y + ") | Out-Null;"
                            + "[KWin32]::mouse_event(0x0800,0,0," + wheelDelta + ",0);", Map.of());
                }
                case LINUX_WAYLAND -> {
                    runText(List.of("ydotool", "mousemove", "--absolute",
                            "-x", String.valueOf(x), "-y", String.valueOf(y)), Map.of(), 10);
                    int stepsY = (int) Math.round(-deltaY / 100.0);
                    if (stepsY == 0 && deltaY != 0) stepsY = deltaY > 0 ? -1 : 1;
                    int stepsX = (int) Math.round(deltaX / 100.0);
                    runText(List.of("ydotool", "mousemove", "-w", "--",
                            "-x", String.valueOf(stepsX), "-y", String.valueOf(stepsY)), Map.of(), 10);
                }
                case LINUX_X11 -> {
                    String btn = deltaY >= 0 ? "5" : "4";
                    int clicks = Math.max(1, Math.min(20, (int) Math.round(Math.abs(deltaY) / 100.0)));
                    runText(List.of("xdotool", "mousemove", "--sync", String.valueOf(x), String.valueOf(y),
                            "click", "--repeat", String.valueOf(clicks), btn), Map.of(), 10);
                }
                case UNAVAILABLE -> throw new IOException(unavailableReason);
            }
        }

        @Override
        public void typeText(String text) throws IOException {
            if (text == null || text.isEmpty()) return;
            switch (driver) {
                case MACOS -> runMacJxa("ObjC.import('Foundation');"
                        + "var txt = $.NSProcessInfo.processInfo.environment.objectForKey('KOMPILE_TYPE_TEXT').js;"
                        + "Application('System Events').keystroke(txt);", Map.of("KOMPILE_TYPE_TEXT", text));
                case WINDOWS -> runPowerShell("Add-Type -AssemblyName System.Windows.Forms;"
                        + "[System.Windows.Forms.SendKeys]::SendWait($env:KOMPILE_TYPE_TEXT);",
                        Map.of("KOMPILE_TYPE_TEXT", escapeSendKeysLiteral(text)));
                case LINUX_WAYLAND -> {
                    if (hasWtype) {
                        runText(List.of("wtype", "--", text), Map.of(), 15);
                    } else {
                        runText(List.of("ydotool", "type", "--", text), Map.of(), 15);
                    }
                }
                case LINUX_X11 -> runText(List.of("xdotool", "type", "--clearmodifiers", "--delay", "12", "--", text),
                        Map.of(), 15);
                case UNAVAILABLE -> throw new IOException(unavailableReason);
            }
        }

        @Override
        public void pressKey(String keySpec) throws IOException {
            if (keySpec == null || keySpec.isBlank()) return;
            switch (driver) {
                case MACOS -> runText(List.of("osascript", "-e", buildMacOsKeyAppleScript(keySpec)), Map.of(), 10);
                case WINDOWS -> runPowerShell("Add-Type -AssemblyName System.Windows.Forms;"
                        + "[System.Windows.Forms.SendKeys]::SendWait($env:KOMPILE_KEY_SPEC);",
                        Map.of("KOMPILE_KEY_SPEC", mapSendKeys(keySpec)));
                case LINUX_WAYLAND -> {
                    List<String> cmd = new ArrayList<>();
                    cmd.add("ydotool");
                    cmd.add("key");
                    cmd.addAll(mapYdotoolKeySequence(keySpec));
                    runText(cmd, Map.of(), 10);
                }
                case LINUX_X11 -> runText(List.of("xdotool", "key", "--clearmodifiers", mapXdotoolKey(keySpec)),
                        Map.of(), 10);
                case UNAVAILABLE -> throw new IOException(unavailableReason);
            }
        }

        @Override
        public void releaseAllInputs() {
            try {
                if (driver == OsDriver.LINUX_X11) {
                    runText(List.of("xdotool", "mouseup", "1", "mouseup", "2", "mouseup", "3",
                            "keyup", "Shift_L", "Control_L", "Alt_L", "Super_L"), Map.of(), 5);
                } else if (driver == OsDriver.LINUX_WAYLAND) {
                    runText(List.of("ydotool", "click", "0x80"), Map.of(), 5);
                    runText(List.of("ydotool", "key", "29:0", "42:0", "56:0", "125:0"), Map.of(), 5);
                }
            } catch (Exception ignored) {
            }
        }

        // ── Platform-specific helpers ─────────────────────────────────────

        private BackendStatus x11Status() {
            try {
                String out = runText(List.of("xdotool", "getdisplaygeometry"), Map.of(), 5);
                String[] parts = out.trim().split("\\s+");
                int w = parts.length >= 2 ? Integer.parseInt(parts[0]) : 0;
                int h = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
                String display = System.getenv("DISPLAY");
                return new BackendStatus(true, "native-x11", w, h,
                        "Native Linux X11 desktop ready (" + w + "x" + h + ", DISPLAY="
                                + (display == null ? "" : display) + ", capture=" + x11ScreenshotTool + ", input=xdotool)");
            } catch (Exception e) {
                return new BackendStatus(false, "native-x11", 0, 0,
                        "Linux X11 display unreachable (DISPLAY=" + System.getenv("DISPLAY") + "): " + e.getMessage());
            }
        }

        private byte[] x11CaptureScreenshot() throws IOException {
            if ("import".equals(x11ScreenshotTool)) {
                return runBytes(List.of("import", "-window", "root", "png:-"), Map.of(), 15);
            }
            if ("maim".equals(x11ScreenshotTool)) {
                return runBytes(List.of("maim", "--format=png"), Map.of(), 15);
            }
            Path tmp = Files.createTempFile("kompile-x11-shot-", ".png");
            try {
                if ("scrot".equals(x11ScreenshotTool)) {
                    runBytes(List.of("scrot", "-o", tmp.toString()), Map.of(), 15);
                } else {
                    runBytes(List.of("gnome-screenshot", "-f", tmp.toString()), Map.of(), 15);
                }
                return Files.readAllBytes(tmp);
            } finally {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }

        private BackendStatus macStatus() {
            try {
                String out = runMacJxa("ObjC.import('CoreGraphics');"
                        + "var d = $.CGMainDisplayID();"
                        + "$.CGDisplayPixelsWide(d) + ' ' + $.CGDisplayPixelsHigh(d);", Map.of());
                String[] parts = out.trim().split("\\s+");
                int w = parts.length >= 2 ? Integer.parseInt(parts[0]) : 0;
                int h = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
                if (w > 0 && h > 0) {
                    macLogicalWidth = w;
                    macLogicalHeight = h;
                }
                return new BackendStatus(true, "native-macos", w, h,
                        "Native macOS desktop ready (" + w + "x" + h
                                + " logical pts; requires Screen Recording + Accessibility permission)");
            } catch (Exception e) {
                return new BackendStatus(false, "native-macos", 0, 0,
                        "macOS desktop driver error (grant Screen Recording + Accessibility permissions in System Settings): "
                                + e.getMessage());
            }
        }

        private byte[] macCaptureScreenshot() throws IOException {
            Path tmp = Files.createTempFile("kompile-mac-shot-", ".png");
            try {
                runBytes(List.of("screencapture", "-x", "-t", "png", tmp.toString()), Map.of(), 15);
                byte[] bytes = Files.readAllBytes(tmp);
                if (bytes.length < 32) {
                    throw new IOException("macOS screencapture returned empty image — grant Screen Recording permission in System Settings > Privacy & Security.");
                }
                if (macLogicalWidth <= 0) {
                    macStatus();
                }
                return bytes;
            } finally {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }

        private int[] toMacLogicalPoint(int x, int y) {
            int lw = macLogicalWidth;
            int lh = macLogicalHeight;
            int sw = lastScreenshotWidth;
            int sh = lastScreenshotHeight;
            if (lw > 0 && lh > 0 && sw > 0 && sh > 0 && (sw != lw || sh != lh)) {
                int rx = (int) Math.round(x * (double) lw / sw);
                int ry = (int) Math.round(y * (double) lh / sh);
                return new int[]{rx, ry};
            }
            return new int[]{x, y};
        }

        private BackendStatus windowsStatus() {
            try {
                String out = runPowerShell(WIN32_PREAMBLE
                        + "Add-Type -AssemblyName System.Windows.Forms;"
                        + "$b=[System.Windows.Forms.Screen]::PrimaryScreen.Bounds;"
                        + "Write-Output \"$($b.Width) $($b.Height)\";", Map.of());
                String[] parts = out.trim().split("\\s+");
                int w = parts.length >= 2 ? Integer.parseInt(parts[0]) : 0;
                int h = parts.length >= 2 ? Integer.parseInt(parts[1]) : 0;
                return new BackendStatus(true, "native-windows", w, h,
                        "Native Windows desktop ready (" + w + "x" + h + ", DPI-aware PowerShell Win32)");
            } catch (Exception e) {
                return new BackendStatus(false, "native-windows", 0, 0,
                        "Windows desktop driver error: " + e.getMessage());
            }
        }

        private byte[] windowsCaptureScreenshot() throws IOException {
            Path tmp = Files.createTempFile("kompile-win-shot-", ".png");
            try {
                runPowerShell(WIN32_PREAMBLE
                        + "Add-Type -AssemblyName System.Windows.Forms; Add-Type -AssemblyName System.Drawing;"
                        + "$b=[System.Windows.Forms.Screen]::PrimaryScreen.Bounds;"
                        + "$bmp=New-Object System.Drawing.Bitmap($b.Width,$b.Height);"
                        + "$g=[System.Drawing.Graphics]::FromImage($bmp);"
                        + "$g.CopyFromScreen($b.Location,[System.Drawing.Point]::Empty,$b.Size);"
                        + "$bmp.Save($env:KOMPILE_SHOT_PATH,[System.Drawing.Imaging.ImageFormat]::Png);"
                        + "$g.Dispose(); $bmp.Dispose();",
                        Map.of("KOMPILE_SHOT_PATH", tmp.toString()));
                return Files.readAllBytes(tmp);
            } finally {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }

        private static final String WIN32_PREAMBLE =
                "Add-Type -TypeDefinition @'\n"
                        + "using System; using System.Runtime.InteropServices;\n"
                        + "public static class KWin32 {\n"
                        + "  [DllImport(\"user32.dll\")] public static extern bool SetProcessDPIAware();\n"
                        + "  [DllImport(\"user32.dll\")] public static extern bool SetCursorPos(int x, int y);\n"
                        + "  [DllImport(\"user32.dll\")] public static extern void mouse_event(uint f, uint dx, uint dy, int data, UIntPtr extra);\n"
                        + "}\n'@ -ErrorAction SilentlyContinue; [KWin32]::SetProcessDPIAware() | Out-Null; ";

        static String buildMacOsJxaClickScript(int x, int y, MouseButton button, int clickCount) {
            String downEvent = switch (button) {
                case RIGHT -> "$.kCGEventRightMouseDown";
                case MIDDLE -> "$.kCGEventOtherMouseDown";
                case LEFT -> "$.kCGEventLeftMouseDown";
            };
            String upEvent = switch (button) {
                case RIGHT -> "$.kCGEventRightMouseUp";
                case MIDDLE -> "$.kCGEventOtherMouseUp";
                case LEFT -> "$.kCGEventLeftMouseUp";
            };
            String cgBtn = switch (button) {
                case RIGHT -> "$.kCGMouseButtonRight";
                case MIDDLE -> "$.kCGMouseButtonCenter";
                case LEFT -> "$.kCGMouseButtonLeft";
            };
            return "ObjC.import('CoreGraphics');"
                    + "var p=$.CGPointMake(" + x + "," + y + ");"
                    + "for (var c=1;c<=" + Math.max(1, clickCount) + ";c++){"
                    + "  var d=$.CGEventCreateMouseEvent(null," + downEvent + ",p," + cgBtn + ");"
                    + "  $.CGEventSetIntegerValueField(d, $.kCGMouseEventClickState, c);"
                    + "  $.CGEventPost($.kCGHIDEventTap, d);"
                    + "  var u=$.CGEventCreateMouseEvent(null," + upEvent + ",p," + cgBtn + ");"
                    + "  $.CGEventSetIntegerValueField(u, $.kCGMouseEventClickState, c);"
                    + "  $.CGEventPost($.kCGHIDEventTap, u);"
                    + "}";
        }

        static String buildWindowsClickScript(int x, int y, MouseButton button, int clickCount) {
            String downFlag = switch (button) {
                case RIGHT -> "0x0008";
                case MIDDLE -> "0x0020";
                case LEFT -> "0x0002";
            };
            String upFlag = switch (button) {
                case RIGHT -> "0x0010";
                case MIDDLE -> "0x0040";
                case LEFT -> "0x0004";
            };
            return WIN32_PREAMBLE
                    + "[KWin32]::SetCursorPos(" + x + "," + y + ") | Out-Null;"
                    + "for($i=0;$i -lt " + Math.max(1, clickCount) + ";$i++){"
                    + "  [KWin32]::mouse_event(" + downFlag + ",0,0,0,0);"
                    + "  [KWin32]::mouse_event(" + upFlag + ",0,0,0,0);"
                    + "}";
        }

        static String buildMacOsKeyAppleScript(String keySpec) throws IOException {
            String[] parts = keySpec.split("\\+");
            List<String> mods = new ArrayList<>();
            String keyToken = null;
            for (String raw : parts) {
                String t = raw.trim();
                if (t.isEmpty()) continue;
                switch (t.toLowerCase(Locale.ROOT)) {
                    case "cmd", "command", "meta", "super" -> mods.add("command down");
                    case "ctrl", "control" -> mods.add("control down");
                    case "alt", "option" -> mods.add("option down");
                    case "shift" -> mods.add("shift down");
                    default -> keyToken = t;
                }
            }
            if (keyToken == null) {
                throw new IOException("No primary key in key specification: " + keySpec);
            }
            String usingClause = mods.isEmpty() ? "" : " using {" + String.join(", ", mods) + "}";
            Integer keyCode = macKeyCode(keyToken);
            if (keyCode != null) {
                return "tell application \"System Events\" to key code " + keyCode + usingClause;
            }
            if (keyToken.length() == 1) {
                String escaped = keyToken.replace("\\", "\\\\").replace("\"", "\\\"");
                return "tell application \"System Events\" to keystroke \"" + escaped + "\"" + usingClause;
            }
            throw new IOException("Unsupported macOS key token: " + keyToken);
        }

        private static Integer macKeyCode(String token) {
            return switch (token.toLowerCase(Locale.ROOT)) {
                case "enter", "return" -> 36;
                case "tab" -> 48;
                case "space" -> 49;
                case "backspace", "bs" -> 51;
                case "esc", "escape" -> 53;
                case "delete", "del" -> 117;
                case "home" -> 115;
                case "end" -> 119;
                case "pageup", "page_up" -> 116;
                case "pagedown", "page_down" -> 121;
                case "left", "arrowleft" -> 123;
                case "right", "arrowright" -> 124;
                case "down", "arrowdown" -> 125;
                case "up", "arrowup" -> 126;
                case "f1" -> 122;
                case "f2" -> 120;
                case "f3" -> 99;
                case "f4" -> 118;
                case "f5" -> 96;
                case "f6" -> 97;
                case "f7" -> 98;
                case "f8" -> 100;
                case "f9" -> 101;
                case "f10" -> 109;
                case "f11" -> 103;
                case "f12" -> 111;
                default -> null;
            };
        }

        static String mapXdotoolKey(String keySpec) {
            if (keySpec == null || keySpec.isBlank()) return "";
            String[] parts = keySpec.split("\\+");
            List<String> out = new ArrayList<>();
            for (String raw : parts) {
                String t = raw.trim();
                if (t.isEmpty()) continue;
                String mapped = switch (t.toLowerCase(Locale.ROOT)) {
                    case "ctrl", "control" -> "ctrl";
                    case "shift" -> "shift";
                    case "alt", "option" -> "alt";
                    case "meta", "cmd", "command", "super" -> "super";
                    case "enter", "return" -> "Return";
                    case "tab" -> "Tab";
                    case "esc", "escape" -> "Escape";
                    case "backspace", "bs" -> "BackSpace";
                    case "delete", "del" -> "Delete";
                    case "space" -> "space";
                    case "up", "arrowup" -> "Up";
                    case "down", "arrowdown" -> "Down";
                    case "left", "arrowleft" -> "Left";
                    case "right", "arrowright" -> "Right";
                    case "home" -> "Home";
                    case "end" -> "End";
                    case "pageup", "page_up" -> "Page_Up";
                    case "pagedown", "page_down" -> "Page_Down";
                    default -> t;
                };
                out.add(mapped);
            }
            return String.join("+", out);
        }

        static String escapeSendKeysLiteral(String text) {
            StringBuilder sb = new StringBuilder(text.length() + 16);
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\n') {
                    sb.append("{ENTER}");
                } else if (c == '\t') {
                    sb.append("{TAB}");
                } else if ("+^%~(){}[]".indexOf(c) >= 0) {
                    sb.append('{').append(c).append('}');
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        static String mapSendKeys(String keySpec) {
            String[] parts = keySpec.split("\\+");
            StringBuilder prefix = new StringBuilder();
            String keyToken = null;
            for (String raw : parts) {
                String t = raw.trim();
                if (t.isEmpty()) continue;
                switch (t.toLowerCase(Locale.ROOT)) {
                    case "ctrl", "control" -> prefix.append('^');
                    case "alt", "option" -> prefix.append('%');
                    case "shift" -> prefix.append('+');
                    case "meta", "cmd", "command", "super" -> prefix.append("^{ESC}");
                    default -> keyToken = t;
                }
            }
            if (keyToken == null) return prefix.toString();
            String mapped = switch (keyToken.toLowerCase(Locale.ROOT)) {
                case "enter", "return" -> "{ENTER}";
                case "tab" -> "{TAB}";
                case "esc", "escape" -> "{ESC}";
                case "backspace", "bs" -> "{BS}";
                case "delete", "del" -> "{DEL}";
                case "space" -> " ";
                case "up", "arrowup" -> "{UP}";
                case "down", "arrowdown" -> "{DOWN}";
                case "left", "arrowleft" -> "{LEFT}";
                case "right", "arrowright" -> "{RIGHT}";
                case "home" -> "{HOME}";
                case "end" -> "{END}";
                case "pageup", "page_up" -> "{PGUP}";
                case "pagedown", "page_down" -> "{PGDN}";
                default -> keyToken.length() > 1 && (keyToken.startsWith("F") || keyToken.startsWith("f"))
                        ? "{" + keyToken.toUpperCase(Locale.ROOT) + "}"
                        : escapeSendKeysLiteral(keyToken);
            };
            return prefix + mapped;
        }

        static List<String> mapYdotoolKeySequence(String keySpec) throws IOException {
            String[] parts = keySpec.split("\\+");
            List<Integer> codes = new ArrayList<>();
            for (String raw : parts) {
                String t = raw.trim();
                if (t.isEmpty()) continue;
                int code = linuxInputEventCode(t);
                if (code < 0) {
                    throw new IOException("Unsupported Wayland/ydotool key token: " + t);
                }
                codes.add(code);
            }
            List<String> seq = new ArrayList<>(codes.size() * 2);
            for (int c : codes) seq.add(c + ":1");
            for (int i = codes.size() - 1; i >= 0; i--) seq.add(codes.get(i) + ":0");
            return seq;
        }

        private static int linuxInputEventCode(String token) {
            String k = token.toLowerCase(Locale.ROOT);
            return switch (k) {
                case "esc", "escape" -> 1;
                case "1" -> 2; case "2" -> 3; case "3" -> 4; case "4" -> 5; case "5" -> 6;
                case "6" -> 7; case "7" -> 8; case "8" -> 9; case "9" -> 10; case "0" -> 11;
                case "-" -> 12; case "=" -> 13;
                case "backspace", "bs" -> 14;
                case "tab" -> 15;
                case "q" -> 16; case "w" -> 17; case "e" -> 18; case "r" -> 19; case "t" -> 20;
                case "y" -> 21; case "u" -> 22; case "i" -> 23; case "o" -> 24; case "p" -> 25;
                case "enter", "return" -> 28;
                case "ctrl", "control" -> 29;
                case "a" -> 30; case "s" -> 31; case "d" -> 32; case "f" -> 33; case "g" -> 34;
                case "h" -> 35; case "j" -> 36; case "k" -> 37; case "l" -> 38;
                case "shift" -> 42;
                case "z" -> 44; case "x" -> 45; case "c" -> 46; case "v" -> 47; case "b" -> 48;
                case "n" -> 49; case "m" -> 50;
                case "alt", "option" -> 56;
                case "space" -> 57;
                case "f1" -> 59; case "f2" -> 60; case "f3" -> 61; case "f4" -> 62; case "f5" -> 63;
                case "f6" -> 64; case "f7" -> 65; case "f8" -> 66; case "f9" -> 67; case "f10" -> 68;
                case "f11" -> 87; case "f12" -> 88;
                case "home" -> 102;
                case "up", "arrowup" -> 103;
                case "pageup", "page_up" -> 104;
                case "left", "arrowleft" -> 105;
                case "right", "arrowright" -> 106;
                case "end" -> 107;
                case "down", "arrowdown" -> 108;
                case "pagedown", "page_down" -> 109;
                case "delete", "del" -> 111;
                case "meta", "cmd", "command", "super" -> 125;
                default -> -1;
            };
        }

        /** Zero-AWT PNG IHDR dimension reader (bytes 16..23 of a valid PNG). */
        static int[] readPngDimensions(byte[] png) {
            if (png == null || png.length < 24) return null;
            if ((png[0] & 0xFF) != 0x89 || png[1] != 'P' || png[2] != 'N' || png[3] != 'G') {
                return null;
            }
            int w = ((png[16] & 0xFF) << 24) | ((png[17] & 0xFF) << 16)
                    | ((png[18] & 0xFF) << 8) | (png[19] & 0xFF);
            int h = ((png[20] & 0xFF) << 24) | ((png[21] & 0xFF) << 16)
                    | ((png[22] & 0xFF) << 8) | (png[23] & 0xFF);
            return (w > 0 && h > 0) ? new int[]{w, h} : null;
        }

        static boolean hasBinaryOnPath(String binary) {
            if (binary == null || binary.isBlank()) return false;
            String pathEnv = System.getenv("PATH");
            if (pathEnv == null || pathEnv.isBlank()) return false;
            for (String dir : pathEnv.split(File.pathSeparator)) {
                if (dir.isBlank()) continue;
                Path candidate = Path.of(dir, binary);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return true;
                }
            }
            return false;
        }

        private String runMacJxa(String script, Map<String, String> extraEnv) throws IOException {
            return runText(List.of("osascript", "-l", "JavaScript", "-e", script), extraEnv, 15);
        }

        private String runPowerShell(String script, Map<String, String> extraEnv) throws IOException {
            return runText(List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script), extraEnv, 20);
        }

        private String runText(List<String> cmd, Map<String, String> extraEnv, int timeoutSec) throws IOException {
            return new String(runBytes(cmd, extraEnv, timeoutSec), StandardCharsets.UTF_8);
        }

        private byte[] runBytes(List<String> cmd, Map<String, String> extraEnv, int timeoutSec) throws IOException {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (extraEnv != null && !extraEnv.isEmpty()) {
                pb.environment().putAll(extraEnv);
            }
            Process proc = pb.start();
            try {
                byte[] stdout = proc.getInputStream().readAllBytes();
                byte[] stderr = proc.getErrorStream().readAllBytes();
                if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                    throw new IOException(cmd.get(0) + " timed out after " + timeoutSec + "s");
                }
                if (proc.exitValue() != 0) {
                    throw new IOException(cmd.get(0) + " failed (" + proc.exitValue() + "): "
                            + new String(stderr, StandardCharsets.UTF_8).trim());
                }
                return stdout;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                proc.destroyForcibly();
                throw new IOException("Interrupted running " + cmd.get(0), e);
            }
        }
    }
}
