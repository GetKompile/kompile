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

import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Shared, thread-safe conversation title & summary resolver across all registered
 * {@link ChatSourceAdapter}s (Kompile, Antigravity, Claude Code, Codex, OpenCode, Gemini, Pi, etc.).
 *
 * <p>Combines a TTL-cached bulk session summary index (for fast title search across conversations)
 * with targeted on-demand {@link ChatSourceAdapter#resolveTitle(String)} lookups (so direct UUID
 * lookups and older conversations outside the recent-list window still display their real titles).</p>
 */
public class ConversationTitleResolver {

    private static final Logger log = LoggerFactory.getLogger(ConversationTitleResolver.class);

    private static final long SUMMARY_CACHE_TTL_MS = 180_000L;
    private static final long NEGATIVE_CACHE_TTL_MS = 30_000L;
    private static final long COLD_WAIT_MS = 250L;
    private static final int PER_ADAPTER_LIMIT = 1_000;

    private record CachedTitle(String title, long recordedAtMs) { }

    private final Supplier<ChatSourceRegistry> registrySupplier;
    private final AtomicBoolean refreshRunning = new AtomicBoolean(false);
    private final AtomicBoolean initialColdWaitDone = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, ChatSessionSummary> liveSummaries = new ConcurrentHashMap<>();
    private volatile Map<String, ChatSessionSummary> cachedSummaries = Map.of();
    private volatile long summaryCacheBuiltAtMs = 0L;
    private volatile CompletableFuture<Void> activeRefresh;
    private final Map<String, CachedTitle> resolvedTitleCache = new ConcurrentHashMap<>();

    public ConversationTitleResolver() {
        this(ChatSourceRegistry::getInstance);
    }

    public ConversationTitleResolver(Supplier<ChatSourceRegistry> registrySupplier) {
        this.registrySupplier = registrySupplier != null ? registrySupplier : ChatSourceRegistry::getInstance;
    }

    /** Trigger a non-blocking background refresh of the session summary cache if stale. */
    public void warmAsync() {
        triggerRefreshIfNeeded();
    }

    /**
     * Returns the cached {@code sessionId -> ChatSessionSummary} map, refreshing asynchronously
     * when stale. When {@code waitBrieflyIfCold} is true and no snapshot has ever completed yet,
     * waits up to {@value #COLD_WAIT_MS} ms so initial title searches have real titles available.
     */
    public Map<String, ChatSessionSummary> summaries(boolean waitBrieflyIfCold) {
        CompletableFuture<Void> refresh = triggerRefreshIfNeeded();
        if (waitBrieflyIfCold
                && summaryCacheBuiltAtMs == 0L
                && refresh != null
                && initialColdWaitDone.compareAndSet(false, true)) {
            try {
                refresh.get(COLD_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // Return whatever fast adapters have already published without stalling the request.
            }
        }
        return liveSummaries.isEmpty() ? cachedSummaries : liveSummaries;
    }

    public ChatSessionSummary findSummary(String sessionId, boolean waitBrieflyIfCold) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        return summaries(waitBrieflyIfCold).get(sessionId);
    }

    /** Fast pure-memory title lookup (zero disk I/O); triggers background warm-up if cold. */
    public String resolveTitleCachedOnly(String sessionId) {
        return resolveTitle(sessionId, List.of(), false);
    }

    /** Resolve the real conversation title for {@code sessionId}, or {@code null} if untitled/unknown. */
    public String resolveTitle(String sessionId) {
        return resolveTitle(sessionId, List.of(), true);
    }

    /** Resolve the real conversation title for {@code sessionId} using optional source hints first. */
    public String resolveTitle(String sessionId, Collection<String> sourceHints) {
        return resolveTitle(sessionId, sourceHints, true);
    }

