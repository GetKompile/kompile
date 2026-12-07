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

package ai.kompile.cli.main.blob;

import ai.kompile.cli.common.blob.ArchiveBlobStore;
import ai.kompile.cli.common.blob.ArchiveIndexStore;
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.blob.FilesystemArchiveBlobStore;
import ai.kompile.cli.main.chat.ConversationSearchIndex;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Projects a Kompile CLI harness's own {@code ~/.kompile/} transcripts and archives through the
 * {@link ArchiveBlobStore} interface so another harness instance can search and read them.
 *
 * <p>Strictly enforces a key allowlist: only {@code manifests/*} and {@code blobs/<allowed-scope>/*}
 * are addressable. Never exposes {@code auth.json}, {@code config/}, or arbitrary paths.</p>
 *
 * <p>When {@code readOnly} is false, {@link #put} and {@link #delete} write into a dedicated
 * {@code storageRoot} ({@link FilesystemArchiveBlobStore}) so a trusted harness instance can also
 * act as a self-hosted central archive store.</p>
 */
public final class LocalKompileBlobAdapter implements ArchiveBlobStore {

    private final Path kompileHome;
    private final String hostId;
    private final boolean readOnly;
    private final boolean shareLiveTranscripts;
    private final Set<String> allowedScopes;
    private final Path snapshotCacheDir;
    private final FilesystemArchiveBlobStore writableBacking;

    private volatile long cachedLiveSourceMtime = -1L;
    private volatile long cachedLiveSourceSize = -1L;

    public LocalKompileBlobAdapter(Path kompileHome,
                                   String hostId,
                                   boolean readOnly,
                                   boolean shareLiveTranscripts,
                                   List<String> scopes,
                                   Path writableStorageRoot) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.hostId = BlobStoreConfig.sanitizeHostId(hostId);
        this.readOnly = readOnly;
        this.shareLiveTranscripts = shareLiveTranscripts;
        this.allowedScopes = (scopes == null || scopes.isEmpty())
                ? new LinkedHashSet<>(List.of("chats", "logs", "components"))
                : new LinkedHashSet<>(scopes);
        this.snapshotCacheDir = this.kompileHome.resolve("cache").resolve("blob-serve-snapshots");
        this.writableBacking = readOnly ? null : new FilesystemArchiveBlobStore(
                writableStorageRoot != null
                        ? writableStorageRoot
                        : this.kompileHome.resolve("blob-server").resolve("blobs"),
                false);
    }

    @Override
    public boolean isReadOnly() {
        return readOnly;
    }

    @Override
    public Optional<BlobMeta> head(String key) throws IOException {
        String valid = ArchiveBlobStore.validateKey(key);
        enforceAllowedKey(valid);
        if (writableBacking != null) {
            Optional<BlobMeta> backed = writableBacking.head(valid);
            if (backed.isPresent()) {
                return backed;
            }
        }
        Path resolved = resolveVirtualFile(valid);
        if (resolved == null || !Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        long size = Files.size(resolved);
        Instant modified = Files.getLastModifiedTime(resolved, LinkOption.NOFOLLOW_LINKS).toInstant();
        String etag = ArchiveBlobStore.sha256File(resolved);
        return Optional.of(new BlobMeta(valid, size, etag, modified));
    }

    @Override
    public BlobMeta put(String key, Path sourceFile, String sha256Hex) throws IOException {
        if (readOnly || writableBacking == null) {
            throw new IOException("Blob store server is read-only");
        }
        String valid = ArchiveBlobStore.validateKey(key);
        enforceAllowedKey(valid);
        return writableBacking.put(valid, sourceFile, sha256Hex);
    }

    @Override
    public void get(String key, Path destinationFile) throws IOException {
        String valid = ArchiveBlobStore.validateKey(key);
        enforceAllowedKey(valid);
        if (writableBacking != null && writableBacking.head(valid).isPresent()) {
            writableBacking.get(valid, destinationFile);
            return;
        }
        Path resolved = resolveVirtualFile(valid);
        if (resolved == null || !Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
            throw new NoSuchFileException("Blob not found: " + valid);
        }
        Path dest = destinationFile.toAbsolutePath().normalize();
        Path parent = dest.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, ".serve-get-", ".tmp");
        try {
            Files.copy(resolved, tmp, StandardCopyOption.REPLACE_EXISTING);
            moveAtomic(tmp, dest);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    public void delete(String key) throws IOException {
        if (readOnly || writableBacking == null) {
            throw new IOException("Blob store server is read-only");
        }
        String valid = ArchiveBlobStore.validateKey(key);
        enforceAllowedKey(valid);
        writableBacking.delete(valid);
    }

    @Override
    public List<BlobMeta> list(String prefix) throws IOException {
        String validPrefix = ArchiveBlobStore.validatePrefix(prefix);
        Map<String, BlobMeta> byKey = new LinkedHashMap<>();

        if (writableBacking != null) {
            for (BlobMeta m : writableBacking.list(validPrefix)) {
                if (isAllowedKey(m.key())) {
                    byKey.put(m.key(), m);
                }
            }
        }

        String liveManifestKey = "manifests/" + hostId + "/live-index.sqlite.gz";
        if (shareLiveTranscripts && allowedScopes.contains("chats") && liveManifestKey.startsWith(validPrefix)) {
            Path snap = ensureLiveIndexSnapshot();
            if (snap != null && Files.isRegularFile(snap, LinkOption.NOFOLLOW_LINKS)) {
                byKey.putIfAbsent(liveManifestKey, metaForFile(liveManifestKey, snap));
            }
        }

        String archiveManifestKey = "manifests/" + hostId + "/archive-index.sqlite.gz";
        if (archiveManifestKey.startsWith(validPrefix)) {
            Path snap = ensureArchiveIndexSnapshot();
            if (snap != null && Files.isRegularFile(snap, LinkOption.NOFOLLOW_LINKS)) {
                byKey.putIfAbsent(archiveManifestKey, metaForFile(archiveManifestKey, snap));
            }
        }

        if (allowedScopes.contains("chats") && ("blobs/chats/".startsWith(validPrefix) || validPrefix.startsWith("blobs/chats/"))) {
            listChats(validPrefix, byKey);
        }
        if (allowedScopes.contains("logs") && ("blobs/logs/".startsWith(validPrefix) || validPrefix.startsWith("blobs/logs/"))) {
            listLogs(validPrefix, byKey);
        }
        if (allowedScopes.contains("config-archives")
                && ("blobs/config-archives/".startsWith(validPrefix) || validPrefix.startsWith("blobs/config-archives/"))) {
            listFlatFiles("blobs/config-archives/", kompileHome.resolve("archives"), ".zip", validPrefix, byKey);
        }
        if (allowedScopes.contains("memory-backups")
                && ("blobs/memory-backups/".startsWith(validPrefix) || validPrefix.startsWith("blobs/memory-backups/"))) {
            listFlatFiles("blobs/memory-backups/global/", kompileHome.resolve("memory-backups"), ".tar.gz", validPrefix, byKey);
        }

        List<BlobMeta> out = new ArrayList<>(byKey.values());
        out.sort(Comparator.comparing(BlobMeta::key));
        return out;
    }

    private void listChats(String validPrefix, Map<String, BlobMeta> out) throws IOException {
        Path conversations = kompileHome.resolve("conversations");
        if (!Files.isDirectory(conversations, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (shareLiveTranscripts) {
            try (Stream<Path> s = Files.list(conversations)) {
                for (Path f : s.toList()) {
                    if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(f)) {
                        continue;
                    }
                    String name = f.getFileName().toString();
                    if (!name.endsWith(".txt")) {
                        continue;
                    }
                    String sessionId = name.substring(0, name.length() - 4);
                    String key = "blobs/chats/" + sessionId + "/transcript.txt.gz";
                    if (key.startsWith(validPrefix)) {
                        long size = Files.size(f);
                        Instant mod = Files.getLastModifiedTime(f, LinkOption.NOFOLLOW_LINKS).toInstant();
                        out.putIfAbsent(key, new BlobMeta(key, size, size + "-" + mod.toEpochMilli(), mod));
                    }
                }
            }
        }
        Path trash = conversations.resolve(".trash");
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
                    String uuid = archiveDir.getFileName().toString();
                    Path tarGz = archiveDir.resolve("files.tar.gz");
                    if (Files.isRegularFile(tarGz, LinkOption.NOFOLLOW_LINKS)) {
                        String tarKey = "blobs/chats/" + sessionId + "/" + uuid + "/files.tar.gz";
                        if (tarKey.startsWith(validPrefix)) {
                            out.putIfAbsent(tarKey, quickMeta(tarKey, tarGz));
                        }
                        String txKey = "blobs/chats/" + sessionId + "/" + uuid + "/transcript.txt.gz";
                        if (txKey.startsWith(validPrefix)) {
                            out.putIfAbsent(txKey, quickMeta(txKey, tarGz));
                        }
                    }
                    Path manifest = archiveDir.resolve("manifest.json");
                    if (Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
                        String mKey = "blobs/chats/" + sessionId + "/" + uuid + "/manifest.json";
                        if (mKey.startsWith(validPrefix)) {
                            out.putIfAbsent(mKey, quickMeta(mKey, manifest));
                        }
                    }
                }
            }
        }
    }

    private void listLogs(String validPrefix, Map<String, BlobMeta> out) throws IOException {
        Path logsArchive = kompileHome.resolve("logs").resolve("archive");
        if (!Files.isDirectory(logsArchive, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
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
                if (key.startsWith(validPrefix)) {
                    out.putIfAbsent(key, quickMeta(key, f));
                }
            }
        }
    }

    private static void listFlatFiles(String keyPrefix, Path dir, String suffix, String validPrefix,
                                      Map<String, BlobMeta> out) throws IOException {
        for (Path f : listDir(dir)) {
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(f)) {
                continue;
            }
            String name = f.getFileName().toString();
            if (!name.endsWith(suffix)) {
                continue;
            }
            String key = keyPrefix + name;
            if (key.startsWith(validPrefix)) {
                out.putIfAbsent(key, quickMeta(key, f));
            }
        }
    }

    private Path resolveVirtualFile(String key) throws IOException {
        if (key.equals("manifests/" + hostId + "/live-index.sqlite.gz")) {
            return (shareLiveTranscripts && allowedScopes.contains("chats")) ? ensureLiveIndexSnapshot() : null;
        }
        if (key.equals("manifests/" + hostId + "/archive-index.sqlite.gz")) {
            return ensureArchiveIndexSnapshot();
        }
        if (key.startsWith("blobs/chats/")) {
            if (!allowedScopes.contains("chats")) {
                return null;
            }
            String rel = key.substring("blobs/chats/".length());
            String[] parts = rel.split("/", -1);
            if (parts.length == 2 && "transcript.txt.gz".equals(parts[1]) && shareLiveTranscripts) {
                Path liveTxt = kompileHome.resolve("conversations").resolve(parts[0] + ".txt");
                if (Files.isRegularFile(liveTxt, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(liveTxt)) {
                    return gzipCached(liveTxt, "live-tx-" + parts[0]);
                }
                return null;
            }
            if (parts.length == 3) {
                Path archiveDir = kompileHome.resolve("conversations").resolve(".trash")
                        .resolve(parts[0]).resolve(parts[1]);
                if ("files.tar.gz".equals(parts[2])) {
                    return archiveDir.resolve("files.tar.gz");
                }
                if ("manifest.json".equals(parts[2])) {
                    return archiveDir.resolve("manifest.json");
                }
                if ("transcript.txt.gz".equals(parts[2])) {
                    Path tarGz = archiveDir.resolve("files.tar.gz");
                    if (Files.isRegularFile(tarGz, LinkOption.NOFOLLOW_LINKS)) {
                        return extractTranscriptGzCached(tarGz, parts[0], parts[1]);
                    }
                }
            }
            return null;
        }
        if (key.startsWith("blobs/logs/") && allowedScopes.contains("logs")) {
            String rel = key.substring("blobs/logs/".length());
            return kompileHome.resolve("logs").resolve("archive").resolve(rel).normalize();
        }
        if (key.startsWith("blobs/config-archives/") && allowedScopes.contains("config-archives")) {
            String name = key.substring("blobs/config-archives/".length());
            return kompileHome.resolve("archives").resolve(name).normalize();
        }
        if (key.startsWith("blobs/memory-backups/global/") && allowedScopes.contains("memory-backups")) {
            String name = key.substring("blobs/memory-backups/global/".length());
            return kompileHome.resolve("memory-backups").resolve(name).normalize();
        }
        return null;
    }

    private synchronized Path ensureLiveIndexSnapshot() throws IOException {
        Path conversations = kompileHome.resolve("conversations");
        if (!Files.isDirectory(conversations, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            new ConversationSearchIndex(conversations).syncTranscripts();
        } catch (SQLException e) {
            throw new IOException("Failed to sync local conversation index: " + e.getMessage(), e);
        }
        Path db = conversations.resolve(".search-index.db");
        if (!Files.isRegularFile(db, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        long mtime = Files.getLastModifiedTime(db, LinkOption.NOFOLLOW_LINKS).toMillis();
        long size = Files.size(db);
        Path snap = snapshotCacheDir.resolve("live-index.sqlite.gz");
        if (Files.isRegularFile(snap, LinkOption.NOFOLLOW_LINKS)
                && cachedLiveSourceMtime == mtime && cachedLiveSourceSize == size) {
            return snap;
        }
        try {
            ArchiveIndexStore.snapshotDatabaseGzip(db, snap);
            cachedLiveSourceMtime = mtime;
            cachedLiveSourceSize = size;
            return snap;
        } catch (SQLException e) {
            throw new IOException("Failed to snapshot live index: " + e.getMessage(), e);
        }
    }

    private synchronized Path ensureArchiveIndexSnapshot() throws IOException {
        Files.createDirectories(snapshotCacheDir);
        Path localDb = snapshotCacheDir.resolve("serve-archive-index.sqlite");
        ArchiveIndexStore idx = new ArchiveIndexStore(localDb);
        boolean any = false;
        try {
            idx.ensureInitialized();
            Path trash = kompileHome.resolve("conversations").resolve(".trash");
            if (allowedScopes.contains("chats") && Files.isDirectory(trash, LinkOption.NOFOLLOW_LINKS)) {
                for (Path sessionDir : listDir(trash)) {
                    if (!Files.isDirectory(sessionDir, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(sessionDir)) {
                        continue;
                    }
                    String sessionId = sessionDir.getFileName().toString();
                    for (Path archiveDir : listDir(sessionDir)) {
                        Path tarGz = archiveDir.resolve("files.tar.gz");
                        if (!Files.isRegularFile(tarGz, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        any = true;
                        String uuid = archiveDir.getFileName().toString();
                        String blobKey = "blobs/chats/" + sessionId + "/" + uuid + "/files.tar.gz";
                        String readKey = "blobs/chats/" + sessionId + "/" + uuid + "/transcript.txt.gz";
                        String sha = ArchiveBlobStore.sha256File(tarGz);
                        if (!idx.isIndexed(blobKey, sha)) {
                            ArchiveIndexStore.ItemMeta meta = new ArchiveIndexStore.ItemMeta(
                                    blobKey, readKey, "chats", sessionId, hostId, "", "", "",
                                    sha, Files.size(tarGz), Files.getLastModifiedTime(tarGz).toMillis());
                            idx.indexChatTarGz(meta, tarGz);
                        }
                    }
                }
            }
            if (!any) {
                return null;
            }
            Path snap = snapshotCacheDir.resolve("archive-index.sqlite.gz");
            ArchiveIndexStore.snapshotDatabaseGzip(localDb, snap);
            return snap;
        } catch (SQLException e) {
            throw new IOException("Failed to build archive index snapshot: " + e.getMessage(), e);
        }
    }

    private Path gzipCached(Path sourceFile, String cacheName) throws IOException {
        Files.createDirectories(snapshotCacheDir);
        Path target = snapshotCacheDir.resolve(cacheName + ".gz");
        long srcMtime = Files.getLastModifiedTime(sourceFile, LinkOption.NOFOLLOW_LINKS).toMillis();
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                && Files.getLastModifiedTime(target, LinkOption.NOFOLLOW_LINKS).toMillis() >= srcMtime) {
            return target;
        }
        Path tmp = Files.createTempFile(snapshotCacheDir, ".gz-", ".tmp");
        try {
            byte[] buf = new byte[1 << 16];
            try (InputStream in = new BufferedInputStream(Files.newInputStream(sourceFile, LinkOption.NOFOLLOW_LINKS), 1 << 16);
                 OutputStream out = new GZIPOutputStream(new BufferedOutputStream(
                         Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING), 1 << 16))) {
                for (int n; (n = in.read(buf)) >= 0; ) {
                    out.write(buf, 0, n);
                }
            }
            moveAtomic(tmp, target);
            return target;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private Path extractTranscriptGzCached(Path tarGz, String sessionId, String uuid) throws IOException {
        Files.createDirectories(snapshotCacheDir);
        Path target = snapshotCacheDir.resolve("arch-tx-" + sessionId + "-" + uuid + ".txt.gz");
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            return target;
        }
        Path tmp = Files.createTempFile(snapshotCacheDir, ".arch-tx-", ".tmp");
        try {
            String want = sessionId + ".txt";
            boolean found = false;
            try (InputStream fis = new BufferedInputStream(Files.newInputStream(tarGz, LinkOption.NOFOLLOW_LINKS), 1 << 16);
                 GZIPInputStream gz = new GZIPInputStream(fis);
                 TarArchiveInputStream tar = new TarArchiveInputStream(gz)) {
                for (TarArchiveEntry entry; (entry = tar.getNextEntry()) != null; ) {
                    String name = entry.getName();
                    while (name.startsWith("./")) {
                        name = name.substring(2);
                    }
                    if (!entry.isDirectory() && name.equals(want)) {
                        try (OutputStream out = new GZIPOutputStream(new BufferedOutputStream(
                                Files.newOutputStream(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING), 1 << 16))) {
                            tar.transferTo(out);
                        }
                        found = true;
                        break;
                    }
                }
            }
            if (!found) {
                return null;
            }
            moveAtomic(tmp, target);
            return target;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void enforceAllowedKey(String validKey) throws IOException {
        if (!isAllowedKey(validKey)) {
            throw new IOException("Key not permitted by blob server policy: " + validKey);
        }
    }

    private boolean isAllowedKey(String key) {
        if (key.equals(".kompile-probe") || key.startsWith("manifests/")) {
            return true;
        }
        if (allowedScopes.contains("components")
                && (key.startsWith("extensions/")
                || key.startsWith("releases/")
                || key.startsWith("backends/")
                || key.equals("catalog.json")
                || key.equals("artifacts/catalog.json"))) {
            return true;
        }
        if (key.startsWith("blobs/")) {
            String rest = key.substring("blobs/".length());
            int slash = rest.indexOf('/');
            if (slash <= 0) {
                return false;
            }
            String scope = rest.substring(0, slash);
            return allowedScopes.contains(scope);
        }
        return false;
    }

    private static BlobMeta metaForFile(String key, Path file) throws IOException {
        long size = Files.size(file);
        Instant mod = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant();
        String etag = ArchiveBlobStore.sha256File(file);
        return new BlobMeta(key, size, etag, mod);
    }

    private static BlobMeta quickMeta(String key, Path file) throws IOException {
        long size = Files.size(file);
        Instant mod = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant();
        return new BlobMeta(key, size, size + "-" + mod.toEpochMilli(), mod);
    }

    private static List<Path> listDir(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.toList();
        }
    }

    private static void moveAtomic(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
