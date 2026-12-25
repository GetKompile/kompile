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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Pluggable desktop execution backend for {@link ComputerTool}.
 *
 * <p>Ships with two built-in pure-Java implementations (zero shell scripts):
 * <ul>
 *   <li>{@link DockerDesktopBackend}: isolated X11/Xvfb container via {@code docker exec}
 *       when {@code KOMPILE_COMPUTER_SANDBOX_CONTAINER} is set (recommended default for safety).</li>
 *   <li>{@link LocalRobotBackend}: cross-platform host desktop via {@link Robot}
 *       (explicitly gated behind {@code PermissionService} {@code "computer" = ASK} and guarded
 *       by stuck-key/button release on failure or JVM shutdown).</li>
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

    /** Select sandboxed Docker container backend when configured, else local Robot backend. */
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
                        "Headless environment — set KOMPILE_COMPUTER_SANDBOX_CONTAINER or connect cua-driver MCP");
            }
            var dim = Toolkit.getDefaultToolkit().getScreenSize();
            return new BackendStatus(true, "local-robot", dim.width, dim.height,
                    "Native desktop ready (" + dim.width + "x" + dim.height + ")");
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
            runDockerText("xdotool", "key", "--clearmodifiers", keySpec);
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
}
