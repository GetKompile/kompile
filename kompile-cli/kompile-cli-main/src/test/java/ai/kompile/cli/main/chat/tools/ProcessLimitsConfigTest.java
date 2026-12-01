package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** /process-config: the global and session limit files, test-run detection, and the watchdog enforcing them. */
@TemporaryUserHome
class ProcessLimitsConfigTest {

    @TempDir Path dir;

    private Path global() { return dir.resolve("global").resolve(ProcessLimitsConfig.FILE_NAME); }
    private Path session() { return dir.resolve("session").resolve(ProcessLimitsConfig.FILE_NAME); }
    private String run(String args) { return ProcessLimitsConfig.command(args, global(), session()); }

    @Test
    void everyLimitIsOffUntilSet() throws IOException {
        ProcessLimitsConfig.Limits limits = ProcessLimitsConfig.load(global(), session());
        assertEquals(0, limits.maxRuntimeMinutes());
        assertEquals(0, limits.testTimeoutMinutes());
        assertNull(limits.idleTimeoutMinutes(), "unset idle timeout defers to the watchdog's own");
        assertEquals(0, limits.maxConcurrent());
        assertTrue(run("show").contains("maxRuntimeMinutes   off  (default)"), run("show"));
    }

    @Test
    void sessionOverridesGlobalAndUnsetFallsBack() throws IOException {
        assertTrue(run("global set testTimeoutMinutes 2h").startsWith("Saved for every session"));
        assertTrue(run("set testTimeoutMinutes 15").startsWith("Saved for this session"));
        assertEquals(15, ProcessLimitsConfig.load(global(), session()).testTimeoutMinutes());
        assertTrue(run("show").contains("testTimeoutMinutes  15m  (session)"), run("show"));

        assertTrue(run("unset testTimeoutMinutes").contains("back to the global value"));
        assertEquals(120, ProcessLimitsConfig.load(global(), session()).testTimeoutMinutes());
        assertTrue(run("show").contains("testTimeoutMinutes  2h  (global)"), run("show"));

        assertTrue(run("global reset").startsWith("Cleared every process limit for every session"));
        assertEquals(0, ProcessLimitsConfig.load(global(), session()).testTimeoutMinutes());
        assertFalse(Files.exists(global()));
    }

    @Test
    void settingsAreCaseInsensitiveAndValidated() throws IOException {
        run("set maxconcurrent 3");
        run("set IDLETIMEOUTMINUTES off");
        ProcessLimitsConfig.Limits limits = ProcessLimitsConfig.load(global(), session());
        assertEquals(3, limits.maxConcurrent());
        assertEquals(Long.valueOf(0), limits.idleTimeoutMinutes(), "an explicit off disables idle reaping for the session");

        assertTrue(run("set bogus 5").startsWith("Process config error: Unknown process setting: bogus"));
        assertTrue(run("set maxRuntimeMinutes soon").startsWith("Process config error"));
        assertTrue(run("set maxRuntimeMinutes 8d").contains("at most"), "over a week is refused");
        assertTrue(run("frobnicate").startsWith("Usage: /process-config"));
    }

    @Test
    void testPatternsFromBothScopesCombine() throws IOException {
        run("global test-pattern add ^\\./run-suite");
        run("test-pattern add platform-tests");
        assertTrue(run("test-pattern add platform-tests").startsWith("Already set"));
        assertTrue(run("test-pattern add (unclosed").startsWith("Process config error: Invalid pattern"));

        ProcessLimitsConfig.Limits limits = ProcessLimitsConfig.load(global(), session());
        assertEquals(List.of("^\\./run-suite", "platform-tests"), limits.testPatterns().stream().map(Pattern::pattern).toList());
        assertTrue(limits.matchesTestPattern("./run-suite --all"));
        assertTrue(limits.matchesTestPattern("mvn -pl :platform-tests verify"));

        assertTrue(run("test-pattern remove ^\\./run-suite").contains("global test-pattern remove"),
                "a session cannot remove a global pattern, and is told how to");
        run("test-pattern remove platform-tests");
        assertFalse(ProcessLimitsConfig.load(global(), session()).matchesTestPattern("platform-tests"));
    }

    @Test
    void exclusionsFromBothScopesCombine() throws IOException {
        run("global exclude add platform-tests");
        run("exclude add -Dtest=LongSoak");
        ProcessLimitsConfig.Limits limits = ProcessLimitsConfig.load(global(), session());
        assertEquals(List.of("platform-tests", "-Dtest=LongSoak"), limits.excludePatterns().stream().map(Pattern::pattern).toList());
        assertTrue(limits.exempts("mvn -pl :platform-tests test"));
        assertFalse(limits.exempts("mvn -pl :kompile-cli-main test"));
        assertTrue(run("show").contains("excludePatterns     platform-tests  -Dtest=LongSoak"), run("show"));
        assertTrue(run("exclude remove platform-tests").contains("global exclude remove"));
        assertTrue(run("set excludePatterns x").contains("exclude add|remove"), "set points at the subcommand");
    }

