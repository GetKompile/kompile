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
import org.sqlite.SQLiteConfig;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Reads Antigravity CLI ({@code agy}) session state from
 * {@code ~/.gemini/antigravity-cli}.
 * <p>
 * Layout:
 * <ul>
 *   <li>{@code conversation_summaries.db}: live SQLite catalog with title, preview,
 *       step count, workspace URIs, timestamps, and parent/nesting metadata.</li>
 *   <li>{@code brain/<uuid>/.system_generated/logs/transcript.jsonl}: readable JSONL
 *       transcript with {@code USER_INPUT} and {@code PLANNER_RESPONSE} steps.</li>
 *   <li>{@code cache/conversation_metadata.json} &amp; {@code cache/last_conversations.json}:
 *       legacy/desktop metadata projection kept as a fallback for older sessions.</li>
 * </ul>
 */
public class AgyAdapter implements ChatSourceAdapter {

    public static final String ID = "agy";

    private static final String UNAVAILABLE_TURNS =
            "agy transcript.jsonl not found for this conversation; "
                    + "resume with `agy --conversation <id>`.";

    private static final String USER_REQUEST_OPEN = "<USER_REQUEST>";
    private static final String USER_REQUEST_CLOSE = "</USER_REQUEST>";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "Antigravity CLI";
    }

    /** Root of the CLI's state: override, {@code AGY_HOME}, or {@code ~/.gemini/antigravity-cli}. */
    protected Path rootDir() {
        Optional<Path> override = ExternalVendorPathsStore.configuredDataDir(ID);
        if (override.isPresent()) {
            return override.get();
        }
        String env = System.getenv("AGY_HOME");
        if (env == null || env.isBlank()) {
            env = System.getenv("ANTIGRAVITY_HOME");
        }
        if (env != null && !env.isBlank()) {
            return Path.of(env).toAbsolutePath().normalize();
        }
        Path primary = ChatAdapterSupport.userHome().resolve(".gemini").resolve("antigravity-cli");
        if (Files.isDirectory(primary)) {
            return primary;
        }
        Path desktop = ChatAdapterSupport.userHome().resolve(".gemini").resolve("antigravity");
        if (Files.isDirectory(desktop)) {
            return desktop;
        }
        return primary;
    }

    protected Path summariesDb() {
        return rootDir().resolve("conversation_summaries.db");
    }

    protected Path brainDir() {
        return rootDir().resolve("brain");
    }

    protected Path metadataCache() {
        return rootDir().resolve("cache").resolve("conversation_metadata.json");
    }

    protected Path lastConversations() {
        return rootDir().resolve("cache").resolve("last_conversations.json");
    }

    @Override
    public SourceInfo discover() {
        boolean hasDb = Files.isRegularFile(summariesDb());
        boolean hasBrain = Files.isDirectory(brainDir());
        boolean hasMetadata = Files.isRegularFile(metadataCache());
        if (!hasDb && !hasBrain && !hasMetadata) {
            return SourceInfo.unavailable(id(), displayName(), rootDir().toString(),
                    "no conversation summaries or brain transcripts found (is the agy CLI installed and used?)");
        }
        try {
            return SourceInfo.available(id(), displayName(), rootDir().toString(), list().size());
        } catch (IOException e) {
            return SourceInfo.available(id(), displayName(), rootDir().toString(), 0);
        }
    }

    @Override
    public List<ChatSessionSummary> list() throws IOException {
        Map<String, ChatSessionSummary> merged = new LinkedHashMap<>();

        // 1. Live SQLite catalog (most complete & freshest metadata, including workspace URIs).
        for (ChatSessionSummary summary : readSummariesDb()) {
            merged.put(summary.sessionId(), summary);
        }

        // 2. Legacy metadata cache (fills in older sessions not present in SQLite).
        for (ChatSessionSummary summary : readLegacyMetadataSummaries()) {
            merged.putIfAbsent(summary.sessionId(), summary);
        }

        // 3. Brain transcript directories not yet indexed in either catalog.
        Map<String, String> lastBySession = invertLastConversations();
        Path brain = brainDir();
        if (Files.isDirectory(brain)) {
            try (Stream<Path> dirs = Files.list(brain)) {
                for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                    String id = dir.getFileName().toString();
                    if (merged.containsKey(id)) {
                        continue;
                    }
                    Path transcript = transcriptFile(dir);
                    if (!Files.isRegularFile(transcript)) {
                        continue;
                    }
                    long updated = ChatAdapterSupport.lastModified(transcript);
                    String title = extractTitleFromTranscript(transcript);
                    if (title == null || title.isBlank()) {
                        title = "(agy) " + id;
                    }
                    String workspace = lastBySession.get(id);
                    merged.put(id, new ChatSessionSummary(id, id(), title, id(), -1, updated, workspace));
                }
            } catch (IOException ignored) {
                // Best-effort supplemental scan.
            }
        }

        List<ChatSessionSummary> out = new ArrayList<>(merged.values());
        out.sort((a, b) -> Long.compare(b.lastModifiedMillis(), a.lastModifiedMillis()));
        return out;
    }

    @Override
    public List<ChatTurn> readTurns(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return Collections.emptyList();
        }
        Path transcript = findTranscriptFile(sessionId);
        if (transcript == null || !Files.isRegularFile(transcript)) {
            return Collections.emptyList();
        }
        List<ChatTurn> turns = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(transcript, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node;
                try {
                    node = ChatAdapterSupport.MAPPER.readTree(line);
                } catch (Exception ignored) {
                    continue;
                }
                String type = node.path("type").asText("");
                String content = node.path("content").asText("");
                if (content.isBlank()) {
                    continue;
                }
                Instant timestamp = parseInstant(node.path("created_at").asText(""));
                if ("USER_INPUT".equals(type)) {
                    String cleaned = unwrapUserRequest(content);
                    if (!cleaned.isBlank()) {
                        turns.add(new ChatTurn("user", cleaned, timestamp));
                    }
                } else if ("PLANNER_RESPONSE".equals(type)) {
                    turns.add(new ChatTurn("assistant", content.trim(), timestamp));
                }
            }
        }
        return turns;
    }

    @Override
    public Optional<Path> resolveWorkingDirectory(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }

        // 1. Live SQLite catalog.
        Optional<Path> fromDb = resolveWorkingDirectoryFromDb(sessionId);
        if (fromDb.isPresent()) {
            return fromDb;
        }

        // 2. Legacy metadata cache.
        Map<String, JsonNode> conversations = readConversationMetadata();
        JsonNode entry = conversations.get(sessionId);
        if (entry == null) {
            for (Map.Entry<String, JsonNode> candidate : conversations.entrySet()) {
                if (candidate.getKey().startsWith(sessionId)
                        || sessionId.startsWith(candidate.getKey())) {
                    entry = candidate.getValue();
                    break;
                }
            }
        }
        if (entry != null) {
            String workspace = entry.path("summary").path("WorkspaceUri").asText("");
            Path path = workspaceToPath(workspace);
            if (path != null) {
                return Optional.of(path);
            }
        }

        // 3. Reverse lookup from last_conversations.json.
        String fallback = invertLastConversations().get(sessionId);
        if (fallback != null && !fallback.isBlank()) {
            Path path = workspaceToPath(fallback);
            if (path != null) {
                return Optional.of(path);
            }
        }
        return Optional.empty();
    }

    // ── SQLite catalog reader ────────────────────────────────────────────

    private List<ChatSessionSummary> readSummariesDb() {
        Path db = summariesDb();
        if (!Files.isRegularFile(db)) {
            return Collections.emptyList();
        }
        List<ChatSessionSummary> out = new ArrayList<>();
        try (Connection conn = openReadOnlySqlite(db);
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT conversation_id, title, preview, step_count, last_modified_time, "
                             + "workspace_uris, parent_conversation_id, nesting_depth "
                             + "FROM conversation_summaries "
                             + "ORDER BY last_modified_time DESC")) {
            while (rs.next()) {
                String id = rs.getString("conversation_id");
                if (id == null || id.isBlank()) {
                    continue;
                }
                String parentId = rs.getString("parent_conversation_id");
                int nestingDepth = rs.getInt("nesting_depth");
                if ((parentId != null && !parentId.isBlank()) || nestingDepth > 0) {
                    continue;
                }
                String title = cleanTitle(rs.getString("title"));
                if (title == null) {
                    title = cleanTitle(rs.getString("preview"));
                }
                if (title == null) {
                    title = "(agy) " + id;
                }
                int steps = rs.getInt("step_count");
                long updated = parseTimestampMillis(rs.getString("last_modified_time"));
                if (updated == 0L) {
                    updated = conversationModifiedFallback(id);
                }
                Path workspacePath = primaryWorkspaceFromJsonArray(rs.getString("workspace_uris"));
                String workspaceText = workspacePath == null ? null : workspacePath.toString();
                out.add(new ChatSessionSummary(id, id(), title, id(), steps, updated, workspaceText));
            }
        } catch (Exception ignored) {
            return Collections.emptyList();
        }
        return out;
    }

    private Optional<Path> resolveWorkingDirectoryFromDb(String sessionId) {
        Path db = summariesDb();
        if (!Files.isRegularFile(db)) {
            return Optional.empty();
        }
        try (Connection conn = openReadOnlySqlite(db);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT workspace_uris FROM conversation_summaries "
                             + "WHERE conversation_id = ? OR conversation_id LIKE ? "
                             + "ORDER BY CASE WHEN conversation_id = ? THEN 0 ELSE 1 END, last_modified_time DESC "
                             + "LIMIT 1")) {
            ps.setString(1, sessionId);
            ps.setString(2, sessionId + "%");
            ps.setString(3, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    Path path = primaryWorkspaceFromJsonArray(rs.getString("workspace_uris"));
                    if (path != null) {
                        return Optional.of(path);
                    }
                }
            }
        } catch (Exception ignored) {
            return Optional.empty();
        }
        return Optional.empty();
    }

    private static Connection openReadOnlySqlite(Path db) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.setBusyTimeout(2000);
        return DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath(), config.toProperties());
    }

    // ── Brain transcript helpers ─────────────────────────────────────────

    private static Path transcriptFile(Path brainSessionDir) {
        return brainSessionDir.resolve(".system_generated").resolve("logs").resolve("transcript.jsonl");
    }

    private Path findTranscriptFile(String sessionId) {
        Path brain = brainDir();
        if (!Files.isDirectory(brain)) {
            return null;
        }
        Path exact = transcriptFile(brain.resolve(sessionId));
        if (Files.isRegularFile(exact)) {
            return exact;
        }
        try (Stream<Path> dirs = Files.list(brain)) {
            for (Path dir : dirs.filter(Files::isDirectory).toList()) {
                String name = dir.getFileName().toString();
                if (name.startsWith(sessionId) || sessionId.startsWith(name)) {
                    Path candidate = transcriptFile(dir);
                    if (Files.isRegularFile(candidate)) {
                        return candidate;
                    }
                }
            }
        } catch (IOException ignored) {
            return null;
        }
        return null;
    }

    private static String extractTitleFromTranscript(Path transcript) {
        try (BufferedReader reader = Files.newBufferedReader(transcript, StandardCharsets.UTF_8)) {
            String line;
            int scanned = 0;
            while ((line = reader.readLine()) != null && scanned++ < 25) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node = ChatAdapterSupport.MAPPER.readTree(line);
                if ("USER_INPUT".equals(node.path("type").asText(""))) {
                    String cleaned = unwrapUserRequest(node.path("content").asText(""));
                    String title = cleanTitle(cleaned);
                    if (title != null) {
                        return title;
                    }
                }
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    static String unwrapUserRequest(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String text = raw.trim();
        int open = text.indexOf(USER_REQUEST_OPEN);
        int close = text.lastIndexOf(USER_REQUEST_CLOSE);
        if (open >= 0 && close > open) {
            text = text.substring(open + USER_REQUEST_OPEN.length(), close).trim();
        }
        text = stripXmlBlock(text, "<memory_context>", "</memory_context>");
        text = stripXmlBlock(text, "<kompile_reminders>", "</kompile_reminders>");
        return text.trim();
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
            current = (current.substring(0, start) + "\n" + current.substring(end + closeTag.length())).trim();
        }
    }

    // ── Legacy cache readers ─────────────────────────────────────────────

    private List<ChatSessionSummary> readLegacyMetadataSummaries() {
        Map<String, JsonNode> conversations = readConversationMetadata();
        List<ChatSessionSummary> out = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : conversations.entrySet()) {
            String id = entry.getKey();
            JsonNode summary = entry.getValue().path("summary");
            String workspace = summary.path("WorkspaceUri").asText("");
            Path workspacePath = workspaceToPath(workspace);
            String workspacePathText = workspacePath == null ? null : workspacePath.toString();
            String title = firstText(summary, "Title", "Preview");
            if (title == null || title.isBlank()) {
                title = "(agy) " + id;
            }
            int steps = entry.getValue().path("stepCount").asInt(
                    summary.path("StepCount").asInt(0));
            long updated = updatedAtMillis(entry.getValue(), summary);
            if (updated == 0L) {
                updated = conversationModifiedFallback(id);
            }
            out.add(new ChatSessionSummary(id, id(), title, id(), steps, updated, workspacePathText));
        }
        return out;
    }

    private Map<String, JsonNode> readConversationMetadata() {
        Path metadata = metadataCache();
        if (!Files.isRegularFile(metadata)) {
            return Collections.emptyMap();
        }
        try {
            JsonNode root = ChatAdapterSupport.MAPPER.readTree(metadata.toFile());
            JsonNode conversations = root.path("conversations");
            if (!conversations.isObject()) {
                return Collections.emptyMap();
            }
            Map<String, JsonNode> out = new LinkedHashMap<>();
            conversations.fields().forEachRemaining(field -> out.put(field.getKey(), field.getValue()));
            return out;
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private Map<String, String> readLastConversations() {
        Path last = lastConversations();
        if (!Files.isRegularFile(last)) {
            return Collections.emptyMap();
        }
        try {
            JsonNode root = ChatAdapterSupport.MAPPER.readTree(last.toFile());
            Map<String, String> out = new LinkedHashMap<>();
            root.fields().forEachRemaining(field -> out.put(field.getKey(), field.getValue().asText()));
            return out;
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private Map<String, String> invertLastConversations() {
        Map<String, String> inverted = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : readLastConversations().entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isBlank()) {
                inverted.putIfAbsent(entry.getValue(), entry.getKey());
            }
        }
        return inverted;
    }

    // ── Parsing helpers ──────────────────────────────────────────────────

    static Path primaryWorkspaceFromJsonArray(String workspaceUrisJson) {
        if (workspaceUrisJson == null || workspaceUrisJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = ChatAdapterSupport.MAPPER.readTree(workspaceUrisJson);
            if (node.isArray()) {
                Path fallback = null;
                for (JsonNode item : node) {
                    Path candidate = workspaceToPath(item.asText(""));
                    if (candidate == null) {
                        continue;
                    }
                    if (fallback == null) {
                        fallback = candidate;
                    }
                    if (!isKompileGuardDir(candidate)) {
                        return candidate;
                    }
                }
                return fallback;
            }
        } catch (Exception ignored) {
            // Fall through to single-URI parsing.
        }
        return workspaceToPath(workspaceUrisJson);
    }

    private static boolean isKompileGuardDir(Path path) {
        String normalized = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        return normalized.contains("/.kompile/guards/") || normalized.endsWith("/guards/agy-native-tools");
    }

    /** {@code file:///home/user/project} → {@code /home/user/project}; null when not a file URI or path. */
    private static Path workspaceToPath(String workspaceUri) {
        return ChatAdapterSupport.fileUriToPath(workspaceUri);
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = cleanTitle(node.path(field).asText(""));
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String cleanTitle(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        int newline = trimmed.indexOf('\n');
        if (newline >= 0) {
            trimmed = trimmed.substring(0, newline).trim();
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static long updatedAtMillis(JsonNode entry, JsonNode summary) {
        for (JsonNode holder : List.of(summary, entry)) {
            for (String field : List.of("UpdatedAt", "UpdatedAtMillis", "LastModified")) {
                JsonNode value = holder.path(field);
                if (value.isMissingNode()) {
                    continue;
                }
                if (value.canConvertToLong()) {
                    long raw = value.asLong();
                    // Heuristic: seconds vs millis — agy writes second-precision epochs
                    return raw < 100_000_000_000L ? raw * 1000L : raw;
                }
            }
        }
        return 0L;
    }

    static long parseTimestampMillis(String raw) {
        Instant parsed = parseInstant(raw);
        return parsed == null ? 0L : parsed.toEpochMilli();
    }

    private static Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return Instant.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            // Try SQLite / Go time format: "2026-12-01 08:39:28.989703592+00:00"
        }
        try {
            String iso = trimmed.contains(" ") ? trimmed.replace(' ', 'T') : trimmed;
            return OffsetDateTime.parse(iso, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private long conversationModifiedFallback(String sessionId) {
        Path transcript = transcriptFile(brainDir().resolve(sessionId));
        if (Files.isRegularFile(transcript)) {
            return ChatAdapterSupport.lastModified(transcript);
        }
        Path db = rootDir().resolve("conversations").resolve(sessionId + ".db");
        return Files.isRegularFile(db) ? ChatAdapterSupport.lastModified(db) : 0L;
    }

    /** Why live turns cannot be read when brain transcript.jsonl is absent. */
    public static String turnsUnavailableReason() {
        return UNAVAILABLE_TURNS;
    }

    @SuppressWarnings("unused")
    private static long lastModifiedOf(Path file) {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class).lastModifiedTime().toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }
}
