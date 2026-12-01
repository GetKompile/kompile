/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import ai.kompile.cli.common.KompileHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Keeps agy (Antigravity) on Kompile's tools. agy's own file, shell, search and web tools are
 * denied by a {@code PreToolUse} hook whose reason names the Kompile tool that does the job,
 * so the model retries there. The hook lives in a Kompile-owned workspace the launch adds with
 * {@code --add-dir}; agy loads each workspace's {@code .agents/hooks.json}.
 * <p>
 * The same workspace carries an {@code AGENTS.md} routing note ({@link #routingNote()}), which
 * agy loads as a context file of an added directory (verified over ACP: with it the model's
 * first call is Kompile's {@code read}, without it agy's {@code read_file}). The note spares
 * the turn the denied call; the hook stays the enforcement. agy does not load
 * {@code .agents/rules/} from an added directory over ACP, so the note is not a rule file.
 * <p>
 * The tool names are agy 1.5.18's: the ACP server's declared tools (verified live) and the
 * {@code init} tool list of its print mode. Tools Kompile has no counterpart for (browser,
 * questions, task tracking, MCP plumbing) stay agy's.
 */
public final class AgyNativeToolGuard {

    /** agy's native tool → the Kompile tool to use instead. */
    public static final Map<String, String> REDIRECTS = redirects();

    static final String HOOK_NAME = "kompile-native-tool-guard";
    private static final ObjectMapper JSON = new ObjectMapper();

    private AgyNativeToolGuard() {
    }

    private static Map<String, String> redirects() {
        Map<String, String> map = new LinkedHashMap<>();
        // agy declares different built-ins per mode: read_file/write_file/edit_file over ACP,
        // view_file/write_to_file/replace_file_content and the rest in print mode.
        map.put("view_file", "read");
        map.put("read_file", "read");
        map.put("run_command", "bash");
        map.put("send_command_input", "process");
        map.put("command_status", "process");
        map.put("write_to_file", "write");
        map.put("write_file", "write");
        map.put("replace_file_content", "edit");
        map.put("multi_replace_file_content", "edit");
        map.put("sed_file", "edit");
        map.put("edit_file", "edit");
        map.put("list_dir", "list");
        map.put("find_by_name", "glob");
        map.put("grep_search", "grep");
        map.put("search_web", "websearch");
        map.put("read_url_content", "webfetch");
        return Collections.unmodifiableMap(map);
    }

    /** The Kompile tools the redirects point at, each once, in redirect order. */
    public static List<String> kompileTools() {
        return REDIRECTS.values().stream().distinct().toList();
    }

    /** What the model is told when it reaches for {@code nativeTool}; null for a tool agy keeps. */
    public static String reason(String nativeTool) {
        String kompile = REDIRECTS.get(nativeTool);
        if (kompile == null) return null;
        String also = switch (kompile) {
            case "bash" -> " Long-running or background commands go through Kompile's `process` tool.";
            case "process" -> " Start, watch and stop commands with Kompile's `process` tool.";
            default -> "";
        };
        return "BLOCKED: agy's " + nativeTool + " is disabled in Kompile. Use Kompile's `" + kompile
                + "` tool instead: mcp_kompile_" + kompile + ", or if that name is not loaded, call_mcp_tool"
                + " with ServerName \"kompile\" and ToolName \"" + kompile + "\"." + also;
    }

    /**
     * The guard workspace's {@code AGENTS.md}: agy's own tools for files, commands, search and
     * the web are refused, and the Kompile tool to call instead for each.
     */
    public static String routingNote() {
        Map<String, List<String>> nativesByKompile = new LinkedHashMap<>();
        REDIRECTS.forEach((nativeTool, kompile) ->
                nativesByKompile.computeIfAbsent(kompile, ignored -> new ArrayList<>()).add(nativeTool));
        StringBuilder note = new StringBuilder("""
                # Kompile tool routing

                This session runs inside Kompile. agy's own tools for files, commands, search and the web
                are disabled here, and every call to one of them is refused. Use the Kompile MCP server's
                tools from the start. Call each one as mcp_kompile_<tool>, or, when that name is not
                loaded, through call_mcp_tool with ServerName "kompile" and ToolName "<tool>".

                """);
        nativesByKompile.forEach((kompile, natives) -> note.append("- `").append(kompile)
                .append("` instead of ").append(String.join(", ", natives)).append('\n'));
        note.append("\nLong-running or background commands go through Kompile's `process` tool.\n");
        return note.toString();
    }

    /** The launch options that turn the guard on: {@code --add-dir <guard workspace>}. */
    public static List<String> launchArguments() throws IOException {
        return List.of("--add-dir", workspace().toString());
    }

    /**
     * Kompile's guard workspace: {@code .agents/hooks.json} with one {@code PreToolUse} entry per
     * redirected tool, each printing its own deny decision ({@code deny-<tool>.json}), and the
     * {@code AGENTS.md} routing note. The hook runs in the directory holding hooks.json.
     */
    public static Path workspace() throws IOException {
        Path workspace = KompileHome.homeDirectory().toPath().resolve("guards").resolve("agy-native-tools");
        Path agents = workspace.resolve(".agents");
        Files.createDirectories(agents);
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        ObjectNode root = JSON.createObjectNode();
        ArrayNode preToolUse = root.putObject(HOOK_NAME).putArray("PreToolUse");
        for (String nativeTool : REDIRECTS.keySet()) {
            String decisionFile = "deny-" + nativeTool + ".json";
            ObjectNode decision = JSON.createObjectNode().put("decision", "deny").put("reason", reason(nativeTool));
            writeIfChanged(agents.resolve(decisionFile), JSON.writeValueAsString(decision) + "\n");
            ObjectNode entry = preToolUse.addObject().put("matcher", "^" + nativeTool + "$");
            entry.putArray("hooks").addObject()
                    .put("type", "command")
                    .put("command", (windows ? "type " : "cat ") + decisionFile)
                    .put("timeout", 10);
        }
        writeIfChanged(agents.resolve("hooks.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
        writeIfChanged(workspace.resolve("AGENTS.md"), routingNote());
        return workspace;
    }

    private static void writeIfChanged(Path file, String content) throws IOException {
        if (Files.isRegularFile(file) && Files.readString(file, StandardCharsets.UTF_8).equals(content)) return;
        Path staging = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
            Files.writeString(staging, content, StandardCharsets.UTF_8);
            try {
                Files.move(staging, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(staging, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(staging);
        }
    }
}
