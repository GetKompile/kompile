package ai.kompile.cli.main.chat.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The background-process watchdog against real process trees: idle reaping, box-wide pressure kills, orphans. */
@EnabledOnOs(OS.LINUX)
class ProcessWatchdogTest {

    /** A sleep's tree is ~1 MB: let any size qualify for a pressure kill. */
    private static final SystemPressureConfig.Settings ANY_SIZE = new SystemPressureConfig.Settings(
            true, 2000, 1, 30_000, 0, 1, 0.5, Map.of("ram", 85.0), 60, 0);

    @TempDir Path dir;

    private ProcessLeaseRegistry registry() {
        Path leases = dir.resolve("leases");
        return new ProcessLeaseRegistry(leases, leases.resolve("process-watchdog.log"));
    }

    private static ProcessLeaseRegistry.Candidate candidate(String id, long rssMb, long declaredMb, Instant started) {
        ProcessLeaseRegistry.Lease lease = new ProcessLeaseRegistry.Lease(Path.of(id + ".json"), 1, null, "s", id,
                2, started, id, null, declaredMb);
        return new ProcessLeaseRegistry.Candidate(lease, ProcessHandle.current(), rssMb);
    }

    @Test
    void pressureKillsOverDeclaredFirstThenUndeclaredThenNewestDeclared() {
        Instant base = Instant.parse("2026-11-25T00:00:00Z");
        var oldBuild = candidate("old-build", 30_000, 40_000, base);
        var newBatch = candidate("new-batch", 6_000, 8_000, base.plusSeconds(600));
        var bigUndeclared = candidate("big-undeclared", 9_000, 0, base);
        var smallUndeclared = candidate("small-undeclared", 2_000, 0, base);
        var overBy2 = candidate("over-by-2g", 10_000, 8_000, base);
        var overBy5 = candidate("over-by-5g", 13_000, 8_000, base);

        var order = ProcessLeaseRegistry.orderForKill(List.of(
                oldBuild, newBatch, bigUndeclared, smallUndeclared, overBy2, overBy5));

        assertEquals(List.of("over-by-5g", "over-by-2g", "big-undeclared", "small-undeclared",
                        "new-batch", "old-build"),
                order.stream().map(c -> c.lease().processId()).toList(),
                "a long build within its declaration is the last resort, not the first");
    }

    @Test
    void killNoticeNamesTheDeclaration() {
        Instant now = Instant.now();
        assertEquals("it used 13000 MB against a declared 8000 MB",
                ProcessLeaseRegistry.victimReason(candidate("a", 13_000, 8_000, now)));
        assertEquals("it was the largest undeclared background command tree (9000 MB)",
                ProcessLeaseRegistry.victimReason(candidate("b", 9_000, 0, now)));
        assertEquals("it was the most recently started tree (6000 MB, declared 8000 MB)",
                ProcessLeaseRegistry.victimReason(candidate("c", 6_000, 8_000, now)));
    }

