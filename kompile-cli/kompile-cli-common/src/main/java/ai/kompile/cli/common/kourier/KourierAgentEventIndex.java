/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.kourier;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.SessionChannelInbox;
import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.SessionLiveState;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.ToolCallView;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.CliLiveEventLog;
import ai.kompile.cli.common.chat.sources.adapters.KompileAdapter;
import ai.kompile.cli.common.kourier.KourierModels.AgentEvent;
import ai.kompile.cli.common.kourier.KourierModels.AgentStatus;
import ai.kompile.cli.common.kourier.KourierModels.BlockedKind;
import ai.kompile.cli.common.kourier.KourierModels.SessionTailSnapshot;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Incremental active-tailing event indexer across all registered {@link ChatSourceAdapter}s,
 * {@link CliLiveEventLog}, {@code *.progress.jsonl} summaries, and {@link SessionChannelInbox}.
 *
 * <p>Uses cheap {@code O(1)} {@link ChatSourceAdapter#sessionLiveState(String)} fingerprints so
 * unchanged sessions are served straight from the persisted index ({@code ~/.kompile/kourier/events-index.json}),
 * while active, newly concluded, or blocked sessions are re-inspected immediately.</p>
 */
public final class KourierAgentEventIndex {

    private static final Logger log = LoggerFactory.getLogger(KourierAgentEventIndex.class);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final long DEFAULT_STALL_THRESHOLD_MS = 5L * 60_000L;
    private static final long EXTERNAL_ACTIVE_WINDOW_MS = 90_000L;
    private static final long ADAPTER_SCAN_TIMEOUT_MS = 6_000L;
    private static final int DEFAULT_MAX_SESSIONS_PER_ADAPTER = 60;
    private static final int MAX_SUMMARY_CHARS = 360;

    private static final Pattern APPROVAL_HINT = Pattern.compile(
            "(?i)(waiting for (user )?approval|permission (required|denied|gate)|approve (to )?continue|requires your approval|pending approval)");
    private static final Pattern QUESTION_HINT = Pattern.compile(
            "(?i)(please confirm|which option|let me know (which|if|how)|waiting for your (input|reply|response)|could you clarify|would you like me to|before i proceed)");
    private static final Pattern ERROR_HINT = Pattern.compile(
            "(?i)(rate limit|429|authentication failed|api key|context length exceeded|out of memory|fatal error|permission denied|blocked by|cannot proceed without)");

    private final Path kompileHome;
    private final Path conversationsDir;
    private final Path indexFile;
    private final List<ChatSourceAdapter> adapters;
    private final long stallThresholdMs;
    private final int maxSessionsPerAdapter;
    private final Object refreshLock = new Object();
    private final Object diskLoadLock = new Object();

    private final ConcurrentHashMap<String, AgentEvent> cachedByKey = new ConcurrentHashMap<>();
    private volatile boolean loadedFromDisk = false;
    private volatile long lastRefreshMs = 0L;

    public KourierAgentEventIndex() {
        this(KompileHome.homeDirectory().toPath(), defaultAdapters(KompileHome.homeDirectory().toPath()),
                DEFAULT_STALL_THRESHOLD_MS, DEFAULT_MAX_SESSIONS_PER_ADAPTER);
    }

    public KourierAgentEventIndex(Path kompileHome) {
        this(kompileHome, defaultAdapters(kompileHome), DEFAULT_STALL_THRESHOLD_MS, DEFAULT_MAX_SESSIONS_PER_ADAPTER);
    }

    public KourierAgentEventIndex(
            Path kompileHome,
            List<ChatSourceAdapter> adapters,
            long stallThresholdMs,
            int maxSessionsPerAdapter) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.conversationsDir = this.kompileHome.resolve("conversations");
        this.indexFile = this.kompileHome.resolve("kourier").resolve("events-index.json");
        this.adapters = adapters != null ? List.copyOf(adapters) : List.of();
        this.stallThresholdMs = stallThresholdMs > 0 ? stallThresholdMs : DEFAULT_STALL_THRESHOLD_MS;
        this.maxSessionsPerAdapter = maxSessionsPerAdapter > 0 ? maxSessionsPerAdapter : DEFAULT_MAX_SESSIONS_PER_ADAPTER;
    }

    private static List<ChatSourceAdapter> defaultAdapters(Path kompileHome) {
        List<ChatSourceAdapter> ordered = new ArrayList<>();
        ordered.add(new KompileAdapter(kompileHome.resolve("conversations")));
        for (ChatSourceAdapter adapter : ChatSourceRegistry.getInstance().all()) {
            if (!KompileAdapter.ID.equals(adapter.id())) {
                ordered.add(adapter);
            }
        }
        return ordered;
    }

    private static final ExecutorService SCAN_POOL = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "kourier-adapter-scan");
        t.setDaemon(true);
        return t;
    });

    public long lastRefreshedAtMs() {
        return lastRefreshMs;
    }

    /**
     * Scans all configured adapters incrementally with per-adapter timeout isolation and returns the
     * up-to-date sorted event list for {@code peerName} (usually {@link KourierModels#LOCAL_PEER}).
     */
    public List<AgentEvent> refreshAndList(String peerName, long sinceMs, int limit) {
        String effectivePeer = (peerName == null || peerName.isBlank()) ? KourierModels.LOCAL_PEER : peerName.trim();
        synchronized (refreshLock) {
            ensureLoaded();
            long now = System.currentTimeMillis();
            AtomicBoolean changed = new AtomicBoolean(false);

            Set<String> liveCliIds = safeLiveCliSessionIds();
            Map<String, Integer> activeProcCounts = safeActiveProcessCounts();

            if (adapters.size() <= 1) {
                for (ChatSourceAdapter adapter : adapters) {
                    if (scanAdapter(adapter, effectivePeer, liveCliIds, activeProcCounts, now)) {
                        changed.set(true);
                    }
                }
            } else {
                List<Map.Entry<String, Future<Boolean>>> futures = new ArrayList<>(adapters.size());
                for (ChatSourceAdapter adapter : adapters) {
                    if (adapter == null) continue;
                    futures.add(Map.entry(adapter.id(), SCAN_POOL.submit(() ->
                            scanAdapter(adapter, effectivePeer, liveCliIds, activeProcCounts, now))));
                }
                long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ADAPTER_SCAN_TIMEOUT_MS);
                for (Map.Entry<String, Future<Boolean>> entry : futures) {
                    long remainingMs = Math.max(250L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
                    try {
                        if (Boolean.TRUE.equals(entry.getValue().get(remainingMs, TimeUnit.MILLISECONDS))) {
                            changed.set(true);
                        }
                    } catch (TimeoutException te) {
                        entry.getValue().cancel(true);
                        log.debug("Kourier adapter scan timed out after {}ms for adapter {}",
                                ADAPTER_SCAN_TIMEOUT_MS, entry.getKey());
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        entry.getValue().cancel(true);
                    } catch (Exception e) {
                        log.debug("Kourier adapter scan failed for {}: {}", entry.getKey(), e.getMessage());
                    }
                }
            }

            lastRefreshMs = System.currentTimeMillis();
            if (changed.get()) {
                persistQuietly();
            }
        }
        return listCached(effectivePeer, sinceMs, limit);
    }

    private boolean scanAdapter(
            ChatSourceAdapter adapter,
            String effectivePeer,
            Set<String> liveCliIds,
            Map<String, Integer> activeProcCounts,
            long now) {
        if (adapter == null) return false;
        boolean adapterChanged = false;
        try {
            SourceInfo info = adapter.discover();
            if (info != null && !info.available()) return false;
            List<ChatSessionSummary> sessions = adapter.list(maxSessionsPerAdapter);
            if (sessions == null || sessions.isEmpty()) return false;

            List<ChatSessionSummary> recent = new ArrayList<>(sessions);
            recent.sort(Comparator.comparingLong(ChatSessionSummary::lastModifiedMillis).reversed());
            int cap = Math.min(recent.size(), maxSessionsPerAdapter);

            for (int i = 0; i < cap; i++) {
                if (Thread.currentThread().isInterrupted()) break;
                ChatSessionSummary summary = recent.get(i);
                if (summary == null || summary.sessionId() == null || summary.sessionId().isBlank()) continue;
                String key = adapter.id() + ":" + summary.sessionId();
                AgentEvent prev = cachedByKey.get(key);

                Optional<SessionLiveState> liveOpt = safeLiveState(adapter, summary.sessionId());
                boolean isLiveCli = KompileAdapter.ID.equals(adapter.id()) && liveCliIds.contains(summary.sessionId());
                int runningProcs = activeProcCounts.getOrDefault(summary.sessionId(), 0);
                String fpToken = buildCompositeFingerprint(
                        adapter.id(), summary, liveOpt.orElse(null), isLiveCli, runningProcs, now);

                boolean needsInspect = prev == null
                        || !fpToken.equals(prev.fingerprint())
                        || prev.status() == AgentStatus.ACTIVE
                        || isLiveCli
                        || runningProcs > 0
                        || (prev.status() == AgentStatus.BLOCKED && prev.blockedKind() == BlockedKind.STALLED);

                if (!needsInspect) {
                    continue;
                }

                AgentEvent evaluated = evaluateSession(effectivePeer, adapter, summary, liveOpt.orElse(null),
                        isLiveCli, runningProcs, prev, fpToken, now);
                if (evaluated != null) {
                    cachedByKey.put(key, evaluated);
                    adapterChanged = true;
                }
            }
        } catch (Exception e) {
            log.debug("Kourier adapter {} scan skipped: {}", adapter.id(), e.getMessage());
        }
        return adapterChanged;
    }

    /**
     * Lock-free snapshot read of indexed events (never blocks on an active adapter scan).
     */
    public List<AgentEvent> listCached(String peerName, long sinceMs, int limit) {
        String effectivePeer = (peerName == null || peerName.isBlank()) ? KourierModels.LOCAL_PEER : peerName.trim();
        ensureLoaded();
        List<AgentEvent> result = new ArrayList<>(cachedByKey.size());
        for (AgentEvent ev : cachedByKey.values()) {
            AgentEvent normalized = effectivePeer.equals(ev.peer()) ? ev : withPeer(ev, effectivePeer);
            if (sinceMs > 0 && normalized.timestampMs() < sinceMs) continue;
            result.add(normalized);
        }
        result.sort(Comparator.comparingLong(AgentEvent::timestampMs).reversed());
        int cap = limit <= 0 ? 150 : Math.min(limit, 500);
        return result.size() > cap ? new ArrayList<>(result.subList(0, cap)) : result;
    }

    /**
     * Reads a real-time rich tail snapshot for a local session, mirroring the Web Harness's
     * {@code /api/chat-workspace/transcript?rich=true} live-tail view (including live
     * {@link CliLiveEventLog} streaming text, thinking, and running tool calls).
     */
    public SessionTailSnapshot readLocalTail(String sourceId, String sessionId, int maxTurns) {
        String effectiveSource = (sourceId == null || sourceId.isBlank()) ? KompileAdapter.ID : sourceId.trim();
        int cap = maxTurns <= 0 ? 20 : Math.min(maxTurns, 100);
        ChatSourceAdapter adapter = findAdapter(effectiveSource);
        if (adapter == null) {
            return new SessionTailSnapshot(KourierModels.LOCAL_PEER, effectiveSource, effectiveSource,
                    sessionId, sessionId, null, false, null, "", 0L, 0, List.of(),
                    "Unknown chat source: " + effectiveSource);
        }
        long now = System.currentTimeMillis();
        AgentEvent cached = cachedByKey.get(adapter.id() + ":" + sessionId);
        Optional<SessionLiveState> liveOpt = safeLiveState(adapter, sessionId);
        boolean isLiveCli = KompileAdapter.ID.equals(adapter.id())
                && ChatTranscriptRetention.isLiveCliSession(conversationsDir, sessionId);
        Path wdPath = cached != null && cached.workingDirectory() != null && !cached.workingDirectory().isBlank()
                ? Path.of(cached.workingDirectory()) : null;
        int runningProcs = safeRunningProcessCount(wdPath, sessionId);

        CliLiveEventLog.LiveTurnSnapshot liveSnap = null;
        if (KompileAdapter.ID.equals(adapter.id())) {
            try {
                liveSnap = CliLiveEventLog.readSnapshot(conversationsDir, sessionId,
                        isLiveCli || (liveOpt.isPresent() && liveOpt.get().active())).orElse(null);
            } catch (Exception ignored) {
            }
        }

        List<RichTurn> turns = new ArrayList<>();
        String error = null;
        try {
            List<RichTurn> raw = adapter.readRichTurns(sessionId);
            if (raw != null) {
                turns.addAll(raw);
            }
        } catch (Exception e) {
            error = e.getMessage();
        }

        // Append live streaming Kompile turn (matching Web Harness live tail)
        if (liveSnap != null && liveSnap.inProgress()) {
            if (liveSnap.userPrompt() != null && !liveSnap.userPrompt().isBlank()) {
                boolean alreadyLastUser = !turns.isEmpty()
                        && "user".equalsIgnoreCase(turns.get(turns.size() - 1).role())
                        && liveSnap.userPrompt().trim().equals(
                                turns.get(turns.size() - 1).content() != null
                                        ? turns.get(turns.size() - 1).content().trim() : "");
                if (!alreadyLastUser) {
                    turns.add(new RichTurn("user", liveSnap.userPrompt(), null, List.of(),
                            java.time.Instant.ofEpochMilli(liveSnap.lastModifiedMillis()), false));
                }
            }
            if (liveSnap.assistantTurn() != null) {
                turns.add(liveSnap.assistantTurn());
            }
        }

        int total = turns.size();
        List<RichTurn> tailed = total > cap ? new ArrayList<>(turns.subList(total - cap, total)) : turns;
        RichTurn lastTurn = tailed.isEmpty() ? null : tailed.get(tailed.size() - 1);

        long lastMod = liveOpt.map(SessionLiveState::lastModifiedMillis).orElse(0L);
        if (liveSnap != null && liveSnap.lastModifiedMillis() > lastMod) {
            lastMod = liveSnap.lastModifiedMillis();
        }
        if (lastMod <= 0L && cached != null) {
            lastMod = cached.timestampMs();
        }

        boolean active = (liveSnap != null && liveSnap.inProgress())
                || (liveOpt.isPresent() && liveOpt.get().active())
                || isLiveCli
                || runningProcs > 0
                || (lastTurn != null && lastTurn.streaming())
                || (liveOpt.isEmpty() && lastMod > 0L && (now - lastMod) < EXTERNAL_ACTIVE_WINDOW_MS);

        String activeReason = active ? buildActiveReason(adapter, liveOpt.orElse(null), liveSnap, isLiveCli, runningProcs) : null;
        String liveFp = liveOpt.map(SessionLiveState::token).orElse("");
        if (KompileAdapter.ID.equals(adapter.id())) {
            String cliFp = CliLiveEventLog.fingerprint(conversationsDir, sessionId)
                    .map(ChatSourceAdapter.SessionFingerprint::token).orElse("");
            if (!cliFp.isEmpty()) liveFp = liveFp + "|cli:" + cliFp;
        }
        String fp = liveFp + "|" + total + "|" + (lastTurn != null && lastTurn.content() != null ? lastTurn.content().length() : 0)
                + "|" + (lastTurn != null && lastTurn.toolUses() != null ? lastTurn.toolUses().size() : 0)
                + "|" + active;

        String title = cached != null && cached.title() != null ? cached.title() : sessionId;
        String wd = cached != null ? cached.workingDirectory() : null;
        return new SessionTailSnapshot(
                KourierModels.LOCAL_PEER,
                adapter.id(),
                adapter.displayName(),
                sessionId,
                title,
                wd,
                active,
                activeReason,
                fp,
                lastMod,
                total,
                tailed,
                error
        );
    }

    private ChatSourceAdapter findAdapter(String sourceId) {
        for (ChatSourceAdapter adapter : adapters) {
            if (adapter != null && adapter.id().equalsIgnoreCase(sourceId)) {
                return adapter;
            }
        }
        return null;
    }

    private Set<String> safeLiveCliSessionIds() {
        try {
            return ChatTranscriptRetention.liveCliSessionIds(conversationsDir);
        } catch (Exception ignored) {
            return Set.of();
        }
    }

    private Map<String, Integer> safeActiveProcessCounts() {
        try {
            Set<Path> dirs = new LinkedHashSet<>();
            for (AgentEvent ev : cachedByKey.values()) {
                if (ev.workingDirectory() != null && !ev.workingDirectory().isBlank()) {
                    try {
                        Path p = Path.of(ev.workingDirectory());
                        if (Files.isDirectory(p)) {
                            dirs.add(p);
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            return ChatTranscriptRetention.activeProcessSessionCounts(kompileHome, dirs);
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private int safeRunningProcessCount(Path workingDir, String sessionId) {
        try {
            return ChatTranscriptRetention.runningProcessCountForSession(kompileHome, workingDir, sessionId);
        } catch (Exception ignored) {
            return 0;
        }
    }

    private AgentEvent evaluateSession(
            String peer,
            ChatSourceAdapter adapter,
            ChatSessionSummary summary,
            SessionLiveState liveState,
            boolean isLiveCli,
            int runningProcs,
            AgentEvent prev,
            String fingerprint,
            long nowMs) {

        String sessionId = summary.sessionId();
        boolean adapterActive = liveState != null && liveState.active();
        long lastModMs = liveState != null && liveState.lastModifiedMillis() > 0
                ? liveState.lastModifiedMillis()
                : summary.lastModifiedMillis();
        if (lastModMs <= 0) {
            lastModMs = nowMs;
        }

        // 1. Check Kompile live-events & pending channel inbox for Kompile sessions
        CliLiveEventLog.LiveTurnSnapshot liveSnap = null;
        boolean hasUnclaimedChannelInbox = false;
        if (KompileAdapter.ID.equals(adapter.id())) {
            try {
                liveSnap = CliLiveEventLog.readSnapshot(conversationsDir, sessionId, adapterActive || isLiveCli).orElse(null);
            } catch (Exception ignored) {
            }
            if (liveSnap != null && liveSnap.lastModifiedMillis() > lastModMs) {
                lastModMs = liveSnap.lastModifiedMillis();
            }
            hasUnclaimedChannelInbox = hasUnclaimedInboxRequests(sessionId);
        }

        // 2. Check progress report log (*.progress.jsonl)
        ProgressExcerpt progress = readLatestProgressReport(sessionId);

        // 3. Tail rich turns to extract live activity / summary / blocked signal
        List<RichTurn> turns = List.of();
        try {
            turns = adapter.readRichTurns(sessionId);
        } catch (Exception ignored) {
        }
        int lastTurnIndex = turns.size();
        RichTurn lastTurn = turns.isEmpty() ? null : turns.get(turns.size() - 1);
        RichTurn lastAssistant = findLastAssistantTurn(turns);

        boolean active = adapterActive
                || isLiveCli
                || runningProcs > 0
                || (liveSnap != null && liveSnap.inProgress())
                || (lastTurn != null && lastTurn.streaming())
                || (liveState == null && lastModMs > 0L && (nowMs - lastModMs) < EXTERNAL_ACTIVE_WINDOW_MS);

        AgentStatus status = AgentStatus.CONCLUDED;
        BlockedKind blockedKind = BlockedKind.NONE;
        String blockedReason = null;
        long blockedSinceMs = 0L;

        // Check active / stalled / blocked live turn
        if (liveSnap != null && liveSnap.inProgress()) {
            long staleForMs = Math.max(0L, nowMs - liveSnap.lastModifiedMillis());
            if (hasBlockingToolCall(liveSnap.assistantTurn())) {
                status = AgentStatus.BLOCKED;
                blockedKind = BlockedKind.APPROVAL;
                blockedReason = describeBlockingTool(liveSnap.assistantTurn());
                blockedSinceMs = liveSnap.lastModifiedMillis();
            } else if (staleForMs >= stallThresholdMs) {
                status = AgentStatus.BLOCKED;
                blockedKind = BlockedKind.STALLED;
                blockedReason = "Turn stalled for " + formatDuration(staleForMs) + " without new output";
                blockedSinceMs = liveSnap.lastModifiedMillis();
            } else {
                status = AgentStatus.ACTIVE;
            }
        } else if (active) {
            // Live in vendor adapter, live CLI registry, or running background process
            if (lastAssistant != null && hasBlockingToolCall(lastAssistant)) {
                status = AgentStatus.BLOCKED;
                blockedKind = BlockedKind.APPROVAL;
                blockedReason = describeBlockingTool(lastAssistant);
                blockedSinceMs = lastModMs;
            } else {
                status = AgentStatus.ACTIVE;
            }
        } else {
            // Idle session: classify as BLOCKED vs CONCLUDED
            if (hasUnclaimedChannelInbox) {
                status = AgentStatus.BLOCKED;
                blockedKind = BlockedKind.INBOX_PENDING;
                blockedReason = "Pending external channel inbox request with no live listener";
                blockedSinceMs = lastModMs;
            } else if (lastAssistant != null && hasBlockingToolCall(lastAssistant)) {
                status = AgentStatus.BLOCKED;
                blockedKind = BlockedKind.APPROVAL;
                blockedReason = describeBlockingTool(lastAssistant);
                blockedSinceMs = lastModMs;
            } else if (lastAssistant != null && hasFailedToolCall(lastAssistant)
                    && (lastTurn == lastAssistant)
                    && matchesError(lastAssistant.content())) {
                status = AgentStatus.BLOCKED;
                blockedKind = BlockedKind.ERROR;
                blockedReason = extractFirstLine(lastAssistant.content(), "Agent turn ended with an error");
                blockedSinceMs = lastModMs;
            } else if (lastAssistant != null && matchesApproval(lastAssistant.content())) {
                status = AgentStatus.BLOCKED;
                blockedKind = BlockedKind.APPROVAL;
                blockedReason = extractFirstLine(lastAssistant.content(), "Waiting for user approval");
                blockedSinceMs = lastModMs;
            } else if (lastAssistant != null && matchesError(lastAssistant.content()) && !hasProgressAfter(progress, lastModMs)) {
                status = AgentStatus.BLOCKED;
                blockedKind = BlockedKind.ERROR;
                blockedReason = extractFirstLine(lastAssistant.content(), "Agent blocked on error");
                blockedSinceMs = lastModMs;
            } else if (lastAssistant != null && matchesQuestion(lastAssistant.content())
                    && (lastTurn == lastAssistant)) {
                status = AgentStatus.BLOCKED;
                blockedKind = BlockedKind.QUESTION;
                blockedReason = extractFirstLine(lastAssistant.content(), "Waiting for user answer");
                blockedSinceMs = lastModMs;
            } else {
                status = AgentStatus.CONCLUDED;
            }
        }

        if (status == AgentStatus.BLOCKED && prev != null && prev.status() == AgentStatus.BLOCKED && prev.blockedSinceMs() > 0) {
            blockedSinceMs = prev.blockedSinceMs();
        }

        String activeReason = status == AgentStatus.ACTIVE
                ? buildActiveReason(adapter, liveState, liveSnap, isLiveCli, runningProcs)
                : null;
        String activeTool = status == AgentStatus.ACTIVE
                ? extractActiveToolName(liveSnap, lastAssistant)
                : null;
        String summaryText = buildSummary(status, liveState, liveSnap, progress, lastAssistant, blockedReason, activeReason);
        String projectName = deriveProjectName(summary.workingDirectory());
        String title = (summary.title() != null && !summary.title().isBlank())
                ? summary.title().trim()
                : sessionId;
        long eventTs = progress != null && progress.timestampMs() > lastModMs ? progress.timestampMs() : lastModMs;

        return new AgentEvent(
                "evt:" + peer + ":" + adapter.id() + ":" + sessionId,
                peer,
                sessionId,
                adapter.id(),
                adapter.displayName(),
                summary.workingDirectory(),
                projectName,
                title,
                status,
                blockedKind,
                blockedReason,
                summaryText,
                lastTurnIndex,
                eventTs,
                blockedSinceMs,
                summary.model(),
                summary.agent(),
                fingerprint,
                activeReason,
                activeTool,
                runningProcs
        );
    }

    private String buildCompositeFingerprint(
            String sourceId,
            ChatSessionSummary summary,
            SessionLiveState live,
            boolean isLiveCli,
            int runningProcs,
            long nowMs) {
        StringBuilder sb = new StringBuilder();
        sb.append(sourceId).append('|').append(summary.lastModifiedMillis()).append('|').append(summary.messageCount());
        if (live != null) {
            sb.append('|').append(live.token()).append('|').append(live.active()).append('|').append(live.activeReason());
        } else {
            boolean recent = summary.lastModifiedMillis() > 0L && (nowMs - summary.lastModifiedMillis()) < EXTERNAL_ACTIVE_WINDOW_MS;
            sb.append("|recent:").append(recent);
        }
        if (isLiveCli) {
            sb.append("|cli:1");
        }
        if (runningProcs > 0) {
            sb.append("|proc:").append(runningProcs);
        }
        if (KompileAdapter.ID.equals(sourceId)) {
            CliLiveEventLog.fingerprint(conversationsDir, summary.sessionId())
                    .ifPresent(fp -> sb.append("|live:").append(fp.token()));
            Path prog = progressPath(summary.sessionId());
            try {
                if (Files.isRegularFile(prog)) {
                    sb.append("|p:").append(Files.getLastModifiedTime(prog).toMillis())
                            .append(':').append(Files.size(prog));
                }
            } catch (IOException ignored) {
            }
        }
        return sb.toString();
    }

    private Optional<SessionLiveState> safeLiveState(ChatSourceAdapter adapter, String sessionId) {
        try {
            return adapter.sessionLiveState(sessionId);
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private boolean hasUnclaimedInboxRequests(String sessionId) {
        if (!SessionChannelInbox.isSafeSessionId(sessionId)) {
            return false;
        }
        Path inboxDir = conversationsDir.resolve(sessionId).resolve("channel-inbox");
        if (!Files.isDirectory(inboxDir)) {
            return false;
        }
        if (SessionChannelInbox.isLiveListener(conversationsDir, sessionId)) {
            return false;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(inboxDir, "req-*.json")) {
            return ds.iterator().hasNext();
        } catch (IOException ignored) {
            return false;
        }
    }

    private Path progressPath(String sessionId) {
        String encoded = URLEncoder.encode(sessionId, StandardCharsets.UTF_8);
        return conversationsDir.resolve(encoded + ".progress.jsonl");
    }

    private ProgressExcerpt readLatestProgressReport(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return null;
        Path file = progressPath(sessionId);
        if (!Files.isRegularFile(file)) return null;
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i);
                if (line == null || line.isBlank()) continue;
                JsonNode n = MAPPER.readTree(line);
                String summary = n.path("summary").asText("");
                String title = n.path("title").asText("");
                long ts = 0L;
                String createdAt = n.path("createdAt").asText("");
                if (!createdAt.isBlank()) {
                    try {
                        ts = java.time.Instant.parse(createdAt).toEpochMilli();
                    } catch (Exception ignored) {
                    }
                }
                if (ts <= 0) {
                    ts = Files.getLastModifiedTime(file).toMillis();
                }
                String combined = (!title.isBlank() && !summary.isBlank())
                        ? title + " — " + summary
                        : (!summary.isBlank() ? summary : title);
                if (!combined.isBlank()) {
                    return new ProgressExcerpt(combined, ts);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private record ProgressExcerpt(String text, long timestampMs) { }

    private static boolean hasProgressAfter(ProgressExcerpt p, long lastModMs) {
        return p != null && p.timestampMs() >= lastModMs - 5_000L;
    }

    private static RichTurn findLastAssistantTurn(List<RichTurn> turns) {
        for (int i = turns.size() - 1; i >= 0; i--) {
            RichTurn t = turns.get(i);
            if (t != null && "assistant".equalsIgnoreCase(t.role())) {
                return t;
            }
        }
        return null;
    }

    private static boolean hasBlockingToolCall(RichTurn turn) {
        if (turn == null || turn.toolUses() == null) return false;
        for (ToolCallView tu : turn.toolUses()) {
            if (tu == null) continue;
            String tool = tu.tool() != null ? tu.tool().toLowerCase(Locale.ROOT) : "";
            String status = tu.status() != null ? tu.status().toLowerCase(Locale.ROOT) : "";
            if ((tool.contains("ask_question") || tool.contains("askuserquestion") || tool.contains("approval"))
                    && ("started".equals(status) || "running".equals(status) || "pending".equals(status) || "waiting".equals(status))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasFailedToolCall(RichTurn turn) {
        if (turn == null || turn.toolUses() == null) return false;
        for (ToolCallView tu : turn.toolUses()) {
            if (tu != null && Boolean.FALSE.equals(tu.ok())) {
                return true;
            }
        }
        return false;
    }

    private static String describeBlockingTool(RichTurn turn) {
        if (turn == null || turn.toolUses() == null) return "Waiting for user interaction";
        for (ToolCallView tu : turn.toolUses()) {
            if (tu == null) continue;
            String tool = tu.tool() != null ? tu.tool() : "tool";
            if (tool.toLowerCase(Locale.ROOT).contains("question")) {
                return "Waiting for user answer (" + tool + ")";
            }
            return "Waiting for approval (" + tool + ")";
        }
        return "Waiting for user interaction";
    }

    private static boolean matchesApproval(String content) {
        if (content == null || content.isBlank()) return false;
        String tail = tailText(content, 500);
        return APPROVAL_HINT.matcher(tail).find();
    }

    private static boolean matchesQuestion(String content) {
        if (content == null || content.isBlank()) return false;
        String tail = tailText(content, 400).trim();
        return tail.endsWith("?") && QUESTION_HINT.matcher(tail).find();
    }

    private static boolean matchesError(String content) {
        if (content == null || content.isBlank()) return false;
        String tail = tailText(content, 500);
        return ERROR_HINT.matcher(tail).find();
    }

    private static String buildActiveReason(
            ChatSourceAdapter adapter,
            SessionLiveState liveState,
            CliLiveEventLog.LiveTurnSnapshot liveSnap,
            boolean isLiveCli,
            int runningProcs) {
        List<String> parts = new ArrayList<>();
        if (liveSnap != null && liveSnap.inProgress()) {
            parts.add("CLI responding");
        } else if (liveState != null && liveState.activeReason() != null && !liveState.activeReason().isBlank()) {
            parts.add(liveState.activeReason().trim());
        } else if (isLiveCli) {
            parts.add("CLI active");
        } else if (adapter != null) {
            parts.add("Updating in " + adapter.displayName());
        }
        if (runningProcs > 0) {
            parts.add(runningProcs + " running process" + (runningProcs == 1 ? "" : "es"));
        }
        return parts.isEmpty() ? "Agent running" : String.join(" · ", parts);
    }

    private static String extractActiveToolName(CliLiveEventLog.LiveTurnSnapshot liveSnap, RichTurn lastAssistant) {
        ToolCallView running = findRunningTool(liveSnap != null ? liveSnap.assistantTurn() : null);
        if (running != null) return running.tool();
        running = findRunningTool(lastAssistant);
        if (running != null) return running.tool();
        ToolCallView latest = findLatestTool(liveSnap != null ? liveSnap.assistantTurn() : null);
        if (latest != null) return latest.tool();
        latest = findLatestTool(lastAssistant);
        return latest != null ? latest.tool() : null;
    }

    private static ToolCallView findRunningTool(RichTurn turn) {
        if (turn == null || turn.toolUses() == null) return null;
        for (int i = turn.toolUses().size() - 1; i >= 0; i--) {
            ToolCallView tu = turn.toolUses().get(i);
            if (tu == null) continue;
            String st = tu.status() != null ? tu.status().toLowerCase(Locale.ROOT) : "";
            if ("started".equals(st) || "running".equals(st) || "pending".equals(st) || "waiting".equals(st)) {
                return tu;
            }
        }
        return null;
    }

    private static ToolCallView findLatestTool(RichTurn turn) {
        if (turn == null || turn.toolUses() == null || turn.toolUses().isEmpty()) return null;
        for (int i = turn.toolUses().size() - 1; i >= 0; i--) {
            ToolCallView tu = turn.toolUses().get(i);
            if (tu != null && tu.tool() != null && !tu.tool().isBlank()) {
                return tu;
            }
        }
        return null;
    }

    private static String describeToolActivity(ToolCallView tu) {
        if (tu == null || tu.tool() == null || tu.tool().isBlank()) return null;
        String input = tu.input() != null ? cleanText(tu.input()) : "";
        String prefix = "Running " + tu.tool();
        return input.isBlank() ? prefix : truncate(prefix + ": " + input, MAX_SUMMARY_CHARS);
    }

    private static String buildSummary(
            AgentStatus status,
            SessionLiveState liveState,
            CliLiveEventLog.LiveTurnSnapshot liveSnap,
            ProgressExcerpt progress,
            RichTurn lastAssistant,
            String blockedReason,
            String activeReason) {
        if (status == AgentStatus.BLOCKED && blockedReason != null && !blockedReason.isBlank()) {
            return truncate(blockedReason, MAX_SUMMARY_CHARS);
        }
        if (status == AgentStatus.ACTIVE) {
            if (liveSnap != null && liveSnap.assistantTurn() != null) {
                ToolCallView running = findRunningTool(liveSnap.assistantTurn());
                if (running != null) {
                    return describeToolActivity(running);
                }
                if (liveSnap.assistantTurn().content() != null && !liveSnap.assistantTurn().content().isBlank()) {
                    return truncate(cleanText(liveSnap.assistantTurn().content()), MAX_SUMMARY_CHARS);
                }
                if (liveSnap.assistantTurn().thinking() != null && !liveSnap.assistantTurn().thinking().isBlank()) {
                    return truncate("Thinking: " + cleanText(liveSnap.assistantTurn().thinking()), MAX_SUMMARY_CHARS);
                }
            }
            if (lastAssistant != null) {
                ToolCallView running = findRunningTool(lastAssistant);
                if (running != null) {
                    return describeToolActivity(running);
                }
                if (lastAssistant.content() != null && !lastAssistant.content().isBlank()) {
                    return truncate(cleanText(lastAssistant.content()), MAX_SUMMARY_CHARS);
                }
                if (lastAssistant.thinking() != null && !lastAssistant.thinking().isBlank()) {
                    return truncate("Thinking: " + cleanText(lastAssistant.thinking()), MAX_SUMMARY_CHARS);
                }
                ToolCallView latest = findLatestTool(lastAssistant);
                if (latest != null) {
                    return describeToolActivity(latest);
                }
            }
            if (activeReason != null && !activeReason.isBlank()) {
                return activeReason;
            }
            if (liveState != null && liveState.activeReason() != null && !liveState.activeReason().isBlank()) {
                return liveState.activeReason();
            }
            return "Agent actively running";
        }
        if (progress != null && progress.text() != null && !progress.text().isBlank()) {
            return truncate(cleanText(progress.text()), MAX_SUMMARY_CHARS);
        }
        if (lastAssistant != null && lastAssistant.content() != null && !lastAssistant.content().isBlank()) {
            return truncate(cleanText(lastAssistant.content()), MAX_SUMMARY_CHARS);
        }
        return "Session concluded";
    }

    private static String deriveProjectName(String workingDirectory) {
        if (workingDirectory == null || workingDirectory.isBlank()) return null;
        try {
            Path p = Path.of(workingDirectory).normalize();
            Path name = p.getFileName();
            return name != null ? name.toString() : workingDirectory;
        } catch (Exception ignored) {
            return workingDirectory;
        }
    }

    private static String cleanText(String raw) {
        return raw.replaceAll("\\s+", " ").trim();
    }

    private static String tailText(String s, int maxChars) {
        if (s.length() <= maxChars) return s;
        return s.substring(s.length() - maxChars);
    }

    private static String extractFirstLine(String content, String fallback) {
        if (content == null || content.isBlank()) return fallback;
        String tail = tailText(content.trim(), 400);
        for (String line : tail.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (!trimmed.isBlank()) {
                return truncate(trimmed, 180);
            }
        }
        return fallback;
    }

    private static String formatDuration(long ms) {
        long secs = ms / 1000L;
        if (secs < 60) return secs + "s";
        long mins = secs / 60L;
        if (mins < 60) return mins + "m";
        return (mins / 60L) + "h " + (mins % 60L) + "m";
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s;
        return s.substring(0, Math.max(0, max - 1)).trim() + "…";
    }

    private static AgentEvent withPeer(AgentEvent e, String peer) {
        return new AgentEvent(
                "evt:" + peer + ":" + e.source() + ":" + e.sessionId(),
                peer, e.sessionId(), e.source(), e.sourceDisplayName(),
                e.workingDirectory(), e.projectName(), e.title(),
                e.status(), e.blockedKind(), e.blockedReason(), e.summary(),
                e.lastTurnIndex(), e.timestampMs(), e.blockedSinceMs(),
                e.model(), e.agent(), e.fingerprint(),
                e.activeReason(), e.activeTool(), e.runningProcesses());
    }

    private void ensureLoaded() {
        if (loadedFromDisk) return;
        synchronized (diskLoadLock) {
            if (loadedFromDisk) return;
            loadedFromDisk = true;
            if (!Files.isRegularFile(indexFile)) return;
            try {
                JsonNode root = MAPPER.readTree(Files.readString(indexFile, StandardCharsets.UTF_8));
                JsonNode arr = root.path("events");
                if (!arr.isArray()) return;
                for (JsonNode n : arr) {
                    try {
                        AgentEvent ev = MAPPER.treeToValue(n, AgentEvent.class);
                        if (ev != null && ev.source() != null && ev.sessionId() != null) {
                            cachedByKey.putIfAbsent(ev.source() + ":" + ev.sessionId(), ev);
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    private void persistQuietly() {
        try {
            Files.createDirectories(indexFile.getParent());
            ObjectNode root = MAPPER.createObjectNode();
            root.put("schemaVersion", 1);
            root.put("updatedAtMs", System.currentTimeMillis());
            ArrayNode arr = root.putArray("events");
            for (AgentEvent ev : cachedByKey.values()) {
                arr.add(MAPPER.valueToTree(ev));
            }
            Path tmp = Files.createTempFile(indexFile.getParent(), ".events-index.", ".tmp");
            try {
                Files.writeString(tmp, MAPPER.writeValueAsString(root), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, indexFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, indexFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ignored) {
        }
    }
}
