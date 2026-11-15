/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.coordination;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SystemActivityCoordinatorTest {

    @TempDir
    Path tempDir;

    @Test
    void oneUserWideLaneExcludesOtherProjectsUntilRelease() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator first = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator second = coordinator(state, "project-b", "session-b");
        try {
            SystemActivityCoordinator.ReservationResult admitted = first.reserve(
                    "codex-a", "BUILD", "bash", "build project A");
            SystemActivityCoordinator.ReservationResult blocked = second.reserve(
                    "codex-b", "CRAWL", "crawl_documents", "crawl project B");

            assertTrue(admitted.admitted());
            assertNotNull(admitted.activity());
            assertFalse(blocked.admitted());
            assertEquals(1, blocked.blockers().size());
            assertEquals("session-a", blocked.blockers().get(0).getSessionId());

            assertTrue(first.release(admitted.activity().getActivityId()));
            assertTrue(second.reserve("codex-b", "CRAWL", "crawl_documents",
                    "crawl project B").admitted());
        } finally {
            first.close();
            second.close();
        }
    }

    @Test
    void replacementSessionCanReleaseTerminalAsyncJobInSameProject() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator starter = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator replacement = coordinator(state, "project-a", "session-b");
        try {
            CoordinationActivity activity = starter.reserve(
                    "codex", "CRAWL", "crawl_documents", "async crawl").activity();
            assertTrue(starter.attach(activity.getActivityId(), null, 0L, "crawl-job-42"));

            assertEquals(1, replacement.releaseByExternalId("crawl-job-42"));
            assertTrue(starter.queryActive().isEmpty());
        } finally {
            starter.close();
            replacement.close();
        }
    }

    @Test
    void exitedAttachedProcessIsEvictedWithoutWaitingForTtl() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator coordinator = coordinator(state, "project-a", "session-a");
        try {
            CoordinationActivity activity = coordinator.reserve(
                    "codex", "TEST", "process", "background tests").activity();
            assertTrue(coordinator.attach(
                    activity.getActivityId(), "proc-1", Long.MAX_VALUE, null));

            assertTrue(coordinator.queryActive().isEmpty());
        } finally {
            coordinator.close();
        }
    }

    @Test
    void concurrentReservationsProduceExactlyOneWinner() throws Exception {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator first = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator second = coordinator(state, "project-b", "session-b");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<SystemActivityCoordinator.ReservationResult> one = executor.submit(() -> {
                ready.countDown();
                start.await();
                return first.reserve("one", "BUILD", "bash", "first");
            });
            Future<SystemActivityCoordinator.ReservationResult> two = executor.submit(() -> {
                ready.countDown();
                start.await();
                return second.reserve("two", "TEST", "bash", "second");
            });
            ready.await();
            start.countDown();

            List<SystemActivityCoordinator.ReservationResult> results = List.of(one.get(), two.get());
            assertEquals(1, results.stream().filter(
                    SystemActivityCoordinator.ReservationResult::admitted).count());
            assertEquals(1, first.queryActive().size());
        } finally {
            executor.shutdownNow();
            first.close();
            second.close();
        }
    }

    @Test
    void malformedActivityStateFailsReservationClosed() throws Exception {
        Path state = tempDir.resolve("system-state");
        Path activities = Files.createDirectories(state.resolve("activities"));
        Files.writeString(activities.resolve("broken.activity.json"), "{not-json");
        SystemActivityCoordinator coordinator = coordinator(state, "project-a", "session-a");
        try {
            SystemActivityCoordinator.ReservationResult result = coordinator.reserve(
                    "codex", "BUILD", "bash", "must not bypass malformed state");

            assertFalse(result.admitted());
            assertTrue(result.reason().contains("coordination unavailable"), result.reason());
        } finally {
            coordinator.close();
        }
    }

    @Test
    void aFreedLaneGoesToTheSessionThatWaitedFirst() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator holder = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator first = coordinator(state, "project-b", "session-b");
        SystemActivityCoordinator second = coordinator(state, "project-c", "session-c");
        try {
            CoordinationActivity running = holder.reserve("a", "BUILD", "bash", "long build").activity();
            assertFalse(first.awaitTurn("BUILD", "first waiter"));
            assertFalse(second.awaitTurn("TEST", "second waiter"));
            assertEquals(List.of("session-b", "session-c"), waiting(holder));

            assertTrue(holder.release(running.getActivityId()));
            assertFalse(second.awaitTurn("TEST", "second waiter"),
                    "a free lane is offered to the first waiter only");
            assertTrue(first.awaitTurn("BUILD", "first waiter"));
            assertEquals(List.of("session-b", "session-c"), waiting(holder),
                    "checking again keeps a place, it does not move it");

            SystemActivityCoordinator.ReservationResult barged =
                    holder.reserve("a", "BUILD", "bash", "another build");
            assertFalse(barged.admitted(), "a session that never waited cannot take the lane from the line");
            assertTrue(barged.reason().contains("session-b"), barged.reason());
            assertFalse(second.reserve("c", "TEST", "bash", "second waiter").admitted());

            assertTrue(first.reserve("b", "BUILD", "bash", "first waiter").admitted());
            first.leaveQueue();
            assertEquals(List.of("session-c"), waiting(holder));
        } finally {
            holder.close();
            first.close();
            second.close();
        }
    }

    @Test
    void aPlaceNobodyClaimsLapsesAndTheNextWaiterIsServed() throws Exception {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator absent = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator next = coordinator(state, "project-b", "session-b");
        try {
            assertTrue(absent.awaitTurn("BUILD", "told the lane is free, never retried"));
            assertFalse(next.awaitTurn("TEST", "behind it"));

            // The first waiter stops checking: age its place past the window it had to retry in.
            Path place = state.resolve("waiters").resolve("session-a.waiter.json");
            ObjectNode aged = (ObjectNode) JsonUtils.standardMapper().readTree(place.toFile());
            aged.put("lastSeen", Instant.now().minusSeconds(600).toString());
            Files.writeString(place, aged.toString());

            assertTrue(next.awaitTurn("TEST", "behind it"));
            assertTrue(next.reserve("b", "TEST", "bash", "tests").admitted());
            assertFalse(Files.exists(place));
        } finally {
            absent.close();
            next.close();
        }
    }

    @Test
    void unreadableAndOrphanedPlacesNeverHoldAFreeLaneShut() throws Exception {
        Path state = tempDir.resolve("system-state");
        Path waiters = Files.createDirectories(state.resolve("waiters"));
        Path broken = waiters.resolve("broken.waiter.json");
        Path orphan = waiters.resolve("orphan.waiter.json");
        Files.writeString(broken, "{not-json");
        Files.writeString(orphan, JsonUtils.standardMapper().createObjectNode()
                .put("sessionId", "orphan").put("ownerPid", Long.MAX_VALUE)
                .put("queuedAt", Instant.now().minusSeconds(5).toString())
                .put("lastSeen", Instant.now().toString()).toString());
        SystemActivityCoordinator coordinator = coordinator(state, "project-a", "session-a");
        try {
            assertTrue(coordinator.reserve("codex", "BUILD", "bash", "build").admitted());
            assertFalse(Files.exists(broken));
            assertFalse(Files.exists(orphan));
        } finally {
            coordinator.close();
        }
    }

    @Test
    void closingASessionGivesUpItsPlaceInLine() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator leaving = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator staying = coordinator(state, "project-b", "session-b");
        try {
            leaving.awaitTurn("BUILD", "abandoned");
            staying.awaitTurn("TEST", "still wanted");
            leaving.close();
            assertEquals(List.of("session-b"), waiting(staying));
            assertTrue(staying.awaitTurn("TEST", "still wanted"));
        } finally {
            leaving.close();
            staying.close();
        }
    }

    @Test
    void aClosedSessionCannotRejoinTheLine() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator coordinator = coordinator(state, "project-a", "session-a");
        coordinator.close();

        assertFalse(coordinator.awaitTurn("BUILD", "readiness check that outlived its session"));
        assertFalse(Files.exists(state.resolve("waiters")),
                "a check after close() must not create a place in line");
        assertFalse(Files.exists(state.resolve(".activities.lock")));
    }

    private static List<String> waiting(SystemActivityCoordinator coordinator) {
        return coordinator.queryWaiters().stream().map(SystemActivityCoordinator.Waiter::sessionId).toList();
    }

    @Test
    void releaseByProcessIsANoOpAfterClose() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator coordinator = coordinator(state, "project-a", "session-a");

        // No reserve()/attach(): ownedActivityIds stays empty, so close() takes its early-return
        // branch and never calls withLock()/ensureStateDirectories() at all. That isolates the
        // "closed" guard in releaseByProcess from close()'s own non-empty-ownership cleanup,
        // which would otherwise have already deleted the activity file on its own and made the
        // guard's removal unobservable here.
        coordinator.close();

        assertEquals(0, coordinator.releaseByProcess("proc-1"),
                "a release that arrives after close() must be a quiet no-op");
        assertFalse(Files.exists(state.resolve("activities")),
                "a post-close release must not recreate the activities directory");
        assertFalse(Files.exists(state.resolve(".activities.lock")),
                "a post-close release must not recreate the lock file");
    }

    private SystemActivityCoordinator coordinator(Path state, String project, String session) {
        return new SystemActivityCoordinator(state, tempDir.resolve(project), session,
                JsonUtils.standardMapper(), ignored -> { });
    }
}
