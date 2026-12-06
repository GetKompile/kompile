/* Copyright 2026 Kompile Inc. Licensed under Apache-2.0. */
package ai.kompile.app.services.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.gc.DirectorySizeGcTarget;
import ai.kompile.cli.common.gc.GcConfig;
import ai.kompile.cli.common.gc.GcFiles;
import ai.kompile.cli.common.gc.GcOptions;
import ai.kompile.cli.common.gc.GcReport;
import ai.kompile.cli.common.gc.GcResult;
import ai.kompile.cli.common.gc.GcService;
import ai.kompile.cli.common.gc.GcTarget;
import ai.kompile.cli.common.gc.ManagedCacheCatalog;
import ai.kompile.cli.common.gc.SessionTmpGcTarget;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.logs.LogRetentionConfig;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Web harness service for inspecting disk space across every aspect of {@code ~/.kompile} and the
 * active project, browsing directory/file sizes, running all garbage-collection commands
 * ({@code report}, {@code run}, {@code purge}, {@code chats}, {@code compress}, {@code memory},
 * {@code drafts}), managing hot/pinned/archived conversations and per-session scratch, and
 * editing {@code gc-config.json} and {@code log-retention.json}.
 */
@Service
public class HarnessStorageWebService {

    private static final Pattern SAFE_SESSION_ID = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_.-]*");
    private static final Set<String> EXTRA_CLI_TARGETS = Set.of("search-index", "memory", "drafts");
    private static final Set<String> PURGE_ONLY_TARGETS = Set.of("trash", "journals");
    private static final List<String> DEFAULT_PURGE_TARGETS = List.of("journals", "search-index");
    private static final int MAX_LISTED_SESSIONS = 100;
    private static final int MAX_BROWSE_ENTRIES = 200;
    private static final int MAX_TOP_DIRECTORIES = 15;
    private static final int MAX_CACHE_ENTRIES = 25;
    private static final int CLI_GC_TIMEOUT_SECONDS = 120;

    @FunctionalInterface
    public interface CliGcRunner {
        CliGcOutcome run(List<String> cliArgs, Path workingDirectory) throws IOException;
    }

    public record CliGcOutcome(int exitCode, String output) { }

    private record TopEntry(String name, String relativePath, boolean isDir, long sizeBytes,
                            String categoryId, String gcTargetId) { }

    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final Path homeOverride;
    private final Path userHomeOverride;
    private final Path osTmpOverride;
    private final CliGcRunner cliGcRunner;

    public HarnessStorageWebService() {
        this(null, null, null, null);
    }

    public HarnessStorageWebService(Path homeOverride) {
        this(homeOverride, null, null, null);
    }

    public HarnessStorageWebService(Path homeOverride, CliGcRunner cliGcRunner) {
        this(homeOverride, null, null, cliGcRunner);
    }

    public HarnessStorageWebService(Path homeOverride, Path userHomeOverride, Path osTmpOverride,
                                    CliGcRunner cliGcRunner) {
        this.homeOverride = homeOverride;
        this.userHomeOverride = userHomeOverride;
        this.osTmpOverride = osTmpOverride;
        this.cliGcRunner = cliGcRunner != null ? cliGcRunner : HarnessStorageWebService::runViaCliLauncher;
    }

    private Path effectiveUserHome(Path home) {
        return ManagedCacheCatalog.resolveUserHome(home, userHomeOverride);
    }

    private Path effectiveOsTmp(Path home) {
        if (osTmpOverride != null) {
            return osTmpOverride.toAbsolutePath().normalize();
        }
        Path defaultHome = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        if (home.toAbsolutePath().normalize().equals(defaultHome)) {
            String raw = System.getProperty("java.io.tmpdir", "/tmp");
            if (raw != null && !raw.isBlank()) {
                Path candidate = Path.of(raw).toAbsolutePath().normalize();
                if (!candidate.startsWith(defaultHome)) {
                    return candidate;
                }
            }
            Path posixTmp = Path.of("/tmp").toAbsolutePath().normalize();
            if (Files.isDirectory(posixTmp)) {
                return posixTmp;
            }
        }
        return null;
    }

    public Path kompileHome() {
        return homeOverride != null
                ? homeOverride.toAbsolutePath().normalize()
                : KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
    }

    private File gcConfigFile(Path home) {
        return home.resolve("config").resolve("gc-config.json").toFile();
    }

    private File logRetentionFile(Path home) {
        return home.resolve("config").resolve("log-retention.json").toFile();
    }

    private Path conversationsDir(Path home) {
        return home.resolve("conversations");
    }

    private GcService createGcService() {
        return GcService.withDefaultTargets();
    }

    /**
     * Full disk overview: filesystem stats, exact non-double-counted {@code ~/.kompile} breakdown
     * by system aspect, cache breakdown, all GC targets dry-run report, hot conversations,
     * per-session scratch, archived trash, and retention configs.
     */
    public ObjectNode overview(String workingDirectory) throws IOException {
        Path home = kompileHome();
        Path workDir = resolveWorkingDirectory(workingDirectory);
        Path userHome = effectiveUserHome(home);
        Path osTmp = effectiveOsTmp(home);
        GcConfig config = GcConfig.load(gcConfigFile(home));
        LogRetentionConfig logRetention = LogRetentionConfig.load(logRetentionFile(home));
        GcService gcService = createGcService();
        GcOptions options = config.toOptions(home, workDir).toBuilder()
                .userHome(userHome)
                .build();
        GcReport report = gcService.report(options);

        List<TopEntry> homeEntries = scanTopLevelEntries(home);
        long kompileHomeBytes = homeEntries.stream().mapToLong(TopEntry::sizeBytes).sum();
        long projectKompileBytes = (workDir != null && !workDir.resolve(".kompile").equals(home))
                ? GcFiles.size(workDir.resolve(".kompile"))
                : 0L;

        ArrayNode sessionScratchNodes = listSessionScratch(conversationsDir(home));
        long sessionScratchTotalBytes = 0L;
        for (int i = 0; i < sessionScratchNodes.size(); i++) {
            sessionScratchTotalBytes += sessionScratchNodes.get(i).path("sizeBytes").asLong(0L);
        }

        ObjectNode managedCachesBundle = buildManagedCaches(home, userHome, workDir);
        long managedCachesTotalBytes = managedCachesBundle.path("totalBytes").asLong(0L);
        long externalCachesTotalBytes = managedCachesBundle.path("externalTotalBytes").asLong(0L);

        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        out.put("kompileHome", home.toString());
        if (workDir != null) {
            out.put("workingDirectory", workDir.toString());
        }
        out.put("generatedAt", Instant.now().toString());
        out.set("filesystem", filesystemStats(home));

        // Exact distinct disk usage of ~/.kompile (zero double-counting across overlapping GC targets)
        out.put("kompileHomeBytes", kompileHomeBytes);
        out.put("kompileHomeFormatted", GcReport.formatBytes(kompileHomeBytes));
        out.put("projectKompileBytes", projectKompileBytes);
        out.put("projectKompileFormatted", GcReport.formatBytes(projectKompileBytes));
        out.put("managedCachesTotalBytes", managedCachesTotalBytes);
        out.put("managedCachesTotalFormatted", GcReport.formatBytes(managedCachesTotalBytes));
        out.put("externalCachesTotalBytes", externalCachesTotalBytes);
        out.put("externalCachesTotalFormatted", GcReport.formatBytes(externalCachesTotalBytes));

        ArrayNode targetNodes = renderTargets(gcService, report);
        long extraScanned = appendExtraTargetSizes(targetNodes, home, workDir);
        long totalScanned = report.totalScannedBytes() + extraScanned;

        out.put("totalScannedBytes", totalScanned);
        out.put("totalScannedFormatted", GcReport.formatBytes(totalScanned));
        out.put("totalReclaimableBytes", report.totalReclaimedBytes());
        out.put("totalReclaimableFormatted", GcReport.formatBytes(report.totalReclaimedBytes()));
        out.put("hasFailures", report.hasFailures());
        out.set("categories", buildAspectCategories(homeEntries, kompileHomeBytes, sessionScratchTotalBytes));
        out.set("topDirectories", buildTopDirectories(homeEntries, kompileHomeBytes));
        out.set("cacheBreakdown", buildCacheBreakdown(home.resolve("cache")));
        ArrayNode managedHarnessesNode = buildManagedHarnessesBreakdown(home.resolve("harnesses"));
        long managedHarnessesTotalBytes = 0L;
        for (int i = 0; i < managedHarnessesNode.size(); i++) {
            managedHarnessesTotalBytes += managedHarnessesNode.get(i).path("sizeBytes").asLong(0L);
        }
        out.put("managedHarnessesTotalBytes", managedHarnessesTotalBytes);
        out.put("managedHarnessesTotalFormatted", GcReport.formatBytes(managedHarnessesTotalBytes));
        out.set("managedHarnesses", managedHarnessesNode);
        out.set("managedCaches", managedCachesBundle.path("entries"));
        out.set("tmpSummary", buildTmpSummary(home, osTmp, sessionScratchTotalBytes, sessionScratchNodes.size()));
        out.set("targets", targetNodes);
        out.set("config", serializeConfig(config, gcConfigFile(home)));
        out.set("logRetention", serializeLogRetention(logRetention, logRetentionFile(home)));
        out.set("hotSessions", listHotSessions(conversationsDir(home)));
        out.set("sessionScratch", sessionScratchNodes);
        out.set("archivedSessions", listArchivedSessions(conversationsDir(home)));
        return out;
    }

    /** Browse directory and file disk usage within ~/.kompile, external managed caches, or the active project. */
    public ObjectNode browse(String root, String relativePath, String workingDirectory) throws IOException {
        Path home = kompileHome();
        Path workDir = resolveWorkingDirectory(workingDirectory);
        Path userHome = effectiveUserHome(home);
        String rootKind = (root == null || root.isBlank()) ? "kompile-home" : root.trim().toLowerCase(Locale.ROOT);
        String rootLabelOverride = null;
        Path baseDir;
        switch (rootKind) {
            case "kompile-home", "home" -> {
                rootKind = "kompile-home";
                baseDir = home;
            }
            case "project-kompile" -> {
                if (workDir == null) {
                    throw new IllegalArgumentException("workingDirectory is required to browse project .kompile storage");
                }
                baseDir = workDir.resolve(".kompile").toAbsolutePath().normalize();
            }
            case "project" -> {
                if (workDir == null) {
                    throw new IllegalArgumentException("workingDirectory is required to browse project storage");
                }
                baseDir = workDir;
            }
            default -> {
                Optional<ManagedCacheCatalog.CacheSpec> extSpec = ManagedCacheCatalog.findById(
                        rootKind, home, userHome, workDir);
                if (extSpec.isPresent() && ManagedCacheCatalog.SCOPE_EXTERNAL.equals(extSpec.get().scope())) {
                    baseDir = extSpec.get().path().toAbsolutePath().normalize();
                    rootLabelOverride = "~/" + extSpec.get().name();
                } else {
                    throw new IllegalArgumentException(
                            "Unknown storage root '" + root + "'. Expected kompile-home, project-kompile, project, or an external cache id.");
                }
            }
        }

        String rel = normalizeRelativePath(relativePath);
        Path targetDir = rel.isEmpty() ? baseDir : baseDir.resolve(rel).normalize();
        if (!targetDir.startsWith(baseDir)) {
            throw new IllegalArgumentException("Path escapes storage root: " + relativePath);
        }
        if (Files.isSymbolicLink(targetDir)) {
            throw new IllegalArgumentException("Refusing to traverse symbolic link: " + relativePath);
        }

        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        out.put("root", rootKind);
        out.put("rootPath", baseDir.toString());
        out.put("relativePath", rel);
        out.put("exists", Files.isDirectory(targetDir, NOFOLLOW_LINKS));
        out.set("breadcrumbs", buildBreadcrumbs(rootKind, rel, rootLabelOverride));

        ArrayNode entriesNode = out.putArray("entries");
        if (!Files.isDirectory(targetDir, NOFOLLOW_LINKS)) {
            out.put("totalBytes", 0);
            out.put("totalFormatted", "0 B");
            out.put("entryCount", 0);
            out.put("truncated", false);
            return out;
        }

        Path convDir = conversationsDir(home);
        record BrowseEntry(String name, String relPath, boolean isDir, long sizeBytes,
                           int itemCount, long lastModifiedMillis, String gcTargetId,
                           String sessionId, boolean pinned, boolean canClearScratch, boolean canRestore) { }
        List<BrowseEntry> items = new ArrayList<>();
        long totalBytes = 0;

        List<Path> children;
        try (Stream<Path> stream = Files.list(targetDir)) {
            children = stream.filter(p -> !Files.isSymbolicLink(p)).toList();
        }

        Map<Path, Long> sizes = measureSizesConcurrently(children);
        for (Path child : children) {
            String name = child.getFileName().toString();
            String childRel = rel.isEmpty() ? name : rel + "/" + name;
            boolean isDir = Files.isDirectory(child, NOFOLLOW_LINKS);
            long size = sizes.getOrDefault(child, 0L);
            int count = isDir ? directChildCount(child) : 1;
            long mtime = lastModifiedMillis(child);
            String targetId = inferGcTargetId(rootKind, childRel);
            String sessionId = inferSessionId(rootKind, childRel);
            boolean pinned = sessionId != null
                    && Files.exists(convDir.resolve(sessionId + ".pinned"), NOFOLLOW_LINKS);
            boolean canClearScratch = "kompile-home".equals(rootKind)
                    && sessionId != null
                    && (childRel.equals("conversations/" + sessionId + "/tmp")
                        || (childRel.equals("conversations/" + sessionId)
                            && Files.isDirectory(child.resolve(SessionTmpPaths.DIR_NAME), NOFOLLOW_LINKS)
                            && GcFiles.size(child.resolve(SessionTmpPaths.DIR_NAME)) > 0));
            boolean canRestore = "kompile-home".equals(rootKind)
                    && sessionId != null
                    && childRel.equals("conversations/.trash/" + sessionId);
            totalBytes += size;
            items.add(new BrowseEntry(name, childRel, isDir, size, count, mtime,
                    targetId, sessionId, pinned, canClearScratch, canRestore));
        }

        items.sort(Comparator.comparingLong(BrowseEntry::sizeBytes).reversed()
                .thenComparing(BrowseEntry::name));

        out.put("totalBytes", totalBytes);
        out.put("totalFormatted", GcReport.formatBytes(totalBytes));
        out.put("entryCount", items.size());
        out.put("truncated", items.size() > MAX_BROWSE_ENTRIES);

        int limit = Math.min(items.size(), MAX_BROWSE_ENTRIES);
        for (int i = 0; i < limit; i++) {
            BrowseEntry item = items.get(i);
            ObjectNode node = entriesNode.addObject();
            node.put("name", item.name());
            node.put("relativePath", item.relPath());
            node.put("type", item.isDir() ? "dir" : "file");
            node.put("sizeBytes", item.sizeBytes());
            node.put("sizeFormatted", GcReport.formatBytes(item.sizeBytes()));
            double pct = totalBytes > 0 ? Math.round((item.sizeBytes() * 1000.0) / totalBytes) / 10.0 : 0.0;
            node.put("percentOfParent", pct);
            node.put("itemCount", item.itemCount());
            node.put("lastModified", item.lastModifiedMillis() > 0
                    ? Instant.ofEpochMilli(item.lastModifiedMillis()).toString() : "");
            if (item.gcTargetId() != null) {
                node.put("gcTargetId", item.gcTargetId());
            }
            if (item.sessionId() != null) {
                node.put("sessionId", item.sessionId());
                node.put("pinned", item.pinned());
            }
            node.put("canClearScratch", item.canClearScratch());
            node.put("canRestore", item.canRestore());
        }
        return out;
    }

    /** Dry-run preview or real execution of GC targets (backward-compatible overload defaulting to action="run"). */
    public ObjectNode executeGc(
            List<String> targets,
            boolean apply,
            boolean confirmIrreversible,
            Long chatMaxAgeDays,
            Long trashGraceDays,
            String explicitSessionTmpId,
            String workingDirectory) throws IOException {
        return executeGc("run", targets, apply, confirmIrreversible, chatMaxAgeDays,
                trashGraceDays, explicitSessionTmpId, workingDirectory);
    }

    /**
     * Dry-run preview or real execution of any {@code kompile gc} / {@code /gc} action:
     * {@code report}, {@code run}, {@code purge}, {@code chats}, {@code compress},
     * {@code memory}, or {@code drafts}.
     */
    public ObjectNode executeGc(
            String action,
            List<String> targets,
            boolean apply,
            boolean confirmIrreversible,
            Long chatMaxAgeDays,
            Long trashGraceDays,
            String explicitSessionTmpId,
            String workingDirectory) throws IOException {
        Path home = kompileHome();
        Path workDir = resolveWorkingDirectory(workingDirectory);
        GcConfig config = GcConfig.load(gcConfigFile(home));
        GcService gcService = createGcService();

        String normalizedAction = normalizeAction(action);
        List<String> requested = resolveActionTargets(normalizedAction, sanitizeTargets(targets));
        boolean effectiveApply = !"report".equals(normalizedAction) && apply;

        List<String> coreTargetIds = new ArrayList<>();
        List<String> extraTargetIds = new ArrayList<>();
        for (String id : requested) {
            if (EXTRA_CLI_TARGETS.contains(id)) {
                extraTargetIds.add(id);
            } else {
                coreTargetIds.add(id);
            }
        }

        if ("run".equals(normalizedAction) && !confirmIrreversible) {
            List<String> purgeRequested = coreTargetIds.stream().filter(PURGE_ONLY_TARGETS::contains).toList();
            if (!purgeRequested.isEmpty() && effectiveApply) {
                throw new IllegalArgumentException(
                        "Purge targets (" + String.join(", ", purgeRequested)
                                + ") permanently delete data. Use action=purge with confirmIrreversible=true.");
            }
        }

        boolean runCore = "report".equals(normalizedAction) || requested.isEmpty() || !coreTargetIds.isEmpty();
        List<GcTarget> resolvedTargets = "report".equals(normalizedAction)
                ? gcService.targets()
                : (runCore ? resolveTargets(gcService, coreTargetIds) : List.of());

        if (effectiveApply) {
            List<String> irreversible = new ArrayList<>(resolvedTargets.stream()
                    .filter(t -> !t.reversible())
                    .map(GcTarget::id)
                    .toList());
            if (extraTargetIds.contains("drafts")) {
                irreversible.add("drafts");
            }
            if (!irreversible.isEmpty() && !confirmIrreversible) {
                throw new IllegalArgumentException(
                        "Irreversible GC targets selected (" + String.join(", ", irreversible)
                                + "). Pass confirmIrreversible=true to confirm permanent deletion.");
            }
        }

        GcOptions.GcOptionsBuilder builder = config.toOptions(home, workDir).toBuilder()
                .userHome(effectiveUserHome(home));
        if (chatMaxAgeDays != null) {
            requireNonNegative("olderThanDays", chatMaxAgeDays);
            builder.chatMaxAgeDays(chatMaxAgeDays);
        }
        if (trashGraceDays != null) {
            if (trashGraceDays < 1) {
                throw new IllegalArgumentException("trashGraceDays must be at least 1");
            }
            builder.trashGraceDays(trashGraceDays);
        }
        if (explicitSessionTmpId != null && !explicitSessionTmpId.isBlank()) {
            validateSessionId(explicitSessionTmpId);
            builder.explicitSessionTmpId(explicitSessionTmpId.trim());
        }

        boolean dryRun = !effectiveApply;
        GcReport report = "report".equals(normalizedAction)
                ? gcService.report(builder.build())
                : (runCore
                    ? gcService.run(coreTargetIds, builder.build(), dryRun)
                    : new GcReport(dryRun, List.of()));

        StringBuilder rendered = new StringBuilder();
        if (runCore) {
            rendered.append(report.render());
        }
        boolean hasFailures = report.hasFailures();
        ArrayNode resultNodes = renderTargets(gcService, report);
        long totalScanned = report.totalScannedBytes();
        long totalReclaimed = report.totalReclaimedBytes();

        if (!extraTargetIds.isEmpty()) {
            Map<String, Long> beforeSizes = new LinkedHashMap<>();
            for (String extraId : extraTargetIds) {
                beforeSizes.put(extraId, extraTargetSize(extraId, home, workDir));
            }
            List<String> cliArgs = buildCliArgsForExtras(normalizedAction, extraTargetIds, effectiveApply);
            CliGcOutcome outcome = cliGcRunner.run(cliArgs, workDir);
            if (!rendered.isEmpty()) {
                rendered.append('\n');
            }
            if (outcome.output() != null) {
                rendered.append(outcome.output());
            }
            if (outcome.exitCode() != 0) {
                hasFailures = true;
            }
            for (String extraId : extraTargetIds) {
                long before = beforeSizes.getOrDefault(extraId, 0L);
                long after = effectiveApply ? extraTargetSize(extraId, home, workDir) : before;
                long reclaimed = effectiveApply ? Math.max(0L, before - after) : 0L;
                totalScanned += before;
                totalReclaimed += reclaimed;

                ObjectNode extraNode = resultNodes.addObject();
                extraNode.put("id", extraId);
                extraNode.put("description", extraTargetDescription(extraId));
                extraNode.put("category", categoryForTarget(extraId));
                extraNode.put("reversible", !"drafts".equals(extraId));
                extraNode.put("defaultSelected", false);
                extraNode.put("reportOnly", false);
                extraNode.put("purgeTarget", false);
                extraNode.put("cliDelegated", true);
                extraNode.put("dryRun", dryRun);
                extraNode.put("scannedBytes", before);
                extraNode.put("scannedFormatted", GcReport.formatBytes(before));
                extraNode.put("reclaimedBytes", reclaimed);
                extraNode.put("reclaimedFormatted", GcReport.formatBytes(reclaimed));
                extraNode.put("items", effectiveApply && outcome.exitCode() == 0 ? 1 : 0);
                extraNode.put("failed", outcome.exitCode() != 0);
                ArrayNode notes = extraNode.putArray("notes");
                if (outcome.output() != null && !outcome.output().isBlank()) {
                    notes.add(outcome.output().trim());
                }
                ArrayNode failures = extraNode.putArray("failures");
                if (outcome.exitCode() != 0) {
                    failures.add("kompile gc exited with code " + outcome.exitCode());
                }
            }
        }

        ObjectNode out = mapper.createObjectNode();
        out.put("ok", !hasFailures);
        out.put("action", normalizedAction);
        out.put("cliCommand", formatCliCommand(normalizedAction, requested, effectiveApply,
                chatMaxAgeDays, trashGraceDays, explicitSessionTmpId));
        out.put("dryRun", dryRun);
        out.put("applied", !dryRun);
        out.put("totalScannedBytes", totalScanned);
        out.put("totalScannedFormatted", GcReport.formatBytes(totalScanned));
        out.put("totalReclaimedBytes", totalReclaimed);
        out.put("totalReclaimedFormatted", GcReport.formatBytes(totalReclaimed));
        out.put("hasFailures", hasFailures);
        out.put("renderedText", rendered.toString());
        out.set("results", resultNodes);
        out.set("filesystem", filesystemStats(home));
        return out;
    }

    /** Load gc-config.json and log-retention.json. */
    public ObjectNode getConfig() {
        Path home = kompileHome();
        File gcFile = gcConfigFile(home);
        File logFile = logRetentionFile(home);
        GcConfig config = GcConfig.load(gcFile);
        LogRetentionConfig logRetention = LogRetentionConfig.load(logFile);
        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        out.set("config", serializeConfig(config, gcFile));
        out.set("logRetention", serializeLogRetention(logRetention, logFile));
        return out;
    }

    /** Validate and persist gc-config.json updates. */
    public ObjectNode updateConfig(
            Long chatMaxAgeDays,
            Long chatMaxTotalMb,
            Integer chatMaxPerSource,
            Long trashGraceDays,
            Long sessionTmpMaxIdleDays,
            Long processOutputMaxIdleDays,
            Long auxMaxAgeDays,
            Integer memoryBackupsKeep,
            Integer libBackupsKeep,
            Boolean autoArchiveAtStartup,
            Boolean resetDefaults) {
        Path home = kompileHome();
        File file = gcConfigFile(home);
        GcConfig config = Boolean.TRUE.equals(resetDefaults) ? new GcConfig() : GcConfig.load(file);

        if (chatMaxAgeDays != null) {
            requireNonNegative("chatMaxAgeDays", chatMaxAgeDays);
            config.chatMaxAgeDays = chatMaxAgeDays;
        }
        if (chatMaxTotalMb != null) {
            requireNonNegative("chatMaxTotalMb", chatMaxTotalMb);
            config.chatMaxTotalMb = chatMaxTotalMb;
        }
        if (chatMaxPerSource != null) {
            requireNonNegative("chatMaxPerSource", chatMaxPerSource);
            config.chatMaxPerSource = chatMaxPerSource;
        }
        if (trashGraceDays != null) {
            if (trashGraceDays < 1) {
                throw new IllegalArgumentException("trashGraceDays must be at least 1");
            }
            config.trashGraceDays = trashGraceDays;
        }
        if (sessionTmpMaxIdleDays != null) {
            requireNonNegative("sessionTmpMaxIdleDays", sessionTmpMaxIdleDays);
            config.sessionTmpMaxIdleDays = sessionTmpMaxIdleDays;
        }
        if (processOutputMaxIdleDays != null) {
            requireNonNegative("processOutputMaxIdleDays", processOutputMaxIdleDays);
            config.processOutputMaxIdleDays = processOutputMaxIdleDays;
        }
        if (auxMaxAgeDays != null) {
            requireNonNegative("auxMaxAgeDays", auxMaxAgeDays);
            config.auxMaxAgeDays = auxMaxAgeDays;
        }
        if (memoryBackupsKeep != null) {
            requireNonNegative("memoryBackupsKeep", memoryBackupsKeep);
            config.memoryBackupsKeep = memoryBackupsKeep;
        }
        if (libBackupsKeep != null) {
            requireNonNegative("libBackupsKeep", libBackupsKeep);
            config.libBackupsKeep = libBackupsKeep;
        }
        if (autoArchiveAtStartup != null) {
            config.autoArchiveAtStartup = autoArchiveAtStartup;
        }

        config.save(file);

        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        out.set("config", serializeConfig(config, file));
        return out;
    }

    /** Validate and persist log-retention.json updates. */
    public ObjectNode updateLogRetention(
            Long maxAgeDays,
            Long maxTotalMb,
            Integer maxFilesPerAgent,
            Boolean archiveEnabled,
            Long coldRetentionDays,
            Boolean resetDefaults) {
        Path home = kompileHome();
        File file = logRetentionFile(home);
        LogRetentionConfig cfg = Boolean.TRUE.equals(resetDefaults)
                ? new LogRetentionConfig()
                : LogRetentionConfig.load(file);

        if (maxAgeDays != null) {
            requireNonNegative("maxAgeDays", maxAgeDays);
            cfg.maxAgeDays = maxAgeDays;
        }
        if (maxTotalMb != null) {
            requireNonNegative("maxTotalMb", maxTotalMb);
            cfg.maxTotalMb = maxTotalMb;
        }
        if (maxFilesPerAgent != null) {
            requireNonNegative("maxFilesPerAgent", maxFilesPerAgent);
            cfg.maxFilesPerAgent = maxFilesPerAgent;
        }
        if (archiveEnabled != null) {
            cfg.archiveEnabled = archiveEnabled;
        }
        if (coldRetentionDays != null) {
            requireNonNegative("coldRetentionDays", coldRetentionDays);
            cfg.coldRetentionDays = coldRetentionDays;
        }

        cfg.save(file);

        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        out.set("logRetention", serializeLogRetention(cfg, file));
        return out;
    }

    /** Pin or unpin a conversation so GC archive/purge leaves it intact. */
    public ObjectNode pinSession(String sessionId, boolean pinned) throws IOException {
        String id = validateSessionId(sessionId);
        Path convDir = conversationsDir(kompileHome());
        Files.createDirectories(convDir);
        ChatTranscriptRetention.setPinned(convDir.toFile(), id, pinned);
        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        out.put("sessionId", id);
        out.put("pinned", pinned);
        return out;
    }

    /** Restore an archived conversation from .trash back into the hot conversations directory. */
    public ObjectNode restoreSession(String sessionId) throws IOException {
        String id = validateSessionId(sessionId);
        Path convDir = conversationsDir(kompileHome());
        ChatTranscriptRetention.restore(convDir.toFile(), id);
        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        out.put("sessionId", id);
        out.put("restored", true);
        return out;
    }

    /** Delete one conversation's tmp/ scratch directory immediately. */
    public ObjectNode cleanSessionTmp(String sessionId) throws IOException {
        String id = validateSessionId(sessionId);
        Path home = kompileHome();
        GcOptions options = GcConfig.load(gcConfigFile(home))
                .toOptions(home, null)
                .toBuilder()
                .explicitSessionTmpId(id)
                .build();
        GcResult result = new SessionTmpGcTarget().run(options, false);
        ObjectNode out = mapper.createObjectNode();
        out.put("ok", !result.failed());
        out.put("sessionId", id);
        out.put("scannedBytes", result.scannedBytes());
        out.put("reclaimedBytes", result.reclaimedBytes());
        out.put("reclaimedFormatted", GcReport.formatBytes(result.reclaimedBytes()));
        out.put("items", result.items());
        ArrayNode notes = out.putArray("notes");
        result.notes().forEach(notes::add);
        ArrayNode failures = out.putArray("failures");
        result.failures().forEach(failures::add);
        return out;
    }

    /** Explicitly clear a managed cache (or one subdirectory inside it) after confirmation. */
    public ObjectNode clearCache(String cacheId, String subpath, boolean confirmIrreversible,
                                 String workingDirectory) throws IOException {
        if (!confirmIrreversible) {
            throw new IllegalArgumentException(
                    "Clearing cache '" + cacheId + "' deletes cached artifacts. Pass confirmIrreversible=true to confirm.");
        }
        Path home = kompileHome();
        Path workDir = resolveWorkingDirectory(workingDirectory);
        Path userHome = effectiveUserHome(home);
        ManagedCacheCatalog.CacheSpec spec = ManagedCacheCatalog.findById(cacheId, home, userHome, workDir)
                .orElseThrow(() -> new IllegalArgumentException("Unknown managed cache: " + cacheId));
        ManagedCacheCatalog.ClearOutcome outcome = ManagedCacheCatalog.clearCache(spec, subpath, false);

        ObjectNode out = mapper.createObjectNode();
        out.put("ok", outcome.failures().isEmpty());
        out.put("cacheId", spec.id());
        if (subpath != null && !subpath.isBlank()) {
            out.put("subpath", subpath.trim());
        }
        out.put("label", spec.label());
        out.put("path", spec.path().toString());
        out.put("reclaimedBytes", outcome.reclaimedBytes());
        out.put("reclaimedFormatted", GcReport.formatBytes(outcome.reclaimedBytes()));
        out.put("items", outcome.itemsRemoved());
        ArrayNode failures = out.putArray("failures");
        outcome.failures().forEach(failures::add);
        out.set("filesystem", filesystemStats(home));
        return out;
    }

    /** Explicitly clear Kompile/subprocess temp leftovers found in the OS temp directory. */
    public ObjectNode clearSystemTmp(boolean confirmIrreversible) throws IOException {
        if (!confirmIrreversible) {
            throw new IllegalArgumentException(
                    "Clearing system tmp leftovers permanently removes files. Pass confirmIrreversible=true to confirm.");
        }
        Path home = kompileHome();
        Path osTmp = effectiveOsTmp(home);
        ManagedCacheCatalog.ClearOutcome outcome = osTmp == null
                ? new ManagedCacheCatalog.ClearOutcome(0L, 0, List.of())
                : ManagedCacheCatalog.clearSystemTmpEntries(osTmp, java.time.Duration.ZERO, false);

        ObjectNode out = mapper.createObjectNode();
        out.put("ok", outcome.failures().isEmpty());
        out.put("tmpDir", osTmp != null ? osTmp.toString() : "");
        out.put("reclaimedBytes", outcome.reclaimedBytes());
        out.put("reclaimedFormatted", GcReport.formatBytes(outcome.reclaimedBytes()));
        out.put("items", outcome.itemsRemoved());
        ArrayNode failures = out.putArray("failures");
        outcome.failures().forEach(failures::add);
        out.set("filesystem", filesystemStats(home));
        return out;
    }

    private List<TopEntry> scanTopLevelEntries(Path home) {
        if (!Files.isDirectory(home, NOFOLLOW_LINKS)) {
            return List.of();
        }
        List<Path> children;
        try (Stream<Path> stream = Files.list(home)) {
            children = stream.filter(p -> !Files.isSymbolicLink(p)).toList();
        } catch (IOException e) {
            return List.of();
        }
        Map<Path, Long> sizes = measureSizesConcurrently(children);
        List<TopEntry> entries = new ArrayList<>(children.size());
        for (Path child : children) {
            String name = child.getFileName().toString();
            boolean isDir = Files.isDirectory(child, NOFOLLOW_LINKS);
            long bytes = sizes.getOrDefault(child, 0L);
            entries.add(new TopEntry(name, name, isDir, bytes,
                    aspectCategoryForHomeEntry(name), inferGcTargetId("kompile-home", name)));
        }
        entries.sort(Comparator.comparingLong(TopEntry::sizeBytes).reversed()
                .thenComparing(TopEntry::name));
        return entries;
    }

    private Map<Path, Long> measureSizesConcurrently(List<Path> paths) {
        Map<Path, Long> result = new LinkedHashMap<>();
        if (paths.isEmpty()) {
            return result;
        }
        if (paths.size() <= 4) {
            for (Path p : paths) {
                result.put(p, safeSize(p));
            }
            return result;
        }
        int threads = Math.min(4, paths.size());
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "kompile-storage-size");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<Long>> futures = new ArrayList<>(paths.size());
            for (Path p : paths) {
                Callable<Long> task = () -> safeSize(p);
                futures.add(pool.submit(task));
            }
            for (int i = 0; i < paths.size(); i++) {
                try {
                    result.put(paths.get(i), futures.get(i).get());
                } catch (Exception e) {
                    result.put(paths.get(i), 0L);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return result;
    }

    private ObjectNode filesystemStats(Path home) {
        ObjectNode fs = mapper.createObjectNode();
        try {
            Path probe = Files.exists(home) ? home : home.getParent();
            while (probe != null && !Files.exists(probe)) {
                probe = probe.getParent();
            }
            if (probe != null) {
                FileStore store = Files.getFileStore(probe);
                long total = store.getTotalSpace();
                long usable = store.getUsableSpace();
                long used = Math.max(0L, total - usable);
                double usedPct = total > 0 ? Math.round((used * 1000.0) / total) / 10.0 : 0.0;
                fs.put("available", true);
                fs.put("name", store.name());
                fs.put("type", store.type());
                fs.put("totalBytes", total);
                fs.put("totalFormatted", GcReport.formatBytes(total));
                fs.put("usableBytes", usable);
                fs.put("usableFormatted", GcReport.formatBytes(usable));
                fs.put("usedBytes", used);
                fs.put("usedFormatted", GcReport.formatBytes(used));
                fs.put("usedPercent", usedPct);
                return fs;
            }
        } catch (IOException ignored) {
            // Fall through to unavailable block
        }
        fs.put("available", false);
        fs.put("totalBytes", 0);
        fs.put("totalFormatted", "0 B");
        fs.put("usableBytes", 0);
        fs.put("usableFormatted", "0 B");
        fs.put("usedBytes", 0);
        fs.put("usedFormatted", "0 B");
        fs.put("usedPercent", 0.0);
        return fs;
    }

    private ArrayNode renderTargets(GcService gcService, GcReport report) {
        Map<String, GcTarget> meta = new LinkedHashMap<>();
        for (GcTarget t : gcService.targets()) {
            meta.put(t.id(), t);
        }
        ArrayNode arr = mapper.createArrayNode();
        for (GcResult r : report.results()) {
            GcTarget t = meta.get(r.targetId());
            ObjectNode node = arr.addObject();
            node.put("id", r.targetId());
            node.put("description", t != null ? t.description() : r.targetId());
            node.put("category", categoryForTarget(r.targetId()));
            node.put("reversible", t == null || t.reversible());
            node.put("defaultSelected", t != null && t.defaultSelected());
            node.put("reportOnly", t instanceof DirectorySizeGcTarget);
            node.put("purgeTarget", PURGE_ONLY_TARGETS.contains(r.targetId()));
            node.put("cliDelegated", false);
            node.put("dryRun", r.dryRun());
            node.put("scannedBytes", r.scannedBytes());
            node.put("scannedFormatted", GcReport.formatBytes(r.scannedBytes()));
            node.put("reclaimedBytes", r.reclaimedBytes());
            node.put("reclaimedFormatted", GcReport.formatBytes(r.reclaimedBytes()));
            node.put("items", r.items());
            node.put("failed", r.failed());
            ArrayNode notes = node.putArray("notes");
            r.notes().forEach(notes::add);
            ArrayNode failures = node.putArray("failures");
            r.failures().forEach(failures::add);
        }
        return arr;
    }

    private ObjectNode serializeConfig(GcConfig config, File file) {
        ObjectNode node = mapper.createObjectNode();
        node.put("configPath", file.getAbsolutePath());
        node.put("exists", file.isFile());
        node.put("chatMaxAgeDays", config.chatMaxAgeDays);
        node.put("chatMaxTotalMb", config.chatMaxTotalMb);
        node.put("chatMaxPerSource", config.chatMaxPerSource);
        node.put("trashGraceDays", config.trashGraceDays);
        node.put("sessionTmpMaxIdleDays", config.sessionTmpMaxIdleDays);
        node.put("processOutputMaxIdleDays", config.processOutputMaxIdleDays);
        node.put("auxMaxAgeDays", config.auxMaxAgeDays);
        node.put("memoryBackupsKeep", config.memoryBackupsKeep);
        node.put("libBackupsKeep", config.libBackupsKeep);
        node.put("autoArchiveAtStartup", config.autoArchiveAtStartup);
        return node;
    }

    private ObjectNode serializeLogRetention(LogRetentionConfig cfg, File file) {
        ObjectNode node = mapper.createObjectNode();
        node.put("configPath", file.getAbsolutePath());
        node.put("exists", file.isFile());
        node.put("maxAgeDays", cfg.maxAgeDays);
        node.put("maxTotalMb", cfg.maxTotalMb);
        node.put("maxFilesPerAgent", cfg.maxFilesPerAgent);
        node.put("archiveEnabled", cfg.archiveEnabled);
        node.put("coldRetentionDays", cfg.coldRetentionDays);
        return node;
    }

    private ArrayNode listHotSessions(Path convDir) {
        ArrayNode arr = mapper.createArrayNode();
        if (!Files.isDirectory(convDir, NOFOLLOW_LINKS)) {
            return arr;
        }
        record HotEntry(String sessionId, String title, long sizeBytes, long scratchBytes,
                        long lastModifiedMillis, boolean pinned, boolean protectedSession) { }
        Map<String, List<Path>> bySession = new LinkedHashMap<>();
        try (Stream<Path> stream = Files.list(convDir)) {
            for (Path child : stream.toList()) {
                if (Files.isSymbolicLink(child)) continue;
                String name = child.getFileName().toString();
                if (name.startsWith(".") || name.equals("tool-calls") || name.equals("index.properties")) continue;
                String id = extractHotSessionId(name, Files.isDirectory(child, NOFOLLOW_LINKS));
                if (id == null) continue;
                bySession.computeIfAbsent(id, k -> new ArrayList<>()).add(child);
            }
        } catch (IOException ignored) {
            return arr;
        }

        List<HotEntry> entries = new ArrayList<>(bySession.size());
        for (Map.Entry<String, List<Path>> e : bySession.entrySet()) {
            String id = e.getKey();
            long size = 0L;
            long scratch = 0L;
            long mtime = 0L;
            for (Path p : e.getValue()) {
                boolean isDir = Files.isDirectory(p, NOFOLLOW_LINKS);
                size += safeSize(p);
                mtime = Math.max(mtime, lastModifiedMillis(p));
                if (isDir) {
                    Path tmp = p.resolve(SessionTmpPaths.DIR_NAME);
                    if (Files.isDirectory(tmp, NOFOLLOW_LINKS)) {
                        scratch += safeSize(tmp);
                    }
                }
            }
            if (size <= 0) continue;
            boolean pinned = Files.exists(convDir.resolve(id + ".pinned"), NOFOLLOW_LINKS);
            boolean isProtected = pinned;
            if (!isProtected) {
                try {
                    isProtected = ChatTranscriptRetention.protectedFromCleanup(convDir.toFile(), id);
                } catch (IOException ignored) {
                    // Best effort
                }
            }
            String title = readSessionTitleHint(convDir, id);
            entries.add(new HotEntry(id, title, size, scratch, mtime, pinned, isProtected));
        }

        entries.sort(Comparator.comparingLong(HotEntry::sizeBytes).reversed()
                .thenComparing(HotEntry::sessionId));
        int limit = Math.min(entries.size(), MAX_LISTED_SESSIONS);
        for (int i = 0; i < limit; i++) {
            HotEntry e = entries.get(i);
            ObjectNode node = arr.addObject();
            node.put("sessionId", e.sessionId());
            if (e.title() != null && !e.title().isBlank()) {
                node.put("title", e.title());
            }
            node.put("sizeBytes", e.sizeBytes());
            node.put("sizeFormatted", GcReport.formatBytes(e.sizeBytes()));
            node.put("scratchBytes", e.scratchBytes());
            node.put("scratchFormatted", GcReport.formatBytes(e.scratchBytes()));
            node.put("lastModified", e.lastModifiedMillis() > 0
                    ? Instant.ofEpochMilli(e.lastModifiedMillis()).toString() : "");
            node.put("pinned", e.pinned());
            node.put("protected", e.protectedSession());
        }
        return arr;
    }

    private static String extractHotSessionId(String name, boolean isDir) {
        if (isDir) {
            return SAFE_SESSION_ID.matcher(name).matches() ? name : null;
        }
        int dot = name.indexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        return SAFE_SESSION_ID.matcher(stem).matches() ? stem : null;
    }

    private static String readSessionTitleHint(Path convDir, String sessionId) {
        Path txt = convDir.resolve(sessionId + ".txt");
        if (!Files.isRegularFile(txt, NOFOLLOW_LINKS)) {
            return null;
        }
        try (BufferedReader reader = Files.newBufferedReader(txt, StandardCharsets.UTF_8)) {
            for (int i = 0; i < 6; i++) {
                String line = reader.readLine();
                if (line == null) break;
                if (line.startsWith("[title] ")) {
                    String title = line.substring("[title] ".length()).trim();
                    if (!title.isEmpty()) return title;
                }
            }
        } catch (IOException ignored) {
            // Optional hint only
        }
        return null;
    }

    private ArrayNode listSessionScratch(Path convDir) {
        ArrayNode arr = mapper.createArrayNode();
        if (!Files.isDirectory(convDir, NOFOLLOW_LINKS)) {
            return arr;
        }
        record ScratchEntry(String sessionId, long sizeBytes, long lastModifiedMillis, boolean protectedSession) { }
        List<ScratchEntry> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(convDir)) {
            for (Path child : stream.toList()) {
                if (!Files.isDirectory(child, NOFOLLOW_LINKS)) continue;
                String id = child.getFileName().toString();
                if (id.startsWith(".") || !SAFE_SESSION_ID.matcher(id).matches()) continue;
                Path tmpDir = child.resolve(SessionTmpPaths.DIR_NAME);
                if (!Files.isDirectory(tmpDir, NOFOLLOW_LINKS)) continue;
                long size = safeSize(tmpDir);
                if (size <= 0) continue;
                long mtime = lastModifiedMillis(tmpDir);
                boolean isProtected = false;
                try {
                    isProtected = ChatTranscriptRetention.protectedFromCleanup(convDir.toFile(), id);
                } catch (IOException ignored) {
                    // Best effort
                }
                entries.add(new ScratchEntry(id, size, mtime, isProtected));
            }
        } catch (IOException ignored) {
            return arr;
        }
        entries.sort(Comparator.comparingLong(ScratchEntry::sizeBytes).reversed());
        int limit = Math.min(entries.size(), MAX_LISTED_SESSIONS);
        for (int i = 0; i < limit; i++) {
            ScratchEntry e = entries.get(i);
            ObjectNode node = arr.addObject();
            node.put("sessionId", e.sessionId());
            node.put("sizeBytes", e.sizeBytes());
            node.put("sizeFormatted", GcReport.formatBytes(e.sizeBytes()));
            node.put("lastModified", e.lastModifiedMillis() > 0
                    ? Instant.ofEpochMilli(e.lastModifiedMillis()).toString() : "");
            node.put("protected", e.protectedSession());
        }
        return arr;
    }

    private ArrayNode listArchivedSessions(Path convDir) {
        ArrayNode arr = mapper.createArrayNode();
        Path trashDir = convDir.resolve(".trash");
        if (!Files.isDirectory(trashDir, NOFOLLOW_LINKS)) {
            return arr;
        }
        record TrashEntry(String sessionId, long sizeBytes, int archiveCount, boolean packed,
                          boolean pinned, long latestMillis) { }
        List<TrashEntry> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(trashDir)) {
            for (Path sessionDir : stream.toList()) {
                if (!Files.isDirectory(sessionDir, NOFOLLOW_LINKS)) continue;
                String id = sessionDir.getFileName().toString();
                if (!SAFE_SESSION_ID.matcher(id).matches()) continue;
                long size = safeSize(sessionDir);
                int count = 0;
                boolean packed = false;
                long latest = 0;
                try (Stream<Path> archives = Files.list(sessionDir)) {
                    for (Path archiveDir : archives.toList()) {
                        if (!Files.isDirectory(archiveDir, NOFOLLOW_LINKS)) continue;
                        count++;
                        if (Files.isRegularFile(archiveDir.resolve("files.tar.gz"), NOFOLLOW_LINKS)) {
                            packed = true;
                        }
                        latest = Math.max(latest, lastModifiedMillis(archiveDir));
                    }
                } catch (IOException ignored) {
                    // Ignore unreadable subdir
                }
                if (count == 0 && size == 0) continue;
                boolean pinned = Files.exists(convDir.resolve(id + ".pinned"), NOFOLLOW_LINKS);
                entries.add(new TrashEntry(id, size, count, packed, pinned, latest));
            }
        } catch (IOException ignored) {
            return arr;
        }
        entries.sort(Comparator.comparingLong(TrashEntry::sizeBytes).reversed());
        int limit = Math.min(entries.size(), MAX_LISTED_SESSIONS);
        for (int i = 0; i < limit; i++) {
            TrashEntry e = entries.get(i);
            ObjectNode node = arr.addObject();
            node.put("sessionId", e.sessionId());
            node.put("sizeBytes", e.sizeBytes());
            node.put("sizeFormatted", GcReport.formatBytes(e.sizeBytes()));
            node.put("archiveCount", e.archiveCount());
            node.put("packed", e.packed());
            node.put("pinned", e.pinned());
            node.put("latestArchivedAt", e.latestMillis() > 0
                    ? Instant.ofEpochMilli(e.latestMillis()).toString() : "");
        }
        return arr;
    }

    private long appendExtraTargetSizes(ArrayNode targets, Path home, Path workDir) {
        long extraTotal = 0;
        for (String extraId : List.of("search-index", "memory", "drafts")) {
            long bytes = extraTargetSize(extraId, home, workDir);
            extraTotal += bytes;
            ObjectNode node = targets.addObject();
            node.put("id", extraId);
            node.put("description", extraTargetDescription(extraId));
            node.put("category", categoryForTarget(extraId));
            node.put("reversible", !"drafts".equals(extraId));
            node.put("defaultSelected", false);
            node.put("reportOnly", false);
            node.put("purgeTarget", false);
            node.put("cliDelegated", true);
            node.put("dryRun", true);
            node.put("scannedBytes", bytes);
            node.put("scannedFormatted", GcReport.formatBytes(bytes));
            node.put("reclaimedBytes", 0);
            node.put("reclaimedFormatted", "0 B");
            node.put("items", 0);
            node.put("failed", false);
            ArrayNode notes = node.putArray("notes");
            notes.add("CLI-owned target — select and run Preview or Clean to compute exact savings");
            node.putArray("failures");
        }
        return extraTotal;
    }

    private long extraTargetSize(String id, Path home, Path workDir) {
        return switch (id) {
            case "search-index" -> safeFileSize(conversationsDir(home).resolve(".search-index.db"));
            case "memory" -> {
                long size = safeSize(home.resolve("memory"));
                if (workDir != null) {
                    size += safeSize(workDir.resolve(".kompile").resolve("memory"));
                }
                yield size;
            }
            case "drafts" -> workDir != null
                    ? safeSize(workDir.resolve(".kompile").resolve("drafts.git"))
                    : 0L;
            default -> 0L;
        };
    }

    private static String extraTargetDescription(String id) {
        return switch (id) {
            case "search-index" -> "Compact SQLite conversation search index (.search-index.db)";
            case "memory" -> "Deduplicate and compact global/project memory files";
            case "drafts" -> "Prune and pack project draft git repository (.kompile/drafts.git)";
            default -> id;
        };
    }

    private ArrayNode buildAspectCategories(List<TopEntry> homeEntries, long totalBytes,
                                            long nestedSessionScratchBytes) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("models-runtime", "Models, Harnesses & Runtimes");
        labels.put("conversations", "Conversations & Sessions");
        labels.put("caches-indexes", "Caches & Indexes");
        labels.put("logs-processes", "Logs & Process Output");
        labels.put("scratch-temp", "Scratch & Temp");
        labels.put("backups-archives", "Backups & Archives");
        labels.put("data-graphs", "Data, Crawls & Graphs");
        labels.put("memory-config", "Memory, Config & Other");

        Map<String, String> colors = Map.of(
                "models-runtime", "#6366f1",
                "conversations", "#0ea5e9",
                "caches-indexes", "#14b8a6",
                "logs-processes", "#f59e0b",
                "scratch-temp", "#ef4444",
                "backups-archives", "#8b5cf6",
                "data-graphs", "#ec4899",
                "memory-config", "#64748b"
        );

        Map<String, Long> totals = new LinkedHashMap<>();
        Map<String, List<TopEntry>> members = new LinkedHashMap<>();
        for (String key : labels.keySet()) {
            totals.put(key, 0L);
            members.put(key, new ArrayList<>());
        }

        for (TopEntry e : homeEntries) {
            String cat = e.categoryId();
            totals.put(cat, totals.getOrDefault(cat, 0L) + e.sizeBytes());
            members.computeIfAbsent(cat, k -> new ArrayList<>()).add(e);
        }

        List<String> orderedKeys = new ArrayList<>(labels.keySet());
        orderedKeys.sort(Comparator.comparingLong((String k) -> totals.getOrDefault(k, 0L)).reversed());

        ArrayNode arr = mapper.createArrayNode();
        for (String key : orderedKeys) {
            long bytes = totals.getOrDefault(key, 0L);
            List<TopEntry> list = members.getOrDefault(key, List.of());
            ObjectNode node = arr.addObject();
            node.put("id", key);
            node.put("label", labels.get(key));
            node.put("color", colors.getOrDefault(key, "#64748b"));
            node.put("bytes", bytes);
            node.put("formatted", GcReport.formatBytes(bytes));
            double pct = totalBytes > 0 ? Math.round((bytes * 1000.0) / totalBytes) / 10.0 : 0.0;
            node.put("percentOfTotal", pct);
            node.put("entryCount", list.size());
            if (nestedSessionScratchBytes > 0L && ("conversations".equals(key) || "scratch-temp".equals(key))) {
                node.put("nestedSessionScratchBytes", nestedSessionScratchBytes);
                node.put("nestedSessionScratchFormatted", GcReport.formatBytes(nestedSessionScratchBytes));
            }

            ArrayNode topEntries = node.putArray("topEntries");
            int limit = Math.min(list.size(), 5);
            for (int i = 0; i < limit; i++) {
                TopEntry e = list.get(i);
                ObjectNode item = topEntries.addObject();
                item.put("name", e.name());
                item.put("relativePath", e.relativePath());
                item.put("type", e.isDir() ? "dir" : "file");
                item.put("sizeBytes", e.sizeBytes());
                item.put("sizeFormatted", GcReport.formatBytes(e.sizeBytes()));
                if (e.gcTargetId() != null) {
                    item.put("gcTargetId", e.gcTargetId());
                }
            }
            ArrayNode targetIds = node.putArray("targets");
            Set<String> uniqueTargets = new LinkedHashSet<>();
            for (TopEntry e : list) {
                if (e.gcTargetId() != null) uniqueTargets.add(e.gcTargetId());
            }
            uniqueTargets.forEach(targetIds::add);
        }
        return arr;
    }

    private ArrayNode buildTopDirectories(List<TopEntry> homeEntries, long totalBytes) {
        ArrayNode arr = mapper.createArrayNode();
        int limit = Math.min(homeEntries.size(), MAX_TOP_DIRECTORIES);
        for (int i = 0; i < limit; i++) {
            TopEntry e = homeEntries.get(i);
            ObjectNode node = arr.addObject();
            node.put("name", e.name());
            node.put("relativePath", e.relativePath());
            node.put("type", e.isDir() ? "dir" : "file");
            node.put("sizeBytes", e.sizeBytes());
            node.put("sizeFormatted", GcReport.formatBytes(e.sizeBytes()));
            double pct = totalBytes > 0 ? Math.round((e.sizeBytes() * 1000.0) / totalBytes) / 10.0 : 0.0;
            node.put("percentOfTotal", pct);
            node.put("categoryId", e.categoryId());
            if (e.gcTargetId() != null) {
                node.put("gcTargetId", e.gcTargetId());
            }
        }
        return arr;
    }

    private ArrayNode buildCacheBreakdown(Path cacheDir) {
        ArrayNode arr = mapper.createArrayNode();
        if (!Files.isDirectory(cacheDir, NOFOLLOW_LINKS)) {
            return arr;
        }
        List<Path> children;
        try (Stream<Path> stream = Files.list(cacheDir)) {
            children = stream.filter(p -> !Files.isSymbolicLink(p)).toList();
        } catch (IOException e) {
            return arr;
        }
        Map<Path, Long> sizes = measureSizesConcurrently(children);
        record CacheEntry(String name, boolean isDir, long bytes) { }
        List<CacheEntry> items = new ArrayList<>(children.size());
        long total = 0L;
        for (Path child : children) {
            long b = sizes.getOrDefault(child, 0L);
            total += b;
            items.add(new CacheEntry(child.getFileName().toString(), Files.isDirectory(child, NOFOLLOW_LINKS), b));
        }
        items.sort(Comparator.comparingLong(CacheEntry::bytes).reversed().thenComparing(CacheEntry::name));
        int limit = Math.min(items.size(), MAX_CACHE_ENTRIES);
        for (int i = 0; i < limit; i++) {
            CacheEntry item = items.get(i);
            ObjectNode node = arr.addObject();
            node.put("name", item.name());
            node.put("cacheId", "cache:" + item.name());
            node.put("relativePath", "cache/" + item.name());
            node.put("type", item.isDir() ? "dir" : "file");
            node.put("sizeBytes", item.bytes());
            node.put("sizeFormatted", GcReport.formatBytes(item.bytes()));
            double pct = total > 0 ? Math.round((item.bytes() * 1000.0) / total) / 10.0 : 0.0;
            node.put("percentOfCache", pct);
            if (item.isDir()) {
                node.set("children", buildDirectChildrenSummary(cacheDir.resolve(item.name()), item.bytes(), 5));
            }
        }
        return arr;
    }

    private ArrayNode buildManagedHarnessesBreakdown(Path harnessesDir) {
        ArrayNode arr = mapper.createArrayNode();
        if (!Files.isDirectory(harnessesDir, NOFOLLOW_LINKS)) {
            return arr;
        }
        List<Path> children;
        try (Stream<Path> stream = Files.list(harnessesDir)) {
            children = stream.filter(p -> !Files.isSymbolicLink(p) && Files.isDirectory(p, NOFOLLOW_LINKS)).toList();
        } catch (IOException e) {
            return arr;
        }
        if (children.isEmpty()) {
            return arr;
        }
        Map<Path, Long> sizes = measureSizesConcurrently(children);
        record HarnessEntry(String name, Path dir, long bytes) { }
        List<HarnessEntry> items = new ArrayList<>(children.size());
        long total = 0L;
        for (Path child : children) {
            long b = sizes.getOrDefault(child, 0L);
            total += b;
            items.add(new HarnessEntry(child.getFileName().toString(), child, b));
        }
        items.sort(Comparator.comparingLong(HarnessEntry::bytes).reversed().thenComparing(HarnessEntry::name));
        for (HarnessEntry item : items) {
            ObjectNode node = arr.addObject();
            node.put("name", item.name());
            node.put("relativePath", "harnesses/" + item.name());
            node.put("path", item.dir().toString());
            node.put("sizeBytes", item.bytes());
            node.put("sizeFormatted", GcReport.formatBytes(item.bytes()));
            double pct = total > 0 ? Math.round((item.bytes() * 1000.0) / total) / 10.0 : 0.0;
            node.put("percentOfHarnesses", pct);
            Path receipt = item.dir().resolve(".kompile-managed.json");
            if (Files.isRegularFile(receipt, NOFOLLOW_LINKS)) {
                try {
                    JsonNode meta = mapper.readTree(receipt.toFile());
                    String displayName = meta.path("displayName").asText("");
                    String command = meta.path("command").asText("");
                    String version = meta.path("version").asText("");
                    if (!displayName.isBlank()) node.put("displayName", displayName);
                    if (!command.isBlank()) node.put("command", command);
                    if (!version.isBlank()) node.put("version", version);
                } catch (Exception ignored) {
                    // Metadata receipt is optional
                }
            }
        }
        return arr;
    }

    private ObjectNode buildManagedCaches(Path home, Path userHome, Path workDir) {
        ObjectNode bundle = mapper.createObjectNode();
        ArrayNode arr = bundle.putArray("entries");
        List<ManagedCacheCatalog.CacheSpec> specs = ManagedCacheCatalog.discoverAll(home, userHome, workDir);
        if (specs.isEmpty()) {
            bundle.put("totalBytes", 0L);
            bundle.put("externalTotalBytes", 0L);
            return bundle;
        }
        List<Path> paths = specs.stream().map(ManagedCacheCatalog.CacheSpec::path).toList();
        Map<Path, Long> sizes = measureSizesConcurrently(paths);
        record MeasuredCache(ManagedCacheCatalog.CacheSpec spec, long sizeBytes) { }
        List<MeasuredCache> measured = new ArrayList<>(specs.size());
        long total = 0L;
        long externalTotal = 0L;
        for (ManagedCacheCatalog.CacheSpec spec : specs) {
            long sz = sizes.getOrDefault(spec.path(), 0L);
            total += sz;
            if (ManagedCacheCatalog.SCOPE_EXTERNAL.equals(spec.scope())) {
                externalTotal += sz;
            }
            measured.add(new MeasuredCache(spec, sz));
        }
        measured.sort(Comparator.comparingLong(MeasuredCache::sizeBytes).reversed()
                .thenComparing(m -> m.spec().name()));

        for (MeasuredCache m : measured) {
            ManagedCacheCatalog.CacheSpec spec = m.spec();
            boolean isDir = Files.isDirectory(spec.path(), NOFOLLOW_LINKS);
            String browseRoot;
            String browsePath;
            if (ManagedCacheCatalog.SCOPE_KOMPILE_CACHE.equals(spec.scope())) {
                browseRoot = "kompile-home";
                browsePath = "cache/" + spec.name();
            } else if (ManagedCacheCatalog.SCOPE_PROJECT.equals(spec.scope())) {
                browseRoot = "project-kompile";
                browsePath = "javacpp";
            } else {
                browseRoot = spec.id();
                browsePath = "";
            }
            ObjectNode node = arr.addObject();
            node.put("id", spec.id());
            node.put("scope", spec.scope());
            node.put("name", spec.name());
            node.put("label", spec.label());
            node.put("description", spec.description());
            node.put("path", spec.path().toString());
            node.put("browseRoot", browseRoot);
            node.put("browsePath", browsePath);
            node.put("type", isDir ? "dir" : "file");
            node.put("sizeBytes", m.sizeBytes());
            node.put("sizeFormatted", GcReport.formatBytes(m.sizeBytes()));
            node.put("itemCount", isDir ? directChildCount(spec.path()) : 1);
            long mtime = lastModifiedMillis(spec.path());
            node.put("lastModified", mtime > 0 ? Instant.ofEpochMilli(mtime).toString() : "");
            node.put("cleanable", spec.cleanable());
            node.put("regenerable", spec.regenerable());
            node.set("children", isDir
                    ? buildDirectChildrenSummary(spec.path(), m.sizeBytes(), 10)
                    : mapper.createArrayNode());
        }
        bundle.put("totalBytes", total);
        bundle.put("externalTotalBytes", externalTotal);
        return bundle;
    }

    private ArrayNode buildDirectChildrenSummary(Path dir, long parentTotal, int maxItems) {
        ArrayNode arr = mapper.createArrayNode();
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) {
            return arr;
        }
        List<Path> children;
        try (Stream<Path> stream = Files.list(dir)) {
            children = stream.filter(p -> !Files.isSymbolicLink(p)).toList();
        } catch (IOException e) {
            return arr;
        }
        if (children.isEmpty()) {
            return arr;
        }
        Map<Path, Long> sizes = measureSizesConcurrently(children);
        record ChildRow(String name, boolean isDir, long sizeBytes) { }
        List<ChildRow> rows = new ArrayList<>(children.size());
        for (Path child : children) {
            rows.add(new ChildRow(child.getFileName().toString(),
                    Files.isDirectory(child, NOFOLLOW_LINKS),
                    sizes.getOrDefault(child, 0L)));
        }
        rows.sort(Comparator.comparingLong(ChildRow::sizeBytes).reversed().thenComparing(ChildRow::name));
        int limit = Math.min(rows.size(), maxItems);
        for (int i = 0; i < limit; i++) {
            ChildRow row = rows.get(i);
            ObjectNode c = arr.addObject();
            c.put("name", row.name());
            c.put("subpath", row.name());
            c.put("type", row.isDir() ? "dir" : "file");
            c.put("sizeBytes", row.sizeBytes());
            c.put("sizeFormatted", GcReport.formatBytes(row.sizeBytes()));
            double pct = parentTotal > 0 ? Math.round((row.sizeBytes() * 1000.0) / parentTotal) / 10.0 : 0.0;
            c.put("percentOfParent", pct);
        }
        return arr;
    }

    private ObjectNode buildTmpSummary(Path home, Path osTmp, long sessionScratchBytes, int sessionScratchCount) {
        Path sharedTmpDir = home.resolve(SessionTmpPaths.DIR_NAME);
        Path truncatedDir = home.resolve("truncated-outputs");
        Path runDir = home.resolve("run");

        long sharedTmpBytes = safeSize(sharedTmpDir);
        long truncatedBytes = safeSize(truncatedDir);
        long runBytes = safeSize(runDir);
        List<ManagedCacheCatalog.SystemTmpEntry> sysEntries = ManagedCacheCatalog.listSystemTmpEntries(osTmp);
        long sysTmpBytes = sysEntries.stream().mapToLong(ManagedCacheCatalog.SystemTmpEntry::sizeBytes).sum();
        long total = sharedTmpBytes + sessionScratchBytes + truncatedBytes + runBytes + sysTmpBytes;

        ObjectNode out = mapper.createObjectNode();
        out.put("totalBytes", total);
        out.put("totalFormatted", GcReport.formatBytes(total));
        out.put("sharedTmpPath", sharedTmpDir.toString());
        out.put("sharedTmpBytes", sharedTmpBytes);
        out.put("sharedTmpFormatted", GcReport.formatBytes(sharedTmpBytes));
        out.put("sharedTmpItems", Files.isDirectory(sharedTmpDir, NOFOLLOW_LINKS) ? directChildCount(sharedTmpDir) : 0);
        out.put("sessionScratchBytes", sessionScratchBytes);
        out.put("sessionScratchFormatted", GcReport.formatBytes(sessionScratchBytes));
        out.put("sessionScratchCount", sessionScratchCount);
        out.put("truncatedOutputsPath", truncatedDir.toString());
        out.put("truncatedOutputsBytes", truncatedBytes);
        out.put("truncatedOutputsFormatted", GcReport.formatBytes(truncatedBytes));
        out.put("truncatedOutputsItems", Files.isDirectory(truncatedDir, NOFOLLOW_LINKS) ? directChildCount(truncatedDir) : 0);
        out.put("runStagingPath", runDir.toString());
        out.put("runStagingBytes", runBytes);
        out.put("runStagingFormatted", GcReport.formatBytes(runBytes));
        out.put("runStagingItems", Files.isDirectory(runDir, NOFOLLOW_LINKS) ? directChildCount(runDir) : 0);
        out.put("systemTmpDir", osTmp != null ? osTmp.toString() : "");
        out.put("systemTmpBytes", sysTmpBytes);
        out.put("systemTmpFormatted", GcReport.formatBytes(sysTmpBytes));
        ArrayNode sysArr = out.putArray("systemTmpEntries");
        int limit = Math.min(sysEntries.size(), 50);
        for (int i = 0; i < limit; i++) {
            ManagedCacheCatalog.SystemTmpEntry e = sysEntries.get(i);
            ObjectNode n = sysArr.addObject();
            n.put("name", e.name());
            n.put("path", e.path().toString());
            n.put("type", e.isDir() ? "dir" : "file");
            n.put("sizeBytes", e.sizeBytes());
            n.put("sizeFormatted", GcReport.formatBytes(e.sizeBytes()));
            n.put("lastModified", e.lastModifiedMillis() > 0
                    ? Instant.ofEpochMilli(e.lastModifiedMillis()).toString() : "");
        }
        return out;
    }

    private static String aspectCategoryForHomeEntry(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (Set.of("models", "components", "harnesses", "native-libs", "lib", "bin", "python", "mvn",
                "graalvm", "cmake", "sdx-sdk", "runtime", "reference-runners", "weight-cache").contains(lower)) {
            return "models-runtime";
        }
        if (Set.of("conversations", "sessions", "subagents", "web-session-state",
                "queues", "handoffs", "parked").contains(lower) || lower.startsWith("chat_input_history")) {
            return "conversations";
        }
        if (Set.of("cache", "code-index", "llm-cache", "anserini", "agent-state").contains(lower)) {
            return "caches-indexes";
        }
        if (Set.of("logs", "process-output", "log-archives", "golden-logs", "regression-logs",
                "benchmarks", "tui-debug.log", "vt-debug.log").contains(lower)) {
            return "logs-processes";
        }
        if (Set.of("tmp", "truncated-outputs", "run", "locks").contains(lower)) {
            return "scratch-temp";
        }
        if (Set.of("backups", "archive", "archives", "memory-backups").contains(lower)
                || lower.startsWith("todo-archive")) {
            return "backups-archives";
        }
        if (Set.of("data", "fact-sheets", "crawl-runs", "crawl-state", "checkpoints", "documents",
                "project", "project-store-server", "rag-pipelines", "pipelines", "state",
                "workflows", "sync", "test-milestones").contains(lower)) {
            return "data-graphs";
        }
        return "memory-config";
    }

    private static String categoryForTarget(String targetId) {
        return switch (targetId) {
            case "models", "components", "harnesses", "native-libs", "lib" -> "models-runtime";
            case "chats", "trash", "journals", "compress" -> "conversations";
            case "cache", "external-caches", "code-index", "search-index", "agent-state" -> "caches-indexes";
            case "logs", "process-output" -> "logs-processes";
            case "temp", "session-tmp" -> "scratch-temp";
            case "backups" -> "backups-archives";
            default -> "memory-config";
        };
    }

    private static String normalizeAction(String action) {
        if (action == null || action.isBlank()) {
            return "run";
        }
        String norm = action.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "report", "run", "purge", "chats", "compress", "memory", "drafts" -> norm;
            default -> throw new IllegalArgumentException(
                    "Unknown GC action '" + action + "'. Valid: report, run, purge, chats, compress, memory, drafts");
        };
    }

    private static List<String> resolveActionTargets(String action, List<String> requested) {
        return switch (action) {
            case "report" -> List.of();
            case "chats" -> List.of("chats");
            case "compress" -> List.of("compress");
            case "memory" -> List.of("memory");
            case "drafts" -> List.of("drafts");
            case "purge" -> requested.isEmpty() ? DEFAULT_PURGE_TARGETS : requested;
            default -> requested;
        };
    }

    private static List<String> buildCliArgsForExtras(String action, List<String> extraTargetIds, boolean apply) {
        List<String> cliArgs = new ArrayList<>();
        cliArgs.add("gc");
        if (extraTargetIds.size() == 1 && ("memory".equals(extraTargetIds.get(0)) || "drafts".equals(extraTargetIds.get(0)))) {
            cliArgs.add(extraTargetIds.get(0));
        } else {
            cliArgs.add("purge".equals(action) ? "purge" : "run");
            cliArgs.addAll(extraTargetIds);
        }
        if (apply) {
            cliArgs.add("--yes");
        }
        return cliArgs;
    }

    private static String formatCliCommand(String action, List<String> targets, boolean apply,
                                           Long olderThanDays, Long graceDays, String sessionId) {
        StringBuilder sb = new StringBuilder("kompile gc ").append(action);
        if (("run".equals(action) || "purge".equals(action)) && targets != null && !targets.isEmpty()) {
            for (String t : targets) {
                sb.append(' ').append(t);
            }
        }
        if (olderThanDays != null) {
            sb.append(" --older-than ").append(olderThanDays);
        }
        if (graceDays != null) {
            sb.append(" --grace ").append(graceDays);
        }
        if (sessionId != null && !sessionId.isBlank()) {
            sb.append(" --session ").append(sessionId.trim());
        }
        if (apply && !"report".equals(action)) {
            sb.append(" --yes");
        }
        return sb.toString();
    }

    private ArrayNode buildBreadcrumbs(String rootKind, String rel, String rootLabelOverride) {
        ArrayNode crumbs = mapper.createArrayNode();
        ObjectNode rootCrumb = crumbs.addObject();
        rootCrumb.put("label", rootLabelOverride != null ? rootLabelOverride : switch (rootKind) {
            case "project-kompile" -> ".kompile (Project)";
            case "project" -> "Project Root";
            default -> "~/.kompile";
        });
        rootCrumb.put("path", "");
        if (!rel.isEmpty()) {
            StringBuilder acc = new StringBuilder();
            for (String seg : rel.split("/")) {
                if (seg.isEmpty()) continue;
                if (!acc.isEmpty()) acc.append('/');
                acc.append(seg);
                ObjectNode crumb = crumbs.addObject();
                crumb.put("label", seg);
                crumb.put("path", acc.toString());
            }
        }
        return crumbs;
    }

    private static String normalizeRelativePath(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return "";
        }
        String norm = relativePath.trim().replace('\\', '/');
        while (norm.startsWith("/")) {
            norm = norm.substring(1);
        }
        while (norm.endsWith("/")) {
            norm = norm.substring(0, norm.length() - 1);
        }
        for (String seg : norm.split("/")) {
            if ("..".equals(seg)) {
                throw new IllegalArgumentException("Parent path segments are not allowed: " + relativePath);
            }
        }
        return norm;
    }

    private static String inferGcTargetId(String rootKind, String relPath) {
        if ("project-kompile".equals(rootKind)) {
            if (relPath.equals("process-output") || relPath.startsWith("process-output/")) return "process-output";
            if (relPath.equals("drafts.git") || relPath.startsWith("drafts.git/")) return "drafts";
            if (relPath.equals("memory") || relPath.startsWith("memory/")) return "memory";
            if (relPath.equals("code-index") || relPath.startsWith("code-index/")) return "code-index";
            if (relPath.equals("javacpp") || relPath.startsWith("javacpp/")) return "external-caches";
            if (relPath.equals("agent-state") || relPath.startsWith("agent-state/")) return "agent-state";
            if (relPath.equals("logs") || relPath.startsWith("logs/")) return "logs";
            if (relPath.equals("memory-backups") || relPath.startsWith("memory-backups/")
                    || relPath.equals("enforcer-archive") || relPath.startsWith("enforcer-archive/")
                    || relPath.equals("coordination") || relPath.startsWith("coordination/")) {
                return "aux-state";
            }
            return null;
        }
        if (!"kompile-home".equals(rootKind)) {
            return null;
        }
        if (relPath.equals("conversations/.trash") || relPath.startsWith("conversations/.trash/")) return "trash";
        if (relPath.equals("conversations/.search-index.db")) return "search-index";
        if (relPath.equals("conversations/tool-calls") || relPath.startsWith("conversations/tool-calls/")) return "journals";
        if (relPath.startsWith("conversations/") && relPath.endsWith("/tmp")) return "session-tmp";
        if (relPath.equals("conversations") || relPath.startsWith("conversations/")) return "chats";
        if (relPath.equals("logs") || relPath.startsWith("logs/")) return "logs";
        if (relPath.equals("tmp") || relPath.startsWith("tmp/")
                || relPath.equals("truncated-outputs") || relPath.startsWith("truncated-outputs/")) return "temp";
        if (relPath.equals("models") || relPath.startsWith("models/")) return "models";
        if (relPath.equals("cache") || relPath.startsWith("cache/")) return "cache";
        if (relPath.equals("backups") || relPath.startsWith("backups/")) return "backups";
        if (relPath.equals("components") || relPath.startsWith("components/")) return "components";
        if (relPath.equals("harnesses") || relPath.startsWith("harnesses/")) return "harnesses";
        if (relPath.equals("lib") || relPath.startsWith("lib/")) return "lib";
        if (relPath.equals("native-libs") || relPath.startsWith("native-libs/")) return "native-libs";
        if (relPath.equals("code-index") || relPath.startsWith("code-index/")) return "code-index";
        if (relPath.equals("agent-state") || relPath.startsWith("agent-state/")) return "agent-state";
        if (relPath.equals("memory") || relPath.startsWith("memory/")) return "memory";
        if (relPath.equals("process-output") || relPath.startsWith("process-output/")) return "process-output";
        if (relPath.equals("archive") || relPath.startsWith("archive/")) return "compress";
        if (relPath.equals("queues") || relPath.startsWith("queues/")
                || relPath.equals("sessions") || relPath.startsWith("sessions/")
                || relPath.equals("subagents") || relPath.startsWith("subagents/")
                || relPath.equals("web-session-state") || relPath.startsWith("web-session-state/")
                || relPath.equals("memory-backups") || relPath.startsWith("memory-backups/")) {
            return "aux-state";
        }
        return null;
    }

    private static String inferSessionId(String rootKind, String relPath) {
        if (!"kompile-home".equals(rootKind)) return null;
        if (relPath.startsWith("conversations/.trash/")) {
            String rest = relPath.substring("conversations/.trash/".length());
            String seg = rest.contains("/") ? rest.substring(0, rest.indexOf('/')) : rest;
            return SAFE_SESSION_ID.matcher(seg).matches() ? seg : null;
        }
        if (relPath.startsWith("conversations/")) {
            String rest = relPath.substring("conversations/".length());
            String seg = rest.contains("/") ? rest.substring(0, rest.indexOf('/')) : rest;
            if (seg.startsWith(".") || seg.equals("tool-calls")) return null;
            return SAFE_SESSION_ID.matcher(seg).matches() ? seg : null;
        }
        return null;
    }

    private static long safeSize(Path path) {
        if (path == null) return 0L;
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            try {
                return GcFiles.size(path);
            } catch (IOException e) {
                return 0L;
            }
        }
        return safeFileSize(path);
    }

    private static long safeFileSize(Path path) {
        try {
            return Files.isRegularFile(path, NOFOLLOW_LINKS) ? Files.size(path) : 0L;
        } catch (IOException e) {
            return 0L;
        }
    }

    private static int directChildCount(Path dir) {
        try (Stream<Path> s = Files.list(dir)) {
            return (int) Math.min(Integer.MAX_VALUE, s.count());
        } catch (IOException e) {
            return 0;
        }
    }

    private static CliGcOutcome runViaCliLauncher(List<String> cliArgs, Path workingDirectory) throws IOException {
        List<String> cmd = new ArrayList<>(KompileCliHarnessClient.resolveLauncher());
        cmd.addAll(cliArgs);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (workingDirectory != null && Files.isDirectory(workingDirectory)) {
            pb.directory(workingDirectory.toFile());
        }
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (out.length() < 128_000) {
                    out.append(line).append('\n');
                }
            }
        }
        boolean finished;
        try {
            finished = proc.waitFor(CLI_GC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            throw new IOException("Interrupted while running kompile gc", ie);
        }
        if (!finished) {
            proc.destroyForcibly();
            throw new IOException("kompile gc timed out after " + CLI_GC_TIMEOUT_SECONDS + "s");
        }
        return new CliGcOutcome(proc.exitValue(), out.toString());
    }

    private static long lastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static Path resolveWorkingDirectory(String workingDirectory) {
        if (workingDirectory == null || workingDirectory.isBlank()) {
            return null;
        }
        Path p = Path.of(workingDirectory.trim()).toAbsolutePath().normalize();
        return Files.isDirectory(p) ? p : null;
    }

    private static List<String> sanitizeTargets(List<String> targets) {
        if (targets == null || targets.isEmpty()) {
            return List.of();
        }
        List<String> clean = new ArrayList<>();
        for (String t : targets) {
            if (t != null && !t.isBlank()) {
                clean.add(t.trim().toLowerCase(Locale.ROOT));
            }
        }
        return clean;
    }

    private static List<GcTarget> resolveTargets(GcService gcService, List<String> requested) {
        if (requested.isEmpty()) {
            return gcService.targets().stream().filter(GcTarget::defaultSelected).toList();
        }
        List<GcTarget> resolved = new ArrayList<>();
        for (String id : requested) {
            Optional<GcTarget> target = gcService.target(id);
            if (target.isEmpty()) {
                throw new IllegalArgumentException("Unknown GC target: " + id);
            }
            resolved.add(target.get());
        }
        return resolved;
    }

    private static String validateSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId is required");
        }
        String trimmed = sessionId.trim();
        if (!SAFE_SESSION_ID.matcher(trimmed).matches() || trimmed.contains("..")) {
            throw new IllegalArgumentException("Invalid sessionId: " + trimmed);
        }
        return trimmed;
    }

    private static void requireNonNegative(String field, long value) {
        if (value < 0) {
            throw new IllegalArgumentException(field + " must be >= 0");
        }
    }
}
