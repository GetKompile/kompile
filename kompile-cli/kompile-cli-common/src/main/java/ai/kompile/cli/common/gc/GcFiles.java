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
 *  limitations under the License.
 */

package ai.kompile.cli.common.gc;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** File helpers shared by the built-in targets. Nothing here follows a symbolic link. */
public final class GcFiles {

    private GcFiles() {
    }

    /**
     * Bytes held by regular files under {@code path}. A missing path is 0. Live stores change
     * underneath a scan, so entries that vanish or cannot be read are skipped, not fatal.
     */
    public static long size(Path path) throws IOException {
        if (path == null || !Files.exists(path, NOFOLLOW_LINKS)) return 0;
        long[] bytes = {0};
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile()) bytes[0] += attributes.size();
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path file, IOException failure) {
                return FileVisitResult.CONTINUE;
            }
        });
        return bytes[0];
    }

    /**
     * Single-pass tree stats: {@code [0] = total regular-file bytes}, {@code [1] = latest mtime millis}.
     * Never follows symlinks and skips entries that vanish underneath a scan.
     */
    public static long[] stats(Path path) throws IOException {
        if (path == null || !Files.exists(path, NOFOLLOW_LINKS)) return new long[]{0L, 0L};
        long[] result = {0L, Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis()};
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile()) {
                    result[0] += attributes.size();
                    long mtime = attributes.lastModifiedTime().toMillis();
                    if (mtime > result[1]) result[1] = mtime;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path file, IOException failure) {
                return FileVisitResult.CONTINUE;
            }
        });
        return result;
    }

    /** Latest modification time across a file or directory tree without following symlinks. */
    static long lastModified(Path path) throws IOException {
        return stats(path)[1];
    }

    /** Deletes a file, link or whole directory tree. A link is removed, never its target. */
    static void delete(Path path) throws IOException {
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
