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

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Minimal streaming blob store interface shared by all Kompile CLI harness backends
 * (S3-compatible object stores, local/mounted filesystems, and harness-to-harness HTTP/TLS stores).
 *
 * <p>Keys are forward-slash-delimited relative object paths without leading slashes,
 * {@code .}, {@code ..}, backslashes, or control characters.</p>
 */
public interface ArchiveBlobStore extends AutoCloseable {

    record BlobMeta(String key, long size, String etag, Instant lastModified) {
        public BlobMeta {
            key = validateKey(key);
            etag = etag == null ? "" : etag;
            lastModified = lastModified == null ? Instant.EPOCH : lastModified;
        }
    }

    /** True if this store rejects {@link #put} and {@link #delete}. */
    boolean isReadOnly();

    /** Returns metadata for {@code key}, or empty if absent. */
    Optional<BlobMeta> head(String key) throws IOException;

    /** Uploads {@code sourceFile} to {@code key}. Computes SHA-256 if {@code sha256Hex} is null/blank. */
    BlobMeta put(String key, Path sourceFile, String sha256Hex) throws IOException;

    /** Streams {@code key} to {@code destinationFile} atomically. */
    void get(String key, Path destinationFile) throws IOException;

    /** Removes {@code key} if present (idempotent). */
    void delete(String key) throws IOException;

    /** Lists all objects whose key starts with {@code prefix} (empty string lists everything). */
    List<BlobMeta> list(String prefix) throws IOException;

    @Override
    default void close() throws IOException {
        // Most implementations require no teardown.
    }

    /** Validates an object key against traversal, empty segments, and unsafe characters. */
    static String validateKey(String key) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("Blob key must not be empty");
        }
        if (key.length() > 1024) {
            throw new IllegalArgumentException("Blob key exceeds 1024 characters");
        }
        if (key.startsWith("/") || key.endsWith("/") || key.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Invalid blob key: " + key);
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("Blob key contains control character");
            }
        }
        String[] segments = key.split("/", -1);
        for (String seg : segments) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                throw new IllegalArgumentException("Invalid blob key segment in: " + key);
            }
        }
        return key;
    }

    /** Validates a prefix (may be empty or end with '/'). */
    static String validatePrefix(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return "";
        }
        String normalized = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
        if (!normalized.isEmpty()) {
            validateKey(normalized);
        }
        return prefix;
    }

    /** Computes lowercase hex SHA-256 of a regular file without following symlinks. */
    static String sha256File(Path file) throws IOException {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected regular non-symlink file: " + file);
        }
        MessageDigest digest = newSha256();
        byte[] buf = new byte[1 << 16];
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS), 1 << 16)) {
            for (int n; (n = in.read(buf)) >= 0; ) {
                digest.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
