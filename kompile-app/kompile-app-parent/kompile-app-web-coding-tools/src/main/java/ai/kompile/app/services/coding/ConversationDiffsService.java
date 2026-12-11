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

import ai.kompile.app.services.coding.BuildProvenanceWebService.BuildRecordView;
import ai.kompile.app.services.coding.BuildProvenanceWebService.SessionBuildCounts;
import ai.kompile.app.services.coding.CodeReviewStore.CodeReview;
import ai.kompile.app.services.coding.DraftsWebService.DraftCard;
import ai.kompile.app.services.coding.ScriptRunsWebService.ScriptRunView;
import ai.kompile.app.services.coding.ScriptRunsWebService.SessionScriptCounts;
import ai.kompile.app.services.coding.TestMilestonesWebService.SessionMilestoneCounts;
import ai.kompile.app.services.coding.TestMilestonesWebService.TestMilestoneView;
import ai.kompile.app.services.diffindex.ConversationTitleResolver;
import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Aggregates Diff Index edits, JGit Drafts, transcript conversation metadata/turns, and
 * persisted {@link CodeReview} state into GitHub-PR-style Conversation Review threads.
 */
@Service
public class ConversationDiffsService {

    private static final Logger log = LoggerFactory.getLogger(ConversationDiffsService.class);
    private static final long DISK_SYNC_TTL_MS = 5_000L;
    private static final int MAX_TRANSCRIPT_TURNS = 200;
    private static final int MAX_ADAPTER_TITLE_LOOKUPS_PER_LIST = 25;
    private static final int COMPACT_MAX_TEST_MILESTONES = 100;
    private static final int FILE_DIFF_CACHE_MAX = 32;

    private final DiffIndexService diffIndexService;
    private final DraftsWebService draftsWebService;
    private final CodeReviewStore codeReviewStore;
    private final BuildProvenanceWebService buildProvenanceWebService;
    private final ScriptRunsWebService scriptRunsWebService;
    private final TestMilestonesWebService testMilestonesWebService;
    private final Supplier<ChatSourceRegistry> registrySupplier;
    private final ConversationTitleResolver titleResolver;

