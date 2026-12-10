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
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Real-time change broadcaster for Kompile Coding Tools (:8084).
 *
 * <p>Polls {@link DiffIndexService#loadNewFromDisk()} on a lightweight background interval
 * (fast two-{@code stat()} catalog tail read) whenever one or more browser clients are
 * subscribed via SSE, and pushes structured {@code diff-update} events identifying the exact
 * sessions and files that gained new diffs.</p>
 */
@Service
public class CodingToolsLiveEventsService {

    private static final Logger log = LoggerFactory.getLogger(CodingToolsLiveEventsService.class);
    private static final long POLL_INTERVAL_MS = 1_500L;
    private static final long HEARTBEAT_INTERVAL_MS = 25_000L;
    private static final long EMITTER_TIMEOUT_MS = 0L; // Managed by client reconnect + heartbeat

    private final DiffIndexService diffIndexService;
    private final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final AtomicLong revision = new AtomicLong(0L);
    private final AtomicBoolean schedulerStarted = new AtomicBoolean(false);
    private final Object pollLock = new Object();

    private ScheduledExecutorService scheduler;
    private volatile long lastHeartbeatAtMs = System.currentTimeMillis();
    private volatile SnapshotState lastState;

    @Autowired
    public CodingToolsLiveEventsService(@Autowired(required = false) DiffIndexService diffIndexService) {
        this.diffIndexService = diffIndexService;
    }

    /** Subscribe a browser client to real-time diff/conversation updates over SSE. */
    public SseEmitter subscribe() {
        ensureSchedulerStarted();
        SseEmitter emitter = new SseEmitter(EMITTER_TIMEOUT_MS);
        emitters.add(emitter);

        Runnable cleanup = () -> emitters.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        LiveDiffEvent initial = currentSnapshot(true);
        try {
            emitter.send(SseEmitter.event()
                    .name("snapshot")
                    .id(String.valueOf(initial.revision()))
                    .data(initial, MediaType.APPLICATION_JSON));
        } catch (Exception e) {
            emitters.remove(emitter);
        }
        return emitter;
    }

    /** Returns the latest live state snapshot (optionally syncing from disk first). */
    public LiveDiffEvent currentSnapshot(boolean syncDisk) {
        synchronized (pollLock) {
            if (syncDisk && diffIndexService != null) {
                try {
                    diffIndexService.loadNewFromDisk();
                } catch (Exception e) {
                    log.debug("Disk sync during live snapshot failed: {}", e.getMessage());
                }
            }
            SnapshotState current = captureState();
            if (lastState == null) {
                lastState = current;
                revision.compareAndSet(0L, 1L);
            }
            return new LiveDiffEvent(
                    "snapshot",
                    revision.get(),
                    current.totalEntries(),
                    current.totalSessions(),
                    0,
                    current.latestTimestamp(),
                    List.of(),
                    List.of(),
                    diffIndexService != null && diffIndexService.isIndexing(),
                    Instant.now().toString()
            );
        }
    }

    /**
     * Checks {@link DiffIndexService} for newly indexed diffs and broadcasts a {@code diff-update}
     * event if anything changed. Package-visible for deterministic unit tests.
     */
    public LiveDiffEvent pollOnce() {
        synchronized (pollLock) {
            if (diffIndexService == null) {
                return null;
            }
            try {
                diffIndexService.loadNewFromDisk();
            } catch (Exception e) {
                log.debug("Live diff poll sync failed: {}", e.getMessage());
                return null;
            }

            SnapshotState prev = lastState;
            SnapshotState next = captureState();
            if (prev == null) {
                lastState = next;
                revision.compareAndSet(0L, 1L);
                return null;
            }

            List<String> changedSessions = diffSessions(prev.sessions(), next.sessions());
            int deltaEntries = Math.max(0, next.totalEntries() - prev.totalEntries());
            boolean changed = deltaEntries > 0
                    || next.totalEntries() != prev.totalEntries()
                    || !changedSessions.isEmpty()
                    || !Objects.equals(prev.latestTimestamp(), next.latestTimestamp());

            if (!changed) {
                return null;
            }

            lastState = next;
            long rev = revision.incrementAndGet();
            List<String> changedFiles = findRecentFiles(Math.max(1, Math.min(deltaEntries > 0 ? deltaEntries : 5, 12)));

            LiveDiffEvent event = new LiveDiffEvent(
                    "diff-update",
                    rev,
                    next.totalEntries(),
                    next.totalSessions(),
                    deltaEntries,
                    next.latestTimestamp(),
                    changedSessions,
                    changedFiles,
                    diffIndexService.isIndexing(),
                    Instant.now().toString()
            );

            broadcast("diff-update", event);
            return event;
        }
    }

    public int subscriberCount() {
        return emitters.size();
    }

    @PreDestroy
    public void shutdown() {
        ScheduledExecutorService exec = scheduler;
        if (exec != null) {
            exec.shutdownNow();
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.complete();
            } catch (Exception ignored) { }
        }
        emitters.clear();
    }

    private void ensureSchedulerStarted() {
        if (schedulerStarted.compareAndSet(false, true)) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "coding-tools-live-events");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(this::tick, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void tick() {
        if (emitters.isEmpty()) {
            return;
        }
        try {
            LiveDiffEvent update = pollOnce();
            long now = System.currentTimeMillis();
            if (update == null && now - lastHeartbeatAtMs >= HEARTBEAT_INTERVAL_MS) {
                lastHeartbeatAtMs = now;
                broadcast("heartbeat", Map.of(
                        "revision", revision.get(),
                        "timestamp", Instant.now().toString(),
                        "subscribers", emitters.size()
                ));
            }
        } catch (Exception e) {
            log.debug("Live events tick error: {}", e.getMessage());
        }
    }

    private void broadcast(String eventName, Object payload) {
        if (emitters.isEmpty()) {
            return;
        }
        lastHeartbeatAtMs = System.currentTimeMillis();
        String id = String.valueOf(revision.get());
        List<SseEmitter> dead = new ArrayList<>();
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name(eventName)
                        .id(id)
                        .data(payload, MediaType.APPLICATION_JSON));
            } catch (Exception e) {
                dead.add(emitter);
            }
        }
        if (!dead.isEmpty()) {
            emitters.removeAll(dead);
        }
    }

    private SnapshotState captureState() {
        if (diffIndexService == null) {
            return new SnapshotState(0, 0, null, Map.of());
        }
        List<Map<String, Object>> sessions = diffIndexService.listSessions();
        Map<String, SessionMarker> markers = new LinkedHashMap<>();
        int totalEntries = 0;
        String latestTs = null;
        for (Map<String, Object> s : sessions) {
            String sid = asString(s.get("sessionId"));
            int count = asInt(s.get("entryCount"));
            String lastTs = asString(s.get("lastTimestamp"));
            totalEntries += count;
            if (lastTs != null && (latestTs == null || lastTs.compareTo(latestTs) > 0)) {
                latestTs = lastTs;
            }
            if (sid != null && !sid.isBlank()) {
                markers.put(sid, new SessionMarker(count, lastTs));
            }
        }
        return new SnapshotState(totalEntries, markers.size(), latestTs, markers);
    }

    private List<String> findRecentFiles(int limit) {
        if (diffIndexService == null) {
            return List.of();
        }
        try {
            List<DiffIndexEntry> newest = diffIndexService.search(
                    null, null, null, null, null, null, null, limit, "timestamp", "desc",
                    null, null, null, null, null, null, false);
            Set<String> files = new LinkedHashSet<>();
            for (DiffIndexEntry e : newest) {
                if (e.getFilePath() != null && !e.getFilePath().isBlank()) {
                    files.add(e.getFilePath());
                }
            }
            return List.copyOf(files);
        } catch (Exception e) {
            return List.of();
        }
    }

    private static List<String> diffSessions(Map<String, SessionMarker> prev, Map<String, SessionMarker> next) {
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, SessionMarker> entry : next.entrySet()) {
            SessionMarker old = prev.get(entry.getKey());
            if (old == null || !old.equals(entry.getValue())) {
                changed.add(entry.getKey());
            }
        }
        return changed;
    }

    private static String asString(Object o) {
        return o == null ? null : o.toString();
    }

    private static int asInt(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private record SessionMarker(int entryCount, String lastTimestamp) {}

    private record SnapshotState(
            int totalEntries,
            int totalSessions,
            String latestTimestamp,
            Map<String, SessionMarker> sessions
    ) {}

    public record LiveDiffEvent(
            String type,
            long revision,
            int totalEntries,
            int totalSessions,
            int deltaEntries,
            String latestTimestamp,
            List<String> changedSessionIds,
            List<String> changedFiles,
            boolean indexing,
            String serverTime
    ) {}
}
