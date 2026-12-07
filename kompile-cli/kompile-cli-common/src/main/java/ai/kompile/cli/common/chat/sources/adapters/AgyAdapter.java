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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

    /** Root of the primary Antigravity state: override, {@code AGY_HOME}, {@code ~/.gemini/antigravity-cli}, or Desktop {@code ~/.gemini/antigravity}. */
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

    /**
     * All Antigravity state roots to merge (both CLI {@code ~/.gemini/antigravity-cli} and
     * Desktop {@code ~/.gemini/antigravity} when both exist, or both subdirs if the user
     * pointed a custom override at {@code ~/.gemini}). Subclasses overriding {@link #rootDir()}
     * stay isolated to their overridden root.
     */
    protected List<Path> allStateRoots() {
        Path primary = rootDir().toAbsolutePath().normalize();
        List<Path> roots = new ArrayList<>(2);
        // If user pointed at parent ~/.gemini, expand to antigravity-cli and/or antigravity subdirs.
        Path subCli = primary.resolve("antigravity-cli");
        Path subDesktop = primary.resolve("antigravity");
        if (Files.isDirectory(subCli) || Files.isDirectory(subDesktop)) {
            if (Files.isDirectory(subCli)) {
                roots.add(subCli);
            }
            if (Files.isDirectory(subDesktop)) {
                roots.add(subDesktop);
            }
            return roots;
        }
        roots.add(primary);
        // When running with default ~/.gemini/antigravity-cli, also merge Desktop ~/.gemini/antigravity.
        Path defaultCli = ChatAdapterSupport.userHome().resolve(".gemini").resolve("antigravity-cli")
                .toAbsolutePath().normalize();
        if (primary.equals(defaultCli)) {
            Path desktop = ChatAdapterSupport.userHome().resolve(".gemini").resolve("antigravity")
                    .toAbsolutePath().normalize();
            if (Files.isDirectory(desktop) && !roots.contains(desktop)) {
                roots.add(desktop);
            }
        }
        return roots;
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
        boolean foundAny = false;
        for (Path root : allStateRoots()) {
            if (Files.isRegularFile(root.resolve("conversation_summaries.db"))
                    || Files.isDirectory(root.resolve("brain"))
                    || Files.isRegularFile(root.resolve("cache").resolve("conversation_metadata.json"))
                    || hasDesktopConversations(root)) {
                foundAny = true;
                break;
            }
        }
        if (!foundAny) {
            return SourceInfo.unavailable(id(), displayName(), rootDir().toString(),
                    "no conversation summaries, brain transcripts, or desktop conversations found (is Antigravity CLI or Desktop installed and used?)");
        }
        return SourceInfo.available(id(), displayName(), rootDir().toString(), fastCountSessions());
    }

    /** Fast session count across CLI + Desktop roots without opening/reading transcript JSONL bodies. */
    private int fastCountSessions() {
        Set<String> ids = new HashSet<>();
        for (Path root : allStateRoots()) {
            Path db = root.resolve("conversation_summaries.db");
            if (Files.isRegularFile(db)) {
                try (Connection conn = openReadOnlySqlite(db);
                     Statement stmt = conn.createStatement();
                     ResultSet rs = stmt.executeQuery(
                             "SELECT conversation_id FROM conversation_summaries "
                                     + "WHERE (parent_conversation_id IS NULL OR parent_conversation_id = '') "
                                     + "AND COALESCE(nesting_depth, 0) = 0")) {
                    while (rs.next()) {
                        String id = rs.getString(1);
                        if (id != null && !id.isBlank()) {
                            ids.add(id);
                        }
                    }
                } catch (Exception ignored) {
                    // Best-effort fast SQLite count.
                }
            }
            Path brain = root.resolve("brain");
            if (Files.isDirectory(brain)) {
                try (Stream<Path> dirs = Files.list(brain)) {
                    dirs.filter(Files::isDirectory).forEach(dir -> {
                        String id = dir.getFileName().toString();
                        if (!ids.contains(id) && Files.isRegularFile(transcriptFile(dir))) {
                            ids.add(id);
                        }
                    });
                } catch (IOException ignored) {
                    // Best effort
                }
            }
            Path convDir = root.resolve("conversations");
            if (Files.isDirectory(convDir)) {
                try (Stream<Path> files = Files.list(convDir)) {
                    files.filter(Files::isRegularFile).forEach(file -> {
                        String name = file.getFileName().toString();
                        if (name.endsWith(".pb") && name.length() > 3) {
                            ids.add(name.substring(0, name.length() - 3));
                        }
                    });
                } catch (IOException ignored) {
                    // Best effort
                }
            }
        }
        return ids.size();
    }

    private static boolean hasDesktopConversations(Path root) {
        Path convDir = root.resolve("conversations");
        if (!Files.isDirectory(convDir)) {
            return false;
        }
        try (Stream<Path> files = Files.list(convDir)) {
            return files.anyMatch(p -> {
                if (!Files.isRegularFile(p)) {
                    return false;
                }
                String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return name.endsWith(".pb") || name.endsWith(".db");
            });
        } catch (IOException ignored) {
            return false;
        }
    }

    @Override
    public List<ChatSessionSummary> list() throws IOException {
        Map<String, ChatSessionSummary> merged = new LinkedHashMap<>();

        for (Path root : allStateRoots()) {
            boolean isDesktopRoot = "antigravity".equalsIgnoreCase(
                    root.getFileName() == null ? "" : root.getFileName().toString());

            // 1. Live SQLite catalog (most complete & freshest metadata, including workspace URIs).
            for (ChatSessionSummary summary : readSummariesDb(root)) {
                merged.putIfAbsent(summary.sessionId(), summary);
            }

            // 2. Legacy metadata cache (fills in older sessions not present in SQLite).
            for (ChatSessionSummary summary : readLegacyMetadataSummaries(root)) {
                merged.putIfAbsent(summary.sessionId(), summary);
            }

            // 3. Brain transcript directories not yet indexed in either catalog.
            Map<String, String> lastBySession = invertLastConversations(root);
            Path brain = root.resolve("brain");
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
                            title = (isDesktopRoot ? "(antigravity desktop) " : "(agy) ") + id;
                        }
                        String workspace = lastBySession.get(id);
                        merged.put(id, new ChatSessionSummary(id, id(), title, id(), -1, updated, workspace));
                    }
                } catch (IOException ignored) {
                    // Best-effort supplemental scan.
                }
            }

            // 4. Antigravity Desktop / CLI raw conversation files (conversations/<uuid>.pb) not yet indexed.
            Path convDir = root.resolve("conversations");
            if (Files.isDirectory(convDir)) {
                try (Stream<Path> files = Files.list(convDir)) {
                    for (Path file : files.filter(Files::isRegularFile).toList()) {
                        String fileName = file.getFileName().toString();
                        if (!fileName.endsWith(".pb")) {
                            continue;
                        }
                        String id = fileName.substring(0, fileName.length() - 3);
                        if (id.isBlank() || merged.containsKey(id)) {
                            continue;
                        }
                        long updated = ChatAdapterSupport.lastModified(file);
                        String workspace = lastBySession.get(id);
                        String shortId = id.length() > 8 ? id.substring(0, 8) : id;
                        String title = (isDesktopRoot ? "(antigravity desktop) " : "(agy) ") + shortId;
                        merged.put(id, new ChatSessionSummary(id, id(), title, id(), -1, updated, workspace));
                    }
                } catch (IOException ignored) {
                    // Best-effort supplemental scan.
                }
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

        for (Path root : allStateRoots()) {
            // 1. Live SQLite catalog.
            Optional<Path> fromDb = resolveWorkingDirectoryFromDb(root, sessionId);
            if (fromDb.isPresent()) {
                return fromDb;
            }

            // 2. Legacy metadata cache.
            Map<String, JsonNode> conversations = readConversationMetadata(root);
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
            String fallback = invertLastConversations(root).get(sessionId);
            if (fallback != null && !fallback.isBlank()) {
                Path path = workspaceToPath(fallback);
                if (path != null) {
                    return Optional.of(path);
                }
            }
        }
        return Optional.empty();
    }

    // ── SQLite catalog reader ────────────────────────────────────────────

    private List<ChatSessionSummary> readSummariesDb(Path root) {
        Path db = root.resolve("conversation_summaries.db");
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
                    updated = conversationModifiedFallback(root, id);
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

    private Optional<Path> resolveWorkingDirectoryFromDb(Path root, String sessionId) {
        Path db = root.resolve("conversation_summaries.db");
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
        for (Path root : allStateRoots()) {
            Path brain = root.resolve("brain");
            if (!Files.isDirectory(brain)) {
                continue;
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
                // Best effort across roots.
            }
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

    private List<ChatSessionSummary> readLegacyMetadataSummaries(Path root) {
        Map<String, JsonNode> conversations = readConversationMetadata(root);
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
                updated = conversationModifiedFallback(root, id);
            }
            out.add(new ChatSessionSummary(id, id(), title, id(), steps, updated, workspacePathText));
        }
        return out;
    }

    private Map<String, JsonNode> readConversationMetadata(Path root) {
        Path metadata = root.resolve("cache").resolve("conversation_metadata.json");
        if (!Files.isRegularFile(metadata)) {
            return Collections.emptyMap();
        }
        try {
            JsonNode rootNode = ChatAdapterSupport.MAPPER.readTree(metadata.toFile());
            JsonNode conversations = rootNode.path("conversations");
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

    private Map<String, String> readLastConversations(Path root) {
        Path last = root.resolve("cache").resolve("last_conversations.json");
        if (!Files.isRegularFile(last)) {
            return Collections.emptyMap();
        }
        try {
            JsonNode rootNode = ChatAdapterSupport.MAPPER.readTree(last.toFile());
            Map<String, String> out = new LinkedHashMap<>();
            rootNode.fields().forEachRemaining(field -> out.put(field.getKey(), field.getValue().asText()));
            return out;
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private Map<String, String> invertLastConversations(Path root) {
        Map<String, String> inverted = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : readLastConversations(root).entrySet()) {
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

    private long conversationModifiedFallback(Path root, String sessionId) {
        Path transcript = transcriptFile(root.resolve("brain").resolve(sessionId));
        if (Files.isRegularFile(transcript)) {
            return ChatAdapterSupport.lastModified(transcript);
        }
        Path db = root.resolve("conversations").resolve(sessionId + ".db");
        if (Files.isRegularFile(db)) {
            return ChatAdapterSupport.lastModified(db);
        }
        Path pb = root.resolve("conversations").resolve(sessionId + ".pb");
        return Files.isRegularFile(pb) ? ChatAdapterSupport.lastModified(pb) : 0L;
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
