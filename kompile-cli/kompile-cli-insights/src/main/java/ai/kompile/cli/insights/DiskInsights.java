/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.insights;

import ai.kompile.cli.common.gc.KnownProjects;
import ai.kompile.cli.common.gc.ManagedCacheCatalog;
import ai.kompile.cli.common.gc.SessionTmpPaths;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Disk space under the kompile home: the filesystem's free space, the largest top-level
 * directories (the cache first), and the cache's own breakdown one level down, plus every known
 * project's own {@code <project>/.kompile} store (the current project and the chat workspace's
 * registered projects). The report is the current state of the tree, not a time window, and every
 * scan is bounded so a huge store cannot make the answer unbounded.
 */
public final class DiskInsights implements InsightSource {

    /** Most files one directory scan will visit before it reports the cut. */
    static final int MAX_FILES_PER_DIR = 200_000;
    /** How many directories each section lists. */
    static final int MAX_ROWS = 8;

    private final Path kompileHome;
    private final Path userHome;
    private final Path workingDirectory;
    private final InsightsConfig config;

    public DiskInsights(InsightsConfig config) {
        this(Path.of(System.getProperty("user.home"), ".kompile"), null, null, config);
    }

    /** @param kompileHome the directory the report measures; injectable for tests and alternate homes */
    public DiskInsights(Path kompileHome, InsightsConfig config) {
        this(kompileHome, null, config);
    }

    /** @param userHome optional OS user home for sibling external caches (null resolves only for real ~/.kompile) */
    public DiskInsights(Path kompileHome, Path userHome, InsightsConfig config) {
        this(kompileHome, userHome, null, config);
    }

    /**
     * @param workingDirectory the current project, listed first among the project stores; null lists
     *                         only the projects registered in the chat workspace
     */
    public DiskInsights(Path kompileHome, Path userHome, Path workingDirectory, InsightsConfig config) {
        this.kompileHome = kompileHome == null ? Path.of("") : kompileHome.toAbsolutePath().normalize();
        this.userHome = ManagedCacheCatalog.resolveUserHome(this.kompileHome, userHome);
        this.workingDirectory = workingDirectory;
        this.config = config == null ? InsightsConfig.defaults() : config;
    }

    @Override
    public String topic() {
        return "disk";
    }

    @Override
    public String description() {
        return "disk space: free space of the kompile home's filesystem, the size of its directories (cache first), "
                + "and every known project's .kompile store";
    }

    @Override
    public List<String> keywords() {
        return List.of("disk", "space", "cache", "storage", "size", "projects");
    }

    @Override
    public InsightReport report(InsightsQuery query) throws IOException {
        List<String> coverage = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        String headline = headline(query, text, coverage);
        StringBuilder body = new StringBuilder(headline).append('\n').append(text);
        body.append("Coverage: ").append(String.join(" ", coverage)).append('\n');
        return InsightReport.builder()
                .topic(topic())
                .headline(headline)
                .text(body.toString())
                .build();
    }

    private String headline(InsightsQuery query, StringBuilder text, List<String> coverage) throws IOException {
        String subject = query.matchSubject(sectionNames());
        StringBuilder head = new StringBuilder("Disk: ");

        // A home directory that happens to be called "projects" keeps its own subject report.
        if (PROJECTS_SUBJECT.equals(subject) && !Files.isDirectory(kompileHome.resolve(subject), NOFOLLOW_LINKS)) {
            ProjectStores projects = projectStores(coverage);
            head.append(Format.count(projects.rows().size(), "project store")).append(' ')
                    .append(Format.bytes(projects.total()));
            appendProjectStores(text, projects);
            return head.toString();
        }
        if (subject != null) {
            Path dir = kompileHome.resolve(subject);
            long bytes = size(dir, coverage);
            head.append(subject).append(' ').append(Format.bytes(bytes)).append(" (")
                    .append(kompileHome.resolve(subject)).append(')');
            text.append(headlineLine(subject, bytes)).append('\n');
            if (subject.equals("cache")) {
                appendCache(text, coverage);
            } else if (subject.equals("harnesses")) {
                appendHarnesses(text, coverage);
            }
            return head.toString();
        }

        FileStore store = fileStore(coverage);
        if (store != null) {
            long usable = store.getUsableSpace();
            long total = store.getTotalSpace();
            head.append(Format.bytes(usable)).append(" free of ").append(Format.bytes(total))
                    .append(" on ").append(store.name());
            text.append("free      ").append(Format.bytes(usable)).append(" of ").append(Format.bytes(total))
                    .append(" (").append(Format.percent(usable, total)).append(" free)\n");
        }

        ProjectStores projects = projectStores(coverage);
        List<Section> sections = sections(coverage);
        if (sections.isEmpty()) {
            coverage.add(0, "no directories under " + kompileHome + " could be read");
            if (store == null && projects.rows().isEmpty()) head.append("nothing measurable");
            appendProjectStores(text, projects);
            return head.toString();
        }
        long total = sections.stream().mapToLong(Section::bytes).sum();
        head.append(head.length() == "Disk: ".length() ? "" : " · ")
                .append(Format.bytes(total)).append(" under ").append(kompileHome);
        if (!projects.rows().isEmpty()) {
            head.append(" · ").append(Format.bytes(projects.total())).append(" in ")
                    .append(Format.count(projects.rows().size(), "project store"));
        }
        text.append('\n').append(kompileHome).append(" by directory:\n");
        for (Section section : sections) {
            text.append(section.row());
        }
        appendCache(text, coverage);
        appendHarnesses(text, coverage);
        appendKompileTmp(text, coverage);
        appendExternalCaches(text, coverage);
        appendProjectStores(text, projects);
        return head.toString();
    }

