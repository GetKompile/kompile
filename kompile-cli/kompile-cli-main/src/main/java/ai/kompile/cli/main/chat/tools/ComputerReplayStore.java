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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.harness.LoopDetector;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Lightweight, dHash-deduplicated frame and action recorder/reader for computer-use replays,
 * implementing the standardized {@link ComputerUseRecorder} SPI across desktop, browser,
 * phone, peer remote-control, and mobile AOT execution surfaces.
 *
 * <p>Stores each recording under {@code ~/.kompile/computer-replays/<recordingId>/}:
 * <ul>
 *   <li>{@code meta.json} — summary metadata (schemaVersion, surfaces, target, backend, sessionId, provider/model, counts, timestamps, last frame dHash)</li>
 *   <li>{@code events.jsonl} — append-only v1 timeline of actions, metadata, redaction flags, and frame references</li>
 *   <li>{@code frames/f-00001.jpg} — deduplicated image frames (identical dHash reuses prior file)</li>
 * </ul>
 * </p>
 */
public final class ComputerReplayStore implements ComputerUseRecorder {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern SAFE_FRAME = Pattern.compile("f-[0-9]{5}\\.(jpg|jpeg|png)");
    private static final int DEFAULT_MAX_RECORDINGS = 50;
    private static final ComputerReplayStore SHARED = new ComputerReplayStore();

    private final Path rootDir;
    private final RecordingMode modeOverride;

    public ComputerReplayStore() {
        this(defaultRootDir(), null);
    }

    public ComputerReplayStore(Path rootDir) {
        this(rootDir, null);
    }

    public ComputerReplayStore(Path rootDir, RecordingMode modeOverride) {
        this.rootDir = rootDir.toAbsolutePath().normalize();
        this.modeOverride = modeOverride;
    }

    /** Shared process-wide recorder honoring {@code KOMPILE_COMPUTER_USE_RECORDING}. */
    public static ComputerUseRecorder sharedRecorder() {
        return RecordingMode.fromEnvironment() == RecordingMode.OFF ? ComputerUseRecorder.NOOP : SHARED;
    }

    @Override
    public RecordingMode mode() {
        return modeOverride != null ? modeOverride : RecordingMode.fromEnvironment();
    }

    @Override
    public void record(ComputerUseEvent rawEvent) {
        if (rawEvent == null) return;
        RecordingMode activeMode = mode();
        if (activeMode == RecordingMode.OFF) return;
        try {
            ComputerUseEvent sanitized = ComputerUseRecorder.Redactor.sanitize(rawEvent, activeMode);
            String recId = resolveRecordingId(sanitized);
            if (recId == null) return;
            appendStructuredEvent(recId, sanitized);
        } catch (Exception ignored) {
            // Standardized recorder must never fail a tool invocation.
        }
    }

