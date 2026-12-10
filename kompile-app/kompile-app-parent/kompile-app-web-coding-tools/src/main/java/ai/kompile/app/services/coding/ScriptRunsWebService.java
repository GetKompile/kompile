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
 * Discovers, aggregates, and serves script runs and registered scripts for the Coding Tools
 * Script Run Browser ({@code /api/coding/scripts}), aligning every script run with its owning
 * conversation and lazily loading full output and script source.
 *
 * <p>Combines three complementary run sources:</p>
 * <ol>
 *   <li>{@code <project>/.kompile/script-runs/sr-*.json} — durable run provenance written by {@code ScriptTool}.</li>
 *   <li>{@code <project>/.kompile/coordination/verification-ledger.json} — memoized green verification runs.</li>
 *   <li>Recent per-session tool-call journals ({@code ~/.kompile/conversations/tool-calls/*.jsonl}) for
 *       historical {@code script} tool invocations recorded before durable script-run provenance existed.</li>
 * </ol>
 */
@Service
public class ScriptRunsWebService {

    private static final Logger log = LoggerFactory.getLogger(ScriptRunsWebService.class);
    static final String SCRIPT_RUNS_DIR = ".kompile/script-runs";
    static final String PROJECT_SCRIPTS_DIR = ".kompile/scripts";
    static final String VERIFICATION_LEDGER_REL = ".kompile/coordination/verification-ledger.json";
    private static final int DEFAULT_LIMIT = 200;
    private static final int MAX_LIMIT = 1000;
    private static final int MAX_RECENT_JOURNAL_FILES = 40;
    private static final long MAX_JOURNAL_FILE_BYTES = 8L * 1024 * 1024;
    private static final long JOURNAL_SNAPSHOT_TTL_MS = 30_000L;
    private static final long DEDUP_WINDOW_MS = 10_000L;
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final DiffIndexService diffIndexService;
    private final ConversationTitleResolver titleResolver;
    private final Path toolCallsRootOverride;
    private final Path userScriptsRootOverride;
    private final List<Path> explicitProjectsOverride;

    private final Map<Path, CachedProjectRuns> runsCache = new ConcurrentHashMap<>();
    private final Map<Path, CachedJournalFile> journalCache = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean journalRefreshRunning = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile List<ParsedJournalScriptRun> cachedJournalSnapshot = List.of();
    private volatile long journalSnapshotBuiltAtMs = 0L;

    @Autowired
    public ScriptRunsWebService(@Autowired(required = false) DiffIndexService diffIndexService) {
        this(diffIndexService,
                diffIndexService != null ? diffIndexService.titleResolver() : new ConversationTitleResolver(),
                null,
                null,
                null);
    }

    /** Test seam for deterministic project roots, user scripts root, and tool-calls root. */
    ScriptRunsWebService(
            DiffIndexService diffIndexService,
            ConversationTitleResolver titleResolver,
            Path toolCallsRootOverride,
            Path userScriptsRootOverride,
            List<Path> explicitProjectsOverride) {
        this.diffIndexService = diffIndexService;
        this.titleResolver = titleResolver != null ? titleResolver : new ConversationTitleResolver();
        this.toolCallsRootOverride = toolCallsRootOverride;
        this.userScriptsRootOverride = userScriptsRootOverride;
        this.explicitProjectsOverride = explicitProjectsOverride;
    }

    public List<Path> discoverWorkspaceProjects(String explicitProjectDirectory) {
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
        return new ArrayList<>(candidates);
    }

    public ScriptRunListResponse listRuns(
            String projectDirectory,
            String sessionId,
            String scriptName,
            String interpreter,
            String status,
            Boolean cached,
            String source,
            String query,
            String sortBy,
            String sortDir,
            Integer limit) {

        List<ScriptRunView> all = loadAllRuns(projectDirectory);
        ScriptRunFacets facets = computeFacets(all);

        String sessionNeedle = normalize(sessionId);
        String scriptNeedle = normalize(scriptName);
        String interpNeedle = normalize(interpreter);
        String statusNeedle = normalize(status);
        String sourceNeedle = normalize(source);
        String queryNeedle = normalize(query);

        List<ScriptRunView> filtered = new ArrayList<>();
        for (ScriptRunView r : all) {
            if (sessionNeedle != null && !matchesConversation(r, sessionNeedle)) continue;
            if (scriptNeedle != null && !scriptNeedle.equals(normalize(r.scriptName()))) continue;
            if (interpNeedle != null && !interpNeedle.equals(normalize(r.interpreter()))) continue;
            if (statusNeedle != null && !statusNeedle.equals(normalize(r.status()))) continue;
            if (cached != null && r.cached() != cached) continue;
            if (sourceNeedle != null && !sourceNeedle.equals(normalize(r.source()))) continue;
            if (queryNeedle != null && !matchesQuery(r, queryNeedle)) continue;
            filtered.add(r);
        }

        sortRuns(filtered, sortBy, sortDir);
        ScriptRunSummary summary = computeSummary(filtered, countRegisteredScripts(projectDirectory));

        int cap = limit != null && limit > 0 ? Math.min(limit, MAX_LIMIT) : DEFAULT_LIMIT;
        List<ScriptRunView> page = filtered.size() > cap ? filtered.subList(0, cap) : filtered;
        return new ScriptRunListResponse(page, filtered.size(), summary, facets);
    }

    private int countRegisteredScripts(String explicitProjectDirectory) {
        Set<String> seen = new LinkedHashSet<>();
        for (Path projectRoot : discoverWorkspaceProjects(explicitProjectDirectory)) {
            countScriptsInDir(projectRoot.resolve(PROJECT_SCRIPTS_DIR), projectRoot.toString(), seen);
        }
        Path userRoot = resolveUserScriptsRoot();
        if (userRoot != null) {
            countScriptsInDir(userRoot, "user", seen);
        }
        return seen.size();
    }

    private static void countScriptsInDir(Path root, String scopeKey, Set<String> seen) {
        if (root == null || !Files.isDirectory(root)) return;
        try (Stream<Path> listing = Files.list(root)) {
            listing.filter(Files::isDirectory).forEach(dir -> {
                if (Files.isRegularFile(dir.resolve("manifest.json"))) {
                    seen.add(scopeKey + "::" + dir.getFileName());
                }
            });
        } catch (IOException ignored) { }
    }

    public ScriptRunDetailView getRunDetail(String id, String projectDirectory) {
        if (id == null || id.isBlank()) {
            return null;
        }
        String needle = id.trim();

        // 1. Direct durable provenance record (sr-*.json)
        for (Path root : discoverWorkspaceProjects(projectDirectory)) {
            Path target = root.resolve(SCRIPT_RUNS_DIR).resolve(needle + ".json");
            if (Files.isRegularFile(target)) {
                try {
                    Map<String, Object> raw = mapper.readValue(target.toFile(), MAP_TYPE);
                    if (raw == null) continue;
                    Set<String> diffSessions = knownDiffSessions();
                    ScriptRunView view = toProvenanceView(raw, root, diffSessions);
                    String output = asString(raw.get("outputPreview"));
                    String outputSource = (output != null && !output.isBlank()) ? "script-run-store" : "none";
                    if ((output == null || output.isBlank()) && view.sessionId() != null) {
                        String resolved = resolveToolDetailOutput(view.sessionId(), view.invocationId());
                        if (resolved != null && !resolved.isBlank()) {
                            output = resolved;
                            outputSource = "tool-invocation-details";
                        }
                    }
                    RegisteredScriptView scriptMeta = findRegisteredScript(view.scriptName(), root);
                    return new ScriptRunDetailView(view, output, outputSource, scriptMeta);
                } catch (IOException e) {
                    log.debug("Failed to read script run {}: {}", target, e.getMessage());
                }
            }
        }

        // 2. Fall back to full aggregated list (handles verification-ledger and tool-call journal entries)
        for (ScriptRunView view : loadAllRuns(projectDirectory)) {
            if (!needle.equals(view.id())) continue;
            String output = null;
            String outputSource = "none";
            if ("tool-call-journal".equals(view.source()) && view.sessionId() != null && view.invocationId() != null) {
                output = resolveToolDetailOutput(view.sessionId(), view.invocationId());
                if (output != null && !output.isBlank()) {
                    outputSource = "tool-invocation-details";
                }
            } else if ("verification-ledger".equals(view.source()) && view.projectDirectory() != null) {
                output = resolveVerificationLedgerOutput(Path.of(view.projectDirectory()), needle);
                if (output != null && !output.isBlank()) {
                    outputSource = "verification-ledger";
                }
            }
            Path projRoot = view.projectDirectory() != null ? Path.of(view.projectDirectory()) : null;
            RegisteredScriptView scriptMeta = findRegisteredScript(view.scriptName(), projRoot);
            return new ScriptRunDetailView(view, output, outputSource, scriptMeta);
        }
        return null;
    }

    public List<ScriptRunView> listRunsForSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        String target = sessionId.trim();
        List<ScriptRunView> matches = new ArrayList<>();
        for (ScriptRunView r : loadAllRuns(null)) {
            if (target.equals(r.sessionId())) {
                matches.add(r);
            }
        }
        sortRuns(matches, "timestamp", "desc");
        return matches;
    }

    /** Fast per-session script run counts for ConversationDiffsService (never blocks on cold journals). */
    public Map<String, SessionScriptCounts> summarizeBySession() {
        Map<String, int[]> counts = new LinkedHashMap<>();
        Map<String, String> latestTs = new LinkedHashMap<>();
        Map<String, String> latestStatus = new LinkedHashMap<>();

        List<Path> projects = discoverWorkspaceProjects(null);
        List<ScriptRunView> durableSummary = new ArrayList<>();
        for (Path root : projects) {
            for (Map<String, Object> raw : loadProjectProvenanceRuns(root)) {
                String sid = asString(raw.get("sessionId"));
                if (sid == null || sid.isBlank()) continue;
                String status = asString(raw.get("status"));
                if (status == null || status.isBlank()) {
                    status = Boolean.TRUE.equals(raw.get("cached")) ? "cached" : "success";
                }
                String ts = asString(raw.get("timestamp"));
                accumulateSessionCount(counts, latestTs, latestStatus, sid, status, ts);
                durableSummary.add(new ScriptRunView(
                        asString(raw.get("id")), ts, asString(raw.get("scriptName")),
                        null, null, null, List.of(), null, sid, null, false,
                        root.toString(), null, "script-tool", null, null, null, null, 0L, status,
                        false, null, 0, false, false, null));
            }
        }
        for (ParsedJournalScriptRun p : getRecentJournalRunsNonBlocking()) {
            if (p.sessionId() == null || p.sessionId().isBlank()) continue;
            ScriptRunView probe = new ScriptRunView(
                    "tc-" + p.invocationId(), p.timestamp(), p.scriptName(),
                    null, null, null, List.of(), null, p.sessionId(), null, false,
                    p.projectDirectory(), null, "tool-call-journal", null, null, null,
                    p.isError() ? 1 : 0, p.durationMs(), p.isError() ? "failed" : "success",
                    false, null, 0, false, false, p.invocationId());
            if (!isNearDuplicate(durableSummary, probe)) {
                accumulateSessionCount(counts, latestTs, latestStatus,
                        p.sessionId(), p.isError() ? "failed" : "success", p.timestamp());
            }
        }

        Map<String, SessionScriptCounts> out = new LinkedHashMap<>();
        for (Map.Entry<String, int[]> e : counts.entrySet()) {
            String sid = e.getKey();
            out.put(sid, new SessionScriptCounts(
                    e.getValue()[0],
                    e.getValue()[1],
                    latestTs.get(sid),
                    latestStatus.get(sid)));
        }
        return out;
    }

    private static void accumulateSessionCount(
            Map<String, int[]> counts,
            Map<String, String> latestTs,
            Map<String, String> latestStatus,
            String sid,
            String status,
            String ts) {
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

    /** Lists all registered project-scope and user-scope scripts enriched with run statistics. */
    public List<RegisteredScriptView> listRegisteredScripts(String explicitProjectDirectory) {
        List<ScriptRunView> runs = loadAllRuns(explicitProjectDirectory);
        Map<String, ScriptStatsAcc> statsByName = new LinkedHashMap<>();
        for (ScriptRunView r : runs) {
            if (r.scriptName() == null || r.scriptName().isBlank()) continue;
            ScriptStatsAcc acc = statsByName.computeIfAbsent(r.scriptName(), k -> new ScriptStatsAcc());
            acc.record(r);
        }

        List<RegisteredScriptView> out = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();

        for (Path projectRoot : discoverWorkspaceProjects(explicitProjectDirectory)) {
            collectRegisteredScripts(projectRoot.resolve(PROJECT_SCRIPTS_DIR), true, projectRoot, statsByName, seenKeys, out);
        }
        Path userRoot = resolveUserScriptsRoot();
        if (userRoot != null) {
            collectRegisteredScripts(userRoot, false, null, statsByName, seenKeys, out);
        }

        out.sort(Comparator.comparingInt(RegisteredScriptView::runCount).reversed()
                .thenComparing(RegisteredScriptView::name, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    private void collectRegisteredScripts(
            Path scriptsRoot,
            boolean projectScope,
            Path projectRoot,
            Map<String, ScriptStatsAcc> statsByName,
            Set<String> seenKeys,
            List<RegisteredScriptView> out) {
        if (scriptsRoot == null || !Files.isDirectory(scriptsRoot)) return;
        List<Path> dirs;
        try (Stream<Path> listing = Files.list(scriptsRoot)) {
            dirs = listing.filter(Files::isDirectory).sorted().toList();
        } catch (IOException e) {
            return;
        }
        for (Path dir : dirs) {
            Path manifest = dir.resolve("manifest.json");
            if (!Files.isRegularFile(manifest)) continue;
            try {
                Map<String, Object> raw = mapper.readValue(manifest.toFile(), MAP_TYPE);
                if (raw == null) continue;
                String name = asString(raw.get("name"));
                if (name == null || name.isBlank()) name = dir.getFileName().toString();
                String key = (projectScope ? projectRoot.toString() : "user") + "::" + name;
                if (!seenKeys.add(key)) continue;

                String description = asString(raw.get("description"));
                String interpreter = asString(raw.get("interpreter"));
                int timeoutSeconds = asInt(raw.get("timeoutSeconds"), 120);
                boolean cacheResults = Boolean.TRUE.equals(raw.get("cacheResults"));
                Path scriptFile = findScriptSourceFile(dir);
                String sourceCode = null;
                if (scriptFile != null && Files.isRegularFile(scriptFile) && Files.size(scriptFile) <= 256_000) {
                    sourceCode = Files.readString(scriptFile, StandardCharsets.UTF_8);
                }

                ScriptStatsAcc acc = statsByName.get(name);
                String projDir = projectRoot != null ? projectRoot.toString() : null;
                String projName = projectRoot != null && projectRoot.getFileName() != null
                        ? projectRoot.getFileName().toString() : null;
                out.add(new RegisteredScriptView(
                        name,
                        description,
                        interpreter,
                        timeoutSeconds,
                        cacheResults,
                        projectScope ? "project" : "user",
                        projDir,
                        projName,
                        scriptFile != null ? scriptFile.toString() : null,
                        sourceCode,
                        acc != null ? acc.total : 0,
                        acc != null ? acc.passed : 0,
                        acc != null ? acc.failed : 0,
                        acc != null ? acc.cached : 0,
                        acc != null ? acc.lastRunAt : null,
                        acc != null ? acc.lastStatus : null
                ));
            } catch (IOException ignored) { }
        }
    }

    private RegisteredScriptView findRegisteredScript(String scriptName, Path projectRoot) {
        if (scriptName == null || scriptName.isBlank()) return null;
        if (projectRoot != null) {
            Path dir = projectRoot.resolve(PROJECT_SCRIPTS_DIR).resolve(scriptName.trim());
            RegisteredScriptView found = readSingleRegisteredScript(dir, true, projectRoot);
            if (found != null) return found;
        }
        Path userRoot = resolveUserScriptsRoot();
        if (userRoot != null) {
            Path dir = userRoot.resolve(scriptName.trim());
            return readSingleRegisteredScript(dir, false, null);
        }
        return null;
    }

    private RegisteredScriptView readSingleRegisteredScript(Path dir, boolean projectScope, Path projectRoot) {
        Path manifest = dir.resolve("manifest.json");
        if (!Files.isRegularFile(manifest)) return null;
        try {
            Map<String, Object> raw = mapper.readValue(manifest.toFile(), MAP_TYPE);
            if (raw == null) return null;
            String name = asString(raw.get("name"));
            if (name == null || name.isBlank()) name = dir.getFileName().toString();
            Path scriptFile = findScriptSourceFile(dir);
            String sourceCode = (scriptFile != null && Files.isRegularFile(scriptFile) && Files.size(scriptFile) <= 256_000)
                    ? Files.readString(scriptFile, StandardCharsets.UTF_8) : null;
            return new RegisteredScriptView(
                    name,
                    asString(raw.get("description")),
                    asString(raw.get("interpreter")),
                    asInt(raw.get("timeoutSeconds"), 120),
                    Boolean.TRUE.equals(raw.get("cacheResults")),
                    projectScope ? "project" : "user",
                    projectRoot != null ? projectRoot.toString() : null,
                    projectRoot != null && projectRoot.getFileName() != null ? projectRoot.getFileName().toString() : null,
                    scriptFile != null ? scriptFile.toString() : null,
                    sourceCode,
                    0, 0, 0, 0, null, null
            );
        } catch (IOException ignored) {
            return null;
        }
    }

    private List<ScriptRunView> loadAllRuns(String explicitProjectDirectory) {
        List<Path> projects = discoverWorkspaceProjects(explicitProjectDirectory);
        Set<String> diffSessions = knownDiffSessions();
        Map<String, String> knownInterpreters = indexScriptInterpreters(projects);

        List<ScriptRunView> durableRuns = new ArrayList<>();
        for (Path root : projects) {
            for (Map<String, Object> raw : loadProjectProvenanceRuns(root)) {
                durableRuns.add(toProvenanceView(raw, root, diffSessions));
            }
        }

        List<ScriptRunView> combined = new ArrayList<>(durableRuns);

        // Add memoized verification-ledger entries when not already covered by a durable run
        for (Path root : projects) {
            for (ScriptRunView ledgerRun : loadVerificationLedgerRuns(root, knownInterpreters, diffSessions)) {
                if (!isNearDuplicate(durableRuns, ledgerRun)) {
                    combined.add(ledgerRun);
                }
            }
        }

        // Add historical `script` tool calls from recent per-session tool-call journals
        String explicitNorm = explicitProjectDirectory == null || explicitProjectDirectory.isBlank()
                ? null : Path.of(explicitProjectDirectory.trim()).toAbsolutePath().normalize().toString();
        for (ScriptRunView journalRun : loadRecentJournalScriptRuns(knownInterpreters, diffSessions)) {
            if (explicitNorm != null && !explicitNorm.equals(journalRun.projectDirectory())) {
                continue;
            }
            if (!isNearDuplicate(durableRuns, journalRun)) {
                combined.add(journalRun);
            }
        }

        return combined;
    }

    private List<Map<String, Object>> loadProjectProvenanceRuns(Path projectRoot) {
        Path dir = projectRoot.resolve(SCRIPT_RUNS_DIR);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        long dirMtime = safeMtime(dir);
        List<Path> files;
        try (Stream<Path> listing = Files.list(dir)) {
            files = listing
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith("sr-") && n.endsWith(".json");
                    })
                    .sorted((a, b) -> b.getFileName().compareTo(a.getFileName()))
                    .limit(MAX_LIMIT)
                    .toList();
        } catch (IOException e) {
            return List.of();
        }
        String newestName = files.isEmpty() ? "" : files.get(0).getFileName().toString();
        CachedProjectRuns cached = runsCache.get(projectRoot);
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
            } catch (IOException ignored) { }
        }
        runsCache.put(projectRoot, new CachedProjectRuns(dirMtime, files.size(), newestName, List.copyOf(records)));
        return records;
    }

    private ScriptRunView toProvenanceView(Map<String, Object> raw, Path projectRoot, Set<String> diffSessions) {
        String id = asString(raw.get("id"));
        String timestamp = asString(raw.get("timestamp"));
        String scriptName = asString(raw.get("scriptName"));
        String interpreter = asString(raw.get("interpreter"));
        String scope = asString(raw.get("scope"));
        String scriptFile = asString(raw.get("scriptFile"));
        List<String> args = asStringList(raw.get("args"));
        String description = asString(raw.get("description"));
        String sessionId = asString(raw.get("sessionId"));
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
        boolean cached = Boolean.TRUE.equals(raw.get("cached")) || "cached".equalsIgnoreCase(status);
        if (status == null || status.isBlank()) {
            status = cached ? "cached" : ((exitCode == null || exitCode == 0) ? "success" : "failed");
        }
        Integer priorRuns = asNullableInt(raw.get("priorRuns"));
        int outputChars = asInt(raw.get("outputChars"), 0);
        boolean outputTruncated = Boolean.TRUE.equals(raw.get("outputTruncated"));
        String preview = asString(raw.get("outputPreview"));
        boolean hasOutput = preview != null && !preview.isBlank();

        String projDir = projectRoot.toString();
        String projName = projectRoot.getFileName() != null ? projectRoot.getFileName().toString() : projDir;
        String convTitle = resolveConversationTitle(sessionId);
        boolean hasConversationDiffs = sessionId != null && diffSessions.contains(sessionId);

        return new ScriptRunView(
                id,
                timestamp,
                scriptName,
                interpreter,
                scope,
                scriptFile,
                args,
                description,
                sessionId,
                convTitle,
                hasConversationDiffs,
                projDir,
                projName,
                source != null ? source : "script-tool",
                commit,
                commitShort,
                branch,
                exitCode,
                durationMs,
                status,
                cached,
                priorRuns,
                outputChars,
                outputTruncated,
                hasOutput,
                null
        );
    }

    private List<ScriptRunView> loadVerificationLedgerRuns(
            Path projectRoot, Map<String, String> knownInterpreters, Set<String> diffSessions) {
        Path ledger = projectRoot.resolve(VERIFICATION_LEDGER_REL);
        if (!Files.isRegularFile(ledger)) return List.of();
        List<ScriptRunView> out = new ArrayList<>();
        try {
            JsonNode root = mapper.readTree(ledger.toFile());
            if (root == null || !root.isObject()) return List.of();
            String projDir = projectRoot.toString();
            String projName = projectRoot.getFileName() != null ? projectRoot.getFileName().toString() : projDir;
            var fields = root.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                JsonNode v = entry.getValue();
                if (v == null || !v.isObject()) continue;
                String scriptName = v.path("script").asText("");
                if (scriptName.isBlank()) continue;
                String recordedAt = v.path("recordedAt").asText(null);
                int exitCode = v.path("exitCode").asInt(0);
                int runs = v.path("runs").asInt(1);
                String output = v.path("output").asText("");
                List<String> args = new ArrayList<>();
                JsonNode argsNode = v.path("args");
                if (argsNode.isArray()) {
                    argsNode.forEach(a -> args.add(a.asText()));
                }
                String keyPrefix = entry.getKey().length() > 12 ? entry.getKey().substring(0, 12) : entry.getKey();
                out.add(new ScriptRunView(
                        "vl-" + keyPrefix,
                        recordedAt,
                        scriptName,
                        knownInterpreters.get(scriptName),
                        "project",
                        null,
                        List.copyOf(args),
                        "Memoized verification ledger entry (" + runs + " run" + (runs == 1 ? "" : "s") + ")",
                        null,
                        null,
                        false,
                        projDir,
                        projName,
                        "verification-ledger",
                        null,
                        null,
                        null,
                        exitCode,
                        0L,
                        exitCode == 0 ? "cached" : "failed",
                        true,
                        runs,
                        output.length(),
                        false,
                        !output.isBlank(),
                        null
                ));
            }
        } catch (IOException ignored) { }
        return out;
    }

    private String resolveVerificationLedgerOutput(Path projectRoot, String id) {
        if (!id.startsWith("vl-")) return null;
        String prefix = id.substring(3);
        Path ledger = projectRoot.resolve(VERIFICATION_LEDGER_REL);
        if (!Files.isRegularFile(ledger)) return null;
        try {
            JsonNode root = mapper.readTree(ledger.toFile());
            if (root == null || !root.isObject()) return null;
            var fields = root.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if (entry.getKey().startsWith(prefix)) {
                    return entry.getValue().path("output").asText(null);
                }
            }
        } catch (IOException ignored) { }
        return null;
    }

    private List<ScriptRunView> loadRecentJournalScriptRuns(
            Map<String, String> knownInterpreters, Set<String> diffSessions) {
        List<ParsedJournalScriptRun> parsedList = getRecentJournalRunsNonBlocking();
        if (parsedList.isEmpty()) return List.of();

        List<ScriptRunView> out = new ArrayList<>(parsedList.size());
        for (ParsedJournalScriptRun p : parsedList) {
            String projDir = p.projectDirectory();
            String projName = null;
            if (projDir != null && !projDir.isBlank()) {
                try {
                    Path pp = Path.of(projDir);
                    projName = pp.getFileName() != null ? pp.getFileName().toString() : projDir;
                } catch (Exception ignored) {
                    projName = projDir;
                }
            }
            String convTitle = resolveConversationTitle(p.sessionId());
            boolean hasDiffs = p.sessionId() != null && diffSessions.contains(p.sessionId());
            out.add(new ScriptRunView(
                    "tc-" + p.invocationId(),
                    p.timestamp(),
                    p.scriptName(),
                    knownInterpreters.get(p.scriptName()),
                    null,
                    null,
                    p.args(),
                    p.description(),
                    p.sessionId(),
                    convTitle,
                    hasDiffs,
                    projDir,
                    projName,
                    "tool-call-journal",
                    null,
                    null,
                    null,
                    p.isError() ? 1 : 0,
                    p.durationMs(),
                    p.isError() ? "failed" : "success",
                    false,
                    null,
                    0,
                    false,
                    true,
                    p.invocationId()
            ));
        }
        return out;
    }

    private List<ParsedJournalScriptRun> getRecentJournalRunsNonBlocking() {
        Path tcRoot = resolveToolCallsRoot();
        if (tcRoot == null || !Files.isDirectory(tcRoot)) return List.of();

        // Deterministic synchronous scan in unit tests (tiny temp dir)
        if (toolCallsRootOverride != null) {
            return scanRecentJournals(tcRoot);
        }

        long now = System.currentTimeMillis();
        if (now - journalSnapshotBuiltAtMs >= JOURNAL_SNAPSHOT_TTL_MS
                && journalRefreshRunning.compareAndSet(false, true)) {
            Thread refresher = new Thread(() -> {
                try {
                    cachedJournalSnapshot = scanRecentJournals(tcRoot);
                    journalSnapshotBuiltAtMs = System.currentTimeMillis();
                } catch (Exception e) {
                    log.debug("Background script journal scan failed: {}", e.getMessage());
                } finally {
                    journalRefreshRunning.set(false);
                }
            }, "coding-tools-script-journal-scan");
            refresher.setDaemon(true);
            refresher.start();
        }
        return cachedJournalSnapshot;
    }

    private List<ParsedJournalScriptRun> scanRecentJournals(Path tcRoot) {
        List<Path> sessionJournals;
        try (Stream<Path> listing = Files.list(tcRoot)) {
            sessionJournals = listing
                    .filter(p -> {
                        if (!Files.isRegularFile(p)) return false;
                        String n = p.getFileName().toString();
                        if (!n.endsWith(".jsonl")
                                || n.equals("all-tool-calls.jsonl")
                                || n.equals("tool-usage.jsonl")) {
                            return false;
                        }
                        return safeSize(p) <= MAX_JOURNAL_FILE_BYTES;
                    })
                    .sorted(Comparator.comparingLong(ScriptRunsWebService::safeMtime).reversed())
                    .limit(MAX_RECENT_JOURNAL_FILES)
                    .toList();
        } catch (IOException e) {
            return List.of();
        }

        List<ParsedJournalScriptRun> out = new ArrayList<>();
        for (Path journal : sessionJournals) {
            out.addAll(readJournalScriptRuns(journal));
        }
        return List.copyOf(out);
    }

    private List<ParsedJournalScriptRun> readJournalScriptRuns(Path journal) {
        long mtime = safeMtime(journal);
        long size = safeSize(journal);
        CachedJournalFile cached = journalCache.get(journal);
        if (cached != null && cached.mtime() == mtime && cached.size() == size) {
            return cached.runs();
        }

        List<ParsedJournalScriptRun> found = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(journal, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.contains("\"script\"")) continue;
                try {
                    JsonNode node = mapper.readTree(line);
                    if (!"script".equals(node.path("toolName").asText(""))) continue;
                    String id = node.path("id").asText("");
                    String sessionId = node.path("sessionId").asText("");
                    String timestamp = node.path("timestamp").asText(null);
                    boolean isError = node.path("isError").asBoolean(false);
                    long durationMs = node.path("durationMs").asLong(0L);
                    String projDir = node.path("projectDirectory").asText(null);

                    String scriptName = null;
                    String description = null;
                    List<String> args = List.of();
                    String toolInput = node.path("toolInput").asText("");
                    if (!toolInput.isBlank()) {
                        try {
                            JsonNode in = mapper.readTree(toolInput);
                            if (in.has("arguments") && in.get("arguments").isObject()) {
                                in = in.get("arguments");
                            }
                            scriptName = in.path("name").asText(null);
                            description = in.path("description").asText(null);
                            JsonNode argsNode = in.path("args");
                            if (argsNode.isArray()) {
                                List<String> parsedArgs = new ArrayList<>();
                                argsNode.forEach(a -> parsedArgs.add(a.asText()));
                                args = List.copyOf(parsedArgs);
                            }
                        } catch (Exception ignored) { }
                    }
                    if (scriptName == null || scriptName.isBlank()) {
                        scriptName = node.path("toolInputSummary").asText("script");
                    }
                    if (!id.isBlank()) {
                        found.add(new ParsedJournalScriptRun(
                                id, sessionId, timestamp, scriptName, args, description, projDir, isError, durationMs));
                    }
                } catch (Exception ignored) { }
            }
        } catch (IOException ignored) { }

        List<ParsedJournalScriptRun> immutable = List.copyOf(found);
        journalCache.put(journal, new CachedJournalFile(mtime, size, immutable));
        return immutable;
    }

    private String resolveToolDetailOutput(String sessionId, String invocationId) {
        if (sessionId == null || sessionId.isBlank() || invocationId == null || invocationId.isBlank()) {
            return null;
        }
        Path tcRoot = resolveToolCallsRoot();
        if (tcRoot == null || !Files.isDirectory(tcRoot)) return null;
        try {
            ToolInvocationDetails details = new ToolInvocationDetails(tcRoot);
            ObjectNode node = details.read(sessionId, invocationId);
            String rawOut = extractPageText(node.get("rawOutput"));
            return (rawOut != null && !rawOut.isBlank()) ? rawOut : extractPageText(node.get("output"));
        } catch (Exception ignored) {
            return null;
        }
    }

    private Map<String, String> indexScriptInterpreters(List<Path> projects) {
        Map<String, String> out = new LinkedHashMap<>();
        Path userRoot = resolveUserScriptsRoot();
        if (userRoot != null) {
            collectInterpreters(userRoot, out);
        }
        for (Path project : projects) {
            collectInterpreters(project.resolve(PROJECT_SCRIPTS_DIR), out);
        }
        return out;
    }

    private void collectInterpreters(Path root, Map<String, String> out) {
        if (!Files.isDirectory(root)) return;
        try (Stream<Path> listing = Files.list(root)) {
            for (Path dir : listing.filter(Files::isDirectory).toList()) {
                Path manifest = dir.resolve("manifest.json");
                if (!Files.isRegularFile(manifest)) continue;
                try {
                    JsonNode node = mapper.readTree(manifest.toFile());
                    String name = node.path("name").asText(dir.getFileName().toString());
                    String interp = node.path("interpreter").asText(null);
                    if (name != null && !name.isBlank() && interp != null && !interp.isBlank()) {
                        out.put(name, interp);
                    }
                } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
    }

    private static boolean isNearDuplicate(List<ScriptRunView> durableRuns, ScriptRunView candidate) {
        Instant candTs = parseInstant(candidate.timestamp());
        for (ScriptRunView d : durableRuns) {
            if (!Objects.equals(d.scriptName(), candidate.scriptName())) continue;
            if (candidate.sessionId() != null && !Objects.equals(d.sessionId(), candidate.sessionId())) continue;
            Instant dTs = parseInstant(d.timestamp());
            if (candTs != null && dTs != null
                    && Math.abs(candTs.toEpochMilli() - dTs.toEpochMilli()) <= DEDUP_WINDOW_MS) {
                return true;
            }
        }
        return false;
    }

    private Path resolveToolCallsRoot() {
        if (toolCallsRootOverride != null) return toolCallsRootOverride;
        try {
            return KompileHome.homeDirectory().toPath().resolve("conversations").resolve("tool-calls");
        } catch (Exception e) {
            return null;
        }
    }

    private Path resolveUserScriptsRoot() {
        if (userScriptsRootOverride != null) return userScriptsRootOverride;
        try {
            return KompileHome.homeDirectory().toPath().resolve("scripts");
        } catch (Exception e) {
            return null;
        }
    }

    private String resolveConversationTitle(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        var meta = titleResolver.findSummary(sessionId, explicitProjectsOverride != null);
        if (meta != null && ConversationTitleResolver.isUsableTitle(meta.title(), sessionId)) {
            return meta.title().trim();
        }
        return titleResolver.resolveTitleCachedOnly(sessionId);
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

    private static Path findScriptSourceFile(Path dir) {
        try (Stream<Path> listing = Files.list(dir)) {
            return listing
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return !n.equals("manifest.json") && !n.startsWith(".");
                    })
                    .sorted()
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean matchesConversation(ScriptRunView r, String needle) {
        String sid = normalize(r.sessionId());
        String title = normalize(r.conversationTitle());
        return (sid != null && sid.contains(needle)) || (title != null && title.contains(needle));
    }

    private static boolean matchesQuery(ScriptRunView r, String needle) {
        if (contains(r.id(), needle)
                || contains(r.scriptName(), needle)
                || contains(r.interpreter(), needle)
                || contains(r.description(), needle)
                || contains(r.sessionId(), needle)
                || contains(r.conversationTitle(), needle)
                || contains(r.projectName(), needle)
                || contains(r.branch(), needle)
                || contains(r.commit(), needle)
                || contains(r.status(), needle)) {
            return true;
        }
        if (r.args() != null) {
            for (String arg : r.args()) {
                if (contains(arg, needle)) return true;
            }
        }
        return false;
    }

    private static void sortRuns(List<ScriptRunView> list, String sortBy, String sortDir) {
        boolean asc = "asc".equalsIgnoreCase(sortDir);
        String key = sortBy == null ? "timestamp" : sortBy.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        Comparator<String> text = Comparator.nullsLast(
                asc ? String.CASE_INSENSITIVE_ORDER : String.CASE_INSENSITIVE_ORDER.reversed());
        Comparator<ScriptRunView> cmp = switch (key) {
            case "conversation", "session", "session_id" -> Comparator.comparing(
                    (ScriptRunView r) -> r.conversationTitle() != null ? r.conversationTitle() : r.sessionId(), text);
            case "script", "script_name" -> Comparator.comparing(ScriptRunView::scriptName, text);
            case "interpreter" -> Comparator.comparing(ScriptRunView::interpreter, text);
            case "duration", "duration_ms" -> asc
                    ? Comparator.comparingLong(ScriptRunView::durationMs)
                    : Comparator.comparingLong(ScriptRunView::durationMs).reversed();
            case "status" -> Comparator.comparing(ScriptRunView::status, text);
            default -> Comparator.comparing(ScriptRunView::timestamp, text);
        };
        list.sort(cmp.thenComparing(ScriptRunView::id, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
    }

    private static ScriptRunSummary computeSummary(List<ScriptRunView> list, int registeredScriptsCount) {
        int passed = 0, failed = 0, cached = 0, timedOut = 0, aborted = 0;
        long totalDurationMs = 0L;
        Set<String> scripts = new LinkedHashSet<>();
        Set<String> conversations = new LinkedHashSet<>();
        for (ScriptRunView r : list) {
            String st = normalize(r.status());
            if ("cached".equals(st) || r.cached()) cached++;
            else if ("success".equals(st)) passed++;
            else if ("timed_out".equals(st)) timedOut++;
            else if ("aborted".equals(st)) aborted++;
            else failed++;
            totalDurationMs += Math.max(0L, r.durationMs());
            if (r.scriptName() != null && !r.scriptName().isBlank()) scripts.add(r.scriptName());
            if (r.sessionId() != null && !r.sessionId().isBlank()) conversations.add(r.sessionId());
        }
        return new ScriptRunSummary(
                list.size(), passed, failed, cached, timedOut, aborted,
                totalDurationMs, scripts.size(), conversations.size(), registeredScriptsCount);
    }

    private static ScriptRunFacets computeFacets(List<ScriptRunView> list) {
        Map<String, Integer> projectCounts = new LinkedHashMap<>();
        Map<String, String> projectNames = new LinkedHashMap<>();
        Map<String, Integer> scriptCounts = new LinkedHashMap<>();
        Map<String, Integer> interpCounts = new LinkedHashMap<>();
        Map<String, Integer> statusCounts = new LinkedHashMap<>();
        for (ScriptRunView r : list) {
            if (r.projectDirectory() != null && !r.projectDirectory().isBlank()) {
                projectCounts.merge(r.projectDirectory(), 1, Integer::sum);
                projectNames.putIfAbsent(r.projectDirectory(), r.projectName() != null ? r.projectName() : r.projectDirectory());
            }
            if (r.scriptName() != null && !r.scriptName().isBlank()) {
                scriptCounts.merge(r.scriptName(), 1, Integer::sum);
            }
            if (r.interpreter() != null && !r.interpreter().isBlank()) {
                interpCounts.merge(r.interpreter(), 1, Integer::sum);
            }
            if (r.status() != null && !r.status().isBlank()) {
                statusCounts.merge(r.status(), 1, Integer::sum);
            }
        }
        List<ProjectFacet> projects = projectCounts.entrySet().stream()
                .map(e -> new ProjectFacet(e.getKey(), projectNames.getOrDefault(e.getKey(), e.getKey()), e.getValue()))
                .sorted(Comparator.comparingInt(ProjectFacet::count).reversed())
                .toList();
        return new ScriptRunFacets(
                projects,
                toValueFacets(scriptCounts),
                toValueFacets(interpCounts),
                toValueFacets(statusCounts));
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
        return s != null && !"success".equals(s) && !"cached".equals(s);
    }

    private static void addIfValid(Set<Path> target, String candidate) {
        if (candidate == null || candidate.isBlank()) return;
        try {
            Path p = Path.of(candidate.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) target.add(p);
        } catch (Exception ignored) { }
    }

    private static long safeMtime(Path path) {
        try { return Files.getLastModifiedTime(path).toMillis(); } catch (IOException e) { return 0L; }
    }

    private static long safeSize(Path path) {
        try { return Files.size(path); } catch (IOException e) { return 0L; }
    }

    private static String extractPageText(JsonNode node) {
        if (node == null || !node.path("available").asBoolean(false)) return null;
        return node.path("text").asText(null);
    }

    private static Instant parseInstant(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try { return Instant.parse(iso.trim()); } catch (Exception ignored) { return null; }
    }

    private static String normalize(String s) {
        return (s == null || s.isBlank()) ? null : s.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean contains(String haystack, String needle) {
        return haystack != null && haystack.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static String asString(Object o) {
        return o == null ? null : Objects.toString(o, null);
    }

    private static int asInt(Object o, int fallback) {
        if (o instanceof Number n) return n.intValue();
        if (o == null) return fallback;
        try { return Integer.parseInt(o.toString().trim()); } catch (Exception e) { return fallback; }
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
                if (item != null) out.add(item.toString());
            }
            return List.copyOf(out);
        }
        return List.of();
    }

    private static final class ScriptStatsAcc {
        int total, passed, failed, cached;
        String lastRunAt, lastStatus;

        void record(ScriptRunView r) {
            total++;
            if (r.cached() || "cached".equalsIgnoreCase(r.status())) cached++;
            else if ("success".equalsIgnoreCase(r.status())) passed++;
            else failed++;
            if (r.timestamp() != null && (lastRunAt == null || r.timestamp().compareTo(lastRunAt) > 0)) {
                lastRunAt = r.timestamp();
                lastStatus = r.status();
            }
        }
    }

    private record CachedProjectRuns(long dirMtime, int fileCount, String newestName, List<Map<String, Object>> records) {}
    private record CachedJournalFile(long mtime, long size, List<ParsedJournalScriptRun> runs) {}
    private record ParsedJournalScriptRun(
            String invocationId,
            String sessionId,
            String timestamp,
            String scriptName,
            List<String> args,
            String description,
            String projectDirectory,
            boolean isError,
            long durationMs) {}

    public record SessionScriptCounts(int total, int failed, String latestTimestamp, String latestStatus) {}
    public record ProjectFacet(String projectDirectory, String projectName, int count) {}
    public record ValueFacet(String value, int count) {}

    public record ScriptRunFacets(
            List<ProjectFacet> projects,
            List<ValueFacet> scripts,
            List<ValueFacet> interpreters,
            List<ValueFacet> statuses
    ) {}

    public record ScriptRunSummary(
            int total,
            int passed,
            int failed,
            int cached,
            int timedOut,
            int aborted,
            long totalDurationMs,
            int uniqueScripts,
            int uniqueConversations,
            int registeredScriptsCount
    ) {}

    public record ScriptRunView(
            String id,
            String timestamp,
            String scriptName,
            String interpreter,
            String scope,
            String scriptFile,
            List<String> args,
            String description,
            String sessionId,
            String conversationTitle,
            boolean hasConversationDiffs,
            String projectDirectory,
            String projectName,
            String source,
            String commit,
            String commitShort,
            String branch,
            Integer exitCode,
            long durationMs,
            String status,
            boolean cached,
            Integer priorRuns,
            int outputChars,
            boolean outputTruncated,
            boolean hasOutput,
            String invocationId
    ) {}

    public record ScriptRunListResponse(
            List<ScriptRunView> runs,
            int total,
            ScriptRunSummary summary,
            ScriptRunFacets facets
    ) {}

    public record RegisteredScriptView(
            String name,
            String description,
            String interpreter,
            int timeoutSeconds,
            boolean cacheResults,
            String scope,
            String projectDirectory,
            String projectName,
            String scriptFile,
            String sourceCode,
            int runCount,
            int passedCount,
            int failedCount,
            int cachedCount,
            String lastRunAt,
            String lastStatus
    ) {}

    public record ScriptRunDetailView(
            ScriptRunView run,
            String output,
            String outputSource,
            RegisteredScriptView registeredScript
    ) {}
}
