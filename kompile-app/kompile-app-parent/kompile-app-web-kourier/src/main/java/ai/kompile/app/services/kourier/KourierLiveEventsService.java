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

import ai.kompile.cli.common.kourier.KourierModels;
import ai.kompile.cli.common.kourier.KourierModels.AgentEvent;
import ai.kompile.cli.common.kourier.KourierModels.OverviewSnapshot;
import ai.kompile.cli.common.kourier.KourierModels.PeerHealthSummary;
import ai.kompile.cli.common.kourier.KourierModels.SessionTailSnapshot;
import jakarta.annotation.PostConstruct;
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
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Real-time SSE change broadcaster and live-tail session streamer for Kourier (:8085),
 * mirroring the Web Harness's live-tail architecture across local and paired remote peers.
 */
@Service
public class KourierLiveEventsService {

    private static final Logger log = LoggerFactory.getLogger(KourierLiveEventsService.class);
    private static final long POLL_INTERVAL_MS = 2_000L;
    private static final long HEARTBEAT_INTERVAL_MS = 25_000L;
    private static final long LOCAL_TAIL_POLL_MS = 1_200L;
    private static final long REMOTE_TAIL_POLL_MS = 3_500L;
    private static final long TAIL_MAX_DURATION_MS = 10L * 60_000L;

    private final KourierAggregationService aggregation;
    private final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final AtomicLong revision = new AtomicLong(0L);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final Object pollLock = new Object();
    private final ExecutorService tailExecutor = new ThreadPoolExecutor(
            0, 8, 60L, TimeUnit.SECONDS,
            new java.util.concurrent.SynchronousQueue<>(),
            r -> {
                Thread t = new Thread(r, "kourier-session-tail");
                t.setDaemon(true);
                return t;
            });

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

    @PostConstruct
    void init() {
        aggregation.addChangeListener(this::tick);
        ensureStarted();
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

    /**
     * Real-time SSE live tail for a single local or remote peer session (mirroring
     * {@code ChatWorkspaceController.liveTranscript}).
     */
    public SseEmitter subscribeSessionTail(String peer, String source, String sessionId, int limit) {
        SseEmitter emitter = new SseEmitter(0L);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(() -> closed.set(true));
        emitter.onError(ex -> closed.set(true));

        String effectivePeer = (peer == null || peer.isBlank()) ? KourierModels.LOCAL_PEER : peer.trim();
        long pollMs = KourierModels.LOCAL_PEER.equalsIgnoreCase(effectivePeer) ? LOCAL_TAIL_POLL_MS : REMOTE_TAIL_POLL_MS;

        try {
            tailExecutor.execute(() -> streamSessionTail(emitter, closed, effectivePeer, source, sessionId, limit, pollMs));
        } catch (Exception saturated) {
            try {
                SessionTailSnapshot initial = aggregation.tailSession(effectivePeer, source, sessionId, limit);
                emitter.send(SseEmitter.event().name("tail-snapshot").data(initial, MediaType.APPLICATION_JSON));
                emitter.complete();
            } catch (Exception ignored) {
            }
        }
        return emitter;
    }

    private void streamSessionTail(
            SseEmitter emitter,
            AtomicBoolean closed,
            String peer,
            String source,
            String sessionId,
            int limit,
            long pollMs) {
        try {
            SessionTailSnapshot initial = aggregation.tailSession(peer, source, sessionId, limit);
            emitter.send(SseEmitter.event().name("tail-snapshot").data(initial, MediaType.APPLICATION_JSON));
            String lastFp = initial.fingerprint();
            boolean lastActive = initial.active();
            long startedAt = System.currentTimeMillis();
            long lastHeartbeat = startedAt;

            while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                Thread.sleep(pollMs);
                if (closed.get()) break;
                long now = System.currentTimeMillis();
                if (now - startedAt >= TAIL_MAX_DURATION_MS) {
                    emitter.send(SseEmitter.event().name("tail-reconnect")
                            .data(Map.of("active", lastActive), MediaType.APPLICATION_JSON));
                    break;
                }
                SessionTailSnapshot next = aggregation.tailSession(peer, source, sessionId, limit);
                if (!Objects.equals(next.fingerprint(), lastFp) || next.active() != lastActive) {
                    lastFp = next.fingerprint();
                    lastActive = next.active();
                    lastHeartbeat = now;
                    emitter.send(SseEmitter.event().name("tail-snapshot").data(next, MediaType.APPLICATION_JSON));
                } else if (now - lastHeartbeat >= HEARTBEAT_INTERVAL_MS) {
                    lastHeartbeat = now;
                    emitter.send(SseEmitter.event().name("heartbeat")
                            .data(Map.of("active", lastActive, "timestamp", Instant.now().toString()),
                                    MediaType.APPLICATION_JSON));
                }
            }
            if (!closed.get()) {
                emitter.complete();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // Client disconnected or stream closed; avoid noisy async error logging.
        } finally {
            closed.set(true);
        }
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
        StringBuilder sb = new StringBuilder(256);
        sb.append(snap.blockedAgents().size()).append(':')
                .append(snap.concludedAgents().size()).append(':')
                .append(snap.activeAgents().size()).append(':')
                .append(snap.unreadInboxCount()).append(':')
                .append(snap.activeScheduleCount()).append('|');
        for (PeerHealthSummary p : snap.peers()) {
            sb.append(p.peer()).append('=')
                    .append(p.reachable()).append(':')
                    .append(p.activeCount()).append(':')
                    .append(p.blockedCount()).append(':')
                    .append(p.concludedCount()).append(':')
                    .append(p.error() != null ? p.error().hashCode() : 0).append(',');
        }
        sb.append("|A:");
        for (int i = 0; i < Math.min(snap.activeAgents().size(), 25); i++) {
            AgentEvent e = snap.activeAgents().get(i);
            sb.append(e.eventId()).append('@').append(e.timestampMs())
                    .append('#').append(e.lastTurnIndex())
                    .append(':').append(e.summary() != null ? e.summary().hashCode() : 0)
                    .append(':').append(e.activeTool() != null ? e.activeTool() : "")
                    .append(',');
        }
        sb.append("|B:");
        for (int i = 0; i < Math.min(snap.blockedAgents().size(), 5); i++) {
            AgentEvent e = snap.blockedAgents().get(i);
            sb.append(e.eventId()).append('@').append(e.timestampMs()).append(',');
        }
        sb.append("|C:");
        for (int i = 0; i < Math.min(snap.concludedAgents().size(), 5); i++) {
            AgentEvent e = snap.concludedAgents().get(i);
            sb.append(e.eventId()).append('@').append(e.timestampMs()).append(',');
        }
        return sb.toString();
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
        tailExecutor.shutdownNow();
        for (SseEmitter e : emitters) {
            try {
                e.complete();
            } catch (Exception ignored) {
            }
        }
        emitters.clear();
    }
}
