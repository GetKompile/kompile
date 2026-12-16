/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat.exec;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EventEmittingMetricsUsageGuardTest {

    @Test
    void zeroRemainderDoesNotPublishClobberingUsageEvent() {
        List<HeadlessRunEvent> published = new ArrayList<>();
        HeadlessAgentRunner.EventPublisher publisher = new HeadlessAgentRunner.EventPublisher(published::add);
        HeadlessAgentRunner.EventEmittingMetrics metrics =
                new HeadlessAgentRunner.EventEmittingMetrics("session-usage-guard", publisher);

        metrics.recordTokenUsage(0, 0, 0, 0);
        assertEquals(0, published.size(), "all-zero usage must not emit a usage event");

        metrics.recordTokenUsage(321, 45, 0, 0);
        metrics.recordTokenUsage(0, 0, 0, 0);

        assertEquals(1, published.size(),
                "trailing zero remainder must not emit a second usage event that overwrites real counts");
        HeadlessRunEvent event = published.get(0);
        assertEquals(HeadlessRunEvent.Type.TOKEN_USAGE, event.type());
        assertEquals("321", event.metadata().get("input_tokens"));
        assertEquals("45", event.metadata().get("output_tokens"));
    }
}