    /** Subject that narrows the report to the project stores ("disk projects"). */
    static final String PROJECTS_SUBJECT = "projects";

    /** One project's {@code .kompile} store and its largest entries. */
    private record ProjectStore(Path store, long bytes, List<Section> entries) {
    }

    private record ProjectStores(List<ProjectStore> rows, long total) {
    }

    /** Every known project's {@code .kompile}, largest first; the current project is included when it has one. */
    private ProjectStores projectStores(List<String> coverage) throws IOException {
        List<ProjectStore> rows = new ArrayList<>();
        long total = 0L;
        for (Path root : KnownProjects.roots(kompileHome, workingDirectory)) {
            Path store = root.resolve(".kompile");
            List<Section> entries = new ArrayList<>();
            long bytes = 0L;
            try (var stream = Files.newDirectoryStream(store)) {
                for (Path entry : stream) {
                    long entryBytes = Files.isDirectory(entry, NOFOLLOW_LINKS) ? size(entry, coverage)
                            : Files.isRegularFile(entry, NOFOLLOW_LINKS) ? Files.size(entry) : 0L;
                    bytes += entryBytes;
                    entries.add(new Section(entry.getFileName().toString(), entryBytes));
                }
            } catch (IOException unreadable) {
                coverage.add(store + " could not be read");
                continue;
            }
            entries.sort(Comparator.comparingLong(Section::bytes).reversed().thenComparing(Section::name));
            rows.add(new ProjectStore(store, bytes, entries));
            total += bytes;
        }
        rows.sort(Comparator.comparingLong(ProjectStore::bytes).reversed()
                .thenComparing(row -> row.store().toString()));
        return new ProjectStores(rows, total);
    }

    /** Project stores, largest first, each with its three largest entries; at most {@value MAX_ROWS} projects. */
    private void appendProjectStores(StringBuilder text, ProjectStores projects) {
        if (projects.rows().isEmpty()) {
            return;
        }
        text.append("\nProject .kompile stores (").append(Format.count(projects.rows().size(), "known project"))
                .append(", ").append(Format.bytes(projects.total())).append("):\n");
        int limit = Math.min(projects.rows().size(), MAX_ROWS);
        for (int i = 0; i < limit; i++) {
            ProjectStore row = projects.rows().get(i);
            text.append(String.format("%s  %s%n", Format.bytes(row.bytes()), row.store()));
            int entries = Math.min(row.entries().size(), 3);
            for (int e = 0; e < entries; e++) {
                Section entry = row.entries().get(e);
                if (entry.bytes() <= 0) continue;
                text.append(String.format("  %-18s %s%n", entry.name(), Format.bytes(entry.bytes())));
            }
        }
        if (projects.rows().size() > limit) {
            text.append("  +").append(Format.count(projects.rows().size() - limit, "smaller project store")).append('\n');
        }
        text.append("  gc cleans only the current project's .kompile; add --all-projects to clean every known project\n");
    }

    /** Kompile-managed 3rd-party CLI harnesses under ~/.kompile/harnesses, largest first. */
    private void appendHarnesses(StringBuilder text, List<String> coverage) throws IOException {
        Path harnesses = kompileHome.resolve("harnesses");
        if (!Files.isDirectory(harnesses, NOFOLLOW_LINKS)) {
            return;
        }
        List<Section> sections = children(harnesses, coverage);
        if (sections.isEmpty()) {
            return;
        }
        text.append('\n').append(harnesses).append(" (Kompile-managed 3rd-party harnesses):\n");
        for (Section section : sections) {
            text.append(section.row());
        }
    }