    private final AtomicLong lastDiskSyncAtMs = new AtomicLong(0L);
    private final Map<String, ConversationFileDiff> fileDiffCache = Collections.synchronizedMap(
            new LinkedHashMap<>(FILE_DIFF_CACHE_MAX, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ConversationFileDiff> eldest) {
                    return size() > FILE_DIFF_CACHE_MAX;
                }
            });

    @Autowired
    public ConversationDiffsService(
            @Autowired(required = false) DiffIndexService diffIndexService,
            DraftsWebService draftsWebService,
            CodeReviewStore codeReviewStore,
            @Autowired(required = false) BuildProvenanceWebService buildProvenanceWebService,
            @Autowired(required = false) ScriptRunsWebService scriptRunsWebService,
            @Autowired(required = false) TestMilestonesWebService testMilestonesWebService) {
        this(diffIndexService, draftsWebService, codeReviewStore,
                buildProvenanceWebService, scriptRunsWebService, testMilestonesWebService,
                ChatSourceRegistry::getInstance,
                diffIndexService != null ? diffIndexService.titleResolver() : new ConversationTitleResolver());
    }

    ConversationDiffsService(
            DiffIndexService diffIndexService,
            DraftsWebService draftsWebService,
            CodeReviewStore codeReviewStore,
            Supplier<ChatSourceRegistry> registrySupplier) {
        this(diffIndexService, draftsWebService, codeReviewStore, null, null, null, registrySupplier,
                new ConversationTitleResolver(registrySupplier));
    }

    ConversationDiffsService(
            DiffIndexService diffIndexService,
            DraftsWebService draftsWebService,
            CodeReviewStore codeReviewStore,
            BuildProvenanceWebService buildProvenanceWebService,
            ScriptRunsWebService scriptRunsWebService,
            Supplier<ChatSourceRegistry> registrySupplier) {
        this(diffIndexService, draftsWebService, codeReviewStore,
                buildProvenanceWebService, scriptRunsWebService, null, registrySupplier,
                new ConversationTitleResolver(registrySupplier));
    }

    private ConversationDiffsService(
            DiffIndexService diffIndexService,
            DraftsWebService draftsWebService,
            CodeReviewStore codeReviewStore,
            BuildProvenanceWebService buildProvenanceWebService,
            ScriptRunsWebService scriptRunsWebService,
            TestMilestonesWebService testMilestonesWebService,
            Supplier<ChatSourceRegistry> registrySupplier,
            ConversationTitleResolver titleResolver) {
        this.diffIndexService = diffIndexService;
        this.draftsWebService = draftsWebService;
        this.codeReviewStore = codeReviewStore;
        this.buildProvenanceWebService = buildProvenanceWebService;
        this.scriptRunsWebService = scriptRunsWebService;
        this.testMilestonesWebService = testMilestonesWebService;
        this.registrySupplier = registrySupplier != null ? registrySupplier : ChatSourceRegistry::getInstance;
        this.titleResolver = titleResolver != null ? titleResolver : new ConversationTitleResolver(this.registrySupplier);
    }

    public List<ConversationReviewSummary> listConversations(
            String projectDirectory, String agent, String source, String model,
            String reviewStatus, Boolean hasDrafts, String query,
            String sortBy, String sortDir, Integer limit) {
        return listConversations(projectDirectory, agent, source, model, reviewStatus,
                hasDrafts, query, null, sortBy, sortDir, limit);
    }

    public List<ConversationReviewSummary> listConversations(
            String projectDirectory, String agent, String source, String model,
            String reviewStatus, Boolean hasDrafts, String query, String sessionId,
            String sortBy, String sortDir, Integer limit) {

        syncDiffIndexDebounced();

        String sessionNeedle = sessionId == null || sessionId.isBlank()
                ? null : sessionId.trim().toLowerCase(Locale.ROOT);
        String q = query == null || query.isBlank() ? null : query.trim().toLowerCase(Locale.ROOT);

        Map<String, SessionAccumulator> bySession = new LinkedHashMap<>();

        if (diffIndexService != null) {
            // Fast pure-in-memory session aggregation (zero per-entry disk hydration).
            for (Map<String, Object> s : diffIndexService.listSessions()) {
                String sid = asString(s.get("sessionId"));
                if (sid == null || sid.isBlank()) continue;
                if (sessionNeedle != null && !sid.toLowerCase(Locale.ROOT).contains(sessionNeedle)) {
                    continue;
                }
                Set<String> sAgents = asStringSet(s.get("agents"));
                Set<String> sSources = asStringSet(s.get("sources"));
                Set<String> sProjects = asStringSet(s.get("projects"));
                Set<String> sModels = asStringSet(s.get("models"));
                if (agent != null && !agent.isBlank() && !sAgents.contains(agent)) continue;
                if (source != null && !source.isBlank() && !sSources.contains(source)) continue;
                if (projectDirectory != null && !projectDirectory.isBlank()
                        && sProjects.stream().noneMatch(p -> p.equals(projectDirectory)
                        || p.startsWith(projectDirectory + "/"))) {
                    continue;
                }
                if (model != null && !model.isBlank()
                        && sModels.stream().noneMatch(m -> m.equalsIgnoreCase(model))) {
                    continue;
                }
                SessionAccumulator acc = bySession.computeIfAbsent(sid, SessionAccumulator::new);
                acc.addSessionAggregate(s, sAgents, sSources, sProjects, sModels);
            }
        }

        List<DraftCard> drafts = draftsWebService.listDrafts(
                projectDirectory, null, null, agent, model, null, "updated", "desc");
        for (DraftCard d : drafts) {
            String sid = d.sessionId() != null && !d.sessionId().isBlank()
                    ? d.sessionId()
                    : "draft:" + d.draftId();
            if (sessionNeedle != null && !sid.toLowerCase(Locale.ROOT).contains(sessionNeedle)) {
                continue;
            }
            if (source != null && !source.isBlank() && !"kompile-draft".equalsIgnoreCase(source)) {
                if (!bySession.containsKey(sid)) continue;
            }
            SessionAccumulator acc = bySession.computeIfAbsent(sid, SessionAccumulator::new);
            acc.addDraft(d);
        }

        // Wait briefly on cold start when searching by title/query or filtering by UUID so titles are populated.
        boolean waitIfCold = (q != null || sessionNeedle != null);
        Map<String, ChatSessionSummary> transcriptIndex = titleResolver.summaries(waitIfCold);
        String normReviewStatus = reviewStatus != null && !reviewStatus.isBlank()
                ? CodeReviewStore.normalizeStatus(reviewStatus) : null;

        Map<String, SessionBuildCounts> buildCountsBySession = buildProvenanceWebService != null
                ? buildProvenanceWebService.summarizeBySession()
                : Map.of();
        Map<String, SessionScriptCounts> scriptCountsBySession = scriptRunsWebService != null
                ? scriptRunsWebService.summarizeBySession()
                : Map.of();
        Map<String, SessionMilestoneCounts> milestoneCountsBySession = testMilestonesWebService != null
                ? testMilestonesWebService.summarizeBySession()
                : Map.of();

        int targetedLookups = 0;
        List<ConversationReviewSummary> out = new ArrayList<>();
        for (SessionAccumulator acc : bySession.values()) {
            ChatSessionSummary chatMeta = transcriptIndex.get(acc.sessionId);
            boolean directUuidMatch = sessionNeedle != null
                    || (q != null && acc.sessionId.toLowerCase(Locale.ROOT).contains(q));
            boolean allowLookup = directUuidMatch && targetedLookups < MAX_ADAPTER_TITLE_LOOKUPS_PER_LIST;
            if (allowLookup && (chatMeta == null || !ConversationTitleResolver.isUsableTitle(chatMeta.title(), acc.sessionId))) {
                targetedLookups++;
            }
            String title = resolveDisplayTitle(acc, chatMeta, allowLookup);
            // The review lives in one of the projects the conversation touched (the UI writes to the first).
            CodeReview review = codeReviewStore.find(acc.projects, "session", acc.sessionId);

            if (normReviewStatus != null && !normReviewStatus.equals(review.status)) {
                continue;
            }
            if (Boolean.TRUE.equals(hasDrafts) && acc.drafts.isEmpty()) {
                continue;
            }

            Set<String> models = new LinkedHashSet<>(acc.models);
            if (chatMeta != null && chatMeta.model() != null && !chatMeta.model().isBlank()) {
                models.add(chatMeta.model());
            }

            int openDraftCount = (int) acc.drafts.stream()
                    .filter(d -> "open".equalsIgnoreCase(d.status()))
                    .count();

            SessionBuildCounts bc = buildCountsBySession.get(acc.sessionId);
            SessionScriptCounts sc = scriptCountsBySession.get(acc.sessionId);
            SessionMilestoneCounts mc = milestoneCountsBySession.get(acc.sessionId);

            ConversationReviewSummary item = new ConversationReviewSummary(
                    acc.sessionId,
                    title,
                    acc.primarySource(chatMeta),
                    acc.primaryAgent(chatMeta),
                    List.copyOf(acc.agents),
                    List.copyOf(acc.sources),
                    List.copyOf(models),
                    List.copyOf(acc.projects),
                    acc.diffCount(),
                    acc.drafts.size(),
                    openDraftCount,
                    acc.fileCount(),
                    acc.linesAdded,
                    acc.linesRemoved,
                    acc.firstTimestamp,
                    acc.lastTimestamp,
                    review.status,
                    review.totalCommentCount(),
                    (int) review.unresolvedCommentCount(),
                    review.viewedFileCount(),
                    chatMeta != null ? chatMeta.messageCount() : 0,
                    bc != null ? bc.total() : 0,
                    bc != null ? bc.failed() : 0,
                    sc != null ? sc.total() : 0,
                    sc != null ? sc.failed() : 0,
                    mc != null ? mc.total() : 0,
                    mc != null ? mc.failed() : 0
            );

            if (q != null && !matchesQuery(item, acc.files, q)) {
                continue;
            }
            out.add(item);
        }

        sortConversations(out, sortBy, sortDir);
        if (limit != null && limit > 0 && out.size() > limit) {
            return out.subList(0, limit);
        }
        return out;
    }

    private void syncDiffIndexDebounced() {
        if (diffIndexService == null) return;
        long now = System.currentTimeMillis();
        long prev = lastDiskSyncAtMs.get();
        if (now - prev >= DISK_SYNC_TTL_MS && lastDiskSyncAtMs.compareAndSet(prev, now)) {
            diffIndexService.loadNewFromDisk();
        }
    }

    private static String asString(Object o) {
        return o == null ? null : o.toString();
    }

    private static long asLong(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static int asInt(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static Set<String> asStringSet(Object o) {
        Set<String> out = new LinkedHashSet<>();
        if (o instanceof Iterable<?> it) {
            for (Object item : it) {
                if (item != null && !item.toString().isBlank()) {
                    out.add(item.toString());
                }
            }
        }
        return out;
    }

    private static final int MAX_COMBINED_DIFF_CHARS = 2 * 1024 * 1024;

    public ConversationReviewDetail getConversation(String sessionId) {
        return getConversation(sessionId, true);
    }

    /**
     * Load conversation review detail. When {@code includeContent} is false, returns the complete
     * file tree, edit timeline, drafts, turns, checks, and review metadata straight from the
     * in-memory diff catalog without reading thousands of per-entry diff JSON files from disk;
     * callers then hydrate individual files lazily via {@link #getConversationFileDiff(String, String)}.
     */
    public ConversationReviewDetail getConversation(String sessionId, boolean includeContent) {
        return getConversation(sessionId, includeContent, false);
    }

    /**
     * Load conversation review detail. When {@code compact} is true, strips redundant
     * session-constant fields from per-file entries, omits the duplicated top-level {@code entries}
     * list (clients derive it from {@code files[*].entries}), and caps eagerly returned
     * {@code testMilestones} while keeping full counts in {@code summary}.
     */
    public ConversationReviewDetail getConversation(String sessionId, boolean includeContent, boolean compact) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        syncDiffIndexDebounced();

        String resolvedSessionId = sessionId.trim();
        if (diffIndexService != null && !resolvedSessionId.startsWith("draft:")) {
            String unique = diffIndexService.resolveUniqueSessionId(resolvedSessionId);
            if (unique != null) {
                resolvedSessionId = unique;
            }
        }

        List<DiffIndexEntry> entries = diffIndexService != null
                ? diffIndexService.sessionEntries(resolvedSessionId, includeContent)
                : List.of();

        List<DraftCard> drafts;
        if (resolvedSessionId.startsWith("draft:")) {
            String draftId = resolvedSessionId.substring("draft:".length());
            drafts = draftsWebService.listDrafts(null, null, null, null, null, draftId, "updated", "desc")
                    .stream().filter(d -> draftId.equals(d.draftId())).toList();
        } else {
            drafts = draftsWebService.listDrafts(null, null, resolvedSessionId, null, null, null, "updated", "desc");
        }

        List<BuildRecordView> builds = buildProvenanceWebService != null && !resolvedSessionId.startsWith("draft:")
                ? buildProvenanceWebService.listBuildsForSession(resolvedSessionId)
                : List.of();
        List<ScriptRunView> scriptRuns = scriptRunsWebService != null && !resolvedSessionId.startsWith("draft:")
                ? scriptRunsWebService.listRunsForSession(resolvedSessionId)
                : List.of();
        List<TestMilestoneView> testMilestones = testMilestonesWebService != null && !resolvedSessionId.startsWith("draft:")
                ? testMilestonesWebService.listMilestonesForSession(resolvedSessionId)
                : List.of();

        if (entries.isEmpty() && drafts.isEmpty() && builds.isEmpty() && scriptRuns.isEmpty() && testMilestones.isEmpty()) {
            return null;
        }

        SessionAccumulator acc = new SessionAccumulator(resolvedSessionId);
        for (DiffIndexEntry e : entries) {
            acc.addEntry(e);
        }
        for (DraftCard d : drafts) {
            acc.addDraft(d);
        }
        for (BuildRecordView b : builds) {
            if (b.projectDirectory() != null && !b.projectDirectory().isBlank()) {
                acc.projects.add(b.projectDirectory());
            }
            if (b.timestamp() != null) {
                acc.updateTimestamps(b.timestamp(), null, null);
            }
        }
        for (ScriptRunView r : scriptRuns) {
            if (r.projectDirectory() != null && !r.projectDirectory().isBlank()) {
                acc.projects.add(r.projectDirectory());
            }
            if (r.timestamp() != null) {
                acc.updateTimestamps(r.timestamp(), null, null);
            }
        }
        for (TestMilestoneView m : testMilestones) {
            if (m.projectDirectory() != null && !m.projectDirectory().isBlank()) {
                acc.projects.add(m.projectDirectory());
            }
            if (m.timestamp() != null) {
                acc.updateTimestamps(m.timestamp(), null, null);
            }
        }

        ChatSessionSummary chatMeta = titleResolver.findSummary(resolvedSessionId, true);
        String title = resolveDisplayTitle(acc, chatMeta, true);
        CodeReview review = codeReviewStore.find(acc.projects, "session", resolvedSessionId);

        // Group edits by filePath in chronological order (oldest -> newest) so the PR reviewer
        // can inspect per-file history and cumulative diffstat.
        Map<String, List<DiffIndexEntry>> entriesByFile = new LinkedHashMap<>();
        List<DiffIndexEntry> chronological = new ArrayList<>(entries);
        chronological.sort(Comparator.comparing(e -> e.getTimestamp() == null ? "" : e.getTimestamp()));
        for (DiffIndexEntry e : chronological) {
            String fp = e.getFilePath() != null && !e.getFilePath().isBlank() ? e.getFilePath() : "(unknown)";
            entriesByFile.computeIfAbsent(fp, k -> new ArrayList<>()).add(e);
        }

        String primaryProject = acc.projects.isEmpty() ? null : acc.projects.iterator().next();
        List<ConversationFileGroup> fileGroups = new ArrayList<>();
        for (Map.Entry<String, List<DiffIndexEntry>> fg : entriesByFile.entrySet()) {
            String filePath = fg.getKey();
            List<DiffIndexEntry> fileEntries = fg.getValue();
            long added = fileEntries.stream().mapToLong(DiffIndexEntry::getLinesAdded).sum();
            long removed = fileEntries.stream().mapToLong(DiffIndexEntry::getLinesRemoved).sum();
            Set<String> fAgents = new LinkedHashSet<>();
            Set<String> fModels = new LinkedHashSet<>();
            Set<String> fDraftIds = new LinkedHashSet<>();
            StringBuilder combinedDiff = new StringBuilder();
            String changeType = "MODIFIED";

            List<DiffIndexEntry> compactFileEntries = new ArrayList<>(fileEntries.size());
            for (int i = 0; i < fileEntries.size(); i++) {
                DiffIndexEntry fe = fileEntries.get(i);
                if (fe.getAgent() != null) fAgents.add(fe.getAgent());
                if (fe.getModel() != null && !fe.getModel().isBlank()) fModels.add(fe.getModel());
                if (fe.getDraftId() != null && !fe.getDraftId().isBlank()) fDraftIds.add(fe.getDraftId());
                if (i == 0 && "write".equalsIgnoreCase(fe.getDiffType())
                        && (includeContent
                            ? (fe.getOldString() == null || fe.getOldString().isEmpty())
                            : fe.getLinesRemoved() == 0)) {
                    changeType = "ADDED";
                }
                if (includeContent) {
                    if (fe.getUnifiedDiff() != null && !fe.getUnifiedDiff().isBlank()
                            && combinedDiff.length() < MAX_COMBINED_DIFF_CHARS) {
                        if (combinedDiff.length() > 0) combinedDiff.append("\n");
                        int remaining = MAX_COMBINED_DIFF_CHARS - combinedDiff.length();
                        if (fe.getUnifiedDiff().length() <= remaining) {
                            combinedDiff.append(fe.getUnifiedDiff());
                        } else {
                            combinedDiff.append(fe.getUnifiedDiff(), 0, remaining);
                        }
                    }
                    compactFileEntries.add(compact
                            ? slimEntryForFileGroup(DiffIndexService.stripRedundantRawStrings(fe), true)
                            : DiffIndexService.stripRedundantRawStrings(fe));
                } else {
                    compactFileEntries.add(compact ? slimEntryForFileGroup(fe, false) : fe);
                }
            }

            long commentCount = review.comments.stream()
                    .filter(c -> filePath.equals(c.filePath))
                    .count();
            long unresolvedCount = review.comments.stream()
                    .filter(c -> filePath.equals(c.filePath) && !c.resolved)
                    .count();
            boolean viewed = Boolean.TRUE.equals(review.viewedFiles.get(filePath));

            fileGroups.add(new ConversationFileGroup(
                    filePath,
                    toDisplayPath(filePath, primaryProject),
                    changeType,
                    added,
                    removed,
                    fileEntries.size(),
                    List.copyOf(fAgents),
                    List.copyOf(fModels),
                    List.copyOf(fDraftIds),
                    includeContent ? combinedDiff.toString() : "",
                    compactFileEntries,
                    viewed,
                    (int) commentCount,
                    (int) unresolvedCount,
                    List.of()
            ));
        }

        List<TranscriptTurnView> rawTurns = loadTranscriptTurns(resolvedSessionId, acc.sources, chatMeta);
        CorrelationResult correlated = correlateTurnsAndFiles(rawTurns, fileGroups, chronological);
        fileGroups = correlated.files();
        List<TranscriptTurnView> turns = correlated.turns();

        Set<String> models = new LinkedHashSet<>(acc.models);
        if (chatMeta != null && chatMeta.model() != null && !chatMeta.model().isBlank()) {
            models.add(chatMeta.model());
        }

        int openDraftCount = (int) drafts.stream()
                .filter(d -> "open".equalsIgnoreCase(d.status()))
                .count();

        int failedBuildCount = (int) builds.stream()
                .filter(b -> b.status() != null && !"success".equalsIgnoreCase(b.status()))
                .count();
        int failedScriptRunCount = (int) scriptRuns.stream()
                .filter(r -> r.status() != null
                        && !"success".equalsIgnoreCase(r.status())
                        && !"cached".equalsIgnoreCase(r.status()))
                .count();
        int failedMilestoneCount = (int) testMilestones.stream()
                .filter(m -> "failed".equalsIgnoreCase(m.outcome()))
                .count();

        ConversationReviewSummary summary = new ConversationReviewSummary(
                resolvedSessionId,
                title,
                acc.primarySource(chatMeta),
                acc.primaryAgent(chatMeta),
                List.copyOf(acc.agents),
                List.copyOf(acc.sources),
                List.copyOf(models),
                List.copyOf(acc.projects),
                entries.size(),
                drafts.size(),
                openDraftCount,
                fileGroups.size(),
                acc.linesAdded,
                acc.linesRemoved,
                acc.firstTimestamp,
                acc.lastTimestamp,
                review.status,
                review.totalCommentCount(),
                (int) review.unresolvedCommentCount(),
                review.viewedFileCount(),
                turns.size(),
                builds.size(),
                failedBuildCount,
                scriptRuns.size(),
                failedScriptRunCount,
                testMilestones.size(),
                failedMilestoneCount
        );

        String webChatUrl = detectWebChatUrl();

        // Avoid duplicating full diff bodies a third time inside detail.entries; per-file diffs
        // already live on fileGroups (when includeContent=true) or load lazily via /file-diff.
        // In compact mode, omit top-level entries completely (the SPA builds its index from fileGroups)
        // and bound testMilestones (summary.testMilestoneCount keeps the exact total).
        List<DiffIndexEntry> timelineEntries = compact
                ? List.of()
                : (includeContent
                        ? chronological.stream().map(DiffIndexService::stripRedundantRawStrings).toList()
                        : chronological);
        List<TestMilestoneView> returnedMilestones = (compact && testMilestones.size() > COMPACT_MAX_TEST_MILESTONES)
                ? testMilestones.subList(0, COMPACT_MAX_TEST_MILESTONES)
                : testMilestones;

        return new ConversationReviewDetail(
                summary,
                fileGroups,
                timelineEntries,
                drafts,
                turns,
                review,
                webChatUrl,
                builds,
                scriptRuns,
                returnedMilestones
        );
    }

    /**
     * Lazily hydrates diff content for a single file within a conversation session, keeping
     * large multi-thousand-diff sessions instantaneous on initial load.
     */
    public ConversationFileDiff getConversationFileDiff(String sessionId, String filePath) {
        return getConversationFileDiff(sessionId, filePath, true);
    }

    /**
     * Lazily hydrates diff content for a single file within a conversation session.
     * When {@code includeEntryDiffs} is false, returns {@code combinedUnifiedDiff} alongside
     * metadata-only {@code entries} so individual entry diffs are not duplicated 2x over the wire;
     * callers can fetch any single edit step on demand via {@code /api/diff-index/entries/{id}}.
     */
    public ConversationFileDiff getConversationFileDiff(String sessionId, String filePath, boolean includeEntryDiffs) {
        if (sessionId == null || sessionId.isBlank() || filePath == null || filePath.isBlank() || diffIndexService == null) {
            return null;
        }
        syncDiffIndexDebounced();
        String resolvedSessionId = sessionId.trim();
        if (!resolvedSessionId.startsWith("draft:")) {
            String unique = diffIndexService.resolveUniqueSessionId(resolvedSessionId);
            if (unique != null) {
                resolvedSessionId = unique;
            }
        }
        String cacheKey = resolvedSessionId + "\0" + filePath + "\0" + includeEntryDiffs + "\0"
                + diffIndexService.getEntriesVersion();
        ConversationFileDiff cached = fileDiffCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        List<DiffIndexEntry> fileEntries = diffIndexService.sessionFileEntries(resolvedSessionId, filePath, true);
        if (fileEntries.isEmpty()) {
            return null;
        }
        StringBuilder combined = new StringBuilder();
        boolean truncated = false;
        for (DiffIndexEntry fe : fileEntries) {
            String ud = fe.getUnifiedDiff();
            if (ud != null && !ud.isBlank()) {
                if (combined.length() >= MAX_COMBINED_DIFF_CHARS) {
                    truncated = true;
                    break;
                }
                if (combined.length() > 0) {
                    combined.append("\n");
                }
                int remaining = MAX_COMBINED_DIFF_CHARS - combined.length();
                if (ud.length() <= remaining) {
                    combined.append(ud);
                } else {
                    combined.append(ud, 0, remaining);
                    truncated = true;
                    break;
                }
            }
        }
        List<DiffIndexEntry> returnedEntries;
        if (includeEntryDiffs) {
            returnedEntries = fileEntries;
        } else {
            returnedEntries = new ArrayList<>(fileEntries.size());
            for (DiffIndexEntry fe : fileEntries) {
                returnedEntries.add(slimEntryForFileGroup(fe, false));
            }
        }
        ConversationFileDiff result = new ConversationFileDiff(filePath, combined.toString(), returnedEntries, truncated);
        fileDiffCache.put(cacheKey, result);
        return result;
    }

    /**
     * Strips session-constant and parent-duplicated fields from a per-file entry so multi-thousand-diff
     * conversations don't repeat conversationTitle/filePath/projectDirectory/sessionFingerprint thousands of times.
     */
    private static DiffIndexEntry slimEntryForFileGroup(DiffIndexEntry e, boolean keepDiff) {
        return DiffIndexEntry.builder()
                .id(e.getId())
                .agent(e.getAgent())
                .source(e.getSource())
                .toolName(e.getToolName())
                .diffType(e.getDiffType())
                .oldString(keepDiff ? e.getOldString() : null)
                .newString(keepDiff ? e.getNewString() : null)
                .unifiedDiff(keepDiff ? e.getUnifiedDiff() : null)
                .timestamp(e.getTimestamp())
                .linesAdded(e.getLinesAdded())
                .linesRemoved(e.getLinesRemoved())
                .model(e.getModel())
                .draftId(e.getDraftId())
                .commitId(e.getCommitId())
                .build();
    }

    private List<TranscriptTurnView> loadTranscriptTurns(String sessionId, Set<String> sources,
                                                         ChatSessionSummary chatMeta) {
        if (sessionId.startsWith("draft:")) {
            return List.of();
        }
        ChatSourceRegistry registry = registrySupplier.get();
        if (registry == null || registry.size() == 0) {
            return List.of();
        }
        List<ChatSourceAdapter> candidates = new ArrayList<>();
        if (chatMeta != null && chatMeta.source() != null) {
            registry.find(chatMeta.source()).ifPresent(candidates::add);
        }
        for (String src : sources) {
            if ("kompile-draft".equalsIgnoreCase(src)) {
                registry.find("kompile").ifPresent(a -> {
                    if (!candidates.contains(a)) candidates.add(a);
                });
            } else {
                registry.find(src).ifPresent(a -> {
                    if (!candidates.contains(a)) candidates.add(a);
                });
            }
        }
        // Only fall back to scanning all adapters if we had no source hint at all.
        if (candidates.isEmpty()) {
            candidates.addAll(registry.all());
        }

        for (ChatSourceAdapter adapter : candidates) {
            try {
                List<ChatTurn> raw = adapter.readTurns(sessionId);
                if (raw != null && !raw.isEmpty()) {
                    List<TranscriptTurnView> out = new ArrayList<>();
                    int start = Math.max(0, raw.size() - MAX_TRANSCRIPT_TURNS);
                    for (int i = start; i < raw.size(); i++) {
                        ChatTurn t = raw.get(i);
                        String content = t.content() != null ? t.content() : "";
                        if (content.length() > 6000) {
                            content = content.substring(0, 6000) + "\n… (truncated)";
                        }
                        out.add(new TranscriptTurnView(
                                i,
                                t.role() != null ? t.role() : "unknown",
                                content,
                                t.timestamp() != null ? t.timestamp().toString() : null,
                                adapter.id(),
                                List.of(),
                                List.of()
                        ));
                    }
                    return out;
                }
            } catch (Exception e) {
                log.debug("Adapter {} could not read turns for {}: {}", adapter.id(), sessionId, e.getMessage());
            }
        }
        return List.of();
    }

    private String resolveDisplayTitle(SessionAccumulator acc, ChatSessionSummary chatMeta,
                                       boolean allowAdapterLookup) {
        if (chatMeta != null && ConversationTitleResolver.isUsableTitle(chatMeta.title(), acc.sessionId)) {
            return chatMeta.title().trim();
        }
        if (ConversationTitleResolver.isUsableTitle(acc.storedTitle, acc.sessionId)) {
            return acc.storedTitle.trim();
        }
        String resolved = titleResolver.resolveTitle(acc.sessionId, acc.sources, allowAdapterLookup);
        if (resolved != null && !resolved.isBlank()) {
            return resolved;
        }
        if (!acc.drafts.isEmpty() && acc.drafts.get(0).title() != null && !acc.drafts.get(0).title().isBlank()) {
            return acc.drafts.get(0).title();
        }
        if (!acc.files.isEmpty()) {
            String firstFile = acc.files.iterator().next();
            String fileName = Path.of(firstFile).getFileName() != null
                    ? Path.of(firstFile).getFileName().toString()
                    : firstFile;
            if (acc.files.size() == 1) {
                return "Changes in " + fileName;
            }
            return "Changes in " + fileName + " + " + (acc.files.size() - 1) + " more";
        }
        return "Conversation " + shortSessionId(acc.sessionId);
    }

    private static String resolveSessionKey(DiffIndexEntry e) {
        if (e.getSessionId() != null && !e.getSessionId().isBlank()) return e.getSessionId();
        if (e.getTranscriptId() != null && !e.getTranscriptId().isBlank()) return e.getTranscriptId();
        if (e.getDraftId() != null && !e.getDraftId().isBlank()) return "draft:" + e.getDraftId();
        return null;
    }

    private static String toDisplayPath(String filePath, String projectDirectory) {
        if (filePath == null) return "";
        if (projectDirectory != null && !projectDirectory.isBlank()) {
            String prefix = projectDirectory.endsWith("/") ? projectDirectory : projectDirectory + "/";
            if (filePath.startsWith(prefix)) {
                return filePath.substring(prefix.length());
            }
        }
        return filePath;
    }

    private static String shortSessionId(String id) {
        if (id == null) return "";
        return id.length() > 12 ? id.substring(0, 12) : id;
    }

    private static String detectWebChatUrl() {
        try {
            String prop = System.getProperty("kompile.chat.url");
            if (prop != null && !prop.isBlank()) return prop.trim();
            String env = System.getenv("KOMPILE_CHAT_URL");
            if (env != null && !env.isBlank()) return env.trim();
            return "http://localhost:8081";
        } catch (Exception e) {
            return "http://localhost:8081";
        }
    }

    private static boolean matchesQuery(ConversationReviewSummary item, Set<String> files, String q) {
        if (item.sessionId() != null && item.sessionId().toLowerCase(Locale.ROOT).contains(q)) return true;
        if (item.title() != null && item.title().toLowerCase(Locale.ROOT).contains(q)) return true;
        if (item.agent() != null && item.agent().toLowerCase(Locale.ROOT).contains(q)) return true;
        if (item.source() != null && item.source().toLowerCase(Locale.ROOT).contains(q)) return true;
        for (String m : item.models()) {
            if (m != null && m.toLowerCase(Locale.ROOT).contains(q)) return true;
        }
        for (String p : item.projects()) {
            if (p != null && p.toLowerCase(Locale.ROOT).contains(q)) return true;
        }
        for (String f : files) {
            if (f != null && f.toLowerCase(Locale.ROOT).contains(q)) return true;
        }
        return false;
    }

    private static void sortConversations(List<ConversationReviewSummary> list, String sortBy, String sortDir) {
        boolean asc = "asc".equalsIgnoreCase(sortDir);
        String key = sortBy == null ? "last_timestamp" : sortBy.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        Comparator<String> text = Comparator.nullsLast(asc ? String.CASE_INSENSITIVE_ORDER : String.CASE_INSENSITIVE_ORDER.reversed());
        Comparator<ConversationReviewSummary> cmp = switch (key) {
            case "first_timestamp", "oldest" -> Comparator.comparing(ConversationReviewSummary::firstTimestamp, text);
            case "title", "conversation" -> Comparator.comparing(ConversationReviewSummary::title, text);
            case "session", "session_id" -> Comparator.comparing(ConversationReviewSummary::sessionId, text);
            case "agent" -> Comparator.comparing(ConversationReviewSummary::agent, text);
            case "review_status", "status" -> Comparator.comparing(ConversationReviewSummary::reviewStatus, text);
            case "lines_added" -> asc
                    ? Comparator.comparingLong(ConversationReviewSummary::linesAdded)
                    : Comparator.comparingLong(ConversationReviewSummary::linesAdded).reversed();
            case "lines_removed" -> asc
                    ? Comparator.comparingLong(ConversationReviewSummary::linesRemoved)
                    : Comparator.comparingLong(ConversationReviewSummary::linesRemoved).reversed();
            case "total_changes", "changes" -> asc
                    ? Comparator.comparingLong(c -> c.linesAdded() + c.linesRemoved())
                    : Comparator.comparingLong((ConversationReviewSummary c) -> c.linesAdded() + c.linesRemoved()).reversed();
            case "files", "file_count" -> asc
                    ? Comparator.comparingInt(ConversationReviewSummary::fileCount)
                    : Comparator.comparingInt(ConversationReviewSummary::fileCount).reversed();
            case "edits", "entry_count", "diff_count" -> asc
                    ? Comparator.comparingInt(ConversationReviewSummary::diffCount)
                    : Comparator.comparingInt(ConversationReviewSummary::diffCount).reversed();
            case "drafts", "draft_count" -> asc
                    ? Comparator.comparingInt(ConversationReviewSummary::draftCount)
                    : Comparator.comparingInt(ConversationReviewSummary::draftCount).reversed();
            default -> Comparator.comparing(ConversationReviewSummary::lastTimestamp, text);
        };
        list.sort(cmp.thenComparing(ConversationReviewSummary::sessionId, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)));
    }

    private static final class SessionAccumulator {
        final String sessionId;
        final List<DiffIndexEntry> entries = new ArrayList<>();
        final List<DraftCard> drafts = new ArrayList<>();
        final Set<String> agents = new LinkedHashSet<>();
        final Set<String> sources = new LinkedHashSet<>();
        final Set<String> models = new LinkedHashSet<>();
        final Set<String> projects = new LinkedHashSet<>();
        final Set<String> files = new LinkedHashSet<>();
        int aggregatedEntryCount = 0;
        int aggregatedFileCount = 0;
        long linesAdded = 0;
        long linesRemoved = 0;
        String firstTimestamp;
        String lastTimestamp;
        String latestAgent;
        String latestSource;
        String storedTitle;

        SessionAccumulator(String sessionId) {
            this.sessionId = sessionId;
        }

        void addSessionAggregate(Map<String, Object> s, Set<String> sAgents, Set<String> sSources,
                                 Set<String> sProjects, Set<String> sModels) {
            aggregatedEntryCount += asInt(s.get("entryCount"));
            aggregatedFileCount = Math.max(aggregatedFileCount, asInt(s.get("fileCount")));
            String ct = asString(s.get("conversationTitle"));
            if (storedTitle == null && ConversationTitleResolver.isUsableTitle(ct, sessionId)) {
                storedTitle = ct.trim();
            }
            agents.addAll(sAgents);
            sources.addAll(sSources);
            projects.addAll(sProjects);
            models.addAll(sModels);
            linesAdded += asLong(s.get("totalLinesAdded"));
            linesRemoved += asLong(s.get("totalLinesRemoved"));
            String first = asString(s.get("firstTimestamp"));
            String last = asString(s.get("lastTimestamp"));
            String primaryAgent = asString(s.get("agent"));
            String primarySource = sSources.isEmpty() ? null : sSources.iterator().next();
            if (first != null && (firstTimestamp == null || first.compareTo(firstTimestamp) < 0)) {
                firstTimestamp = first;
            }
            updateTimestamps(last, primaryAgent, primarySource);
        }

        int diffCount() {
            return Math.max(entries.size(), aggregatedEntryCount);
        }

        int fileCount() {
            return Math.max(files.size(), aggregatedFileCount);
        }

        void addEntry(DiffIndexEntry e) {
            entries.add(e);
            if (storedTitle == null && ConversationTitleResolver.isUsableTitle(e.getConversationTitle(), sessionId)) {
                storedTitle = e.getConversationTitle().trim();
            }
            if (e.getAgent() != null && !e.getAgent().isBlank()) agents.add(e.getAgent());
            if (e.getSource() != null && !e.getSource().isBlank()) sources.add(e.getSource());
            if (e.getModel() != null && !e.getModel().isBlank()) models.add(e.getModel());
            if (e.getProjectDirectory() != null && !e.getProjectDirectory().isBlank()) projects.add(e.getProjectDirectory());
            if (e.getFilePath() != null && !e.getFilePath().isBlank()) files.add(e.getFilePath());
            linesAdded += e.getLinesAdded();
            linesRemoved += e.getLinesRemoved();
            updateTimestamps(e.getTimestamp(), e.getAgent(), e.getSource());
        }

        void addDraft(DraftCard d) {
            drafts.add(d);
            if (d.agent() != null && !d.agent().isBlank()) agents.add(d.agent());
            sources.add("kompile-draft");
            if (d.model() != null && !d.model().isBlank()) models.add(d.model());
            if (d.projectDirectory() != null && !d.projectDirectory().isBlank()) projects.add(d.projectDirectory());
            if (d.paths() != null) {
                for (String p : d.paths()) {
                    if (p != null && !p.isBlank()) {
                        files.add(d.projectDirectory() != null ? Path.of(d.projectDirectory()).resolve(p).toString() : p);
                    }
                }
            }
            if (diffCount() == 0) {
                linesAdded += d.linesAdded();
                linesRemoved += d.linesRemoved();
            }
            updateTimestamps(d.updatedAt(), d.agent(), "kompile-draft");
        }

        void updateTimestamps(String ts, String agent, String source) {
            if (ts == null || ts.isBlank()) return;
            if (firstTimestamp == null || ts.compareTo(firstTimestamp) < 0) {
                firstTimestamp = ts;
            }
            if (lastTimestamp == null || ts.compareTo(lastTimestamp) >= 0) {
                lastTimestamp = ts;
                if (agent != null && !agent.isBlank()) latestAgent = agent;
                if (source != null && !source.isBlank()) latestSource = source;
            }
        }

        String primaryAgent(ChatSessionSummary meta) {
            if (latestAgent != null) return latestAgent;
            if (!agents.isEmpty()) return agents.iterator().next();
            return meta != null ? meta.agent() : null;
        }

        String primarySource(ChatSessionSummary meta) {
            if (meta != null && meta.source() != null && !meta.source().isBlank()) return meta.source();
            if (latestSource != null) return latestSource;
            return sources.isEmpty() ? null : sources.iterator().next();
        }
    }

    public record ConversationReviewSummary(
            String sessionId,
            String title,
            String source,
            String agent,
            List<String> agents,
            List<String> sources,
            List<String> models,
            List<String> projects,
            int diffCount,
            int draftCount,
            int openDraftCount,
            int fileCount,
            long linesAdded,
            long linesRemoved,
            String firstTimestamp,
            String lastTimestamp,
            String reviewStatus,
            int commentCount,
            int unresolvedCommentCount,
            int viewedFileCount,
            int messageCount,
            int buildCount,
            int failedBuildCount,
            int scriptRunCount,
            int failedScriptRunCount,
            int milestoneCount,
            int failedMilestoneCount
    ) {}

    private record CorrelationResult(
            List<ConversationFileGroup> files,
            List<TranscriptTurnView> turns
    ) {}

    /**
     * Correlates conversation transcript turns with changed files using two complementary signals:
     * <ol>
     *   <li>Timestamp proximity: assigns each {@link DiffIndexEntry} to the most recent turn whose
     *       timestamp precedes (or closely surrounds) the edit.</li>
     *   <li>Path/basename mentions: links turns whose text explicitly references a changed file's
     *       path, display path, or filename.</li>
     * </ol>
     * When an assistant turn is linked to a file, its immediately preceding user turn is also added
     * to the file's {@code relatedTurnIndices} so reviewers see the prompt alongside the edit.
     */
    private static CorrelationResult correlateTurnsAndFiles(List<TranscriptTurnView> turns,
                                                            List<ConversationFileGroup> files,
                                                            List<DiffIndexEntry> chronologicalEntries) {
        if (turns.isEmpty() || files.isEmpty()) {
            return new CorrelationResult(files, turns);
        }

        Map<Integer, Set<String>> filesByTurnPos = new LinkedHashMap<>();
        Map<Integer, Set<String>> entryIdsByTurnPos = new LinkedHashMap<>();
        Map<String, Set<Integer>> turnIndicesByFile = new LinkedHashMap<>();

        List<Instant> turnInstants = new ArrayList<>(turns.size());
        for (int i = 0; i < turns.size(); i++) {
            turnInstants.add(parseInstant(turns.get(i).timestamp()));
            filesByTurnPos.put(i, new LinkedHashSet<>());
            entryIdsByTurnPos.put(i, new LinkedHashSet<>());
        }
        for (ConversationFileGroup fg : files) {
            turnIndicesByFile.put(fg.filePath(), new TreeSet<>());
        }

        // 1. Timestamp window correlation from DiffIndexEntry -> turn
        for (DiffIndexEntry entry : chronologicalEntries) {
            String fp = entry.getFilePath() != null && !entry.getFilePath().isBlank()
                    ? entry.getFilePath() : "(unknown)";
            if (!turnIndicesByFile.containsKey(fp)) continue;
            Instant entryTs = parseInstant(entry.getTimestamp());
            if (entryTs == null) continue;

            int matchedPos = -1;
            for (int i = 0; i < turnInstants.size(); i++) {
                Instant tTs = turnInstants.get(i);
                if (tTs == null) continue;
                if (!tTs.isAfter(entryTs)) {
                    matchedPos = i;
                } else if (matchedPos == -1 && tTs.minusSeconds(60).isBefore(entryTs)) {
                    matchedPos = i;
                    break;
                }
            }
            if (matchedPos >= 0) {
                filesByTurnPos.get(matchedPos).add(fp);
                if (entry.getId() != null && !entry.getId().isBlank()) {
                    entryIdsByTurnPos.get(matchedPos).add(entry.getId());
                }
                addTurnAndPrompt(turnIndicesByFile.get(fp), turns, matchedPos);
            }
        }

        // 2. Content mention correlation (full path, display path, or filename >= 5 chars)
        List<FileMatchTokens> matchTokens = new ArrayList<>(files.size());
        for (ConversationFileGroup fg : files) {
            matchTokens.add(FileMatchTokens.from(fg.filePath(), fg.displayPath()));
        }
        for (int i = 0; i < turns.size(); i++) {
            String contentLower = turns.get(i).content() != null
                    ? turns.get(i).content().toLowerCase(Locale.ROOT)
                    : "";
            if (contentLower.isEmpty()) continue;
            for (FileMatchTokens tok : matchTokens) {
                if (tok.matches(contentLower)) {
                    filesByTurnPos.get(i).add(tok.filePath());
                    addTurnAndPrompt(turnIndicesByFile.get(tok.filePath()), turns, i);
                }
            }
        }

        List<ConversationFileGroup> enrichedFiles = new ArrayList<>(files.size());
        for (ConversationFileGroup fg : files) {
            Set<Integer> indices = turnIndicesByFile.getOrDefault(fg.filePath(), Set.of());
            enrichedFiles.add(new ConversationFileGroup(
                    fg.filePath(),
                    fg.displayPath(),
                    fg.changeType(),
                    fg.linesAdded(),
                    fg.linesRemoved(),
                    fg.editCount(),
                    fg.agents(),
                    fg.models(),
                    fg.draftIds(),
                    fg.combinedUnifiedDiff(),
                    fg.entries(),
                    fg.viewed(),
                    fg.commentCount(),
                    fg.unresolvedCommentCount(),
                    List.copyOf(indices)
            ));
        }

        List<TranscriptTurnView> enrichedTurns = new ArrayList<>(turns.size());
        for (int i = 0; i < turns.size(); i++) {
            TranscriptTurnView t = turns.get(i);
            enrichedTurns.add(new TranscriptTurnView(
                    t.index(),
                    t.role(),
                    t.content(),
                    t.timestamp(),
                    t.source(),
                    List.copyOf(filesByTurnPos.get(i)),
                    List.copyOf(entryIdsByTurnPos.get(i))
            ));
        }

        return new CorrelationResult(enrichedFiles, enrichedTurns);
    }

    private static void addTurnAndPrompt(Set<Integer> target, List<TranscriptTurnView> turns, int pos) {
        if (target == null || pos < 0 || pos >= turns.size()) return;
        TranscriptTurnView current = turns.get(pos);
        target.add(current.index());
        if (pos > 0 && !"user".equalsIgnoreCase(current.role())) {
            TranscriptTurnView prev = turns.get(pos - 1);
            if ("user".equalsIgnoreCase(prev.role())) {
                target.add(prev.index());
            }
        }
    }

    private static Instant parseInstant(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return Instant.parse(iso.trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    private record FileMatchTokens(String filePath, List<String> needles) {
        static FileMatchTokens from(String filePath, String displayPath) {
            Set<String> set = new LinkedHashSet<>();
            if (filePath != null && filePath.length() >= 5) {
                set.add(filePath.replace('\\', '/').toLowerCase(Locale.ROOT));
            }
            if (displayPath != null && displayPath.length() >= 5) {
                set.add(displayPath.replace('\\', '/').toLowerCase(Locale.ROOT));
            }
            String normalized = (displayPath != null && !displayPath.isBlank() ? displayPath : filePath);
            if (normalized != null) {
                String slash = normalized.replace('\\', '/');
                int last = slash.lastIndexOf('/');
                String base = last >= 0 ? slash.substring(last + 1) : slash;
                if (base.length() >= 5) {
                    set.add(base.toLowerCase(Locale.ROOT));
                }
            }
            return new FileMatchTokens(filePath, List.copyOf(set));
        }

        boolean matches(String lowerContent) {
            for (String n : needles) {
                if (lowerContent.contains(n)) return true;
            }
            return false;
        }
    }

    public record ConversationFileDiff(
            String filePath,
            String combinedUnifiedDiff,
            List<DiffIndexEntry> entries,
            boolean combinedTruncated
    ) {}

    public record ConversationFileGroup(
            String filePath,
            String displayPath,
            String changeType,
            long linesAdded,
            long linesRemoved,
            int editCount,
            List<String> agents,
            List<String> models,
            List<String> draftIds,
            String combinedUnifiedDiff,
            List<DiffIndexEntry> entries,
            boolean viewed,
            int commentCount,
            int unresolvedCommentCount,
            List<Integer> relatedTurnIndices
    ) {}

    public record TranscriptTurnView(
            int index,
            String role,
            String content,
            String timestamp,
            String source,
            List<String> touchedFiles,
            List<String> relatedEntryIds
    ) {}

    public record ConversationReviewDetail(
            ConversationReviewSummary summary,
            List<ConversationFileGroup> files,
            List<DiffIndexEntry> entries,
            List<DraftCard> drafts,
            List<TranscriptTurnView> turns,
            CodeReview review,
            String webChatUrl,
            List<BuildRecordView> builds,
            List<ScriptRunView> scriptRuns,
            List<TestMilestoneView> testMilestones
    ) {}
}
