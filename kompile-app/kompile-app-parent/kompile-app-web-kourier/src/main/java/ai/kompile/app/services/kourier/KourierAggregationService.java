/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.kourier;

import ai.kompile.app.services.kourier.KourierPeerBridge.PeerSnapshot;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.WebChatContext;
import ai.kompile.cli.common.chat.SessionChannelInbox;
import ai.kompile.cli.common.kourier.KourierAgentEventIndex;
import ai.kompile.cli.common.kourier.KourierCronSupport;
import ai.kompile.cli.common.kourier.KourierInboxStateStore;
import ai.kompile.cli.common.kourier.KourierModels;
import ai.kompile.cli.common.kourier.KourierModels.*;
import ai.kompile.cli.common.kourier.KourierScheduleStore;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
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
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Core aggregation service for Kourier (:8085), unifying local state and connected mTLS peers
 * into the agent event feed (Blocked &amp; Concluded cards), Shared Inbox, Calendar timeline,
 * and Schedules/Reminders CRUD.
 */
@Service
public class KourierAggregationService {

    private static final Logger log = LoggerFactory.getLogger(KourierAggregationService.class);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_OCCURRENCES_PER_SCHEDULE = 64;
    private static final long LOCAL_AUTO_INDEX_INTERVAL_MS = 2_000L;
    private static final long PEER_AUTO_INDEX_INTERVAL_MS = 6_000L;

    private final Path kompileHome;
    private final KourierAgentEventIndex eventIndex;
    private final KourierScheduleStore scheduleStore;
    private final KourierInboxStateStore inboxStateStore;
    private final KourierPeerBridge peerBridge;
    private final boolean autoIndexEnabled;
    private final CopyOnWriteArrayList<Runnable> changeListeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean localRefreshInFlight = new AtomicBoolean(false);
    private ScheduledExecutorService localIndexScheduler;
    private ScheduledExecutorService peerIndexScheduler;

    @Autowired
    public KourierAggregationService(KourierPeerBridge peerBridge) {
        this(KompileHome.homeDirectory().toPath(), null, null, null, peerBridge, true);
    }

    public KourierAggregationService(
            Path kompileHome,
            KourierAgentEventIndex eventIndex,
            KourierScheduleStore scheduleStore,
            KourierInboxStateStore inboxStateStore,
            KourierPeerBridge peerBridge) {
        this(kompileHome, eventIndex, scheduleStore, inboxStateStore, peerBridge, false);
    }