    private static String resolveRecordingId(ComputerUseEvent ev) {
        String candidate = ev.recordingId();
        if (candidate == null || candidate.isBlank()) {
            String sid = ev.sessionId();
            if (sid == null || sid.isBlank()) {
                return null;
            }
            String prefix = switch (ev.surface()) {
                case BROWSER -> "browser-";
                case PHONE -> "phone-";
                case DESKTOP -> "agent-";
            };
            candidate = prefix + sid;
        }
        String safe = candidate.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isEmpty() || safe.equals(".") || safe.equals("..")) return null;
        if (safe.length() > 120) safe = safe.substring(0, 120);
        return safe;
    }

    public static Path defaultRootDir() {
        return KompileHome.homeDirectory().toPath().resolve("computer-replays").toAbsolutePath().normalize();
    }

    public static String validateRecordingId(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("recordingId is required");
        String trimmed = raw.trim();
        if (!SAFE_ID.matcher(trimmed).matches() || trimmed.equals(".") || trimmed.equals("..") || trimmed.contains("..")) {
            throw new IllegalArgumentException("Invalid recordingId: " + raw);
        }
        return trimmed;
    }

    public static String validateFrameFile(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("frame file is required");
        String trimmed = raw.trim();
        if (!SAFE_FRAME.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid frame file: " + raw);
        }
        return trimmed;
    }

    public record EventInput(
            String target,
            String backend,
            String source,
            String action,
            Double x,
            Double y,
            String coordMode,
            String text,
            String key,
            String output,
            String mimeType,
            byte[] imageBytes,
            int width,
            int height
    ) { }

    /** Append an event (and optional deduplicated frame) to a recording. */
    public synchronized ObjectNode appendEvent(String recordingId, EventInput input) throws IOException {
        ComputerUseEvent ev = ComputerUseEvent.builder(ComputerUseEvent.Surface.DESKTOP, input.action())
                .recordingId(recordingId)
                .target(input.target())
                .backend(input.backend())
                .source(input.source())
                .x(input.x())
                .y(input.y())
                .coordMode(input.coordMode())
                .text(input.text())
                .key(input.key())
                .output(input.output())
                .image(input.mimeType(), input.imageBytes(), input.width(), input.height())
                .build();
        ComputerUseEvent sanitized = ComputerUseRecorder.Redactor.sanitize(ev, RecordingMode.FULL);
        return appendStructuredEvent(recordingId, sanitized);
    }

    /** Append a standardized v1 {@link ComputerUseEvent} (and optional deduplicated frame). */
    public synchronized ObjectNode appendStructuredEvent(String recordingId, ComputerUseEvent ev) throws IOException {
        String id = validateRecordingId(recordingId);
        Path dir = resolveRecordingDir(id);
        Path framesDir = dir.resolve("frames");
        Files.createDirectories(framesDir);

        Path metaPath = dir.resolve("meta.json");
        Path eventsPath = dir.resolve("events.jsonl");

        ObjectNode meta = Files.isRegularFile(metaPath)
                ? (ObjectNode) MAPPER.readTree(Files.readString(metaPath, StandardCharsets.UTF_8))
                : MAPPER.createObjectNode();

        String now = Instant.now().toString();
        if (!meta.has("recordingId")) {
            meta.put("recordingId", id);
            meta.put("createdAt", now);
        }
        meta.put("schemaVersion", ComputerUseEvent.SCHEMA_VERSION);
        meta.put("updatedAt", now);
        String surfaceWire = ev.surface().wireName();
        meta.put("surface", surfaceWire);
        Set<String> surfaces = new LinkedHashSet<>();
        if (meta.path("surfaces").isArray()) {
            for (JsonNode s : meta.path("surfaces")) {
                if (s.isTextual() && !s.asText().isBlank()) surfaces.add(s.asText());
            }
        }
        surfaces.add(surfaceWire);
        ArrayNode surfacesArr = meta.putArray("surfaces");
        surfaces.forEach(surfacesArr::add);
        if (ev.target() != null && !ev.target().isBlank()) meta.put("target", ev.target());
        if (ev.backend() != null && !ev.backend().isBlank()) meta.put("backend", ev.backend());
        if (ev.sessionId() != null && !ev.sessionId().isBlank()) meta.put("sessionId", ev.sessionId());
        if (ev.provider() != null && !ev.provider().isBlank()) meta.put("provider", ev.provider());
        if (ev.model() != null && !ev.model().isBlank()) meta.put("model", ev.model());

        int nextSeq = meta.path("eventCount").asInt(0) + 1;
        int uniqueFrames = meta.path("uniqueFrames").asInt(0);
        String lastFrameFile = meta.path("lastFrameFile").asText("");
        String lastMime = meta.path("lastMimeType").asText("image/jpeg");
        Long lastDHash = meta.hasNonNull("lastDHash") ? meta.path("lastDHash").asLong() : null;

        String storedFrame = null;
        String storedMime = null;
        byte[] imageBytes = ev.imageBytesCopy();
        if (imageBytes != null && imageBytes.length > 0 && !ev.flagSecure()) {
            String mime = (ev.mimeType() != null && ev.mimeType().toLowerCase(Locale.ROOT).startsWith("image/"))
                    ? ev.mimeType().toLowerCase(Locale.ROOT) : "image/jpeg";
            OptionalLong dHashOpt = OptionalLong.empty();
            try {
                dHashOpt = LoopDetector.computeDHash(imageBytes);
            } catch (Throwable ignored) {
                // AOT mobile isolates without AWT still persist frames cleanly without dHash dedup.
            }
            boolean reused = false;
            if (dHashOpt.isPresent() && lastDHash != null && !lastFrameFile.isBlank()
                    && Files.isRegularFile(framesDir.resolve(lastFrameFile))
                    && LoopDetector.hammingDistance(lastDHash, dHashOpt.getAsLong()) == 0) {
                storedFrame = lastFrameFile;
                storedMime = lastMime;
                reused = true;
            }
            if (!reused) {
                uniqueFrames++;
                String ext = mime.contains("png") ? "png" : "jpg";
                storedFrame = String.format(Locale.ROOT, "f-%05d.%s", uniqueFrames, ext);
                storedMime = mime;
                Files.write(framesDir.resolve(storedFrame), imageBytes);
                lastFrameFile = storedFrame;
                lastMime = mime;
                if (dHashOpt.isPresent()) {
                    lastDHash = dHashOpt.getAsLong();
                }
            }
        } else if (!ev.flagSecure() && !lastFrameFile.isBlank()) {
            // Action without a new screenshot inherits the most recent frame so the scrubber keeps visual context
            storedFrame = lastFrameFile;
            storedMime = lastMime;
        }

        ObjectNode event = MAPPER.createObjectNode();
        event.put("schemaVersion", ev.schemaVersion());
        event.put("seq", nextSeq);
        event.put("tsMs", ev.timestampMs());
        event.put("surface", surfaceWire);
        event.put("source", ev.source() == null || ev.source().isBlank() ? "manual" : ev.source());
        event.put("action", ev.action() == null || ev.action().isBlank() ? "frame" : ev.action());
        if (ev.sessionId() != null && !ev.sessionId().isBlank()) event.put("sessionId", ev.sessionId());
        if (ev.turnId() != null && !ev.turnId().isBlank()) event.put("turnId", ev.turnId());
        if (ev.callId() != null && !ev.callId().isBlank()) event.put("callId", ev.callId());
        if (ev.provider() != null && !ev.provider().isBlank()) event.put("provider", ev.provider());
        if (ev.model() != null && !ev.model().isBlank()) event.put("model", ev.model());
        if (ev.backend() != null && !ev.backend().isBlank()) event.put("backend", ev.backend());
        if (ev.x() != null) event.put("x", ev.x());
        if (ev.y() != null) event.put("y", ev.y());
        if (ev.endX() != null) event.put("endX", ev.endX());
        if (ev.endY() != null) event.put("endY", ev.endY());
        if (ev.coordMode() != null && !ev.coordMode().isBlank()) event.put("coordMode", ev.coordMode());
        if (ev.ref() != null && !ev.ref().isBlank()) event.put("ref", ev.ref());
        if (ev.urlOrApp() != null && !ev.urlOrApp().isBlank()) event.put("urlOrApp", ev.urlOrApp());
        if (ev.text() != null && !ev.text().isEmpty()) {
            event.put("text", ev.text().length() > 256 ? ev.text().substring(0, 256) : ev.text());
        }
        if (ev.key() != null && !ev.key().isBlank()) event.put("key", ev.key());
        if (ev.latencyMs() > 0L) event.put("latencyMs", ev.latencyMs());
        if (ev.isError()) event.put("isError", true);
        if (ev.redacted()) event.put("redacted", true);
        if (ev.flagSecure()) event.put("flagSecure", true);
        if (ev.output() != null && !ev.output().isBlank()) {
            event.put("output", ev.output().length() > 256 ? ev.output().substring(0, 256) : ev.output());
        }
        if (ev.a11ySummary() != null && !ev.a11ySummary().isBlank()) {
            event.put("a11ySummary", ev.a11ySummary().length() > 512 ? ev.a11ySummary().substring(0, 512) : ev.a11ySummary());
        }
        if (storedFrame != null) {
            event.put("frameFile", storedFrame);
            event.put("mimeType", storedMime);
        }
        if (ev.width() > 0) event.put("width", ev.width());
        if (ev.height() > 0) event.put("height", ev.height());

        Files.writeString(eventsPath, MAPPER.writeValueAsString(event) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);

        meta.put("eventCount", nextSeq);
        meta.put("uniqueFrames", uniqueFrames);
        if (!lastFrameFile.isBlank()) {
            meta.put("lastFrameFile", lastFrameFile);
            meta.put("lastMimeType", lastMime);
        }
        if (lastDHash != null) meta.put("lastDHash", lastDHash);
        Files.writeString(metaPath, MAPPER.writeValueAsString(meta), StandardCharsets.UTF_8);

        pruneOldRecordings(DEFAULT_MAX_RECORDINGS);
        return event;
    }

    /** Convenience helper accepting a {@link ToolResult.ImageContent} (base64). */
    public ObjectNode appendToolImageEvent(String recordingId, String target, String backend, String source,
                                           String action, JsonNode params, String output,
                                           ToolResult.ImageContent img) throws IOException {
        byte[] bytes = null;
        String mime = null;
        int w = 0;
        int h = 0;
        if (img != null && img.base64Data() != null && !img.base64Data().isBlank()) {
            bytes = Base64.getDecoder().decode(img.base64Data().strip());
            mime = img.mimeType();
            w = img.width();
            h = img.height();
        }
        Double x = (params != null && params.has("x") && params.get("x").isNumber()) ? params.get("x").asDouble() : null;
        Double y = (params != null && params.has("y") && params.get("y").isNumber()) ? params.get("y").asDouble() : null;
        String coordMode = params != null ? params.path("coord_mode").asText(null) : null;
        String text = params != null && params.has("text") ? params.path("text").asText(null) : null;
        String key = params != null && params.has("key") ? params.path("key").asText(null) : null;
        return appendEvent(recordingId, new EventInput(
                target, backend, source, action, x, y, coordMode, text, key, output, mime, bytes, w, h));
    }

    /**
     * Standardized helper for all computer-use tools ({@code computer}, {@code browser},
     * {@code phone}, {@code peer_host_computer}) to emit a v1 {@link ComputerUseEvent}
     * through the context's {@link ComputerUseRecorder}.
     */
    public static void recordToolInvocation(
            ToolContext context,
            ComputerUseEvent.Surface surface,
            String target,
            String backend,
            String source,
            String action,
            JsonNode params,
            ToolResult result,
            long latencyMs) {
        if (result == null || "status".equalsIgnoreCase(action)) return;
        ComputerUseRecorder recorder = context != null ? context.getComputerUseRecorder() : sharedRecorder();
        if (recorder == null || recorder.mode() == RecordingMode.OFF) return;
        String sid = context != null ? context.getSessionId() : null;
        if ((sid == null || sid.isBlank()) && (target == null || target.isBlank())) return;

        byte[] imgBytes = null;
        String mime = null;
        int w = 0;
        int h = 0;
        if (result.hasImages()) {
            ToolResult.ImageContent img = result.getImages().get(0);
            if (img != null && img.base64Data() != null && !img.base64Data().isBlank()) {
                try {
                    imgBytes = Base64.getDecoder().decode(img.base64Data().strip());
                    mime = img.mimeType();
                    w = img.width();
                    h = img.height();
                } catch (IllegalArgumentException ignored) {
                    // malformed base64 — record metadata without frame bytes
                }
            }
        }
        String outText = result.getOutput();
        boolean flagSecure = outText != null && outText.contains("FLAG_SECURE");
        String ref = firstNonBlank(params, "ref", "selector");
        String urlOrApp = firstNonBlank(params, "url", "package", "app");
        String a11ySummary = ("snapshot".equalsIgnoreCase(action) && outText != null) ? outText : null;

        ComputerUseEvent.Builder b = ComputerUseEvent.builder(surface, action)
                .sessionId(sid)
                .recordingId((sid == null || sid.isBlank()) ? "peer-" + (target == null ? "remote" : target) : null)
                .provider(context != null ? context.getActiveProvider() : null)
                .model(context != null ? context.getActiveModel() : null)
                .target(target != null ? target : "local")
                .backend(backend)
                .source(source != null ? source : "agent")
                .x(optDouble(params, "x"))
                .y(optDouble(params, "y"))
                .endX(optDouble(params, "end_x"))
                .endY(optDouble(params, "end_y"))
                .coordMode(params != null ? params.path("coord_mode").asText(null) : null)
                .ref(ref)
                .text(params != null && params.has("text") ? params.path("text").asText(null) : null)
                .key(params != null && params.has("key") ? params.path("key").asText(null) : null)
                .urlOrApp(urlOrApp)
                .latencyMs(latencyMs)
                .isError(result.isError())
                .output(outText)
                .a11ySummary(a11ySummary)
                .flagSecure(flagSecure);
        if (imgBytes != null && imgBytes.length > 0) {
            b.image(mime, imgBytes, w, h);
        }
        recorder.record(b.build());
    }

    private static Double optDouble(JsonNode params, String field) {
        return (params != null && params.has(field) && params.get(field).isNumber())
                ? params.get(field).asDouble() : null;
    }

    private static String firstNonBlank(JsonNode params, String... fields) {
        if (params == null) return null;
        for (String f : fields) {
            if (params.has(f)) {
                String v = params.path(f).asText("");
                if (!v.isBlank()) return v;
            }
        }
        return null;
    }

    public ObjectNode listRecordings() throws IOException {
        return listRecordings(null);
    }

    public ObjectNode listRecordings(String surfaceFilter) throws IOException {
        String normalizedFilter = (surfaceFilter == null || surfaceFilter.isBlank()
                || "all".equalsIgnoreCase(surfaceFilter.trim()))
                ? null : surfaceFilter.trim().toLowerCase(Locale.ROOT);
        ObjectNode out = MAPPER.createObjectNode().put("ok", true);
        if (normalizedFilter != null) out.put("surfaceFilter", normalizedFilter);
        ArrayNode arr = out.putArray("recordings");
        if (!Files.isDirectory(rootDir)) {
            return out;
        }
        List<ObjectNode> metas = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(rootDir)) {
            for (Path dir : dirs.toList()) {
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
                Path metaPath = dir.resolve("meta.json");
                if (!Files.isRegularFile(metaPath)) continue;
                try {
                    JsonNode node = MAPPER.readTree(Files.readString(metaPath, StandardCharsets.UTF_8));
                    if (node instanceof ObjectNode obj) {
                        if (normalizedFilter != null && !matchesSurface(obj, normalizedFilter)) {
                            continue;
                        }
                        metas.add(obj);
                    }
                } catch (IOException ignored) {
                    // skip corrupt meta
                }
            }
        }
        metas.sort(Comparator.comparing((ObjectNode o) -> o.path("updatedAt").asText("")).reversed());
        metas.forEach(arr::add);
        return out;
    }

    private static boolean matchesSurface(ObjectNode meta, String filter) {
        String primary = meta.path("surface").asText("desktop").trim().toLowerCase(Locale.ROOT);
        if (filter.equals(primary)) return true;
        JsonNode surfaces = meta.path("surfaces");
        if (surfaces.isArray()) {
            for (JsonNode s : surfaces) {
                if (filter.equals(s.asText("").trim().toLowerCase(Locale.ROOT))) return true;
            }
        }
        return false;
    }

    /**
     * Export a recorded computer-use trajectory as canonical v1 JSONL ({@code format="jsonl"})
     * or as a {@code GuiGroundingRunner}-compatible JSONL dataset ({@code format="grounding"}).
     */
    public ObjectNode exportRecording(String recordingId, String format, Path outPath) throws IOException {
        String id = validateRecordingId(recordingId);
        Path dir = resolveRecordingDir(id);
        ObjectNode loaded = loadRecording(id);
        String normFormat = (format == null || format.isBlank()) ? "jsonl" : format.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        int exported = 0;

        JsonNode events = loaded.path("events");
        if ("grounding".equals(normFormat)) {
            for (JsonNode ev : events) {
                String action = ev.path("action").asText("").toLowerCase(Locale.ROOT);
                if (!List.of("click", "double_click", "right_click", "click_xy", "tap", "long_press").contains(action)) {
                    continue;
                }
                if (!ev.has("x") || !ev.has("y") || !ev.hasNonNull("frameFile")) continue;
                String frameFile = ev.path("frameFile").asText("");
                Path framePath = dir.resolve("frames").resolve(frameFile).toAbsolutePath().normalize();
                if (!Files.isRegularFile(framePath)) continue;
                int w = ev.path("width").asInt(1280);
                int h = ev.path("height").asInt(800);
                double rawX = ev.path("x").asDouble();
                double rawY = ev.path("y").asDouble();
                String cm = ev.path("coordMode").asText("pixel");
                int px = cm.toLowerCase(Locale.ROOT).startsWith("norm") ? (int) Math.round((rawX / 1000.0) * w) : (int) Math.round(rawX);
                int py = cm.toLowerCase(Locale.ROOT).startsWith("norm") ? (int) Math.round((rawY / 1000.0) * h) : (int) Math.round(rawY);
                int half = Math.max(16, Math.min(w, h) / 36);
                ObjectNode row = MAPPER.createObjectNode();
                row.put("id", id + "::seq-" + ev.path("seq").asInt());
                row.put("app", ev.path("urlOrApp").asText(ev.path("surface").asText("desktop")));
                row.put("category", action);
                String ref = ev.path("ref").asText("");
                String outText = ev.path("output").asText("");
                String instruction = !ref.isBlank()
                        ? "Target " + ref + " (" + action + ")"
                        : (!outText.isBlank() ? outText : "Perform " + action + " at recorded target");
                row.put("instruction", instruction);
                row.put("image_path", framePath.toString());
                row.put("width", w);
                row.put("height", h);
                ArrayNode bbox = row.putArray("bbox");
                bbox.add(Math.max(0, px - half));
                bbox.add(Math.max(0, py - half));
                bbox.add(Math.min(w, px + half));
                bbox.add(Math.min(h, py + half));
                sb.append(MAPPER.writeValueAsString(row)).append('\n');
                exported++;
            }
        } else {
            for (JsonNode ev : events) {
                sb.append(MAPPER.writeValueAsString(ev)).append('\n');
                exported++;
            }
        }

        ObjectNode result = MAPPER.createObjectNode()
                .put("ok", true)
                .put("recordingId", id)
                .put("format", normFormat)
                .put("exportedCount", exported);
        if (outPath != null) {
            Path abs = outPath.toAbsolutePath().normalize();
            if (abs.getParent() != null) Files.createDirectories(abs.getParent());
            Files.writeString(abs, sb.toString(), StandardCharsets.UTF_8);
            result.put("outputPath", abs.toString());
        } else {
            result.put("content", sb.toString());
        }
        return result;
    }

    public ObjectNode loadRecording(String recordingId) throws IOException {
        String id = validateRecordingId(recordingId);
        Path dir = resolveRecordingDir(id);
        Path metaPath = dir.resolve("meta.json");
        if (!Files.isRegularFile(metaPath)) {
            throw new IOException("Recording not found: " + id);
        }
        ObjectNode out = MAPPER.createObjectNode().put("ok", true);
        out.set("meta", MAPPER.readTree(Files.readString(metaPath, StandardCharsets.UTF_8)));
        ArrayNode events = out.putArray("events");
        Path eventsPath = dir.resolve("events.jsonl");
        if (Files.isRegularFile(eventsPath)) {
            for (String line : Files.readAllLines(eventsPath, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    events.add(MAPPER.readTree(line));
                } catch (IOException ignored) {
                    // skip malformed trailing line
                }
            }
        }
        return out;
    }

    public Path resolveFramePath(String recordingId, String frameFile) throws IOException {
        String id = validateRecordingId(recordingId);
        String file = validateFrameFile(frameFile);
        Path dir = resolveRecordingDir(id);
        Path frame = dir.resolve("frames").resolve(file).toAbsolutePath().normalize();
        if (!frame.startsWith(dir) || !Files.isRegularFile(frame, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Frame not found: " + id + "/" + file);
        }
        return frame;
    }

    public ObjectNode deleteRecording(String recordingId) throws IOException {
        String id = validateRecordingId(recordingId);
        Path dir = resolveRecordingDir(id);
        boolean deleted = false;
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            deleteRecursively(dir);
            deleted = true;
        }
        return MAPPER.createObjectNode().put("ok", true).put("recordingId", id).put("deleted", deleted);
    }

    private Path resolveRecordingDir(String validatedId) throws IOException {
        Path dir = rootDir.resolve(validatedId).toAbsolutePath().normalize();
        if (!dir.startsWith(rootDir)) {
            throw new IOException("Path escapes replay store root");
        }
        return dir;
    }

    private void pruneOldRecordings(int maxKeep) {
        if (maxKeep <= 0 || !Files.isDirectory(rootDir)) return;
        try {
            List<Path> dirs;
            try (Stream<Path> s = Files.list(rootDir)) {
                dirs = s.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).toList();
            }
            if (dirs.size() <= maxKeep) return;
            List<Path> sorted = new ArrayList<>(dirs);
            sorted.sort(Comparator.comparingLong(p -> {
                try {
                    Path meta = p.resolve("meta.json");
                    return Files.exists(meta) ? Files.getLastModifiedTime(meta).toMillis() : 0L;
                } catch (IOException e) {
                    return 0L;
                }
            }));
            for (int i = 0; i < sorted.size() - maxKeep; i++) {
                deleteRecursively(sorted.get(i));
            }
        } catch (IOException ignored) {
            // best-effort retention
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }
}
