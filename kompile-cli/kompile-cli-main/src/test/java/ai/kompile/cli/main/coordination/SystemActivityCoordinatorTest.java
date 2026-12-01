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
import java.util.stream.Stream;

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

    @Test
    void differentLanesAreAdmittedTogether() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator first = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator second = coordinator(state, "project-b", "session-b");
        try {
            assertTrue(first.reserve("codex-a", "BUILD", "bash", "cpu build",
                    List.of("build:cpu")).admitted());
            assertTrue(second.reserve("codex-b", "BUILD", "bash", "cuda build",
                    List.of("build:cuda")).admitted());
            assertEquals(2, first.queryActive().size());
        } finally {
            first.close();
            second.close();
        }
    }

    @Test
    void sameLaneIsRefusedWithBlocker() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator first = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator second = coordinator(state, "project-b", "session-b");
        try {
            SystemActivityCoordinator.ReservationResult admitted = first.reserve(
                    "codex-a", "BUILD", "bash", "cuda build A", List.of("build:cuda"));
            SystemActivityCoordinator.ReservationResult blocked = second.reserve(
                    "codex-b", "BUILD", "bash", "cuda build B", List.of("build:cuda"));

            assertTrue(admitted.admitted());
            assertFalse(blocked.admitted());
            assertEquals(1, blocked.blockers().size());
            assertEquals("session-a", blocked.blockers().get(0).getSessionId());
            assertTrue(blocked.reason().contains("build:cuda"), blocked.reason());
        } finally {
            first.close();
            second.close();
        }
    }

    @Test
    void exclusiveLaneConflictsWithEverything() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator first = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator second = coordinator(state, "project-b", "session-b");
        try {
            // Exclusive first, then a named lane: refused.
            CoordinationActivity exclusive = first.reserve("a", "BUILD", "bash", "exclusive",
                    List.of("*")).activity();
            assertFalse(second.reserve("b", "BUILD", "bash", "cpu build",
                    List.of("build:cpu")).admitted());
            assertTrue(first.release(exclusive.getActivityId()));

            // Named lane first, then an exclusive reservation: refused.
            SystemActivityCoordinator.ReservationResult cpu = second.reserve("b", "BUILD", "bash",
                    "cpu build", List.of("build:cpu"));
            assertTrue(cpu.admitted());
            assertFalse(first.reserve("a", "BUILD", "bash", "exclusive again",
                    List.of("*")).admitted());
        } finally {
            first.close();
            second.close();
        }
    }

    @Test
    void waiterOnlyBlocksConflictingLanes() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator holder = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator waiter = coordinator(state, "project-c", "session-c");
        SystemActivityCoordinator cpu = coordinator(state, "project-b", "session-b");
        SystemActivityCoordinator late = coordinator(state, "project-d", "session-d");
        try {
            CoordinationActivity running = holder.reserve("a", "BUILD", "bash", "cuda build",
                    List.of("build:cuda")).activity();
            assertFalse(waiter.awaitTurn("BUILD", "cuda waiter", List.of("build:cuda")));
            assertEquals(List.of("session-c"), waiting(holder));

            assertTrue(cpu.reserve("b", "BUILD", "bash", "cpu build",
                    List.of("build:cpu")).admitted(), "a waiter for build:cuda must not block build:cpu");

            assertTrue(holder.release(running.getActivityId()));
            SystemActivityCoordinator.ReservationResult jumped = late.reserve("d", "BUILD", "bash",
                    "cuda build", List.of("build:cuda"));
            assertFalse(jumped.admitted());
            assertTrue(jumped.reason().contains("queued ahead"), jumped.reason());
            assertTrue(waiter.awaitTurn("BUILD", "cuda waiter", List.of("build:cuda")));
        } finally {
            holder.close();
            waiter.close();
            cpu.close();
            late.close();
        }
    }

    @Test
    void legacyActivityWithoutLanesIsExclusive() throws Exception {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator legacy = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator other = coordinator(state, "project-b", "session-b");
        try {
            assertTrue(legacy.reserve("a", "BUILD", "bash", "legacy build",
                    List.of("build:cpu")).admitted());
            // Rewrite the record the way a pre-lanes build wrote it: no "lanes" field.
            Path record;
            try (Stream<Path> files = Files.list(state.resolve("activities"))) {
                record = files.findFirst().orElseThrow();
            }
            ObjectNode node = (ObjectNode) JsonUtils.standardMapper().readTree(record.toFile());
            node.remove("lanes");
            Files.writeString(record, node.toString());

            assertEquals(List.of("*"), other.queryActive().get(0).getLanes());
            assertFalse(other.reserve("b", "BUILD", "bash", "cpu build",
                    List.of("build:cpu")).admitted());
        } finally {
            legacy.close();
            other.close();
        }
    }

    private static final ResourceBudget BUDGET = new ResourceBudget(8, 16, List.of(
            new ResourceBudget.Gpu("0", 22), new ResourceBudget.Gpu("1", 7)));

    private static ResourceWeights weights(double cores, double ramGb) {
        return new ResourceWeights(cores, ramGb, null, 0, false);
    }

    private static ResourceWeights gpu(double memGb) {
        return new ResourceWeights(0, 0, ResourceWeights.ANY_DEVICE, memGb, false);
    }

    @Test
    void weightedJobsShareTheBudgetPerDimension() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator a = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator b = coordinator(state, "project-b", "session-b");
        SystemActivityCoordinator c = coordinator(state, "project-c", "session-c");
        try {
            assertTrue(a.reserve("a", "TEST", "bash", "cpu batch", List.of(), weights(4, 8), BUDGET).admitted());
            assertTrue(b.reserve("b", "TEST", "bash", "cpu batch", List.of(), weights(4, 8), BUDGET).admitted());
            SystemActivityCoordinator.ReservationResult refused =
                    c.reserve("c", "TEST", "bash", "cpu batch", List.of(), weights(1, 1), BUDGET);
            assertFalse(refused.admitted());
            assertTrue(refused.reason().startsWith("cores:"), refused.reason());
            assertEquals(2, refused.blockers().size());
        } finally {
            a.close();
            b.close();
            c.close();
        }
    }

    @Test
    void jobLargerThanTheBudgetRunsAlone() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator a = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator b = coordinator(state, "project-b", "session-b");
        try {
            assertTrue(a.reserve("a", "BUILD", "bash", "huge", List.of(), weights(64, 400), BUDGET).admitted(),
                    "an over-declared job is serialized, not refused forever");
            assertFalse(b.reserve("b", "TEST", "bash", "small", List.of(), weights(1, 1), BUDGET).admitted());
        } finally {
            a.close();
            b.close();
        }
    }

    @Test
    void weightsOnlyJobHoldsNoLaneButYieldsToExclusive() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator a = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator b = coordinator(state, "project-b", "session-b");
        try {
            CoordinationActivity batch = a.reserve("a", "TEST", "bash", "batch", List.of(), weights(2, 2), BUDGET)
                    .activity();
            assertEquals(List.of(), batch.getLanes());
            assertTrue(b.reserve("b", "BUILD", "bash", "cuda build", List.of("build:cuda")).admitted(),
                    "a weights-only job does not hold a named lane");
            assertFalse(b.reserve("b", "BUILD", "bash", "release", List.of("*")).admitted(),
                    "the exclusive lane still excludes a weights-only job");
        } finally {
            a.close();
            b.close();
        }
    }

    @Test
    void gpuAnyIsPlacedOnADeviceThatFits() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator a = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator b = coordinator(state, "project-b", "session-b");
        SystemActivityCoordinator c = coordinator(state, "project-c", "session-c");
        SystemActivityCoordinator d = coordinator(state, "project-d", "session-d");
        try {
            assertEquals("0", a.reserve("a", "TEST", "bash", "gpu", List.of(), gpu(12), BUDGET)
                    .activity().getWeights().gpuDevice());
            assertEquals("0", b.reserve("b", "TEST", "bash", "gpu", List.of(), gpu(6), BUDGET)
                    .activity().getWeights().gpuDevice());
            assertEquals("1", c.reserve("c", "TEST", "bash", "gpu", List.of(), gpu(5), BUDGET)
                    .activity().getWeights().gpuDevice());
            SystemActivityCoordinator.ReservationResult refused =
                    d.reserve("d", "TEST", "bash", "gpu", List.of(), gpu(5), BUDGET);
            assertFalse(refused.admitted());
            assertTrue(refused.reason().startsWith("gpu 1:"), refused.reason());
        } finally {
            a.close();
            b.close();
            c.close();
            d.close();
        }
    }

    @Test
    void measuredRuleCountsDeclarationsNotYetMaterialized() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator a = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator b = coordinator(state, "project-b", "session-b");
        ResourceBudget roomy = new ResourceBudget(64, 100, List.of());
        try {
            // 10 GB available; the admitted job declared 8 GB but has only reached 1 GB.
            a.setMeasuredProbe(() -> 10 * 1024L, activity -> 1024L);
            b.setMeasuredProbe(() -> 10 * 1024L, activity -> 1024L);
            assertTrue(a.reserve("a", "BUILD", "bash", "ramping", List.of(), weights(1, 8), roomy).admitted());
            SystemActivityCoordinator.ReservationResult refused =
                    b.reserve("b", "TEST", "bash", "4 GB", List.of(), weights(1, 4), roomy);
            assertFalse(refused.admitted(), "7 GB of the first job is still to come: 3 GB remain");
            assertTrue(refused.reason().contains("once admitted jobs reach their declarations"), refused.reason());
            assertTrue(b.reserve("b", "TEST", "bash", "2 GB", List.of(), weights(1, 2), roomy).admitted());
        } finally {
            a.close();
            b.close();
        }
    }

    @Test
    void smallJobOvertakesAWaiterThatCannotStart() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator holder = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator big = coordinator(state, "project-w", "session-w");
        SystemActivityCoordinator small = coordinator(state, "project-s", "session-s");
        try {
            assertTrue(holder.reserve("a", "BUILD", "bash", "build", List.of(), weights(2, 12), BUDGET).admitted());
            assertFalse(big.awaitTurn("BUILD", "needs 8 GB", List.of(), weights(2, 8), BUDGET));
            assertTrue(small.reserve("s", "TEST", "bash", "needs 4 GB", List.of(), weights(1, 4), BUDGET).admitted(),
                    "a waiter blocked on capacity must not hold back work that fits beside the running job");
        } finally {
            holder.close();
            big.close();
            small.close();
        }
    }

    @Test
    void longWaiterBecomesAReservationAndIsNotOvertaken() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator holder = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator big = coordinator(state, "project-w", "session-w");
        SystemActivityCoordinator small = coordinator(state, "project-s", "session-s");
        try {
            small.setReserveAfterSeconds(0);
            assertTrue(holder.reserve("a", "BUILD", "bash", "build", List.of(), weights(2, 12), BUDGET).admitted());
            assertFalse(big.awaitTurn("BUILD", "needs 8 GB", List.of(), weights(2, 8), BUDGET));
            SystemActivityCoordinator.ReservationResult refused =
                    small.reserve("s", "TEST", "bash", "needs 4 GB", List.of(), weights(1, 4), BUDGET);
            assertFalse(refused.admitted());
            assertTrue(refused.reason().contains("reservation of session-w"), refused.reason());
        } finally {
            holder.close();
            big.close();
            small.close();
        }
    }

    @Test
    void readersShareALaneAndExcludeItsWriter() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator a = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator b = coordinator(state, "project-b", "session-b");
        SystemActivityCoordinator c = coordinator(state, "project-c", "session-c");
        try {
            assertTrue(a.reserve("a", "TEST", "bash", "batch", List.of("pt-classes:read")).admitted());
            assertTrue(b.reserve("b", "TEST", "bash", "batch", List.of("pt-classes:read")).admitted());
            SystemActivityCoordinator.ReservationResult writer =
                    c.reserve("c", "BUILD", "bash", "test compile", List.of("pt-classes"));
            assertFalse(writer.admitted());
            assertTrue(writer.reason().contains("pt-classes"), writer.reason());
        } finally {
            a.close();
            b.close();
            c.close();
        }
    }

    @Test
    void waiterRecordsItsDeclaredWeights() {
        Path state = tempDir.resolve("system-state");
        SystemActivityCoordinator holder = coordinator(state, "project-a", "session-a");
        SystemActivityCoordinator waiter = coordinator(state, "project-w", "session-w");
        try {
            assertTrue(holder.reserve("a", "BUILD", "bash", "build", List.of("build:cuda")).admitted());
            ResourceWeights declared = new ResourceWeights(4, 12, ResourceWeights.ANY_DEVICE, 12, false);
            assertFalse(waiter.awaitTurn("BUILD", "cuda", List.of("build:cuda"), declared, BUDGET));
            SystemActivityCoordinator.Waiter queued = holder.queryWaiters().get(0);
            assertEquals(declared, queued.weights());
            assertEquals(List.of("build:cuda"), queued.lanes());
        } finally {
            holder.close();
            waiter.close();
        }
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
