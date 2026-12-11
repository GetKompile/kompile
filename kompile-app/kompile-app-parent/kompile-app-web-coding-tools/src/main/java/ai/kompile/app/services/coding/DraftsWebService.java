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

import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.WebChatContext;
import ai.kompile.cli.main.chat.drafts.DraftDiffIndexFeed;
import ai.kompile.cli.main.chat.drafts.DraftStore;
import ai.kompile.cli.main.chat.drafts.DraftStore.ApplyEntry;
import ai.kompile.cli.main.chat.drafts.DraftStore.ApplyRecord;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftAuthor;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftException;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftFile;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftRevision;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftSummary;
import ai.kompile.cli.main.chat.drafts.DraftStore.RebaseResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
 * Discovers and serves JGit-backed {@code .kompile/drafts.git} drafts across known workspace
 * projects, exposing PR-style diff views, revision logs, review state, and audited apply /
 * rebase / revert / discard operations.
 */
@Service
public class DraftsWebService {

    private static final Logger log = LoggerFactory.getLogger(DraftsWebService.class);
    /** Above this combined blob size (512 KB), approximate diff line counts instead of running Myers diff on list scans. */
    private static final int MAX_MYERS_DIFF_CHARS = 512_000;
    /** Draft heads read per parallel diff batch: bounds how much draft content is held in memory at once. */
    private static final int DIFF_STAT_BATCH = 64;
    /** Maximum immutable commit file-diff entries retained in memory for instant draft detail views. */
    private static final int DRAFT_FILES_CACHE_MAX = 64;
    /** Higher Myers cap for single-draft detail views (cached per immutable commit) so large C++/Java files still yield tiny unified diffs. */
    private static final int DETAIL_MYERS_DIFF_MAX_CHARS = 4 * 1024 * 1024;
    /** Format of the persisted diff-stat file; bump when the line-count computation changes. */
    private static final int DIFF_STAT_CACHE_VERSION = 1;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DiffIndexService diffIndexService;
    private final CodeReviewStore codeReviewStore;
    /** Immutable git commit SHA -> (linesAdded, linesRemoved) cache so Myers diff runs at most once per revision. */
    private final Map<String, DiffStat> commitDiffStatCache = new ConcurrentHashMap<>();
    /** Immutable git commit SHA -> rendered DraftFileView list (LRU) so repeated draft opens avoid re-diffing. */
    private final Map<String, CachedDraftFiles> draftFilesCache = Collections.synchronizedMap(
            new LinkedHashMap<>(DRAFT_FILES_CACHE_MAX, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedDraftFiles> eldest) {
                    return size() > DRAFT_FILES_CACHE_MAX;
                }
            });
    /** Per-project cached draft snapshots keyed by fast .kompile/drafts.git ref fingerprint. */
    private final Map<Path, CachedProjectDrafts> projectDraftsCache = new ConcurrentHashMap<>();
    /** Single-flight locks per project so startup warmup and HTTP requests never duplicate JGit scans. */
    private final Map<Path, Object> projectLoadLocks = new ConcurrentHashMap<>();

    private record DiffStat(long linesAdded, long linesRemoved) {}
    private record CachedDraftFiles(List<DraftFileView> files, long totalAdded, long totalRemoved) {}
    private record CachedDraftEntry(
            DraftSummary summary,
            String authorSessionId,
            String agent,
            String model,
            long linesAdded,
            long linesRemoved,
            int appliesCount
    ) {}
    private record CachedProjectDrafts(String fingerprint, List<CachedDraftEntry> entries) {}

    @Autowired
    public DraftsWebService(
            @Autowired(required = false) DiffIndexService diffIndexService,
            CodeReviewStore codeReviewStore) {
        this.diffIndexService = diffIndexService;
        this.codeReviewStore = codeReviewStore;
    }

    /** Pre-warms per-project draft caches on a background daemon thread so first browser load is instant. */
    @PostConstruct
    void warmDraftsCacheAsync() {
        Thread t = new Thread(() -> {
            try {
                for (Path project : discoverDraftProjects(null)) {
                    loadProjectDrafts(project);
                }
            } catch (Exception e) {
                log.debug("Background drafts cache warmup failed: {}", e.getMessage());
            }
        }, "drafts-cache-warmup");
        t.setDaemon(true);
        t.start();
    }

    /** Discover project roots that currently have a {@code .kompile/drafts.git} store. */
    public List<Path> discoverDraftProjects(String explicitProjectDirectory) {
        Set<Path> candidates = new LinkedHashSet<>();
        addIfValid(candidates, explicitProjectDirectory);
        if (explicitProjectDirectory == null || explicitProjectDirectory.isBlank()) {
            addIfValid(candidates, System.getProperty(WebChatContext.WORKING_DIRECTORY));
            addIfValid(candidates, System.getenv(WebChatContext.ENV_WORKING_DIRECTORY));
            try {
                Path resolved = KompileHome.resolvedProjectDirectory().toPath().toAbsolutePath().normalize();
                candidates.add(resolved);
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
        List<Path> withDrafts = new ArrayList<>();
        for (Path dir : candidates) {
            if (Files.isDirectory(dir.resolve(DraftStore.REPO_DIR))) {
                withDrafts.add(dir);
            }
        }
        return withDrafts;
    }

    public List<DraftCard> listDrafts(String projectDirectory, String status, String sessionId,
                                      String agent, String model, String query,
                                      String sortBy, String sortDir) {
        return listDrafts(projectDirectory, status, sessionId, agent, model, query, sortBy, sortDir, null, null);
    }

    public List<DraftCard> listDrafts(String projectDirectory, String status, String sessionId,
                                      String agent, String model, String query,
                                      String sortBy, String sortDir,
                                      Integer limit, Integer offset) {
        List<Path> projects = discoverDraftProjects(projectDirectory);
        List<DraftCard> results = new ArrayList<>();
        String q = query == null || query.isBlank() ? null : query.trim().toLowerCase(Locale.ROOT);
        String sessionNeedle = sessionId == null || sessionId.isBlank()
                ? null : sessionId.trim().toLowerCase(Locale.ROOT);
        if ((q != null || sessionNeedle != null) && diffIndexService != null) {
            diffIndexService.titleResolver().summaries(true);
        }

        for (Path project : projects) {
            String projDirStr = project.toString();
            String projName = project.getFileName() != null ? project.getFileName().toString() : projDirStr;
            for (CachedDraftEntry cached : loadProjectDrafts(project)) {
                DraftSummary summary = cached.summary();
                if (status != null && !status.isBlank()
                        && !status.equalsIgnoreCase(summary.status())) {
                    continue;
                }
                String authorSessionId = cached.authorSessionId();
                // Use fast cached-only title resolution in list view to avoid hundreds of synchronous transcript reads.
                String conversationTitle = resolveConversationTitle(authorSessionId, false);
                if (sessionNeedle != null) {
                    boolean uuidMatches = authorSessionId != null
                            && authorSessionId.toLowerCase(Locale.ROOT).contains(sessionNeedle);
                    boolean titleMatches = conversationTitle != null
                            && conversationTitle.toLowerCase(Locale.ROOT).contains(sessionNeedle);
                    if (!uuidMatches && !titleMatches) {
                        continue;
                    }
                }
                if (agent != null && !agent.isBlank()
                        && (cached.agent() == null || !agent.equalsIgnoreCase(cached.agent()))) {
                    continue;
                }
                if (model != null && !model.isBlank()
                        && (cached.model() == null
                        || !cached.model().toLowerCase(Locale.ROOT).contains(model.toLowerCase(Locale.ROOT)))) {
                    continue;
                }

                CodeReviewStore.CodeReview review = codeReviewStore.find(List.of(projDirStr), "draft", summary.draftId());
                DraftCard card = new DraftCard(
                        summary.draftId(),
                        summary.title(),
                        summary.status(),
                        summary.revision(),
                        summary.headCommit(),
                        DraftStore.shortId(summary.headCommit()),
                        projDirStr,
                        projName,
                        authorSessionId,
                        conversationTitle,
                        cached.agent(),
                        cached.model(),
                        summary.updated() != null ? summary.updated().toString() : null,
                        summary.paths(),
                        summary.paths() != null ? summary.paths().size() : 0,
                        cached.linesAdded(),
                        cached.linesRemoved(),
                        cached.appliesCount(),
                        review.status,
                        review.totalCommentCount(),
                        (int) review.unresolvedCommentCount(),
                        review.viewedFileCount()
                );

                if (q != null && !matchesQuery(card, q)) {
                    continue;
                }
                results.add(card);
            }
        }

        sortCards(results, sortBy, sortDir);
        int start = offset != null && offset > 0 ? offset : 0;
        if (start >= results.size()) {
            return List.of();
        }
        int end = (limit != null && limit > 0) ? Math.min(results.size(), start + limit) : results.size();
        return (start == 0 && end == results.size()) ? results : new ArrayList<>(results.subList(start, end));
    }

    private List<CachedDraftEntry> loadProjectDrafts(Path project) {
        String fingerprint = computeDraftRepoFingerprint(project);
        CachedProjectDrafts existing = projectDraftsCache.get(project);
        if (existing != null && fingerprint != null && fingerprint.equals(existing.fingerprint())) {
            return existing.entries();
        }
        Object lock = projectLoadLocks.computeIfAbsent(project, k -> new Object());
        synchronized (lock) {
            fingerprint = computeDraftRepoFingerprint(project);
            existing = projectDraftsCache.get(project);
            if (existing != null && fingerprint != null && fingerprint.equals(existing.fingerprint())) {
                return existing.entries();
            }
            return loadProjectDraftsLocked(project, fingerprint, existing);
        }
    }

    private List<CachedDraftEntry> loadProjectDraftsLocked(
            Path project, String fingerprint, CachedProjectDrafts existing) {

        List<CachedDraftEntry> loaded = new ArrayList<>();
        try (DraftStore store = DraftStore.open(project)) {
            List<DraftSummary> summaries = store.list();
            Map<String, Integer> appliesByDraftId = store.applyCounts();

            // Line stats need each head's full content, so only heads missing from the persisted stats are
            // read: sequentially from the JGit repo, diffed in parallel batches.
            Map<String, DiffStat> persisted = readPersistedDiffStats(project);
            Set<String> unreadable = new HashSet<>();
            Map<String, List<DraftFile>> batch = new LinkedHashMap<>();
            for (DraftSummary summary : summaries) {
                String cacheKey = diffStatKey(project, summary.headCommit());
                if (cacheKey == null || commitDiffStatCache.containsKey(cacheKey)) continue;
                DiffStat known = persisted.get(summary.headCommit());
                if (known != null) {
                    commitDiffStatCache.put(cacheKey, known);
                    continue;
                }
                try {
                    batch.put(cacheKey, store.head(summary.draftId()).files());
                } catch (Exception unreadableHead) {
                    unreadable.add(summary.headCommit());
                    commitDiffStatCache.put(cacheKey, new DiffStat(0L, 0L));
                }
                if (batch.size() >= DIFF_STAT_BATCH) {
                    computeDiffStats(batch);
                }
            }
            computeDiffStats(batch);

            Map<String, DiffStat> current = new LinkedHashMap<>();
            for (DraftSummary summary : summaries) {
                DraftAuthor author = summary.lastAuthor();
                String authorSessionId = author != null ? author.sessionId() : null;
                String cacheKey = diffStatKey(project, summary.headCommit());
                DiffStat stat = cacheKey != null
                        ? commitDiffStatCache.getOrDefault(cacheKey, new DiffStat(0L, 0L))
                        : new DiffStat(0L, 0L);
                if (cacheKey != null && !unreadable.contains(summary.headCommit())) {
                    current.put(summary.headCommit(), stat);
                }
                loaded.add(new CachedDraftEntry(
                        summary,
                        authorSessionId,
                        author != null ? author.agent() : null,
                        author != null ? author.model() : null,
                        stat.linesAdded(),
                        stat.linesRemoved(),
                        appliesByDraftId.getOrDefault(summary.draftId(), 0)
                ));
            }
            if (!current.equals(persisted)) {
                writePersistedDiffStats(project, current);
            }
        } catch (Exception e) {
            log.warn("Failed reading draft store in {}: {}", project, e.getMessage());
            return existing != null ? existing.entries() : List.of();
        }

        List<CachedDraftEntry> immutable = List.copyOf(loaded);
        if (fingerprint != null) {
            projectDraftsCache.put(project, new CachedProjectDrafts(fingerprint, immutable));
        }
        return immutable;
    }

    /** Diffs one batch of draft heads in parallel into the stat cache, then empties the batch. */
    private void computeDiffStats(Map<String, List<DraftFile>> batch) {
        if (batch.isEmpty()) return;
        batch.entrySet().parallelStream()
                .forEach(entry -> commitDiffStatCache.put(entry.getKey(), computeDiffStat(entry.getValue())));
        batch.clear();
    }

    /**
     * Line stats of a project's draft heads ({@code headCommit -> [added, removed]}), persisted so a
     * restart re-reads only drafts whose head moved. Computing them inflates every head's base and work
     * content; on a store with a thousand drafts in loose objects the first listing after each start
     * took from ten seconds to over a minute. Commits are immutable, so an entry never goes stale; the
     * file holds only the current heads. It is a cache under {@code .kompile/cache}: {@code /gc} may
     * delete it and it is rebuilt.
     */
    static Path diffStatCacheFile(Path project) {
        return project.resolve(".kompile").resolve("cache").resolve("drafts").resolve("diff-stats.json");
    }

    private static Map<String, DiffStat> readPersistedDiffStats(Path project) {
        Path file = diffStatCacheFile(project);
        if (!Files.isRegularFile(file)) return Map.of();
        try {
            JsonNode root = JSON.readTree(file.toFile());
            if (root == null || root.path("version").asInt() != DIFF_STAT_CACHE_VERSION) return Map.of();
            Map<String, DiffStat> stats = new HashMap<>();
            root.path("stats").fields().forEachRemaining(e -> {
                JsonNode v = e.getValue();
                if (v.isArray() && v.size() == 2 && v.get(0).canConvertToLong() && v.get(1).canConvertToLong()) {
                    stats.put(e.getKey(), new DiffStat(v.get(0).asLong(), v.get(1).asLong()));
                }
            });
            return stats;
        } catch (IOException | RuntimeException e) {
            log.debug("Ignoring unreadable draft diff-stat cache {}: {}", file, e.getMessage());
            return Map.of();
        }
    }

    private static void writePersistedDiffStats(Path project, Map<String, DiffStat> stats) {
        Path file = diffStatCacheFile(project);
        try {
            Files.createDirectories(file.getParent());
            ObjectNode root = JSON.createObjectNode().put("version", DIFF_STAT_CACHE_VERSION);
            ObjectNode entries = root.putObject("stats");
            stats.forEach((commit, s) -> entries.putArray(commit).add(s.linesAdded()).add(s.linesRemoved()));
            Path tmp = Files.createTempFile(file.getParent(), "diff-stats", ".tmp");
            try {
                JSON.writeValue(tmp.toFile(), root);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException | RuntimeException e) {
            log.debug("Could not persist draft diff stats in {}: {}", file, e.getMessage());
        }
    }

    private static DiffStat computeDiffStat(List<DraftFile> files) {
        if (files == null || files.isEmpty()) {
            return new DiffStat(0L, 0L);
        }
        long linesAdded = 0L;
        long linesRemoved = 0L;
        for (DraftFile f : files) {
            String base = f.base();
            String work = f.work();
            int combinedLen = (base != null ? base.length() : 0) + (work != null ? work.length() : 0);
            if (combinedLen > MAX_MYERS_DIFF_CHARS) {
                long baseLines = countRawLines(base);
                long workLines = countRawLines(work);
                if (workLines >= baseLines) {
                    linesAdded += (workLines - baseLines);
                } else {
                    linesRemoved += (baseLines - workLines);
                }
                continue;
            }
            try {
                String diff = DraftStore.unifiedDiff(f.path(), base, work);
                linesAdded += countLines(diff, '+');
                linesRemoved += countLines(diff, '-');
            } catch (Exception ignored) { }
        }
        return new DiffStat(linesAdded, linesRemoved);
    }

    private static long countRawLines(String text) {
        if (text == null || text.isEmpty()) return 0L;
        long lines = 1L;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') lines++;
        }
        return lines;
    }

    private static String diffStatKey(Path project, String headCommit) {
        if (headCommit == null || headCommit.isBlank()) return null;
        return project.toString() + ":" + headCommit;
    }

    private static String computeDraftRepoFingerprint(Path project) {
        try {
            Path repoDir = project.resolve(DraftStore.REPO_DIR);
            if (!Files.isDirectory(repoDir)) return null;
            StringBuilder sb = new StringBuilder();
            appendPathStat(sb, repoDir.resolve("packed-refs"));
            appendDirStat(sb, repoDir.resolve("refs/kompile/drafts"));
            appendDirStat(sb, repoDir.resolve("refs/kompile/applies"));
            return sb.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void appendPathStat(StringBuilder sb, Path p) {
        try {
            if (Files.exists(p)) {
                sb.append(Files.getLastModifiedTime(p).toMillis()).append(':').append(Files.size(p)).append('|');
            } else {
                sb.append("-|");
            }
        } catch (IOException ignored) {
            sb.append("?|");
        }
    }

    private static void appendDirStat(StringBuilder sb, Path dir) {
        try {
            if (!Files.isDirectory(dir)) {
                sb.append("-|");
                return;
            }
            long dirMtime = Files.getLastModifiedTime(dir).toMillis();
            long maxChildMtime = 0L;
            int count = 0;
            try (Stream<Path> s = Files.list(dir)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    count++;
                    long m = Files.getLastModifiedTime(p).toMillis();
                    if (m > maxChildMtime) maxChildMtime = m;
                }
            }
            sb.append(dirMtime).append(':').append(count).append(':').append(maxChildMtime).append('|');
        } catch (IOException ignored) {
            sb.append("?|");
        }
    }

    private void invalidateProjectCache(Path project) {
        if (project != null) {
            projectDraftsCache.remove(project);
        }
    }

    public DraftDetail getDraft(String draftId, String projectDirectory, String commitId)
            throws IOException, DraftException {
        return getDraft(draftId, projectDirectory, commitId, true);
    }

    public DraftDetail getDraft(String draftId, String projectDirectory, String commitId, boolean includeFullFiles)
            throws IOException, DraftException {
        Path project = resolveProjectForDraft(draftId, projectDirectory);
        if (project == null) {
            return null;
        }
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision selected = (commitId != null && !commitId.isBlank())
                    ? store.revision(draftId, commitId)
                    : store.head(draftId);
            List<DraftRevision> history = store.log(draftId);
            String status = store.status(draftId);
            List<ApplyEntry> applies = store.applyEntries(draftId);

            String filesCacheKey = project + ":" + selected.commitId() + ":" + includeFullFiles;
            CachedDraftFiles cachedFiles = draftFilesCache.get(filesCacheKey);
            if (cachedFiles == null) {
                List<DraftFileView> builtViews = new ArrayList<>(selected.files().size());
                long totalAdded = 0;
                long totalRemoved = 0;
                for (DraftFile f : selected.files()) {
                    String base = f.base();
                    String work = f.work();
                    int combinedLen = (base != null ? base.length() : 0) + (work != null ? work.length() : 0);
                    String diff;
                    long added;
                    long removed;
                    if (combinedLen > DETAIL_MYERS_DIFF_MAX_CHARS) {
                        diff = "";
                        long baseLines = countRawLines(base);
                        long workLines = countRawLines(work);
                        added = Math.max(0L, workLines - baseLines);
                        removed = Math.max(0L, baseLines - workLines);
                    } else {
                        diff = DraftStore.unifiedDiff(f.path(), base, work);
                        added = countLines(diff, '+');
                        removed = countLines(diff, '-');
                    }
                    totalAdded += added;
                    totalRemoved += removed;
                    String changeType = f.isNew() ? "ADDED" : (work == null ? "DELETED" : "MODIFIED");
                    boolean sendRaw = includeFullFiles || diff == null || diff.isBlank();
                    builtViews.add(new DraftFileView(
                            f.path(),
                            project.resolve(f.path()).toString(),
                            changeType,
                            sendRaw ? base : null,
                            sendRaw ? work : null,
                            diff,
                            added,
                            removed
                    ));
                }
                cachedFiles = new CachedDraftFiles(List.copyOf(builtViews), totalAdded, totalRemoved);
                draftFilesCache.put(filesCacheKey, cachedFiles);
            }
            List<DraftFileView> fileViews = cachedFiles.files();
            long totalAdded = cachedFiles.totalAdded();
            long totalRemoved = cachedFiles.totalRemoved();

            List<DraftRevisionSummary> revSummaries = history.stream()
                    .map(r -> new DraftRevisionSummary(
                            r.commitId(),
                            DraftStore.shortId(r.commitId()),
                            r.revision(),
                            r.title(),
                            r.note(),
                            r.status(),
                            r.author() != null ? r.author().sessionId() : null,
                            r.author() != null ? r.author().agent() : null,
                            r.author() != null ? r.author().model() : null,
                            r.time() != null ? r.time().toString() : null,
                            r.files().stream().map(DraftFile::path).toList()
                    ))
                    .toList();

            List<ApplyRecordView> applyViews = applies.stream()
                    .map(a -> new ApplyRecordView(
                            a.applyId(),
                            a.commitId(),
                            DraftStore.shortId(a.commitId()),
                            a.draftId(),
                            a.draftCommit(),
                            a.revision(),
                            a.author() != null ? a.author().sessionId() : null,
                            a.author() != null ? a.author().agent() : null,
                            a.author() != null ? a.author().model() : null,
                            a.time() != null ? a.time().toString() : null,
                            DraftStore.STATUS_REVERTED.equals(a.status()),
                            a.revertCommit(),
                            a.paths()
                    ))
                    .toList();

            // Metadata-only projection avoids hydrating megabytes of raw diff bodies into DraftDetail;
            // the UI only uses linked entries for transcript context anchoring (id, filePath, commitId, timestamp).
            List<DiffIndexEntry> linkedEntries = diffIndexService != null
                    ? diffIndexService.search(null, project.toString(), null, null, null,
                            null, null, 200, "timestamp", "desc", 0, null, null, draftId, null, null, false)
                    : List.of();

            CodeReviewStore.CodeReview review = codeReviewStore.find(List.of(project.toString()), "draft", draftId);
            String detailSessionId = selected.author() != null ? selected.author().sessionId() : null;

            return new DraftDetail(
                    selected.draftId(),
                    selected.title(),
                    status,
                    selected.revision(),
                    selected.commitId(),
                    DraftStore.shortId(selected.commitId()),
                    selected.note(),
                    project.toString(),
                    project.getFileName() != null ? project.getFileName().toString() : project.toString(),
                    detailSessionId,
                    resolveConversationTitle(detailSessionId),
                    selected.author() != null ? selected.author().agent() : null,
                    selected.author() != null ? selected.author().model() : null,
                    selected.time() != null ? selected.time().toString() : null,
                    totalAdded,
                    totalRemoved,
                    fileViews,
                    revSummaries,
                    applyViews,
                    review,
                    linkedEntries
            );
        }
    }

    public Map<String, Object> applyDraft(String draftId, String projectDirectory, String commitId,
                                          String actor, String sessionId) throws IOException, DraftException {
        Path project = requireProjectForDraft(draftId, projectDirectory);
        DraftAuthor author = new DraftAuthor(sessionId, cleanActor(actor), null, null);
        try (DraftStore store = DraftStore.open(project)) {
            ApplyRecord record = store.apply(draftId, commitId, author, store.projectWorkspace());
            invalidateProjectCache(project);
            recordApplyInDiffIndex(project, record, false);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "applied");
            out.put("applyId", record.applyId());
            out.put("commitId", record.commitId());
            out.put("draftId", record.draftId());
            out.put("revision", record.revision());
            out.put("paths", record.changes().stream().map(DraftStore.FileChange::path).toList());
            return out;
        }
    }

    public Map<String, Object> revertApply(String draftId, String applyId, String projectDirectory,
                                           String note, String actor, String sessionId)
            throws IOException, DraftException {
        Path project = requireProjectForDraft(draftId, projectDirectory);
        DraftAuthor author = new DraftAuthor(sessionId, cleanActor(actor), null, null);
        try (DraftStore store = DraftStore.open(project)) {
            ApplyRecord record = store.revert(applyId, note, author, store.projectWorkspace());
            invalidateProjectCache(project);
            recordApplyInDiffIndex(project, record, true);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "reverted");
            out.put("applyId", record.applyId());
            out.put("revertCommit", record.revertCommit());
            out.put("draftId", record.draftId());
            out.put("paths", record.changes().stream().map(DraftStore.FileChange::path).toList());
            return out;
        }
    }

    public Map<String, Object> rebaseDraft(String draftId, String projectDirectory,
                                           String note, String actor, String sessionId)
            throws IOException, DraftException {
        Path project = requireProjectForDraft(draftId, projectDirectory);
        DraftAuthor author = new DraftAuthor(sessionId, cleanActor(actor), null, null);
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision previous = store.head(draftId);
            RebaseResult result = store.rebase(draftId, note, author, store.projectWorkspace());
            invalidateProjectCache(project);
            try {
                new DraftDiffIndexFeed(project).recordRevision(result.revision(), previous);
                if (diffIndexService != null) {
                    diffIndexService.loadNewFromDisk();
                }
            } catch (Exception e) {
                log.debug("Could not record rebased draft in diff index: {}", e.getMessage());
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", result.hasConflicts() ? "conflicts" : "rebased");
            out.put("draftId", draftId);
            out.put("revision", result.revision().revision());
            out.put("commitId", result.revision().commitId());
            out.put("mergedPaths", result.mergedPaths());
            out.put("conflicts", result.conflicts());
            out.put("hasConflicts", result.hasConflicts());
            return out;
        }
    }

    public Map<String, Object> discardDraft(String draftId, String projectDirectory,
                                            String note, String actor, String sessionId)
            throws IOException, DraftException {
        Path project = requireProjectForDraft(draftId, projectDirectory);
        DraftAuthor author = new DraftAuthor(sessionId, cleanActor(actor), null, null);
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision rev = store.discard(draftId, note, author);
            invalidateProjectCache(project);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "discarded");
            out.put("draftId", draftId);
            out.put("revision", rev.revision());
            out.put("commitId", rev.commitId());
            return out;
        }
    }

    private void recordApplyInDiffIndex(Path project, ApplyRecord record, boolean revert) {
        try {
            new DraftDiffIndexFeed(project).recordApply(record, revert);
            if (diffIndexService != null) {
                diffIndexService.loadNewFromDisk();
            }
        } catch (Exception e) {
            log.debug("Could not record draft apply/revert in diff index: {}", e.getMessage());
        }
    }

    private Path requireProjectForDraft(String draftId, String projectDirectory) throws DraftException {
        Path project = resolveProjectForDraft(draftId, projectDirectory);
        if (project == null) {
            throw new DraftException("Draft not found: " + draftId);
        }
        return project;
    }

    public Path resolveProjectForDraft(String draftId, String projectDirectory) {
        for (Path project : discoverDraftProjects(projectDirectory)) {
            try (DraftStore store = DraftStore.open(project)) {
                store.head(draftId);
                return project;
            } catch (Exception ignored) { }
        }
        return null;
    }

    private static void addIfValid(Set<Path> out, String dir) {
        if (dir == null || dir.isBlank()) return;
        try {
            Path p = Path.of(dir.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) {
                out.add(p);
            }
        } catch (Exception ignored) { }
    }

    private String resolveConversationTitle(String sessionId) {
        return resolveConversationTitle(sessionId, true);
    }

    private String resolveConversationTitle(String sessionId, boolean allowAdapterLookup) {
        if (diffIndexService == null || sessionId == null || sessionId.isBlank()) {
            return null;
        }
        return diffIndexService.titleResolver().resolveTitle(sessionId, List.of("kompile"), allowAdapterLookup);
    }

    private static boolean matchesQuery(DraftCard card, String q) {
        if (card.draftId() != null && card.draftId().toLowerCase(Locale.ROOT).contains(q)) return true;
        if (card.title() != null && card.title().toLowerCase(Locale.ROOT).contains(q)) return true;
        if (card.sessionId() != null && card.sessionId().toLowerCase(Locale.ROOT).contains(q)) return true;
        if (card.conversationTitle() != null && card.conversationTitle().toLowerCase(Locale.ROOT).contains(q)) return true;
        if (card.agent() != null && card.agent().toLowerCase(Locale.ROOT).contains(q)) return true;
        if (card.model() != null && card.model().toLowerCase(Locale.ROOT).contains(q)) return true;
        if (card.paths() != null) {
            for (String p : card.paths()) {
                if (p != null && p.toLowerCase(Locale.ROOT).contains(q)) return true;
            }
        }
        return false;
    }

    private static void sortCards(List<DraftCard> cards, String sortBy, String sortDir) {
        boolean asc = "asc".equalsIgnoreCase(sortDir);
        String key = sortBy == null ? "updated" : sortBy.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        Comparator<String> text = Comparator.nullsLast(asc ? String.CASE_INSENSITIVE_ORDER : String.CASE_INSENSITIVE_ORDER.reversed());
        Comparator<DraftCard> cmp = switch (key) {
            case "session", "session_id", "conversation" -> Comparator.comparing(DraftCard::sessionId, text);
            case "title" -> Comparator.comparing(DraftCard::title, text);
            case "status" -> Comparator.comparing(DraftCard::status, text);
            case "agent" -> Comparator.comparing(DraftCard::agent, text);
            case "model" -> Comparator.comparing(DraftCard::model, text);
            case "revisions", "revision" -> asc
                    ? Comparator.comparingInt(DraftCard::revision)
                    : Comparator.comparingInt(DraftCard::revision).reversed();
            case "files", "file_count" -> asc
                    ? Comparator.comparingInt(DraftCard::fileCount)
                    : Comparator.comparingInt(DraftCard::fileCount).reversed();
            case "total_changes", "changes" -> asc
                    ? Comparator.comparingLong(c -> c.linesAdded() + c.linesRemoved())
                    : Comparator.comparingLong((DraftCard c) -> c.linesAdded() + c.linesRemoved()).reversed();
            default -> Comparator.comparing(DraftCard::updatedAt, text);
        };
        cards.sort(cmp.thenComparing(DraftCard::draftId, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
    }

    private static long countLines(String diff, char marker) {
        if (diff == null || diff.isEmpty()) return 0;
        String header = "" + marker + marker + marker;
        return diff.lines().filter(l -> !l.isEmpty() && l.charAt(0) == marker && !l.startsWith(header)).count();
    }

    private static String cleanActor(String actor) {
        if (actor != null && !actor.isBlank()) return actor.trim();
        String user = System.getProperty("user.name");
        return user != null && !user.isBlank() ? user : "web-reviewer";
    }

    public record DraftCard(
            String draftId,
            String title,
            String status,
            int revision,
            String headCommit,
            String shortCommit,
            String projectDirectory,
            String projectName,
            String sessionId,
            String conversationTitle,
            String agent,
            String model,
            String updatedAt,
            List<String> paths,
            int fileCount,
            long linesAdded,
            long linesRemoved,
            int appliesCount,
            String reviewStatus,
            int commentCount,
            int unresolvedCommentCount,
            int viewedFileCount
    ) {}

    public record DraftFileView(
            String path,
            String absolutePath,
            String changeType,
            String baseContent,
            String workContent,
            String unifiedDiff,
            long linesAdded,
            long linesRemoved
    ) {}

    public record DraftRevisionSummary(
            String commitId,
            String shortCommit,
            int revision,
            String title,
            String note,
            String status,
            String sessionId,
            String agent,
            String model,
            String timestamp,
            List<String> paths
    ) {}

    public record ApplyRecordView(
            String applyId,
            String commitId,
            String shortCommit,
            String draftId,
            String draftCommit,
            int revision,
            String sessionId,
            String agent,
            String model,
            String timestamp,
            boolean reverted,
            String revertCommit,
            List<String> paths
    ) {}

    public record DraftDetail(
            String draftId,
            String title,
            String status,
            int revision,
            String headCommit,
            String shortCommit,
            String note,
            String projectDirectory,
            String projectName,
            String sessionId,
            String conversationTitle,
            String agent,
            String model,
            String updatedAt,
            long linesAdded,
            long linesRemoved,
            List<DraftFileView> files,
            List<DraftRevisionSummary> revisions,
            List<ApplyRecordView> applies,
            CodeReviewStore.CodeReview review,
            List<DiffIndexEntry> diffIndexEntries
    ) {}
}
