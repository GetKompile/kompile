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

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Local-filesystem or mounted-volume {@link ArchiveBlobStore}. Uses atomic temp-file replacement
 * and rejects symlinks inside the store root.
 */
public final class FilesystemArchiveBlobStore implements ArchiveBlobStore {

    private final Path root;
    private final boolean readOnly;

    public FilesystemArchiveBlobStore(Path root, boolean readOnly) {
        if (root == null) {
            throw new IllegalArgumentException("Filesystem blob store root must not be null");
        }
        this.root = root.toAbsolutePath().normalize();
        this.readOnly = readOnly;
    }

    public Path root() {
        return root;
    }

    @Override
    public boolean isReadOnly() {
        return readOnly;
    }

    @Override
    public Optional<BlobMeta> head(String key) throws IOException {
        String valid = ArchiveBlobStore.validateKey(key);
        Path target = resolveSafe(valid);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) {
            return Optional.empty();
        }
        BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String etag = ArchiveBlobStore.sha256File(target);
        return Optional.of(new BlobMeta(valid, attrs.size(), etag, attrs.lastModifiedTime().toInstant()));
    }

    @Override
    public BlobMeta put(String key, Path sourceFile, String sha256Hex) throws IOException {
        if (readOnly) {
            throw new IOException("Blob store is read-only");
        }
        String valid = ArchiveBlobStore.validateKey(key);
        if (sourceFile == null || Files.isSymbolicLink(sourceFile)
                || !Files.isRegularFile(sourceFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Source file must be a regular non-symlink file: " + sourceFile);
        }
        String sha = (sha256Hex == null || sha256Hex.isBlank())
                ? ArchiveBlobStore.sha256File(sourceFile) : sha256Hex;
        Path target = resolveSafe(valid);
        Path parent = target.getParent();
        Files.createDirectories(parent);
        rejectSymlinkAncestors(parent);
        Path tmp = Files.createTempFile(parent, ".blob-", ".tmp");
        try {
            Files.copy(sourceFile, tmp, StandardCopyOption.REPLACE_EXISTING);
            moveAtomic(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
        BasicFileAttributes attrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        return new BlobMeta(valid, attrs.size(), sha, attrs.lastModifiedTime().toInstant());
    }

    @Override
    public void get(String key, Path destinationFile) throws IOException {
        String valid = ArchiveBlobStore.validateKey(key);
        Path source = resolveSafe(valid);
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(source)) {
            throw new NoSuchFileException("Blob not found: " + valid);
        }
        Path dest = destinationFile.toAbsolutePath().normalize();
        Path parent = dest.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, ".blob-get-", ".tmp");
        try {
            Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING);
            moveAtomic(tmp, dest);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    public void delete(String key) throws IOException {
        if (readOnly) {
            throw new IOException("Blob store is read-only");
        }
        String valid = ArchiveBlobStore.validateKey(key);
        Path target = resolveSafe(valid);
        if (!Files.isSymbolicLink(target)) {
            Files.deleteIfExists(target);
        }
    }

    @Override
    public List<BlobMeta> list(String prefix) throws IOException {
        String validPrefix = ArchiveBlobStore.validatePrefix(prefix);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        List<BlobMeta> results = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.toList()) {
                if (Files.isSymbolicLink(p) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String fileName = p.getFileName().toString();
                if (fileName.startsWith(".blob-") && fileName.endsWith(".tmp")) {
                    continue;
                }
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (!rel.startsWith(validPrefix)) {
                    continue;
                }
                BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                // Fast ETag using size + mtime nanoseconds for listing; head() returns exact SHA-256.
                String etag = attrs.size() + "-" + attrs.lastModifiedTime().toInstant().toEpochMilli();
                results.add(new BlobMeta(rel, attrs.size(), etag, attrs.lastModifiedTime().toInstant()));
            }
        }
        results.sort(Comparator.comparing(BlobMeta::key));
        return results;
    }

    private Path resolveSafe(String validKey) throws IOException {
        Path resolved = root.resolve(validKey).normalize();
        if (!resolved.startsWith(root) || resolved.equals(root)) {
            throw new IOException("Blob key escapes store root: " + validKey);
        }
        rejectSymlinkAncestors(resolved);
        return resolved;
    }

    private void rejectSymlinkAncestors(Path target) throws IOException {
        for (Path p = target; p != null && p.startsWith(root) && !p.equals(root); p = p.getParent()) {
            if (Files.isSymbolicLink(p)) {
                throw new IOException("Symlink refused inside blob store: " + p);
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
}
