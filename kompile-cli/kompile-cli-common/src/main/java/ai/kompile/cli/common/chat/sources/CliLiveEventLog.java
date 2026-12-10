/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.common.chat.sources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Lightweight per-session NDJSON live event journal ({@code conversations/<id>/live-events.jsonl})
 * enabling direct real-time pairing between a running terminal {@code kompile chat} CLI session
 * and a monitoring web chat pane.
 *
 * <p>Each new turn truncates the file so disk usage stays bounded to a single active turn.
 * All writes are best-effort and never throw into the active CLI turn.</p>
 */
public final class CliLiveEventLog {

    public static final String FILE_NAME = "live-events.jsonl";
    private static final long MAX_FILE_BYTES = 2L * 1024 * 1024;
    private static final int MAX_PREVIEW_CHARS = 400;
    private static final int MAX_INPUT_CHARS = 240;

    public record LiveTurnSnapshot(
            String userPrompt,
            ChatSourceAdapter.RichTurn assistantTurn,
            boolean inProgress,
            long lastModifiedMillis) { }

    private CliLiveEventLog() { }

    public static Path logFile(Path conversationsDir, String sessionId) {
        if (conversationsDir == null || !isSafeSessionId(sessionId)) {
            return null;
        }
        return conversationsDir.toAbsolutePath().normalize().resolve(sessionId).resolve(FILE_NAME);
    }

