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

package ai.kompile.cli.common.gc;

import ai.kompile.utils.NativeLibraryResolver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Measures {@code <kompile-home>/native-libs} and prunes stale extracted {@code classpath-*}
 * native library caches while keeping any cache actively locked by a live JVM plus the newest
 * {@link GcOptions#getNativeLibsKeep()} cache(s) per platform directory.
 *
 * <p>Non-{@code classpath-*} files (such as manually side-loaded libraries) are measured in the
 * scanned total and never deleted.
 */
public final class NativeLibsGcTarget implements GcTarget {

    public static final String ID = "native-libs";

    @Override public String id() { return ID; }

    @Override public String description() {
        return "Prune stale extracted classpath-* native library caches (keeps active + locked)";
    }

    @Override public boolean reversible() { return false; }

    @Override public boolean defaultSelected() { return true; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        Path root = options.getKompileHome().resolve("native-libs");
        if (!Files.exists(root, NOFOLLOW_LINKS)) {
            return new GcResult(ID, dryRun, 0L, 0L, 0, List.of("no native-libs directory"), List.of());
        }

        long scanned = GcFiles.size(root);
        int keepPerPlatform = options.getNativeLibsKeep();
        if (keepPerPlatform <= 0) {
            return new GcResult(ID, dryRun, scanned, 0L, 0,
                    List.of("native-libs pruning disabled (nativeLibsKeep=0)"), List.of());
        }

        List<Path> groups = discoverCacheGroups(root);
        record CacheEntry(Path path, long bytes, long lastModifiedMillis, boolean inUse) { }

        List<CacheEntry> candidates = new ArrayList<>();
        int totalCaches = 0;
        int lockedCount = 0;
        for (Path group : groups) {
            List<CacheEntry> entries = new ArrayList<>();
            for (Path child : listDirectories(group)) {
                if (!child.getFileName().toString().startsWith(NativeLibraryResolver.CLASSPATH_CACHE_PREFIX)) {
                    continue;
                }
                long[] st = GcFiles.stats(child);
                boolean inUse = NativeLibraryResolver.isClasspathCacheInUse(child);
                entries.add(new CacheEntry(child, st[0], st[1], inUse));
            }
            if (entries.isEmpty()) {
                continue;
            }
            totalCaches += entries.size();
            entries.sort(Comparator.comparingLong(CacheEntry::lastModifiedMillis).reversed()
                    .thenComparing(e -> e.path().getFileName().toString(), Comparator.reverseOrder()));

            int kept = 0;
            for (CacheEntry entry : entries) {
                if (entry.inUse()) {
                    kept++;
                    lockedCount++;
                    continue;
                }
                if (kept < keepPerPlatform) {
                    kept++;
                    continue;
                }
                candidates.add(entry);
            }
        }

        long reclaimed = 0L;
        int items = 0;
        List<String> failures = new ArrayList<>();
        for (CacheEntry candidate : candidates) {
            if (dryRun) {
                reclaimed += candidate.bytes();
                items++;
            } else {
                try {
                    GcFiles.delete(candidate.path());
                    reclaimed += candidate.bytes();
                    items++;
                } catch (IOException e) {
                    failures.add(candidate.path().getFileName() + ": " + e.getMessage());
                }
            }
        }

        List<String> notes = new ArrayList<>();
        if (totalCaches == 0) {
            notes.add("no classpath-* native caches found");
        } else if (candidates.isEmpty()) {
            notes.add("all " + totalCaches + " classpath cache(s) retained (keep=" + keepPerPlatform
                    + " per platform" + (lockedCount > 0 ? ", " + lockedCount + " locked by live JVM" : "") + ")");
        } else {
            notes.add((dryRun ? "would remove " : "removed ") + items + " of " + totalCaches
                    + " classpath cache(s) (keeping newest " + keepPerPlatform + " per platform"
                    + (lockedCount > 0 ? " + " + lockedCount + " locked by live JVM" : "") + ")");
        }
        return new GcResult(ID, dryRun, scanned, reclaimed, items, notes, failures);
    }

    private static List<Path> discoverCacheGroups(Path root) {
        List<Path> groups = new ArrayList<>();
        groups.add(root);
        for (Path child : listDirectories(root)) {
            if (!child.getFileName().toString().startsWith(NativeLibraryResolver.CLASSPATH_CACHE_PREFIX)) {
                groups.add(child);
            }
        }
        return groups;
    }

    private static List<Path> listDirectories(Path dir) {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.filter(p -> !Files.isSymbolicLink(p) && Files.isDirectory(p, NOFOLLOW_LINKS))
                    .toList();
        } catch (IOException ignored) {
            return List.of();
        }
    }
}
