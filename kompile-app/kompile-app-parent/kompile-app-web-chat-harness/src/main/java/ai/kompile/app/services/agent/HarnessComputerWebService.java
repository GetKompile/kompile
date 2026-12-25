/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Slim web-harness bridge to {@code kompile computer ... --json} and persistent MJPEG
 * screen streaming ({@code kompile computer stream}). Keeps desktop capture, Docker sandbox,
 * replay storage, and mTLS peer-delegated control inside {@code kompile-cli-main}.
 */
@Service
public class HarnessComputerWebService {

    public static final String MJPEG_BOUNDARY = "kompileframe";

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    private static final Pattern SAFE_RECORDING_ID = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern SAFE_FRAME_FILE = Pattern.compile("f-[0-9]{5}\\.(jpg|jpeg|png)");
    private static final Pattern SAFE_SESSION_ID = Pattern.compile("[A-Za-z0-9_-]{1,200}");
    private static final String DEFAULT_COMPUTER_PERMISSION = "ask";
    private static final Set<String> VALID_PERMISSION_LEVELS = Set.of("ask", "allow", "deny");
    private static final Set<String> VALID_ACTIONS = Set.of(
            "click", "double_click", "right_click", "move", "drag",
            "type", "key", "scroll", "wait", "zoom");

    public record PermissionRequest(String sessionId, String workspace, String level, boolean confirm) { }

    @FunctionalInterface
    public interface CommandRunner {
        CommandOutcome run(List<String> cliArgs, int timeoutSeconds) throws IOException;
    }

    @FunctionalInterface
    public interface StreamStarter {
        Process start(List<String> cliArgs) throws IOException;
    }

    public record CommandOutcome(int exitCode, String stdout, String stderr) { }

    public record ReplayFrame(Path path, String mimeType, long length) { }

    public record ActionRequest(
            String action,
            Double x,
            Double y,
            Double endX,
            Double endY,
            Double width,
            Double height,
            String button,
            String text,
            String key,
            Integer deltaX,
            Integer deltaY,
            Integer ms,
            String coordMode,
            String peer,
            String record,
            boolean confirm,
            boolean withScreenshot
    ) { }

    private final CommandRunner runner;
    private final StreamStarter streamStarter;
    private final Path replayRootOverride;

    @Autowired
    public HarnessComputerWebService() {
        this(HarnessComputerWebService::runViaResolvedLauncher,
                HarnessComputerWebService::startStreamViaResolvedLauncher,
                null);
    }

    public HarnessComputerWebService(CommandRunner runner) {
        this(runner, HarnessComputerWebService::startStreamViaResolvedLauncher, null);
    }

    HarnessComputerWebService(CommandRunner runner, StreamStarter streamStarter, Path replayRootOverride) {
        this.runner = runner;
        this.streamStarter = streamStarter;
        this.replayRootOverride = replayRootOverride;
    }

