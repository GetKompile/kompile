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

import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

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
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Coordinates syncing local Kompile harness archives to/from {@link ArchiveBlobStore}s, caching
 * remote SQLite FTS5 index shards, searching across local &amp; remote instances, paging remote
 * transcripts/logs, and restoring archived sessions on demand.
 */
public final class ArchiveBlobSyncService {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final String MANIFESTS_PREFIX = "manifests/";

    private final Path kompileHome;
    private final Path workingDirectory;

    public ArchiveBlobSyncService(Path kompileHome, Path workingDirectory) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.workingDirectory = workingDirectory == null ? null : workingDirectory.toAbsolutePath().normalize();
    }

    public record SyncSummary(String storeName,
                              boolean dryRun,
                              int uploaded,
                              long uploadedBytes,
                              int skippedAlreadyRemote,
                              int evictedLocally,
                              long evictedBytes,
                              int indexesPulled,
                              List<String> notes,
                              List<String> failures) {}

    public record ReadPage(String storeName,
                           String key,
                           int offset,
                           int limit,
                           int totalLines,
                           Integer nextOffset,
                           List<String> lines) {}

    public record RestoreSummary(String storeName,
                                 String sessionId,
                                 String archiveKey,
                                 boolean dryRun,
                                 long bytes) {}

    public SyncSummary sync(String storeName,
                            ArchiveBlobStore store,
                            BlobStoreConfig config,
                            BlobStoreConfig.StoreEntry entry,
                            List<String> requestedScopes,
                            String direction,
                            boolean evictLocal,
                            boolean dryRun) throws IOException {
        String dir = direction == null || direction.isBlank() ? "both" : direction.toLowerCase(Locale.ROOT);
        boolean doPush = ("both".equals(dir) || "push".equals(dir)) && !store.isReadOnly() && !entry.readOnly;
        boolean doPull = "both".equals(dir) || "pull".equals(dir);

        int uploaded = 0;
        long uploadedBytes = 0L;
        int skipped = 0;
        int evicted = 0;
        long evictedBytes = 0L;
        int pulled = 0;
        List<String> notes = new ArrayList<>();
        List<String> failures = new ArrayList<>();

        if (("push".equals(dir)) && (store.isReadOnly() || entry.readOnly)) {
            notes.add("store '" + storeName + "' is read-only; push skipped");
        }

        String hostId = config.effectiveHostId();
        Path localIndexDb = localArchiveIndexPath(storeName);
        ArchiveIndexStore indexStore = new ArchiveIndexStore(localIndexDb);
        Set<String> scopes = resolveScopes(requestedScopes, entry);

        if (doPush) {
            List<LocalArchiveCandidate> candidates = discoverLocalArchives(scopes);
            boolean indexUpdated = false;
            for (LocalArchiveCandidate c : candidates) {
                try {
                    Optional<ArchiveBlobStore.BlobMeta> remote = store.head(c.blobKey());
                    long size = Files.size(c.localFile());
                    String sha = ArchiveBlobStore.sha256File(c.localFile());
                    boolean existsRemote = remote.isPresent() && remote.get().size() == size;

                    if (existsRemote) {
                        skipped++;
                    } else if (dryRun) {
                        uploaded++;
                        uploadedBytes += size;
                    } else {
                        ArchiveBlobStore.BlobMeta putMeta = store.put(c.blobKey(), c.localFile(), sha);
                        uploaded++;
                        uploadedBytes += putMeta.size();

                        if ("chats".equals(c.kind())) {
                            if (c.manifestFile() != null && Files.isRegularFile(c.manifestFile(), LinkOption.NOFOLLOW_LINKS)) {
                                String manifestKey = c.blobKey().replace("/files.tar.gz", "/manifest.json");
                                store.put(manifestKey, c.manifestFile(), null);
                            }
                            if (c.readKey() != null && !c.readKey().equals(c.blobKey())) {
                                uploadCompanionTranscript(store, c.sessionId(), c.localFile(), c.readKey());
                            }
                        }
                    }

                    if (!dryRun) {
                        if (!indexStore.isIndexed(c.blobKey(), sha)) {
                            ArchiveIndexStore.ItemMeta meta = new ArchiveIndexStore.ItemMeta(
                                    c.blobKey(), c.readKey(), c.kind(), c.sessionId(), hostId,
                                    "", "", "", sha, size, c.archivedAt());
                            indexCandidate(indexStore, meta, c.localFile());
                            indexUpdated = true;
                        }
                        if (evictLocal && "chats".equals(c.kind()) && c.manifestFile() != null) {
                            Optional<ArchiveBlobStore.BlobMeta> verified = store.head(c.blobKey());
                            if (verified.isPresent() && verified.get().size() == size) {
                                markEvictedManifest(c.manifestFile(), storeName, c.blobKey(), sha, size);
                                Files.deleteIfExists(c.localFile());
                                evicted++;
                                evictedBytes += size;
                            }
                        }
                    } else if (evictLocal && "chats".equals(c.kind())) {
                        evicted++;
                        evictedBytes += size;
                    }
                } catch (IOException | SQLException failure) {
                    failures.add(c.blobKey() + ": " + failure.getMessage());
                }
            }

            if (indexUpdated || (!dryRun && Files.isRegularFile(localIndexDb, LinkOption.NOFOLLOW_LINKS)
                    && store.head(MANIFESTS_PREFIX + hostId + "/archive-index.sqlite.gz").isEmpty())) {
                if (!dryRun) {
                    Path snapGz = localIndexDb.resolveSibling("archive-index.sqlite.gz");
                    try {
                        ArchiveIndexStore.snapshotDatabaseGzip(localIndexDb, snapGz);
                        store.put(MANIFESTS_PREFIX + hostId + "/archive-index.sqlite.gz", snapGz, null);
                        notes.add("published index manifests/" + hostId + "/archive-index.sqlite.gz");
                    } catch (SQLException e) {
                        failures.add("publish index: " + e.getMessage());
                    } finally {
                        Files.deleteIfExists(snapGz);
                    }
                }
            }
            if (dryRun && uploaded > 0) {
                notes.add("would upload " + uploaded + " archive(s)");
            }
        }

        if (doPull) {
            try {
                pulled = pullRemoteIndexes(storeName, store, dryRun);
                if (pulled > 0) {
                    notes.add((dryRun ? "would pull " : "pulled ") + pulled + " remote index shard(s)");
                }
            } catch (IOException failure) {
                failures.add("pull indexes: " + failure.getMessage());
            }
        }

        return new SyncSummary(storeName, dryRun, uploaded, uploadedBytes, skipped,
                evicted, evictedBytes, pulled, notes, failures);
    }

    /** Pulls new/changed {@code manifests/<host>/*-index.sqlite.gz} shards into local cache. */
    public int pullRemoteIndexes(String storeName, ArchiveBlobStore store, boolean dryRun) throws IOException {
        List<ArchiveBlobStore.BlobMeta> manifests = store.list(MANIFESTS_PREFIX);
        Path storeCache = storeIndexCacheDir(storeName);
        if (!dryRun) {
            Files.createDirectories(storeCache);
        }
        int pulled = 0;
        for (ArchiveBlobStore.BlobMeta meta : manifests) {
            String key = meta.key();
            if (!key.endsWith("-index.sqlite.gz")) {
                continue;
            }
            String rel = key.substring(MANIFESTS_PREFIX.length());
            String[] parts = rel.split("/", 2);
            if (parts.length != 2) {
                continue;
            }
            String host = BlobStoreConfig.sanitizeHostId(parts[0]);
            String scope = parts[1].startsWith("live-") ? "live" : "archived";
            String fileBase = host + "__" + scope;
            Path dbPath = storeCache.resolve(fileBase + ".sqlite");
            Path etagPath = storeCache.resolve(fileBase + ".etag");
            String existingEtag = Files.isRegularFile(etagPath, LinkOption.NOFOLLOW_LINKS)
                    ? Files.readString(etagPath, StandardCharsets.UTF_8).trim() : "";
            String remoteTag = meta.etag() != null && !meta.etag().isEmpty()
                    ? meta.etag() : (meta.size() + "-" + meta.lastModified().toEpochMilli());
            if (!existingEtag.isEmpty() && existingEtag.equals(remoteTag)
                    && Files.isRegularFile(dbPath, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            pulled++;
            if (!dryRun) {
                Path gzTmp = Files.createTempFile(storeCache, ".idx-", ".sqlite.gz.tmp");
                Path dbTmp = Files.createTempFile(storeCache, ".idx-", ".sqlite.tmp");
                try {
                    store.get(key, gzTmp);
                    gunzipToFile(gzTmp, dbTmp);
                    moveAtomic(dbTmp, dbPath);
                    Files.writeString(etagPath, remoteTag, StandardCharsets.UTF_8);
                } finally {
                    Files.deleteIfExists(gzTmp);
                    Files.deleteIfExists(dbTmp);
                }
            }
        }
        if (!dryRun) {
            Files.writeString(storeCache.resolve(".last-refresh"),
                    Long.toString(Instant.now().toEpochMilli()), StandardCharsets.UTF_8);
        }
        return pulled;
    }

    /** Refreshes remote index caches for any store whose TTL has elapsed. */
    public void refreshStaleIndexes(Map<String, ArchiveBlobStore> stores,
                                    BlobStoreConfig config,
                                    boolean force) {
        long ttlMs = Math.max(0L, config.indexRefreshTtlSeconds) * 1000L;
        long now = Instant.now().toEpochMilli();
        for (Map.Entry<String, ArchiveBlobStore> e : stores.entrySet()) {
            Path stamp = storeIndexCacheDir(e.getKey()).resolve(".last-refresh");
            boolean stale = force || !Files.isRegularFile(stamp, LinkOption.NOFOLLOW_LINKS);
            if (!stale && ttlMs > 0) {
                try {
                    long last = Long.parseLong(Files.readString(stamp, StandardCharsets.UTF_8).trim());
                    stale = (now - last) >= ttlMs;
                } catch (Exception ignored) {
                    stale = true;
                }
            }
            if (stale) {
                try {
                    pullRemoteIndexes(e.getKey(), e.getValue(), false);
                } catch (IOException ignored) {
                    // Best-effort refresh; cached shards remain searchable offline.
                }
            }
        }
    }

    /** Lists all cached local + remote SQLite index shards across configured stores. */
    public List<ArchiveIndexStore.Shard> listCachedShards(Set<String> allowedStores) throws IOException {
        List<ArchiveIndexStore.Shard> shards = new ArrayList<>();
        Path cacheRoot = BlobStoreConfig.cacheDirectory(kompileHome).toPath();
        if (!Files.isDirectory(cacheRoot, LinkOption.NOFOLLOW_LINKS)) {
            return shards;
        }
        try (Stream<Path> storeDirs = Files.list(cacheRoot)) {
            for (Path storeDir : storeDirs.toList()) {
                if (!Files.isDirectory(storeDir, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String storeName = storeDir.getFileName().toString();
                if (allowedStores != null && !allowedStores.isEmpty() && !allowedStores.contains(storeName)) {
                    continue;
                }
                Path indexDir = storeDir.resolve("indexes");
                if (!Files.isDirectory(indexDir, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                try (Stream<Path> files = Files.list(indexDir)) {
                    for (Path file : files.toList()) {
                        String name = file.getFileName().toString();
                        if (!name.endsWith(".sqlite") || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        String stem = name.substring(0, name.length() - ".sqlite".length());
                        int sep = stem.lastIndexOf("__");
                        String host = sep > 0 ? stem.substring(0, sep) : stem;
                        String scope = sep > 0 ? stem.substring(sep + 2) : "archived";
                        shards.add(new ArchiveIndexStore.Shard(storeName, host, scope, file));
                    }
                }
            }
        }
        shards.sort(Comparator.comparing(ArchiveIndexStore.Shard::storeName)
                .thenComparing(ArchiveIndexStore.Shard::hostId)
                .thenComparing(ArchiveIndexStore.Shard::scope));
        return shards;
    }

    /** Searches across all cached shards (refreshing stale ones first when {@code stores} is supplied). */
    public ArchiveIndexStore.Page search(Map<String, ArchiveBlobStore> stores,
                                         BlobStoreConfig config,
                                         ArchiveIndexStore.Query query,
                                         boolean refresh) throws IOException {
        if (refresh && stores != null && !stores.isEmpty()) {
            refreshStaleIndexes(stores, config, false);
        }
        Set<String> allowed = stores == null || stores.isEmpty() ? null : stores.keySet();
        List<ArchiveIndexStore.Shard> shards = listCachedShards(allowed);
        return ArchiveIndexStore.searchShards(shards, query);
    }

    /**
     * Fetches (with local object caching) and pages a remote transcript or gzipped log.
     * Accepts either a full blob key or a bare {@code sessionId}.
     */
    public ReadPage readRemote(String storeName,
                               ArchiveBlobStore store,
                               String keyOrSessionId,
                               int offset,
                               int limit) throws IOException {
        String key = resolveReadKey(store, keyOrSessionId);
        Path objectCacheDir = BlobStoreConfig.cacheDirectory(kompileHome).toPath()
                .resolve(storeName).resolve("objects");
        Files.createDirectories(objectCacheDir);
        String cacheFileName = sha256Hex(key) + (key.endsWith(".gz") ? ".gz" : ".dat");
        Path cached = objectCacheDir.resolve(cacheFileName);
        if (!Files.isRegularFile(cached, LinkOption.NOFOLLOW_LINKS)) {
            store.get(key, cached);
        }
        int start = Math.max(1, offset <= 0 ? 1 : offset);
        int pageSize = limit <= 0 ? 200 : Math.min(2000, limit);
        List<String> lines = new ArrayList<>();
        int lineNo = 0;
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(cached, LinkOption.NOFOLLOW_LINKS), 1 << 16);
             InputStream decoded = key.endsWith(".gz") ? new GZIPInputStream(raw) : raw;
             BufferedReader reader = new BufferedReader(new InputStreamReader(decoded, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (lineNo >= start && lines.size() < pageSize) {
                    lines.add(line);
                }
            }
        }
        Integer next = (start + lines.size() - 1) < lineNo ? (start + lines.size()) : null;
        return new ReadPage(storeName, key, start, pageSize, lineNo, next, lines);
    }

    /** Downloads a remote archived session into local {@code .trash/} and restores it. */
    public RestoreSummary restoreSession(String storeName,
                                         ArchiveBlobStore store,
                                         String sessionId,
                                         boolean dryRun) throws IOException {
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) {
            throw new IllegalArgumentException("Invalid session id: " + sessionId);
        }
        String prefix = "blobs/chats/" + sessionId + "/";
        List<ArchiveBlobStore.BlobMeta> matches = store.list(prefix);
        ArchiveBlobStore.BlobMeta archive = matches.stream()
                .filter(m -> m.key().endsWith("/files.tar.gz"))
                .max(Comparator.comparing(ArchiveBlobStore.BlobMeta::lastModified))
                .orElseThrow(() -> new NoSuchFileException("No remote chat archive found for session: " + sessionId));

        if (dryRun) {
            return new RestoreSummary(storeName, sessionId, archive.key(), true, archive.size());
        }

        // Extract <uuid> from blobs/chats/<sessionId>/<uuid>/files.tar.gz
        String remainder = archive.key().substring(prefix.length());
        int slash = remainder.indexOf('/');
        String uuid = slash > 0 ? remainder.substring(0, slash) : "remote";
        Path conversations = kompileHome.resolve("conversations");
        Path trashEntry = conversations.resolve(".trash").resolve(sessionId).resolve(uuid);
        Files.createDirectories(trashEntry);

        store.get(archive.key(), trashEntry.resolve("files.tar.gz"));
        String manifestKey = archive.key().replace("/files.tar.gz", "/manifest.json");
        Path manifestPath = trashEntry.resolve("manifest.json");
        if (store.head(manifestKey).isPresent()) {
            store.get(manifestKey, manifestPath);
        } else {
            ObjectNode manifest = MAPPER.createObjectNode();
            manifest.put("sessionId", sessionId);
            manifest.put("packed", true);
            manifest.put("complete", true);
            manifest.put("retiredAt", archive.lastModified().toEpochMilli());
            manifest.putArray("paths").add(sessionId + ".txt");
            Files.writeString(manifestPath, MAPPER.writeValueAsString(manifest), StandardCharsets.UTF_8);
        }
        Path retiredDir = conversations.resolve(".retired");
        Files.createDirectories(retiredDir);
        Files.writeString(retiredDir.resolve(sessionId),
                ".trash/" + sessionId + "/" + uuid, StandardCharsets.UTF_8);
        ChatTranscriptRetention.restore(conversations.toFile(), sessionId);
        return new RestoreSummary(storeName, sessionId, archive.key(), false, archive.size());
    }

    /** Counts local packed archives currently eligible for upload. */
    public int countLocalArchives(List<String> scopes) throws IOException {
        Set<String> resolved = scopes == null || scopes.isEmpty()
                ? new LinkedHashSet<>(BlobStoreConfig.ALL_SCOPES)
                : new LinkedHashSet<>(scopes);
        return discoverLocalArchives(resolved).size();
    }

    private String resolveReadKey(ArchiveBlobStore store, String keyOrSessionId) throws IOException {
        if (keyOrSessionId == null || keyOrSessionId.isBlank()) {
            throw new IllegalArgumentException("Key or session_id is required");
        }
        String trimmed = keyOrSessionId.trim();
        if (trimmed.contains("/")) {
            return ArchiveBlobStore.validateKey(trimmed);
        }
        String liveKey = "blobs/chats/" + trimmed + "/transcript.txt.gz";
        if (store.head(liveKey).isPresent()) {
            return liveKey;
        }
        List<ArchiveBlobStore.BlobMeta> matches = store.list("blobs/chats/" + trimmed + "/");
        return matches.stream()
                .filter(m -> m.key().endsWith("/transcript.txt.gz"))
                .max(Comparator.comparing(ArchiveBlobStore.BlobMeta::lastModified))
                .map(ArchiveBlobStore.BlobMeta::key)
                .orElseThrow(() -> new NoSuchFileException("No remote transcript found for: " + trimmed));
    }

    private List<LocalArchiveCandidate> discoverLocalArchives(Set<String> scopes) throws IOException {
        List<LocalArchiveCandidate> out = new ArrayList<>();
        if (scopes.contains("chats")) {
            Path trash = kompileHome.resolve("conversations").resolve(".trash");
            if (Files.isDirectory(trash, LinkOption.NOFOLLOW_LINKS)) {
                for (Path sessionDir : listDir(trash)) {
                    if (!Files.isDirectory(sessionDir, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(sessionDir)) {
                        continue;
                    }
                    String sessionId = sessionDir.getFileName().toString();
                    for (Path archiveDir : listDir(sessionDir)) {
                        if (!Files.isDirectory(archiveDir, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(archiveDir)) {
                            continue;
                        }
                        Path tarGz = archiveDir.resolve("files.tar.gz");
                        Path manifest = archiveDir.resolve("manifest.json");
                        if (!Files.isRegularFile(tarGz, LinkOption.NOFOLLOW_LINKS)
                                || !Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        JsonNode m = readJsonQuietly(manifest);
                        if (m == null || !m.path("complete").asBoolean(false) || m.path("restored").asBoolean(false)) {
                            continue;
                        }
                        String uuid = archiveDir.getFileName().toString();
                        long retiredAt = m.path("retiredAt").asLong(Files.getLastModifiedTime(tarGz).toMillis());
                        String blobKey = "blobs/chats/" + sessionId + "/" + uuid + "/files.tar.gz";
                        String readKey = "blobs/chats/" + sessionId + "/" + uuid + "/transcript.txt.gz";
                        out.add(new LocalArchiveCandidate("chats", sessionId, blobKey, readKey, tarGz, manifest, retiredAt));
                    }
                }
            }
        }
        if (scopes.contains("logs")) {
            Path logsArchive = kompileHome.resolve("logs").resolve("archive");
            if (Files.isDirectory(logsArchive, LinkOption.NOFOLLOW_LINKS)) {
                try (Stream<Path> walk = Files.walk(logsArchive, 4)) {
                    for (Path f : walk.toList()) {
                        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(f)) {
                            continue;
                        }
                        if (!f.getFileName().toString().endsWith(".log.gz")) {
                            continue;
                        }
                        String rel = logsArchive.relativize(f).toString().replace('\\', '/');
                        String key = "blobs/logs/" + rel;
                        out.add(new LocalArchiveCandidate("logs", rel, key, key, f, null,
                                Files.getLastModifiedTime(f).toMillis()));
                    }
                }
            }
        }
        if (scopes.contains("config-archives")) {
            Path configArchives = kompileHome.resolve("archives");
            for (Path f : listDir(configArchives)) {
                if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(f)) {
                    continue;
                }
                String name = f.getFileName().toString();
                if (!name.endsWith(".zip")) {
                    continue;
                }
                String key = "blobs/config-archives/" + name;
                out.add(new LocalArchiveCandidate("config-archives", name, key, key, f, null,
                        Files.getLastModifiedTime(f).toMillis()));
            }
        }
        if (scopes.contains("memory-backups")) {
            collectTarGzSnapshots("memory-backups", "global", kompileHome.resolve("memory-backups"), out);
            if (workingDirectory != null) {
                collectTarGzSnapshots("memory-backups", projectSlug(workingDirectory),
                        workingDirectory.resolve(".kompile").resolve("memory-backups"), out);
            }
        }
        if (scopes.contains("enforcer-archive") && workingDirectory != null) {
            collectTarGzSnapshots("enforcer-archive", projectSlug(workingDirectory),
                    workingDirectory.resolve(".kompile").resolve("enforcer-archive"), out);
        }
        return out;
    }

    private static void collectTarGzSnapshots(String kind, String namespace, Path root,
                                              List<LocalArchiveCandidate> out) throws IOException {
        for (Path f : listDir(root)) {
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(f)) {
                continue;
            }
            String name = f.getFileName().toString();
            if (!name.endsWith(".tar.gz")) {
                continue;
            }
            String key = "blobs/" + kind + "/" + namespace + "/" + name;
            out.add(new LocalArchiveCandidate(kind, name, key, key, f, null,
                    Files.getLastModifiedTime(f).toMillis()));
        }
    }

    private static void uploadCompanionTranscript(ArchiveBlobStore store, String sessionId,
                                                  Path tarGz, String readKey) throws IOException {
        String target = sessionId + ".txt";
        Path tmp = Files.createTempFile(tarGz.getParent(), ".tx-extract-", ".txt.gz.tmp");
        try {
            boolean found = false;
            try (InputStream fis = new BufferedInputStream(Files.newInputStream(tarGz, LinkOption.NOFOLLOW_LINKS), 1 << 16);
                 GZIPInputStream gz = new GZIPInputStream(fis);
                 TarArchiveInputStream tar = new TarArchiveInputStream(gz)) {
                for (TarArchiveEntry entry; (entry = tar.getNextEntry()) != null; ) {
                    String name = entry.getName();
                    while (name.startsWith("./")) {
                        name = name.substring(2);
                    }
                    if (!entry.isDirectory() && name.equals(target)) {
                        try (OutputStream out = new GZIPOutputStream(new BufferedOutputStream(
                                Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING), 1 << 16))) {
                            tar.transferTo(out);
                        }
                        found = true;
                        break;
                    }
                }
            }
            if (found) {
                store.put(readKey, tmp, null);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void indexCandidate(ArchiveIndexStore indexStore, ArchiveIndexStore.ItemMeta meta,
                                       Path localFile) throws IOException, SQLException {
        if ("chats".equals(meta.kind())) {
            indexStore.indexChatTarGz(meta, localFile);
        } else if ("logs".equals(meta.kind())) {
            indexStore.indexGzipText(meta, localFile);
        } else {
            indexStore.indexArchiveMetadata(meta, localFile);
        }
    }

    private static void markEvictedManifest(Path manifestPath, String storeName, String blobKey,
                                            String sha256, long bytes) throws IOException {
        JsonNode node = readJsonQuietly(manifestPath);
        ObjectNode obj = node != null && node.isObject() ? (ObjectNode) node : MAPPER.createObjectNode();
        obj.put("remoteStore", storeName);
        obj.put("remoteKey", blobKey);
        obj.put("remoteSha256", sha256);
        obj.put("remoteBytes", bytes);
        obj.put("evictedLocally", true);
        obj.put("evictedAt", Instant.now().toEpochMilli());
        Path tmp = Files.createTempFile(manifestPath.getParent(), ".manifest-", ".tmp");
        try {
            Files.writeString(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(obj), StandardCharsets.UTF_8);
            moveAtomic(tmp, manifestPath);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private Path localArchiveIndexPath(String storeName) {
        return BlobStoreConfig.cacheDirectory(kompileHome).toPath()
                .resolve(storeName).resolve("local-archive-index.sqlite");
    }

    private Path storeIndexCacheDir(String storeName) {
        return BlobStoreConfig.cacheDirectory(kompileHome).toPath()
                .resolve(storeName).resolve("indexes");
    }

    private static Set<String> resolveScopes(List<String> requested, BlobStoreConfig.StoreEntry entry) {
        if (requested != null && !requested.isEmpty()) {
            return new LinkedHashSet<>(requested);
        }
        if (entry != null && entry.scopes != null && !entry.scopes.isEmpty()) {
            return new LinkedHashSet<>(entry.scopes);
        }
        return new LinkedHashSet<>(BlobStoreConfig.ALL_SCOPES);
    }

    private static List<Path> listDir(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.toList();
        }
    }

    private static JsonNode readJsonQuietly(Path file) {
        try {
            return MAPPER.readTree(file.toFile());
        } catch (IOException ignored) {
            return null;
        }
    }

    private static void gunzipToFile(Path gzFile, Path dest) throws IOException {
        byte[] buf = new byte[1 << 16];
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(
                Files.newInputStream(gzFile, LinkOption.NOFOLLOW_LINKS), 1 << 16));
             OutputStream out = new BufferedOutputStream(
                     Files.newOutputStream(dest, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING), 1 << 16)) {
            for (int n; (n = in.read(buf)) >= 0; ) {
                out.write(buf, 0, n);
            }
        }
    }

    private static void moveAtomic(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String projectSlug(Path dir) {
        String name = dir.getFileName() == null ? "project" : dir.getFileName().toString();
        String clean = BlobStoreConfig.sanitizeHostId(name);
        return clean + "-" + sha256Hex(dir.toString()).substring(0, 8);
    }

    private static String sha256Hex(String text) {
        MessageDigest d = ArchiveBlobStore.newSha256();
        return HexFormat.of().formatHex(d.digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private record LocalArchiveCandidate(String kind,
                                         String sessionId,
                                         String blobKey,
                                         String readKey,
                                         Path localFile,
                                         Path manifestFile,
                                         long archivedAt) {}
}
