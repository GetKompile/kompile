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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.PhoneBackend;
import ai.kompile.cli.main.chat.tools.PhoneTool;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * First-class native CLI command {@code kompile phone} for inspecting connected Android/iOS
 * devices (via ADB or Accessibility Portal HTTP), capturing portrait snapshots/screenshots,
 * and executing mobile gestures ({@code tap}, {@code swipe}, {@code type}, {@code key}, {@code open_app}).
 */
@CommandLine.Command(
        name = "phone",
        description = "Inspect Android/iOS phones via ADB or Accessibility Portal, capture snapshots/screenshots, and execute mobile actions.",
        mixinStandardHelpOptions = true,
        subcommands = {
                PhoneCommand.StatusSub.class,
                PhoneCommand.SnapshotSub.class,
                PhoneCommand.ScreenshotSub.class,
                PhoneCommand.ActionSub.class
        }
)
public class PhoneCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @CommandLine.Spec
    CommandLine.Model.CommandSpec spec;

    @Override
    public Integer call() {
        spec.commandLine().usage(spec.commandLine().getOut());
        return 0;
    }

    static ObjectNode execute(PhoneBackend backend, ObjectNode params) throws Exception {
        PhoneBackend resolved = backend != null ? backend : PhoneBackend.createDefault();
        PhoneBackend.BackendStatus st = resolved.status();
        PhoneTool tool = new PhoneTool(resolved);
        String action = params.path("action").asText("status");

        ObjectNode out = MAPPER.createObjectNode();
        out.put("action", action);
        out.put("backend", st.backendName());
        out.put("deviceId", st.deviceId());
        out.put("available", st.available());
        if (st.screenWidth() > 0) out.put("screenWidth", st.screenWidth());
        if (st.screenHeight() > 0) out.put("screenHeight", st.screenHeight());

        ToolResult result = tool.execute(params, null);
        out.put("ok", !result.isError());
        out.put("output", result.getOutput() == null ? "" : result.getOutput());
        if (result.isError()) {
            out.put("error", result.getOutput() != null ? result.getOutput() : "Failed");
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
        }
        return out;
    }

    private static int emit(CommandLine.Model.CommandSpec spec, ObjectNode res, boolean json) {
        PrintWriter out = spec != null ? spec.commandLine().getOut() : new PrintWriter(System.out, true);
        boolean ok = res.path("ok").asBoolean(false);
        try {
            if (json) {
                out.println(MAPPER.writeValueAsString(res));
            } else {
                out.println(ok ? res.path("output").asText("OK") : "Error: " + res.path("error").asText("Failed"));
            }
            out.flush();
            return ok ? 0 : 1;
        } catch (Exception e) {
            return 1;
        }
    }

    @CommandLine.Command(name = "status", description = "Check connected phone status and screen resolution.", mixinStandardHelpOptions = true)
    public static class StatusSub implements Callable<Integer> {
        @CommandLine.Option(names = "--json") boolean json;
        @CommandLine.Spec CommandLine.Model.CommandSpec spec;
        @Override public Integer call() {
            try { return emit(spec, execute(null, MAPPER.createObjectNode().put("action", "status")), json); }
            catch (Exception e) { return emit(spec, MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage()), json); }
        }
    }

    @CommandLine.Command(name = "snapshot", description = "Capture @eN accessibility tree and optional screenshot.", mixinStandardHelpOptions = true)
    public static class SnapshotSub implements Callable<Integer> {
        @CommandLine.Option(names = "--no-screenshot") boolean noScreenshot;
        @CommandLine.Option(names = "--json") boolean json;
        @CommandLine.Spec CommandLine.Model.CommandSpec spec;
        @Override public Integer call() {
            try {
                ObjectNode p = MAPPER.createObjectNode().put("action", "snapshot").put("include_screenshot", !noScreenshot);
                return emit(spec, execute(null, p), json);
            } catch (Exception e) {
                return emit(spec, MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage()), json);
            }
        }
    }

    @CommandLine.Command(name = "screenshot", description = "Capture a portrait phone screenshot.", mixinStandardHelpOptions = true)
    public static class ScreenshotSub implements Callable<Integer> {
        @CommandLine.Option(names = "--json") boolean json;
        @CommandLine.Spec CommandLine.Model.CommandSpec spec;
        @Override public Integer call() {
            try { return emit(spec, execute(null, MAPPER.createObjectNode().put("action", "screenshot")), json); }
            catch (Exception e) { return emit(spec, MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage()), json); }
        }
    }

    @CommandLine.Command(name = "action", description = "Execute a mobile tap, swipe, type, key, or open_app action.", mixinStandardHelpOptions = true)
    public static class ActionSub implements Callable<Integer> {
        @CommandLine.Option(names = "--action", required = true) String action;
        @CommandLine.Option(names = "--ref") String ref;
        @CommandLine.Option(names = "--x") Double x;
        @CommandLine.Option(names = "--y") Double y;
        @CommandLine.Option(names = "--end-x") Double endX;
        @CommandLine.Option(names = "--end-y") Double endY;
        @CommandLine.Option(names = "--direction") String direction;
        @CommandLine.Option(names = "--text") String text;
        @CommandLine.Option(names = "--key") String key;
        @CommandLine.Option(names = "--package") String pkg;
        @CommandLine.Option(names = "--coord-mode", defaultValue = "pixel") String coordMode = "pixel";
        @CommandLine.Option(names = "--json") boolean json;
        @CommandLine.Spec CommandLine.Model.CommandSpec spec;

        @Override
        public Integer call() {
            try {
                ObjectNode p = MAPPER.createObjectNode().put("action", action.trim().toLowerCase(Locale.ROOT));
                if (ref != null && !ref.isBlank()) p.put("ref", ref.trim());
                if (x != null) p.put("x", x);
                if (y != null) p.put("y", y);
                if (endX != null) p.put("end_x", endX);
                if (endY != null) p.put("end_y", endY);
                if (direction != null && !direction.isBlank()) p.put("direction", direction.trim());
                if (text != null) p.put("text", text);
                if (key != null && !key.isBlank()) p.put("key", key.trim());
                if (pkg != null && !pkg.isBlank()) p.put("package", pkg.trim());
                if (coordMode != null && !coordMode.isBlank()) p.put("coord_mode", coordMode.trim());
                return emit(spec, execute(null, p), json);
            } catch (Exception e) {
                return emit(spec, MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage()), json);
            }
        }
    }
}
