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

import ai.kompile.cli.common.kourier.KourierCronSupport;
import ai.kompile.cli.common.kourier.KourierModels;
import ai.kompile.cli.common.kourier.KourierModels.*;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight background dispatcher for Kourier local reminders and recurring tasks.
 *
 * <p>Only fires schedules owned by {@code targetPeer == "local"} and stored in Kourier's own
 * store (leaving CLI-managed {@code ScheduledLoopManager} loops to their owning REPL, while
 * supporting manual Run Now on any schedule).</p>
 */
@Service
public class KourierScheduleDispatcher {

    private static final Logger log = LoggerFactory.getLogger(KourierScheduleDispatcher.class);
    private static final long TICK_INTERVAL_SECONDS = 15L;

    private final KourierAggregationService aggregation;
    private ScheduledExecutorService executor;

    @Autowired
    public KourierScheduleDispatcher(KourierAggregationService aggregation) {
        this.aggregation = aggregation;
    }

    @PostConstruct
    void start() {
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "kourier-schedule-dispatcher");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::safeTick, 10L, TICK_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private void safeTick() {
        try {
            tickDueSchedules(Instant.now());
        } catch (Exception e) {
            log.debug("Kourier schedule tick failed: {}", e.getMessage());
        }
    }

    /** Evaluates all active local Kourier schedules and fires any that are due at {@code now}. */
    public int tickDueSchedules(Instant now) {
        int fired = 0;
        List<ScheduleItem> items = aggregation.scheduleStore().listAll();
        for (ScheduleItem item : items) {
            if (item.status() != ScheduleStatus.ACTIVE) continue;
            if (!KourierModels.LOCAL_PEER.equalsIgnoreCase(item.targetPeer())) continue;
            if (!"kourier".equals(item.sourceStore())) continue;

            if (isDue(item, now)) {
                try {
                    executeItem(item, now);
                    fired++;
                } catch (Exception e) {
                    log.warn("Failed firing Kourier schedule '{}': {}", item.id(), e.getMessage());
                }
            }
        }
        return fired;
    }

    /** Manually triggers a schedule right now and records its run + inbox alert. */
    public Optional<ScheduleItem> runNow(String scheduleId) throws IOException {
        Optional<ScheduleItem> found = aggregation.scheduleStore().findById(scheduleId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        return executeItem(found.get(), Instant.now());
    }

    private boolean isDue(ScheduleItem item, Instant now) {
        if (item.scheduleType() == ScheduleType.ONCE) {
            Instant due = KourierCronSupport.parseInstantOrNull(item.dueAt());
            return due != null && item.fireCount() == 0 && !due.isAfter(now);
        }
        Instant next = KourierCronSupport.parseInstantOrNull(item.nextFireAt());
        if (next != null && !next.isAfter(now)) {
            return true;
        }
        Instant anchor = KourierCronSupport.parseInstantOrNull(item.lastFiredAt());
        if (anchor == null) anchor = KourierCronSupport.parseInstantOrNull(item.createdAt());
        if (anchor == null) return false;
        Optional<Instant> computed = KourierCronSupport.nextFireAfter(item, anchor);
        return computed.isPresent() && !computed.get().isAfter(now);
    }

    private Optional<ScheduleItem> executeItem(ScheduleItem item, Instant now) throws IOException {
        String summary;
        String error = null;
        boolean ok = true;
        String resultingSessionId = item.targetSessionId();

        if (item.actionMode() == ScheduleActionMode.RUN_PROMPT
                && item.prompt() != null && !item.prompt().isBlank()
                && item.targetSessionId() != null && !item.targetSessionId().isBlank()) {
            Map<String, Object> delivery = aggregation.replyInbox(
                    KourierModels.LOCAL_PEER, item.targetSessionId(), null, null, item.prompt());
            if (Boolean.TRUE.equals(delivery.get("ok"))) {
                summary = "Delivered prompt to live session " + item.targetSessionId();
            } else {
                summary = "Prompt queued as inbox reminder (session not currently listening): " + item.prompt();
            }
        } else {
            summary = item.prompt() != null && !item.prompt().isBlank()
                    ? item.prompt()
                    : "Reminder triggered: " + item.title();
        }

        InboxItemKind alertKind = item.kind() == ScheduleKind.REMINDER
                ? InboxItemKind.REMINDER_FIRED
                : InboxItemKind.SCHEDULE_RUN;
        aggregation.inboxStateStore().appendAlert(new KourierAlert(
                "alert-" + UUID.randomUUID().toString().substring(0, 8),
                alertKind,
                item.kind() == ScheduleKind.REMINDER ? Priority.HIGH : Priority.NORMAL,
                KourierModels.LOCAL_PEER,
                item.title(),
                summary,
                now.toEpochMilli(),
                item.id(),
                resultingSessionId,
                "kompile",
                item.workingDirectory()
        ));

        return aggregation.scheduleStore().recordFireOutcome(
                item.id(), now, ok, resultingSessionId, summary, error);
    }
}
