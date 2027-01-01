/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.common.chat.sources.adapters;

import ai.kompile.cli.common.chat.sources.ChatAdapterSupport;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.ExternalVendorPathsStore;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Reader for Gemini CLI's project-scoped JSON session files.
 *
 * <p>Gemini resumes by a 1-based picker index, but the persisted session UUID is
 * still the stable identity used by Kompile's source registry.</p>
 */
public class GeminiAdapter implements ChatSourceAdapter {

    public static final String ID = "gemini";

    protected Path rootDir() {
        Optional<Path> override = ExternalVendorPathsStore.configuredDataDir(ID);
        if (override.isPresent()) {
            Path p = override.get();
            Path tmp = p.resolve("tmp");
            if (Files.isDirectory(tmp)) {
                return tmp;
            }
            return p;
        }
        String env = System.getenv("GEMINI_CLI_HOME");
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env).toAbsolutePath().normalize();
            Path nested = p.resolve(".gemini").resolve("tmp");
            if (Files.isDirectory(nested)) {
                return nested;
            }
            return p.resolve("tmp");
        }
        return ChatAdapterSupport.userHome().resolve(".gemini").resolve("tmp");
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "Gemini CLI";
    }

    @Override
    public SourceInfo discover() {
        Path root = rootDir();
        if (!Files.isDirectory(root)) {
            return SourceInfo.unavailable(id(), displayName(), root.toString(), "directory missing");
        }
        try {
            return SourceInfo.available(id(), displayName(), root.toString(), list().size());
        } catch (IOException e) {
            return SourceInfo.unavailable(id(), displayName(), root.toString(),
                    "sessions unreadable: " + e.getMessage());
        }
    }

    @Override
    public List<ChatSessionSummary> list() throws IOException {
        return listInternal(null);
    }

    @Override
    public List<ChatSessionSummary> list(Path workingDirectory) throws IOException {
        return listInternal(workingDirectory == null
                ? null : workingDirectory.toAbsolutePath().normalize());
    }

    @Override
    public boolean isWorkingDirectoryScopeAuthoritative() {
        return true;
    }

    private List<ChatSessionSummary> listInternal(Path workingDirectory) throws IOException {
        Path root = rootDir();
        if (!Files.isDirectory(root)) {
            return Collections.emptyList();
        }

        List<ChatSessionSummary> sessions = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root, 3)) {
            files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .forEach(path -> {
                        try {
                            ChatSessionSummary summary = toSummary(path);
                            if (summary == null) {
                                return;
                            }
                            if (workingDirectory != null
                                    && !ChatAdapterSupport.pathsEqual(summary.workingDirectory(), workingDirectory)) {
                                return;
                            }
                            sessions.add(summary);
                        } catch (IOException ignored) {
                        }
                    });
        }
        sessions.sort(Comparator.comparingLong(ChatSessionSummary::lastModifiedMillis).reversed());
        return sessions;
    }

    @Override
    public List<ChatTurn> readTurns(String sessionId) throws IOException {
        Path file = findSession(sessionId).orElse(null);
        return file == null ? Collections.emptyList() : parse(file);
    }

    @Override
    public Optional<SessionFingerprint> sessionFingerprint(String sessionId) throws IOException {
        Path file = findSession(sessionId).orElse(null);
        if (file == null || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        long mtime = ChatAdapterSupport.lastModified(file);
        long size = Files.size(file);
        return Optional.of(new SessionFingerprint(mtime + ":" + size, mtime));
    }

    @Override
    public Optional<SessionMetadata> readMetadata(String sessionId) throws IOException {
        Path file = findSession(sessionId).orElse(null);
        if (file == null) {
            return Optional.empty();
        }
        JsonNode root = readRoot(file);
        String model = extractLatestModel(root);
        SessionMetadata meta = new SessionMetadata(model, "google", null, null);
        return meta.isEmpty() ? Optional.empty() : Optional.of(meta);
    }

    @Override
    public List<RichTurn> readRichTurns(String sessionId) throws IOException {
        Path file = findSession(sessionId).orElse(null);
        if (file == null) {
            return Collections.emptyList();
        }
        long mtime = ChatAdapterSupport.lastModified(file);
        boolean recent = mtime > 0L && (System.currentTimeMillis() - mtime) < 15_000L;
        return parseRich(file, recent);
    }

    @Override
    public Optional<Path> resolveWorkingDirectory(String sessionId) throws IOException {
        Path file = findSession(sessionId).orElse(null);
        if (file == null) {
            return Optional.empty();
        }
        String cwd = readRoot(file).path("workingDirectory").asText(null);
        return cwd == null || cwd.isBlank() ? Optional.empty() : Optional.of(Path.of(cwd));
    }

    @Override
    public String resolveTitle(String sessionId) throws IOException {
        for (ChatTurn turn : readTurns(sessionId)) {
            if (turn.isUser() && turn.content() != null && !turn.content().isBlank()) {
                String title = turn.content().trim();
                return title;
            }
        }
        return sessionId;
    }

    private ChatSessionSummary toSummary(Path file) throws IOException {
        JsonNode root = readRoot(file);
        String sessionId = root.path("sessionId").asText(null);
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        String cwd = root.path("workingDirectory").asText(null);
        int count = root.path("messages").isArray() ? root.path("messages").size() : -1;
        String title = resolveTitle(root, sessionId);
        String model = extractLatestModel(root);
        return new ChatSessionSummary(sessionId, id(), title, id(), count,
                Files.getLastModifiedTime(file).toMillis(), cwd, model, "google", null);
    }

    private static String extractLatestModel(JsonNode root) {
        String latest = null;
        String top = root.path("model").asText("");
        if (!top.isBlank()) {
            latest = top.trim();
        }
        JsonNode messages = root.path("messages");
        if (messages.isArray()) {
            for (JsonNode message : messages) {
                String m = message.path("model").asText("");
                if (!m.isBlank()) {
                    latest = m.trim();
                }
            }
        }
        return latest;
    }

    private List<RichTurn> parseRich(Path file, boolean activeHint) throws IOException {
        JsonNode root = readRoot(file);
        JsonNode messages = root.path("messages");
        if (!messages.isArray()) {
            return Collections.emptyList();
        }

        List<RichTurn> turns = new ArrayList<>();
        StringBuilder assistantText = new StringBuilder();
        StringBuilder assistantThinking = new StringBuilder();
        List<ToolCallView> assistantTools = new ArrayList<>();
        Instant assistantTs = null;
        boolean hasAssistant = false;
        int anonSeq = 0;

        for (JsonNode message : messages) {
            String role = ChatAdapterSupport.extractRole(message);
            if (role == null || "system".equalsIgnoreCase(role) || "tool".equalsIgnoreCase(role)) {
                continue;
            }
            Instant timestamp = parseTimestamp(message.path("timestamp").asText(null));
            if ("user".equalsIgnoreCase(role)) {
                if (hasAssistant) {
                    turns.add(buildRichAssistant(assistantText, assistantThinking, assistantTools, assistantTs, false));
                    assistantText.setLength(0);
                    assistantThinking.setLength(0);
                    assistantTools.clear();
                    assistantTs = null;
                    hasAssistant = false;
                }
                String content = ChatAdapterSupport.extractContent(message);
                if (content != null && !content.isBlank()) {
                    turns.add(new RichTurn("user", content, null, List.of(), timestamp, false));
                }
                continue;
            }
            if (!"assistant".equalsIgnoreCase(role)) {
                continue;
            }

            boolean added = false;
            boolean sawVisibleThoughts = false;
            JsonNode thoughts = message.path("thoughts");
            if (thoughts.isArray()) {
                for (JsonNode thought : thoughts) {
                    String piece = formatGeminiThought(thought);
                    if (!piece.isBlank()) {
                        if (!assistantThinking.isEmpty()) assistantThinking.append("\n\n");
                        assistantThinking.append(piece);
                        sawVisibleThoughts = true;
                        added = true;
                    }
                }
            }
            if (!sawVisibleThoughts) {
                long thoughtTokens = message.path("tokens").path("thoughts").asLong(0L);
                if (thoughtTokens > 0L) {
                    String note = "Thinking (" + thoughtTokens + " tokens)";
                    if (!assistantThinking.toString().contains(note)) {
                        if (!assistantThinking.isEmpty()) assistantThinking.append("\n\n");
                        assistantThinking.append(note);
                    }
                    added = true;
                }
            }

            JsonNode toolCalls = message.path("toolCalls");
            if (toolCalls.isArray()) {
                for (JsonNode tc : toolCalls) {
                    String name = firstNonBlank(
                            tc.path("displayName").asText(""),
                            tc.path("name").asText(""),
                            "tool");
                    String callId = tc.path("id").asText("");
                    if (callId.isBlank()) {
                        callId = "gemini-tool-" + (++anonSeq);
                    }
                    String args = tc.has("args")
                            ? ChatSourceAdapter.formatToolPayload(tc.path("args"), ChatSourceAdapter.MAX_RICH_TOOL_INPUT_CHARS)
                            : "";
                    String status = tc.path("status").asText("").toLowerCase(Locale.ROOT);
                    String displayResult = tc.path("resultDisplay").asText("");
                    if (displayResult.isBlank() && tc.has("result")) {
                        displayResult = ChatSourceAdapter.formatToolPayload(tc.path("result"), ChatSourceAdapter.MAX_RICH_TOOL_OUTPUT_CHARS);
                    }
                    boolean running = "running".equals(status) || "pending".equals(status) || "in_progress".equals(status);
                    boolean error = "error".equals(status) || "failed".equals(status);
                    if (running) {
                        assistantTools.add(ToolCallView.started(callId, name, args, assistantText.length()));
                    } else {
                        String trimmedResult = ChatSourceAdapter.truncateToolText(displayResult, ChatSourceAdapter.MAX_RICH_TOOL_OUTPUT_CHARS);
                        assistantTools.add(ToolCallView.completed(
                                callId, name, args, !error, assistantText.length(),
                                error ? null : (trimmedResult.isBlank() ? null : trimmedResult),
                                error ? (trimmedResult.isBlank() ? "Tool error" : trimmedResult) : null));
                    }
                    added = true;
                }
            }

            String content = ChatAdapterSupport.extractContent(message);
            if (content != null && !content.isBlank()) {
                if (!assistantText.isEmpty()) assistantText.append("\n\n");
                assistantText.append(content);
                added = true;
            }
            if (added) {
                hasAssistant = true;
                if (timestamp != null) assistantTs = timestamp;
            }
        }

        if (hasAssistant) {
            boolean hasOpenTool = assistantTools.stream().anyMatch(t -> "started".equals(t.status()));
            turns.add(buildRichAssistant(
                    assistantText, assistantThinking, assistantTools, assistantTs,
                    hasOpenTool || activeHint));
        }
        return turns;
    }

    private static RichTurn buildRichAssistant(
            StringBuilder text, StringBuilder thinking, List<ToolCallView> tools,
            Instant timestamp, boolean streaming) {
        String think = thinking.toString().trim();
        return new RichTurn(
                "assistant",
                text.toString(),
                think.isEmpty() ? null : think,
                List.copyOf(tools),
                timestamp,
                streaming);
    }

    private static String formatGeminiThought(JsonNode thought) {
        if (thought == null || thought.isNull() || thought.isMissingNode()) {
            return "";
        }
        if (thought.isTextual()) {
            return thought.asText("").trim();
        }
        String subject = thought.path("subject").asText("").trim();
        String description = firstNonBlank(
                thought.path("description").asText(""),
                thought.path("text").asText(""),
                thought.path("content").asText(""));
        if (!subject.isBlank() && !description.isBlank()) {
            return "**" + subject + "**\n" + description.trim();
        }
        return !description.isBlank() ? description.trim() : subject;
    }

    private static Instant parseTimestamp(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return Instant.parse(raw);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }

    private static String summarizeGeminiNode(JsonNode node, int maxLen) {
        if (node == null || node.isNull() || node.isMissingNode()) return "";
        String raw = node.isTextual() ? node.asText("") : node.toString();
        return truncateGemini(raw, maxLen);
    }

    private static String truncateGemini(String text, int maxLen) {
        if (text == null) return "";
        String trimmed = text.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen) + "…";
    }

    private String resolveTitle(JsonNode root, String fallback) {
        JsonNode messages = root.path("messages");
        if (!messages.isArray()) {
            return fallback;
        }
        for (JsonNode message : messages) {
            String role = ChatAdapterSupport.extractRole(message);
            String content = ChatAdapterSupport.extractContent(message);
            if ("user".equals(role) && content != null && !content.isBlank()) {
                String title = content.trim();
                return title;
            }
        }
        return fallback;
    }

    private List<ChatTurn> parse(Path file) throws IOException {
        JsonNode root = readRoot(file);
        JsonNode messages = root.path("messages");
        if (!messages.isArray()) {
            return Collections.emptyList();
        }

        List<ChatTurn> turns = new ArrayList<>();
        for (JsonNode message : messages) {
            String role = ChatAdapterSupport.extractRole(message);
            String content = ChatAdapterSupport.extractContent(message);
            if (role == null || content == null || content.isBlank()
                    || "system".equalsIgnoreCase(role) || "tool".equalsIgnoreCase(role)) {
                continue;
            }
            Instant timestamp = null;
            String rawTimestamp = message.path("timestamp").asText(null);
            if (rawTimestamp != null && !rawTimestamp.isBlank()) {
                try {
                    timestamp = Instant.parse(rawTimestamp);
                } catch (RuntimeException ignored) {
                }
            }
            turns.add(new ChatTurn(role, content, timestamp));
        }
        return turns;
    }

    private JsonNode readRoot(Path file) throws IOException {
        return ChatAdapterSupport.MAPPER.readTree(file.toFile());
    }

    private Optional<Path> findSession(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank() || !Files.isDirectory(rootDir())) {
            return Optional.empty();
        }
        try (Stream<Path> files = Files.walk(rootDir(), 3)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .filter(path -> sessionMatches(path, sessionId))
                    .findFirst();
        }
    }

    private boolean sessionMatches(Path file, String sessionId) {
        try {
            return sessionId.equals(readRoot(file).path("sessionId").asText(null));
        } catch (IOException ignored) {
            return false;
        }
    }

    static String projectHash(Path workingDirectory) {
        String value = workingDirectory.toAbsolutePath().normalize().toString();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                result.append(String.format(Locale.ROOT, "%02x", b));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