    @Test
    void disableSwitchesEveryLimitOffWithoutForgettingIt() throws IOException {
        run("global set maxConcurrent 2");
        run("global set idleTimeoutMinutes 10");
        run("global disable");
        ProcessLimitsConfig.Limits off = ProcessLimitsConfig.load(global(), session());
        assertFalse(off.enabled());
        assertEquals(0, off.concurrencyCap());
        assertNull(off.idleOverride(), "disabled limits leave the watchdog's own idle timeout");
        assertTrue(off.exempts("mvn test"));
        assertEquals(2, off.maxConcurrent(), "the values are kept");
        assertTrue(run("show").contains("enabled             NO"), run("show"));

        run("enable");
        ProcessLimitsConfig.Limits on = ProcessLimitsConfig.load(global(), session());
        assertTrue(on.enabled(), "a session can switch limits back on for itself");
        assertEquals(2, on.concurrencyCap());
        assertEquals(Long.valueOf(10), on.idleOverride());
        run("unset enabled");
        assertFalse(ProcessLimitsConfig.load(global(), session()).enabled(), "unset falls back to the global switch");
        assertTrue(run("enable now").startsWith("Usage:"));
    }

    @Test
    void noSessionAllowsOnlyGlobalChanges() {
        assertTrue(ProcessLimitsConfig.command("set maxConcurrent 2", global(), null).contains("use /process-config global"));
        assertTrue(ProcessLimitsConfig.command("global set maxConcurrent 2", global(), null).startsWith("Saved for every session"));
    }

    @Test
    void brokenFileIsReportedNotSilentlyApplied() throws IOException {
        Files.createDirectories(session().getParent());
        Files.writeString(session(), "{\"maxRuntimeMinutes\": -5}");
        assertThrows(IllegalArgumentException.class, () -> ProcessLimitsConfig.load(global(), session()));
        assertTrue(run("show").startsWith("Process config error"));
    }

    @Test
    void durationsParse() {
        assertEquals(45, ProcessLimitsConfig.parseMinutes("45"));
        assertEquals(90, ProcessLimitsConfig.parseMinutes("90m"));
        assertEquals(120, ProcessLimitsConfig.parseMinutes("2h"));
        assertEquals(1_440, ProcessLimitsConfig.parseMinutes("1d"));
        assertEquals(0, ProcessLimitsConfig.parseMinutes("off"));
        assertThrows(IllegalArgumentException.class, () -> ProcessLimitsConfig.parseMinutes("-1"));
        assertEquals("1h30m", ProcessLimitsConfig.formatMinutes(90));
        assertEquals("2h", ProcessLimitsConfig.formatMinutes(120));
    }

    @Nested
    class TestRunDetection {
        @Test
        void pipesWrappersAndShellsDoNotHideATestRunner() {
            assertTrue(TestRunDetector.runsTests("mvn -pl :kompile-cli-main test -Dtest=FooTest 2>&1 | tail -50"));
            assertTrue(TestRunDetector.runsTests("nohup pytest -q tests/ > out.log &"));
            assertTrue(TestRunDetector.runsTests("bash -c \"cargo test --release | grep -v ok\""));
            assertTrue(TestRunDetector.runsTests("cd web && MAVEN_OPTS=-Xmx2g ./gradlew test"));
            assertTrue(TestRunDetector.runsTests("mvn install"), "install runs the tests too");
        }

        @Test
        void buildsAndOtherCommandsAreNotTestRuns() {
            assertFalse(TestRunDetector.runsTests("mvn install -DskipTests"));
            assertFalse(TestRunDetector.runsTests("npm run build"));
            assertFalse(TestRunDetector.runsTests("ls -la"));
            assertFalse(TestRunDetector.runsTests("echo 'mvn test'"));
            assertFalse(TestRunDetector.runsTests(""));
        }
    }

    @Nested
    @EnabledOnOs(OS.LINUX)
    class Enforcement {
        private ProcessLeaseRegistry registry() {
            Path leases = dir.resolve("leases");
            return new ProcessLeaseRegistry(leases, leases.resolve("process-watchdog.log"));
        }

        private static ProcessLimitsConfig.Limits limits(long maxRuntime, long testTimeout, String... patterns) {
            return new ProcessLimitsConfig.Limits(true, maxRuntime, testTimeout, null, 0,
                    java.util.Arrays.stream(patterns).map(Pattern::compile).toList(), List.of());
        }