    /** The cache's own subdirectories, one level down (plus largest nested child), largest first. */
    private void appendCache(StringBuilder text, List<String> coverage) throws IOException {
        Path cache = kompileHome.resolve("cache");
        if (!Files.isDirectory(cache, NOFOLLOW_LINKS)) {
            return;
        }
        List<Section> sections = children(cache, coverage);
        if (sections.isEmpty()) {
            return;
        }
        text.append('\n').append(cache).append(" by subdirectory:\n");
        for (Section section : sections) {
            text.append(section.row());
            List<Section> nested = children(cache.resolve(section.name()), coverage);
            int nestedLimit = Math.min(nested.size(), 3);
            for (int i = 0; i < nestedLimit; i++) {
                Section sub = nested.get(i);
                if (sub.bytes() <= 0) continue;
                text.append(String.format("  %-14s %s%n", sub.name(), Format.bytes(sub.bytes())));
            }
        }
    }

    /** Unified summary of Kompile tmp & per-session scratch (conversations/<id>/tmp). */
    private void appendKompileTmp(StringBuilder text, List<String> coverage) throws IOException {
        long sharedTmp = size(kompileHome.resolve(SessionTmpPaths.DIR_NAME), coverage);
        long truncated = size(kompileHome.resolve("truncated-outputs"), coverage);
        List<Section> sessionScratch = new ArrayList<>();
        long scratchTotal = 0L;
        Path conv = kompileHome.resolve("conversations");
        if (Files.isDirectory(conv, NOFOLLOW_LINKS)) {
            try (var stream = Files.newDirectoryStream(conv, Files::isDirectory)) {
                for (Path dir : stream) {
                    if (Files.isSymbolicLink(dir)) continue;
                    String id = dir.getFileName().toString();
                    if (id.startsWith(".") || id.equals("tool-calls")) continue;
                    Path tmp = dir.resolve(SessionTmpPaths.DIR_NAME);
                    if (!Files.isDirectory(tmp, NOFOLLOW_LINKS)) continue;
                    long bytes = size(tmp, coverage);
                    if (bytes > 0L) {
                        scratchTotal += bytes;
                        sessionScratch.add(new Section(id, bytes));
                    }
                }
            } catch (IOException ignored) {
                // Best effort
            }
        }
        if (sharedTmp <= 0L && truncated <= 0L && scratchTotal <= 0L) {
            return;
        }
        sessionScratch.sort(Comparator.comparingLong(Section::bytes).reversed().thenComparing(Section::name));
        text.append("\nKompile tmp & scratch:\n");
        if (sharedTmp > 0L) {
            text.append(String.format("%-20s %s%n", "tmp", Format.bytes(sharedTmp)));
        }
        if (scratchTotal > 0L) {
            text.append(String.format("%-20s %s (%d session%s)%n",
                    "conversations/*/tmp", Format.bytes(scratchTotal),
                    sessionScratch.size(), sessionScratch.size() == 1 ? "" : "s"));
            int limit = Math.min(sessionScratch.size(), 3);
            for (int i = 0; i < limit; i++) {
                Section s = sessionScratch.get(i);
                text.append(String.format("  %-18s %s%n", s.name(), Format.bytes(s.bytes())));
            }
        }
        if (truncated > 0L) {
            text.append(String.format("%-20s %s%n", "truncated-outputs", Format.bytes(truncated)));
        }
    }

    /** External managed runtime caches outside ~/.kompile (~/.nd4j, ~/.javacpp/cache, ~/.cache/*). */
    private void appendExternalCaches(StringBuilder text, List<String> coverage) throws IOException {
        if (userHome == null) {
            return;
        }
        List<ManagedCacheCatalog.CacheSpec> specs = ManagedCacheCatalog.discoverExternalCaches(userHome, null);
        if (specs.isEmpty()) {
            return;
        }
        List<Section> sections = new ArrayList<>();
        for (ManagedCacheCatalog.CacheSpec spec : specs) {
            long bytes = size(spec.path(), coverage);
            if (bytes > 0L) {
                sections.add(new Section(spec.name(), bytes));
            }
        }
        if (sections.isEmpty()) {
            return;
        }
        sections.sort(Comparator.comparingLong(Section::bytes).reversed().thenComparing(Section::name));
        text.append("\nExternal runtime caches (outside ").append(kompileHome).append("):\n");
        for (Section section : sections) {
            text.append(String.format("%-20s %s%n", section.name(), Format.bytes(section.bytes())));
        }
    }

    private List<String> sectionNames() {
        List<String> names = new ArrayList<>();
        names.add(PROJECTS_SUBJECT);
        try (var stream = Files.newDirectoryStream(kompileHome, Files::isDirectory)) {
            for (Path dir : stream) {
                names.add(dir.getFileName().toString());
            }
        } catch (IOException e) {
            // The subject match then finds nothing and the report stays whole-tree.
        }
        return names;
    }

