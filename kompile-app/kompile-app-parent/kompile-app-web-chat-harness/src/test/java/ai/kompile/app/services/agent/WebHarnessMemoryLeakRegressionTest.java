/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class WebHarnessMemoryLeakRegressionTest {

    @Test
    void workflowJobStreamStopsCleanlyWhenMaxDurationElapses() throws Exception {
        AtomicInteger polls = new AtomicInteger();
        HarnessModelWorkflowsWebService service = new HarnessModelWorkflowsWebService((args, timeout) -> {
            polls.incrementAndGet();
            return new HarnessModelWorkflowsWebService.CommandOutcome(
                    0, "{\"ok\":true,\"jobId\":\"wf-stuck-1\",\"status\":\"RUNNING\"}", "");
        });

        SseEmitter emitter = service.streamJob("wf-stuck-1", 15L, 30L, 120L);
        assertNotNull(emitter);

        long deadline = System.currentTimeMillis() + 3_000L;
        boolean alive;
        do {
            alive = Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(t -> t.isAlive() && "kompile-web-model-wf-sse-wf-stuck-1".equals(t.getName()));
            if (!alive) break;
            Thread.sleep(20L);
        } while (System.currentTimeMillis() < deadline);

        assertFalse(alive, "Workflow SSE poller thread must terminate once maxDurationMs elapses");
        assertTrue(polls.get() >= 1, "Poller should have fetched at least one snapshot before terminating");
    }

    @Test
    @SuppressWarnings("unchecked")
    void overflowEvictedReplayBuffersCancelScheduledExpirationTasks() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ThreadPoolExecutor runExecutor = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(4));
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        scheduler.setRemoveOnCancelPolicy(true);

        KompileCliHarnessClient client = new KompileCliHarnessClient(
                mapper,
                () -> List.of("true"),
                (cmd, cwd) -> { throw new UnsupportedOperationException("not used"); },
                runExecutor,
                scheduler);
        try {
            Field replaysField = KompileCliHarnessClient.class.getDeclaredField("replays");
            replaysField.setAccessible(true);
            Map<String, HarnessReplayBuffer> replays = (Map<String, HarnessReplayBuffer>) replaysField.get(client);

            Method expireReplay = KompileCliHarnessClient.class.getDeclaredMethod("expireReplay",
                    Class.forName("ai.kompile.app.services.agent.KompileCliHarnessClient$ActiveRun"));
            expireReplay.setAccessible(true);

            Class<?> activeRunClass = Class.forName("ai.kompile.app.services.agent.KompileCliHarnessClient$ActiveRun");
            Class<?> sinkClass = Class.forName("ai.kompile.app.services.agent.KompileCliHarnessClient$HarnessEventSink");
            var ctor = activeRunClass.getDeclaredConstructor(String.class, String.class, Process.class, sinkClass);
            ctor.setAccessible(true);

            HarnessReplayBuffer firstBuffer = null;
            int total = KompileCliHarnessClient.MAX_FINISHED_REPLAYS + 5;
            for (int i = 0; i < total; i++) {
                String runId = "harness-evict-" + i;
                HarnessReplayBuffer buf = new HarnessReplayBuffer(mapper);
                buf.complete();
                if (i == 0) firstBuffer = buf;
                replays.put(runId, buf);
                Object activeRun = ctor.newInstance(runId, "sess-" + i, null, buf);
                expireReplay.invoke(client, activeRun);
            }

            assertNotNull(firstBuffer);
            assertEquals(KompileCliHarnessClient.MAX_FINISHED_REPLAYS, replays.size());
            assertFalse(replays.containsKey("harness-evict-0"), "Oldest finished replay must be evicted");
            assertNull(firstBuffer.expirationTask, "Evicted replay buffer should clear its expirationTask reference");
            assertEquals(KompileCliHarnessClient.MAX_FINISHED_REPLAYS, scheduler.getQueue().size(),
                    "Cancelled expiration tasks for evicted buffers must be purged from the scheduler queue");
            for (HarnessReplayBuffer retained : replays.values()) {
                ScheduledFuture<?> task = retained.expirationTask;
                assertNotNull(task);
                assertFalse(task.isCancelled());
            }
        } finally {
            client.close();
        }
    }
}
