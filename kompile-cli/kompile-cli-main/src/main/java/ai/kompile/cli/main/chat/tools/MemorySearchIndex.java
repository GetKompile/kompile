/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * SQLite FTS5-backed search index for memory files.
 *
 * <p>Indexes memory markdown files (both flat and typed with frontmatter)
 * into an FTS5 virtual table with BM25 ranking. Supports language detection
 * via trigram frequency analysis to select the right FTS5 tokenizer config.</p>
 *
 * <p>The index is stored alongside memory files as {@code .memory-index.db}
 * and is rebuilt automatically when memory files change.</p>
 */
public class MemorySearchIndex implements AutoCloseable {

    private static final String DB_NAME = ".memory-index.db";
    private static final int BUSY_TIMEOUT_MS = 5_000;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    static final Set<String> INACTIVE_STATUSES = Set.of("superseded", "archived");

    private final Path memDir;
    private Connection conn;
    private boolean synced;

    public MemorySearchIndex(Path memDir) {
        this.memDir = memDir;
    }

    /**
     * Open or create the index, then sync it with the current memory files.
     */
    public void open() throws SQLException, IOException {
        openConnection();
        syncIndex();
    }

    /**
     * Open or create the index schema without scanning/re-indexing memory files.
     * Used by write-only telemetry updates ({@link #recordSurfaced}, {@link #recordRecalled})
     * so recording recall usage does not re-stat every markdown file on disk.
     */
    public void openWithoutSync() throws SQLException, IOException {
        openConnection();
    }