    /** Home top-level directories with a measured size, largest first, at most {@value MAX_ROWS} rows. */
    private List<Section> sections(List<String> coverage) throws IOException {
        List<Section> all = children(kompileHome, coverage);
        List<Section> top = all.subList(0, Math.min(all.size(), MAX_ROWS));
        long omitted = all.size() - top.size();
        if (omitted > 0) {
            coverage.add(Format.count(omitted, "smaller directory") + " omitted");
        }
        return top;
    }

    /** The directory's direct children with their recursive sizes, largest first. */
    private List<Section> children(Path parent, List<String> coverage) throws IOException {
        List<Section> sections = new ArrayList<>();
        if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) {
            coverage.add(parent + " is missing");
            return sections;
        }
        try (var stream = Files.newDirectoryStream(parent, Files::isDirectory)) {
            for (Path dir : stream) {
                sections.add(new Section(parent.relativize(dir).toString(), size(dir, coverage)));
            }
        }
        sections.sort(Comparator.comparingLong(Section::bytes).reversed()
                .thenComparing(Section::name));
        return sections;
    }

    /**
     * Bytes held by regular files under {@code dir}. Symlinks are never followed. The walk stops
     * after {@value #MAX_FILES_PER_DIR} files and says so: a cut size is a lower bound.
     */
    private long size(Path dir, List<String> coverage) throws IOException {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) {
            return 0;
        }
        long[] bytes = {0};
        int[] files = {0};
        boolean[] cut = {false};
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile()) {
                    bytes[0] += attributes.size();
                    if (++files[0] > MAX_FILES_PER_DIR) {
                        cut[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path file, IOException failure) {
                return FileVisitResult.CONTINUE;
            }
        });
        if (cut[0]) {
            coverage.add(dir + " scan stopped at " + Format.count(MAX_FILES_PER_DIR)
                    + " files; its size is a lower bound");
        }
        return bytes[0];
    }

    private FileStore fileStore(List<String> coverage) {
        try {
            return Files.getFileStore(kompileHome);
        } catch (IOException | RuntimeException e) {
            coverage.add("free space unavailable: " + Format.clamp(String.valueOf(e.getMessage()), 80));
            return null;
        }
    }

    private static String headlineLine(String name, long bytes) {
        return name + " " + Format.bytes(bytes);
    }

    @Override
    public Panel.Line panelLine(InsightsQuery query) {
        try {
            Snapshot snapshot = panelSnapshot();
            FileStore store = fileStore(new ArrayList<>());
            String free = store == null ? "" : " · " + Format.bytes(store.getUsableSpace()) + " free";
            String projects = snapshot.projectCount == 0 ? ""
                    : " · projects " + Format.bytes(snapshot.projects) + " (" + snapshot.projectCount + ")";
            return Panel.Line.of("Disk: " + Format.bytes(snapshot.total) + " under " + kompileHome
                    + " · cache " + Format.bytes(snapshot.cache) + projects + free);
        } catch (IOException | RuntimeException e) {
            return Panel.Line.of("Disk: unavailable (" + Format.clamp(String.valueOf(e.getMessage()), 80) + ")");
        }
    }

    /**
     * The panel refreshes after every tool call, so its row reuses a scan for {@value #PANEL_TTL_SECONDS}
     * seconds instead of walking the home each time.
     */
    private static final long PANEL_TTL_SECONDS = 60;
    private volatile Snapshot panelSnapshot;
    private volatile long panelSnapshotAtNanos;

    private synchronized Snapshot panelSnapshot() throws IOException {
        long now = System.nanoTime();
        Snapshot snapshot = panelSnapshot;
        if (snapshot != null && now - panelSnapshotAtNanos < PANEL_TTL_SECONDS * 1_000_000_000L) {
            return snapshot;
        }
        long projects = 0L;
        int projectCount = 0;
        for (Path root : KnownProjects.roots(kompileHome, workingDirectory)) {
            projects += size(root.resolve(".kompile"), new ArrayList<>());
            projectCount++;
        }
        snapshot = new Snapshot(size(kompileHome.resolve("cache"), new ArrayList<>()),
                size(kompileHome, new ArrayList<>()), projects, projectCount);
        panelSnapshot = snapshot;
        panelSnapshotAtNanos = now;
        return snapshot;
    }

    private record Snapshot(long cache, long total, long projects, int projectCount) {
    }

    private record Section(String name, long bytes) {
        String row() {
            return String.format("%-14s %s%n", name, Format.bytes(bytes));
        }
    }
}
