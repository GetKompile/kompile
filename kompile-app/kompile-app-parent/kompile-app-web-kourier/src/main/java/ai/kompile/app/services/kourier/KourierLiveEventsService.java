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

import ai.kompile.cli.common.kourier.KourierModels.OverviewSnapshot;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Real-time SSE change broadcaster for Kourier (:8085), mirroring {@code CodingToolsLiveEventsService}.
 */
@Service
public class KourierLiveEventsService {

    private static final Logger log = LoggerFactory.getLogger(KourierLiveEventsService.class);
    private static final long POLL_INTERVAL_MS = 3_000L;
    private static final long HEARTBEAT_INTERVAL_MS = 25_000L;

    private final KourierAggregationService aggregation;
    private final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final AtomicLong revision = new AtomicLong(0L);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final Object pollLock = new Object();

    private ScheduledExecutorService scheduler;
    private volatile String lastSignature = "";
    private volatile long lastHeartbeatAtMs = System.currentTimeMillis();

    public record LiveKourierEvent(
            String type,
            long revision,
            int blockedCount,
            int concludedCount,
            int activeCount,
            int unreadInboxCount,
            int activeScheduleCount,
            int peerCount,
            String timestamp
    ) { }

    @Autowired
    public KourierLiveEventsService(KourierAggregationService aggregation) {
        this.aggregation = aggregation;
    }

    public SseEmitter subscribe() {
        ensureStarted();
        SseEmitter emitter = new SseEmitter(0L);
        emitters.add(emitter);
        Runnable cleanup = () -> emitters.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        LiveKourierEvent snap = buildEvent("snapshot", false);
        try {
            emitter.send(SseEmitter.event()
                    .name("snapshot")
                    .id(String.valueOf(snap.revision()))
                    .data(snap, MediaType.APPLICATION_JSON));
        } catch (Exception e) {
            emitters.remove(emitter);
        }
        return emitter;
    }

    public void notifyChanged() {
        if (emitters.isEmpty()) return;
        LiveKourierEvent event = buildEvent("kourier-update", true);
        broadcast("kourier-update", event);
    }

    private void ensureStarted() {
        if (started.compareAndSet(false, true)) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "kourier-live-events");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(this::tick, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void tick() {
        if (emitters.isEmpty()) return;
        try {
            synchronized (pollLock) {
                OverviewSnapshot snap = aggregation.overview(Set.of(), false);
                String sig = signatureOf(snap);
                if (!Objects.equals(sig, lastSignature)) {
                    lastSignature = sig;
                    long rev = revision.incrementAndGet();
                    LiveKourierEvent ev = toEvent("kourier-update", rev, snap);
                    broadcast("kourier-update", ev);
                    lastHeartbeatAtMs = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - lastHeartbeatAtMs >= HEARTBEAT_INTERVAL_MS) {
                    lastHeartbeatAtMs = System.currentTimeMillis();
                    broadcast("heartbeat", toEvent("heartbeat", revision.get(), snap));
                }
            }
        } catch (Exception e) {
            log.debug("Kourier live poll failed: {}", e.getMessage());
        }
    }

    private LiveKourierEvent buildEvent(String type, boolean bumpRev) {
        synchronized (pollLock) {
            OverviewSnapshot snap = aggregation.overview(Set.of(), false);
            lastSignature = signatureOf(snap);
            long rev = bumpRev ? revision.incrementAndGet() : revision.updateAndGet(v -> v == 0L ? 1L : v);
            return toEvent(type, rev, snap);
        }
    }

    private static LiveKourierEvent toEvent(String type, long rev, OverviewSnapshot snap) {
        return new LiveKourierEvent(
                type,
                rev,
                snap.blockedAgents().size(),
                snap.concludedAgents().size(),
                snap.activeAgents().size(),
                snap.unreadInboxCount(),
                snap.activeScheduleCount(),
                snap.peers().size(),
                Instant.now().toString()
        );
    }

    private static String signatureOf(OverviewSnapshot snap) {
        String firstBlocked = snap.blockedAgents().isEmpty() ? "" : snap.blockedAgents().get(0).eventId() + "@" + snap.blockedAgents().get(0).timestampMs();
        String firstConcluded = snap.concludedAgents().isEmpty() ? "" : snap.concludedAgents().get(0).eventId() + "@" + snap.concludedAgents().get(0).timestampMs();
        return snap.blockedAgents().size() + ":" + snap.concludedAgents().size() + ":"
                + snap.activeAgents().size() + ":" + snap.unreadInboxCount() + ":"
                + snap.activeScheduleCount() + ":" + firstBlocked + ":" + firstConcluded;
    }

    private void broadcast(String eventName, LiveKourierEvent payload) {
        List<SseEmitter> dead = new ArrayList<>();
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name(eventName)
                        .id(String.valueOf(payload.revision()))
                        .data(payload, MediaType.APPLICATION_JSON));
            } catch (Exception e) {
                dead.add(emitter);
            }
        }
        if (!dead.isEmpty()) {
            emitters.removeAll(dead);
        }
    }

    @PreDestroy
    void shutdown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        for (SseEmitter e : emitters) {
            try {
                e.complete();
            } catch (Exception ignored) {
            }
        }
        emitters.clear();
    }
}
