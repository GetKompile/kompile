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
import ai.kompile.cli.common.metrics.ToolInvocationDetails;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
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
import java.util.stream.Stream;

/**
 * Discovers, indexes, and serves {@code .kompile/build-provenance/bp-*.json} records across
 * workspace projects, aligning every build with its owning conversation (title, UUID, and diff
 * session link) and lazily resolving captured output from provenance previews or tool-call
 * invocation details.
 */
@Service
public class BuildProvenanceWebService {

    private static final Logger log = LoggerFactory.getLogger(BuildProvenanceWebService.class);
    static final String PROVENANCE_DIR = ".kompile/build-provenance";
    private static final int DEFAULT_LIMIT = 200;
    private static final int MAX_LIMIT = 1000;
    private static final long MATCH_WINDOW_MS = 120_000L;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final DiffIndexService diffIndexService;
    private final ConversationTitleResolver titleResolver;
    private final Path toolCallsRootOverride;
    private final List<Path> explicitProjectsOverride;
    private final Map<Path, CachedProjectBuilds> projectCache = new ConcurrentHashMap<>();

    @Autowired
    public BuildProvenanceWebService(@Autowired(required = false) DiffIndexService diffIndexService) {
        this(diffIndexService,
                diffIndexService != null ? diffIndexService.titleResolver() : new ConversationTitleResolver(),
                null,
                null);
    }

    /** Test seam for deterministic project roots and tool-calls root. */
    BuildProvenanceWebService(
            DiffIndexService diffIndexService,
            ConversationTitleResolver titleResolver,
            Path toolCallsRootOverride,
            List<Path> explicitProjectsOverride) {
        this.diffIndexService = diffIndexService;
        this.titleResolver = titleResolver != null ? titleResolver : new ConversationTitleResolver();
        this.toolCallsRootOverride = toolCallsRootOverride;
        this.explicitProjectsOverride = explicitProjectsOverride;
    }