    private KourierAggregationService(
            Path kompileHome,
            KourierAgentEventIndex eventIndex,
            KourierScheduleStore scheduleStore,
            KourierInboxStateStore inboxStateStore,
            KourierPeerBridge peerBridge,
            boolean autoIndexEnabled) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.eventIndex = eventIndex != null ? eventIndex : new KourierAgentEventIndex(this.kompileHome);
        this.scheduleStore = scheduleStore != null ? scheduleStore : new KourierScheduleStore(this.kompileHome);
        this.inboxStateStore = inboxStateStore != null ? inboxStateStore : new KourierInboxStateStore(this.kompileHome);
        this.peerBridge = peerBridge != null ? peerBridge : new KourierPeerBridge(this.kompileHome, null);
        this.autoIndexEnabled = autoIndexEnabled;
    }

    @PostConstruct
    void startBackgroundAutoIndexing() {
        if (!autoIndexEnabled) return;
        localIndexScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "kourier-local-auto-indexer");
            t.setDaemon(true);
            return t;
        });
        peerIndexScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "kourier-peer-auto-indexer");
            t.setDaemon(true);
            return t;
        });
        localIndexScheduler.scheduleWithFixedDelay(
                this::runLocalAutoIndexCycle, 0L, LOCAL_AUTO_INDEX_INTERVAL_MS, TimeUnit.MILLISECONDS);
        peerIndexScheduler.scheduleWithFixedDelay(
                this::runPeerAutoIndexCycle, 150L, PEER_AUTO_INDEX_INTERVAL_MS, TimeUnit.MILLISECONDS);
        log.info("Kourier continuous live-tail auto-indexer started (local={}ms, peers={}ms)",
                LOCAL_AUTO_INDEX_INTERVAL_MS, PEER_AUTO_INDEX_INTERVAL_MS);
    }

    @PreDestroy
    void stopBackgroundAutoIndexing() {
        if (localIndexScheduler != null) {
            localIndexScheduler.shutdownNow();
        }
        if (peerIndexScheduler != null) {
            peerIndexScheduler.shutdownNow();
        }
    }

    public void addChangeListener(Runnable listener) {
        if (listener != null) {
            changeListeners.addIfAbsent(listener);
        }
    }

    public Path kompileHome() {
        return kompileHome;
    }

    public void triggerAsyncRefresh(boolean forcePeers) {
        if (!autoIndexEnabled) return;
        if (localIndexScheduler != null && !localIndexScheduler.isShutdown()) {
            localIndexScheduler.execute(this::runLocalAutoIndexCycle);
        }
        peerBridge.refreshAllSnapshotsAsync(forcePeers, this::notifyChangeListeners);
    }

    private void runLocalAutoIndexCycle() {
        if (!localRefreshInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            eventIndex.refreshAndList(KourierModels.LOCAL_PEER, 0L, 150);
            notifyChangeListeners();
        } catch (Exception e) {
            log.debug("Kourier local auto-index cycle failed: {}", e.getMessage());
        } finally {
            localRefreshInFlight.set(false);
        }
    }

    private void runPeerAutoIndexCycle() {
        try {
            peerBridge.fetchAllSnapshots(true);
            notifyChangeListeners();
        } catch (Exception e) {
            log.debug("Kourier peer auto-index cycle failed: {}", e.getMessage());
        }
    }

    private void notifyChangeListeners() {
        for (Runnable listener : changeListeners) {
            try {
                listener.run();
            } catch (Exception ignored) {
            }
        }
    }

    private List<AgentEvent> resolveLocalEvents(int limit) {
        if (autoIndexEnabled) {
            return eventIndex.listCached(KourierModels.LOCAL_PEER, 0L, limit);
        }
        return eventIndex.refreshAndList(KourierModels.LOCAL_PEER, 0L, limit);
    }

    private Map<String, PeerSnapshot> resolveRemoteSnapshots(boolean forceRefresh) {
        if (autoIndexEnabled) {
            if (forceRefresh) {
                triggerAsyncRefresh(true);
            }
            return peerBridge.getCachedSnapshots();
        }
        return peerBridge.fetchAllSnapshots(forceRefresh);
    }

    /**
     * Reads a real-time rich live-tail snapshot for either a local session or a remote peer session.
     */
    public SessionTailSnapshot tailSession(String peer, String source, String sessionId, int limit) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId is required.");
        }
        String effectivePeer = (peer == null || peer.isBlank()) ? KourierModels.LOCAL_PEER : peer.trim();
        if (KourierModels.LOCAL_PEER.equalsIgnoreCase(effectivePeer)) {
            return eventIndex.readLocalTail(source, sessionId.trim(), limit);
        }
        return peerBridge.readRemoteSessionTail(effectivePeer, source, sessionId.trim(), limit);
    }

    public KourierScheduleStore scheduleStore() {
        return scheduleStore;
    }

    public KourierInboxStateStore inboxStateStore() {
        return inboxStateStore;
    }

    public OverviewSnapshot overview(Set<String> peerFilter, boolean forceRefresh) {
        long now = System.currentTimeMillis();
        List<AgentEvent> localEvents = resolveLocalEvents(150);
        List<ScheduleItem> localSchedules = scheduleStore.listAll();
        Map<String, PeerSnapshot> remoteSnapshots = resolveRemoteSnapshots(forceRefresh);

        List<AgentEvent> allEvents = new ArrayList<>();
        if (matchesPeer(peerFilter, KourierModels.LOCAL_PEER)) {
            allEvents.addAll(localEvents);
        }
        for (PeerSnapshot snap : remoteSnapshots.values()) {
            if (matchesPeer(peerFilter, snap.peer())) {
                allEvents.addAll(snap.events());
            }
        }

        List<AgentEvent> blocked = allEvents.stream()
                .filter(e -> e.status() == AgentStatus.BLOCKED)
                .sorted(Comparator.comparingLong((AgentEvent e) -> e.blockedSinceMs() > 0 ? e.blockedSinceMs() : e.timestampMs()))
                .toList();
        List<AgentEvent> concluded = allEvents.stream()
                .filter(e -> e.status() == AgentStatus.CONCLUDED)
                .sorted(Comparator.comparingLong(AgentEvent::timestampMs).reversed())
                .limit(24)
                .toList();
        List<AgentEvent> active = allEvents.stream()
                .filter(e -> e.status() == AgentStatus.ACTIVE)
                .sorted(Comparator.comparingLong(AgentEvent::timestampMs).reversed())
                .toList();

        List<InboxItem> inboxItems = buildInbox(localEvents, remoteSnapshots, peerFilter, null, false, null);
        int unreadInbox = (int) inboxItems.stream()
                .filter(i -> i.triageState() == TriageState.UNREAD)
                .count();

        List<ScheduleItem> allSchedules = collectSchedules(localSchedules, remoteSnapshots, peerFilter);
        int activeSchedules = (int) allSchedules.stream()
                .filter(s -> s.status() == ScheduleStatus.ACTIVE)
                .count();

        List<PeerHealthSummary> peers = buildPeerHealth(localEvents, localSchedules, remoteSnapshots);

        return new OverviewSnapshot(now, peers, blocked, concluded, active, unreadInbox, activeSchedules);
    }

    public List<PeerHealthSummary> listPeers(boolean forceRefresh) {
        List<AgentEvent> localEvents = resolveLocalEvents(150);
        List<ScheduleItem> localSchedules = scheduleStore.listAll();
        Map<String, PeerSnapshot> remoteSnapshots = resolveRemoteSnapshots(forceRefresh);
        return buildPeerHealth(localEvents, localSchedules, remoteSnapshots);
    }

    public List<AgentEvent> listEvents(Set<String> peerFilter, String statusFilter, int limit) {
        List<AgentEvent> all = new ArrayList<>();
        if (matchesPeer(peerFilter, KourierModels.LOCAL_PEER)) {
            all.addAll(resolveLocalEvents(limit));
        }
        Map<String, PeerSnapshot> remote = resolveRemoteSnapshots(false);
        for (PeerSnapshot snap : remote.values()) {
            if (matchesPeer(peerFilter, snap.peer())) {
                all.addAll(snap.events());
            }
        }
        if (statusFilter != null && !statusFilter.isBlank() && !"ALL".equalsIgnoreCase(statusFilter)) {
            try {
                AgentStatus wanted = AgentStatus.valueOf(statusFilter.trim().toUpperCase(Locale.ROOT));
                all.removeIf(e -> e.status() != wanted);
            } catch (IllegalArgumentException ignored) {
            }
        }
        all.sort(Comparator.comparingLong(AgentEvent::timestampMs).reversed());
        int cap = limit <= 0 ? 150 : Math.min(limit, 500);
        return all.size() > cap ? new ArrayList<>(all.subList(0, cap)) : all;
    }

    public List<InboxItem> listInbox(Set<String> peerFilter, String kindFilter, boolean includeArchived, String query) {
        List<AgentEvent> localEvents = resolveLocalEvents(150);
        Map<String, PeerSnapshot> remote = resolveRemoteSnapshots(false);
        return buildInbox(localEvents, remote, peerFilter, kindFilter, includeArchived, query);
    }

    public TriageRecord triageInbox(
            String itemId,
            String peer,
            String messageId,
            TriageState state,
            long snoozeUntilMs) throws IOException {
        TriageRecord local = inboxStateStore.setTriage(itemId, state, snoozeUntilMs);
        if (peer != null && !peer.isBlank() && !KourierModels.LOCAL_PEER.equalsIgnoreCase(peer)) {
            try {
                peerBridge.ackRemoteInbox(peer, itemId, messageId,
                        state != null ? state.name() : TriageState.ACKED.name(), snoozeUntilMs);
            } catch (Exception ignored) {
                // Local triage overlay is authoritative even if peer is temporarily offline.
            }
        }
        return local;
    }

    public Map<String, Object> replyInbox(
            String peer,
            String sessionId,
            String targetSessionId,
            String replyToMessageId,
            String message) throws IOException {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("Reply message is required.");
        }
        String effectivePeer = (peer == null || peer.isBlank()) ? KourierModels.LOCAL_PEER : peer.trim();
        if (!KourierModels.LOCAL_PEER.equalsIgnoreCase(effectivePeer)) {
            if (sessionId != null && !sessionId.isBlank()) {
                try {
                    JsonNode promptRes = peerBridge.sendRemoteSessionPrompt(effectivePeer, sessionId, message);
                    if (promptRes.path("ok").asBoolean(false)) {
                        return Map.of("ok", true, "transport", "peer-session-inbox", "peer", effectivePeer,
                                "requestId", promptRes.path("requestId").asText(""));
                    }
                } catch (Exception ignored) {
                    // Fall through to peer coordination message bus
                }
            }
            JsonNode sent = peerBridge.sendRemoteMessage(effectivePeer, targetSessionId, message, replyToMessageId);
            return Map.of("ok", sent.path("ok").asBoolean(true), "transport", "peer-message-bus",
                    "peer", effectivePeer, "response", sent);
        }

        // Local reply: deliver into SessionChannelInbox if live listener exists
        if (sessionId != null && !sessionId.isBlank() && SessionChannelInbox.isSafeSessionId(sessionId)) {
            Path convDir = kompileHome.resolve("conversations");
            if (SessionChannelInbox.isLiveListener(convDir, sessionId)) {
                Path inboxDir = SessionChannelInbox.inboxDir(convDir, sessionId);
                Files.createDirectories(inboxDir);
                String reqId = "kourier-" + UUID.randomUUID().toString().substring(0, 8);
                SessionChannelInbox.Request req = new SessionChannelInbox.Request(
                        reqId, "kourier", message.trim(), Instant.now().toString());
                Path tmp = Files.createTempFile(inboxDir, ".req-", ".tmp");
                Path dest = inboxDir.resolve("req-" + System.currentTimeMillis() + "-" + reqId + ".json");
                Files.writeString(tmp, MAPPER.writeValueAsString(req), StandardCharsets.UTF_8);
                Files.move(tmp, dest);
                return Map.of("ok", true, "transport", "local-session-inbox", "peer", KourierModels.LOCAL_PEER,
                        "requestId", reqId);
            }
        }
        return Map.of("ok", false, "error",
                "Target session has no live interactive inbox listener; click 'Open in Chat' to resume in Web Harness.");
    }

    public List<CalendarEntry> listCalendar(long fromMs, long toMs, Set<String> peerFilter) {
        long start = fromMs > 0 ? fromMs : System.currentTimeMillis() - 7L * 86_400_000L;
        long end = toMs > start ? toMs : start + 35L * 86_400_000L;
        Instant fromInst = Instant.ofEpochMilli(start);
        Instant toInst = Instant.ofEpochMilli(end);
        long rangeDays = Math.max(1L, (end - start) / 86_400_000L);
        int maxOccurrences;
        int maxPerDay;
        if (rangeDays <= 2) {
            maxOccurrences = 96;
            maxPerDay = 48;
        } else if (rangeDays <= 10) {
            maxOccurrences = 84;
            maxPerDay = 6;
        } else if (rangeDays <= 45) {
            maxOccurrences = 90;
            maxPerDay = 2;
        } else {
            maxOccurrences = 366;
            maxPerDay = 1;
        }

        List<AgentEvent> localEvents = resolveLocalEvents(200);
        List<ScheduleItem> localSchedules = scheduleStore.listAll();
        List<ScheduleRunRecord> localRuns = scheduleStore.listRuns(150);
        Map<String, PeerSnapshot> remote = resolveRemoteSnapshots(false);

        List<CalendarEntry> entries = new ArrayList<>();

        // 1. Live, blocked, and concluded agent events
        List<AgentEvent> allEvents = new ArrayList<>();
        if (matchesPeer(peerFilter, KourierModels.LOCAL_PEER)) allEvents.addAll(localEvents);
        for (PeerSnapshot snap : remote.values()) {
            if (matchesPeer(peerFilter, snap.peer())) allEvents.addAll(snap.events());
        }
        for (AgentEvent ev : allEvents) {
            if (ev.timestampMs() < start || ev.timestampMs() > end) continue;
            CalendarEntryKind kind = switch (ev.status()) {
                case ACTIVE -> CalendarEntryKind.AGENT_ACTIVE;
                case BLOCKED -> CalendarEntryKind.AGENT_BLOCKED;
                default -> CalendarEntryKind.AGENT_CONCLUDED;
            };
            entries.add(new CalendarEntry(
                    "cal:" + ev.eventId(),
                    kind,
                    ev.peer(),
                    ev.title(),
                    ev.summary(),
                    ev.timestampMs(),
                    false,
                    ev.status().name(),
                    null,
                    ev.sessionId(),
                    ev.source(),
                    ev.workingDirectory(),
                    ev.projectName(),
                    ev.blockedKind(),
                    ev.blockedReason()
            ));
        }

        // 2. Historical schedule runs
        List<ScheduleRunRecord> allRuns = new ArrayList<>();
        if (matchesPeer(peerFilter, KourierModels.LOCAL_PEER)) allRuns.addAll(localRuns);
        for (PeerSnapshot snap : remote.values()) {
            if (matchesPeer(peerFilter, snap.peer())) allRuns.addAll(snap.runs());
        }
        for (ScheduleRunRecord run : allRuns) {
            if (run.firedAtMs() < start || run.firedAtMs() > end) continue;
            entries.add(new CalendarEntry(
                    "cal:run:" + run.runId(),
                    CalendarEntryKind.SCHEDULE_RUN,
                    run.peer() != null ? run.peer() : KourierModels.LOCAL_PEER,
                    run.scheduleTitle(),
                    run.summary(),
                    run.firedAtMs(),
                    false,
                    run.status(),
                    run.scheduleId(),
                    run.sessionId(),
                    "kompile",
                    run.workingDirectory(),
                    deriveProjectName(run.workingDirectory()),
                    BlockedKind.NONE,
                    run.error()
            ));
        }

        // 3. Projected occurrences for reminders, recurring tasks, and pre-existing CLI/session loops
        List<ScheduleItem> allSchedules = collectSchedules(localSchedules, remote, peerFilter);
        for (ScheduleItem s : allSchedules) {
            List<Instant> occ = KourierCronSupport.projectOccurrences(s, fromInst, toInst, maxOccurrences, maxPerDay);
            CalendarEntryKind kind = s.kind() == ScheduleKind.REMINDER
                    ? CalendarEntryKind.REMINDER
                    : CalendarEntryKind.RECURRING_TASK;
            for (Instant inst : occ) {
                entries.add(new CalendarEntry(
                        "cal:sched:" + s.id() + ":" + inst.toEpochMilli(),
                        kind,
                        s.targetPeer() != null ? s.targetPeer() : KourierModels.LOCAL_PEER,
                        s.title(),
                        s.prompt() != null ? s.prompt() : (s.schedule() != null ? "Schedule: " + s.schedule() : "Reminder"),
                        inst.toEpochMilli(),
                        inst.isAfter(Instant.now()),
                        s.status().name(),
                        s.id(),
                        s.targetSessionId() != null ? s.targetSessionId() : s.lastResultSessionId(),
                        "kompile",
                        s.workingDirectory(),
                        deriveProjectName(s.workingDirectory()),
                        BlockedKind.NONE,
                        null
                ));
            }
        }

        entries.sort(Comparator.comparingLong(CalendarEntry::startMs));
        return entries;
    }

    public List<ScheduleItem> listSchedules(Set<String> peerFilter) {
        List<ScheduleItem> localSchedules = scheduleStore.listAll();
        Map<String, PeerSnapshot> remote = resolveRemoteSnapshots(false);
        return collectSchedules(localSchedules, remote, peerFilter);
    }

    public List<ScheduleRunRecord> listRuns(Set<String> peerFilter, int limit) {
        List<ScheduleRunRecord> all = new ArrayList<>();
        if (matchesPeer(peerFilter, KourierModels.LOCAL_PEER)) {
            all.addAll(scheduleStore.listRuns(limit));
        }
        Map<String, PeerSnapshot> remote = resolveRemoteSnapshots(false);
        for (PeerSnapshot snap : remote.values()) {
            if (matchesPeer(peerFilter, snap.peer())) {
                all.addAll(snap.runs());
            }
        }
        all.sort(Comparator.comparingLong(ScheduleRunRecord::firedAtMs).reversed());
        int cap = limit <= 0 ? 100 : Math.min(limit, 300);
        return all.size() > cap ? new ArrayList<>(all.subList(0, cap)) : all;
    }

    /**
     * Lists known local and remote chats for the searchable Chat Picker UI (no manual UUID entry).
     */
    public List<ChatPickerOption> listChatPickerOptions(Set<String> peerFilter) {
        List<AgentEvent> all = listEvents(peerFilter, null, 250);
        Map<String, ChatPickerOption> dedup = new LinkedHashMap<>();
        for (AgentEvent ev : all) {
            if (ev.sessionId() == null || ev.sessionId().isBlank()) continue;
            String key = ev.peer() + ":" + ev.source() + ":" + ev.sessionId();
            dedup.putIfAbsent(key, new ChatPickerOption(
                    ev.peer(),
                    ev.sessionId(),
                    ev.source(),
                    ev.sourceDisplayName(),
                    ev.title(),
                    ev.workingDirectory(),
                    ev.projectName(),
                    ev.status(),
                    ev.timestampMs()
            ));
        }
        return new ArrayList<>(dedup.values());
    }

    public ScheduleItem upsertSchedule(ScheduleItem item) throws IOException {
        return upsertSchedule(item, null);
    }

    public ScheduleItem upsertSchedule(ScheduleItem item, String previousPeer) throws IOException {
        String targetPeer = (item.targetPeer() == null || item.targetPeer().isBlank())
                ? KourierModels.LOCAL_PEER
                : item.targetPeer().trim();
        String prevPeer = (previousPeer == null || previousPeer.isBlank()) ? null : previousPeer.trim();

        ScheduleItem saved;
        if (KourierModels.LOCAL_PEER.equalsIgnoreCase(targetPeer)) {
            saved = scheduleStore.upsert(item.withTargetPeer(KourierModels.LOCAL_PEER));
        } else {
            // Remote peer executes schedules whose targetPeer == "local" on that peer.
            JsonNode resp = peerBridge.upsertRemoteSchedule(targetPeer, item.withTargetPeer(KourierModels.LOCAL_PEER));
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException(resp.path("error").asText("Failed to save schedule on peer " + targetPeer));
            }
            ScheduleItem remoteSaved = MAPPER.treeToValue(resp.path("schedule"), ScheduleItem.class);
            saved = remoteSaved.withTargetPeer(targetPeer);
        }

        // If the user edited an existing schedule and moved it to a different peer, clean up the old peer's copy.
        if (prevPeer != null && !prevPeer.equalsIgnoreCase(targetPeer)
                && item.id() != null && !item.id().isBlank()) {
            try {
                scheduleAction(prevPeer, item.id(), "delete");
            } catch (Exception e) {
                log.debug("Could not remove migrated schedule '{}' from previous peer '{}': {}",
                        item.id(), prevPeer, e.getMessage());
            }
        }
        return saved;
    }

    /**
     * Returns selectable models, providers, and agents for scheduled wake-ups without blocking HTTP
     * on remote peer RPCs (peer models refresh asynchronously in the background).
     */
    public ModelCatalogResponse listModelCatalog() {
        String defaultProvider = null;
        String defaultModel = null;
        String defaultAgent = "coder";
        Map<String, ModelOption> byId = new LinkedHashMap<>();

        // 1. Read host defaults & configured modelCatalog from ~/.kompile/chat-config.json
        Path chatConfigFile = kompileHome.resolve("chat-config.json");
        if (Files.isRegularFile(chatConfigFile)) {
            try {
                JsonNode cfg = MAPPER.readTree(Files.readString(chatConfigFile, StandardCharsets.UTF_8));
                defaultProvider = blankToNull(cfg.path("provider").asText(null));
                defaultModel = blankToNull(cfg.path("model").asText(null));
                String cfgAgent = blankToNull(cfg.path("defaultAgent").asText(null));
                if (cfgAgent != null) defaultAgent = cfgAgent;
                if (defaultModel != null) {
                    String label = defaultModel + (defaultProvider != null ? " (" + defaultProvider + " · default)" : " (default)");
                    byId.put(defaultModel, new ModelOption(
                            defaultModel, label, defaultProvider, KourierModels.LOCAL_PEER, "host-default", true));
                }
                JsonNode catalog = cfg.path("modelCatalog");
                if (catalog.isObject()) {
                    catalog.fields().forEachRemaining(entry -> {
                        String prov = entry.getKey();
                        JsonNode val = entry.getValue();
                        if (val.isArray()) {
                            for (JsonNode m : val) {
                                String mid = m.isTextual() ? m.asText("").trim() : m.path("id").asText("").trim();
                                if (!mid.isEmpty()) {
                                    byId.putIfAbsent(mid, new ModelOption(
                                            mid, mid + " (" + prov + ")", prov, KourierModels.LOCAL_PEER, "catalog", false));
                                }
                            }
                        }
                    });
                }
            } catch (Exception ignored) {
            }
        }

        // 2. Local staged models (~/.kompile/models/pipelines/*)
        Path pipelinesDir = kompileHome.resolve("models").resolve("pipelines");
        if (Files.isDirectory(pipelinesDir)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(pipelinesDir)) {
                for (Path p : ds) {
                    if (!Files.isDirectory(p)) continue;
                    String name = p.getFileName().toString();
                    if (name.startsWith(".")) continue;
                    byId.putIfAbsent(name, new ModelOption(
                            name, name + " (local)", "kompile-local", KourierModels.LOCAL_PEER, "local-model", false));
                }
            } catch (IOException ignored) {
            }
        }

        // 3. Cached peer-hosted models (non-blocking; kicks off background refresh when stale)
        for (ModelOption pm : peerBridge.getCachedPeerModels()) {
            byId.putIfAbsent(pm.id(), pm);
        }

        // 4. Models recently observed in active/recent sessions across local + peers
        for (AgentEvent ev : resolveLocalEvents(80)) {
            String m = blankToNull(ev.model());
            if (m != null) {
                byId.putIfAbsent(m, new ModelOption(
                        m, m + " (recent)", null, KourierModels.LOCAL_PEER, "recent", false));
            }
        }

        // 5. Common provider shortcuts (only added if not already present)
        for (String[] preset : new String[][]{
                {"claude-sonnet-4-6", "anthropic"},
                {"claude-haiku-4-5", "anthropic"},
                {"claude-opus-4-6", "anthropic"},
                {"gpt-5.4", "openai"},
                {"gpt-5.2-codex", "openai"},
                {"gemini-2.5-pro", "gemini"},
                {"gemini-2.5-flash", "gemini"}
        }) {
            byId.putIfAbsent(preset[0], new ModelOption(
                    preset[0], preset[0] + " (" + preset[1] + ")", preset[1], KourierModels.LOCAL_PEER, "preset", false));
        }

        LinkedHashSet<String> providers = new LinkedHashSet<>();
        if (defaultProvider != null) providers.add(defaultProvider);
        providers.addAll(List.of(
                "anthropic", "openai", "gemini", "kompile-local", "peer",
                "claude", "codex", "opencode", "agy", "ollama", "openrouter"));

        LinkedHashSet<String> agents = new LinkedHashSet<>();
        if (defaultAgent != null) agents.add(defaultAgent);
        agents.addAll(List.of("coder", "researcher", "architect", "reviewer"));
        Path agentsDir = kompileHome.resolve("agents");
        if (Files.isDirectory(agentsDir)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(agentsDir)) {
                for (Path p : ds) {
                    String fn = p.getFileName().toString();
                    if (fn.endsWith(".md") || fn.endsWith(".json") || fn.endsWith(".yaml") || fn.endsWith(".yml")) {
                        String base = fn.replaceFirst("\\.[^.]+$", "");
                        if (!base.isBlank()) agents.add(base);
                    }
                }
            } catch (IOException ignored) {
            }
        }

        return new ModelCatalogResponse(
                defaultProvider,
                defaultModel,
                defaultAgent,
                new ArrayList<>(byId.values()),
                new ArrayList<>(providers),
                new ArrayList<>(agents));
    }

    public Optional<ScheduleItem> scheduleAction(String peer, String id, String action) throws IOException {
        String targetPeer = (peer == null || peer.isBlank()) ? KourierModels.LOCAL_PEER : peer.trim();
        String norm = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if (!KourierModels.LOCAL_PEER.equalsIgnoreCase(targetPeer)) {
            JsonNode resp = peerBridge.actionRemoteSchedule(targetPeer, id, norm);
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException(resp.path("error").asText("Remote schedule action failed"));
            }
            if (resp.has("schedule") && resp.get("schedule").isObject()) {
                return Optional.of(MAPPER.treeToValue(resp.get("schedule"), ScheduleItem.class));
            }
            return Optional.empty();
        }
        return switch (norm) {
            case "pause" -> scheduleStore.updateStatus(id, ScheduleStatus.PAUSED);
            case "resume", "activate" -> scheduleStore.updateStatus(id, ScheduleStatus.ACTIVE);
            case "complete" -> scheduleStore.updateStatus(id, ScheduleStatus.COMPLETED);
            case "delete", "remove" -> {
                scheduleStore.delete(id);
                yield Optional.empty();
            }
            default -> throw new IllegalArgumentException("Unsupported schedule action: " + action);
        };
    }

    private List<ScheduleItem> collectSchedules(
            List<ScheduleItem> localSchedules,
            Map<String, PeerSnapshot> remote,
            Set<String> peerFilter) {
        List<ScheduleItem> out = new ArrayList<>();
        if (matchesPeer(peerFilter, KourierModels.LOCAL_PEER)) {
            out.addAll(localSchedules);
        }
        for (PeerSnapshot snap : remote.values()) {
            if (!matchesPeer(peerFilter, snap.peer())) continue;
            for (ScheduleItem s : snap.schedules()) {
                String p = (s.targetPeer() == null || s.targetPeer().isBlank() || KourierModels.LOCAL_PEER.equals(s.targetPeer()))
                        ? snap.peer() : s.targetPeer();
                out.add(s.withTargetPeer(p));
            }
        }
        return out;
    }

    private List<InboxItem> buildInbox(
            List<AgentEvent> localEvents,
            Map<String, PeerSnapshot> remoteSnapshots,
            Set<String> peerFilter,
            String kindFilter,
            boolean includeArchived,
            String query) {

        Map<String, TriageRecord> triageMap = inboxStateStore.loadTriageMap();
        long now = System.currentTimeMillis();
        List<InboxItem> items = new ArrayList<>();

        // 1. Agent events (Blocked & Concluded) across local + peers
        List<AgentEvent> allEvents = new ArrayList<>();
        if (matchesPeer(peerFilter, KourierModels.LOCAL_PEER)) allEvents.addAll(localEvents);
        for (PeerSnapshot snap : remoteSnapshots.values()) {
            if (matchesPeer(peerFilter, snap.peer())) allEvents.addAll(snap.events());
        }
        for (AgentEvent ev : allEvents) {
            if (ev.status() == AgentStatus.ACTIVE) continue;
            String id = ev.eventId();
            TriageRecord tr = triageMap.get(id);
            TriageState state = effectiveTriage(tr, now);
            boolean blocked = ev.status() == AgentStatus.BLOCKED;
            items.add(new InboxItem(
                    id,
                    ev.peer(),
                    blocked ? InboxItemKind.BLOCKED_AGENT : InboxItemKind.CONCLUDED_AGENT,
                    blocked ? Priority.URGENT : Priority.NORMAL,
                    ev.title(),
                    blocked ? (ev.blockedReason() != null ? ev.blockedReason() : ev.summary()) : ev.summary(),
                    ev.timestampMs(),
                    state,
                    tr != null ? tr.snoozeUntilMs() : 0L,
                    ev.sessionId(),
                    ev.source(),
                    ev.workingDirectory(),
                    ev.projectName(),
                    ev.agent(),
                    ev.blockedKind(),
                    ev.blockedReason(),
                    null,
                    null,
                    null,
                    null,
                    null,
                    blocked,
                    true
            ));
        }

        // 2. Local fired alerts (reminders & schedule runs)
        if (matchesPeer(peerFilter, KourierModels.LOCAL_PEER)) {
            for (KourierAlert alert : inboxStateStore.listAlerts(100)) {
                TriageRecord tr = triageMap.get(alert.id());
                items.add(new InboxItem(
                        alert.id(),
                        alert.peer() != null ? alert.peer() : KourierModels.LOCAL_PEER,
                        alert.kind(),
                        alert.priority(),
                        alert.title(),
                        alert.body(),
                        alert.timestampMs(),
                        effectiveTriage(tr, now),
                        tr != null ? tr.snoozeUntilMs() : 0L,
                        alert.sessionId(),
                        alert.source() != null ? alert.source() : "kompile",
                        alert.workingDirectory(),
                        deriveProjectName(alert.workingDirectory()),
                        null,
                        BlockedKind.NONE,
                        null,
                        null,
                        null,
                        null,
                        null,
                        alert.scheduleId(),
                        false,
                        true
                ));
            }
            // Local coordination messages & channel inbox requests
            addLocalCoordinationMessages(items, triageMap, now);
            addLocalChannelInbox(items, triageMap, now);
        }

        // 3. Remote peer alerts, coordination messages & channel inbox requests
        for (PeerSnapshot snap : remoteSnapshots.values()) {
            if (!matchesPeer(peerFilter, snap.peer())) continue;
            for (KourierAlert alert : snap.alerts()) {
                String id = "peer:" + snap.peer() + ":" + alert.id();
                TriageRecord tr = triageMap.get(id);
                items.add(new InboxItem(
                        id, snap.peer(), alert.kind(), alert.priority(), alert.title(), alert.body(),
                        alert.timestampMs(), effectiveTriage(tr, now), tr != null ? tr.snoozeUntilMs() : 0L,
                        alert.sessionId(), alert.source(), alert.workingDirectory(),
                        deriveProjectName(alert.workingDirectory()), null, BlockedKind.NONE, null,
                        null, null, null, null, alert.scheduleId(), false, true));
            }
            for (JsonNode msg : snap.coordinationMessages()) {
                addCoordinationMessageNode(items, snap.peer(), msg, triageMap, now);
            }
            for (JsonNode req : snap.channelInbox()) {
                addChannelInboxNode(items, snap.peer(), req, triageMap, now);
            }
        }

        // Filter
        String normKind = kindFilter == null ? "" : kindFilter.trim().toUpperCase(Locale.ROOT);
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        items.removeIf(item -> {
            if (!includeArchived && item.triageState() == TriageState.ARCHIVED) return true;
            if (!includeArchived && item.triageState() == TriageState.SNOOZED && item.snoozeUntilMs() > now) return true;
            if (!normKind.isEmpty() && !"ALL".equals(normKind)) {
                if ("NEEDS_ATTENTION".equals(normKind)) {
                    if (item.triageState() == TriageState.ACKED || item.triageState() == TriageState.ARCHIVED) return true;
                    if (item.kind() != InboxItemKind.BLOCKED_AGENT && item.kind() != InboxItemKind.PEER_MESSAGE
                            && item.kind() != InboxItemKind.REMINDER_FIRED && item.kind() != InboxItemKind.CHANNEL_INBOX) {
                        return true;
                    }
                } else if (!item.kind().name().equals(normKind)) {
                    return true;
                }
            }
            if (!q.isEmpty()) {
                String hay = (safeStr(item.title()) + " " + safeStr(item.body()) + " "
                        + safeStr(item.peer()) + " " + safeStr(item.projectName()) + " "
                        + safeStr(item.source()) + " " + safeStr(item.fromAgent())).toLowerCase(Locale.ROOT);
                return !hay.contains(q);
            }
            return false;
        });

        items.sort(Comparator.comparingInt((InboxItem i) -> i.kind() == InboxItemKind.BLOCKED_AGENT ? 0 : 1)
                .thenComparingInt(i -> i.triageState() == TriageState.UNREAD ? 0 : 1)
                .thenComparing(Comparator.comparingLong(InboxItem::timestampMs).reversed()));
        return items;
    }

    private void addLocalCoordinationMessages(List<InboxItem> items, Map<String, TriageRecord> triageMap, long now) {
        Set<Path> msgDirs = new LinkedHashSet<>();
        msgDirs.add(kompileHome.resolve("coordination").resolve("system").resolve(".kompile").resolve("coordination").resolve("messages"));
        String wd = System.getProperty(WebChatContext.WORKING_DIRECTORY);
        if (wd != null && !wd.isBlank()) {
            msgDirs.add(Path.of(wd).resolve(".kompile").resolve("coordination").resolve("messages"));
        }
        for (Path dir : msgDirs) {
            if (!Files.isDirectory(dir)) continue;
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.json")) {
                for (Path file : ds) {
                    if (!Files.isRegularFile(file)) continue;
                    try {
                        JsonNode n = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
                        addCoordinationMessageNode(items, KourierModels.LOCAL_PEER, n, triageMap, now);
                    } catch (Exception ignored) {
                    }
                }
            } catch (IOException ignored) {
            }
        }
    }

    private void addCoordinationMessageNode(
            List<InboxItem> items, String peer, JsonNode msg, Map<String, TriageRecord> triageMap, long now) {
        if (msg == null || !msg.isObject()) return;
        String msgId = msg.path("messageId").asText(msg.path("id").asText(""));
        if (msgId.isBlank()) return;
        String content = msg.path("message").asText(msg.path("content").asText(""));
        String fromAgent = msg.path("senderAgent").asText(msg.path("fromAgent").asText("agent"));
        String fromPeer = msg.path("fromPeer").asText(peer);
        boolean acked = msg.path("acknowledged").asBoolean(false);
        boolean requiresAck = msg.path("requiresAck").asBoolean(false);
        long ts = msg.path("createdAtMs").asLong(0L);
        if (ts <= 0) {
            Instant parsed = KourierCronSupport.parseInstantOrNull(msg.path("timestamp").asText(msg.path("createdAt").asText("")));
            ts = parsed != null ? parsed.toEpochMilli() : now;
        }
        String id = "msg:" + peer + ":" + msgId;
        TriageRecord tr = triageMap.get(id);
        TriageState state = tr != null ? effectiveTriage(tr, now) : (acked ? TriageState.ACKED : TriageState.UNREAD);
        items.add(new InboxItem(
                id,
                peer,
                InboxItemKind.PEER_MESSAGE,
                requiresAck ? Priority.HIGH : Priority.NORMAL,
                "Message from " + fromAgent + (fromPeer != null && !fromPeer.equals(peer) ? " (" + fromPeer + ")" : ""),
                content,
                ts,
                state,
                tr != null ? tr.snoozeUntilMs() : 0L,
                blankToNull(msg.path("senderSessionId").asText(msg.path("targetSessionId").asText(""))),
                "kompile",
                null,
                null,
                fromAgent,
                BlockedKind.NONE,
                null,
                msgId,
                fromPeer,
                fromAgent,
                null,
                null,
                requiresAck,
                true
        ));
    }

    private void addLocalChannelInbox(List<InboxItem> items, Map<String, TriageRecord> triageMap, long now) {
        Path convDir = kompileHome.resolve("conversations");
        if (!Files.isDirectory(convDir)) return;
        try (DirectoryStream<Path> sessions = Files.newDirectoryStream(convDir)) {
            for (Path sDir : sessions) {
                if (!Files.isDirectory(sDir)) continue;
                String sessionId = sDir.getFileName().toString();
                if (!SessionChannelInbox.isSafeSessionId(sessionId)) continue;
                Path inboxDir = sDir.resolve("channel-inbox");
                if (!Files.isDirectory(inboxDir)) continue;
                try (DirectoryStream<Path> reqs = Files.newDirectoryStream(inboxDir, "req-*.json")) {
                    for (Path reqFile : reqs) {
                        try {
                            JsonNode n = MAPPER.readTree(Files.readString(reqFile, StandardCharsets.UTF_8));
                            com.fasterxml.jackson.databind.node.ObjectNode wrapped = MAPPER.createObjectNode();
                            wrapped.put("sessionId", sessionId);
                            wrapped.put("requestId", n.path("requestId").asText(reqFile.getFileName().toString()));
                            wrapped.put("channelSource", n.path("source").asText("channel"));
                            wrapped.put("prompt", n.path("prompt").asText(""));
                            wrapped.put("createdAt", n.path("createdAt").asText(""));
                            wrapped.put("lastModifiedMillis", Files.getLastModifiedTime(reqFile).toMillis());
                            addChannelInboxNode(items, KourierModels.LOCAL_PEER, wrapped, triageMap, now);
                        } catch (Exception ignored) {
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void addChannelInboxNode(
            List<InboxItem> items, String peer, JsonNode req, Map<String, TriageRecord> triageMap, long now) {
        String reqId = req.path("requestId").asText("");
        if (reqId.isBlank()) return;
        String sessionId = req.path("sessionId").asText("");
        String channelSource = req.path("channelSource").asText("channel");
        String prompt = req.path("prompt").asText("");
        long ts = req.path("lastModifiedMillis").asLong(0L);
        if (ts <= 0) {
            Instant parsed = KourierCronSupport.parseInstantOrNull(req.path("createdAt").asText(""));
            ts = parsed != null ? parsed.toEpochMilli() : now;
        }
        String id = "chan:" + peer + ":" + sessionId + ":" + reqId;
        TriageRecord tr = triageMap.get(id);
        items.add(new InboxItem(
                id,
                peer,
                InboxItemKind.CHANNEL_INBOX,
                Priority.HIGH,
                "[" + channelSource + "] Incoming message for " + sessionId,
                prompt,
                ts,
                effectiveTriage(tr, now),
                tr != null ? tr.snoozeUntilMs() : 0L,
                sessionId,
                "kompile",
                null,
                null,
                null,
                BlockedKind.INBOX_PENDING,
                null,
                reqId,
                peer,
                channelSource,
                channelSource,
                null,
                true,
                true
        ));
    }

    private List<PeerHealthSummary> buildPeerHealth(
            List<AgentEvent> localEvents,
            List<ScheduleItem> localSchedules,
            Map<String, PeerSnapshot> remoteSnapshots) {
        List<PeerHealthSummary> peers = new ArrayList<>();
        Map<String, TriageRecord> triageMap = inboxStateStore.loadTriageMap();
        long now = System.currentTimeMillis();

        int localActive = (int) localEvents.stream().filter(e -> e.status() == AgentStatus.ACTIVE).count();
        int localBlocked = (int) localEvents.stream().filter(e -> e.status() == AgentStatus.BLOCKED).count();
        int localConcluded = (int) localEvents.stream().filter(e -> e.status() == AgentStatus.CONCLUDED).count();
        int localUnread = (int) localEvents.stream()
                .filter(e -> e.status() != AgentStatus.ACTIVE)
                .filter(e -> effectiveTriage(triageMap.get(e.eventId()), now) == TriageState.UNREAD)
                .count();
        peers.add(new PeerHealthSummary(
                KourierModels.LOCAL_PEER, true, true, false, "", localHostname(), now,
                localActive, localBlocked, localConcluded, localUnread, localSchedules.size(), null));

        for (PeerSnapshot snap : remoteSnapshots.values()) {
            int act = (int) snap.events().stream().filter(e -> e.status() == AgentStatus.ACTIVE).count();
            int blk = (int) snap.events().stream().filter(e -> e.status() == AgentStatus.BLOCKED).count();
            int con = (int) snap.events().stream().filter(e -> e.status() == AgentStatus.CONCLUDED).count();
            int unread = (int) snap.events().stream()
                    .filter(e -> e.status() != AgentStatus.ACTIVE)
                    .filter(e -> effectiveTriage(triageMap.get(e.eventId()), now) == TriageState.UNREAD)
                    .count();
            peers.add(new PeerHealthSummary(
                    snap.peer(), false, snap.reachable(), snap.inboundOnly(), snap.address(), snap.hostname(),
                    snap.fetchedAtMs(), act, blk, con, unread, snap.schedules().size(), snap.error()));
        }
        return peers;
    }

    private static TriageState effectiveTriage(TriageRecord rec, long nowMs) {
        if (rec == null || rec.state() == null) {
            return TriageState.UNREAD;
        }
        if (rec.state() == TriageState.SNOOZED && rec.snoozeUntilMs() > 0 && rec.snoozeUntilMs() <= nowMs) {
            return TriageState.UNREAD;
        }
        return rec.state();
    }

    private static boolean matchesPeer(Set<String> peerFilter, String peer) {
        if (peerFilter == null || peerFilter.isEmpty()) return true;
        if (peerFilter.contains("all") || peerFilter.contains("*")) return true;
        return peerFilter.contains(peer);
    }

    private static String localHostname() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
            return "localhost";
        }
    }

    private static String deriveProjectName(String wd) {
        if (wd == null || wd.isBlank()) return null;
        try {
            Path p = Path.of(wd).normalize().getFileName();
            return p != null ? p.toString() : wd;
        } catch (Exception ignored) {
            return wd;
        }
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }
}