    public ObjectNode status(String peer) throws IOException {
        List<String> args = new ArrayList<>(List.of("computer", "status", "--json"));
        addPeer(args, peer);
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode getComputerPermission(String sessionId, String workspace) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return MAPPER.createObjectNode()
                    .put("ok", true)
                    .put("level", DEFAULT_COMPUTER_PERMISSION)
                    .put("defaultLevel", DEFAULT_COMPUTER_PERMISSION)
                    .put("persisted", false)
                    .put("managed", false);
        }
        Path workDir = KompileCliHarnessClient.resolveWorkingDirectory(workspace);
        String canonicalId = resolveSafeSessionId(workDir, sessionId);
        Path storeFile = permissionStorePath(canonicalId);
        verifySafePermissionStore(storeFile);
        boolean exists = Files.exists(storeFile);
        Map<String, String> overrides = readPermissionOverrides(storeFile, workDir);
        String level = overrides.getOrDefault("computer", DEFAULT_COMPUTER_PERMISSION);
        return MAPPER.createObjectNode()
                .put("ok", true)
                .put("sessionId", canonicalId)
                .put("workspace", workDir.toString())
                .put("level", level)
                .put("defaultLevel", DEFAULT_COMPUTER_PERMISSION)
                .put("persisted", exists)
                .put("managed", true);
    }

    public synchronized ObjectNode setComputerPermission(PermissionRequest req) throws IOException {
        if (req == null) {
            throw new IllegalArgumentException("Request body required");
        }
        if (!req.confirm()) {
            throw new IllegalArgumentException("Confirmation required to update computer permission");
        }
        if (req.sessionId() == null || req.sessionId().isBlank()) {
            throw new IllegalArgumentException("sessionId is required");
        }
        if (req.level() == null || req.level().isBlank()) {
            throw new IllegalArgumentException("level is required");
        }
        String normalizedLevel = req.level().trim().toLowerCase(Locale.ROOT);
        if (!VALID_PERMISSION_LEVELS.contains(normalizedLevel)) {
            throw new IllegalArgumentException("Invalid permission level: " + req.level() + " (expected ask, allow, or deny)");
        }
        Path workDir = KompileCliHarnessClient.resolveWorkingDirectory(req.workspace());
        String canonicalId = resolveSafeSessionId(workDir, req.sessionId());
        Path storeFile = permissionStorePath(canonicalId);
        verifySafePermissionStore(storeFile);
        // Validate existing scope before taking the lock / mutating
        readPermissionOverrides(storeFile, workDir);
        Files.createDirectories(storeFile.getParent());
        verifySafePermissionStore(storeFile);

        Path lockFile = storeFile.resolveSibling(storeFile.getFileName() + ".lock");
        try (FileChannel channel = FileChannel.open(
                lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var ignored = channel.lock()) {
            verifySafePermissionStore(storeFile);
            Map<String, String> merged = new TreeMap<>(readPermissionOverrides(storeFile, workDir));
            merged.put("computer", normalizedLevel);

            ObjectNode root = MAPPER.createObjectNode()
                    .put("version", 1)
                    .put("workspace", workDir.toRealPath().toString());
            ObjectNode overridesNode = root.putObject("overrides");
            merged.forEach(overridesNode::put);

            Path tempFile = Files.createTempFile(storeFile.getParent(), ".web-permissions-", ".json");
            try {
                MAPPER.writeValue(tempFile.toFile(), root);
                try {
                    Files.move(tempFile, storeFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(tempFile, storeFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tempFile);
            }
        }

        return MAPPER.createObjectNode()
                .put("ok", true)
                .put("sessionId", canonicalId)
                .put("workspace", workDir.toString())
                .put("level", normalizedLevel)
                .put("defaultLevel", DEFAULT_COMPUTER_PERMISSION)
                .put("persisted", true)
                .put("managed", true);
    }

    private static String resolveSafeSessionId(Path workDir, String rawSessionId) {
        String trimmed = rawSessionId == null ? "" : rawSessionId.trim();
        if (trimmed.isEmpty() || trimmed.length() > 200 || !SAFE_SESSION_ID.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid sessionId");
        }
        String canonical = KompileCliHarnessClient.harnessSessionId(workDir, trimmed);
        if (canonical == null || canonical.length() > 200 || !SAFE_SESSION_ID.matcher(canonical).matches()) {
            throw new IllegalArgumentException("Invalid canonical sessionId");
        }
        return canonical;
    }

    private static Path permissionStorePath(String canonicalSessionId) {
        return KompileHome.homeDirectory().toPath()
                .resolve("conversations")
                .resolve(canonicalSessionId + ".web-permissions.json");
    }

    private static void verifySafePermissionStore(Path file) throws IOException {
        Path home = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        if (Files.exists(file.getParent()) && !file.getParent().toRealPath().startsWith(home.toRealPath())) {
            throw new IOException("Unsafe permission store");
        }
        if (Files.isSymbolicLink(file) || Files.isSymbolicLink(file.resolveSibling(file.getFileName() + ".lock"))) {
            throw new IOException("Unsafe permission store");
        }
    }

    private static Map<String, String> readPermissionOverrides(Path file, Path workDir) throws IOException {
        if (!Files.exists(file)) {
            return Map.of();
        }
        if (Files.size(file) > 65_536) {
            throw new IllegalArgumentException("Permission store too large");
        }
        JsonNode root = MAPPER.reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(Files.readAllBytes(file));
        if (root == null || !root.isObject()
                || !root.path("version").isIntegralNumber()
                || root.path("version").asInt() != 1
                || !workDir.toRealPath().toString().equals(root.path("workspace").asText())) {
            throw new IllegalArgumentException("Permission store scope mismatch");
        }
        JsonNode overrides = root.path("overrides");
        if (!overrides.isObject()) {
            throw new IllegalArgumentException("Permission store overrides invalid");
        }
        Map<String, String> result = new TreeMap<>();
        overrides.fields().forEachRemaining(entry -> {
            if (!entry.getValue().isTextual()) {
                throw new IllegalArgumentException("Permission store value invalid");
            }
            String lvl = entry.getValue().asText().trim().toLowerCase(Locale.ROOT);
            if (!VALID_PERMISSION_LEVELS.contains(lvl)) {
                throw new IllegalArgumentException("Invalid stored permission level: " + entry.getKey());
            }
            result.put(entry.getKey(), lvl);
        });
        return result;
    }

    public ObjectNode screenshot(String peer, String record) throws IOException {
        List<String> args = new ArrayList<>(List.of("computer", "screenshot", "--json"));
        addPeer(args, peer);
        addRecord(args, record);
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode action(ActionRequest req) throws IOException {
        if (req == null || req.action() == null || req.action().isBlank()) {
            throw new IllegalArgumentException("action is required");
        }
        String normalized = req.action().trim().toLowerCase(Locale.ROOT);
        if (!VALID_ACTIONS.contains(normalized)) {
            throw new IllegalArgumentException("Unsupported computer action: " + req.action());
        }
        boolean mutating = !"zoom".equals(normalized) && !"wait".equals(normalized);
        if (mutating && !req.confirm()) {
            throw new IllegalArgumentException(
                    "Interactive control confirmation required (enable Interactive Mode / confirm=true to send pointer or keyboard input).");
        }

        List<String> args = new ArrayList<>(List.of("computer", "action", "--action", normalized, "--json"));
        if (req.x() != null) { args.add("--x"); args.add(Double.toString(req.x())); }
        if (req.y() != null) { args.add("--y"); args.add(Double.toString(req.y())); }
        if (req.endX() != null) { args.add("--end-x"); args.add(Double.toString(req.endX())); }
        if (req.endY() != null) { args.add("--end-y"); args.add(Double.toString(req.endY())); }
        if (req.width() != null) { args.add("--width"); args.add(Double.toString(req.width())); }
        if (req.height() != null) { args.add("--height"); args.add(Double.toString(req.height())); }
        if (req.button() != null && !req.button().isBlank()) {
            args.add("--button");
            args.add(validateToken(req.button(), "button", 16));
        }
        if (req.text() != null) {
            if (req.text().length() > 4096) throw new IllegalArgumentException("text exceeds 4096 chars");
            args.add("--text");
            args.add(req.text());
        }
        if (req.key() != null && !req.key().isBlank()) {
            args.add("--key");
            args.add(validateToken(req.key(), "key", 64));
        }
        if (req.deltaX() != null) { args.add("--delta-x"); args.add(Integer.toString(req.deltaX())); }
        if (req.deltaY() != null) { args.add("--delta-y"); args.add(Integer.toString(req.deltaY())); }
        if (req.ms() != null) {
            int bounded = Math.max(0, Math.min(req.ms(), 30_000));
            args.add("--ms");
            args.add(Integer.toString(bounded));
        }
        if (req.coordMode() != null && !req.coordMode().isBlank()) {
            args.add("--coord-mode");
            args.add(validateToken(req.coordMode(), "coordMode", 32));
        }
        if (req.confirm()) args.add("--confirm");
        if (req.withScreenshot()) args.add("--with-screenshot");
        addPeer(args, req.peer());
        addRecord(args, req.record());

        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    /** Pipe persistent MJPEG stream bytes from {@code kompile computer stream} directly to {@code out}. */
    public void streamMjpeg(OutputStream out, int fps, String peer, String record) throws IOException {
        int clampedFps = Math.max(1, Math.min(10, fps));
        List<String> args = new ArrayList<>(List.of("computer", "stream", "--fps", Integer.toString(clampedFps)));
        addPeer(args, peer);
        addRecord(args, record);

        Process proc = streamStarter.start(args);
        Thread errDrain = new Thread(() -> {
            try (InputStream err = proc.getErrorStream()) {
                err.transferTo(OutputStream.nullOutputStream());
            } catch (IOException ignored) {
                // process ended
            }
        }, "harness-computer-mjpeg-stderr");
        errDrain.setDaemon(true);
        errDrain.start();

        try (InputStream in = proc.getInputStream()) {
            byte[] buf = new byte[16_384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            }
        } catch (IOException clientClosed) {
            // Browser closed MJPEG <img> stream; destroy child cleanly in finally.
        } finally {
            proc.destroyForcibly();
        }
    }

    public ObjectNode listReplays() throws IOException {
        return listReplays(null);
    }

    public ObjectNode listReplays(String surface) throws IOException {
        List<String> args = new ArrayList<>(List.of("computer", "replay", "list", "--json"));
        if (surface != null && !surface.isBlank() && !"all".equalsIgnoreCase(surface.trim())) {
            args.add("--surface");
            args.add(validateToken(surface, "surface", 32));
        }
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode getReplay(String recordingId) throws IOException {
        String id = validateRecordingId(recordingId);
        return runJson(List.of("computer", "replay", "show", id, "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode exportReplay(String recordingId, String format) throws IOException {
        String id = validateRecordingId(recordingId);
        String fmt = (format == null || format.isBlank()) ? "jsonl" : validateToken(format, "format", 32);
        return runJson(List.of("computer", "replay", "export", id, "--format", fmt, "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode deleteReplay(String recordingId) throws IOException {
        String id = validateRecordingId(recordingId);
        return runJson(List.of("computer", "replay", "delete", id, "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    /** Direct zero-fork read of a validated replay frame file for smooth scrubbing. */
    public ReplayFrame resolveReplayFrame(String recordingId, String frameFile) throws IOException {
        String id = validateRecordingId(recordingId);
        String file = validateFrameFile(frameFile);
        Path root = replayRootOverride != null
                ? replayRootOverride.toAbsolutePath().normalize()
                : KompileHome.homeDirectory().toPath().resolve("computer-replays").toAbsolutePath().normalize();
        Path dir = root.resolve(id).toAbsolutePath().normalize();
        Path frame = dir.resolve("frames").resolve(file).toAbsolutePath().normalize();
        if (!dir.startsWith(root) || !frame.startsWith(dir)
                || !Files.isRegularFile(frame, LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException("Replay frame not found: " + id + "/" + file);
        }
        String mime = file.endsWith(".png") ? "image/png" : "image/jpeg";
        return new ReplayFrame(frame, mime, Files.size(frame));
    }

    private static void addPeer(List<String> args, String peer) {
        if (peer == null || peer.isBlank()) return;
        String cleaned = validateToken(peer, "peer", 128);
        args.add("--peer");
        args.add(cleaned);
    }

    private static void addRecord(List<String> args, String record) {
        if (record == null || record.isBlank()) return;
        String cleaned = validateRecordingId(record);
        args.add("--record");
        args.add(cleaned);
    }

    private static String validateRecordingId(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("recordingId is required");
        String trimmed = raw.trim();
        if (!SAFE_RECORDING_ID.matcher(trimmed).matches()
                || trimmed.equals(".") || trimmed.equals("..") || trimmed.contains("..")) {
            throw new IllegalArgumentException("Invalid recordingId");
        }
        return trimmed;
    }

    private static String validateFrameFile(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("frame file is required");
        String trimmed = raw.trim();
        if (!SAFE_FRAME_FILE.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid frame file");
        }
        return trimmed;
    }

    private static String validateToken(String raw, String field, int maxLen) {
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || trimmed.length() > maxLen
                || trimmed.chars().anyMatch(ch -> Character.isISOControl(ch))) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return trimmed;
    }

    private ObjectNode runJson(List<String> args, int timeoutSeconds) throws IOException {
        CommandOutcome out = runner.run(args, timeoutSeconds);
        ObjectNode parsed = parseObject(out.stdout());
        if (parsed != null) {
            return parsed;
        }
        String err = out.stderr() != null && !out.stderr().isBlank() ? out.stderr().trim() : out.stdout().trim();
        throw new IOException("kompile computer failed (exit " + out.exitCode() + "): "
                + (err.isBlank() ? "no output" : err));
    }

    private static ObjectNode parseObject(String stdout) {
        if (stdout == null || stdout.isBlank()) return null;
        int start = stdout.indexOf('{');
        int end = stdout.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            JsonNode node = MAPPER.readTree(stdout.substring(start, end + 1));
            return node instanceof ObjectNode obj ? obj : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static Process startStreamViaResolvedLauncher(List<String> cliArgs) throws IOException {
        List<String> fullCmd = new ArrayList<>(KompileCliHarnessClient.resolveLauncher());
        fullCmd.addAll(cliArgs);
        return new ProcessBuilder(fullCmd).start();
    }

    private static CommandOutcome runViaResolvedLauncher(List<String> cliArgs, int timeoutSeconds) throws IOException {
        List<String> fullCmd = new ArrayList<>(KompileCliHarnessClient.resolveLauncher());
        fullCmd.addAll(cliArgs);
        ProcessBuilder pb = new ProcessBuilder(fullCmd);
        Process proc = pb.start();
        StringBuilder out = new StringBuilder();
        StringBuilder err = new StringBuilder();
        Thread tOut = readStream(proc.getInputStream(), out);
        Thread tErr = readStream(proc.getErrorStream(), err);
        try {
            if (!proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                throw new IOException("Kompile computer command timed out after " + timeoutSeconds + "s");
            }
            tOut.join(2_000);
            tErr.join(2_000);
            return new CommandOutcome(proc.exitValue(), out.toString(), err.toString());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new IOException("Interrupted waiting for kompile computer command", ie);
        }
    }

    private static Thread readStream(InputStream is, StringBuilder sb) {
        Thread t = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                char[] buf = new char[8192];
                int n;
                while ((n = br.read(buf)) >= 0) {
                    if (sb.length() < 8 * 1024 * 1024) {
                        sb.append(buf, 0, n);
                    }
                }
            } catch (IOException ignored) {
                // process closed stream
            }
        }, "harness-computer-stream");
        t.setDaemon(true);
        t.start();
        return t;
    }
}