    /** Discover project roots that contain a {@code .kompile/build-provenance} directory. */
    public List<Path> discoverBuildProjects(String explicitProjectDirectory) {
        Set<Path> candidates = new LinkedHashSet<>();
        addIfValid(candidates, explicitProjectDirectory);
        if (explicitProjectDirectory == null || explicitProjectDirectory.isBlank()) {
            if (explicitProjectsOverride != null) {
                for (Path p : explicitProjectsOverride) {
                    if (p != null) candidates.add(p.toAbsolutePath().normalize());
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
                        if (dir != null) addIfValid(candidates, dir.toString());
                    }
                }
            }
        }
        List<Path> out = new ArrayList<>();
        for (Path root : candidates) {
            if (Files.isDirectory(root.resolve(PROVENANCE_DIR))) {
                out.add(root);
            }
        }
        return out;
    }

    public BuildListResponse listBuilds(
            String projectDirectory,
            String sessionId,
            String buildTool,
            String status,
            String branch,
            String commit,
            String query,
            String sortBy,
            String sortDir,
            Integer limit) {

        List<BuildRecordView> all = loadAllBuilds(projectDirectory);
        BuildFacets facets = computeFacets(all);

        String sessionNeedle = normalize(sessionId);
        String toolNeedle = normalize(buildTool);
        String statusNeedle = normalize(status);
        String branchNeedle = normalize(branch);
        String commitNeedle = normalize(commit);
        String queryNeedle = normalize(query);

        List<BuildRecordView> filtered = new ArrayList<>();
        for (BuildRecordView b : all) {
            if (sessionNeedle != null && !matchesConversation(b, sessionNeedle)) continue;
            if (toolNeedle != null && !toolNeedle.equals(normalize(b.buildTool()))) continue;
            if (statusNeedle != null && !statusNeedle.equals(normalize(b.status()))) continue;
            if (branchNeedle != null && !branchNeedle.equals(normalize(b.branch()))) continue;
            if (commitNeedle != null) {
                String c = normalize(b.commit());
                String cs = normalize(b.commitShort());
                if ((c == null || !c.startsWith(commitNeedle)) && (cs == null || !cs.startsWith(commitNeedle))) {
                    continue;
                }
            }
            if (queryNeedle != null && !matchesQuery(b, queryNeedle)) continue;
            filtered.add(b);
        }

        sortBuilds(filtered, sortBy, sortDir);
        BuildSummary summary = computeSummary(filtered);

        int cap = limit != null && limit > 0 ? Math.min(limit, MAX_LIMIT) : DEFAULT_LIMIT;
        List<BuildRecordView> page = filtered.size() > cap ? filtered.subList(0, cap) : filtered;
        return new BuildListResponse(page, filtered.size(), summary, facets);
    }

    public BuildDetailView getBuildDetail(String id, String projectDirectory) {
        if (id == null || id.isBlank()) {
            return null;
        }
        String needle = id.trim();
        for (Path root : discoverBuildProjects(projectDirectory)) {
            Path target = root.resolve(PROVENANCE_DIR).resolve(needle + ".json");
            if (!Files.isRegularFile(target)) {
                continue;
            }
            try {
                Map<String, Object> raw = mapper.readValue(target.toFile(), MAP_TYPE);
                if (raw == null) continue;
                Set<String> diffSessions = knownDiffSessions();
                BuildRecordView record = toView(raw, root, diffSessions);
                String output = asString(raw.get("outputPreview"));
                String outputSource = (output != null && !output.isBlank()) ? "provenance" : "none";
                String invocationId = null;

                if ((output == null || output.isBlank()) && record.sessionId() != null) {
                    ResolvedToolOutput resolved = resolveOutputFromToolCalls(record);
                    if (resolved != null && resolved.output() != null && !resolved.output().isBlank()) {
                        output = resolved.output();
                        outputSource = "tool-invocation-details";
                        invocationId = resolved.invocationId();
                    }
                }
                List<String> outputs = asStringList(raw.get("outputs"));
                return new BuildDetailView(record, output, outputSource, invocationId, outputs);
            } catch (IOException e) {
                log.debug("Failed to read build provenance {}: {}", target, e.getMessage());
            }
        }
        return null;
    }

    public List<BuildRecordView> listBuildsForSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        String target = sessionId.trim();
        List<BuildRecordView> matches = new ArrayList<>();
        for (BuildRecordView b : loadAllBuilds(null)) {
            if (target.equals(b.sessionId())) {
                matches.add(b);
            }
        }
        sortBuilds(matches, "timestamp", "desc");
        return matches;
    }

    /** Fast per-session build count summary for ConversationDiffsService (skips title lookups). */
    public Map<String, SessionBuildCounts> summarizeBySession() {
        Map<String, int[]> counts = new LinkedHashMap<>();
        Map<String, String> latestTs = new LinkedHashMap<>();
        Map<String, String> latestStatus = new LinkedHashMap<>();
        for (Path root : discoverBuildProjects(null)) {
            for (Map<String, Object> raw : loadProjectRecords(root)) {
                String sid = asString(raw.get("sessionId"));
                if (sid == null || sid.isBlank()) continue;
                String status = asString(raw.get("status"));
                if (status == null || status.isBlank()) {
                    Integer exitCode = asNullableInt(raw.get("exitCode"));
                    status = (exitCode == null || exitCode == 0) ? "success" : "failed";
                }
                String ts = asString(raw.get("timestamp"));
                int[] c = counts.computeIfAbsent(sid, k -> new int[2]);
                c[0]++;
                if (isFailureStatus(status)) {
                    c[1]++;
                }
                String prev = latestTs.get(sid);
                if (ts != null && (prev == null || ts.compareTo(prev) > 0)) {
                    latestTs.put(sid, ts);
                    latestStatus.put(sid, status);
                }
            }
        }
        Map<String, SessionBuildCounts> out = new LinkedHashMap<>();
        for (Map.Entry<String, int[]> e : counts.entrySet()) {
            String sid = e.getKey();
            out.put(sid, new SessionBuildCounts(
                    e.getValue()[0],
                    e.getValue()[1],
                    latestTs.get(sid),
                    latestStatus.get(sid)));
        }
        return out;
    }

    private List<BuildRecordView> loadAllBuilds(String explicitProjectDirectory) {
        List<Path> roots = discoverBuildProjects(explicitProjectDirectory);
        Set<String> diffSessions = knownDiffSessions();
        Map<String, ai.kompile.cli.common.chat.sources.ChatSessionSummary> summaries =
                titleResolver.summaries(explicitProjectsOverride != null);
        List<BuildRecordView> out = new ArrayList<>();
        for (Path root : roots) {
            List<Map<String, Object>> rawRecords = loadProjectRecords(root);
            for (Map<String, Object> raw : rawRecords) {
                out.add(toView(raw, root, diffSessions, summaries));
            }
        }
        return out;
    }

    private List<Map<String, Object>> loadProjectRecords(Path projectRoot) {
        Path dir = projectRoot.resolve(PROVENANCE_DIR);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        long dirMtime = safeMtime(dir);
        List<Path> files;
        try (Stream<Path> listing = Files.list(dir)) {
            files = listing
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith("bp-") && n.endsWith(".json");
                    })
                    .sorted((a, b) -> b.getFileName().compareTo(a.getFileName()))
                    .limit(MAX_LIMIT)
                    .toList();
        } catch (IOException e) {
            log.debug("Could not list build provenance directory {}: {}", dir, e.getMessage());
            return List.of();
        }
        String newestName = files.isEmpty() ? "" : files.get(0).getFileName().toString();
        CachedProjectBuilds cached = projectCache.get(projectRoot);
        if (cached != null && cached.dirMtime() == dirMtime
                && cached.fileCount() == files.size()
                && cached.newestName().equals(newestName)) {
            return cached.records();
        }

        List<Map<String, Object>> records = new ArrayList<>(files.size());
        for (Path file : files) {
            try {
                Map<String, Object> rec = mapper.readValue(file.toFile(), MAP_TYPE);
                if (rec != null && rec.get("id") != null) {
                    records.add(rec);
                }
            } catch (IOException e) {
                log.debug("Skipping unreadable build provenance file {}: {}", file.getFileName(), e.getMessage());
            }
        }
        projectCache.put(projectRoot, new CachedProjectBuilds(dirMtime, files.size(), newestName, List.copyOf(records)));
        return records;
    }

    private BuildRecordView toView(Map<String, Object> raw, Path projectRoot, Set<String> diffSessions) {
        return toView(raw, projectRoot, diffSessions, titleResolver.summaries(explicitProjectsOverride != null));
    }

    private BuildRecordView toView(
            Map<String, Object> raw,
            Path projectRoot,
            Set<String> diffSessions,
            Map<String, ai.kompile.cli.common.chat.sources.ChatSessionSummary> summaries) {
        String id = asString(raw.get("id"));
        String timestamp = asString(raw.get("timestamp"));
        String description = asString(raw.get("description"));
        String sessionId = asString(raw.get("sessionId"));
        String command = asString(raw.get("command"));
        String buildTool = asString(raw.get("buildTool"));
        String source = asString(raw.get("source"));
        String commit = asString(raw.get("commit"));
        String commitShort = asString(raw.get("commitShort"));
        if ((commitShort == null || commitShort.isBlank()) && commit != null && commit.length() >= 7) {
            commitShort = commit.substring(0, 7);
        }
        String branch = asString(raw.get("branch"));
        Integer exitCode = asNullableInt(raw.get("exitCode"));
        long durationMs = asLong(raw.get("durationMs"));
        String status = asString(raw.get("status"));
        if (status == null || status.isBlank()) {
            status = (exitCode == null || exitCode == 0) ? "success" : "failed";
        }
        int outputChars = asInt(raw.get("outputChars"));
        boolean outputTruncated = Boolean.TRUE.equals(raw.get("outputTruncated"));
        String preview = asString(raw.get("outputPreview"));
        boolean hasOutputPreview = preview != null && !preview.isBlank();
        List<String> outputs = asStringList(raw.get("outputs"));

        String projDir = projectRoot.toString();
        String projName = projectRoot.getFileName() != null ? projectRoot.getFileName().toString() : projDir;
        String convTitle = null;
        if (sessionId != null && !sessionId.isBlank()) {
            var meta = summaries != null ? summaries.get(sessionId) : null;
            if (meta != null && ConversationTitleResolver.isUsableTitle(meta.title(), sessionId)) {
                convTitle = meta.title().trim();
            } else {
                convTitle = titleResolver.resolveTitleCachedOnly(sessionId);
            }
        }
        boolean hasConversationDiffs = sessionId != null && diffSessions.contains(sessionId);

        return new BuildRecordView(
                id,
                timestamp,
                description,
                sessionId,
                convTitle,
                hasConversationDiffs,
                projDir,
                projName,
                command,
                buildTool,
                source,
                commit,
                commitShort,
                branch,
                exitCode,
                durationMs,
                status,
                outputChars,
                outputTruncated,
                hasOutputPreview,
                outputs
        );
    }

    private ResolvedToolOutput resolveOutputFromToolCalls(BuildRecordView build) {
        if (build.sessionId() == null || build.sessionId().isBlank()) return null;
        Path tcRoot = resolveToolCallsRoot();
        if (tcRoot == null || !Files.isDirectory(tcRoot)) return null;
        Path sessionJournal = tcRoot.resolve(build.sessionId() + ".jsonl");
        if (!Files.isRegularFile(sessionJournal)) return null;

        Instant targetTs = parseInstant(build.timestamp());
        String cmd = build.command() != null ? build.command().trim() : "";
        String bestInvocationId = null;
        long bestDeltaMs = Long.MAX_VALUE;

        try (BufferedReader reader = Files.newBufferedReader(sessionJournal, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.contains("\"build\"")) continue;
                try {
                    JsonNode node = mapper.readTree(line);
                    String toolName = node.path("toolName").asText("");
                    if (!"build".equals(toolName)) continue;
                    String invId = node.path("id").asText("");
                    if (invId.isBlank()) continue;

                    String toolInput = node.path("toolInput").asText("");
                    boolean cmdMatch = !cmd.isEmpty() && toolInput.contains(cmd);
                    Instant recTs = parseInstant(node.path("timestamp").asText(null));
                    long delta = (targetTs != null && recTs != null)
                            ? Math.abs(targetTs.toEpochMilli() - recTs.toEpochMilli())
                            : MATCH_WINDOW_MS;

                    if (cmdMatch && delta <= MATCH_WINDOW_MS * 10) {
                        if (delta < bestDeltaMs) {
                            bestDeltaMs = delta;
                            bestInvocationId = invId;
                        }
                    } else if (bestInvocationId == null && delta <= MATCH_WINDOW_MS) {
                        bestDeltaMs = delta;
                        bestInvocationId = invId;
                    }
                } catch (Exception ignored) { }
            }
        } catch (IOException ignored) {
            return null;
        }

        if (bestInvocationId == null) return null;
        try {
            ToolInvocationDetails details = new ToolInvocationDetails(tcRoot);
            ObjectNode detailNode = details.read(build.sessionId(), bestInvocationId);
            String rawOut = extractPageText(detailNode.get("rawOutput"));
            String out = (rawOut != null && !rawOut.isBlank()) ? rawOut : extractPageText(detailNode.get("output"));
            return new ResolvedToolOutput(bestInvocationId, out);
        } catch (Exception ignored) {
            return null;
        }
    }

    private Path resolveToolCallsRoot() {
        if (toolCallsRootOverride != null) return toolCallsRootOverride;
        try {
            return KompileHome.homeDirectory().toPath().resolve("conversations").resolve("tool-calls");
        } catch (Exception e) {
            return null;
        }
    }

    private Set<String> knownDiffSessions() {
        if (diffIndexService == null) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        for (Map<String, Object> s : diffIndexService.listSessions()) {
            String sid = asString(s.get("sessionId"));
            if (sid != null && !sid.isBlank()) out.add(sid);
        }
        return out;
    }

    private static boolean matchesConversation(BuildRecordView b, String needle) {
        String sid = normalize(b.sessionId());
        String title = normalize(b.conversationTitle());
        return (sid != null && sid.contains(needle)) || (title != null && title.contains(needle));
    }

    private static boolean matchesQuery(BuildRecordView b, String needle) {
        return contains(b.id(), needle)
                || contains(b.command(), needle)
                || contains(b.description(), needle)
                || contains(b.buildTool(), needle)
                || contains(b.branch(), needle)
                || contains(b.commit(), needle)
                || contains(b.sessionId(), needle)
                || contains(b.conversationTitle(), needle)
                || contains(b.projectName(), needle)
                || contains(b.status(), needle);
    }

    private static void sortBuilds(List<BuildRecordView> list, String sortBy, String sortDir) {
        boolean asc = "asc".equalsIgnoreCase(sortDir);
        String key = sortBy == null ? "timestamp" : sortBy.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        Comparator<String> text = Comparator.nullsLast(
                asc ? String.CASE_INSENSITIVE_ORDER : String.CASE_INSENSITIVE_ORDER.reversed());
        Comparator<BuildRecordView> cmp = switch (key) {
            case "conversation", "session", "session_id" -> Comparator.comparing(
                    (BuildRecordView b) -> b.conversationTitle() != null ? b.conversationTitle() : b.sessionId(), text);
            case "duration", "duration_ms" -> asc
                    ? Comparator.comparingLong(BuildRecordView::durationMs)
                    : Comparator.comparingLong(BuildRecordView::durationMs).reversed();
            case "status" -> Comparator.comparing(BuildRecordView::status, text);
            case "build_tool", "tool" -> Comparator.comparing(BuildRecordView::buildTool, text);
            case "project" -> Comparator.comparing(BuildRecordView::projectName, text);
            case "output_chars" -> asc
                    ? Comparator.comparingInt(BuildRecordView::outputChars)
                    : Comparator.comparingInt(BuildRecordView::outputChars).reversed();
            default -> Comparator.comparing(BuildRecordView::timestamp, text);
        };
        list.sort(cmp.thenComparing(BuildRecordView::id, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
    }

    private static BuildSummary computeSummary(List<BuildRecordView> list) {
        int passed = 0, failed = 0, timedOut = 0, aborted = 0;
        long totalDurationMs = 0;
        Set<String> conversations = new LinkedHashSet<>();
        Set<String> projects = new LinkedHashSet<>();
        for (BuildRecordView b : list) {
            String st = normalize(b.status());
            if ("success".equals(st)) passed++;
            else if ("timed_out".equals(st)) timedOut++;
            else if ("aborted".equals(st)) aborted++;
            else failed++;
            totalDurationMs += Math.max(0L, b.durationMs());
            if (b.sessionId() != null && !b.sessionId().isBlank()) conversations.add(b.sessionId());
            if (b.projectDirectory() != null && !b.projectDirectory().isBlank()) projects.add(b.projectDirectory());
        }
        long avgDurationMs = list.isEmpty() ? 0L : totalDurationMs / list.size();
        return new BuildSummary(
                list.size(), passed, failed, timedOut, aborted,
                totalDurationMs, avgDurationMs, conversations.size(), projects.size());
    }

    private static BuildFacets computeFacets(List<BuildRecordView> list) {
        Map<String, Integer> projectCounts = new LinkedHashMap<>();
        Map<String, String> projectNames = new LinkedHashMap<>();
        Map<String, Integer> toolCounts = new LinkedHashMap<>();
        Map<String, Integer> statusCounts = new LinkedHashMap<>();
        Map<String, Integer> branchCounts = new LinkedHashMap<>();
        for (BuildRecordView b : list) {
            if (b.projectDirectory() != null) {
                projectCounts.merge(b.projectDirectory(), 1, Integer::sum);
                projectNames.putIfAbsent(b.projectDirectory(), b.projectName());
            }
            if (b.buildTool() != null && !b.buildTool().isBlank()) {
                toolCounts.merge(b.buildTool(), 1, Integer::sum);
            }
            if (b.status() != null && !b.status().isBlank()) {
                statusCounts.merge(b.status(), 1, Integer::sum);
            }
            if (b.branch() != null && !b.branch().isBlank()) {
                branchCounts.merge(b.branch(), 1, Integer::sum);
            }
        }
        List<ProjectFacet> projects = projectCounts.entrySet().stream()
                .map(e -> new ProjectFacet(e.getKey(), projectNames.getOrDefault(e.getKey(), e.getKey()), e.getValue()))
                .sorted(Comparator.comparingInt(ProjectFacet::count).reversed())
                .toList();
        return new BuildFacets(
                projects,
                toValueFacets(toolCounts),
                toValueFacets(statusCounts),
                toValueFacets(branchCounts));
    }

    private static List<ValueFacet> toValueFacets(Map<String, Integer> map) {
        return map.entrySet().stream()
                .map(e -> new ValueFacet(e.getKey(), e.getValue()))
                .sorted(Comparator.comparingInt(ValueFacet::count).reversed()
                        .thenComparing(ValueFacet::value, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    private static boolean isFailureStatus(String status) {
        String s = normalize(status);
        return s != null && !"success".equals(s);
    }

    private static void addIfValid(Set<Path> target, String candidate) {
        if (candidate == null || candidate.isBlank()) return;
        try {
            Path p = Path.of(candidate.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) target.add(p);
        } catch (Exception ignored) { }
    }

    private static long safeMtime(Path dir) {
        try {
            return Files.getLastModifiedTime(dir).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static String extractPageText(JsonNode node) {
        if (node == null || !node.path("available").asBoolean(false)) return null;
        return node.path("text").asText(null);
    }

    private static Instant parseInstant(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return Instant.parse(iso.trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String normalize(String s) {
        if (s == null || s.isBlank()) return null;
        return s.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean contains(String haystack, String needle) {
        return haystack != null && haystack.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static String asString(Object o) {
        return o == null ? null : Objects.toString(o, null);
    }

    private static int asInt(Object o) {
        if (o instanceof Number n) return n.intValue();
        if (o == null) return 0;
        try { return Integer.parseInt(o.toString().trim()); } catch (Exception e) { return 0; }
    }

    private static Integer asNullableInt(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(o.toString().trim()); } catch (Exception e) { return null; }
    }

    private static long asLong(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o == null) return 0L;
        try { return Long.parseLong(o.toString().trim()); } catch (Exception e) { return 0L; }
    }

    private static List<String> asStringList(Object o) {
        if (o instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                if (item != null && !item.toString().isBlank()) out.add(item.toString());
            }
            return List.copyOf(out);
        }
        return List.of();
    }

    private record CachedProjectBuilds(long dirMtime, int fileCount, String newestName, List<Map<String, Object>> records) {}
    private record ResolvedToolOutput(String invocationId, String output) {}

    public record SessionBuildCounts(int total, int failed, String latestTimestamp, String latestStatus) {}
    public record ProjectFacet(String projectDirectory, String projectName, int count) {}
    public record ValueFacet(String value, int count) {}

    public record BuildFacets(
            List<ProjectFacet> projects,
            List<ValueFacet> buildTools,
            List<ValueFacet> statuses,
            List<ValueFacet> branches
    ) {}

    public record BuildSummary(
            int total,
            int passed,
            int failed,
            int timedOut,
            int aborted,
            long totalDurationMs,
            long avgDurationMs,
            int uniqueConversations,
            int uniqueProjects
    ) {}

    public record BuildRecordView(
            String id,
            String timestamp,
            String description,
            String sessionId,
            String conversationTitle,
            boolean hasConversationDiffs,
            String projectDirectory,
            String projectName,
            String command,
            String buildTool,
            String source,
            String commit,
            String commitShort,
            String branch,
            Integer exitCode,
            long durationMs,
            String status,
            int outputChars,
            boolean outputTruncated,
            boolean hasOutputPreview,
            List<String> outputs
    ) {}

    public record BuildListResponse(
            List<BuildRecordView> builds,
            int total,
            BuildSummary summary,
            BuildFacets facets
    ) {}

    public record BuildDetailView(
            BuildRecordView build,
            String output,
            String outputSource,
            String invocationId,
            List<String> outputs
    ) {}
}
