/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.harness.LoopDetector;
import ai.kompile.cli.main.chat.tools.ComputerBackend;
import ai.kompile.cli.main.chat.tools.ComputerReplayStore;
import ai.kompile.cli.main.chat.tools.ComputerTool;
import ai.kompile.cli.main.chat.tools.ScreenshotCodec;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.sync.PeerConnection;
import ai.kompile.cli.main.sync.PeerHostControlHandler;
import ai.kompile.cli.main.sync.PeerService;
import ai.kompile.cli.main.sync.SyncProtocol;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.concurrent.Callable;

/**
 * First-class CLI command {@code kompile computer} for inspecting desktop/sandbox status,
 * taking screenshots, streaming live MJPEG feeds, managing session replays, and executing
 * bounded pointer/keyboard actions locally or on an authenticated mTLS peer ({@code --peer <name>}).
 */
@CommandLine.Command(
        name = "computer",
        description = "Inspect desktop/sandbox status, take screenshots, stream live MJPEG, inspect replays, or drive actions locally or over a peer.",
        mixinStandardHelpOptions = true,
        subcommands = {
                ComputerCommand.StatusSubcommand.class,
                ComputerCommand.ScreenshotSubcommand.class,
                ComputerCommand.ActionSubcommand.class,
                ComputerCommand.StreamSubcommand.class,
                ComputerCommand.ReplaySubcommand.class
        }
)
public class ComputerCommand implements Callable<Integer> {

    public static final String MJPEG_BOUNDARY = "kompileframe";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @CommandLine.Spec
    CommandLine.Model.CommandSpec spec;

    @Override
    public Integer call() {
        spec.commandLine().usage(spec.commandLine().getOut());
        return 0;
    }

    static ObjectNode executeLocal(ComputerBackend backend, ObjectNode params) throws Exception {
        ComputerBackend resolved = backend != null ? backend : ComputerBackend.createDefault();
        ComputerBackend.BackendStatus st = resolved.status();
        ComputerTool tool = new ComputerTool(resolved);
        String action = params.path("action").asText("status");

        ObjectNode out = MAPPER.createObjectNode();
        out.put("target", "local");
        out.put("action", action);
        out.put("backend", st.backendName());
        out.put("available", st.available());
        out.put("sandboxed", st.backendName() != null && st.backendName().startsWith("docker"));
        if (st.screenWidth() > 0) out.put("screenWidth", st.screenWidth());
        if (st.screenHeight() > 0) out.put("screenHeight", st.screenHeight());
        out.put("detail", st.detail() == null ? "" : st.detail());

        if ("status".equals(action)) {
            out.put("ok", true);
            out.put("output", st.detail() == null ? "" : st.detail());
            return out;
        }

        ToolResult result = tool.execute(params, null);
        out.put("ok", !result.isError());
        out.put("output", result.getOutput() == null ? "" : result.getOutput());
        if (result.isError()) {
            out.put("error", result.getOutput() != null && !result.getOutput().isBlank()
                    ? result.getOutput() : (result.getTitle() == null ? "Failed" : result.getTitle()));
        }
        if (result.hasImages()) {
            ToolResult.ImageContent img = result.getImages().get(0);
            String mime = (img.mimeType() != null && img.mimeType().toLowerCase(Locale.ROOT).startsWith("image/"))
                    ? img.mimeType() : "image/png";
            ObjectNode imgNode = out.putObject("image");
            imgNode.put("mimeType", mime);
            imgNode.put("dataUrl", "data:" + mime + ";base64," + img.base64Data());
            if (img.width() > 0) imgNode.put("width", img.width());
            if (img.height() > 0) imgNode.put("height", img.height());
            if (img.path() != null && !img.path().isBlank()) imgNode.put("path", img.path());
        }
        return out;
    }

