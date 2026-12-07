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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Scans a scope root and produces a stable, path-sorted inventory of syncable
 * files for the requested component families.
 *
 * <p>Traversal rules: regular non-symlink files only, no package directories
 * or hidden entries beyond the first level, with {@code graph.jsonl.tmp} style
 * temporaries and any {@link SyncCatalog#NEVER_SYNCED_NAMES} entry excluded.</p>
 */
public final class SyncInventoryScanner {

    private SyncInventoryScanner() {
    }

    public static Map<String, List<SyncEntry>> scan(Path scopeRoot, List<String> components) throws IOException {
        return scan(SyncPaths.configured(scopeRoot, SyncScope.GLOBAL, null), components);
    }

    static Map<String, List<SyncEntry>> scan(SyncPaths paths, List<String> components) throws IOException {
        paths.validateComponents(components);
        Map<String, List<SyncEntry>> inventory = new TreeMap<>();
        for (String component : components) {
            List<SyncEntry> entries = new ArrayList<>();
            if (SyncCatalog.isHarness(component)) {
                for (var file : paths.harnessFiles(component).entrySet()) {
                    SyncEntry candidate = SyncEntry.file(component, file.getKey(), null, 0, null);
                    Path target = paths.resolve(candidate);
                    if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                        byte[] bytes = paths.read(candidate);
                        entries.add(SyncEntry.file(component, file.getKey(), SyncSession.sha256(bytes), bytes.length, null));
                    }
                }
            } else if (SyncCatalog.CLI_SETTINGS.equals(component) || SyncCatalog.CREDENTIALS.equals(component)) {
                var names = SyncCatalog.CREDENTIALS.equals(component) ? List.of("auth.json")
                        : List.of("chat-config.json", "harness-config.json", "judge-defaults.json");
                for (String name : names) {
                    var candidate = SyncEntry.file(component, name, null, 0, null);
                    Path target = paths.resolve(candidate);
                    if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                        byte[] bytes = paths.read(candidate);
                        entries.add(SyncEntry.file(component, name, SyncSession.sha256(bytes), bytes.length, null));
                    }
                }
            } else {
                Path root = paths.componentRoot(component);
                SyncPaths.rejectLinks(root);
                if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                    scanComponent(paths, root, component, entries);
                }
            }
            entries.sort(Comparator.comparing(SyncEntry::relativePath));
            inventory.put(component, entries);
        }
        return inventory;
    }

    private static void scanComponent(SyncPaths paths, Path componentRoot, String component, List<SyncEntry> out) throws IOException {
        Files.walkFileTree(componentRoot, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                if (!dir.equals(componentRoot)) {
                    boolean skipNeverSynced = !SyncCatalog.EXTENSIONS.equals(component)
                            && SyncCatalog.NEVER_SYNCED_NAMES.contains(name);
                    if (name.startsWith(".") || skipNeverSynced) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String name = file.getFileName().toString();
                if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                    return FileVisitResult.CONTINUE;
                }
                String lowerName = name.toLowerCase(Locale.ROOT);
                if (name.startsWith(".")
                        || lowerName.endsWith(".lock")
                        || lowerName.endsWith(".db")
                        || lowerName.endsWith(".db-wal")
                        || lowerName.endsWith(".db-shm")
                        || lowerName.endsWith(".sqlite")
                        || lowerName.endsWith(".sqlite-wal")
                        || lowerName.endsWith(".sqlite-shm")) {
                    return FileVisitResult.CONTINUE;
                }
                boolean skipNeverSyncedFile = !SyncCatalog.EXTENSIONS.equals(component)
                        && SyncCatalog.NEVER_SYNCED_NAMES.contains(lowerName);
                if (name.endsWith(".tmp") || skipNeverSyncedFile) {
                    return FileVisitResult.CONTINUE;
                }
                String relative = componentRoot.relativize(file).toString().replace('\\', '/');
                if (!SyncPaths.allowedCliPath(component, relative)) return FileVisitResult.CONTINUE;
                String unitId = unitIdFor(component, relative);
                if (attrs.size() > 16 * 1024 * 1024) throw new IOException("Sync file exceeds 16MiB: " + component + "/" + relative);
                try {
                    if (SyncCatalog.isSensitive(component)) {
                        byte[] bytes = paths.read(SyncEntry.file(component, relative, null, 0, unitId));
                        out.add(SyncEntry.file(component, relative, SyncSession.sha256(bytes), bytes.length, unitId));
                    } else {
                        boolean executable = SyncCatalog.EXTENSIONS.equals(component) && Files.isExecutable(file);
                        out.add(SyncEntry.file(component, relative, sha256(file), Files.size(file), unitId, executable));
                    }
                } catch (IOException e) {
                    if (SyncCatalog.isSensitive(component)) throw e;
                    // Unreadable ordinary files are skipped rather than failing the whole inventory.
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Logical unit identity. Skills and roles are packaged whole: every file
     * under {@code <name>/} or {@code <name>.<ext>} belongs to one unit.
     */
    static String unitIdFor(String component, String relativePath) {
        if (SyncCatalog.SKILLS.equals(component)) {
            int slash = relativePath.indexOf('/');
            if (slash > 0) {
                return component + ":" + relativePath.substring(0, slash);
            }
            int dot = relativePath.lastIndexOf('.');
            return component + ":" + (dot > 0 ? relativePath.substring(0, dot) : relativePath);
        }
        return null;
    }

    public static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        try (var in = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        StringBuilder sb = new StringBuilder(digest.getDigestLength() * 2);
        for (byte b : digest.digest()) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