    private void openConnection() throws SQLException, IOException {
        Files.createDirectories(memDir);
        // Ensure SQLite driver is loaded
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new SQLException("SQLite JDBC driver not found on classpath", e);
        }
        String url = "jdbc:sqlite:" + memDir.resolve(DB_NAME).toAbsolutePath();
        conn = DriverManager.getConnection(url);
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA busy_timeout=" + BUSY_TIMEOUT_MS);
            stmt.execute("PRAGMA journal_mode=WAL");
            stmt.execute("PRAGMA synchronous=NORMAL");
        }
        ensureSchema();
    }

    private void ensureSchema() throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            // File modification tracking
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS file_status (
                    file_name TEXT PRIMARY KEY,
                    last_modified INTEGER NOT NULL,
                    file_size INTEGER NOT NULL
                )""");

            // FTS5 table — unicode61 handles multilingual tokenization
            // including CJK (via tokenchars) and accented characters
            stmt.execute("""
                CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts5(
                    file_name,
                    name,
                    description,
                    mem_type,
                    body,
                    lang,
                    tokenize='unicode61 remove_diacritics 2'
                )""");

            // Lifecycle and action-time scope metadata parsed from frontmatter
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS memory_meta (
                    file_name TEXT PRIMARY KEY,
                    status TEXT NOT NULL DEFAULT 'active',
                    paths_json TEXT NOT NULL DEFAULT '[]',
                    commands_json TEXT NOT NULL DEFAULT '[]',
                    tags_json TEXT NOT NULL DEFAULT '[]',
                    supersedes TEXT NOT NULL DEFAULT ''
                )""");

            // Durable usage telemetry (preserved across file content updates)
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS memory_usage (
                    file_name TEXT PRIMARY KEY,
                    times_surfaced INTEGER NOT NULL DEFAULT 0,
                    times_recalled INTEGER NOT NULL DEFAULT 0,
                    last_used_at INTEGER NOT NULL DEFAULT 0
                )""");
        }
    }

    /**
     * Scan the memory directory and update the FTS index for changed/new/deleted files.
     */
    private void syncIndex() throws SQLException, IOException {
        if (!Files.exists(memDir)) return;

        // Collect current files
        Map<String, Path> currentFiles = new LinkedHashMap<>();
        try (var stream = Files.list(memDir)) {
            stream.filter(p -> !Files.isDirectory(p) && p.getFileName().toString().endsWith(".md"))
                    .forEach(p -> currentFiles.put(p.getFileName().toString(), p));
        }

        // Get indexed file statuses
        Map<String, long[]> indexed = new LinkedHashMap<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT file_name, last_modified, file_size FROM file_status")) {
            while (rs.next()) {
                indexed.put(rs.getString(1), new long[]{rs.getLong(2), rs.getLong(3)});
            }
        }

        // Track files that already have memory_meta rows (upgrades older DBs cleanly)
        Set<String> hasMeta = new HashSet<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT file_name FROM memory_meta")) {
            while (rs.next()) {
                hasMeta.add(rs.getString(1));
            }
        }

        List<String> toDelete = new ArrayList<>();
        for (String fn : indexed.keySet()) {
            if (!currentFiles.containsKey(fn)) {
                toDelete.add(fn);
            }
        }

        List<PendingIndexFile> toUpsert = new ArrayList<>();
        for (var entry : currentFiles.entrySet()) {
            String fn = entry.getKey();
            Path path = entry.getValue();
            long mtime = Files.getLastModifiedTime(path).toMillis();
            long size = Files.size(path);

            long[] prev = indexed.get(fn);
            if (prev != null && prev[0] == mtime && prev[1] == size && hasMeta.contains(fn)) {
                continue; // unchanged
            }
            toUpsert.add(new PendingIndexFile(fn, path, mtime, size));
        }

        if (toDelete.isEmpty() && toUpsert.isEmpty()) {
            synced = true;
            return;
        }

        conn.setAutoCommit(false);
        try {
            for (String fn : toDelete) {
                removeFile(fn, true);
            }
            for (PendingIndexFile pending : toUpsert) {
                String content = Files.readString(pending.path, StandardCharsets.UTF_8);
                indexFile(pending.fileName, content, pending.mtime, pending.size);
            }
            conn.commit();
            synced = true;
        } catch (Exception e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    private record PendingIndexFile(String fileName, Path path, long mtime, long size) { }

    private void removeFile(String fileName, boolean dropUsage) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM memory_fts WHERE file_name = ?")) {
            ps.setString(1, fileName);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM file_status WHERE file_name = ?")) {
            ps.setString(1, fileName);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM memory_meta WHERE file_name = ?")) {
            ps.setString(1, fileName);
            ps.executeUpdate();
        }
        if (dropUsage) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM memory_usage WHERE file_name = ?")) {
                ps.setString(1, fileName);
                ps.executeUpdate();
            }
        }
    }

    private void indexFile(String fileName, String content, long mtime, long size)
            throws SQLException {
        // Remove old index entry if exists, preserving usage counters across edits
        removeFile(fileName, false);

        // Parse frontmatter if present
        String name = "";
        String description = "";
        String type = "";
        String status = "active";
        String supersedes = "";
        List<String> paths = new ArrayList<>();
        List<String> commands = new ArrayList<>();
        List<String> tags = new ArrayList<>();
        String body = content;

        if (content.startsWith("---")) {
            int firstNewline = content.indexOf('\n');
            if (firstNewline >= 0) {
                int endMarker = content.indexOf("\n---", firstNewline);
                if (endMarker >= 0) {
                    String fmBlock = content.substring(firstNewline + 1, endMarker);
                    int bodyStart = endMarker + 4;
                    while (bodyStart < content.length()
                            && (content.charAt(bodyStart) == '\n' || content.charAt(bodyStart) == '\r')) {
                        bodyStart++;
                    }
                    body = content.substring(bodyStart);

                    String currentListKey = null;
                    for (String rawLine : fmBlock.split("\n")) {
                        String trimmed = rawLine.trim();
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                        if (currentListKey != null && trimmed.startsWith("- ")) {
                            String item = stripQuotes(trimmed.substring(2).trim());
                            if (!item.isEmpty()) addListValue(currentListKey, item, paths, commands, tags);
                            continue;
                        }
                        currentListKey = null;
                        int colon = rawLine.indexOf(':');
                        if (colon < 0) continue;
                        String key = rawLine.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                        String val = rawLine.substring(colon + 1).trim();
                        switch (key) {
                            case "name" -> name = stripQuotes(val);
                            case "description" -> description = stripQuotes(val);
                            case "type" -> type = stripQuotes(val).toLowerCase(Locale.ROOT);
                            case "status" -> {
                                String parsed = stripQuotes(val).toLowerCase(Locale.ROOT);
                                if (!parsed.isEmpty()) status = parsed;
                            }
                            case "supersedes" -> supersedes = stripQuotes(val);
                            case "paths", "commands", "tags" -> {
                                if (val.isEmpty()) {
                                    currentListKey = key;
                                } else {
                                    for (String item : parseInlineList(val)) {
                                        addListValue(key, item, paths, commands, tags);
                                    }
                                }
                            }
                            default -> { }
                        }
                    }
                }
            }
        }

        String lang = detectLanguage(body);

        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO memory_fts(file_name, name, description, mem_type, body, lang) VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, fileName);
            ps.setString(2, name);
            ps.setString(3, description);
            ps.setString(4, type);
            ps.setString(5, body);
            ps.setString(6, lang);
            ps.executeUpdate();
        }

        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO file_status(file_name, last_modified, file_size) VALUES (?, ?, ?)")) {
            ps.setString(1, fileName);
            ps.setLong(2, mtime);
            ps.setLong(3, size);
            ps.executeUpdate();
        }

        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO memory_meta(file_name, status, paths_json, commands_json, tags_json, supersedes) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, fileName);
            ps.setString(2, status);
            ps.setString(3, toJsonArray(paths));
            ps.setString(4, toJsonArray(commands));
            ps.setString(5, toJsonArray(tags));
            ps.setString(6, supersedes);
            ps.executeUpdate();
        }
    }

    private static String stripQuotes(String val) {
        if (val == null) return "";
        String s = val.trim();
        if (s.length() >= 2
                && ((s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"')
                || (s.charAt(0) == '\'' && s.charAt(s.length() - 1) == '\''))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static List<String> parseInlineList(String raw) {
        String s = raw.trim();
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String part : s.split(",")) {
            String cleaned = stripQuotes(part);
            if (!cleaned.isEmpty()) out.add(cleaned);
        }
        return out;
    }

    private static void addListValue(String key, String item, List<String> paths,
                                     List<String> commands, List<String> tags) {
        switch (key) {
            case "paths" -> paths.add(item);
            case "commands" -> commands.add(item);
            case "tags" -> tags.add(item);
            default -> { }
        }
    }

    private static String toJsonArray(List<String> list) {
        if (list == null || list.isEmpty()) return "[]";
        try {
            return MAPPER.writeValueAsString(list);
        } catch (IOException e) {
            return "[]";
        }
    }

    private static List<String> fromJsonArray(String json) {
        if (json == null || json.isBlank() || "[]".equals(json)) return List.of();
        try {
            List<String> parsed = MAPPER.readValue(json, STRING_LIST_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * Search memory files using FTS5 full-text search with BM25 ranking.
     *
     * <p>Name and description matches are boosted via BM25 column weights.
     * Falls back to LIKE if the query can't be parsed by FTS5.</p>
     *
     * <p>Relevance comes first; ties and the unranked fallbacks break by recency,
     * newest file first, so a {@code top_k} cut never drops the newest memory
     * in favour of an older one. Every row carries {@code last_modified}.</p>
     *
     * @param query      search query
     * @param typeFilter optional memory type filter (user/feedback/project/reference)
     * @param maxResults max results to return
     * @return ranked list of matches with file_name, name, description, type, body, score, last_modified
     */
    public List<Map<String, Object>> search(String query, String typeFilter, int maxResults)
            throws SQLException, IOException {
        return search(query, typeFilter, maxResults, false);
    }

    public List<Map<String, Object>> search(String query, String typeFilter, int maxResults,
                                            boolean includeInactive)
            throws SQLException, IOException {
        if (!synced) {
            syncIndex(); // ensure up to date once per open handle
        }

        if (query == null || query.isBlank()) {
            if (typeFilter != null && !typeFilter.isBlank()) {
                return searchByType(typeFilter, maxResults, includeInactive);
            }
            return List.of();
        }

        // Try FTS5 first
        List<Map<String, Object>> results = searchFts(query, typeFilter, maxResults, includeInactive);
        if (!results.isEmpty()) return results;

        // Fallback to LIKE for queries FTS5 can't handle
        return searchLike(query, typeFilter, maxResults, includeInactive);
    }

    /**
     * Search across an explicit set of memory types in a single SQL query instead of
     * issuing one query and directory sync per type.
     */
    public List<Map<String, Object>> searchTypes(String query, Collection<String> allowedTypes, int maxResults)
            throws SQLException, IOException {
        if (allowedTypes == null || allowedTypes.isEmpty() || maxResults <= 0) {
            return List.of();
        }
        if (!synced) {
            syncIndex();
        }
        List<String> normalizedTypes = allowedTypes.stream()
                .filter(Objects::nonNull)
                .map(t -> t.trim().toLowerCase(Locale.ROOT))
                .filter(t -> !t.isEmpty())
                .distinct()
                .toList();
        if (normalizedTypes.isEmpty()) {
            return List.of();
        }
        if (normalizedTypes.size() == 1) {
            return search(query, normalizedTypes.get(0), maxResults, false);
        }

        String placeholders = String.join(", ", Collections.nCopies(normalizedTypes.size(), "?"));
        String activeClause = " AND COALESCE(m.status, 'active') = 'active'";
        if (query == null || query.isBlank()) {
            String sql = """
                SELECT f.file_name, f.name, f.description, f.mem_type, f.body, f.lang, 0.0 AS score,
                       COALESCE(s.last_modified, 0) AS last_modified,
                       COALESCE(m.status, 'active') AS status,
                       COALESCE(m.paths_json, '[]') AS paths_json,
                       COALESCE(m.commands_json, '[]') AS commands_json,
                       COALESCE(m.tags_json, '[]') AS tags_json,
                       COALESCE(m.supersedes, '') AS supersedes,
                       COALESCE(u.times_surfaced, 0) AS times_surfaced,
                       COALESCE(u.times_recalled, 0) AS times_recalled,
                       COALESCE(u.last_used_at, 0) AS last_used_at
                FROM memory_fts f
                LEFT JOIN file_status s ON s.file_name = f.file_name
                LEFT JOIN memory_meta m ON m.file_name = f.file_name
                LEFT JOIN memory_usage u ON u.file_name = f.file_name
                WHERE f.mem_type IN (""" + placeholders + ")" + activeClause + """
                
                ORDER BY last_modified DESC, f.rowid DESC
                LIMIT ?""";
            List<Map<String, Object>> results = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int idx = 1;
                for (String t : normalizedTypes) ps.setString(idx++, t);
                ps.setInt(idx, maxResults);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) results.add(rowToMap(rs));
                }
            }
            return results;
        }

        String escaped = escapeFts5(query);
        String ftsSql = """
            SELECT f.file_name, f.name, f.description, f.mem_type, f.body, f.lang,
                   bm25(memory_fts, 0, 10, 5, 0, 1, 0) AS score,
                   COALESCE(s.last_modified, 0) AS last_modified,
                   COALESCE(m.status, 'active') AS status,
                   COALESCE(m.paths_json, '[]') AS paths_json,
                   COALESCE(m.commands_json, '[]') AS commands_json,
                   COALESCE(m.tags_json, '[]') AS tags_json,
                   COALESCE(m.supersedes, '') AS supersedes,
                   COALESCE(u.times_surfaced, 0) AS times_surfaced,
                   COALESCE(u.times_recalled, 0) AS times_recalled,
                   COALESCE(u.last_used_at, 0) AS last_used_at
            FROM memory_fts f
            LEFT JOIN file_status s ON s.file_name = f.file_name
            LEFT JOIN memory_meta m ON m.file_name = f.file_name
            LEFT JOIN memory_usage u ON u.file_name = f.file_name
            WHERE memory_fts MATCH ? AND f.mem_type IN (""" + placeholders + ")" + activeClause + """
            
            ORDER BY score, last_modified DESC, f.rowid DESC
            LIMIT ?""";
        List<Map<String, Object>> ftsResults = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(ftsSql)) {
            int idx = 1;
            ps.setString(idx++, escaped);
            for (String t : normalizedTypes) ps.setString(idx++, t);
            ps.setInt(idx, maxResults);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) ftsResults.add(rowToMap(rs));
            }
        } catch (SQLException ignored) {
            // Fall through to LIKE fallback.
        }
        if (!ftsResults.isEmpty()) {
            return ftsResults;
        }

        String pattern = "%" + query.toLowerCase(Locale.ROOT) + "%";
        String likeSql = """
            SELECT f.file_name, f.name, f.description, f.mem_type, f.body, f.lang, 0.0 AS score,
                   COALESCE(s.last_modified, 0) AS last_modified,
                   COALESCE(m.status, 'active') AS status,
                   COALESCE(m.paths_json, '[]') AS paths_json,
                   COALESCE(m.commands_json, '[]') AS commands_json,
                   COALESCE(m.tags_json, '[]') AS tags_json,
                   COALESCE(m.supersedes, '') AS supersedes,
                   COALESCE(u.times_surfaced, 0) AS times_surfaced,
                   COALESCE(u.times_recalled, 0) AS times_recalled,
                   COALESCE(u.last_used_at, 0) AS last_used_at
            FROM memory_fts f
            LEFT JOIN file_status s ON s.file_name = f.file_name
            LEFT JOIN memory_meta m ON m.file_name = f.file_name
            LEFT JOIN memory_usage u ON u.file_name = f.file_name
            WHERE (LOWER(f.name) LIKE ? OR LOWER(f.description) LIKE ? OR LOWER(f.body) LIKE ?)
              AND f.mem_type IN (""" + placeholders + ")" + activeClause + """
            
            ORDER BY last_modified DESC, f.rowid DESC
            LIMIT ?""";
        List<Map<String, Object>> likeResults = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(likeSql)) {
            int idx = 1;
            ps.setString(idx++, pattern);
            ps.setString(idx++, pattern);
            ps.setString(idx++, pattern);
            for (String t : normalizedTypes) ps.setString(idx++, t);
            ps.setInt(idx, maxResults);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) likeResults.add(rowToMap(rs));
            }
        }
        return likeResults;
    }

    private List<Map<String, Object>> searchFts(String query, String typeFilter, int maxResults,
                                                boolean includeInactive)
            throws SQLException {
        // FTS5 query — search all content columns
        // BM25 weights: file_name=0, name=10, description=5, mem_type=0, body=1, lang=0
        // bm25() is smaller (more negative) for better matches, so relevance sorts
        // ascending; recency, newest first, decides ties.
        String escaped = escapeFts5(query);
        String activeClause = includeInactive ? "" : " AND COALESCE(m.status, 'active') = 'active'";

        String sql;
        if (typeFilter != null && !typeFilter.isBlank()) {
            sql = """
                SELECT f.file_name, f.name, f.description, f.mem_type, f.body, f.lang,
                       bm25(memory_fts, 0, 10, 5, 0, 1, 0) AS score,
                       COALESCE(s.last_modified, 0) AS last_modified,
                       COALESCE(m.status, 'active') AS status,
                       COALESCE(m.paths_json, '[]') AS paths_json,
                       COALESCE(m.commands_json, '[]') AS commands_json,
                       COALESCE(m.tags_json, '[]') AS tags_json,
                       COALESCE(m.supersedes, '') AS supersedes,
                       COALESCE(u.times_surfaced, 0) AS times_surfaced,
                       COALESCE(u.times_recalled, 0) AS times_recalled,
                       COALESCE(u.last_used_at, 0) AS last_used_at
                FROM memory_fts f
                LEFT JOIN file_status s ON s.file_name = f.file_name
                LEFT JOIN memory_meta m ON m.file_name = f.file_name
                LEFT JOIN memory_usage u ON u.file_name = f.file_name
                WHERE memory_fts MATCH ? AND f.mem_type = ?""" + activeClause + """
                
                ORDER BY score, last_modified DESC, f.rowid DESC
                LIMIT ?""";
        } else {
            sql = """
                SELECT f.file_name, f.name, f.description, f.mem_type, f.body, f.lang,
                       bm25(memory_fts, 0, 10, 5, 0, 1, 0) AS score,
                       COALESCE(s.last_modified, 0) AS last_modified,
                       COALESCE(m.status, 'active') AS status,
                       COALESCE(m.paths_json, '[]') AS paths_json,
                       COALESCE(m.commands_json, '[]') AS commands_json,
                       COALESCE(m.tags_json, '[]') AS tags_json,
                       COALESCE(m.supersedes, '') AS supersedes,
                       COALESCE(u.times_surfaced, 0) AS times_surfaced,
                       COALESCE(u.times_recalled, 0) AS times_recalled,
                       COALESCE(u.last_used_at, 0) AS last_used_at
                FROM memory_fts f
                LEFT JOIN file_status s ON s.file_name = f.file_name
                LEFT JOIN memory_meta m ON m.file_name = f.file_name
                LEFT JOIN memory_usage u ON u.file_name = f.file_name
                WHERE memory_fts MATCH ?""" + activeClause + """
                
                ORDER BY score, last_modified DESC, f.rowid DESC
                LIMIT ?""";
        }

        List<Map<String, Object>> results = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, escaped);
            if (typeFilter != null && !typeFilter.isBlank()) {
                ps.setString(2, typeFilter.toLowerCase());
                ps.setInt(3, maxResults);
            } else {
                ps.setInt(2, maxResults);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(rowToMap(rs));
                }
            }
        } catch (SQLException e) {
            // FTS5 syntax error — fall through to LIKE
            return List.of();
        }
        return results;
    }

    /**
     * Substring fallback for queries FTS5 cannot match. All rows score 0, so the
     * order is purely recency, newest file first: without it the {@code LIMIT}
     * kept whichever rows came first in insertion order, i.e. the oldest.
     */
    private List<Map<String, Object>> searchLike(String query, String typeFilter, int maxResults,
                                                 boolean includeInactive)
            throws SQLException {
        String pattern = "%" + query.toLowerCase() + "%";
        String activeClause = includeInactive ? "" : " AND COALESCE(m.status, 'active') = 'active'";
        String sql;
        if (typeFilter != null && !typeFilter.isBlank()) {
            sql = """
                SELECT f.file_name, f.name, f.description, f.mem_type, f.body, f.lang, 0.0 AS score,
                       COALESCE(s.last_modified, 0) AS last_modified,
                       COALESCE(m.status, 'active') AS status,
                       COALESCE(m.paths_json, '[]') AS paths_json,
                       COALESCE(m.commands_json, '[]') AS commands_json,
                       COALESCE(m.tags_json, '[]') AS tags_json,
                       COALESCE(m.supersedes, '') AS supersedes,
                       COALESCE(u.times_surfaced, 0) AS times_surfaced,
                       COALESCE(u.times_recalled, 0) AS times_recalled,
                       COALESCE(u.last_used_at, 0) AS last_used_at
                FROM memory_fts f
                LEFT JOIN file_status s ON s.file_name = f.file_name
                LEFT JOIN memory_meta m ON m.file_name = f.file_name
                LEFT JOIN memory_usage u ON u.file_name = f.file_name
                WHERE (LOWER(f.name) LIKE ? OR LOWER(f.description) LIKE ? OR LOWER(f.body) LIKE ?)
                  AND f.mem_type = ?""" + activeClause + """
                
                ORDER BY last_modified DESC, f.rowid DESC
                LIMIT ?""";
        } else {
            sql = """
                SELECT f.file_name, f.name, f.description, f.mem_type, f.body, f.lang, 0.0 AS score,
                       COALESCE(s.last_modified, 0) AS last_modified,
                       COALESCE(m.status, 'active') AS status,
                       COALESCE(m.paths_json, '[]') AS paths_json,
                       COALESCE(m.commands_json, '[]') AS commands_json,
                       COALESCE(m.tags_json, '[]') AS tags_json,
                       COALESCE(m.supersedes, '') AS supersedes,
                       COALESCE(u.times_surfaced, 0) AS times_surfaced,
                       COALESCE(u.times_recalled, 0) AS times_recalled,
                       COALESCE(u.last_used_at, 0) AS last_used_at
                FROM memory_fts f
                LEFT JOIN file_status s ON s.file_name = f.file_name
                LEFT JOIN memory_meta m ON m.file_name = f.file_name
                LEFT JOIN memory_usage u ON u.file_name = f.file_name
                WHERE (LOWER(f.name) LIKE ? OR LOWER(f.description) LIKE ? OR LOWER(f.body) LIKE ?)""" + activeClause + """
                
                ORDER BY last_modified DESC, f.rowid DESC
                LIMIT ?""";
        }

        List<Map<String, Object>> results = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pattern);
            ps.setString(2, pattern);
            ps.setString(3, pattern);
            if (typeFilter != null && !typeFilter.isBlank()) {
                ps.setString(4, typeFilter.toLowerCase());
                ps.setInt(5, maxResults);
            } else {
                ps.setInt(4, maxResults);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(rowToMap(rs));
                }
            }
        }
        return results;
    }

    private List<Map<String, Object>> searchByType(String typeFilter, int maxResults,
                                                   boolean includeInactive)
            throws SQLException {
        String activeClause = includeInactive ? "" : " AND COALESCE(m.status, 'active') = 'active'";
        String sql = """
            SELECT f.file_name, f.name, f.description, f.mem_type, f.body, f.lang, 0.0 AS score,
                   COALESCE(s.last_modified, 0) AS last_modified,
                   COALESCE(m.status, 'active') AS status,
                   COALESCE(m.paths_json, '[]') AS paths_json,
                   COALESCE(m.commands_json, '[]') AS commands_json,
                   COALESCE(m.tags_json, '[]') AS tags_json,
                   COALESCE(m.supersedes, '') AS supersedes,
                   COALESCE(u.times_surfaced, 0) AS times_surfaced,
                   COALESCE(u.times_recalled, 0) AS times_recalled,
                   COALESCE(u.last_used_at, 0) AS last_used_at
            FROM memory_fts f
            LEFT JOIN file_status s ON s.file_name = f.file_name
            LEFT JOIN memory_meta m ON m.file_name = f.file_name
            LEFT JOIN memory_usage u ON u.file_name = f.file_name
            WHERE f.mem_type = ?""" + activeClause + """
            
            ORDER BY last_modified DESC, f.rowid DESC
            LIMIT ?""";
        List<Map<String, Object>> results = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, typeFilter.toLowerCase());
            ps.setInt(2, maxResults);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    results.add(rowToMap(rs));
                }
            }
        }
        return results;
    }

    /** Fast check for whether this directory has any active path- or command-scoped memories. */
    public boolean hasScopedTriggers() throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT 1 FROM memory_meta WHERE status = 'active' "
                             + "AND (paths_json != '[]' OR commands_json != '[]') LIMIT 1")) {
            return rs.next();
        }
    }

    /** Immutable projection of an active path- or command-scoped memory for in-memory matching. */
    public record ScopedEntry(String file, String name, String type, String description, String body,
                              List<String> paths, List<String> commands) {}

    /**
     * Load all active path- and command-scoped memories in priority order so callers (e.g.
     * {@link ScopedMemoryDelivery}) can cache them in memory instead of opening SQLite and
     * re-scanning the memory directory on every tool call.
     */
    public List<ScopedEntry> loadScopedEntries() throws SQLException {
        List<ScopedEntry> entries = new ArrayList<>();
        String sql = """
            SELECT f.file_name, f.name, f.description, f.mem_type, f.body,
                   COALESCE(s.last_modified, 0) AS last_modified,
                   COALESCE(m.paths_json, '[]') AS paths_json,
                   COALESCE(m.commands_json, '[]') AS commands_json
            FROM memory_fts f
            JOIN memory_meta m ON m.file_name = f.file_name
            LEFT JOIN file_status s ON s.file_name = f.file_name
            WHERE m.status = 'active' AND (m.paths_json != '[]' OR m.commands_json != '[]')
            ORDER BY CASE f.mem_type WHEN 'feedback' THEN 0 WHEN 'user' THEN 1 ELSE 2 END,
                     last_modified DESC""";
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                entries.add(new ScopedEntry(
                        rs.getString("file_name"),
                        rs.getString("name"),
                        rs.getString("mem_type"),
                        rs.getString("description"),
                        rs.getString("body"),
                        List.copyOf(fromJsonArray(rs.getString("paths_json"))),
                        List.copyOf(fromJsonArray(rs.getString("commands_json")))));
            }
        }
        return List.copyOf(entries);
    }

    /** Active memories whose frontmatter {@code paths} globs match {@code relativePath}. */
    public List<Map<String, Object>> matchByPath(String relativePath, int maxResults)
            throws SQLException {
        if (relativePath == null || relativePath.isBlank() || maxResults <= 0) return List.of();
        String normalized = normalizeRelativePath(relativePath);
        List<Map<String, Object>> matches = new ArrayList<>();
        String sql = """
            SELECT f.file_name, f.name, f.description, f.mem_type, f.body, f.lang, 0.0 AS score,
                   COALESCE(s.last_modified, 0) AS last_modified,
                   COALESCE(m.status, 'active') AS status,
                   COALESCE(m.paths_json, '[]') AS paths_json,
                   COALESCE(m.commands_json, '[]') AS commands_json,
                   COALESCE(m.tags_json, '[]') AS tags_json,
                   COALESCE(m.supersedes, '') AS supersedes,
                   COALESCE(u.times_surfaced, 0) AS times_surfaced,
                   COALESCE(u.times_recalled, 0) AS times_recalled,
                   COALESCE(u.last_used_at, 0) AS last_used_at
            FROM memory_fts f
            JOIN memory_meta m ON m.file_name = f.file_name
            LEFT JOIN file_status s ON s.file_name = f.file_name
            LEFT JOIN memory_usage u ON u.file_name = f.file_name
            WHERE m.status = 'active' AND m.paths_json != '[]'
            ORDER BY CASE f.mem_type WHEN 'feedback' THEN 0 WHEN 'user' THEN 1 ELSE 2 END,
                     last_modified DESC""";
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                List<String> patterns = fromJsonArray(rs.getString("paths_json"));
                for (String pattern : patterns) {
                    if (matchesGlob(pattern, normalized)) {
                        Map<String, Object> row = rowToMap(rs);
                        row.put("matched_trigger", "path:" + pattern);
                        matches.add(row);
                        break;
                    }
                }
                if (matches.size() >= maxResults) break;
            }
        }
        return matches;
    }

    /** Active memories whose frontmatter {@code commands} patterns match {@code command}. */
    public List<Map<String, Object>> matchByCommand(String command, int maxResults)
            throws SQLException {
        if (command == null || command.isBlank() || maxResults <= 0) return List.of();
        String normalizedCmd = command.trim().toLowerCase(Locale.ROOT);
        String head = extractCommandHead(normalizedCmd);
        List<Map<String, Object>> matches = new ArrayList<>();
        String sql = """
            SELECT f.file_name, f.name, f.description, f.mem_type, f.body, f.lang, 0.0 AS score,
                   COALESCE(s.last_modified, 0) AS last_modified,
                   COALESCE(m.status, 'active') AS status,
                   COALESCE(m.paths_json, '[]') AS paths_json,
                   COALESCE(m.commands_json, '[]') AS commands_json,
                   COALESCE(m.tags_json, '[]') AS tags_json,
                   COALESCE(m.supersedes, '') AS supersedes,
                   COALESCE(u.times_surfaced, 0) AS times_surfaced,
                   COALESCE(u.times_recalled, 0) AS times_recalled,
                   COALESCE(u.last_used_at, 0) AS last_used_at
            FROM memory_fts f
            JOIN memory_meta m ON m.file_name = f.file_name
            LEFT JOIN file_status s ON s.file_name = f.file_name
            LEFT JOIN memory_usage u ON u.file_name = f.file_name
            WHERE m.status = 'active' AND m.commands_json != '[]'
            ORDER BY CASE f.mem_type WHEN 'feedback' THEN 0 WHEN 'user' THEN 1 ELSE 2 END,
                     last_modified DESC""";
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                List<String> patterns = fromJsonArray(rs.getString("commands_json"));
                for (String pattern : patterns) {
                    if (matchesCommand(pattern, normalizedCmd, head)) {
                        Map<String, Object> row = rowToMap(rs);
                        row.put("matched_trigger", "command:" + pattern);
                        matches.add(row);
                        break;
                    }
                }
                if (matches.size() >= maxResults) break;
            }
        }
        return matches;
    }

    /** Record that these memory files were surfaced to a model via host/JIT delivery. */
    public void recordSurfaced(Collection<String> fileNames) throws SQLException {
        recordUsage(fileNames, true);
    }

    /** Record that these memory files were explicitly recalled or read by a model. */
    public void recordRecalled(Collection<String> fileNames) throws SQLException {
        recordUsage(fileNames, false);
    }

    private void recordUsage(Collection<String> fileNames, boolean surfacedOnly) throws SQLException {
        if (fileNames == null || fileNames.isEmpty()) return;
        long now = System.currentTimeMillis();
        String sql = surfacedOnly
                ? """
                    INSERT INTO memory_usage(file_name, times_surfaced, times_recalled, last_used_at)
                    VALUES (?, 1, 0, ?)
                    ON CONFLICT(file_name) DO UPDATE SET
                        times_surfaced = times_surfaced + 1,
                        last_used_at = excluded.last_used_at"""
                : """
                    INSERT INTO memory_usage(file_name, times_surfaced, times_recalled, last_used_at)
                    VALUES (?, 0, 1, ?)
                    ON CONFLICT(file_name) DO UPDATE SET
                        times_recalled = times_recalled + 1,
                        last_used_at = excluded.last_used_at""";
        conn.setAutoCommit(false);
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (String fileName : new LinkedHashSet<>(fileNames)) {
                if (fileName == null || fileName.isBlank()) continue;
                ps.setString(1, fileName);
                ps.setLong(2, now);
                ps.addBatch();
            }
            ps.executeBatch();
            conn.commit();
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    public record UsageEntry(String fileName, String name, String type, String status,
                             long lastModified, int timesSurfaced, int timesRecalled, long lastUsedAt) {}

    public record UsageSummary(int activeCount, int supersededCount, int archivedCount, int scopedCount,
                               List<UsageEntry> topUsed, List<UsageEntry> staleUnused) {}

    /**
     * Collect lifecycle & usage telemetry for typed memories in this directory.
     * {@code staleUnused} includes active {@code project} memories older than {@code staleCutoffMillis}
     * that have never been explicitly recalled (or whose last use is older than the cutoff).
     */
    public UsageSummary usageSummary(long staleCutoffMillis, int topLimit) throws SQLException {
        int active = 0, superseded = 0, archived = 0, scoped = 0;
        List<UsageEntry> all = new ArrayList<>();
        String sql = """
            SELECT f.file_name, f.name, f.mem_type,
                   COALESCE(m.status, 'active') AS status,
                   COALESCE(m.paths_json, '[]') AS paths_json,
                   COALESCE(m.commands_json, '[]') AS commands_json,
                   COALESCE(s.last_modified, 0) AS last_modified,
                   COALESCE(u.times_surfaced, 0) AS times_surfaced,
                   COALESCE(u.times_recalled, 0) AS times_recalled,
                   COALESCE(u.last_used_at, 0) AS last_used_at
            FROM memory_fts f
            LEFT JOIN file_status s ON s.file_name = f.file_name
            LEFT JOIN memory_meta m ON m.file_name = f.file_name
            LEFT JOIN memory_usage u ON u.file_name = f.file_name
            WHERE f.mem_type IN ('user', 'feedback', 'project', 'reference')""";
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                String status = rs.getString("status");
                switch (status) {
                    case "superseded" -> superseded++;
                    case "archived" -> archived++;
                    default -> {
                        active++;
                        if (!"[]".equals(rs.getString("paths_json"))
                                || !"[]".equals(rs.getString("commands_json"))) {
                            scoped++;
                        }
                    }
                }
                all.add(new UsageEntry(
                        rs.getString("file_name"),
                        rs.getString("name"),
                        rs.getString("mem_type"),
                        status,
                        rs.getLong("last_modified"),
                        rs.getInt("times_surfaced"),
                        rs.getInt("times_recalled"),
                        rs.getLong("last_used_at")));
            }
        }
        List<UsageEntry> topUsed = all.stream()
                .filter(e -> e.timesRecalled() > 0 || e.timesSurfaced() > 0)
                .sorted(Comparator.comparingInt((UsageEntry e) -> e.timesRecalled() * 3 + e.timesSurfaced())
                        .reversed().thenComparing(Comparator.comparingLong(UsageEntry::lastUsedAt).reversed()))
                .limit(Math.max(1, topLimit))
                .toList();
        List<UsageEntry> staleUnused = all.stream()
                .filter(e -> "active".equals(e.status()) && "project".equals(e.type()))
                .filter(e -> e.lastModified() > 0 && e.lastModified() < staleCutoffMillis)
                .filter(e -> e.timesRecalled() == 0 && (e.lastUsedAt() == 0 || e.lastUsedAt() < staleCutoffMillis))
                .sorted(Comparator.comparingLong(UsageEntry::lastModified))
                .toList();
        return new UsageSummary(active, superseded, archived, scoped, topUsed, staleUnused);
    }

    static String normalizeRelativePath(String path) {
        String p = path.replace('\\', '/').trim();
        while (p.startsWith("./")) p = p.substring(2);
        while (p.startsWith("/")) p = p.substring(1);
        return p;
    }

    static boolean matchesGlob(String glob, String relativePath) {
        if (glob == null || glob.isBlank() || relativePath == null || relativePath.isBlank()) return false;
        String g = normalizeRelativePath(glob);
        String p = normalizeRelativePath(relativePath);
        if (!g.contains("*") && !g.contains("?")) {
            return p.equals(g) || p.startsWith(g + "/") || p.endsWith("/" + g);
        }
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < g.length(); i++) {
            char c = g.charAt(i);
            if (c == '*') {
                if (i + 1 < g.length() && g.charAt(i + 1) == '*') {
                    i++;
                    if (i + 1 < g.length() && g.charAt(i + 1) == '/') {
                        i++;
                        regex.append("(?:.*/)?");
                    } else {
                        regex.append(".*");
                    }
                } else {
                    regex.append("[^/]*");
                }
            } else if (c == '?') {
                regex.append("[^/]");
            } else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) {
                regex.append('\\').append(c);
            } else {
                regex.append(c);
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString()).matcher(p).matches();
    }

    static String extractCommandHead(String normalizedCmd) {
        String[] parts = normalizedCmd.split("\\s+");
        for (String part : parts) {
            if (part.isEmpty() || part.contains("=")) continue;
            int slash = part.lastIndexOf('/');
            return slash >= 0 ? part.substring(slash + 1) : part;
        }
        return "";
    }

    static boolean matchesCommand(String pattern, String normalizedCmd, String head) {
        if (pattern == null || pattern.isBlank()) return false;
        String p = pattern.trim().toLowerCase(Locale.ROOT);
        if (p.equals(head)) return true;
        if (p.contains("*") || p.contains("?")) {
            StringBuilder regex = new StringBuilder("^");
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c == '*') regex.append(".*");
                else if (c == '?') regex.append('.');
                else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) regex.append('\\').append(c);
                else regex.append(c);
            }
            regex.append('$');
            return Pattern.compile(regex.toString()).matcher(normalizedCmd).matches();
        }
        return normalizedCmd.contains(p);
    }

    private Map<String, Object> rowToMap(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("file", rs.getString("file_name"));
        m.put("name", rs.getString("name"));
        m.put("description", rs.getString("description"));
        m.put("type", rs.getString("mem_type"));
        m.put("body", rs.getString("body"));
        m.put("lang", rs.getString("lang"));
        m.put("score", rs.getDouble("score"));
        m.put("last_modified", rs.getLong("last_modified"));
        m.put("status", rs.getString("status"));
        m.put("paths", fromJsonArray(rs.getString("paths_json")));
        m.put("commands", fromJsonArray(rs.getString("commands_json")));
        m.put("tags", fromJsonArray(rs.getString("tags_json")));
        m.put("supersedes", rs.getString("supersedes"));
        m.put("times_surfaced", rs.getInt("times_surfaced"));
        m.put("times_recalled", rs.getInt("times_recalled"));
        m.put("last_used_at", rs.getLong("last_used_at"));
        return m;
    }

    private static final Set<String> FTS_STOPWORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "been", "being", "but", "by",
            "can", "could", "did", "do", "does", "doing", "done", "for", "from", "had",
            "has", "have", "having", "he", "her", "here", "hers", "him", "his", "how",
            "i", "if", "in", "into", "is", "it", "its", "just", "me", "more", "my",
            "no", "not", "of", "on", "or", "our", "out", "over", "she", "should", "so",
            "some", "than", "that", "the", "their", "them", "then", "there", "these",
            "they", "this", "those", "to", "too", "up", "us", "very", "was", "we",
            "were", "what", "when", "where", "which", "who", "whom", "why", "will",
            "with", "would", "you", "your");

    private static final Pattern FTS_EDGE_PUNCT = Pattern.compile("^[^\\p{L}\\p{M}\\p{N}]+|[^\\p{L}\\p{M}\\p{N}]+$");

    /**
     * Build a resilient SQLite FTS5 query from natural-language input:
     * strips edge punctuation, drops high-frequency stopwords when content terms exist,
     * and adds morphological prefix wildcards ({@code "stem"*}) for inflected English words
     * (e.g. {@code research} matches {@code researching}/{@code researched}) while keeping
     * exact quoted tokens so special characters never cause FTS5 syntax errors.
     */
    static String escapeFts5(String query) {
        String[] rawWords = query.trim().split("\\s+");
        List<String> cleaned = new ArrayList<>(rawWords.length);
        List<String> content = new ArrayList<>(rawWords.length);
        for (String raw : rawWords) {
            String stripped = FTS_EDGE_PUNCT.matcher(raw).replaceAll("");
            if (stripped.isEmpty()) {
                continue;
            }
            cleaned.add(stripped);
            if (!FTS_STOPWORDS.contains(stripped.toLowerCase(Locale.ROOT))) {
                content.add(stripped);
            }
        }
        List<String> terms = content.isEmpty() ? cleaned : content;
        if (terms.isEmpty()) {
            String fallback = query.trim().replace("\"", "\"\"");
            return "\"" + fallback + "\"";
        }
        LinkedHashSet<String> clauses = new LinkedHashSet<>();
        for (String term : terms) {
            String quoted = term.replace("\"", "\"\"");
            clauses.add("\"" + quoted + "\"");
            // Add prefix match for ASCII words >= 4 chars so inflections (research -> researching,
            // researched -> research*, adoption -> adopt*) match without altering existing FTS5 tables.
            if (isAsciiWord(term) && term.length() >= 4) {
                String lower = term.toLowerCase(Locale.ROOT);
                String stem = lightEnglishStem(lower);
                if (stem.length() >= 4) {
                    clauses.add("\"" + stem + "\"*");
                }
                if (!stem.equals(lower)) {
                    clauses.add("\"" + lower + "\"*");
                }
            }
        }
        return String.join(" OR ", clauses);
    }

    private static boolean isAsciiWord(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) {
                return false;
            }
        }
        return !s.isEmpty();
    }

    private static String lightEnglishStem(String lower) {
        if (lower.endsWith("ing") && lower.length() >= 7) {
            return lower.substring(0, lower.length() - 3);
        }
        if (lower.endsWith("tion") && lower.length() >= 8) {
            return lower.substring(0, lower.length() - 4);
        }
        if (lower.endsWith("ied") && lower.length() >= 6) {
            return lower.substring(0, lower.length() - 3) + "y";
        }
        if (lower.endsWith("ed") && lower.length() >= 6) {
            return lower.substring(0, lower.length() - 2);
        }
        if (lower.endsWith("ies") && lower.length() >= 6) {
            return lower.substring(0, lower.length() - 3) + "y";
        }
        if (lower.endsWith("es") && lower.length() >= 6) {
            return lower.substring(0, lower.length() - 2);
        }
        if (lower.endsWith("s") && !lower.endsWith("ss") && lower.length() >= 5) {
            return lower.substring(0, lower.length() - 1);
        }
        return lower;
    }

    // ── SparseMem-style LLM-free associative + local-neighbor expansion (arXiv:2612.47959) ─

    private static final Set<String> SPARSE_STOPWORDS = Set.of(
            "the", "and", "for", "that", "this", "with", "from", "into", "when", "where",
            "what", "which", "have", "has", "had", "not", "are", "was", "were", "will",
            "would", "could", "should", "can", "may", "our", "your", "their", "them",
            "then", "than", "also", "only", "more", "most", "some", "such", "each",
            "all", "any", "use", "used", "using", "file", "files", "memory", "project",
            "active", "status", "name", "type", "description", "true", "false");

    private static final Pattern SPARSE_TOKEN_SPLIT = Pattern.compile("[^\\p{L}\\p{N}_-]+");

    /**
     * Expand a list of primary recall seed hits using SparseMem's LLM-free two-channel
     * recovery (arXiv:2612.47959):
     * <ol>
     *   <li><b>Long-range associative links:</b> shared high-IDF sparse semantic units
     *       (body/name/description/tags/aliases) between seed memories and non-seed memories
     *       that did not lexically match the original query.</li>
     *   <li><b>Local contextual neighbors:</b> immediately preceding/following files written
     *       around a seed memory in {@link MemoryChangeLog}.</li>
     * </ol>
     *
     * @return newly recovered indirect memory maps annotated with {@code expansionSource},
     *         {@code sharedUnits}, {@code linkedFrom}, and {@code expansionScore}
     */
    public static List<Map<String, Object>> expandAssociative(
            Path memDir,
            List<Map<String, Object>> seedMatches,
            String typeFilter,
            int maxExpanded) throws IOException {
        if (memDir == null || !Files.isDirectory(memDir)
                || seedMatches == null || seedMatches.isEmpty() || maxExpanded <= 0) {
            return List.of();
        }

        Set<String> seedFiles = new LinkedHashSet<>();
        for (Map<String, Object> m : seedMatches) {
            String f = String.valueOf(m.getOrDefault("file", m.getOrDefault("file_name", ""))).trim();
            if (!f.isEmpty()) seedFiles.add(f);
        }
        if (seedFiles.isEmpty()) {
            return List.of();
        }

        // 1. Load active typed memories from memDir
        Map<String, Map<String, Object>> catalog = new LinkedHashMap<>();
        Map<String, Map<String, Integer>> docTf = new LinkedHashMap<>();
        Map<String, Integer> docFreq = new LinkedHashMap<>();

        try (var stream = Files.list(memDir)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .filter(p -> !"MEMORY.md".equalsIgnoreCase(p.getFileName().toString()))
                    .sorted()
                    .toList();
            for (Path p : files) {
                String fileName = p.getFileName().toString();
                String raw = Files.readString(p, StandardCharsets.UTF_8);
                MemoryTool.Frontmatter fm = MemoryTool.parseFrontmatter(raw);
                if (fm == null || !"active".equalsIgnoreCase(fm.status)) continue;
                if (typeFilter != null && !typeFilter.isBlank()
                        && !typeFilter.equalsIgnoreCase(fm.type)
                        && !seedFiles.contains(fileName)) {
                    continue;
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("file", fileName);
                entry.put("name", fm.name.isEmpty() ? fileName.replace(".md", "") : fm.name);
                entry.put("description", fm.description);
                entry.put("type", fm.type.isEmpty() ? "project" : fm.type);
                entry.put("body", fm.body);
                entry.put("last_modified", Files.getLastModifiedTime(p).toMillis());
                catalog.put(fileName, entry);

                Map<String, Integer> tf = extractSparseUnits(fm);
                docTf.put(fileName, tf);
                for (String unit : tf.keySet()) {
                    docFreq.merge(unit, 1, Integer::sum);
                }
            }
        }
        if (catalog.size() <= seedFiles.size()) {
            return List.of();
        }

        int totalDocs = catalog.size();
        Map<String, Double> idf = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> e : docFreq.entrySet()) {
            idf.put(e.getKey(), Math.log((totalDocs + 1.0) / (e.getValue() + 1.0)) + 1.0);
        }

        // Build normalized sparse vector for each document
        Map<String, Map<String, Double>> sparseVectors = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Integer>> e : docTf.entrySet()) {
            Map<String, Double> vec = new LinkedHashMap<>();
            double normSq = 0.0;
            for (Map.Entry<String, Integer> term : e.getValue().entrySet()) {
                double w = (1.0 + Math.log(term.getValue())) * idf.getOrDefault(term.getKey(), 1.0);
                vec.put(term.getKey(), w);
                normSq += w * w;
            }
            double norm = Math.sqrt(normSq);
            if (norm > 0.0) {
                for (Map.Entry<String, Double> term : vec.entrySet()) {
                    term.setValue(term.getValue() / norm);
                }
            }
            sparseVectors.put(e.getKey(), vec);
        }

        // 2. Collect local contextual neighbors from MemoryChangeLog
        Map<String, String> localNeighborOf = findChangeLogNeighbors(memDir, seedFiles);

        // 3. Score every non-seed candidate by associative shared-unit similarity + local-neighbor boost
        List<Map<String, Object>> candidates = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> candEntry : catalog.entrySet()) {
            String candFile = candEntry.getKey();
            if (seedFiles.contains(candFile)) continue;

            Map<String, Double> candVec = sparseVectors.getOrDefault(candFile, Map.of());
            double bestAssocScore = 0.0;
            String bestSeedFile = null;
            List<String> bestSharedUnits = List.of();

            for (String seedFile : seedFiles) {
                Map<String, Double> seedVec = sparseVectors.getOrDefault(seedFile, Map.of());
                if (seedVec.isEmpty() || candVec.isEmpty()) continue;
                double dot = 0.0;
                List<Map.Entry<String, Double>> shared = new ArrayList<>();
                for (Map.Entry<String, Double> st : seedVec.entrySet()) {
                    Double cw = candVec.get(st.getKey());
                    if (cw != null) {
                        double contrib = st.getValue() * cw;
                        dot += contrib;
                        shared.add(Map.entry(st.getKey(), contrib));
                    }
                }
                if (shared.size() >= 2 && dot >= 0.04 && dot > bestAssocScore) {
                    bestAssocScore = dot;
                    bestSeedFile = seedFile;
                    shared.sort(Map.Entry.<String, Double>comparingByValue().reversed());
                    bestSharedUnits = shared.stream().limit(5).map(Map.Entry::getKey).toList();
                }
            }

            String neighborSeed = localNeighborOf.get(candFile);
            boolean hasAssoc = bestAssocScore > 0.0;
            boolean hasNeighbor = neighborSeed != null;
            if (!hasAssoc && !hasNeighbor) continue;

            double combinedScore = bestAssocScore + (hasNeighbor ? 0.35 : 0.0);
            String source = (hasAssoc && hasNeighbor)
                    ? "associative+local-neighbor"
                    : (hasAssoc ? "associative" : "local-neighbor");

            Map<String, Object> hit = new LinkedHashMap<>(candEntry.getValue());
            hit.put("expansionSource", source);
            hit.put("expansionScore", Math.round(combinedScore * 1000.0) / 1000.0);
            hit.put("sharedUnits", bestSharedUnits);
            hit.put("linkedFrom", hasAssoc ? bestSeedFile : neighborSeed);
            candidates.add(hit);
        }

        candidates.sort((a, b) -> {
            int cmp = Double.compare(
                    ((Number) b.get("expansionScore")).doubleValue(),
                    ((Number) a.get("expansionScore")).doubleValue());
            if (cmp != 0) return cmp;
            return Long.compare(
                    ((Number) b.getOrDefault("last_modified", 0L)).longValue(),
                    ((Number) a.getOrDefault("last_modified", 0L)).longValue());
        });

        return candidates.subList(0, Math.min(candidates.size(), maxExpanded));
    }

    private static Map<String, Integer> extractSparseUnits(MemoryTool.Frontmatter fm) {
        Map<String, Integer> tf = new LinkedHashMap<>();
        addUnits(tf, fm.name, 2);
        addUnits(tf, fm.description, 2);
        for (String tag : fm.tags) addUnits(tf, tag, 3);
        for (String alias : fm.aliases) addUnits(tf, alias, 3);
        addUnits(tf, fm.body, 1);
        return tf;
    }

    private static void addUnits(Map<String, Integer> tf, String text, int weight) {
        if (text == null || text.isBlank()) return;
        for (String raw : SPARSE_TOKEN_SPLIT.split(text.toLowerCase(Locale.ROOT))) {
            if (raw.length() < 3 || SPARSE_STOPWORDS.contains(raw)) continue;
            tf.merge(raw, weight, Integer::sum);
        }
    }

    private static Map<String, String> findChangeLogNeighbors(Path memDir, Set<String> seedFiles) {
        Path changelog = memDir.resolve(MemoryChangeLog.CHANGELOG_FILE);
        if (!Files.exists(changelog)) return Map.of();
        List<String> fileSequence = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(changelog, StandardCharsets.UTF_8)) {
                if (line == null || line.isBlank()) continue;
                try {
                    var node = MAPPER.readTree(line);
                    String action = node.path("action").asText("");
                    if (!"save".equals(action) && !"write".equals(action) && !"append".equals(action)) continue;
                    String file = node.path("file").asText("").trim();
                    if (!file.isEmpty() && !"MEMORY.md".equalsIgnoreCase(file)) {
                        if (fileSequence.isEmpty() || !fileSequence.get(fileSequence.size() - 1).equals(file)) {
                            fileSequence.add(file);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (IOException ignored) {
            return Map.of();
        }
        Map<String, String> neighbors = new LinkedHashMap<>();
        for (int i = 0; i < fileSequence.size(); i++) {
            String f = fileSequence.get(i);
            if (!seedFiles.contains(f)) continue;
            if (i > 0) {
                String prev = fileSequence.get(i - 1);
                if (!seedFiles.contains(prev)) neighbors.putIfAbsent(prev, f);
            }
            if (i + 1 < fileSequence.size()) {
                String next = fileSequence.get(i + 1);
                if (!seedFiles.contains(next)) neighbors.putIfAbsent(next, f);
            }
        }
        return neighbors;
    }

    @Override
    public void close() {
        if (conn != null) {
            try { conn.close(); } catch (SQLException ignored) {}
            conn = null;
        }
    }

    // ========================================================================
    // Language detection via trigram frequency analysis
    // ========================================================================

    /**
     * Detect the dominant language of text using character trigram frequency.
     * Returns an ISO 639-1 code (en, de, fr, es, pt, it, nl, ru, zh, ja, ko, ar).
     * Defaults to "en" for short or ambiguous text.
     */
    static String detectLanguage(String text) {
        if (text == null || text.length() < 50) return "en";

        // Quick script-based detection for non-Latin
        int[] scriptCounts = countScripts(text);
        int total = scriptCounts[0] + scriptCounts[1] + scriptCounts[2]
                + scriptCounts[3] + scriptCounts[4] + scriptCounts[5];
        if (total == 0) return "en";

        // CJK dominant
        if (scriptCounts[1] * 100 / total > 20) {
            // Distinguish Chinese/Japanese/Korean by character ranges
            return classifyCjk(text);
        }
        // Cyrillic dominant
        if (scriptCounts[2] * 100 / total > 30) return "ru";
        // Arabic dominant
        if (scriptCounts[3] * 100 / total > 30) return "ar";
        // Devanagari dominant
        if (scriptCounts[4] * 100 / total > 30) return "hi";
        // Thai dominant
        if (scriptCounts[5] * 100 / total > 30) return "th";

        // Latin script — use trigram frequency to distinguish European languages
        return detectLatinLanguage(text);
    }

    /**
     * Count characters by script family.
     * [0]=Latin, [1]=CJK, [2]=Cyrillic, [3]=Arabic, [4]=Devanagari, [5]=Thai
     */
    private static int[] countScripts(String text) {
        int[] counts = new int[6];
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= 0x00C0 && c <= 0x024F)) {
                counts[0]++;
            } else if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3040 && c <= 0x30FF)
                    || (c >= 0xAC00 && c <= 0xD7AF) || (c >= 0x3400 && c <= 0x4DBF)) {
                counts[1]++;
            } else if (c >= 0x0400 && c <= 0x04FF) {
                counts[2]++;
            } else if (c >= 0x0600 && c <= 0x06FF) {
                counts[3]++;
            } else if (c >= 0x0900 && c <= 0x097F) {
                counts[4]++;
            } else if (c >= 0x0E00 && c <= 0x0E7F) {
                counts[5]++;
            }
        }
        return counts;
    }

    private static String classifyCjk(String text) {
        int han = 0, hiragana = 0, katakana = 0, hangul = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) han++;
            else if (c >= 0x3040 && c <= 0x309F) hiragana++;
            else if (c >= 0x30A0 && c <= 0x30FF) katakana++;
            else if (c >= 0xAC00 && c <= 0xD7AF) hangul++;
        }
        if (hiragana + katakana > 0) return "ja";
        if (hangul > han) return "ko";
        return "zh";
    }

    /**
     * Distinguish Latin-script European languages by their most distinctive trigrams.
     * Uses the top-20 trigrams that are most characteristic of each language.
     */
    private static String detectLatinLanguage(String text) {
        String lower = text.toLowerCase();
        // Build trigram frequency map from the text
        Map<String, Integer> trigrams = new HashMap<>();
        for (int i = 0; i < lower.length() - 2; i++) {
            char a = lower.charAt(i), b = lower.charAt(i + 1), c = lower.charAt(i + 2);
            if (isLetter(a) && isLetter(b) && isLetter(c)) {
                String tri = "" + a + b + c;
                trigrams.merge(tri, 1, Integer::sum);
            }
        }

        // Score against language profiles
        int bestScore = 0;
        String bestLang = "en";
        for (var entry : LATIN_PROFILES.entrySet()) {
            int score = 0;
            for (String tri : entry.getValue()) {
                Integer count = trigrams.get(tri);
                if (count != null) score += count;
            }
            if (score > bestScore) {
                bestScore = score;
                bestLang = entry.getKey();
            }
        }
        return bestLang;
    }

    private static boolean isLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 0x00E0 && c <= 0x024F);
    }

    /** Top distinctive trigrams per language (manually curated from large corpora). */
    private static final Map<String, String[]> LATIN_PROFILES = Map.ofEntries(
            Map.entry("en", new String[]{
                    "the", "ing", "tion", "and", "her", "ent", "ion", "tio",
                    "for", "hat", "tha", "ere", "ate", "his", "con", "all",
                    "ver", "ter", "ith", "was"}),
            Map.entry("de", new String[]{
                    "ein", "ich", "die", "und", "der", "den", "sch", "ber",
                    "ver", "cht", "ung", "gen", "eit", "nic", "ine", "ter",
                    "auf", "hen", "ier", "ges"}),
            Map.entry("fr", new String[]{
                    "les", "ent", "des", "que", "ion", "ais", "ous", "par",
                    "est", "our", "eur", "tre", "con", "men", "ait", "ont",
                    "res", "une", "ans", "ave"}),
            Map.entry("es", new String[]{
                    "que", "los", "ent", "aci", "las", "por", "ado", "est",
                    "con", "ion", "ara", "nte", "ien", "tos", "una", "del",
                    "tra", "res", "cion", "ido"}),
            Map.entry("pt", new String[]{
                    "que", "ent", "ado", "est", "ção", "dos", "par", "con",
                    "nte", "com", "uma", "ais", "ida", "ara", "ões", "ment",
                    "ter", "res", "era", "das"}),
            Map.entry("it", new String[]{
                    "che", "ell", "per", "ent", "ion", "ato", "tta", "nte",
                    "con", "ato", "are", "gli", "del", "ame", "one", "ere",
                    "ess", "att", "lla", "anz"}),
            Map.entry("nl", new String[]{
                    "een", "het", "van", "aar", "ver", "den", "oor", "ijk",
                    "ing", "aan", "erd", "ede", "ter", "nde", "zij", "gen",
                    "die", "ond", "dat", "sch"}),
            Map.entry("sv", new String[]{
                    "för", "och", "att", "det", "som", "den", "var", "med",
                    "ett", "ade", "gen", "ter", "ing", "lig", "kan", "har",
                    "ska", "inte", "till", "ande"}),
            Map.entry("da", new String[]{
                    "der", "det", "for", "med", "den", "som", "til", "har",
                    "var", "ede", "ige", "ger", "kan", "lig", "gen", "hed",
                    "ler", "isk", "nde", "ter"}),
            Map.entry("fi", new String[]{
                    "nen", "ist", "tta", "sta", "een", "ssa", "ais", "iin",
                    "att", "ään", "taa", "lla", "ise", "sti", "utt", "oit",
                    "maa", "per", "ari", "inen"}),
            Map.entry("tr", new String[]{
                    "lar", "ler", "bir", "eri", "ini", "ası", "yor", "dan",
                    "ile", "len", "ara", "rin", "esi", "ına", "nın", "dır",
                    "olm", "aya", "rak", "eri"})
    );
}
