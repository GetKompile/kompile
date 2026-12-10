/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.diffindex;

import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Resolves a windowed slice of the surrounding conversation transcript anchored to a specific
 * {@link DiffIndexEntry} or session edit timestamp/file, so diff viewers can display and browse
 * the conversation context right where a change happened without truncating long transcripts.
 */
public class TranscriptContextService {

    private static final Logger log = LoggerFactory.getLogger(TranscriptContextService.class);

    public static final int DEFAULT_BEFORE = 4;
    public static final int DEFAULT_AFTER = 4;
    public static final int DEFAULT_PAGE_COUNT = 12;
    public static final int MAX_SIDE_WINDOW = 100;
    public static final int MAX_WINDOW_SIZE = 200;
    public static final int MAX_TURN_CHARS = 12_000;

    private static final int MAX_CACHED_TRANSCRIPTS = 24;
    private static final int MAX_NEGATIVE_SESSIONS = 256;
    private static final long TRANSCRIPT_CACHE_TTL_MS = 30_000L;
    private static final long NEGATIVE_SESSION_TTL_MS = 120_000L;
    private static final long FILE_MATCH_BEFORE_MS = 30_000L;
    private static final long FILE_MATCH_AFTER_MS = 60_000L;
    private static final long FORWARD_BRACKET_MS = 120_000L;
    private static final int MAX_PRECEDING_PROMPT_LOOKBACK = 20;

    private record CachedTranscript(String adapterId, String transcriptId, List<ChatTurn> turns, long loadedAtMs) {
    }

    private record LoadedTranscript(String adapterId, String transcriptId, List<ChatTurn> turns) {
    }

    private record AnchorMatch(int index, String reason) {
    }

    private final DiffIndexService diffIndexService;
    private final ConversationTitleResolver titleResolver;
    private final Supplier<ChatSourceRegistry> registrySupplier;

