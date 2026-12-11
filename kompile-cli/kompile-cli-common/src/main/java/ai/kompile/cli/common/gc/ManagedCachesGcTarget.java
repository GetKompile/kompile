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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Inspects and (only when explicitly targeted) clears Kompile-managed caches under
 * {@code <kompile-home>/cache} (Vulkan shader/pipeline cache, Triton JIT kernels, DSP plans,
 * AppCDS archives, LSP checks, MCP adapter caches).
 *
 * <p>Never selected by default so {@code kompile gc run} does not discard warm compiled caches
 * unless the user explicitly asks for {@code cache}.
 */
public final class ManagedCachesGcTarget implements GcTarget {

    public static final String ID = "cache";

    /**
     * Rebuildable caches Kompile keeps inside a project's own {@code .kompile/cache}: GitHub blobs
     * (re-downloaded) and draft line stats (recomputed from {@code drafts.git}, which is never touched).
     */
    static final List<String> PROJECT_CACHES = List.of("github", "drafts");

    @Override public String id() { return ID; }

    @Override public String description() {
        return "Clear managed caches under ~/.kompile/cache (Vulkan, Triton, DSP, CDS, LSP) and project "
                + ".kompile/cache/{github,drafts} — rebuilt on demand";
    }

    @Override public boolean reversible() { return false; }

    @Override public boolean defaultSelected() { return false; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        List<ManagedCacheCatalog.CacheSpec> specs = ManagedCacheCatalog.discoverKompileCaches(options.getKompileHome());
        List<Path> projectCaches = projectCaches(options);
        if (specs.isEmpty() && projectCaches.isEmpty()) {
            return new GcResult(ID, dryRun, 0L, 0L, 0, List.of("no managed caches under cache/"), List.of());
        }

        record Measured(ManagedCacheCatalog.CacheSpec spec, long bytes) { }
        List<Measured> measured = new ArrayList<>(specs.size());
        long scanned = 0L;
        for (ManagedCacheCatalog.CacheSpec spec : specs) {
            long bytes = GcFiles.size(spec.path());
            scanned += bytes;
            measured.add(new Measured(spec, bytes));
        }
        measured.sort(Comparator.comparingLong(Measured::bytes).reversed());

        long reclaimed = 0L;
        int items = 0;
        List<String> failures = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        for (Measured m : measured) {
            if (m.bytes() <= 0L) continue;
            ManagedCacheCatalog.ClearOutcome outcome = ManagedCacheCatalog.clearCache(m.spec(), null, dryRun);
            reclaimed += outcome.reclaimedBytes();
            items += outcome.itemsRemoved();
            failures.addAll(outcome.failures());
            if (notes.size() < 5) {
                String subSummary = topSubdirsSummary(m.spec().path());
                notes.add(m.spec().name() + ": " + GcReport.formatBytes(m.bytes())
                        + (subSummary.isEmpty() ? "" : " (" + subSummary + ")"));
            }
        }
        for (Path cache : projectCaches) {
            long bytes = GcFiles.size(cache);
            scanned += bytes;
            if (bytes <= 0L) continue;
            if (!dryRun) {
                try {
                    GcFiles.delete(cache);
                } catch (IOException failure) {
                    failures.add(cache + ": " + failure.getMessage());
                    continue;
                }
            }
            reclaimed += bytes;
            items++;
            if (notes.size() < 10) notes.add(cache + ": " + GcReport.formatBytes(bytes));
        }
        if (notes.isEmpty()) {
            notes.add("managed caches are empty");
        } else {
            notes.add(0, (dryRun ? "explicit opt-in: would clear " : "cleared ")
                    + items + " cache entr" + (items == 1 ? "y" : "ies"));
        }
        return new GcResult(ID, dryRun, scanned, reclaimed, items, notes, failures);
    }

    /** Existing project cache dirs for every project root in scope; the Kompile home's own caches are excluded. */
    static List<Path> projectCaches(GcOptions options) {
        List<Path> out = new ArrayList<>();
        Path homeCache = options.getKompileHome().resolve("cache").toAbsolutePath().normalize();
        for (Path project : options.projectRoots()) {
            for (String name : PROJECT_CACHES) {
                Path dir = project.resolve(".kompile").resolve("cache").resolve(name).toAbsolutePath().normalize();
                if (dir.startsWith(homeCache)) continue;
                if (Files.isDirectory(dir, NOFOLLOW_LINKS) && !Files.isSymbolicLink(dir) && !out.contains(dir)) {
                    out.add(dir);
                }
            }
        }
        return out;
    }

    static String topSubdirsSummary(Path dir) {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return "";
        record Sub(String name, long bytes) { }
        List<Sub> subs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path child : stream.toList()) {
                if (!Files.isDirectory(child, NOFOLLOW_LINKS) || Files.isSymbolicLink(child)) continue;
                long b = GcFiles.size(child);
                if (b > 0L) subs.add(new Sub(child.getFileName().toString(), b));
            }
        } catch (IOException ignored) {
            return "";
        }
        if (subs.isEmpty()) return "";
        subs.sort(Comparator.comparingLong(Sub::bytes).reversed());
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(subs.size(), 3);
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(", ");
            sb.append(subs.get(i).name()).append(' ').append(GcReport.formatBytes(subs.get(i).bytes()));
        }
        return sb.toString();
    }
}