        @Test
        void exclusionsAndDisableLeaveOnlyTheAgentsOwnTimeout() throws Exception {
            try (var manager = new BackgroundProcessManager("limits-exempt", dir, registry())) {
                var soak = manager.launch("exec sleep 30", "soak", dir);
                var agentLimited = manager.launch("exec sleep 30", "agent limited", dir);
                manager.setTimeoutMinutes(agentLimited.getId(), 5);
                var excluded = new ProcessLimitsConfig.Limits(true, 8, 8, null, 0,
                        List.of(Pattern.compile("sleep")), List.of(Pattern.compile("sleep")));
                var disabled = new ProcessLimitsConfig.Limits(false, 8, 8, null, 0,
                        List.of(Pattern.compile("sleep")), List.of());
                for (var limits : List.of(excluded, disabled)) {
                    assertNull(BackgroundProcessManager.runtimeLimit(soak, limits));
                    assertEquals(5, BackgroundProcessManager.runtimeLimit(agentLimited, limits).minutes());
                }
                assertEquals(1, manager.reapOverdue(excluded, Instant.now().plusSeconds(3_600)));
                assertTrue(soak.isRunning(), "an excluded command runs as long as it needs");
                assertEquals(BackgroundProcessManager.ProcessState.KILLED, agentLimited.getState());
                manager.kill(soak.getId());
            }
        }

        @Test
        void overdueCommandsAreKilledWithTheirReason() throws Exception {
            try (var manager = new BackgroundProcessManager("limits-session", dir, registry())) {
                var agentLimited = manager.launch("exec sleep 30", "agent limited", dir);
                manager.setTimeoutMinutes(agentLimited.getId(), 5);
                var devServer = manager.launch("exec sleep 30", "dev server", dir);
                manager.setKeepAlive(devServer.getId(), true);
                var suite = manager.launch("exec sleep 30", "suite", dir);

                // Ten minutes in: the agent's own 5m limit and the 8m general limit have passed; the
                // keep_alive dev server is exempt from the general limit only.
                ProcessLimitsConfig.Limits limits = limits(8, 0);
                assertEquals(2, manager.reapOverdue(limits, Instant.now().plusSeconds(600)));
                assertEquals(BackgroundProcessManager.ProcessState.KILLED, agentLimited.getState());
                assertTrue(agentLimited.getTerminationReason().contains("5m runtime limit (timeout_minutes given at launch)"),
                        agentLimited.getTerminationReason());
                assertTrue(suite.getTerminationReason().contains("(maxRuntimeMinutes)"), suite.getTerminationReason());
                assertTrue(devServer.isRunning(), "keep_alive exempts a command from maxRuntimeMinutes");

                // A test timeout applies to keep_alive commands too: it is not a way around the limit.
                assertEquals(0, manager.reapOverdue(limits(0, 15, "sleep"), Instant.now().plusSeconds(600)));
                assertEquals(1, manager.reapOverdue(limits(0, 15, "sleep"), Instant.now().plusSeconds(1_200)));
                assertTrue(devServer.getTerminationReason().contains("(testTimeoutMinutes)"), devServer.getTerminationReason());
                assertTrue(Files.readString(manager.watchdogEventLog()).contains("timeout-killed"));
            }
        }

        @Test
        void agentTimeoutNeverExtendsTheConfiguredLimit() throws Exception {
            try (var manager = new BackgroundProcessManager("limits-shorter", dir, registry())) {
                var entry = manager.launch("exec sleep 30", "long ask", dir);
                manager.setTimeoutMinutes(entry.getId(), 600);
                var limit = BackgroundProcessManager.runtimeLimit(entry, limits(30, 0));
                assertEquals(30, limit.minutes());
                assertEquals("maxRuntimeMinutes", limit.source());
                manager.kill(entry.getId());
            }
        }

        @Test
        void launchesBeyondMaxConcurrentAreRefused() throws Exception {
            try (var manager = new BackgroundProcessManager("limits-concurrent", dir, registry())) {
                Path sessionFile = ProcessLimitsConfig.sessionFile(manager.getOutputDir());
                assertTrue(ProcessLimitsConfig.command("set maxConcurrent 1", dir.resolve("unused.json"), sessionFile)
                        .startsWith("Saved"));
                var first = manager.launch("exec sleep 30", "first", dir);
                IOException refused = assertThrows(IOException.class, () -> manager.launch("exec sleep 30", "second", dir));
                assertTrue(refused.getMessage().contains("maxConcurrent"), refused.getMessage());
                manager.kill(first.getId());
                long deadline = System.nanoTime() + 10_000_000_000L;
                while (first.isRunning() && System.nanoTime() < deadline) Thread.sleep(20);
                var third = manager.launch("exec sleep 30", "third", dir);
                assertTrue(third.isRunning(), "a finished command frees its slot");
                manager.kill(third.getId());
            }
        }
    }
}
