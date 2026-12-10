/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.coding;

import ai.kompile.app.services.diffindex.ConversationTitleResolver;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.WebChatContext;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Discovers, indexes, and serves {@code .kompile/test-milestones/milestones/*.json} records
 * across workspace projects (plus user-level {@code ~/.kompile/test-milestones/milestones}),
 * normalizing both 8-hex run milestones and class-sweep records, aligning them with owning
 * conversations, and lazily previewing referenced execution logs.
 */
@Service
public class TestMilestonesWebService {

    private static final Logger log = LoggerFactory.getLogger(TestMilestonesWebService.class);
    static final String MILESTONES_DIR = ".kompile/test-milestones/milestones";
    static final String USER_MILESTONES_SUBDIR = "test-milestones/milestones";
    private static final int DEFAULT_LIMIT = 200;
    private static final int MAX_LIMIT = 1000;
    private static final int MAX_LOG_PREVIEW_BYTES = 64 * 1024;
    private static final Pattern HEX_RUN_ID = Pattern.compile("^[0-9a-fA-F]{8}$");
    private static final Pattern UUID_PREFIX = Pattern.compile(
            "^([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})(?::.*)?$");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final DiffIndexService diffIndexService;
    private final ConversationTitleResolver titleResolver;
    private final List<Path> explicitProjectsOverride;
    private final boolean includeUserHomeStore;
    private final Map<Path, CachedProjectMilestones> projectCache = new ConcurrentHashMap<>();

    @Autowired
    public TestMilestonesWebService(@Autowired(required = false) DiffIndexService diffIndexService) {
        this(diffIndexService,
                diffIndexService != null ? diffIndexService.titleResolver() : new ConversationTitleResolver(),
                null,
                true);
    }

    /** Test seam for deterministic project roots without touching ~/.kompile. */
    TestMilestonesWebService(
            DiffIndexService diffIndexService,
            ConversationTitleResolver titleResolver,
            List<Path> explicitProjectsOverride) {
        this(diffIndexService, titleResolver, explicitProjectsOverride, false);
    }

    private TestMilestonesWebService(
            DiffIndexService diffIndexService,
            ConversationTitleResolver titleResolver,
            List<Path> explicitProjectsOverride,
            boolean includeUserHomeStore) {
        this.diffIndexService = diffIndexService;
        this.titleResolver = titleResolver != null ? titleResolver : new ConversationTitleResolver();
        this.explicitProjectsOverride = explicitProjectsOverride;
        this.includeUserHomeStore = includeUserHomeStore;
    }

    /** Discover project roots containing {@code .kompile/test-milestones/milestones}. */
    public List<Path> discoverMilestoneProjects(String explicitProjectDirectory) {
        Set<Path> candidates = new LinkedHashSet<>();
        addIfValid(candidates, explicitProjectDirectory);
        if (explicitProjectDirectory == null || explicitProjectDirectory.isBlank()) {
            if (explicitProjectsOverride != null) {
                for (Path p : explicitProjectsOverride) {
                    if (p != null) {
                        candidates.add(p.toAbsolutePath().normalize());
                    }
                }
            } else {
                addIfValid(candidates, System.getProperty(WebChatContext.WORKING_DIRECTORY));
                addIfValid(candidates, System.getenv(WebChatContext.ENV_WORKING_DIRECTORY));
                try {
                    candidates.add(KompileHome.resolvedProjectDirectory().toPath().toAbsolutePath().normalize());
                } catch (Exception ignored) { }
                addIfValid(candidates, System.getProperty("user.dir"));
                if (diffIndexService != null) {
                    for (Map<String, Object> project : diffIndexService.listProjects()) {
                        Object dir = project.get("projectDirectory");
                        if (dir != null) {
                            addIfValid(candidates, dir.toString());
                        }
                    }
                }
            }
        }

        List<Path> out = new ArrayList<>();
        Set<Path> seenMilestoneDirs = new LinkedHashSet<>();
        for (Path root : candidates) {
            Path dir = resolveMilestonesDir(root);
            if (dir != null && Files.isDirectory(dir)) {
                Path normalizedDir = dir.toAbsolutePath().normalize();
                if (seenMilestoneDirs.add(normalizedDir)) {
                    out.add(root);
                }
            }
        }

        if (includeUserHomeStore && (explicitProjectDirectory == null || explicitProjectDirectory.isBlank())) {
            try {
                Path home = KompileHome.homeDirectory().toPath();
                if (home != null) {
                    Path userDir = home.resolve(USER_MILESTONES_SUBDIR).toAbsolutePath().normalize();
                    if (Files.isDirectory(userDir) && seenMilestoneDirs.add(userDir)) {
                        out.add(home.toAbsolutePath().normalize());
                    }
                }
            } catch (Exception ignored) { }
        }
        return out;
    }

    public MilestoneListResponse listMilestones(
            String projectDirectory,
            String sessionId,
            String module,
            String outcome,
            String source,
            String framework,
            String branch,
            String commit,
            String kind,
            String tag,
            String query,
            String sortBy,
            String sortDir,
            Integer limit) {

        List<TestMilestoneView> all = loadAllMilestones(projectDirectory);
        MilestoneFacets facets = computeFacets(all);

        String sessionNeedle = normalize(sessionId);
        String moduleNeedle = normalize(module);
        String outcomeNeedle = normalize(outcome);
        String sourceNeedle = normalize(source);
        String frameworkNeedle = normalize(framework);
        String branchNeedle = normalize(branch);
        String commitNeedle = normalize(commit);
        String kindNeedle = normalize(kind);
        String tagNeedle = normalize(tag);
        String queryNeedle = normalize(query);

        List<TestMilestoneView> filtered = new ArrayList<>();
        for (TestMilestoneView m : all) {
            if (sessionNeedle != null && !matchesConversation(m, sessionNeedle)) continue;
            if (moduleNeedle != null && !moduleNeedle.equals(normalize(m.module()))) continue;
            if (outcomeNeedle != null && !matchesOutcomeFilter(m, outcomeNeedle)) continue;
            if (sourceNeedle != null && !sourceNeedle.equals(normalize(m.source()))) continue;
            if (frameworkNeedle != null && !frameworkNeedle.equals(normalize(m.framework()))) continue;
            if (branchNeedle != null && !branchNeedle.equals(normalize(m.branch()))) continue;
            if (kindNeedle != null && !kindNeedle.equals(normalize(m.kind()))) continue;
            if (commitNeedle != null) {
                String c = normalize(m.commit());
                String cs = normalize(m.commitShort());
                if ((c == null || !c.startsWith(commitNeedle)) && (cs == null || !cs.startsWith(commitNeedle))) {
                    continue;
                }
            }
            if (tagNeedle != null && !matchesTag(m, tagNeedle)) continue;
            if (queryNeedle != null && !matchesQuery(m, queryNeedle)) continue;
            filtered.add(m);
        }

        sortMilestones(filtered, sortBy, sortDir);
        MilestoneSummary summary = computeSummary(filtered);

        int cap = limit != null && limit > 0 ? Math.min(limit, MAX_LIMIT) : DEFAULT_LIMIT;
        List<TestMilestoneView> page = filtered.size() > cap ? filtered.subList(0, cap) : filtered;
        return new MilestoneListResponse(page, filtered.size(), summary, facets);
    }

    public TestMilestoneDetailView getMilestoneDetail(String id, String projectDirectory) {
        if (id == null || id.isBlank()) {
            return null;
        }
        String needle = sanitizeFileStem(id.trim());
        if (needle == null) {
            return null;
        }
        Set<String> diffSessions = knownDiffSessions();
        for (Path root : discoverMilestoneProjects(projectDirectory)) {
            Path dir = resolveMilestonesDir(root);
            if (dir == null || !Files.isDirectory(dir)) {
                continue;
            }
            Path target = dir.resolve(needle + ".json");
            if (!Files.isRegularFile(target)) {
                continue;
            }
            try {
                Map<String, Object> raw = mapper.readValue(target.toFile(), MAP_TYPE);
                if (raw == null) {
                    continue;
                }
                TestMilestoneView view = toView(raw, target, root, diffSessions);
                LogPreview logPreview = readLogPreview(view.logReference());
                return new TestMilestoneDetailView(
                        view,
                        logPreview.content(),
                        logPreview.source(),
                        logPreview.truncated(),
                        raw
                );
            } catch (IOException e) {
                log.debug("Failed to read test milestone {}: {}", target, e.getMessage());
            }
        }
        return null;
    }

    public List<TestMilestoneView> listMilestonesForSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        String needle = sessionId.trim();
        List<TestMilestoneView> matches = new ArrayList<>();
        for (TestMilestoneView m : loadAllMilestones(null)) {
            if (m.sessionId() != null && (m.sessionId().equals(needle) || m.sessionId().startsWith(needle))) {
                matches.add(m);
            }
        }
        sortMilestones(matches, "timestamp", "desc");
        return matches;
    }

    public Map<String, SessionMilestoneCounts> summarizeBySession() {
        Map<String, int[]> counts = new LinkedHashMap<>();
        for (TestMilestoneView m : loadAllMilestones(null)) {
            if (m.sessionId() == null || m.sessionId().isBlank()) {
                continue;
            }
            int[] bucket = counts.computeIfAbsent(m.sessionId(), k -> new int[2]);
            bucket[0]++;
            if ("failed".equals(m.outcome())) {
                bucket[1]++;
            }
        }
        Map<String, SessionMilestoneCounts> out = new LinkedHashMap<>(counts.size());
        for (Map.Entry<String, int[]> e : counts.entrySet()) {
            out.put(e.getKey(), new SessionMilestoneCounts(e.getValue()[0], e.getValue()[1]));
        }
        return out;
    }

    private List<TestMilestoneView> loadAllMilestones(String explicitProjectDirectory) {
        List<Path> roots = discoverMilestoneProjects(explicitProjectDirectory);
        Set<String> diffSessions = knownDiffSessions();
        List<TestMilestoneView> all = new ArrayList<>();
        for (Path root : roots) {
            all.addAll(loadProjectMilestones(root, diffSessions));
        }
        return all;
    }

    private List<TestMilestoneView> loadProjectMilestones(Path root, Set<String> diffSessions) {
        Path dir = resolveMilestonesDir(root);
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        long dirMtime;
        int fileCount;
        List<Path> jsonFiles = new ArrayList<>();
        try {
            dirMtime = Files.getLastModifiedTime(dir).toMillis();
            try (Stream<Path> stream = Files.list(dir)) {
                stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".json"))
                        .forEach(jsonFiles::add);
            }
            fileCount = jsonFiles.size();
        } catch (IOException e) {
            log.debug("Failed to scan milestone directory {}: {}", dir, e.getMessage());
            return List.of();
        }

        CachedProjectMilestones cached = projectCache.get(root);
        if (cached != null && cached.dirMtimeMs == dirMtime && cached.fileCount == fileCount) {
            return cached.milestones;
        }

        List<TestMilestoneView> loaded = new ArrayList<>(jsonFiles.size());
        for (Path file : jsonFiles) {
            try {
                Map<String, Object> raw = mapper.readValue(file.toFile(), MAP_TYPE);
                if (raw == null || raw.isEmpty()) {
                    continue;
                }
                loaded.add(toView(raw, file, root, diffSessions));
            } catch (Exception e) {
                log.debug("Skipping malformed test milestone {}: {}", file.getFileName(), e.getMessage());
            }
        }

        List<TestMilestoneView> immutable = List.copyOf(loaded);
        projectCache.put(root, new CachedProjectMilestones(dirMtime, fileCount, immutable));
        return immutable;
    }

    private TestMilestoneView toView(
            Map<String, Object> raw,
            Path file,
            Path projectRoot,
            Set<String> diffSessions) {

        String fileName = file.getFileName().toString();
        String stem = fileName.endsWith(".json") ? fileName.substring(0, fileName.length() - 5) : fileName;
        String id = firstNonBlank(asString(raw.get("id")), stem);
        String executionId = asString(raw.get("executionId"));
        String kind = (HEX_RUN_ID.matcher(id).matches() || executionId != null) ? "run" : "class";

        int passed = Math.max(0, asInt(raw.get("passed")));
        int failed = Math.max(0, asInt(raw.get("failed")));
        int errors = Math.max(0, asInt(raw.get("errors")));
        int skipped = Math.max(0, asInt(raw.get("skipped")));
        Integer rawTotal = asNullableInt(raw.get("totalTests"));
        if (rawTotal == null) {
            rawTotal = asNullableInt(raw.get("total"));
        }
        int totalTests = rawTotal != null ? Math.max(0, rawTotal) : (passed + failed + errors + skipped);

        String outcome = resolveOutcome(raw, totalTests, passed, failed, errors);
        boolean conclusive = "passed".equals(outcome) || "failed".equals(outcome);

        String source = normalizeSource(asString(raw.get("source")), executionId);
        String module = asString(raw.get("module"));
        String framework = asString(raw.get("framework"));
        String countUnit = firstNonBlank(asString(raw.get("countUnit")), "tests");
        long durationMs = Math.max(0L, asLong(raw.get("durationMs")));
        Integer exitCode = asNullableInt(raw.get("exitCode"));

        String timestamp = firstNonBlank(asString(raw.get("timestamp")), asString(raw.get("recordedAt")));
        if (timestamp == null) {
            try {
                timestamp = Files.getLastModifiedTime(file).toInstant().toString();
            } catch (IOException ignored) {
                timestamp = Instant.EPOCH.toString();
            }
        }
        String startedAt = asString(raw.get("startedAt"));

        String branch = asString(raw.get("branch"));
        String commit = asString(raw.get("commit"));
        String commitShort = asString(raw.get("commitShort"));
        if (commitShort == null && commit != null && commit.length() >= 7) {
            commitShort = commit.substring(0, 7);
        }
        String commitMessage = asString(raw.get("commitMessage"));
        String commitAuthor = asString(raw.get("commitAuthor"));
        String command = asString(raw.get("command"));
        String notes = firstNonBlank(asString(raw.get("notes")), asString(raw.get("summary")));
        List<String> tags = parseTags(raw.get("tags"));
        List<String> failingTests = parseFailingTests(raw);

        String sessionId = firstNonBlank(
                asString(raw.get("sessionId")),
                asString(raw.get("conversationId")),
                extractSessionIdFromExecutionId(executionId));
        String conversationTitle = (sessionId != null && !sessionId.isBlank())
                ? titleResolver.resolveTitle(sessionId, Set.of(), false)
                : null;
        boolean hasDiffSession = sessionId != null && diffSessions.contains(sessionId);

        String basis = asString(raw.get("basis"));
        String revisionBasis = asString(raw.get("revisionBasis"));
        String logReference = asString(raw.get("logReference"));

        String projDir = projectRoot.toString();
        String projName = projectDisplayName(projectRoot);

        return new TestMilestoneView(
                id,
                kind,
                projDir,
                projName,
                timestamp,
                startedAt,
                outcome,
                conclusive,
                source,
                module,
                framework,
                countUnit,
                totalTests,
                passed,
                failed,
                errors,
                skipped,
                durationMs,
                exitCode,
                branch,
                commit,
                commitShort,
                commitMessage,
                commitAuthor,
                command,
                notes,
                tags,
                sessionId,
                conversationTitle,
                hasDiffSession,
                executionId,
                basis,
                revisionBasis,
                logReference,
                failingTests
        );
    }

    private static String resolveOutcome(
            Map<String, Object> raw,
            int totalTests,
            int passed,
            int failed,
            int errors) {

        String explicit = asString(raw.get("outcome"));
        if (explicit != null) {
            String lower = explicit.toLowerCase(Locale.ROOT);
            if ("passed".equals(lower) || "pass".equals(lower) || "success".equals(lower)) {
                return "passed";
            }
            if ("failed".equals(lower) || "fail".equals(lower) || "error".equals(lower)) {
                return "failed";
            }
            return lower;
        }
        if (failed > 0 || errors > 0) {
            return "failed";
        }
        Object passingObj = raw.get("passing");
        if (passingObj instanceof Boolean b) {
            return b ? "passed" : "failed";
        }
        if (totalTests > 0 && passed >= totalTests) {
            return "passed";
        }
        return "inconclusive";
    }

    private static String normalizeSource(String rawSource, String executionId) {
        if (rawSource != null) {
            return rawSource.toLowerCase(Locale.ROOT);
        }
        return executionId != null ? "harness" : "agent";
    }

    private static boolean matchesOutcomeFilter(TestMilestoneView m, String needle) {
        String actual = normalize(m.outcome());
        if ("inconclusive".equals(needle)) {
            return !m.conclusive();
        }
        return needle.equals(actual);
    }

    private static boolean matchesConversation(TestMilestoneView m, String needle) {
        if (m.sessionId() != null && m.sessionId().toLowerCase(Locale.ROOT).contains(needle)) {
            return true;
        }
        return m.conversationTitle() != null && m.conversationTitle().toLowerCase(Locale.ROOT).contains(needle);
    }

    private static boolean matchesTag(TestMilestoneView m, String needle) {
        if (m.tags() == null) {
            return false;
        }
        for (String t : m.tags()) {
            if (t != null && t.toLowerCase(Locale.ROOT).equals(needle)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesQuery(TestMilestoneView m, String q) {
        if (contains(m.id(), q)) return true;
        if (contains(m.module(), q)) return true;
        if (contains(m.notes(), q)) return true;
        if (contains(m.command(), q)) return true;
        if (contains(m.framework(), q)) return true;
        if (contains(m.outcome(), q)) return true;
        if (contains(m.branch(), q)) return true;
        if (contains(m.commit(), q)) return true;
        if (contains(m.commitMessage(), q)) return true;
        if (contains(m.sessionId(), q)) return true;
        if (contains(m.conversationTitle(), q)) return true;
        if (contains(m.executionId(), q)) return true;
        if (m.tags() != null) {
            for (String t : m.tags()) {
                if (contains(t, q)) return true;
            }
        }
        if (m.failingTests() != null) {
            for (String ft : m.failingTests()) {
                if (contains(ft, q)) return true;
            }
        }
        return false;
    }

    private static boolean contains(String s, String needle) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static void sortMilestones(List<TestMilestoneView> list, String sortBy, String sortDir) {
        String key = sortBy == null ? "timestamp" : sortBy.trim().toLowerCase(Locale.ROOT);
        boolean asc = "asc".equalsIgnoreCase(sortDir);
        Comparator<TestMilestoneView> cmp = switch (key) {
            case "duration" -> Comparator.comparingLong(TestMilestoneView::durationMs);
            case "outcome" -> Comparator.comparing(m -> safe(m.outcome()));
            case "module" -> Comparator.comparing(m -> safe(m.module()), String.CASE_INSENSITIVE_ORDER);
            case "total_tests", "totaltests" -> Comparator.comparingInt(TestMilestoneView::totalTests);
            case "failed" -> Comparator.comparingInt(m -> m.failed() + m.errors());
            case "conversation", "session" -> Comparator.comparing(
                    m -> safe(m.conversationTitle() != null ? m.conversationTitle() : m.sessionId()),
                    String.CASE_INSENSITIVE_ORDER);
            default -> Comparator.comparing(m -> safe(m.timestamp()));
        };
        cmp = cmp.thenComparing(m -> safe(m.timestamp()));
        if (!asc) {
            cmp = cmp.reversed();
        }
        list.sort(cmp);
    }

    private static MilestoneSummary computeSummary(List<TestMilestoneView> items) {
        int total = items.size();
        int passed = 0;
        int failed = 0;
        int inconclusive = 0;
        long totalTestsExecuted = 0L;
        long totalTestsPassed = 0L;
        long totalTestsFailed = 0L;
        long totalTestsSkipped = 0L;
        long totalDurationMs = 0L;
        int durationSamples = 0;
        Set<String> sessions = new LinkedHashSet<>();
        Set<String> modules = new LinkedHashSet<>();

        for (TestMilestoneView m : items) {
            if ("passed".equals(m.outcome())) {
                passed++;
            } else if ("failed".equals(m.outcome())) {
                failed++;
            } else {
                inconclusive++;
            }
            totalTestsExecuted += m.totalTests();
            totalTestsPassed += m.passed();
            totalTestsFailed += (long) m.failed() + m.errors();
            totalTestsSkipped += m.skipped();
            if (m.durationMs() > 0L) {
                totalDurationMs += m.durationMs();
                durationSamples++;
            }
            if (m.sessionId() != null && !m.sessionId().isBlank()) {
                sessions.add(m.sessionId());
            }
            if (m.module() != null && !m.module().isBlank()) {
                modules.add(m.module());
            }
        }
        int conclusiveCount = passed + failed;
        double passRatePct = conclusiveCount > 0 ? Math.round((passed * 1000.0) / conclusiveCount) / 10.0 : 0.0;
        long avgDurationMs = durationSamples > 0 ? totalDurationMs / durationSamples : 0L;
        return new MilestoneSummary(
                total,
                passed,
                failed,
                inconclusive,
                passRatePct,
                totalTestsExecuted,
                totalTestsPassed,
                totalTestsFailed,
                totalTestsSkipped,
                avgDurationMs,
                sessions.size(),
                modules.size()
        );
    }

    private static MilestoneFacets computeFacets(List<TestMilestoneView> all) {
        Map<String, Integer> projectCounts = new LinkedHashMap<>();
        Map<String, String> projectNames = new LinkedHashMap<>();
        Map<String, Integer> outcomeCounts = new LinkedHashMap<>();
        Map<String, Integer> moduleCounts = new LinkedHashMap<>();
        Map<String, Integer> sourceCounts = new LinkedHashMap<>();
        Map<String, Integer> frameworkCounts = new LinkedHashMap<>();
        Map<String, Integer> branchCounts = new LinkedHashMap<>();
        Map<String, Integer> kindCounts = new LinkedHashMap<>();

        for (TestMilestoneView m : all) {
            projectCounts.merge(m.projectDirectory(), 1, Integer::sum);
            projectNames.putIfAbsent(m.projectDirectory(), m.projectName());
            if (m.outcome() != null && !m.outcome().isBlank()) {
                outcomeCounts.merge(m.outcome(), 1, Integer::sum);
            }
            if (m.module() != null && !m.module().isBlank()) {
                moduleCounts.merge(m.module(), 1, Integer::sum);
            }
            if (m.source() != null && !m.source().isBlank()) {
                sourceCounts.merge(m.source(), 1, Integer::sum);
            }
            if (m.framework() != null && !m.framework().isBlank()) {
                frameworkCounts.merge(m.framework(), 1, Integer::sum);
            }
            if (m.branch() != null && !m.branch().isBlank()) {
                branchCounts.merge(m.branch(), 1, Integer::sum);
            }
            if (m.kind() != null && !m.kind().isBlank()) {
                kindCounts.merge(m.kind(), 1, Integer::sum);
            }
        }

        List<ProjectFacet> projects = projectCounts.entrySet().stream()
                .map(e -> new ProjectFacet(e.getKey(), projectNames.getOrDefault(e.getKey(), e.getKey()), e.getValue()))
                .sorted(Comparator.comparingInt(ProjectFacet::count).reversed())
                .toList();

        return new MilestoneFacets(
                projects,
                toFacets(outcomeCounts),
                toFacets(moduleCounts),
                toFacets(sourceCounts),
                toFacets(frameworkCounts),
                toFacets(branchCounts),
                toFacets(kindCounts)
        );
    }

    private static List<FacetCount> toFacets(Map<String, Integer> counts) {
        return counts.entrySet().stream()
                .map(e -> new FacetCount(e.getKey(), e.getValue()))
                .sorted(Comparator.comparingInt(FacetCount::count).reversed().thenComparing(FacetCount::value))
                .toList();
    }

    private LogPreview readLogPreview(String logReference) {
        if (logReference == null || logReference.isBlank()) {
            return new LogPreview(null, "none", false);
        }
        try {
            Path p = Path.of(logReference).toAbsolutePath().normalize();
            if (!Files.isRegularFile(p) || !Files.isReadable(p)) {
                return new LogPreview(null, "missing", false);
            }
            long size = Files.size(p);
            if (size <= 0) {
                return new LogPreview("", "log-file", false);
            }
            boolean truncated = size > MAX_LOG_PREVIEW_BYTES;
            int toRead = (int) Math.min(size, MAX_LOG_PREVIEW_BYTES);
            byte[] buf = new byte[toRead];
            try (RandomAccessFile raf = new RandomAccessFile(p.toFile(), "r")) {
                if (truncated) {
                    raf.seek(size - toRead);
                }
                raf.readFully(buf);
            }
            String text = new String(buf, StandardCharsets.UTF_8);
            if (truncated) {
                int nl = text.indexOf('\n');
                if (nl >= 0 && nl < 256) {
                    text = text.substring(nl + 1);
                }
            }
            return new LogPreview(text, "log-file", truncated);
        } catch (Exception e) {
            log.debug("Failed to read milestone log {}: {}", logReference, e.getMessage());
            return new LogPreview(null, "unreadable", false);
        }
    }

    private Set<String> knownDiffSessions() {
        if (diffIndexService == null) {
            return Set.of();
        }
        try {
            Set<String> out = new LinkedHashSet<>();
            for (Map<String, Object> s : diffIndexService.listSessions()) {
                String sid = asString(s.get("sessionId"));
                if (sid != null && !sid.isBlank()) {
                    out.add(sid);
                }
            }
            return out;
        } catch (Exception e) {
            return Set.of();
        }
    }

    private static Path resolveMilestonesDir(Path root) {
        if (root == null) {
            return null;
        }
        Path projectDir = root.resolve(MILESTONES_DIR);
        if (Files.isDirectory(projectDir)) {
            return projectDir;
        }
        Path directSubdir = root.resolve(USER_MILESTONES_SUBDIR);
        if (Files.isDirectory(directSubdir)) {
            return directSubdir;
        }
        return null;
    }

    private static String projectDisplayName(Path root) {
        if (root == null) {
            return "(unknown)";
        }
        Path fileName = root.getFileName();
        if (fileName != null && ".kompile".equals(fileName.toString())) {
            return "User (~/.kompile)";
        }
        return fileName != null ? fileName.toString() : root.toString();
    }

    private static void addIfValid(Set<Path> target, String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return;
        }
        try {
            Path p = Path.of(candidate.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) {
                target.add(p);
            }
        } catch (Exception ignored) { }
    }

    private static String sanitizeFileStem(String raw) {
        if (raw == null || raw.isBlank() || raw.contains("/") || raw.contains("\\") || raw.contains("..")) {
            return null;
        }
        return raw.endsWith(".json") ? raw.substring(0, raw.length() - 5) : raw;
    }

    private static String extractSessionIdFromExecutionId(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return null;
        }
        var m = UUID_PREFIX.matcher(executionId.trim());
        return m.matches() ? m.group(1) : null;
    }

    private static List<String> parseTags(Object raw) {
        if (raw == null) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        if (raw instanceof String s) {
            for (String part : s.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            }
        } else if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    String trimmed = item.toString().trim();
                    if (!trimmed.isEmpty()) {
                        out.add(trimmed);
                    }
                }
            }
        }
        return List.copyOf(out);
    }

    private static List<String> parseFailingTests(Map<String, Object> raw) {
        Object candidate = raw.get("failingTests");
        if (candidate == null) {
            candidate = raw.get("failures");
        }
        if (!(candidate instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item == null) continue;
            if (item instanceof String s && !s.isBlank()) {
                out.add(s.trim());
            } else if (item instanceof Map<?, ?> m) {
                String name = firstNonBlank(
                        asString(m.get("test")),
                        asString(m.get("name")),
                        asString(m.get("testName")),
                        asString(m.get("className")));
                String msg = asString(m.get("message"));
                if (name != null && msg != null) {
                    out.add(name + " — " + msg);
                } else if (name != null) {
                    out.add(name);
                } else if (msg != null) {
                    out.add(msg);
                }
            } else {
                String str = item.toString().trim();
                if (!str.isEmpty()) {
                    out.add(str);
                }
            }
        }
        return List.copyOf(out);
    }

    private static String normalize(String s) {
        return s == null || s.isBlank() ? null : s.trim().toLowerCase(Locale.ROOT);
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static String asString(Object o) {
        if (o == null) return null;
        String s = Objects.toString(o, "").trim();
        return s.isEmpty() ? null : s;
    }

    private static int asInt(Object o) {
        Integer v = asNullableInt(o);
        return v != null ? v : 0;
    }

    private static Integer asNullableInt(Object o) {
        if (o instanceof Number n) return n.intValue();
        if (o instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) { }
        }
        return null;
    }

    private static long asLong(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) { }
        }
        return 0L;
    }

    private record CachedProjectMilestones(long dirMtimeMs, int fileCount, List<TestMilestoneView> milestones) {}
    private record LogPreview(String content, String source, boolean truncated) {}

    public record TestMilestoneView(
            String id,
            String kind,
            String projectDirectory,
            String projectName,
            String timestamp,
            String startedAt,
            String outcome,
            boolean conclusive,
            String source,
            String module,
            String framework,
            String countUnit,
            int totalTests,
            int passed,
            int failed,
            int errors,
            int skipped,
            long durationMs,
            Integer exitCode,
            String branch,
            String commit,
            String commitShort,
            String commitMessage,
            String commitAuthor,
            String command,
            String notes,
            List<String> tags,
            String sessionId,
            String conversationTitle,
            boolean hasDiffSession,
            String executionId,
            String basis,
            String revisionBasis,
            String logReference,
            List<String> failingTests
    ) {}

    public record TestMilestoneDetailView(
            TestMilestoneView milestone,
            String logPreview,
            String logSource,
            boolean logTruncated,
            Map<String, Object> rawFields
    ) {}

    public record MilestoneSummary(
            int total,
            int passed,
            int failed,
            int inconclusive,
            double passRatePct,
            long totalTestsExecuted,
            long totalTestsPassed,
            long totalTestsFailed,
            long totalTestsSkipped,
            long avgDurationMs,
            int uniqueConversations,
            int uniqueModules
    ) {}

    public record ProjectFacet(String projectDirectory, String projectName, int count) {}

    public record FacetCount(String value, int count) {}

    public record MilestoneFacets(
            List<ProjectFacet> projects,
            List<FacetCount> outcomes,
            List<FacetCount> modules,
            List<FacetCount> sources,
            List<FacetCount> frameworks,
            List<FacetCount> branches,
            List<FacetCount> kinds
    ) {}

    public record MilestoneListResponse(
            List<TestMilestoneView> milestones,
            int totalMatching,
            MilestoneSummary summary,
            MilestoneFacets facets
    ) {}

    public record SessionMilestoneCounts(int total, int failed) {}
}
