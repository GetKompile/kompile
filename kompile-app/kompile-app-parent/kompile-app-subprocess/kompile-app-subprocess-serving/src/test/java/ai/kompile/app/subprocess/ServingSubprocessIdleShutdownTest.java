package ai.kompile.app.subprocess;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServingSubprocessIdleShutdownTest {

    @Test
    void triggersShutdownOnceIdleWithNoInFlightRequests() {
        AtomicLong clockNanos = new AtomicLong(1_000_000_000L);
        AtomicInteger shutdowns = new AtomicInteger();
        try (var tracker = new ServingSubprocessMain.IdleActivityTracker(
                5_000L, clockNanos::get, shutdowns::incrementAndGet)) {
            assertFalse(tracker.checkOnce());
            clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(4_999L));
            assertFalse(tracker.checkOnce());
            assertEquals(0, shutdowns.get());

            clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(1L));
            assertTrue(tracker.checkOnce());
            assertEquals(1, shutdowns.get());

            // Subsequent checks must never fire shutdown a second time.
            clockNanos.addAndGet(TimeUnit.SECONDS.toNanos(60));
            assertFalse(tracker.checkOnce());
            assertEquals(1, shutdowns.get());
        }
    }

    @Test
    void doesNotShutDownWhileRequestIsInFlightAndResetsTimerAfterCompletion() {
        AtomicLong clockNanos = new AtomicLong(10_000_000_000L);
        AtomicInteger shutdowns = new AtomicInteger();
        try (var tracker = new ServingSubprocessMain.IdleActivityTracker(
                5_000L, clockNanos::get, shutdowns::incrementAndGet)) {
            tracker.onRequestStart();
            // Even a long prefill/decode exceeding the idle window must not trigger shutdown.
            clockNanos.addAndGet(TimeUnit.MINUTES.toNanos(30));
            assertFalse(tracker.checkOnce());
            assertEquals(0, shutdowns.get());

            tracker.onRequestEnd();
            // Timer resets at request end.
            clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(4_999L));
            assertFalse(tracker.checkOnce());
            assertEquals(0, shutdowns.get());

            clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(1L));
            assertTrue(tracker.checkOnce());
            assertEquals(1, shutdowns.get());
        }
    }

    @Test
    void backgroundSchedulerTriggersIdleShutdown() throws Exception {
        CountDownLatch shutdown = new CountDownLatch(1);
        try (var tracker = new ServingSubprocessMain.IdleActivityTracker(
                40L, shutdown::countDown)) {
            tracker.start(15L);
            assertTrue(shutdown.await(2, TimeUnit.SECONDS),
                    "expected idle monitor to invoke shutdown callback");
        }
    }

    @Test
    void configuredIdleShutdownMsDefaultsToDisabled() {
        String prior = System.getProperty(ServingSubprocessMain.IDLE_SHUTDOWN_MS_PROPERTY);
        try {
            System.clearProperty(ServingSubprocessMain.IDLE_SHUTDOWN_MS_PROPERTY);
            assertEquals(0L, ServingSubprocessMain.configuredIdleShutdownMs());

            System.setProperty(ServingSubprocessMain.IDLE_SHUTDOWN_MS_PROPERTY, "600000");
            assertEquals(600_000L, ServingSubprocessMain.configuredIdleShutdownMs());

            System.setProperty(ServingSubprocessMain.IDLE_SHUTDOWN_MS_PROPERTY, "-5");
            assertEquals(0L, ServingSubprocessMain.configuredIdleShutdownMs());

            System.setProperty(ServingSubprocessMain.IDLE_SHUTDOWN_MS_PROPERTY, "not-a-number");
            assertEquals(0L, ServingSubprocessMain.configuredIdleShutdownMs());
        } finally {
            if (prior == null) {
                System.clearProperty(ServingSubprocessMain.IDLE_SHUTDOWN_MS_PROPERTY);
            } else {
                System.setProperty(ServingSubprocessMain.IDLE_SHUTDOWN_MS_PROPERTY, prior);
            }
        }
    }

    @Test
    void preloadTrackerExposesLoadingStatusAndGuardsChatUntilComplete() throws Exception {
        try (ServingSubprocessMain.ServingComponents components =
                     ServingSubprocessMain.createServingComponents(
                             "http://127.0.0.1:19090/", "/tmp/managed-llm-cache")) {
            var tracker = new ServingSubprocessMain.PreloadTracker("qwen-local-test");
            var api = ServingSubprocessMain.servingApiWithWatchdog(components, null, tracker);

            var loadingStatus = api.status().getBody();
            assertFalse(Boolean.TRUE.equals(loadingStatus.get("loaded")));
            assertTrue(Boolean.TRUE.equals(loadingStatus.get("loading")));
            assertEquals("qwen-local-test", loadingStatus.get("loadingModelId"));
            assertEquals(ServingSubprocessMain.PreloadTracker.DEFAULT_PRELOAD_PHASE,
                    loadingStatus.get("loadingPhase"));

            var chatWhileLoading = api.chat(java.util.Map.of("maxTokens", 16)).getBody();
            assertTrue(String.valueOf(chatWhileLoading.get("finishReason")).contains("still loading"));

            tracker.markComplete();
            var settledStatus = api.status().getBody();
            assertFalse(Boolean.TRUE.equals(settledStatus.get("loading")));

            var failedTracker = new ServingSubprocessMain.PreloadTracker("broken-model");
            failedTracker.markFailed(new IllegalStateException("corrupt weights"));
            var failedApi = ServingSubprocessMain.servingApiWithWatchdog(components, null, failedTracker);
            assertEquals("corrupt weights", failedApi.status().getBody().get("preloadError"));
        }
    }
}