    private final Map<String, CachedTranscript> transcriptCache = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_CACHED_TRANSCRIPTS + 1, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedTranscript> eldest) {
                    return size() > MAX_CACHED_TRANSCRIPTS;
                }
            });

    /** Dedicated negative-lookup cache so missing sessions never evict real cached transcripts. */
    private final Map<String, Long> negativeSessionCache = Collections.synchronizedMap(
            new LinkedHashMap<>(MAX_NEGATIVE_SESSIONS + 1, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > MAX_NEGATIVE_SESSIONS;
                }
            });

    public TranscriptContextService(DiffIndexService diffIndexService,
                                    ConversationTitleResolver titleResolver) {
        this(diffIndexService, titleResolver, ChatSourceRegistry::getInstance);
    }

    public TranscriptContextService(DiffIndexService diffIndexService,
                                    ConversationTitleResolver titleResolver,
                                    Supplier<ChatSourceRegistry> registrySupplier) {
        this.diffIndexService = diffIndexService;
        this.titleResolver = titleResolver != null ? titleResolver : new ConversationTitleResolver(registrySupplier);
        this.registrySupplier = registrySupplier != null ? registrySupplier : ChatSourceRegistry::getInstance;
    }

    /** Resolve surrounding transcript context anchored to a specific indexed diff entry ID. */
    public TranscriptContextResponse forEntry(String entryId,
                                              Integer before,
                                              Integer after,
                                              Integer startIndex,
                                              Integer count) {
        if (entryId == null || entryId.isBlank()) {
            return TranscriptContextResponse.unavailable(
                    null, null, null, null, entryId, null, null, "Missing diff entry id.");
        }
        DiffIndexEntry entry = diffIndexService != null ? diffIndexService.get(entryId) : null;
        if (entry == null) {
            return TranscriptContextResponse.unavailable(
                    null, null, null, null, entryId, null, null, "Diff entry not found.");
        }
        return forEntry(entry, before, after, startIndex, count);
    }

    /** Resolve surrounding transcript context anchored to a {@link DiffIndexEntry}. */
    public TranscriptContextResponse forEntry(DiffIndexEntry entry,
                                              Integer before,
                                              Integer after,
                                              Integer startIndex,
                                              Integer count) {
        Objects.requireNonNull(entry, "entry");
        List<String> sourceHints = collectSourceHints(entry.getSource(), entry.getAgent());
        return resolveContext(
                entry.getSessionId(),
                entry.getTranscriptId(),
                entry.getId(),
                entry.getTimestamp(),
                entry.getFilePath(),
                entry.getOldString(),
                entry.getNewString(),
                entry.getConversationTitle(),
                sourceHints,
                before,
                after,
                startIndex,
                count);
    }

    /**
     * Resolve surrounding transcript context for a session, optionally anchored by an {@code entryId},
     * {@code timestamp}, and/or {@code filePath}.
     */
    public TranscriptContextResponse forSession(String sessionId,
                                                String entryId,
                                                String timestamp,
                                                String filePath,
                                                String sourceHint,
                                                Integer before,
                                                Integer after,
                                                Integer startIndex,
                                                Integer count) {
        if (entryId != null && !entryId.isBlank() && diffIndexService != null) {
            DiffIndexEntry entry = diffIndexService.get(entryId);
            if (entry != null) {
                return forEntry(entry, before, after, startIndex, count);
            }
        }
        List<String> sourceHints = new ArrayList<>();
        if (sourceHint != null && !sourceHint.isBlank()) {
            sourceHints.add(sourceHint);
        }
        String transcriptId = null;
        String title = null;
        String oldString = null;
        String newString = null;
        String effectiveTimestamp = timestamp;
        String effectiveFilePath = filePath;

        if (diffIndexService != null && sessionId != null && !sessionId.isBlank()) {
            // Metadata-only lookup avoids hydrating thousands of diff JSON files from disk.
            List<DiffIndexEntry> sessionEntries = diffIndexService.sessionEntries(sessionId, false);
            DiffIndexEntry bestMatch = pickMatchingSessionEntry(sessionEntries, filePath, timestamp);
            if (bestMatch != null) {
                if (bestMatch.getTranscriptId() != null && !bestMatch.getTranscriptId().isBlank()) {
                    transcriptId = bestMatch.getTranscriptId();
                }
                if (bestMatch.getConversationTitle() != null && !bestMatch.getConversationTitle().isBlank()) {
                    title = bestMatch.getConversationTitle();
                }
                if (bestMatch.getSource() != null && !bestMatch.getSource().isBlank()) {
                    sourceHints.add(bestMatch.getSource());
                }
                if (effectiveTimestamp == null || effectiveTimestamp.isBlank()) {
                    effectiveTimestamp = bestMatch.getTimestamp();
                }
                if (effectiveFilePath == null || effectiveFilePath.isBlank()) {
                    effectiveFilePath = bestMatch.getFilePath();
                }
                if (entryId == null || entryId.isBlank()) {
                    entryId = bestMatch.getId();
                }
                // Hydrate only the single matched entry when needed for content-snippet anchoring.
                if (bestMatch.getId() != null && !isNegativelyCached(sessionId, transcriptId)) {
                    DiffIndexEntry hydrated = diffIndexService.get(bestMatch.getId());
                    if (hydrated != null) {
                        oldString = hydrated.getOldString();
                        newString = hydrated.getNewString();
                    }
                }
            } else {
                for (DiffIndexEntry e : sessionEntries) {
                    if (e.getSource() != null && !e.getSource().isBlank()) {
                        sourceHints.add(e.getSource());
                    }
                    if (title == null && e.getConversationTitle() != null && !e.getConversationTitle().isBlank()) {
                        title = e.getConversationTitle();
                    }
                }
            }
        }

        return resolveContext(
                sessionId,
                transcriptId,
                entryId,
                effectiveTimestamp,
                effectiveFilePath,
                oldString,
                newString,
                title,
                sourceHints,
                before,
                after,
                startIndex,
                count);
    }

    /** Clear cached transcript turn lists (primarily for tests or forced refreshes). */
    public void clearCache() {
        transcriptCache.clear();
        negativeSessionCache.clear();
    }

    private boolean isNegativelyCached(String sessionId, String transcriptId) {
        long now = System.currentTimeMillis();
        String s = trimToNull(sessionId);
        String t = trimToNull(transcriptId);
        if (s != null) {
            Long negAt = negativeSessionCache.get(s);
            if (negAt == null || now - negAt >= NEGATIVE_SESSION_TTL_MS) {
                return false;
            }
        }
        if (t != null && !t.equals(s)) {
            Long negAt = negativeSessionCache.get(t);
            if (negAt == null || now - negAt >= NEGATIVE_SESSION_TTL_MS) {
                return false;
            }
        }
        return s != null || t != null;
    }

    private TranscriptContextResponse resolveContext(String sessionId,
                                                     String transcriptId,
                                                     String anchorEntryId,
                                                     String anchorTimestamp,
                                                     String anchorFilePath,
                                                     String oldString,
                                                     String newString,
                                                     String knownTitle,
                                                     List<String> sourceHints,
                                                     Integer beforeParam,
                                                     Integer afterParam,
                                                     Integer startIndexParam,
                                                     Integer countParam) {
        String cleanSession = trimToNull(sessionId);
        String cleanTranscript = trimToNull(transcriptId);
        if (cleanSession == null && cleanTranscript == null) {
            return TranscriptContextResponse.unavailable(
                    null, null, knownTitle, firstNonBlank(sourceHints),
                    anchorEntryId, anchorFilePath, anchorTimestamp,
                    "This change is not linked to a conversation transcript.");
        }

        String resolvedTitle = knownTitle;
        if (!ConversationTitleResolver.isUsableTitle(resolvedTitle, cleanSession)) {
            // Fast memory-only title lookup first so missing sessions never trigger 12-adapter scans.
            resolvedTitle = titleResolver.resolveTitle(
                    cleanSession != null ? cleanSession : cleanTranscript, sourceHints, false);
        }

        LoadedTranscript loaded = loadTranscript(cleanSession, cleanTranscript, sourceHints);
        if (loaded == null || loaded.turns().isEmpty()) {
            String targetId = cleanTranscript != null ? cleanTranscript : cleanSession;
            return TranscriptContextResponse.unavailable(
                    cleanSession,
                    cleanTranscript,
                    resolvedTitle,
                    firstNonBlank(sourceHints),
                    anchorEntryId,
                    anchorFilePath,
                    anchorTimestamp,
                    "No local transcript turns found for session " + targetId + ".");
        }
        if (!ConversationTitleResolver.isUsableTitle(resolvedTitle, cleanSession)) {
            resolvedTitle = titleResolver.resolveTitle(
                    loaded.transcriptId(), List.of(loaded.adapterId()), true);
        }

        List<ChatTurn> turns = loaded.turns();
        int totalTurns = turns.size();
        Long entryEpochMs = DiffIndexEntry.parseEpochMillis(anchorTimestamp);

        AnchorMatch anchor = resolveAnchor(turns, entryEpochMs, anchorFilePath, oldString, newString);
        int anchorIndex = anchor.index();
        int precedingPromptIndex = findPrecedingPrompt(turns, anchorIndex);

        int windowStart;
        int windowEnd;
        if (startIndexParam != null) {
            int count = clamp(countParam != null ? countParam : DEFAULT_PAGE_COUNT, 1, MAX_WINDOW_SIZE);
            windowStart = clamp(startIndexParam, 0, totalTurns - 1);
            windowEnd = Math.min(totalTurns - 1, windowStart + count - 1);
        } else {
            int before = clamp(beforeParam != null ? beforeParam : DEFAULT_BEFORE, 0, MAX_SIDE_WINDOW);
            int after = clamp(afterParam != null ? afterParam : DEFAULT_AFTER, 0, MAX_SIDE_WINDOW);
            windowStart = Math.max(0, anchorIndex - before);
            windowEnd = Math.min(totalTurns - 1, anchorIndex + after);
            if (windowEnd - windowStart + 1 > MAX_WINDOW_SIZE) {
                windowEnd = Math.min(totalTurns - 1, windowStart + MAX_WINDOW_SIZE - 1);
            }
        }

        Map<Integer, List<String>> relatedEntriesByTurn = new HashMap<>();
        Map<Integer, LinkedHashSet<String>> touchedFilesByTurn = new HashMap<>();
        correlateWindowEntries(cleanSession, anchorEntryId, anchorFilePath, anchorIndex,
                turns, windowStart, windowEnd, relatedEntriesByTurn, touchedFilesByTurn);

        List<TranscriptContextTurn> outTurns = new ArrayList<>(windowEnd - windowStart + 1);
        for (int i = windowStart; i <= windowEnd; i++) {
            ChatTurn turn = turns.get(i);
            String rawContent = turn.content() != null ? turn.content() : "";
            boolean truncated = rawContent.length() > MAX_TURN_CHARS;
            String content = truncated
                    ? rawContent.substring(0, MAX_TURN_CHARS) + "\n… [truncated]"
                    : rawContent;
            String role = normalizeRole(turn);
            String ts = turn.timestamp() != null ? turn.timestamp().toString() : null;
            List<String> relIds = relatedEntriesByTurn.getOrDefault(i, List.of());
            LinkedHashSet<String> filesSet = touchedFilesByTurn.get(i);
            List<String> touchedFiles = filesSet != null ? new ArrayList<>(filesSet) : List.of();
            outTurns.add(new TranscriptContextTurn(
                    i,
                    role,
                    content,
                    ts,
                    i == anchorIndex,
                    i == precedingPromptIndex,
                    truncated,
                    relIds,
                    touchedFiles));
        }

        return new TranscriptContextResponse(
                true,
                null,
                cleanSession,
                loaded.transcriptId(),
                resolvedTitle,
                loaded.adapterId(),
                anchorEntryId,
                anchorFilePath,
                anchorTimestamp,
                totalTurns,
                windowStart,
                windowEnd,
                anchorIndex,
                precedingPromptIndex,
                anchor.reason(),
                windowStart > 0,
                windowEnd < totalTurns - 1,
                outTurns);
    }

    private LoadedTranscript loadTranscript(String sessionId,
                                            String transcriptId,
                                            List<String> sourceHints) {
        ChatSourceRegistry registry;
        try {
            registry = registrySupplier.get();
        } catch (Exception e) {
            log.debug("Could not obtain ChatSourceRegistry: {}", e.getMessage());
            return null;
        }
        if (registry == null || registry.size() == 0) {
            return null;
        }

        List<String> candidateIds = new ArrayList<>(2);
        if (transcriptId != null && !transcriptId.startsWith("draft:")) {
            candidateIds.add(transcriptId);
        }
        if (sessionId != null && !sessionId.startsWith("draft:") && !candidateIds.contains(sessionId)) {
            candidateIds.add(sessionId);
        }
        if (candidateIds.isEmpty()) {
            return null;
        }

        List<ChatSourceAdapter> ordered = buildAdapterOrder(registry, sourceHints);
        long now = System.currentTimeMillis();

        for (String id : candidateIds) {
            Long negAt = negativeSessionCache.get(id);
            if (negAt != null && now - negAt < NEGATIVE_SESSION_TTL_MS) {
                continue;
            }
            for (ChatSourceAdapter adapter : ordered) {
                String cacheKey = adapter.id() + ":" + id;
                CachedTranscript cached = transcriptCache.get(cacheKey);
                if (cached != null && now - cached.loadedAtMs() < TRANSCRIPT_CACHE_TTL_MS) {
                    if (!cached.turns().isEmpty()) {
                        return new LoadedTranscript(cached.adapterId(), cached.transcriptId(), cached.turns());
                    }
                    continue;
                }
                try {
                    List<ChatTurn> turns = adapter.readTurns(id);
                    if (turns != null && !turns.isEmpty()) {
                        List<ChatTurn> copy = List.copyOf(turns);
                        negativeSessionCache.remove(id);
                        transcriptCache.put(cacheKey, new CachedTranscript(adapter.id(), id, copy, now));
                        return new LoadedTranscript(adapter.id(), id, copy);
                    }
                } catch (Exception e) {
                    log.debug("Adapter {} readTurns({}) failed: {}", adapter.id(), id, e.getMessage());
                }
            }
            negativeSessionCache.put(id, now);
        }
        return null;
    }

    /**
     * Try hinted adapters first for O(1) resolution; only fall back to remaining adapters if
     * the hinted adapter did not hold the transcript (e.g. a draft entry created during a
     * Claude Code or Antigravity session).
     */
    private static List<ChatSourceAdapter> buildAdapterOrder(ChatSourceRegistry registry,
                                                             List<String> sourceHints) {
        List<ChatSourceAdapter> ordered = new ArrayList<>();
        if (sourceHints != null) {
            for (String src : sourceHints) {
                if (src == null || src.isBlank()) continue;
                String normalized = ConversationTitleResolver.normalizeSourceHint(src);
                registry.find(normalized).ifPresent(a -> {
                    if (!ordered.contains(a)) ordered.add(a);
                });
            }
        }
        for (ChatSourceAdapter adapter : registry.all()) {
            if (!ordered.contains(adapter)) {
                ordered.add(adapter);
            }
        }
        return ordered;
    }

    static AnchorMatch resolveAnchor(List<ChatTurn> turns,
                                     Long entryEpochMs,
                                     String filePath,
                                     String oldString,
                                     String newString) {
        int n = turns.size();
        if (n == 0) {
            return new AnchorMatch(-1, "none");
        }

        String normPath = normalizePath(filePath);
        String baseName = basename(normPath);
        String snippet = extractDistinctiveSnippet(newString, oldString);

        boolean anyTurnTimestamp = false;
        long[] turnMs = new long[n];
        for (int i = 0; i < n; i++) {
            Instant ts = turns.get(i).timestamp();
            if (ts != null) {
                turnMs[i] = ts.toEpochMilli();
                anyTurnTimestamp = true;
            } else {
                turnMs[i] = Long.MIN_VALUE;
            }
        }

        if (entryEpochMs != null && anyTurnTimestamp) {
            int bestNearFileIdx = -1;
            long bestNearFileDist = Long.MAX_VALUE;

            int lastAtOrBeforeIdx = -1;
            int firstSoonAfterIdx = -1;
            int closestIdx = -1;
            long closestDist = Long.MAX_VALUE;

            for (int i = 0; i < n; i++) {
                long tms = turnMs[i];
                if (tms == Long.MIN_VALUE) continue;
                long delta = tms - entryEpochMs;
                long dist = Math.abs(delta);
                if (dist < closestDist) {
                    closestDist = dist;
                    closestIdx = i;
                }
                if (tms <= entryEpochMs) {
                    lastAtOrBeforeIdx = i;
                } else if (firstSoonAfterIdx < 0 && delta <= FORWARD_BRACKET_MS) {
                    firstSoonAfterIdx = i;
                }

                if (delta >= -FILE_MATCH_BEFORE_MS && delta <= FILE_MATCH_AFTER_MS
                        && turnMentionsChange(turns.get(i), normPath, baseName, snippet)) {
                    // Prefer assistant turns and turns closest to the edit timestamp
                    long weightedDist = dist + (turns.get(i).isUser() ? 2_000L : 0L);
                    if (weightedDist < bestNearFileDist) {
                        bestNearFileDist = weightedDist;
                        bestNearFileIdx = i;
                    }
                }
            }

            if (bestNearFileIdx >= 0) {
                return new AnchorMatch(bestNearFileIdx, "timestamp_file");
            }
            if (lastAtOrBeforeIdx >= 0) {
                return new AnchorMatch(lastAtOrBeforeIdx, "timestamp");
            }
            if (firstSoonAfterIdx >= 0) {
                return new AnchorMatch(firstSoonAfterIdx, "timestamp");
            }
            if (closestIdx >= 0) {
                return new AnchorMatch(closestIdx, "timestamp");
            }
        }

        // Timestamp-free fallback: match by full path, then basename, then distinctive snippet
        if (normPath != null) {
            int match = findLastTurnContaining(turns, normPath, true);
            if (match >= 0) return new AnchorMatch(match, "file_mention");
        }
        if (baseName != null) {
            int match = findLastTurnContaining(turns, baseName, true);
            if (match >= 0) return new AnchorMatch(match, "file_mention");
        }
        if (snippet != null) {
            int match = findLastTurnContaining(turns, snippet, false);
            if (match >= 0) return new AnchorMatch(match, "snippet");
        }
        return new AnchorMatch(n - 1, "latest");
    }

    private static int findPrecedingPrompt(List<ChatTurn> turns, int anchorIndex) {
        if (anchorIndex <= 0 || anchorIndex >= turns.size()) {
            return -1;
        }
        if (turns.get(anchorIndex).isUser()) {
            return -1;
        }
        int floor = Math.max(0, anchorIndex - MAX_PRECEDING_PROMPT_LOOKBACK);
        for (int i = anchorIndex - 1; i >= floor; i--) {
            if (turns.get(i).isUser()) {
                return i;
            }
        }
        return -1;
    }

    private void correlateWindowEntries(String sessionId,
                                        String anchorEntryId,
                                        String anchorFilePath,
                                        int anchorIndex,
                                        List<ChatTurn> turns,
                                        int windowStart,
                                        int windowEnd,
                                        Map<Integer, List<String>> relatedEntriesByTurn,
                                        Map<Integer, LinkedHashSet<String>> touchedFilesByTurn) {
        if (anchorIndex >= windowStart && anchorIndex <= windowEnd) {
            if (anchorEntryId != null && !anchorEntryId.isBlank()) {
                relatedEntriesByTurn.computeIfAbsent(anchorIndex, k -> new ArrayList<>()).add(anchorEntryId);
            }
            if (anchorFilePath != null && !anchorFilePath.isBlank()) {
                touchedFilesByTurn.computeIfAbsent(anchorIndex, k -> new LinkedHashSet<>()).add(anchorFilePath);
            }
        }

        if (diffIndexService == null || sessionId == null || sessionId.isBlank()) {
            return;
        }

        // Metadata-only lookup: correlation only inspects entry id, filePath, and cachedEpochMillis.
        List<DiffIndexEntry> sessionEntries = diffIndexService.sessionEntries(sessionId, false);
        if (sessionEntries.isEmpty()) {
            return;
        }

        long[] turnMs = new long[turns.size()];
        boolean hasTimestamps = false;
        for (int i = 0; i < turns.size(); i++) {
            Instant ts = turns.get(i).timestamp();
            if (ts != null) {
                turnMs[i] = ts.toEpochMilli();
                hasTimestamps = true;
            } else {
                turnMs[i] = Long.MIN_VALUE;
            }
        }

        for (DiffIndexEntry e : sessionEntries) {
            if (e == null || e.getId() == null) continue;
            if (e.getId().equals(anchorEntryId)) continue;
            int idx = locateEntryTurnFast(e, turns, turnMs, hasTimestamps, windowStart, windowEnd);
            if (idx >= windowStart && idx <= windowEnd) {
                relatedEntriesByTurn.computeIfAbsent(idx, k -> new ArrayList<>()).add(e.getId());
                if (e.getFilePath() != null && !e.getFilePath().isBlank()) {
                    touchedFilesByTurn.computeIfAbsent(idx, k -> new LinkedHashSet<>()).add(e.getFilePath());
                }
            }
        }
    }

    private static int locateEntryTurnFast(DiffIndexEntry entry,
                                           List<ChatTurn> turns,
                                           long[] turnMs,
                                           boolean hasTimestamps,
                                           int windowStart,
                                           int windowEnd) {
        Long entryMs = entry.cachedEpochMillis();
        if (hasTimestamps && entryMs != null) {
            int lastBefore = -1;
            int firstSoonAfter = -1;
            for (int i = 0; i < turnMs.length; i++) {
                long tms = turnMs[i];
                if (tms == Long.MIN_VALUE) continue;
                if (tms <= entryMs) {
                    lastBefore = i;
                } else if (firstSoonAfter < 0 && tms - entryMs <= FORWARD_BRACKET_MS) {
                    firstSoonAfter = i;
                }
            }
            int chosen = lastBefore >= 0 ? lastBefore : firstSoonAfter;
            if (chosen >= 0) {
                return chosen;
            }
        }

        String normPath = normalizePath(entry.getFilePath());
        String baseName = basename(normPath);
        if (normPath != null || baseName != null) {
            for (int i = windowEnd; i >= windowStart; i--) {
                if (turnMentionsChange(turns.get(i), normPath, baseName, null)) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static DiffIndexEntry pickMatchingSessionEntry(List<DiffIndexEntry> sessionEntries,
                                                           String filePath,
                                                           String timestamp) {
        if (sessionEntries == null || sessionEntries.isEmpty()) {
            return null;
        }
        String normTarget = normalizePath(filePath);
        Long targetMs = DiffIndexEntry.parseEpochMillis(timestamp);

        DiffIndexEntry best = null;
        long bestScore = Long.MAX_VALUE;

        for (DiffIndexEntry e : sessionEntries) {
            if (e == null) continue;
            boolean pathMatches = normTarget != null && pathEndsWith(normalizePath(e.getFilePath()), normTarget);
            if (normTarget != null && !pathMatches) {
                continue;
            }
            Long eMs = e.cachedEpochMillis();
            long score;
            if (targetMs != null && eMs != null) {
                score = Math.abs(eMs - targetMs);
            } else if (eMs != null) {
                score = Long.MAX_VALUE / 2 - eMs; // prefer latest
            } else {
                score = Long.MAX_VALUE - 1;
            }
            if (best == null || score < bestScore) {
                bestScore = score;
                best = e;
            }
        }
        return best;
    }

    private static boolean turnMentionsChange(ChatTurn turn,
                                              String normPath,
                                              String baseName,
                                              String snippet) {
        if (turn == null || turn.content() == null || turn.content().isBlank()) {
            return false;
        }
        String content = turn.content();
        String lower = content.toLowerCase(Locale.ROOT);
        if (normPath != null && lower.contains(normPath.toLowerCase(Locale.ROOT))) {
            return true;
        }
        if (baseName != null && baseName.length() >= 4 && lower.contains(baseName.toLowerCase(Locale.ROOT))) {
            return true;
        }
        return snippet != null && content.contains(snippet);
    }

    private static int findLastTurnContaining(List<ChatTurn> turns, String needle, boolean caseInsensitive) {
        if (needle == null || needle.isBlank()) return -1;
        String target = caseInsensitive ? needle.toLowerCase(Locale.ROOT) : needle;
        int assistantHit = -1;
        int anyHit = -1;
        for (int i = turns.size() - 1; i >= 0; i--) {
            String content = turns.get(i).content();
            if (content == null || content.isEmpty()) continue;
            String hay = caseInsensitive ? content.toLowerCase(Locale.ROOT) : content;
            if (hay.contains(target)) {
                if (anyHit < 0) anyHit = i;
                if (turns.get(i).isAssistant()) {
                    assistantHit = i;
                    break;
                }
            }
        }
        return assistantHit >= 0 ? assistantHit : anyHit;
    }

    private static String extractDistinctiveSnippet(String newString, String oldString) {
        String candidate = pickLineSnippet(newString);
        if (candidate != null) return candidate;
        return pickLineSnippet(oldString);
    }

    private static String pickLineSnippet(String text) {
        if (text == null || text.isBlank()) return null;
        String[] lines = text.split("\\R");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.length() >= 18 && !trimmed.startsWith("import ") && !trimmed.startsWith("package ")) {
                return trimmed.length() > 64 ? trimmed.substring(0, 64) : trimmed;
            }
        }
        return null;
    }

    private static String normalizeRole(ChatTurn turn) {
        if (turn == null) return "assistant";
        if (turn.isUser()) return "user";
        if (turn.isAssistant()) return "assistant";
        return turn.role() != null && !turn.role().isBlank()
                ? turn.role().trim().toLowerCase(Locale.ROOT)
                : "assistant";
    }

    private static List<String> collectSourceHints(String... values) {
        List<String> hints = new ArrayList<>();
        if (values != null) {
            for (String v : values) {
                if (v != null && !v.isBlank()) {
                    hints.add(v.trim());
                }
            }
        }
        return hints;
    }

    private static String firstNonBlank(Collection<String> values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static String normalizePath(String path) {
        if (path == null || path.isBlank()) return null;
        return path.trim().replace('\\', '/');
    }

    private static boolean pathEndsWith(String fullPath, String candidate) {
        if (fullPath == null || candidate == null) return false;
        if (fullPath.equals(candidate)) return true;
        return fullPath.endsWith("/" + candidate) || candidate.endsWith("/" + fullPath);
    }

    private static String basename(String normPath) {
        if (normPath == null || normPath.isBlank()) return null;
        int slash = normPath.lastIndexOf('/');
        String base = slash >= 0 ? normPath.substring(slash + 1) : normPath;
        return base.isBlank() ? null : base;
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
