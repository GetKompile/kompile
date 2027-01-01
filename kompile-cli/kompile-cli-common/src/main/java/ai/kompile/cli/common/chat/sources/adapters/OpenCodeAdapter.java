/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Reads OpenCode conversations from its SQLite store.
 *
 * <p>OpenCode has two transcript layouts in the wild: {@code message}/{@code part}
 * rows and exported {@code session_message} rows. Some current databases contain
 * both, with {@code session_message} holding only control events; the adapter
 * distinguishes those from conversational rows before choosing a layout.</p>
 */
public class OpenCodeAdapter implements ChatSourceAdapter {

    public static final String ID = "opencode";

    private static final String LEGACY_MESSAGE_TABLE = "message";
    private static final String LEGACY_PART_TABLE = "part";
    private static final String SESSION_MESSAGE_TABLE = "session_message";
    private static final String SESSION_MESSAGE_CONVERSATION_TYPES =
            "('user','assistant','system','synthetic','shell','compaction')";
    private static final int NATIVE_PROJECT_LIST_LIMIT = 100;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "OpenCode";
    }

    protected Path dbPath() {
        Optional<Path> override = ExternalVendorPathsStore.configuredDataDir(ID);
        if (override.isPresent()) {
            Path p = override.get();
            if (Files.isRegularFile(p) || p.getFileName() != null
                    && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".db")) {
                return p;
            }
            Path direct = p.resolve("opencode.db");
            if (Files.isRegularFile(direct)) {
                return direct;
            }
            Path nested = p.resolve("opencode").resolve("opencode.db");
            if (Files.isRegularFile(nested)) {
                return nested;
            }
            return direct;
        }

        Path home = ChatAdapterSupport.userHome();
        List<Path> candidates = new ArrayList<>();

        String xdgDataHome = System.getenv("XDG_DATA_HOME");
        if (xdgDataHome != null && !xdgDataHome.isBlank()) {
            candidates.add(Path.of(xdgDataHome).resolve("opencode").resolve("opencode.db"));
        }
        if (ChatAdapterSupport.isWindows()) {
            candidates.add(ChatAdapterSupport.windowsLocalAppData().resolve("opencode").resolve("opencode.db"));
            candidates.add(ChatAdapterSupport.windowsAppData().resolve("opencode").resolve("opencode.db"));
            candidates.add(home.resolve(".opencode").resolve("opencode.db"));
            candidates.add(home.resolve(".local").resolve("share").resolve("opencode").resolve("opencode.db"));
        } else {
            candidates.add(home.resolve(".local").resolve("share").resolve("opencode").resolve("opencode.db"));
            candidates.add(home.resolve("Library").resolve("Application Support")
                    .resolve("opencode").resolve("opencode.db"));
            String localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                candidates.add(Path.of(localAppData).resolve("opencode").resolve("opencode.db"));
            }
            candidates.add(home.resolve(".opencode").resolve("opencode.db"));
        }

        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return candidates.get(0);
    }

    @Override
    public SourceInfo discover() {
        Path db = dbPath();
        if (!ChatAdapterSupport.sqliteAvailable()) {
            return SourceInfo.unavailable(id(), displayName(), db.toString(), "sqlite-jdbc missing");
        }
        if (!Files.isRegularFile(db)) {
            return SourceInfo.unavailable(id(), displayName(), db.toString(), "database missing");
        }

        try (Connection conn = open(db);
             Statement st = conn.createStatement()) {
            String rootFilter = columnExists(conn, "session", "parent_id")
                    ? " WHERE parent_id IS NULL"
                    : "";
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM session" + rootFilter)) {
                int count = rs.next() ? rs.getInt(1) : 0;
                return SourceInfo.available(id(), displayName(), db.toString(), count);
            }
        } catch (SQLException e) {
            return SourceInfo.unavailable(id(), displayName(), db.toString(),
                    "database unreadable: " + e.getMessage());
        }
    }

    @Override
    public List<ChatSessionSummary> list() throws IOException {
        return listInternal(-1, null);
    }

    @Override
    public List<ChatSessionSummary> list(Path workingDirectory) throws IOException {
        return listInternal(NATIVE_PROJECT_LIST_LIMIT, workingDirectory == null
                ? null
                : workingDirectory.toAbsolutePath().normalize());
    }

    @Override
    public List<ChatSessionSummary> list(Path workingDirectory, int limit) throws IOException {
        return listInternal(limit, workingDirectory == null
                ? null
                : workingDirectory.toAbsolutePath().normalize());
    }

    @Override
    public boolean isWorkingDirectoryScopeAuthoritative() {
        return true;
    }

    @Override
    public List<ChatSessionSummary> list(int limit) throws IOException {
        return listInternal(limit, null);
    }

    private List<ChatSessionSummary> listInternal(int limit, Path workingDirectory) throws IOException {
        if (limit == 0 || !ChatAdapterSupport.sqliteAvailable()) {
            return Collections.emptyList();
        }
        Path db = dbPath();
        if (!Files.isRegularFile(db)) {
            return Collections.emptyList();
        }

        List<ChatSessionSummary> out = new ArrayList<>();
        try (Connection conn = open(db)) {
            String projectId = workingDirectory == null
                    ? null
                    : resolveProjectId(conn, workingDirectory);
            boolean projectScoped = projectId != null
                    && columnExists(conn, "session", "project_id");

            List<String> filters = new ArrayList<>();
            if (columnExists(conn, "session", "parent_id")) {
                filters.add("s.parent_id IS NULL");
            }
            if (workingDirectory != null && projectScoped) {
                filters.add("s.project_id = ?");
            }
            boolean filterDirectoryInJava = workingDirectory != null && !projectScoped;
            String where = filters.isEmpty()
                    ? ""
                    : " WHERE " + String.join(" AND ", filters);
            String sql = "SELECT s.id, s.title, s.directory, s.time_updated, "
                    + messageCountExpression(conn) + " AS mc "
                    + "FROM session s" + where
                    + " ORDER BY s.time_updated DESC";
            if (limit >= 0 && !filterDirectoryInJava) {
                sql += " LIMIT ?";
            }

            record RawSessionRow(String id, String title, String dir, long modified, int count) { }
            List<RawSessionRow> rows = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int parameter = 1;
                if (workingDirectory != null && projectScoped) {
                    ps.setString(parameter++, projectId);
                }
                if (limit >= 0 && !filterDirectoryInJava) {
                    ps.setInt(parameter, limit);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String dir = rs.getString("directory");
                        if (filterDirectoryInJava && !ChatAdapterSupport.pathsEqual(dir, workingDirectory)) {
                            continue;
                        }
                        rows.add(new RawSessionRow(
                                rs.getString("id"),
                                rs.getString("title"),
                                dir,
                                rs.getLong("time_updated"),
                                rs.getInt("mc")));
                        if (filterDirectoryInJava && limit >= 0 && rows.size() >= limit) {
                            break;
                        }
                    }
                }
            }
            // Hydrate latest model/provider metadata ONLY for the selected sessions rather than
            // full-table-scanning the entire message table (which can be multi-GB on active boxes).
            Map<String, SessionMetadata> metaBySession = readLatestMetadataForSessions(
                    conn, rows.stream().map(RawSessionRow::id).toList());
            for (RawSessionRow row : rows) {
                SessionMetadata meta = metaBySession.get(row.id());
                out.add(new ChatSessionSummary(
                        row.id(),
                        id(),
                        row.title() == null || row.title().isBlank() ? "(opencode)" : row.title(),
                        id(),
                        row.count(),
                        row.modified(),
                        row.dir(),
                        meta == null ? null : meta.model(),
                        meta == null ? null : meta.provider(),
                        meta == null ? null : meta.thinkingLevel()));
            }
        } catch (SQLException e) {
            throw new IOException("Failed to list OpenCode sessions: " + e.getMessage(), e);
        }
        return out;
    }

    /**
     * Resolve the project identity OpenCode uses for its native session list.
     * OpenCode scopes resume history by project ID (normally the containing Git
     * worktree), not by the exact directory recorded on each session.
     */
    private static String resolveProjectId(Connection conn, Path workingDirectory)
            throws SQLException {
        if (!columnExists(conn, "session", "project_id")) {
            return null;
        }

        Path target = workingDirectory.toAbsolutePath().normalize();
        if (tableExists(conn, "project")
                && columnExists(conn, "project", "id")
                && columnExists(conn, "project", "worktree")) {
            String bestId = null;
            int bestDepth = -1;
            try (Statement statement = conn.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT id, worktree FROM project")) {
                while (rs.next()) {
                    String id = rs.getString("id");
                    String worktree = rs.getString("worktree");
                    if (id == null || id.isBlank() || worktree == null || worktree.isBlank()) {
                        continue;
                    }
                    try {
                        Path root = Path.of(ChatAdapterSupport.stripWindowsExtendedPrefix(worktree))
                                .toAbsolutePath().normalize();
                        if (ChatAdapterSupport.pathEqualsOrDescendant(target, root)
                                && root.getNameCount() > bestDepth) {
                            bestId = id;
                            bestDepth = root.getNameCount();
                        }
                    } catch (RuntimeException ignored) {
                        // Ignore malformed legacy project paths and try session metadata below.
                    }
                }
            }
            if (bestId != null) {
                return bestId;
            }
        }

        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT project_id, directory FROM session "
                        + "WHERE project_id IS NOT NULL AND directory IS NOT NULL "
                        + "ORDER BY time_updated DESC")) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String dir = rs.getString("directory");
                    if (ChatAdapterSupport.pathsEqual(dir, target)) {
                        String projectId = rs.getString("project_id");
                        if (projectId != null && !projectId.isBlank()) {
                            return projectId;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static String messageCountExpression(Connection conn) throws SQLException {
        boolean hasSessionMessages = tableExists(conn, SESSION_MESSAGE_TABLE);
        boolean hasLegacyMessages = tableExists(conn, LEGACY_MESSAGE_TABLE);

        if (hasSessionMessages && hasLegacyMessages) {
            return "CASE WHEN EXISTS (SELECT 1 FROM session_message sm0 "
                    + "WHERE sm0.session_id = s.id AND LOWER(sm0.type) IN "
                    + SESSION_MESSAGE_CONVERSATION_TYPES + ") "
                    + "THEN (SELECT COUNT(*) FROM session_message sm "
                    + "WHERE sm.session_id = s.id AND LOWER(sm.type) IN "
                    + SESSION_MESSAGE_CONVERSATION_TYPES + ") "
                    + "ELSE (SELECT COUNT(*) FROM message m WHERE m.session_id = s.id) END";
        }
        if (hasSessionMessages) {
            return "(SELECT COUNT(*) FROM session_message sm WHERE sm.session_id = s.id)";
        }
        if (hasLegacyMessages) {
            return "(SELECT COUNT(*) FROM message m WHERE m.session_id = s.id)";
        }
        return "0";
    }

    @Override
    public Optional<SessionMetadata> readMetadata(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank() || !ChatAdapterSupport.sqliteAvailable()) {
            return Optional.empty();
        }
        Path db = dbPath();
        if (!Files.isRegularFile(db)) {
            return Optional.empty();
        }
        try (Connection conn = open(db)) {
            SessionMetadata meta = readSessionMetadata(conn, sessionId);
            return meta == null || meta.isEmpty() ? Optional.empty() : Optional.of(meta);
        } catch (SQLException e) {
            return Optional.empty();
        }
    }

    private static final int MAX_METADATA_HYDRATE_SESSIONS = 200;

    private static Map<String, SessionMetadata> readLatestMetadataForSessions(
            Connection conn, List<String> sessionIds) {
        Map<String, SessionMetadata> out = new LinkedHashMap<>();
        if (sessionIds == null || sessionIds.isEmpty()) {
            return out;
        }
        try {
            boolean hasLegacy = tableExists(conn, LEGACY_MESSAGE_TABLE);
            boolean hasSessionMsg = tableExists(conn, SESSION_MESSAGE_TABLE);
            if (!hasLegacy && !hasSessionMsg) {
                return out;
            }
            int hydrated = 0;
            try (PreparedStatement legacyPs = hasLegacy
                    ? conn.prepareStatement(
                            "SELECT data FROM message WHERE session_id = ? ORDER BY time_created DESC, id DESC LIMIT 10")
                    : null;
                 PreparedStatement sessionMsgPs = hasSessionMsg
                    ? conn.prepareStatement(
                            "SELECT data FROM session_message WHERE session_id = ? ORDER BY time_created DESC, id DESC LIMIT 10")
                    : null) {
                for (String sid : sessionIds) {
                    if (sid == null || sid.isBlank() || out.containsKey(sid)) {
                        continue;
                    }
                    if (++hydrated > MAX_METADATA_HYDRATE_SESSIONS) {
                        break;
                    }
                    SessionMetadata parsed = queryLatestMetadata(legacyPs, sid);
                    if (parsed == null) {
                        parsed = queryLatestMetadata(sessionMsgPs, sid);
                    }
                    if (parsed != null && !parsed.isEmpty()) {
                        out.put(sid, parsed);
                    }
                }
            }
        } catch (SQLException ignored) {
            // Best-effort metadata hydration.
        }
        return out;
    }

    private static SessionMetadata queryLatestMetadata(PreparedStatement ps, String sessionId) throws SQLException {
        if (ps == null) {
            return null;
        }
        ps.setString(1, sessionId);
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                SessionMetadata parsed = parseMessageMetadata(rs.getString("data"));
                if (parsed != null && !parsed.isEmpty()) {
                    return parsed;
                }
            }
        }
        return null;
    }

    private static SessionMetadata readSessionMetadata(Connection conn, String sessionId) throws SQLException {
        if (tableExists(conn, LEGACY_MESSAGE_TABLE)) {
            String sql = "SELECT data FROM message WHERE session_id = ? ORDER BY time_created DESC, id DESC LIMIT 20";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        SessionMetadata parsed = parseMessageMetadata(rs.getString("data"));
                        if (parsed != null && !parsed.isEmpty()) {
                            return parsed;
                        }
                    }
                }
            }
        }
        if (tableExists(conn, SESSION_MESSAGE_TABLE)) {
            String sql = "SELECT data FROM session_message WHERE session_id = ? ORDER BY time_created DESC, id DESC LIMIT 20";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        SessionMetadata parsed = parseMessageMetadata(rs.getString("data"));
                        if (parsed != null && !parsed.isEmpty()) {
                            return parsed;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static SessionMetadata parseMessageMetadata(String data) {
        if (data == null || data.isBlank()) {
            return null;
        }
        try {
            JsonNode node = ChatAdapterSupport.MAPPER.readTree(data);
            String model = firstNonBlankText(
                    node.path("modelID").asText(""),
                    node.path("model").path("modelID").asText(""),
                    node.path("model").isTextual() ? node.path("model").asText("") : "");
            String provider = firstNonBlankText(
                    node.path("providerID").asText(""),
                    node.path("model").path("providerID").asText(""),
                    node.path("provider").asText(""));
            String variant = firstNonBlankText(
                    node.path("variant").asText(""),
                    node.path("reasoningEffort").asText(""),
                    node.path("thinkingLevel").asText(""));
            SessionMetadata meta = new SessionMetadata(
                    model.isBlank() ? null : model.trim(),
                    provider.isBlank() ? null : provider.trim(),
                    variant.isBlank() ? null : variant.trim(),
                    null);
            return meta.isEmpty() ? null : meta;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String firstNonBlankText(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return "";
    }

    @Override
    public List<RichTurn> readRichTurns(String sessionId) throws IOException {
        if (!ChatAdapterSupport.sqliteAvailable()) {
            return Collections.emptyList();
        }
        Path db = dbPath();
        if (!Files.isRegularFile(db)) {
            return Collections.emptyList();
        }

        try (Connection conn = open(db)) {
            boolean hasSessionMessages = tableExists(conn, SESSION_MESSAGE_TABLE);
            boolean hasLegacyMessages = tableExists(conn, LEGACY_MESSAGE_TABLE);

            if (hasSessionMessages && hasConversationalSessionRows(conn, sessionId)) {
                return readRichSessionMessages(conn, sessionId);
            }
            if (hasLegacyMessages && hasSessionRows(conn, LEGACY_MESSAGE_TABLE, sessionId)) {
                return readRichLegacyMessages(conn, sessionId);
            }
            if (hasSessionMessages && hasSessionRows(conn, SESSION_MESSAGE_TABLE, sessionId)) {
                return readRichSessionMessages(conn, sessionId);
            }
            return Collections.emptyList();
        } catch (SQLException e) {
            throw new IOException("Failed to read rich OpenCode session: " + e.getMessage(), e);
        }
    }

    @Override
    public Optional<SessionFingerprint> sessionFingerprint(String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank() || !ChatAdapterSupport.sqliteAvailable()) {
            return Optional.empty();
        }
        Path db = dbPath();
        if (!Files.isRegularFile(db)) {
            return Optional.empty();
        }
        try (Connection conn = open(db)) {
            long updated = 0L;
            boolean found = false;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT time_updated FROM session WHERE id = ?")) {
                ps.setString(1, sessionId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        found = true;
                        updated = normalizeEpochMillis(nullableLong(rs, "time_updated"));
                    }
                }
            }
            if (!found) {
                return Optional.empty();
            }
            long partCount = 0L;
            if (tableExists(conn, LEGACY_PART_TABLE) && tableExists(conn, LEGACY_MESSAGE_TABLE)) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COUNT(*), COALESCE(MAX(p.time_updated), 0) "
                                + "FROM part p JOIN message m ON p.message_id = m.id "
                                + "WHERE m.session_id = ?")) {
                    ps.setString(1, sessionId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            partCount = rs.getLong(1);
                            long partUpdated = normalizeEpochMillis(rs.getLong(2));
                            updated = Math.max(updated, partUpdated);
                        }
                    }
                } catch (SQLException ignored) {
                    // time_updated may not exist on older part schemas
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT COUNT(*) FROM part p JOIN message m ON p.message_id = m.id "
                                    + "WHERE m.session_id = ?")) {
                        ps.setString(1, sessionId);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                partCount = rs.getLong(1);
                            }
                        }
                    }
                }
            }
            long msgCount = 0L;
            if (tableExists(conn, SESSION_MESSAGE_TABLE)) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COUNT(*) FROM session_message WHERE session_id = ?")) {
                    ps.setString(1, sessionId);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            msgCount = rs.getLong(1);
                        }
                    }
                }
            }
            long walSize = 0L;
            Path wal = Path.of(db.toAbsolutePath() + "-wal");
            if (Files.isRegularFile(wal)) {
                walSize = Files.size(wal);
            }
            String token = updated + ":" + partCount + ":" + msgCount + ":" + walSize;
            return Optional.of(new SessionFingerprint(token, updated));
        } catch (SQLException e) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<SessionLiveState> sessionLiveState(String sessionId) throws IOException {
        Optional<SessionFingerprint> fpOpt = sessionFingerprint(sessionId);
        if (fpOpt.isEmpty()) {
            return Optional.empty();
        }
        SessionFingerprint fp = fpOpt.get();
        return Optional.of(new SessionLiveState(
                fp.token(), fp.lastModifiedMillis(), false, null));
    }

    private static long normalizeEpochMillis(long raw) {
        if (raw <= 0L) {
            return 0L;
        }
        return raw < 10_000_000_000L ? raw * 1000L : raw;
    }

    private static List<RichTurn> readRichSessionMessages(Connection conn, String sessionId)
            throws SQLException {
        List<RichTurn> out = new ArrayList<>();
        String orderBy = columnExists(conn, SESSION_MESSAGE_TABLE, "seq")
                ? "seq ASC, time_created ASC, id ASC"
                : "time_created ASC, id ASC";
        String sql = "SELECT type, data, time_created FROM session_message "
                + "WHERE session_id = ? ORDER BY " + orderBy;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String type = rs.getString("type");
                    String data = rs.getString("data");
                    long created = nullableLong(rs, "time_created");
                    RichTurn turn = parseRichSessionMessage(type, data, created);
                    if (turn != null) {
                        appendOrMergeRichTurn(out, turn);
                    }
                }
            }
        }
        return out;
    }

    private static RichTurn parseRichSessionMessage(String storedType, String data, long created) {
        if (data == null || data.isBlank()) {
            return null;
        }
        try {
            JsonNode node = ChatAdapterSupport.MAPPER.readTree(data);
            String type = storedType;
            if (type == null || type.isBlank()) {
                type = node.path("type").asText("");
            }
            String normalized = type.toLowerCase(Locale.ROOT);
            if ("assistant".equals(normalized) && node.path("content").isArray()) {
                StringBuilder text = new StringBuilder();
                StringBuilder thinking = new StringBuilder();
                List<ToolCallView> tools = new ArrayList<>();
                boolean hasOpenTool = false;
                for (JsonNode part : node.path("content")) {
                    hasOpenTool |= accumulateRichPart(part, text, thinking, tools);
                }
                if (text.length() == 0 && thinking.length() == 0 && tools.isEmpty()) {
                    return null;
                }
                return new RichTurn(
                        "assistant",
                        text.toString().trim(),
                        thinking.length() == 0 ? null : thinking.toString().trim(),
                        List.copyOf(tools),
                        extractTimestamp(node, created),
                        hasOpenTool);
            }
            ChatTurn plain = parseSessionMessage(storedType, data, created);
            return plain == null ? null : RichTurn.fromChatTurn(plain);
        } catch (Exception e) {
            return null;
        }
    }

    private static List<RichTurn> readRichLegacyMessages(Connection conn, String sessionId)
            throws SQLException {
        List<RichTurn> out = new ArrayList<>();
        boolean hasParts = tableExists(conn, LEGACY_PART_TABLE);
        String sql = hasParts
                ? "SELECT m.id AS mid, m.data AS mdata, m.time_created AS mcreated, "
                    + "p.data AS pdata FROM message m "
                    + "LEFT JOIN part p ON m.id = p.message_id "
                    + "WHERE m.session_id = ? "
                    + "ORDER BY m.time_created ASC, m.id ASC, p.time_created ASC, p.id ASC"
                : "SELECT m.id AS mid, m.data AS mdata, m.time_created AS mcreated, "
                    + "NULL AS pdata FROM message m WHERE m.session_id = ? "
                    + "ORDER BY m.time_created ASC, m.id ASC";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                String currentMessageId = null;
                String currentRole = null;
                String currentMessageData = null;
                long currentCreated = 0L;
                StringBuilder text = new StringBuilder();
                StringBuilder thinking = new StringBuilder();
                List<ToolCallView> tools = new ArrayList<>();
                boolean hasOpenTool = false;

                while (rs.next()) {
                    String messageId = rs.getString("mid");
                    if (!Objects.equals(messageId, currentMessageId)) {
                        flushRichLegacyTurn(out, currentRole, currentMessageData, currentCreated,
                                text, thinking, tools, hasOpenTool);
                        currentMessageId = messageId;
                        currentMessageData = rs.getString("mdata");
                        currentRole = normalizeRole(extractRoleFromMessage(currentMessageData));
                        currentCreated = nullableLong(rs, "mcreated");
                        text.setLength(0);
                        thinking.setLength(0);
                        tools.clear();
                        hasOpenTool = false;
                    }
                    String partData = rs.getString("pdata");
                    if (partData != null && !partData.isBlank()) {
                        try {
                            JsonNode partNode = ChatAdapterSupport.MAPPER.readTree(partData);
                            hasOpenTool |= accumulateRichPart(partNode, text, thinking, tools);
                        } catch (Exception ignored) {
                            // Ignore malformed part row.
                        }
                    }
                }
                flushRichLegacyTurn(out, currentRole, currentMessageData, currentCreated,
                        text, thinking, tools, hasOpenTool);
            }
        }
        return out;
    }

    private static void flushRichLegacyTurn(List<RichTurn> out,
                                            String role,
                                            String messageData,
                                            long created,
                                            StringBuilder text,
                                            StringBuilder thinking,
                                            List<ToolCallView> tools,
                                            boolean hasOpenTool) {
        if (role == null) {
            return;
        }
        String content = text.length() > 0 ? text.toString().trim() : extractMessageText(messageData);
        String thinkingText = thinking.length() == 0 ? null : thinking.toString().trim();
        if ((content == null || content.isBlank()) && thinkingText == null && tools.isEmpty()) {
            return;
        }
        RichTurn turn = new RichTurn(
                role,
                content != null ? content : "",
                thinkingText,
                List.copyOf(tools),
                extractTimestamp(messageData, created),
                "assistant".equals(role) && hasOpenTool);
        appendOrMergeRichTurn(out, turn);
    }

    private static void appendOrMergeRichTurn(List<RichTurn> out, RichTurn next) {
        if (!out.isEmpty()
                && "assistant".equals(next.role())
                && "assistant".equals(out.get(out.size() - 1).role())) {
            RichTurn prev = out.get(out.size() - 1);
            String mergedContent = mergeTextBlocks(prev.content(), next.content());
            String mergedThinking = mergeNullableBlocks(prev.thinking(), next.thinking());
            List<ToolCallView> mergedTools = new ArrayList<>(prev.toolUses());
            int offsetShift = prev.content().isEmpty() ? 0 : prev.content().length() + 2;
            for (ToolCallView tool : next.toolUses()) {
                int adjustedOffset = (tool.textOffset() != null ? tool.textOffset() : 0) + offsetShift;
                mergedTools.add(new ToolCallView(
                        tool.callId(), tool.tool(), tool.toolName(), tool.input(),
                        tool.status(), tool.ok(), adjustedOffset, tool.detail()));
            }
            out.set(out.size() - 1, new RichTurn(
                    "assistant",
                    mergedContent,
                    mergedThinking,
                    List.copyOf(mergedTools),
                    prev.timestamp() != null ? prev.timestamp() : next.timestamp(),
                    next.streaming()));
            return;
        }
        out.add(next);
    }

    private static String mergeTextBlocks(String a, String b) {
        if (a == null || a.isBlank()) {
            return b == null ? "" : b;
        }
        if (b == null || b.isBlank()) {
            return a;
        }
        return a + "\n\n" + b;
    }

    private static String mergeNullableBlocks(String a, String b) {
        String merged = mergeTextBlocks(a, b);
        return merged.isBlank() ? null : merged;
    }

    private static boolean accumulateRichPart(JsonNode node,
                                              StringBuilder text,
                                              StringBuilder thinking,
                                              List<ToolCallView> tools) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return false;
        }
        String type = node.path("type").asText("").toLowerCase(Locale.ROOT);
        switch (type) {
            case "reasoning", "thinking", "thought" -> {
                String reasoning = firstNonBlankText(
                        node.path("text").asText(""),
                        node.path("reasoning").asText(""),
                        node.path("thinking").asText(""),
                        node.path("content").asText(""));
                if (!reasoning.isBlank()) {
                    if (thinking.length() > 0) {
                        thinking.append("\n\n");
                    }
                    thinking.append(reasoning.trim());
                }
                return false;
            }
            case "tool" -> {
                ToolCallView view = buildRichToolCall(node, text.length(), tools.size());
                tools.add(view);
                return "started".equals(view.status());
            }
            case "text" -> {
                appendLine(text, node.path("text").asText(null));
                return false;
            }
            case "file" -> {
                appendLine(text, filePartText(node));
                return false;
            }
            case "subtask" -> {
                appendLine(text, subtaskPartText(node));
                return false;
            }
            case "agent" -> {
                appendLine(text, prefix("[agent:", node.path("name").asText(null), "]"));
                return false;
            }
            case "compaction" -> {
                appendLine(text, "[compaction]");
                return false;
            }
            case "retry" -> {
                appendLine(text, prefix("[retry] ", jsonValue(node.path("error"))));
                return false;
            }
            default -> {
                appendLine(text, ChatAdapterSupport.extractContent(node));
                return false;
            }
        }
    }

    private static ToolCallView buildRichToolCall(JsonNode node, int textOffset, int index) {
        String name = firstText(node, "tool", "name");
        if (name == null) {
            name = "unknown";
        }
        String callId = firstText(node, "callID", "callId", "id");
        if (callId == null) {
            callId = "opencode-tool-" + index;
        }
        JsonNode state = node.path("state");
        JsonNode inputNode = state.path("input");
        if (inputNode.isMissingNode() || inputNode.isNull()) {
            inputNode = node.path("input");
        }
        String input = ChatSourceAdapter.formatToolPayload(inputNode, ChatSourceAdapter.MAX_RICH_TOOL_INPUT_CHARS);
        String rawStatus = state.path("status").asText("");
        String result = firstNonBlank(
                ChatSourceAdapter.formatToolPayload(state.path("output"), ChatSourceAdapter.MAX_RICH_TOOL_OUTPUT_CHARS),
                contentArrayText(state.path("content")),
                ChatSourceAdapter.formatToolPayload(state.path("result"), ChatSourceAdapter.MAX_RICH_TOOL_OUTPUT_CHARS));
        String error = ChatSourceAdapter.formatToolPayload(state.path("error"), ChatSourceAdapter.MAX_RICH_TOOL_OUTPUT_CHARS);
        boolean isRunning = "pending".equalsIgnoreCase(rawStatus)
                || "running".equalsIgnoreCase(rawStatus);
        boolean isError = !error.isBlank() || "error".equalsIgnoreCase(rawStatus);
        String status = isRunning ? "started" : "completed";
        Boolean ok = isRunning ? null : !isError;
        ToolCallDetailView detail = new ToolCallDetailView(
                ChatSourceAdapter.prettifyToolName(name),
                (!isError && !result.isBlank()) ? ChatSourceAdapter.truncateToolText(result, ChatSourceAdapter.MAX_RICH_TOOL_OUTPUT_CHARS) : null,
                isError ? ChatSourceAdapter.truncateToolText(error.isBlank() ? rawStatus : error, ChatSourceAdapter.MAX_RICH_TOOL_OUTPUT_CHARS) : null);
        return new ToolCallView(callId, name, name, input, status, ok, textOffset, detail);
    }

    private static String truncateToolPreview(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.length() <= 400) {
            return trimmed;
        }
        return trimmed.substring(0, 400) + "...";
    }

    @Override
    public List<ChatTurn> readTurns(String sessionId) throws IOException {
        if (!ChatAdapterSupport.sqliteAvailable()) {
            return Collections.emptyList();
        }
        Path db = dbPath();
        if (!Files.isRegularFile(db)) {
            return Collections.emptyList();
        }

        try (Connection conn = open(db)) {
            boolean hasSessionMessages = tableExists(conn, SESSION_MESSAGE_TABLE);
            boolean hasLegacyMessages = tableExists(conn, LEGACY_MESSAGE_TABLE);

            if (hasSessionMessages && hasConversationalSessionRows(conn, sessionId)) {
                return readSessionMessages(conn, sessionId);
            }
            if (hasLegacyMessages && hasSessionRows(conn, LEGACY_MESSAGE_TABLE, sessionId)) {
                return readLegacyMessages(conn, sessionId);
            }
            if (hasSessionMessages && hasSessionRows(conn, SESSION_MESSAGE_TABLE, sessionId)) {
                return readSessionMessages(conn, sessionId);
            }
            return Collections.emptyList();
        } catch (SQLException e) {
            throw new IOException("Failed to read OpenCode session: " + e.getMessage(), e);
        }
    }

    private static List<ChatTurn> readSessionMessages(Connection conn, String sessionId)
            throws SQLException {
        List<ChatTurn> out = new ArrayList<>();
        String orderBy = columnExists(conn, SESSION_MESSAGE_TABLE, "seq")
                ? "seq ASC, time_created ASC, id ASC"
                : "time_created ASC, id ASC";
        String sql = "SELECT type, data, time_created FROM session_message "
                + "WHERE session_id = ? ORDER BY " + orderBy;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String type = rs.getString("type");
                    String data = rs.getString("data");
                    long created = nullableLong(rs, "time_created");
                    ChatTurn turn = parseSessionMessage(type, data, created);
                    if (turn != null) {
                        out.add(turn);
                    }
                }
            }
        }
        return out;
    }

    /**
     * Parses one exported {@code session_message} row using the same normalization as transcript import.
     * This is also used by training dataset ingestion for OpenCode JSONL exports.
     */
    public static ChatTurn parseSessionMessage(String storedType, String data, long created) {
        if (data == null || data.isBlank()) {
            return null;
        }
        try {
            JsonNode node = ChatAdapterSupport.MAPPER.readTree(data);
            String type = storedType;
            if (type == null || type.isBlank()) {
                type = node.path("type").asText("");
            }
            String normalized = type.toLowerCase(Locale.ROOT);
            String role;
            String content;

            switch (normalized) {
                case "user":
                    role = "user";
                    content = userMessageText(node);
                    break;
                case "assistant":
                    role = "assistant";
                    content = assistantMessageText(node);
                    break;
                case "system":
                    role = "system";
                    content = node.path("text").asText(null);
                    break;
                case "synthetic":
                    role = "assistant";
                    content = node.path("text").asText(null);
                    break;
                case "shell":
                    role = "assistant";
                    content = shellMessageText(node);
                    break;
                case "compaction":
                    role = "system";
                    content = compactionMessageText(node);
                    break;
                case "agent-switched":
                    role = "system";
                    content = "[agent-switched] " + node.path("agent").asText("");
                    break;
                case "model-switched":
                    role = "system";
                    content = "[model-switched] " + jsonValue(node.path("model"));
                    break;
                default:
                    role = normalizeRole(node.path("role").asText(normalized));
                    content = ChatAdapterSupport.extractContent(node);
                    break;
            }

            if (content == null || content.isBlank()) {
                return null;
            }
            return new ChatTurn(role, content, extractTimestamp(node, created));
        } catch (Exception e) {
            return null;
        }
    }

    private static String userMessageText(JsonNode node) {
        String text = node.path("text").asText("");
        StringBuilder out = new StringBuilder(text);

        JsonNode files = node.path("files");
        if (files.isArray()) {
            for (JsonNode file : files) {
                String name = firstText(file, "filename", "name", "path", "url");
                appendLine(out, name == null ? "[file]" : "[file:" + name + "]");
            }
        }

        JsonNode agents = node.path("agents");
        if (agents.isArray()) {
            for (JsonNode agent : agents) {
                String name = agent.isTextual() ? agent.asText() : firstText(agent, "name", "agent");
                if (name != null) {
                    appendLine(out, "[agent:" + name + "]");
                }
            }
        }
        return out.toString();
    }

    private static String assistantMessageText(JsonNode node) {
        JsonNode content = node.path("content");
        if (!content.isArray()) {
            return ChatAdapterSupport.extractContent(node);
        }

        StringBuilder out = new StringBuilder();
        for (JsonNode part : content) {
            appendLine(out, extractPartText(part));
        }
        return out.toString();
    }

    private static String shellMessageText(JsonNode node) {
        String command = node.path("command").asText("");
        String output = node.path("output").asText("");
        StringBuilder out = new StringBuilder("[shell]");
        if (!command.isBlank()) {
            out.append(' ').append(command);
        }
        appendLine(out, output);
        return out.toString();
    }

    private static String compactionMessageText(JsonNode node) {
        StringBuilder out = new StringBuilder("[compaction]");
        appendLine(out, node.path("summary").asText(""));
        appendLine(out, node.path("recent").asText(""));
        return out.toString();
    }

    private static List<ChatTurn> readLegacyMessages(Connection conn, String sessionId)
            throws SQLException {
        List<ChatTurn> out = new ArrayList<>();
        boolean hasParts = tableExists(conn, LEGACY_PART_TABLE);
        String sql = hasParts
                ? "SELECT m.id AS mid, m.data AS mdata, m.time_created AS mcreated, "
                    + "p.data AS pdata FROM message m "
                    + "LEFT JOIN part p ON m.id = p.message_id "
                    + "WHERE m.session_id = ? "
                    + "ORDER BY m.time_created ASC, m.id ASC, p.time_created ASC, p.id ASC"
                : "SELECT m.id AS mid, m.data AS mdata, m.time_created AS mcreated, "
                    + "NULL AS pdata FROM message m WHERE m.session_id = ? "
                    + "ORDER BY m.time_created ASC, m.id ASC";

        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                String currentMessageId = null;
                String currentRole = null;
                String currentMessageData = null;
                long currentCreated = 0L;
                StringBuilder parts = new StringBuilder();

                while (rs.next()) {
                    String messageId = rs.getString("mid");
                    if (!Objects.equals(messageId, currentMessageId)) {
                        flushLegacyTurn(out, currentRole, currentMessageData, currentCreated, parts);
                        currentMessageId = messageId;
                        currentMessageData = rs.getString("mdata");
                        currentRole = normalizeRole(extractRoleFromMessage(currentMessageData));
                        currentCreated = nullableLong(rs, "mcreated");
                        parts.setLength(0);
                    }
                    appendLine(parts, extractPartText(rs.getString("pdata")));
                }
                flushLegacyTurn(out, currentRole, currentMessageData, currentCreated, parts);
            }
        }
        return out;
    }

    private static void flushLegacyTurn(List<ChatTurn> out, String role, String messageData,
                                        long created, StringBuilder parts) {
        if (role == null) {
            return;
        }
        String content = parts.length() > 0 ? parts.toString() : extractMessageText(messageData);
        if (content != null && !content.isBlank()) {
            out.add(new ChatTurn(role, content, extractTimestamp(messageData, created)));
        }
    }

    private static String extractRoleFromMessage(String messageData) {
        if (messageData == null || messageData.isBlank()) {
            return null;
        }
        try {
            JsonNode node = ChatAdapterSupport.MAPPER.readTree(messageData);
            String role = node.path("role").asText(null);
            if (role == null || role.isBlank()) {
                role = node.path("type").asText(null);
            }
            return role != null && !role.isBlank() ? role : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String extractPartText(String partData) {
        if (partData == null || partData.isBlank()) {
            return null;
        }
        try {
            return extractPartText(ChatAdapterSupport.MAPPER.readTree(partData));
        } catch (Exception e) {
            return null;
        }
    }

    private static String extractPartText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        String type = node.path("type").asText("").toLowerCase(Locale.ROOT);
        return switch (type) {
            case "text" -> node.path("text").asText(null);
            case "reasoning" -> prefix("[thinking] ", node.path("text").asText(null));
            case "tool" -> toolPartText(node);
            case "file" -> filePartText(node);
            case "subtask" -> subtaskPartText(node);
            case "agent" -> prefix("[agent:", node.path("name").asText(null), "]");
            case "compaction" -> "[compaction]";
            case "retry" -> prefix("[retry] ", jsonValue(node.path("error")));
            default -> ChatAdapterSupport.extractContent(node);
        };
    }

    private static String toolPartText(JsonNode node) {
        String name = firstText(node, "tool", "name");
        if (name == null) {
            name = "unknown";
        }

        JsonNode state = node.path("state");
        JsonNode input = state.path("input");
        if (input.isMissingNode() || input.isNull()) {
            input = node.path("input");
        }

        StringBuilder out = new StringBuilder("[tool:").append(name).append(']');
        String inputText = jsonValue(input);
        if (inputText != null && !inputText.isBlank() && !"{}".equals(inputText)) {
            out.append(' ').append(inputText);
        }

        String status = state.path("status").asText("");
        String result = firstNonBlank(
                jsonValue(state.path("output")),
                contentArrayText(state.path("content")),
                jsonValue(state.path("result")));
        String error = jsonValue(state.path("error"));

        if (!error.isBlank() || "error".equalsIgnoreCase(status)) {
            appendLine(out, "[tool-error] " + (error.isBlank() ? status : error));
        } else if (!result.isBlank()) {
            appendLine(out, "[tool-result] " + result);
        }
        return out.toString();
    }

    private static String filePartText(JsonNode node) {
        String name = firstText(node, "filename", "path", "url");
        return name == null ? "[file]" : "[file:" + name + "]";
    }

    private static String subtaskPartText(JsonNode node) {
        String agent = node.path("agent").asText("");
        String prompt = node.path("prompt").asText("");
        StringBuilder out = new StringBuilder("[subtask");
        if (!agent.isBlank()) {
            out.append(':').append(agent);
        }
        out.append(']');
        if (!prompt.isBlank()) {
            out.append(' ').append(prompt);
        }
        return out.toString();
    }

    private static String contentArrayText(JsonNode content) {
        if (!content.isArray()) {
            return jsonValue(content);
        }
        StringBuilder out = new StringBuilder();
        for (JsonNode item : content) {
            String text = ChatAdapterSupport.extractContent(item);
            if (text == null || text.isBlank()) {
                text = jsonValue(item);
            }
            appendLine(out, text);
        }
        return out.toString();
    }

    private static String extractMessageText(String messageData) {
        if (messageData == null || messageData.isBlank()) {
            return null;
        }
        try {
            return ChatAdapterSupport.extractContent(ChatAdapterSupport.MAPPER.readTree(messageData));
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public Optional<Path> resolveWorkingDirectory(String sessionId) throws IOException {
        if (!ChatAdapterSupport.sqliteAvailable()) {
            return Optional.empty();
        }
        Path db = dbPath();
        if (!Files.isRegularFile(db)) {
            return Optional.empty();
        }
        try (Connection conn = open(db);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT directory FROM session WHERE id = ?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String dir = rs.getString(1);
                    if (dir != null && !dir.isBlank()) {
                        return Optional.of(Path.of(dir));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IOException("Failed to resolve OpenCode working directory: " + e.getMessage(), e);
        }
        return Optional.empty();
    }

    @Override
    public String resolveTitle(String sessionId) throws IOException {
        if (!ChatAdapterSupport.sqliteAvailable()) {
            return sessionId;
        }
        Path db = dbPath();
        if (!Files.isRegularFile(db)) {
            return sessionId;
        }
        try (Connection conn = open(db);
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT title FROM session WHERE id = ?")) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String title = rs.getString(1);
                    if (title != null && !title.isBlank()) {
                        return title;
                    }
                }
            }
        } catch (SQLException e) {
            throw new IOException("Failed to resolve OpenCode title: " + e.getMessage(), e);
        }
        return sessionId;
    }

    private static Connection open(Path db) throws SQLException {
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout = 5000");
            statement.execute("PRAGMA query_only = ON");
        } catch (SQLException e) {
            connection.close();
            throw e;
        }
        return connection;
    }

    private static boolean tableExists(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean columnExists(Connection conn, String table, String column) throws SQLException {
        if (!table.matches("[A-Za-z0-9_]+")) {
            return false;
        }
        try (Statement statement = conn.createStatement();
             ResultSet rs = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasSessionRows(Connection conn, String table, String sessionId)
            throws SQLException {
        String sql = "SELECT 1 FROM " + table + " WHERE session_id = ? LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean hasConversationalSessionRows(Connection conn, String sessionId)
            throws SQLException {
        String sql = "SELECT 1 FROM session_message WHERE session_id = ? AND LOWER(type) IN "
                + SESSION_MESSAGE_CONVERSATION_TYPES + " LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? 0L : value;
    }

    private static Instant extractTimestamp(String json, long fallback) {
        if (json != null && !json.isBlank()) {
            try {
                return extractTimestamp(ChatAdapterSupport.MAPPER.readTree(json), fallback);
            } catch (Exception ignore) {
            }
        }
        return toInstant(fallback);
    }

    private static Instant extractTimestamp(JsonNode node, long fallback) {
        JsonNode created = node.path("time").path("created");
        if (created.isMissingNode() || created.isNull()) {
            created = node.path("timestamp");
        }
        Instant parsed = parseInstant(created);
        return parsed != null ? parsed : toInstant(fallback);
    }

    private static Instant parseInstant(JsonNode value) {
        if (value == null || value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (value.isNumber()) {
            return toInstant(value.asLong());
        }
        if (value.isTextual()) {
            String raw = value.asText();
            try {
                return Instant.parse(raw);
            } catch (DateTimeParseException ignore) {
                try {
                    return toInstant(Long.parseLong(raw));
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static Instant toInstant(long value) {
        if (value <= 0) {
            return null;
        }
        return value < 100_000_000_000L
                ? Instant.ofEpochSecond(value)
                : Instant.ofEpochMilli(value);
    }

    private static String normalizeRole(String raw) {
        if (raw == null || raw.isBlank()) {
            return "assistant";
        }
        String normalized = raw.toLowerCase(Locale.ROOT);
        if (normalized.equals("user") || normalized.equals("human")) {
            return "user";
        }
        if (normalized.equals("assistant") || normalized.equals("ai")
                || normalized.equals("model") || normalized.equals("synthetic")) {
            return "assistant";
        }
        return normalized;
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.path(field);
            if (value.isTextual() && !value.asText().isBlank()) {
                return value.asText();
            }
        }
        return null;
    }

    private static String jsonValue(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        if (node.isTextual()) {
            return node.asText();
        }
        return node.toString();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank() && !"null".equals(value)) {
                return value;
            }
        }
        return "";
    }

    private static String prefix(String prefix, String value) {
        return value == null || value.isBlank() ? null : prefix + value;
    }

    private static String prefix(String prefix, String value, String suffix) {
        return value == null || value.isBlank() ? null : prefix + value + suffix;
    }

    private static void appendLine(StringBuilder out, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (out.length() > 0) {
            out.append('\n');
        }
        out.append(value);
    }
}
