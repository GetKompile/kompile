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

import ai.kompile.cli.common.kourier.KourierModels.ScheduleItem;
import ai.kompile.cli.common.kourier.KourierScheduleRunner;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Instant;
import java.util.Optional;

/**
 * Spring-managed wrapper around {@link KourierScheduleRunner} for local Kourier reminders and
 * recurring tasks. Coordinates via cross-process OS file locks with {@code kompile peer serve}
 * so both services can run on the same host without double-firing schedules.
 */
@Service
public class KourierScheduleDispatcher {

    private final KourierScheduleRunner runner;

    @Autowired
    public KourierScheduleDispatcher(KourierAggregationService aggregation) {
        this(aggregation, null);
    }

    public KourierScheduleDispatcher(
            KourierAggregationService aggregation,
            KourierScheduleRunner.HeadlessTurnExecutor headlessExecutor) {
        this.runner = new KourierScheduleRunner(
                aggregation.kompileHome(),
                aggregation.scheduleStore(),
                aggregation.inboxStateStore(),
                (item, ok) -> aggregation.triggerAsyncRefresh(false),
                headlessExecutor);
    }

    @PostConstruct
    void start() {
        runner.start();
    }

    @PreDestroy
    void stop() {
        runner.close();
    }

    /** Evaluates all active local Kourier schedules and fires any that are due at {@code now}. */
    public int tickDueSchedules(Instant now) {
        return runner.tickDueSchedules(now);
    }

    /** Manually triggers a local schedule right now and records its run + inbox alert. */
    public Optional<ScheduleItem> runNow(String scheduleId) throws IOException {
        return runner.runNow(scheduleId);
    }

    /** Returns {@code true} if the schedule currently has an active wake-up turn in flight. */
    public boolean isRunning(String scheduleId) {
        return runner.isRunning(scheduleId);
    }
}
