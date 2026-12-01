/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.common;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Symlink-safety helpers that tolerate operating-system mount symlinks (such as
 * {@code /home -> var/home} on Bazzite / Fedora Atomic / ostree or
 * {@code /var -> private/var}, {@code /tmp -> private/tmp} on macOS) while still
 * rejecting every user-controlled or leaf symbolic link.
 */
public final class SafePaths {

    private SafePaths() { }

    /**
     * Verifies that no untrusted component along {@code path} is a symbolic link,
     * resolving any trusted OS-level mount symlink ancestors to their real directory
     * target so the returned path is absolute, normalized, and free of symbolic links.
     *
     * @throws IOException if the leaf or any untrusted ancestor component is a symbolic link
     */
    public static Path requireNoUntrustedSymlinks(Path path, String errorPrefix) throws IOException {
        return requireNoUntrustedSymlinks(path, errorPrefix, SafePaths::isTrustedOsMountSymlink);
    }

    /** Testable seam allowing unit tests to supply a synthetic OS mount symlink predicate. */
    public static Path requireNoUntrustedSymlinks(Path path, String errorPrefix,
                                                  Predicate<Path> trustedOsSymlink) throws IOException {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(trustedOsSymlink, "trustedOsSymlink");
        Path absolute = path.toAbsolutePath().normalize();
        Path current = absolute.getRoot();
        int count = absolute.getNameCount();
        for (int i = 0; i < count; i++) {
            Path part = absolute.getName(i);
            current = current == null ? part : current.resolve(part);
            boolean isLeaf = (i == count - 1);
            if (Files.isSymbolicLink(current)) {
                if (!isLeaf && trustedOsSymlink.test(current)) {
                    current = current.toRealPath();
                } else {
                    String prefix = (errorPrefix == null || errorPrefix.isBlank())
                            ? "Symlink is not allowed" : errorPrefix;
                    throw new IOException(prefix + ": " + current);
                }
            }
        }
        return current != null ? current : absolute;
    }

    /**
     * Resolves only leading trusted OS-level mount symlink ancestors without following
     * or hiding any untrusted symbolic link. If an untrusted symlink is encountered,
     * resolution stops and the remaining suffix is appended verbatim so callers'
     * symlink checks still observe and reject it.
     */
    public static Path resolveTrustedPrefix(Path path) {
        return resolveTrustedPrefix(path, SafePaths::isTrustedOsMountSymlink);
    }

    /** Testable seam for {@link #resolveTrustedPrefix(Path)}. */
    public static Path resolveTrustedPrefix(Path path, Predicate<Path> trustedOsSymlink) {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(trustedOsSymlink, "trustedOsSymlink");
        Path absolute = path.toAbsolutePath().normalize();
        Path current = absolute.getRoot();
        int count = absolute.getNameCount();
        for (int i = 0; i < count; i++) {
            Path part = absolute.getName(i);
            current = current == null ? part : current.resolve(part);
            boolean isLeaf = (i == count - 1);
            if (Files.isSymbolicLink(current)) {
                if (!isLeaf && trustedOsSymlink.test(current)) {
                    try {
                        current = current.toRealPath();
                        continue;
                    } catch (IOException ignored) {
                        // Fall through and preserve the unresolved path so strict checks reject it.
                    }
                }
                for (int j = i + 1; j < count; j++) {
                    current = current.resolve(absolute.getName(j));
                }
                return current;
            }
        }
        return current != null ? current : absolute;
    }

    /**
     * Returns {@code true} only for OS/administrator-managed mount directory symlinks:
     * <ol>
     *   <li>Top-level POSIX directory symlinks directly under {@code /}
     *       (e.g. {@code /home -> var/home} on Bazzite/Fedora Atomic/ostree,
     *       {@code /var -> private/var} and {@code /tmp -> private/tmp} on macOS).</li>
     *   <li>When running as a non-root user, deeper root-owned directory symlinks
     *       whose parent directory is root-owned and neither group- nor world-writable
     *       (e.g. an administrator-managed {@code /home/&lt;user&gt; -> /mnt/data/&lt;user&gt;}).</li>
     * </ol>
     */
    public static boolean isTrustedOsMountSymlink(Path link) {
        if (link == null || !Files.isSymbolicLink(link) || !Files.isDirectory(link)) {
            return false;
        }
        Path root = link.getRoot();
        if (root == null || !"/".equals(root.toString())) {
            return false;
        }
        if (link.getNameCount() == 1) {
            return true;
        }
        if ("root".equals(System.getProperty("user.name"))) {
            return false;
        }
        Path parent = link.getParent();
        return parent != null && isRootOwned(link) && isRootOwnedRestrictedDir(parent);
    }

    private static boolean isRootOwned(Path path) {
        try {
            Object uid = Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS);
            return uid instanceof Number n && n.intValue() == 0;
        } catch (UnsupportedOperationException | IllegalArgumentException | IOException e) {
            return false;
        }
    }

    private static boolean isRootOwnedRestrictedDir(Path dir) {
        if (!isRootOwned(dir)) {
            return false;
        }
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(dir, LinkOption.NOFOLLOW_LINKS);
            return !perms.contains(PosixFilePermission.OTHERS_WRITE)
                    && !perms.contains(PosixFilePermission.GROUP_WRITE);
        } catch (UnsupportedOperationException | IOException e) {
            return false;
        }
    }
}