    @Test
    void leaseRoundTripsItsDeclaredRam() throws Exception {
        ProcessLeaseRegistry registry = registry();
        Process sleeper = new ProcessBuilder("sleep", "30").start();
        try {
            Instant start = sleeper.info().startInstant().orElseThrow();
            registry.register("s", "proc-1", sleeper.toHandle(), start, "sleep 30", null, 8192);
            ProcessLeaseRegistry fresh = registry();
            assertEquals(8192, fresh.list().get(0).declaredRamMb());
        } finally {
            sleeper.destroyForcibly();
        }
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for " + what);
            Thread.sleep(20);
        }
    }

    @Test
    void idleCommandIsKilledWithItsReasonWhileKeepAliveAndChattyCommandsSurvive() throws Exception {
        try (var manager = new BackgroundProcessManager("idle-session", dir, registry())) {
            List<String> reasons = new CopyOnWriteArrayList<>();
            manager.addExitListener(entry -> reasons.add(String.valueOf(entry.getTerminationReason())));
            var quiet = manager.launch("exec sleep 30", "quiet", dir);
            var devServer = manager.launch("exec sleep 30", "dev server", dir);
            manager.setKeepAlive(devServer.getId(), true);
            var chatty = manager.launch("while true; do echo tick; sleep 0.05; done", "chatty", dir);
            Thread.sleep(500);

            assertEquals(1, manager.reapIdle(Duration.ofMillis(300)));

            assertEquals(BackgroundProcessManager.ProcessState.KILLED, quiet.getState());
            assertTrue(quiet.getTerminationReason().startsWith("inactive for"), quiet.getTerminationReason());
            assertTrue(devServer.isRunning(), "keep_alive exempts a command from idle reaping");
            assertTrue(chatty.isRunning(), "a command producing output is active");
            await(() -> reasons.stream().anyMatch(reason -> reason.startsWith("inactive for")), "exit consumers");
            assertTrue(Files.readString(quiet.getOutputFile()).contains(ProcessLeaseRegistry.LOG_PREFIX + "killed: inactive"));
            assertTrue(Files.readString(manager.watchdogEventLog()).contains("idle-killed"));
            assertEquals(0, manager.reapIdle(Duration.ZERO), "0 disables idle reaping");
        }
    }

    @Test
    void anotherSessionsPressureKillTakesTheTreeAndReachesTheOwnersConsumers() throws Exception {
        try (var owner = new BackgroundProcessManager("owner-session", dir, registry());
             var other = new BackgroundProcessManager("other-session", dir, registry())) {
            List<String> reasons = new CopyOnWriteArrayList<>();
            owner.addExitListener(entry -> reasons.add(String.valueOf(entry.getTerminationReason())));
            List<String> notices = new CopyOnWriteArrayList<>();
            other.addWatchdogNoticeListener(notices::add);
            var build = owner.launch("sleep 30 & wait", "owner build", dir);
            await(() -> ProcessHandle.of(build.getPid()).map(h -> h.children().findAny().isPresent()).orElse(false),
                    "the build's child");
            List<ProcessHandle> tree = ProcessHandle.of(build.getPid()).orElseThrow().descendants().toList();

            List<String> targets = other.pressureTargets(ANY_SIZE);
            assertEquals(1, targets.size(), "another session's command is a box-wide candidate");
            assertTrue(other.killForPressure(targets.get(0), "System resource pressure: ram 95.00%"));

            await(() -> !reasons.isEmpty(), "the owner's exit consumers");
            assertEquals(BackgroundProcessManager.ProcessState.KILLED, build.getState());
            assertTrue(build.getTerminationReason().startsWith("System resource pressure: ram 95.00%"),
                    build.getTerminationReason());
            assertTrue(reasons.get(0).contains("largest undeclared background command tree"), reasons.get(0));
            await(() -> tree.stream().noneMatch(ProcessHandle::isAlive), "the whole tree to die");
            assertTrue(Files.readString(build.getOutputFile()).contains(ProcessLeaseRegistry.LOG_PREFIX + "killed: System resource pressure"));
            assertEquals(1, notices.size(), "the killing session's user hears about it too");
            assertTrue(Files.readString(other.watchdogEventLog()).contains("pressure-killed"));
            await(() -> registry().list().isEmpty(), "the lease to be released");

            // One kill box-wide per cooldown, whichever session tries.
            var second = owner.launch("exec sleep 30", "second build", dir);
            // Right after spawn the child is still exec'ing (sub-MB RSS); wait until it is a real tree.
            await(() -> !owner.pressureTargets(ANY_SIZE).isEmpty(), "the second build to be a candidate");
            List<String> next = owner.pressureTargets(ANY_SIZE);
            assertEquals(1, next.size());
            assertFalse(owner.killForPressure(next.get(0), "again"));
            assertTrue(second.isRunning());
            owner.kill(second.getId());
        }
    }

    @Test
    void orphanedCommandOfADeadSessionIsReapedButLiveAndReusedPidsAreLeftAlone() throws Exception {
        ProcessLeaseRegistry registry = registry();
        Process deadOwner = new ProcessBuilder("sleep", "0.1").start();
        Instant deadOwnerStart = deadOwner.toHandle().info().startInstant().orElseThrow();
        assertTrue(deadOwner.waitFor(5, TimeUnit.SECONDS));

        Process orphan = new ProcessBuilder("bash", "-c", "sleep 30 & wait").start();
        await(() -> orphan.children().findAny().isPresent(), "the orphan's child");
        List<ProcessHandle> tree = orphan.descendants().toList();
        Path log = Files.writeString(dir.resolve("proc-007.log"), "build output\n");
        assertNotNull(registry.register(deadOwner.pid(), deadOwnerStart, "dead-session", "proc-007",
                orphan.toHandle(), orphan.toHandle().info().startInstant().orElseThrow(), "bash -c sleep", log));

        Process live = new ProcessBuilder("sleep", "30").start();
        Process reused = new ProcessBuilder("sleep", "30").start();
        try {
            assertNotNull(registry.register("live-session", "proc-001", live.toHandle(),
                    live.toHandle().info().startInstant().orElseThrow(), "sleep 30", null));
            // A dead owner's lease whose PID now belongs to a different (later) process.
            assertNotNull(registry.register(deadOwner.pid(), deadOwnerStart, "dead-session", "proc-008",
                    reused.toHandle(), reused.toHandle().info().startInstant().orElseThrow().minusSeconds(3600),
                    "sleep 30", null));

            List<String> notices = new CopyOnWriteArrayList<>();
            assertEquals(1, registry.reapOrphans(notices::add));

            assertTrue(orphan.waitFor(5, TimeUnit.SECONDS));
            await(() -> tree.stream().noneMatch(ProcessHandle::isAlive), "the orphan's tree to die");
            assertTrue(Files.readString(log).contains(ProcessLeaseRegistry.LOG_PREFIX + "orphaned"));
            assertEquals(1, notices.size());
            assertTrue(Files.readString(registry.eventLog()).contains("reaped"));
            assertTrue(live.isAlive(), "a live session's command is not an orphan");
            assertTrue(reused.isAlive(), "a reused PID is never signalled");
            assertEquals(1, registry.list().size(), "only the live session's lease remains");
        } finally {
            live.destroyForcibly();
            reused.destroyForcibly();
            orphan.descendants().forEach(ProcessHandle::destroyForcibly);
            orphan.destroyForcibly();
        }
    }

    @Test
    void naturalExitReleasesTheLease() throws Exception {
        ProcessLeaseRegistry registry = registry();
        try (var manager = new BackgroundProcessManager("exit-session", dir, registry)) {
            var entry = manager.launch("exec sleep 30", "short", dir);
            assertEquals(1, registry.list().size());
            assertEquals(entry.getPid(), registry.list().get(0).pid());
            var done = manager.launch("exit 0", "done", dir);
            await(() -> !done.isRunning(), "the command to exit");
            manager.kill(entry.getId());
            await(() -> registry.list().isEmpty(), "both leases to be released");
            assertEquals(null, done.getTerminationReason(), "a natural exit carries no watchdog reason");
        }
    }
}
