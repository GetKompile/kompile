/*
 *   Copyright 2026 Kompile Inc.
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
 *  limitations under the License.
 */

package ai.kompile.cli.common.blob;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.sqlite.Collation;
import org.sqlite.Function;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Compact SQLite FTS5 index for archived transcripts, logs, and archive manifests, plus unified
 * read-only cross-shard querying over both {@code archive-index.sqlite} shards and live
 * {@code .search-index.db} snapshots served by remote Kompile harness instances.
 */
public final class ArchiveIndexStore {

    private static final int CHUNK_CHARS = 4096;
    private static final int MAX_LOG_INDEX_BYTES = 512 * 1024;
    private static final int SCHEMA_VERSION = 1;

    private final Path database;

    public ArchiveIndexStore(Path database) {
        this.database = database.toAbsolutePath().normalize();
    }

    public Path database() {
        return database;
    }

    public record Shard(String storeName, String hostId, String scope, Path dbPath) {
        public boolean isLiveSnapshot() {
            return "live".equalsIgnoreCase(scope);
        }
    }

    public record Query(String query,
                        String store,
                        String host,
                        String kind,
                        String scope,
                        String sessionPrefix,
                        String agent,
                        String project,
                        int offset,
                        int limit) {
        public int effectiveLimit() {
            return limit <= 0 ? 50 : Math.min(200, limit);
        }

        public int effectiveOffset() {
            return Math.max(0, offset);
        }
    }

    public record Hit(String store,
                      String host,
                      String scope,
                      String kind,
                      String sessionId,
                      String blobKey,
                      String readKey,
                      String agent,
                      String project,
                      String started,
                      int line,
                      String snippet,
                      double score) {}

    public record Page(List<Hit> hits, int offset, Integer nextOffset, int shardsSearched) {}

    public record ItemMeta(String blobKey,
                           String readKey,
                           String kind,
                           String sessionId,
                           String hostId,
                           String agent,
                           String project,
                           String started,
                           String sha256,
                           long bytes,
                           long archivedAt) {}

    /** Ensures schema exists on the local index database. */
    public void ensureInitialized() throws IOException, SQLException {
        Path parent = database.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (Connection c = open(database, false)) {
            initSchema(c);
        }
    }