    static ObjectNode executePeer(String peerName, ObjectNode params, boolean confirmed) throws Exception {
        Path home = KompileHome.homeDirectory().toPath();
        Path cwd = Path.of("").toAbsolutePath().normalize();
        CoordinationStateManager coord = new CoordinationStateManager(cwd, "computer-cli", MAPPER);
        PeerService peerService = new PeerService(home, cwd, coord);

        ObjectNode req = MAPPER.createObjectNode();
        req.put("action", "host_computer");
        req.put("peer", peerName.trim());
        req.put("subAction", params.path("action").asText("status"));
        if (confirmed) req.put("confirmed", true);
        var fields = params.fields();
        while (fields.hasNext()) {
            var e = fields.next();
            if (!"action".equals(e.getKey())) {
                req.set(e.getKey(), e.getValue().deepCopy());
            }
        }
        ObjectNode resp = peerService.execute(req);
        resp.put("target", peerName.trim());
        return resp;
    }

    /** Stream MJPEG frames from a local {@link ComputerBackend} into {@code out} (testable directly). */
    static int streamLocalMjpeg(ComputerBackend backend, OutputStream out, int fps, int maxFrames,
                                String recordId, ComputerReplayStore replayStore) throws IOException {
        int clampedFps = Math.max(1, Math.min(10, fps));
        long intervalMs = Math.max(100L, 1000L / clampedFps);
        ComputerBackend.BackendStatus st = backend.status();
        if (!st.available()) {
            throw new IOException("Computer backend unavailable: " + st.detail());
        }

        Long lastHash = null;
        long lastEmitMs = 0L;
        int emitted = 0;

        while (!Thread.currentThread().isInterrupted() && (maxFrames <= 0 || emitted < maxFrames)) {
            long start = System.currentTimeMillis();
            byte[] rawPng = backend.captureScreenshot();
            OptionalLong dHash = LoopDetector.computeDHash(rawPng);
            boolean unchanged = dHash.isPresent() && lastHash != null
                    && LoopDetector.hammingDistance(lastHash, dHash.getAsLong()) == 0;
            boolean keepaliveDue = (start - lastEmitMs) >= 2_000L;

            if (!unchanged || emitted == 0 || keepaliveDue) {
                ScreenshotCodec.EncodedScreenshot enc = ScreenshotCodec.encode(rawPng, ScreenshotCodec.Profile.ANTHROPIC, 0);
                byte[] imgBytes = Base64.getDecoder().decode(enc.base64Data());
                String mime = enc.mimeType() != null ? enc.mimeType() : "image/jpeg";
                writeMjpegFrame(out, mime, imgBytes);
                emitted++;
                lastEmitMs = start;
                if (dHash.isPresent()) lastHash = dHash.getAsLong();

                if (recordId != null && !recordId.isBlank() && replayStore != null && (!unchanged || emitted == 1)) {
                    try {
                        replayStore.appendEvent(recordId, new ComputerReplayStore.EventInput(
                                "local", st.backendName(), "stream", "frame",
                                null, null, null, null, null, null,
                                mime, imgBytes, enc.sentWidth(), enc.sentHeight()));
                    } catch (IOException ignored) {
                        // best-effort recording
                    }
                }
            }

            if (maxFrames > 0 && emitted >= maxFrames) break;
            long elapsed = System.currentTimeMillis() - start;
            long sleepMs = intervalMs - elapsed;
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return emitted;
    }

    /** Stream MJPEG frames over ONE persistent mTLS {@link PeerConnection} (zero handshake per frame). */
    static int streamPeerMjpeg(String peerName, OutputStream out, int fps, int maxFrames,
                               String recordId, ComputerReplayStore replayStore) throws Exception {
        int clampedFps = Math.max(1, Math.min(10, fps));
        long intervalMs = Math.max(100L, 1000L / clampedFps);
        Path home = KompileHome.homeDirectory().toPath();
        Path cwd = Path.of("").toAbsolutePath().normalize();
        CoordinationStateManager coord = new CoordinationStateManager(cwd, "computer-stream", MAPPER);
        PeerService peerService = new PeerService(home, cwd, coord);

        Long lastHash = null;
        long lastEmitMs = 0L;
        int emitted = 0;
        int reqId = 1;

        try (PeerConnection conn = peerService.openConnection(peerName)) {
            while (!Thread.currentThread().isInterrupted() && (maxFrames <= 0 || emitted < maxFrames)) {
                long start = System.currentTimeMillis();
                ObjectNode req = SyncProtocol.request(reqId++, PeerHostControlHandler.OP_HOST_COMPUTER);
                req.put("subAction", "screenshot");
                JsonNode resp = conn.request(req);
                if (!resp.path("ok").asBoolean(false)) {
                    throw new IOException(resp.path("error").asText("Peer screenshot failed"));
                }
                JsonNode imgNode = resp.path("image");
                String dataUrl = imgNode.path("dataUrl").asText("");
                int comma = dataUrl.indexOf(',');
                if (comma > 0) {
                    byte[] imgBytes = Base64.getDecoder().decode(dataUrl.substring(comma + 1));
                    String mime = imgNode.path("mimeType").asText("image/jpeg");
                    OptionalLong dHash = LoopDetector.computeDHash(imgBytes);
                    boolean unchanged = dHash.isPresent() && lastHash != null
                            && LoopDetector.hammingDistance(lastHash, dHash.getAsLong()) == 0;
                    boolean keepaliveDue = (start - lastEmitMs) >= 2_000L;

                    if (!unchanged || emitted == 0 || keepaliveDue) {
                        writeMjpegFrame(out, mime, imgBytes);
                        emitted++;
                        lastEmitMs = start;
                        if (dHash.isPresent()) lastHash = dHash.getAsLong();
                        if (recordId != null && !recordId.isBlank() && replayStore != null && (!unchanged || emitted == 1)) {
                            try {
                                replayStore.appendEvent(recordId, new ComputerReplayStore.EventInput(
                                        peerName.trim(), resp.path("backend").asText("peer"), "stream", "frame",
                                        null, null, null, null, null, null,
                                        mime, imgBytes, imgNode.path("width").asInt(0), imgNode.path("height").asInt(0)));
                            } catch (IOException ignored) {
                                // best-effort recording
                            }
                        }
                    }
                }
                if (maxFrames > 0 && emitted >= maxFrames) break;
                long sleepMs = intervalMs - (System.currentTimeMillis() - start);
                if (sleepMs > 0) {
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        return emitted;
    }

    static void writeMjpegFrame(OutputStream out, String mimeType, byte[] bytes) throws IOException {
        String header = "--" + MJPEG_BOUNDARY + "\r\n"
                + "Content-Type: " + mimeType + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static void recordCliResultBestEffort(String recordId, String target, String action,
                                                  ObjectNode params, ObjectNode res) {
        if (recordId == null || recordId.isBlank() || res == null || !res.path("ok").asBoolean(false)) return;
        try {
            byte[] imgBytes = null;
            String mime = null;
            int w = 0;
            int h = 0;
            if (res.has("image")) {
                JsonNode img = res.path("image");
                String dataUrl = img.path("dataUrl").asText("");
                int comma = dataUrl.indexOf(',');
                if (comma > 0) {
                    imgBytes = Base64.getDecoder().decode(dataUrl.substring(comma + 1));
                    mime = img.path("mimeType").asText("image/jpeg");
                    w = img.path("width").asInt(0);
                    h = img.path("height").asInt(0);
                }
            }
            Double x = params != null && params.has("x") ? params.get("x").asDouble() : null;
            Double y = params != null && params.has("y") ? params.get("y").asDouble() : null;
            String coordMode = params != null ? params.path("coord_mode").asText(null) : null;
            String text = params != null && params.has("text") ? params.path("text").asText(null) : null;
            String key = params != null && params.has("key") ? params.path("key").asText(null) : null;
            new ComputerReplayStore().appendEvent(recordId, new ComputerReplayStore.EventInput(
                    target, res.path("backend").asText(""), "manual", action,
                    x, y, coordMode, text, key, res.path("output").asText(""),
                    mime, imgBytes, w, h));
        } catch (Exception ignored) {
            // best-effort recording
        }
    }

    private static int emit(CommandLine.Model.CommandSpec spec, ObjectNode result, boolean json) {
        PrintWriter out = spec != null ? spec.commandLine().getOut() : new PrintWriter(System.out, true);
        PrintWriter err = spec != null ? spec.commandLine().getErr() : new PrintWriter(System.err, true);
        boolean ok = result.path("ok").asBoolean(false);
        try {
            if (json) {
                out.println(MAPPER.writeValueAsString(result));
            } else {
                String target = result.path("target").asText("local");
                String backend = result.path("backend").asText("");
                String msg = ok ? result.path("output").asText("OK")
                        : result.path("error").asText(result.path("output").asText("Failed"));
                out.printf("[%s / %s] %s%n", target, backend, msg);
                if (result.has("image")) {
                    JsonNode img = result.path("image");
                    out.printf("Screenshot: %s (%dx%d)%n",
                            img.path("mimeType").asText("image/png"),
                            img.path("width").asInt(0),
                            img.path("height").asInt(0));
                }
            }
            out.flush();
            return ok ? 0 : 1;
        } catch (Exception e) {
            err.println("Error: " + e.getMessage());
            err.flush();
            return 1;
        }
    }

    @CommandLine.Command(name = "status", description = "Inspect desktop/sandbox availability and screen dimensions.", mixinStandardHelpOptions = true)
    public static class StatusSubcommand implements Callable<Integer> {
        @CommandLine.Option(names = "--peer", description = "Target remote mTLS peer name instead of local host")
        String peer;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @CommandLine.Spec
        CommandLine.Model.CommandSpec spec;

        @Override
        public Integer call() {
            try {
                ObjectNode params = MAPPER.createObjectNode().put("action", "status");
                ObjectNode res = (peer != null && !peer.isBlank())
                        ? executePeer(peer, params, false)
                        : executeLocal(null, params);
                return emit(spec, res, json);
            } catch (Exception e) {
                ObjectNode errNode = MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage());
                return emit(spec, errNode, json);
            }
        }
    }

    @CommandLine.Command(name = "screenshot", description = "Capture a resized screenshot of the desktop or Docker sandbox.", mixinStandardHelpOptions = true)
    public static class ScreenshotSubcommand implements Callable<Integer> {
        @CommandLine.Option(names = "--peer", description = "Target remote mTLS peer name instead of local host")
        String peer;

        @CommandLine.Option(names = "--record", description = "Optional replay recording ID to append this screenshot to")
        String record;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON with inline dataUrl")
        boolean json;

        @CommandLine.Spec
        CommandLine.Model.CommandSpec spec;

        @Override
        public Integer call() {
            try {
                ObjectNode params = MAPPER.createObjectNode().put("action", "screenshot");
                boolean isPeer = peer != null && !peer.isBlank();
                ObjectNode res = isPeer ? executePeer(peer, params, false) : executeLocal(null, params);
                recordCliResultBestEffort(record, isPeer ? peer.trim() : "local", "screenshot", params, res);
                return emit(spec, res, json);
            } catch (Exception e) {
                ObjectNode errNode = MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage());
                return emit(spec, errNode, json);
            }
        }
    }

    @CommandLine.Command(name = "action", description = "Execute a pointer/keyboard action (and optionally capture an updated screenshot).", mixinStandardHelpOptions = true)
    public static class ActionSubcommand implements Callable<Integer> {
        @CommandLine.Option(names = "--action", required = true,
                description = "Action: click, double_click, right_click, move, drag, type, key, scroll, wait, zoom")
        String action;

        @CommandLine.Option(names = "--x", description = "X coordinate")
        Double x;

        @CommandLine.Option(names = "--y", description = "Y coordinate")
        Double y;

        @CommandLine.Option(names = "--end-x", description = "Drag target X coordinate")
        Double endX;

        @CommandLine.Option(names = "--end-y", description = "Drag target Y coordinate")
        Double endY;

        @CommandLine.Option(names = "--width", description = "Crop width (for zoom)")
        Double width;

        @CommandLine.Option(names = "--height", description = "Crop height (for zoom)")
        Double height;

        @CommandLine.Option(names = "--button", description = "Mouse button: left, right, middle")
        String button;

        @CommandLine.Option(names = "--text", description = "Text to type")
        String text;

        @CommandLine.Option(names = "--key", description = "Key combo (e.g. Enter, Tab, Escape, Ctrl+c)")
        String key;

        @CommandLine.Option(names = "--delta-x", description = "Horizontal scroll clicks")
        Integer deltaX;

        @CommandLine.Option(names = "--delta-y", description = "Vertical scroll clicks")
        Integer deltaY;

        @CommandLine.Option(names = "--ms", description = "Wait duration in milliseconds")
        Integer ms;

        @CommandLine.Option(names = "--coord-mode", defaultValue = "pixel",
                description = "Coordinate mode: pixel | normalized-1000")
        String coordMode = "pixel";

        @CommandLine.Option(names = "--peer", description = "Target remote mTLS peer name instead of local host")
        String peer;

        @CommandLine.Option(names = "--record", description = "Optional replay recording ID to append this action to")
        String record;

        @CommandLine.Option(names = "--confirm", description = "Explicitly confirm mutating remote computer input")
        boolean confirm;

        @CommandLine.Option(names = "--with-screenshot", description = "Capture and return an updated screenshot after the action")
        boolean withScreenshot;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @CommandLine.Spec
        CommandLine.Model.CommandSpec spec;

        @Override
        public Integer call() {
            try {
                ObjectNode params = MAPPER.createObjectNode();
                String act = action.trim().toLowerCase(Locale.ROOT);
                params.put("action", act);
                if (x != null) params.put("x", x);
                if (y != null) params.put("y", y);
                if (endX != null) params.put("end_x", endX);
                if (endY != null) params.put("end_y", endY);
                if (width != null) params.put("width", width);
                if (height != null) params.put("height", height);
                if (button != null && !button.isBlank()) params.put("button", button.trim());
                if (text != null) params.put("text", text);
                if (key != null && !key.isBlank()) params.put("key", key.trim());
                if (deltaX != null) params.put("delta_x", deltaX);
                if (deltaY != null) params.put("delta_y", deltaY);
                if (ms != null) params.put("ms", ms);
                if (coordMode != null && !coordMode.isBlank()) params.put("coord_mode", coordMode.trim());
                if (withScreenshot) params.put("withScreenshot", true);

                boolean isPeer = peer != null && !peer.isBlank();
                ObjectNode res;
                if (isPeer) {
                    res = executePeer(peer, params, confirm);
                } else {
                    ComputerBackend backend = ComputerBackend.createDefault();
                    res = executeLocal(backend, params);
                    if (withScreenshot && res.path("ok").asBoolean(false) && !res.has("image")) {
                        ObjectNode shot = executeLocal(backend, MAPPER.createObjectNode().put("action", "screenshot"));
                        if (shot.has("image")) {
                            res.set("image", shot.get("image"));
                        }
                    }
                }
                recordCliResultBestEffort(record, isPeer ? peer.trim() : "local", act, params, res);
                return emit(spec, res, json);
            } catch (Exception e) {
                ObjectNode errNode = MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage());
                return emit(spec, errNode, json);
            }
        }
    }

    @CommandLine.Command(name = "stream", description = "Stream a persistent live MJPEG screen feed to stdout (local or mTLS peer).", mixinStandardHelpOptions = true)
    public static class StreamSubcommand implements Callable<Integer> {
        @CommandLine.Option(names = "--fps", defaultValue = "4", description = "Target frames per second (1..10)")
        int fps = 4;

        @CommandLine.Option(names = "--peer", description = "Target remote mTLS peer name instead of local host")
        String peer;

        @CommandLine.Option(names = "--record", description = "Optional replay recording ID to save streamed frames")
        String record;

        @CommandLine.Option(names = "--max-frames", defaultValue = "0", description = "Stop after N emitted frames (0 = continuous)")
        int maxFrames = 0;

        @CommandLine.Spec
        CommandLine.Model.CommandSpec spec;

        @Override
        public Integer call() {
            ComputerReplayStore store = (record != null && !record.isBlank()) ? new ComputerReplayStore() : null;
            try {
                if (peer != null && !peer.isBlank()) {
                    streamPeerMjpeg(peer, System.out, fps, maxFrames, record, store);
                } else {
                    streamLocalMjpeg(ComputerBackend.createDefault(), System.out, fps, maxFrames, record, store);
                }
                return 0;
            } catch (IOException brokenPipe) {
                // Client disconnect closes stdout cleanly
                return 0;
            } catch (Exception e) {
                PrintWriter err = spec != null ? spec.commandLine().getErr() : new PrintWriter(System.err, true);
                err.println("Error: " + e.getMessage());
                err.flush();
                return 1;
            }
        }
    }

    @CommandLine.Command(
            name = "replay",
            description = "List, inspect, export, or delete recorded computer-use replays.",
            mixinStandardHelpOptions = true,
            subcommands = {
                    ReplaySubcommand.ListCmd.class,
                    ReplaySubcommand.ShowCmd.class,
                    ReplaySubcommand.ExportCmd.class,
                    ReplaySubcommand.DeleteCmd.class
            }
    )
    public static class ReplaySubcommand implements Callable<Integer> {
        @CommandLine.Spec
        CommandLine.Model.CommandSpec spec;

        @Override
        public Integer call() {
            spec.commandLine().usage(spec.commandLine().getOut());
            return 0;
        }

        @CommandLine.Command(name = "list", description = "List saved computer-use replay recordings.", mixinStandardHelpOptions = true)
        public static class ListCmd implements Callable<Integer> {
            @CommandLine.Option(names = "--surface", description = "Filter by surface: desktop | browser | phone | all")
            String surface;

            @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
            boolean json;

            @CommandLine.Spec
            CommandLine.Model.CommandSpec spec;

            @Override
            public Integer call() {
                try {
                    return emit(spec, new ComputerReplayStore().listRecordings(surface), json);
                } catch (Exception e) {
                    return emit(spec, MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage()), json);
                }
            }
        }

        @CommandLine.Command(name = "show", description = "Show timeline events for a saved replay recording.", mixinStandardHelpOptions = true)
        public static class ShowCmd implements Callable<Integer> {
            @CommandLine.Parameters(index = "0", description = "Recording ID")
            String recordingId;

            @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
            boolean json;

            @CommandLine.Spec
            CommandLine.Model.CommandSpec spec;

            @Override
            public Integer call() {
                try {
                    return emit(spec, new ComputerReplayStore().loadRecording(recordingId), json);
                } catch (Exception e) {
                    return emit(spec, MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage()), json);
                }
            }
        }

        @CommandLine.Command(name = "export", description = "Export a saved replay recording as JSONL trajectory or gui-grounding dataset.", mixinStandardHelpOptions = true)
        public static class ExportCmd implements Callable<Integer> {
            @CommandLine.Parameters(index = "0", description = "Recording ID")
            String recordingId;

            @CommandLine.Option(names = "--format", defaultValue = "jsonl", description = "Export format: jsonl | grounding")
            String format = "jsonl";

            @CommandLine.Option(names = "--out", description = "Output file path (omitted -> inline content in JSON)")
            String out;

            @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
            boolean json;

            @CommandLine.Spec
            CommandLine.Model.CommandSpec spec;

            @Override
            public Integer call() {
                try {
                    Path outPath = (out != null && !out.isBlank()) ? Path.of(out.trim()) : null;
                    return emit(spec, new ComputerReplayStore().exportRecording(recordingId, format, outPath), json);
                } catch (Exception e) {
                    return emit(spec, MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage()), json);
                }
            }
        }

        @CommandLine.Command(name = "delete", description = "Delete a saved replay recording.", mixinStandardHelpOptions = true)
        public static class DeleteCmd implements Callable<Integer> {
            @CommandLine.Parameters(index = "0", description = "Recording ID")
            String recordingId;

            @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
            boolean json;

            @CommandLine.Spec
            CommandLine.Model.CommandSpec spec;

            @Override
            public Integer call() {
                try {
                    return emit(spec, new ComputerReplayStore().deleteRecording(recordingId), json);
                } catch (Exception e) {
                    return emit(spec, MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage()), json);
                }
            }
        }
    }
}