    public String resolveTitle(String sessionId, Collection<String> sourceHints, boolean allowAdapterLookup) {
        if (sessionId == null || sessionId.isBlank() || sessionId.startsWith("draft:")) {
            return null;
        }
        String sid = sessionId.trim();
        ChatSessionSummary summary = summaries(false).get(sid);
        if (summary != null && isUsableTitle(summary.title(), sid)) {
            return summary.title().trim();
        }

        long now = System.currentTimeMillis();
        CachedTitle cached = resolvedTitleCache.get(sid);
        if (cached != null) {
            if (cached.title() != null) {
                return cached.title();
            }
            if (now - cached.recordedAtMs() < NEGATIVE_CACHE_TTL_MS) {
                return null;
            }
        }
        if (!allowAdapterLookup) {
            return null;
        }

        ChatSourceRegistry registry = safeRegistry();
        if (registry == null || registry.size() == 0) {
            return null;
        }

        List<ChatSourceAdapter> ordered = orderedAdapters(registry, sourceHints);
        for (ChatSourceAdapter adapter : ordered) {
            try {
                String candidate = adapter.resolveTitle(sid);
                if (isUsableTitle(candidate, sid)) {
                    String clean = candidate.trim();
                    resolvedTitleCache.put(sid, new CachedTitle(clean, now));
                    return clean;
                }
            } catch (Exception e) {
                log.debug("Adapter {} resolveTitle({}) failed: {}", adapter.id(), sid, e.getMessage());
            }
        }
        resolvedTitleCache.put(sid, new CachedTitle(null, now));
        return null;
    }

    /**
     * Find all known session IDs whose UUID or conversation title contains {@code query}
     * (case-insensitive substring).
     */
    public Set<String> findSessionIdsMatching(String query, boolean waitBrieflyIfCold) {
        if (query == null || query.isBlank()) {
            return Set.of();
        }
        String q = query.trim().toLowerCase(Locale.ROOT);
        Set<String> matches = new LinkedHashSet<>();
        for (Map.Entry<String, ChatSessionSummary> e : summaries(waitBrieflyIfCold).entrySet()) {
            String sid = e.getKey();
            ChatSessionSummary s = e.getValue();
            if (sid.toLowerCase(Locale.ROOT).contains(q)
                    || (s != null && s.title() != null && s.title().toLowerCase(Locale.ROOT).contains(q))) {
                matches.add(sid);
            }
        }
        for (Map.Entry<String, CachedTitle> e : resolvedTitleCache.entrySet()) {
            String sid = e.getKey();
            String title = e.getValue().title();
            if (title != null && (sid.toLowerCase(Locale.ROOT).contains(q)
                    || title.toLowerCase(Locale.ROOT).contains(q))) {
                matches.add(sid);
            }
        }
        return matches;
    }

    /** Seed an already-known title (e.g. from a freshly indexed transcript session). */
    public void rememberTitle(String sessionId, String title) {
        if (sessionId == null || sessionId.isBlank() || !isUsableTitle(title, sessionId)) {
            return;
        }
        resolvedTitleCache.put(sessionId.trim(), new CachedTitle(title.trim(), System.currentTimeMillis()));
    }

    /** Returns true when {@code title} is a real human title rather than blank or an echoed session UUID. */
    public static boolean isUsableTitle(String title, String sessionId) {
        if (title == null || title.isBlank()) {
            return false;
        }
        String trimmed = title.trim();
        if ("(untitled)".equalsIgnoreCase(trimmed) || "(empty)".equalsIgnoreCase(trimmed)) {
            return false;
        }
        if (sessionId != null && !sessionId.isBlank()) {
            String sid = sessionId.trim();
            if (trimmed.equalsIgnoreCase(sid)) {
                return false;
            }
            if (trimmed.equalsIgnoreCase("(agy) " + sid)) {
                return false;
            }
        }
        return true;
    }

