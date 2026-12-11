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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Reports every known project's {@code <project>/.kompile} store (drafts, code reviews, process
 * output, logs, caches, memory, ...) with its largest entries, and never deletes anything.
 *
 * <p>It covers all {@link KnownProjects} regardless of the run's project scope, so a report shows
 * where project space goes even when a run only cleans the current project. Cleanable parts of a
 * project store are owned by their own targets ({@code logs}, {@code process-output},
 * {@code aux-state}, {@code compress}, {@code cache}); durable stores such as {@code drafts.git}
 * and {@code code-reviews} are never deleted by gc.</p>
 */
public final class ProjectStoresGcTarget implements GcTarget {

    public static final String ID = "projects";

    private static final int TOP_ENTRIES = 6;

    @Override public String id() { return ID; }

    @Override public String description() {
        return "Project .kompile stores of every known project (drafts, code reviews, caches, logs) (report only)";
    }

    @Override public boolean reversible() { return true; }

    @Override public boolean defaultSelected() { return false; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        Set<Path> projects = new LinkedHashSet<>(KnownProjects.roots(options.getKompileHome(), options.getWorkingDirectory()));
        for (Path root : options.projectRoots()) {
            Path real = KnownProjects.realProjectRoot(root, options.getKompileHome());
            if (real != null) projects.add(real);
        }
        if (projects.isEmpty()) {
            return new GcResult(ID, dryRun, 0, 0, 0, List.of("no project .kompile stores found"), List.of());
        }
        long total = 0;
        List<String> notes = new ArrayList<>();
        for (Path project : projects) {
            Path store = project.resolve(".kompile");
            List<Entry> entries = entries(store);
            long bytes = entries.stream().mapToLong(Entry::bytes).sum();
            total += bytes;
            notes.add(project + "/.kompile: " + GcReport.formatBytes(bytes) + summary(entries));
        }
        notes.add("report only: gc never deletes durable project stores (drafts.git, code-reviews, memory)");
        return new GcResult(ID, dryRun, total, 0, 0, notes, List.of());
    }

    /** One top-level entry of a project store and the bytes under it. */
    record Entry(String name, long bytes) { }

    /** Top-level entries of a project {@code .kompile}, largest first; symlinks are not followed. */
    static List<Entry> entries(Path store) throws IOException {
        if (!Files.isDirectory(store, NOFOLLOW_LINKS)) return List.of();
        List<Entry> out = new ArrayList<>();
        try (Stream<Path> children = Files.list(store)) {
            for (Path child : children.toList()) {
                if (Files.isSymbolicLink(child)) continue;
                long bytes = GcFiles.size(child);
                if (bytes > 0) out.add(new Entry(child.getFileName().toString(), bytes));
            }
        }
        out.sort(Comparator.comparingLong(Entry::bytes).reversed().thenComparing(Entry::name));
        return out;
    }

    private static String summary(List<Entry> entries) {
        if (entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(" (");
        int limit = Math.min(TOP_ENTRIES, entries.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(", ");
            sb.append(entries.get(i).name()).append(' ').append(GcReport.formatBytes(entries.get(i).bytes()));
        }
        if (entries.size() > limit) sb.append(", +").append(entries.size() - limit).append(" more");
        return sb.append(')').toString();
    }
}