    public static void turnStart(Path conversationsDir, String sessionId, String userPrompt) {
        Path file = logFile(conversationsDir, sessionId);
        if (file == null) return;
        try {
            Path dir = file.getParent();
            Files.createDirectories(dir);
            Path ownerPid = dir.resolve("owner.pid");
            if (!isOwnerPidAlive(ownerPid)) {
                Files.writeString(ownerPid, Long.toString(ProcessHandle.current().pid()) + "\n",
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            }
            ObjectNode ev = ChatAdapterSupport.MAPPER.createObjectNode();
            ev.put("type", "turn_start");
            ev.put("ts", System.currentTimeMillis());
            String cleanedPrompt = stripPromptWrappers(userPrompt);
            if (cleanedPrompt != null && !cleanedPrompt.isBlank()) {
                ev.put("prompt", truncate(cleanedPrompt, 4000));
            }
            String line = ChatAdapterSupport.MAPPER.writeValueAsString(ev) + "\n";
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException | RuntimeException ignored) {
            // Best-effort live telemetry; never disturb the active CLI turn.
        }
    }

    private static boolean isOwnerPidAlive(Path ownerPid) {
        if (!Files.isRegularFile(ownerPid)) {
            return false;
        }
        try {
            long pid = Long.parseLong(Files.readString(ownerPid, StandardCharsets.UTF_8).strip());
            return pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        } catch (IOException | NumberFormatException ignored) {
            return false;
        }
    }

    /**
     * Strips injected prompt wrappers ({@code <memory_context>} and {@code <kompile_reminders>})
     * so live transcript previews and duplicate-turn checks see the user's actual message.
     */
    public static String stripPromptWrappers(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String cleaned = stripXmlBlock(text, "<memory_context>", "</memory_context>");
        cleaned = stripXmlBlock(cleaned, "<kompile_reminders>", "</kompile_reminders>");
        String trimmed = cleaned.trim();
        return trimmed.isEmpty() ? text.trim() : trimmed;
    }

    private static String stripXmlBlock(String text, String openTag, String closeTag) {
        String current = text;
        while (true) {
            int start = current.indexOf(openTag);
            if (start < 0) {
                return current;
            }
            int end = current.indexOf(closeTag, start + openTag.length());
            if (end < 0) {
                return current;
            }
            current = current.substring(0, start) + current.substring(end + closeTag.length());
        }
    }

    public static void thinking(Path conversationsDir, String sessionId, String delta) {
        if (delta == null || delta.isEmpty()) return;
        ObjectNode ev = ChatAdapterSupport.MAPPER.createObjectNode();
        ev.put("type", "thinking");
        ev.put("text", delta);
        appendEvent(conversationsDir, sessionId, ev);
    }

    public static void chunk(Path conversationsDir, String sessionId, String delta) {
        if (delta == null || delta.isEmpty()) return;
        ObjectNode ev = ChatAdapterSupport.MAPPER.createObjectNode();
        ev.put("type", "chunk");
        ev.put("text", delta);
        appendEvent(conversationsDir, sessionId, ev);
    }

    public static void toolStart(Path conversationsDir, String sessionId, String callId,
                                 String toolName, String rawInput) {
        ObjectNode ev = ChatAdapterSupport.MAPPER.createObjectNode();
        ev.put("type", "tool_start");
        ev.put("callId", callId == null ? "" : callId);
        ev.put("tool", toolName == null ? "tool" : toolName);
        ev.put("input", truncate(rawInput, MAX_INPUT_CHARS));
        appendEvent(conversationsDir, sessionId, ev);
    }

    public static void toolEnd(Path conversationsDir, String sessionId, String callId,
                               String toolName, String rawInput, boolean ok,
                               String preview, String error) {
        ObjectNode ev = ChatAdapterSupport.MAPPER.createObjectNode();
        ev.put("type", "tool_end");
        ev.put("callId", callId == null ? "" : callId);
        ev.put("tool", toolName == null ? "tool" : toolName);
        ev.put("input", truncate(rawInput, MAX_INPUT_CHARS));
        ev.put("ok", ok);
        if (preview != null && !preview.isBlank()) {
            ev.put("preview", truncate(preview, MAX_PREVIEW_CHARS));
        }
        if (error != null && !error.isBlank()) {
            ev.put("error", truncate(error, MAX_PREVIEW_CHARS));
        }
        appendEvent(conversationsDir, sessionId, ev);
    }

    public static void turnEnd(Path conversationsDir, String sessionId) {
        ObjectNode ev = ChatAdapterSupport.MAPPER.createObjectNode();
        ev.put("type", "turn_end");
        ev.put("ts", System.currentTimeMillis());
        appendEvent(conversationsDir, sessionId, ev);
    }

    private static synchronized void appendEvent(Path conversationsDir, String sessionId, ObjectNode ev) {
        Path file = logFile(conversationsDir, sessionId);
        if (file == null) return;
        try {
            if (!Files.exists(file.getParent())) {
                Files.createDirectories(file.getParent());
            }
            if (Files.isRegularFile(file) && Files.size(file) >= MAX_FILE_BYTES) {
                return;
            }
            String line = ChatAdapterSupport.MAPPER.writeValueAsString(ev) + "\n";
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ignored) {
            // Best-effort live telemetry.
        }
    }

    public static Optional<ChatSourceAdapter.SessionFingerprint> fingerprint(Path conversationsDir, String sessionId) {
        Path file = logFile(conversationsDir, sessionId);
        if (file == null || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            long mtime = Files.getLastModifiedTime(file).toMillis();
            long size = Files.size(file);
            return Optional.of(new ChatSourceAdapter.SessionFingerprint(mtime + ":" + size, mtime));
        } catch (IOException ignored) {
            return Optional.empty();
        }
    }

    public static Optional<LiveTurnSnapshot> readSnapshot(
            Path conversationsDir, String sessionId, boolean ownerAlive) {
        Path file = logFile(conversationsDir, sessionId);
        if (file == null || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            long lastMod = Files.getLastModifiedTime(file).toMillis();
            boolean started = false;
            boolean ended = false;
            String userPrompt = null;
            StringBuilder thinking = new StringBuilder();
            StringBuilder content = new StringBuilder();
            Map<String, ChatSourceAdapter.ToolCallView> toolsByKey = new LinkedHashMap<>();
            int anonymousToolSeq = 0;

            try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isBlank()) continue;
                    JsonNode node;
                    try {
                        node = ChatAdapterSupport.MAPPER.readTree(line);
                    } catch (Exception ignored) {
                        continue;
                    }
                    String type = node.path("type").asText("");
                    switch (type) {
                        case "turn_start" -> {
                            started = true;
                            ended = false;
                            userPrompt = node.path("prompt").asText(null);
                            thinking.setLength(0);
                            content.setLength(0);
                            toolsByKey.clear();
                        }
                        case "thinking" -> thinking.append(node.path("text").asText(""));
                        case "chunk" -> content.append(node.path("text").asText(""));
                        case "tool_start" -> {
                            String callId = node.path("callId").asText("");
                            String tool = node.path("tool").asText("tool");
                            String input = node.path("input").asText("");
                            String key = callId.isBlank() ? ("anon-" + (++anonymousToolSeq)) : callId;
                            toolsByKey.put(key, ChatSourceAdapter.ToolCallView.started(
                                    key, tool, input, content.length()));
                        }
                        case "tool_end" -> {
                            String callId = node.path("callId").asText("");
                            String tool = node.path("tool").asText("tool");
                            String input = node.path("input").asText("");
                            boolean ok = node.path("ok").asBoolean(true);
                            String preview = node.path("preview").asText(null);
                            String error = node.path("error").asText(null);
                            String key = callId.isBlank() ? findLastOpenToolKey(toolsByKey, tool) : callId;
                            ChatSourceAdapter.ToolCallView prev = key == null ? null : toolsByKey.get(key);
                            int offset = prev != null && prev.textOffset() != null ? prev.textOffset() : content.length();
                            String finalKey = key == null ? ("anon-" + (++anonymousToolSeq)) : key;
                            toolsByKey.put(finalKey, ChatSourceAdapter.ToolCallView.completed(
                                    finalKey, tool, input.isBlank() && prev != null ? prev.input() : input,
                                    ok, offset, preview, error));
                        }
                        case "turn_end" -> ended = true;
                        default -> { }
                    }
                }
            }
            if (!started && thinking.isEmpty() && content.isEmpty() && toolsByKey.isEmpty()) {
                return Optional.empty();
            }
            boolean inProgress = started && !ended && ownerAlive;
            String thinkingText = thinking.toString().trim();
            ChatSourceAdapter.RichTurn assistant = new ChatSourceAdapter.RichTurn(
                    "assistant",
                    content.toString(),
                    thinkingText.isEmpty() ? null : thinkingText,
                    new ArrayList<>(toolsByKey.values()),
                    lastMod > 0L ? Instant.ofEpochMilli(lastMod) : null,
                    inProgress);
            return Optional.of(new LiveTurnSnapshot(userPrompt, assistant, inProgress, lastMod));
        } catch (IOException | RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private static String findLastOpenToolKey(Map<String, ChatSourceAdapter.ToolCallView> map, String tool) {
        String candidate = null;
        for (Map.Entry<String, ChatSourceAdapter.ToolCallView> e : map.entrySet()) {
            if ("started".equals(e.getValue().status())
                    && (tool == null || tool.equals(e.getValue().tool()))) {
                candidate = e.getKey();
            }
        }
        return candidate;
    }

    private static boolean isSafeSessionId(String id) {
        return id != null && !id.isBlank()
                && id.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*")
                && !id.contains("..");
    }

    private static String truncate(String raw, int max) {
        if (raw == null) return "";
        String clean = raw.replaceAll("\\s+", " ").trim();
        return clean.length() <= max ? clean : clean.substring(0, max - 1).trim() + "…";
    }
}