    private CompletableFuture<Void> triggerRefreshIfNeeded() {
        long now = System.currentTimeMillis();
        if (now - summaryCacheBuiltAtMs < SUMMARY_CACHE_TTL_MS && summaryCacheBuiltAtMs != 0L) {
            return activeRefresh;
        }
        if (!refreshRunning.compareAndSet(false, true)) {
            return activeRefresh;
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        activeRefresh = future;
        Thread refresher = new Thread(() -> {
            try {
                ChatSourceRegistry registry = safeRegistry();
                if (registry == null || registry.size() == 0) {
                    summaryCacheBuiltAtMs = System.currentTimeMillis();
                    return;
                }
                List<ChatSourceAdapter> adapters = new ArrayList<>(registry.all());
                if (adapters.isEmpty()) {
                    summaryCacheBuiltAtMs = System.currentTimeMillis();
                    return;
                }
                ConcurrentHashMap<String, ChatSessionSummary> fresh = new ConcurrentHashMap<>();
                List<Thread> workers = new ArrayList<>(adapters.size());
                for (ChatSourceAdapter adapter : adapters) {
                    Thread w = new Thread(() -> {
                        try {
                            List<ChatSessionSummary> list = adapter.list(PER_ADAPTER_LIMIT);
                            if (list == null) return;
                            for (ChatSessionSummary s : list) {
                                if (s == null || s.sessionId() == null || s.sessionId().isBlank()) {
                                    continue;
                                }
                                mergeSummary(fresh, s);
                                mergeSummary(liveSummaries, s);
                            }
                        } catch (Exception e) {
                            log.debug("Failed listing chat sessions from {}: {}", adapter.id(), e.getMessage());
                        }
                    }, "kompile-title-adapter-" + adapter.id());
                    w.setDaemon(true);
                    w.start();
                    workers.add(w);
                }
                for (Thread w : workers) {
                    try {
                        w.join(15_000L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (!fresh.isEmpty()) {
                    cachedSummaries = new LinkedHashMap<>(fresh);
                }
                summaryCacheBuiltAtMs = System.currentTimeMillis();
            } catch (Exception e) {
                log.debug("Background chat session summary refresh failed: {}", e.getMessage());
            } finally {
                refreshRunning.set(false);
                future.complete(null);
            }
        }, "kompile-conversation-title-resolver");
        refresher.setDaemon(true);
        refresher.start();
        return future;
    }

    private static void mergeSummary(ConcurrentHashMap<String, ChatSessionSummary> target, ChatSessionSummary incoming) {
        target.merge(incoming.sessionId(), incoming, (existing, candidate) -> {
            if (!isUsableTitle(existing.title(), existing.sessionId())
                    && isUsableTitle(candidate.title(), candidate.sessionId())) {
                return candidate;
            }
            return existing;
        });
    }

    private ChatSourceRegistry safeRegistry() {
        try {
            return registrySupplier.get();
        } catch (Exception e) {
            log.debug("Could not obtain ChatSourceRegistry: {}", e.getMessage());
            return null;
        }
    }

    private static List<ChatSourceAdapter> orderedAdapters(ChatSourceRegistry registry,
                                                           Collection<String> sourceHints) {
        if (sourceHints != null && !sourceHints.isEmpty()) {
            List<ChatSourceAdapter> ordered = new ArrayList<>();
            boolean sawNonBlankHint = false;
            for (String src : sourceHints) {
                if (src == null || src.isBlank()) continue;
                sawNonBlankHint = true;
                String lookup = normalizeSourceHint(src);
                registry.find(lookup).ifPresent(a -> {
                    if (!ordered.contains(a)) ordered.add(a);
                });
            }
            if (sawNonBlankHint) {
                return ordered;
            }
        }
        return new ArrayList<>(registry.all());
    }

    static String normalizeSourceHint(String src) {
        String lower = src.trim().toLowerCase(Locale.ROOT);
        if ("kompile-draft".equals(lower)) return "kompile";
        if ("claude".equals(lower)) return "claude-code";
        return lower;
    }
}