    /** Returns true if {@code blobKey} is already indexed with the exact same {@code sha256}. */
    public boolean isIndexed(String blobKey, String sha256) throws IOException, SQLException {
        if (!Files.isRegularFile(database, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (Connection c = open(database, true)) {
            if (!hasTable(c, "archive_items")) {
                return false;
            }
            try (PreparedStatement p = c.prepareStatement("SELECT sha256 FROM archive_items WHERE blob_key=?")) {
                p.setString(1, blobKey);
                try (ResultSet r = p.executeQuery()) {
                    return r.next() && sha256 != null && sha256.equals(r.getString(1));
                }
            }
        }
    }

    /**
     * Indexes a packed chat archive ({@code files.tar.gz}) by streaming its {@code <sessionId>.txt}
     * and {@code tool-calls/<sessionId>.jsonl} directly from the tarball without unpacking blobs.
     */
    public void indexChatTarGz(ItemMeta baseMeta, Path tarGzFile) throws IOException, SQLException {
        Path parent = database.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        String agent = baseMeta.agent();
        String project = baseMeta.project();
        String started = baseMeta.started();
        List<LineChunk> chunks = new ArrayList<>();

        String targetTxt = baseMeta.sessionId() + ".txt";
        String targetCalls = "tool-calls/" + baseMeta.sessionId() + ".jsonl";
        try (InputStream fis = new BufferedInputStream(Files.newInputStream(tarGzFile, LinkOption.NOFOLLOW_LINKS), 1 << 16);
             GZIPInputStream gz = new GZIPInputStream(fis);
             TarArchiveInputStream tar = new TarArchiveInputStream(gz)) {
            for (TarArchiveEntry entry; (entry = tar.getNextEntry()) != null; ) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = normalizeTarName(entry.getName());
                if (name.equals(targetTxt)) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(tar, StandardCharsets.UTF_8));
                    int lineNo = 0;
                    String line;
                    while ((line = reader.readLine()) != null) {
                        lineNo++;
                        if (lineNo <= 12) {
                            if (line.startsWith("# Agent: ")) {
                                agent = line.substring("# Agent: ".length()).trim();
                            } else if (line.startsWith("# Working Directory: ")) {
                                project = line.substring("# Working Directory: ".length()).trim();
                            } else if (line.startsWith("# Started: ")) {
                                started = line.substring("# Started: ".length()).trim();
                            }
                        }
                        appendChunked(chunks, lineNo, line);
                    }
                } else if (name.equals(targetCalls)) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(tar, StandardCharsets.UTF_8));
                    String line;
                    int idx = 0;
                    while ((line = reader.readLine()) != null && idx < 2000) {
                        idx++;
                        if (!line.isBlank()) {
                            appendChunked(chunks, 0, line.length() > 1024 ? line.substring(0, 1024) : line);
                        }
                    }
                }
            }
        }
        ItemMeta enriched = new ItemMeta(
                baseMeta.blobKey(), baseMeta.readKey(), baseMeta.kind(), baseMeta.sessionId(),
                baseMeta.hostId(), nonNull(agent), nonNull(project), nonNull(started),
                baseMeta.sha256(), baseMeta.bytes(), baseMeta.archivedAt());
        upsertItem(enriched, chunks);
    }

    /** Indexes a gzipped log file (bounded to {@link #MAX_LOG_INDEX_BYTES} of decoded text). */
    public void indexGzipText(ItemMeta meta, Path gzFile) throws IOException, SQLException {
        List<LineChunk> chunks = new ArrayList<>();
        int charsRead = 0;
        try (InputStream fis = new BufferedInputStream(Files.newInputStream(gzFile, LinkOption.NOFOLLOW_LINKS), 1 << 16);
             GZIPInputStream gz = new GZIPInputStream(fis);
             BufferedReader reader = new BufferedReader(new InputStreamReader(gz, StandardCharsets.UTF_8))) {
            int lineNo = 0;
            String line;
            while ((line = reader.readLine()) != null && charsRead < MAX_LOG_INDEX_BYTES) {
                lineNo++;
                charsRead += line.length() + 1;
                appendChunked(chunks, lineNo, line);
            }
        }
        upsertItem(meta, chunks);
    }

    /** Indexes archive metadata + entry names for ZIP/tar.gz config, memory-backup, or enforcer archives. */
    public void indexArchiveMetadata(ItemMeta meta, Path archiveFile) throws IOException, SQLException {
        StringBuilder summary = new StringBuilder();
        summary.append(meta.kind()).append(' ').append(meta.blobKey()).append('\n');
        String fileName = archiveFile.getFileName().toString().toLowerCase(Locale.ROOT);
        if (fileName.endsWith(".zip")) {
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(
                    Files.newInputStream(archiveFile, LinkOption.NOFOLLOW_LINKS), 1 << 16))) {
                int count = 0;
                for (ZipEntry e; (e = zis.getNextEntry()) != null && count < 500; count++) {
                    summary.append(e.getName()).append('\n');
                    if ("manifest.json".equals(e.getName())) {
                        byte[] manifestBytes = zis.readNBytes(65536);
                        summary.append(new String(manifestBytes, StandardCharsets.UTF_8)).append('\n');
                    }
                }
            }
        } else if (fileName.endsWith(".tar.gz") || fileName.endsWith(".tgz")) {
            try (GZIPInputStream gz = new GZIPInputStream(new BufferedInputStream(
                    Files.newInputStream(archiveFile, LinkOption.NOFOLLOW_LINKS), 1 << 16));
                 TarArchiveInputStream tar = new TarArchiveInputStream(gz)) {
                int count = 0;
                for (TarArchiveEntry e; (e = tar.getNextEntry()) != null && count < 500; count++) {
                    summary.append(e.getName()).append('\n');
                }
            }
        }
        List<LineChunk> chunks = new ArrayList<>();
        int lineNo = 0;
        for (String line : summary.toString().split("\n")) {
            lineNo++;
            appendChunked(chunks, lineNo, line);
        }
        upsertItem(meta, chunks);
    }

    private void upsertItem(ItemMeta meta, List<LineChunk> chunks) throws IOException, SQLException {
        Path parent = database.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (Connection c = open(database, false)) {
            initSchema(c);
            c.setAutoCommit(false);
            try {
                try (PreparedStatement delChunks = c.prepareStatement("DELETE FROM archive_chunks WHERE blob_key=?")) {
                    delChunks.setString(1, meta.blobKey());
                    delChunks.executeUpdate();
                }
                try (PreparedStatement delItem = c.prepareStatement("DELETE FROM archive_items WHERE blob_key=?")) {
                    delItem.setString(1, meta.blobKey());
                    delItem.executeUpdate();
                }
                try (PreparedStatement ins = c.prepareStatement(
                        "INSERT INTO archive_items(blob_key, read_key, kind, session_id, host_id, agent, project, started, sha256, bytes, archived_at) "
                                + "VALUES(?,?,?,?,?,?,?,?,?,?,?)")) {
                    ins.setString(1, meta.blobKey());
                    ins.setString(2, nonNull(meta.readKey()));
                    ins.setString(3, nonNull(meta.kind()));
                    ins.setString(4, nonNull(meta.sessionId()));
                    ins.setString(5, nonNull(meta.hostId()));
                    ins.setString(6, nonNull(meta.agent()));
                    ins.setString(7, nonNull(meta.project()));
                    ins.setString(8, nonNull(meta.started()));
                    ins.setString(9, nonNull(meta.sha256()));
                    ins.setLong(10, meta.bytes());
                    ins.setLong(11, meta.archivedAt());
                    ins.executeUpdate();
                }
                try (PreparedStatement insChunk = c.prepareStatement(
                        "INSERT INTO archive_chunks(blob_key, line, part, text) VALUES(?,?,?,?)")) {
                    for (LineChunk chunk : chunks) {
                        insChunk.setString(1, meta.blobKey());
                        insChunk.setInt(2, chunk.line());
                        insChunk.setInt(3, chunk.part());
                        insChunk.setString(4, chunk.text());
                        insChunk.addBatch();
                    }
                    insChunk.executeBatch();
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    /** Creates a consistent, self-contained gzipped SQLite snapshot using {@code VACUUM INTO}. */
    public static void snapshotDatabaseGzip(Path sourceDb, Path targetGz) throws IOException, SQLException {
        Path normSrc = sourceDb.toAbsolutePath().normalize();
        Path normDst = targetGz.toAbsolutePath().normalize();
        Path parent = normDst.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmpDb = Files.createTempFile(parent, ".sqlite-snap-", ".db");
        Files.deleteIfExists(tmpDb); // VACUUM INTO requires the destination not to exist.
        Path tmpGz = Files.createTempFile(parent, ".sqlite-snap-", ".db.gz.tmp");
        try {
            // VACUUM INTO writes the snapshot file and is rejected by SQLite when PRAGMA query_only=ON.
            try (Connection c = open(normSrc, false);
                 Statement s = c.createStatement()) {
                String escaped = tmpDb.toAbsolutePath().toString().replace("'", "''");
                s.execute("VACUUM INTO '" + escaped + "'");
            }
            byte[] buf = new byte[1 << 16];
            try (InputStream in = new BufferedInputStream(Files.newInputStream(tmpDb, LinkOption.NOFOLLOW_LINKS), 1 << 16);
                 OutputStream out = new GZIPOutputStream(new BufferedOutputStream(
                         Files.newOutputStream(tmpGz, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING), 1 << 16))) {
                for (int n; (n = in.read(buf)) >= 0; ) {
                    out.write(buf, 0, n);
                }
            }
            try {
                Files.move(tmpGz, normDst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tmpGz, normDst, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmpDb);
            Files.deleteIfExists(tmpGz);
        }
    }

    /** Searches across any number of cached archive and live-index SQLite shards using FTS5/BM25. */
    public static Page searchShards(List<Shard> shards, Query query) throws IOException {
        if (query == null || query.query() == null || query.query().isBlank()) {
            throw new IllegalArgumentException("Search query must not be blank");
        }
        int limit = query.effectiveLimit();
        int offset = query.effectiveOffset();
        int perShardCap = Math.min(500, offset + limit + 1);
        List<Hit> allHits = new ArrayList<>();
        int searched = 0;

        for (Shard shard : shards) {
            if (shard == null || shard.dbPath() == null
                    || !Files.isRegularFile(shard.dbPath(), LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (query.store() != null && !query.store().isBlank() && !"all".equalsIgnoreCase(query.store())
                    && !query.store().equalsIgnoreCase(shard.storeName())) {
                continue;
            }
            if (query.host() != null && !query.host().isBlank()
                    && !shard.hostId().toLowerCase(Locale.ROOT).contains(query.host().toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (query.scope() != null && !query.scope().isBlank() && !"all".equalsIgnoreCase(query.scope())) {
                if ("live".equalsIgnoreCase(query.scope()) && !shard.isLiveSnapshot()) {
                    continue;
                }
                if ("archived".equalsIgnoreCase(query.scope()) && shard.isLiveSnapshot()) {
                    continue;
                }
            }
            try (Connection c = open(shard.dbPath(), true)) {
                if (hasTable(c, "archive_fts")) {
                    searched++;
                    queryArchiveShard(c, shard, query, perShardCap, allHits);
                } else if (hasTable(c, "transcript_fts")) {
                    if (query.kind() != null && !query.kind().isBlank() && !"chats".equalsIgnoreCase(query.kind())) {
                        continue;
                    }
                    searched++;
                    queryLiveTranscriptShard(c, shard, query, perShardCap, allHits);
                }
            } catch (SQLException e) {
                throw new IOException("Search failed on shard " + shard.storeName() + "/" + shard.hostId()
                        + ": " + e.getMessage(), e);
            }
        }

        // SQLite FTS5 bm25() returns negative scores (more negative = better match).
        allHits.sort(Comparator.comparingDouble(Hit::score)
                .thenComparing(Hit::started, Comparator.reverseOrder())
                .thenComparing(Hit::sessionId));

        if (offset >= allHits.size()) {
            return new Page(List.of(), offset, null, searched);
        }
        int end = Math.min(allHits.size(), offset + limit);
        Integer nextOffset = end < allHits.size() ? end : null;
        return new Page(List.copyOf(allHits.subList(offset, end)), offset, nextOffset, searched);
    }

    private static void queryArchiveShard(Connection c, Shard shard, Query q, int cap, List<Hit> out) throws SQLException {
        StringBuilder sql = new StringBuilder(
                "SELECT i.kind, i.session_id, i.blob_key, i.read_key, i.agent, i.project, i.started, "
                        + "ch.line, snippet(archive_fts, 0, '[', ']', '...', 18), bm25(archive_fts) "
                        + "FROM archive_fts JOIN archive_chunks ch ON ch.id = archive_fts.rowid "
                        + "JOIN archive_items i ON i.blob_key = ch.blob_key WHERE archive_fts MATCH ?");
        List<Object> params = new ArrayList<>();
        params.add(sanitizeFtsQuery(q.query()));
        if (q.kind() != null && !q.kind().isBlank()) {
            sql.append(" AND i.kind = ?");
            params.add(q.kind());
        }
        if (q.sessionPrefix() != null && !q.sessionPrefix().isBlank()) {
            sql.append(" AND i.session_id LIKE ? ESCAPE '\\'");
            params.add(escapeLike(q.sessionPrefix()) + "%");
        }
        if (q.agent() != null && !q.agent().isBlank()) {
            sql.append(" AND lower(i.agent) LIKE ? ESCAPE '\\'");
            params.add("%" + escapeLike(q.agent().toLowerCase(Locale.ROOT)) + "%");
        }
        if (q.project() != null && !q.project().isBlank()) {
            sql.append(" AND lower(i.project) LIKE ? ESCAPE '\\'");
            params.add("%" + escapeLike(q.project().toLowerCase(Locale.ROOT)) + "%");
        }
        sql.append(" ORDER BY bm25(archive_fts), ch.id LIMIT ?");
        params.add(cap);

        try (PreparedStatement p = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                p.setObject(i + 1, params.get(i));
            }
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    out.add(new Hit(
                            shard.storeName(),
                            shard.hostId(),
                            "archived",
                            nonNull(r.getString(1)),
                            nonNull(r.getString(2)),
                            nonNull(r.getString(3)),
                            nonNull(r.getString(4)),
                            nonNull(r.getString(5)),
                            nonNull(r.getString(6)),
                            nonNull(r.getString(7)),
                            r.getInt(8),
                            nonNull(r.getString(9)),
                            r.getDouble(10)));
                }
            }
        }
    }

    /**
     * Quotes unquoted FTS5 tokens containing syntax operators (such as {@code -}, {@code :},
     * {@code .}, {@code /}) so queries like {@code meridian-restore-704} or {@code cuda-12.9}
     * match as phrases instead of throwing {@code SQLITE_ERROR: no such column}.
     */
    static String sanitizeFtsQuery(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        int i = 0;
        int len = trimmed.length();
        while (i < len) {
            while (i < len && Character.isWhitespace(trimmed.charAt(i))) i++;
            if (i >= len) break;
            if (!out.isEmpty()) out.append(' ');
            if (trimmed.charAt(i) == '"') {
                int end = trimmed.indexOf('"', i + 1);
                if (end > i) {
                    out.append(trimmed, i, end + 1);
                    i = end + 1;
                    continue;
                }
            }
            int start = i;
            while (i < len && !Character.isWhitespace(trimmed.charAt(i))) i++;
            String token = trimmed.substring(start, i);
            if ("AND".equals(token) || "OR".equals(token) || "NOT".equals(token)
                    || token.matches("[A-Za-z0-9_]+\\*?")) {
                out.append(token);
            } else {
                out.append('"').append(token.replace("\"", "\"\"")).append('"');
            }
        }
        return out.toString();
    }

    private static void queryLiveTranscriptShard(Connection c, Shard shard, Query q, int cap, List<Hit> out) throws SQLException {
        boolean hasRetired = hasTable(c, "retired_sessions");
        StringBuilder sql = new StringBuilder(
                "SELECT s.session, s.agent, s.project, s.started, ch.line, "
                        + "snippet(transcript_fts, 0, '[', ']', '...', 18), bm25(transcript_fts) "
                        + "FROM transcript_fts JOIN transcript_chunks ch ON ch.id = transcript_fts.rowid "
                        + "JOIN search_sources s ON s.path = ch.source WHERE transcript_fts MATCH ? AND s.kind='transcript'");
        if (hasRetired) {
            sql.append(" AND NOT EXISTS (SELECT 1 FROM retired_sessions r WHERE r.session = s.session)");
        }
        List<Object> params = new ArrayList<>();
        params.add(sanitizeFtsQuery(q.query()));
        if (q.sessionPrefix() != null && !q.sessionPrefix().isBlank()) {
            sql.append(" AND s.session LIKE ? ESCAPE '\\'");
            params.add(escapeLike(q.sessionPrefix()) + "%");
        }
        if (q.agent() != null && !q.agent().isBlank()) {
            sql.append(" AND lower(COALESCE(s.agent,'')) LIKE ? ESCAPE '\\'");
            params.add("%" + escapeLike(q.agent().toLowerCase(Locale.ROOT)) + "%");
        }
        if (q.project() != null && !q.project().isBlank()) {
            sql.append(" AND lower(COALESCE(s.project,'')) LIKE ? ESCAPE '\\'");
            params.add("%" + escapeLike(q.project().toLowerCase(Locale.ROOT)) + "%");
        }
        sql.append(" ORDER BY bm25(transcript_fts), ch.id LIMIT ?");
        params.add(cap);

        try (PreparedStatement p = c.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                p.setObject(i + 1, params.get(i));
            }
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    String sessionId = nonNull(r.getString(1));
                    String readKey = "blobs/chats/" + sessionId + "/transcript.txt.gz";
                    out.add(new Hit(
                            shard.storeName(),
                            shard.hostId(),
                            "live",
                            "chats",
                            sessionId,
                            readKey,
                            readKey,
                            nonNull(r.getString(2)),
                            nonNull(r.getString(3)),
                            nonNull(r.getString(4)),
                            r.getInt(5),
                            nonNull(r.getString(6)),
                            r.getDouble(7)));
                }
            }
        }
    }

    /** Counts indexed items in a SQLite shard (works for both archive and live shards). */
    public static int countIndexedItems(Path dbPath) {
        if (dbPath == null || !Files.isRegularFile(dbPath, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        try (Connection c = open(dbPath, true);
             Statement s = c.createStatement()) {
            if (hasTable(c, "archive_items")) {
                try (ResultSet r = s.executeQuery("SELECT COUNT(*) FROM archive_items")) {
                    return r.next() ? r.getInt(1) : 0;
                }
            }
            if (hasTable(c, "search_sources")) {
                try (ResultSet r = s.executeQuery("SELECT COUNT(*) FROM search_sources WHERE kind='transcript'")) {
                    return r.next() ? r.getInt(1) : 0;
                }
            }
        } catch (SQLException ignored) {
            return 0;
        }
        return 0;
    }

    private static void initSchema(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            try (ResultSet v = s.executeQuery("PRAGMA user_version")) {
                if (v.next() && v.getInt(1) == SCHEMA_VERSION) {
                    return;
                }
            }
            s.execute("PRAGMA journal_mode=DELETE");
            s.execute("CREATE TABLE IF NOT EXISTS archive_items ("
                    + "blob_key TEXT PRIMARY KEY, "
                    + "read_key TEXT NOT NULL, "
                    + "kind TEXT NOT NULL, "
                    + "session_id TEXT NOT NULL, "
                    + "host_id TEXT NOT NULL, "
                    + "agent TEXT NOT NULL, "
                    + "project TEXT NOT NULL, "
                    + "started TEXT NOT NULL, "
                    + "sha256 TEXT NOT NULL, "
                    + "bytes INTEGER NOT NULL, "
                    + "archived_at INTEGER NOT NULL)");
            s.execute("CREATE INDEX IF NOT EXISTS archive_items_session ON archive_items(session_id)");
            s.execute("CREATE TABLE IF NOT EXISTS archive_chunks ("
                    + "id INTEGER PRIMARY KEY, "
                    + "blob_key TEXT NOT NULL, "
                    + "line INTEGER NOT NULL, "
                    + "part INTEGER NOT NULL, "
                    + "text TEXT NOT NULL)");
            s.execute("CREATE INDEX IF NOT EXISTS archive_chunks_key ON archive_chunks(blob_key)");
            s.execute("CREATE VIRTUAL TABLE IF NOT EXISTS archive_fts USING fts5("
                    + "text, content='archive_chunks', content_rowid='id')");
            s.execute("CREATE TRIGGER IF NOT EXISTS archive_chunks_ai AFTER INSERT ON archive_chunks BEGIN "
                    + "INSERT INTO archive_fts(rowid, text) VALUES (new.id, new.text); END");
            s.execute("CREATE TRIGGER IF NOT EXISTS archive_chunks_ad AFTER DELETE ON archive_chunks BEGIN "
                    + "INSERT INTO archive_fts(archive_fts, rowid, text) VALUES ('delete', old.id, old.text); END");
            s.execute("PRAGMA user_version=" + SCHEMA_VERSION);
        }
    }

    private static Connection open(Path dbPath, boolean readOnly) throws SQLException {
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new SQLException("SQLite JDBC driver not found", e);
        }
        String url = readOnly
                ? "jdbc:sqlite:" + dbPath.toUri() + "?mode=ro"
                : "jdbc:sqlite:" + dbPath.toUri();
        Connection c = DriverManager.getConnection(url);
        try {
            try (Statement s = c.createStatement()) {
                s.execute("PRAGMA busy_timeout=5000");
                if (readOnly) {
                    s.execute("PRAGMA query_only=ON");
                }
            }
            // Register collations/functions used by ConversationSearchIndex live snapshots.
            Collation.create(c, "JAVA_NOCASE", new Collation() {
                @Override protected int xCompare(String a, String b) {
                    return String.CASE_INSENSITIVE_ORDER.compare(a, b);
                }
            });
            Collation.create(c, "JAVA_BINARY", new Collation() {
                @Override protected int xCompare(String a, String b) {
                    return a.compareTo(b);
                }
            });
            Function.create(c, "java_lower", new Function() {
                @Override protected void xFunc() throws SQLException {
                    String text = value_text(0);
                    if (text == null) {
                        result();
                    } else {
                        result(text.toLowerCase(Locale.ROOT));
                    }
                }
            });
            return c;
        } catch (Exception e) {
            c.close();
            throw e;
        }
    }

    private static boolean hasTable(Connection c, String name) throws SQLException {
        try (PreparedStatement p = c.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name=?")) {
            p.setString(1, name);
            try (ResultSet r = p.executeQuery()) {
                return r.next();
            }
        }
    }

    private static void appendChunked(List<LineChunk> chunks, int lineNo, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        int part = 0;
        for (int start = 0; start < text.length(); start += CHUNK_CHARS) {
            int end = Math.min(text.length(), start + CHUNK_CHARS);
            chunks.add(new LineChunk(lineNo, part++, text.substring(start, end)));
        }
    }

    private static String normalizeTarName(String raw) {
        String s = raw == null ? "" : raw;
        while (s.startsWith("./")) {
            s = s.substring(2);
        }
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return s;
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private record LineChunk(int line, int part, String text) {}
}
