package ai.kompile.app.services.agent;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies automatic peer listener restoration across server shutdown/restart,
 * explicit-stop opt-out, and unexpected listener crash watchdog recovery.
 */
class HarnessPeerAutoReconnectTest {

    @TempDir
    Path temp;

    @Test
    void serverRestartAutoRestoresManagedPeerListenerWhenActiveBeforeShutdown() throws Exception {
        List<Process> spawned = new CopyOnWriteArrayList<>();
        List<List<String>> launchedArgs = new CopyOnWriteArrayList<>();
        AtomicReference<Process> activeChild = new AtomicReference<>();

        HarnessSourcesWebService.CommandRunner runner = (args, timeout) -> {
            if (args.size() >= 2 && "peer".equals(args.get(0)) && "local_status".equals(args.get(1))) {
                Process p = activeChild.get();
                boolean up = p != null && p.isAlive() && Files.isRegularFile(temp.resolve("peer/listener.json"));
                long pid = p != null ? p.pid() : -1L;
                return new HarnessSourcesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"listening\":" + up + ",\"localIdentityInitialized\":true,\"pid\":" + pid + ",\"port\":7337}", "");
            }
            return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", "");
        };

        HarnessSourcesWebService.DetachedLauncher launcher = (cliArgs, log) -> {
            launchedArgs.add(List.copyOf(cliArgs));
            Process child = new ProcessBuilder("sleep", "30").start();
            spawned.add(child);
            activeChild.set(child);
            Path stateFile = temp.resolve("peer/listener.json");
            Files.createDirectories(stateFile.getParent());
            Files.writeString(stateFile, "{\"pid\":" + child.pid() + ",\"port\":7337,\"bind\":\"0.0.0.0\"}");
            return child;
        };

        try {
            // Server instance 1 starts the peer listener, then shuts down (simulated server restart).
            HarnessSourcesWebService server1 = new HarnessSourcesWebService(runner, launcher, temp);
            server1.startPeerListener("0.0.0.0", 7337, List.of("skills", "memories"), null,
                    true, true, false, false, true, true, true);
            assertEquals(1, spawned.size());
            assertTrue(spawned.get(0).isAlive());
            assertTrue(Files.isRegularFile(temp.resolve("peer/listener-config.json")),
                    "startPeerListener must persist peer/listener-config.json");

            // Simulate server 1 shutting down (kills managed child listener, preserves autoStart=true).
            server1.shutdownManagedListener();
            assertFalse(spawned.get(0).isAlive());
            Files.deleteIfExists(temp.resolve("peer/listener.json"));

            // Server instance 2 starts up and calls restoreManagedListenerIfConfigured().
            HarnessSourcesWebService server2 = new HarnessSourcesWebService(runner, launcher, temp);
            try {
                boolean restored = server2.restoreManagedListenerIfConfigured();
                assertTrue(restored, "New server instance must auto-restore peer listener after shutdown");
                assertEquals(2, spawned.size());
                assertTrue(spawned.get(1).isAlive());
                List<String> secondLaunch = launchedArgs.get(1);
                assertTrue(secondLaunch.contains("--bind") && secondLaunch.contains("0.0.0.0"));
                assertTrue(secondLaunch.contains("--port") && secondLaunch.contains("7337"));
                assertTrue(secondLaunch.contains("--allow-artifacts"));
                assertTrue(secondLaunch.contains("--allow-models"));
            } finally {
                server2.shutdownManagedListener();
            }
        } finally {
            for (Process p : spawned) {
                if (p.isAlive()) p.destroyForcibly();
            }
        }
    }

    @Test
    void explicitStopDisablesAutoRestoreOnNextServerRestart() throws Exception {
        List<Process> spawned = new CopyOnWriteArrayList<>();
        AtomicReference<Process> activeChild = new AtomicReference<>();

        HarnessSourcesWebService.CommandRunner runner = (args, timeout) -> {
            if (args.size() >= 2 && "peer".equals(args.get(0)) && "local_status".equals(args.get(1))) {
                Process p = activeChild.get();
                boolean up = p != null && p.isAlive() && Files.isRegularFile(temp.resolve("peer/listener.json"));
                return new HarnessSourcesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"listening\":" + up + ",\"localIdentityInitialized\":true,\"port\":7337}", "");
            }
            if (args.size() >= 2 && "peer".equals(args.get(0)) && "stop".equals(args.get(1))) {
                Files.deleteIfExists(temp.resolve("peer/listener.json"));
                return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true,\"stopped\":true}", "");
            }
            return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", "");
        };

        HarnessSourcesWebService.DetachedLauncher launcher = (cliArgs, log) -> {
            Process child = new ProcessBuilder("sleep", "30").start();
            spawned.add(child);
            activeChild.set(child);
            Path stateFile = temp.resolve("peer/listener.json");
            Files.createDirectories(stateFile.getParent());
            Files.writeString(stateFile, "{\"pid\":" + child.pid() + ",\"port\":7337}");
            return child;
        };

        try {
            HarnessSourcesWebService server1 = new HarnessSourcesWebService(runner, launcher, temp);
            server1.startPeerListener("0.0.0.0", 7337, List.of("skills"), null, true, false, false, false, true, true);
            assertEquals(1, spawned.size());

            // Explicit user stop must disable autoStart.
            ObjectNode stopped = server1.stopPeerListener();
            assertTrue(stopped.path("stopped").asBoolean());
            server1.shutdownManagedListener();

            // Next server instance must NOT auto-restart the explicitly stopped listener.
            HarnessSourcesWebService server2 = new HarnessSourcesWebService(runner, launcher, temp);
            try {
                assertFalse(server2.restoreManagedListenerIfConfigured(),
                        "Explicitly stopped listener must not auto-start on server restart");
                assertEquals(1, spawned.size());
            } finally {
                server2.shutdownManagedListener();
            }
        } finally {
            for (Process p : spawned) {
                if (p.isAlive()) p.destroyForcibly();
            }
        }
    }

    @Test
    void unexpectedManagedListenerCrashIsAutoRestartedByWatchdog() throws Exception {
        List<Process> spawned = new CopyOnWriteArrayList<>();
        AtomicReference<Process> activeChild = new AtomicReference<>();

        HarnessSourcesWebService.CommandRunner runner = (args, timeout) -> {
            if (args.size() >= 2 && "peer".equals(args.get(0)) && "local_status".equals(args.get(1))) {
                Process p = activeChild.get();
                boolean up = p != null && p.isAlive() && Files.isRegularFile(temp.resolve("peer/listener.json"));
                return new HarnessSourcesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"listening\":" + up + ",\"localIdentityInitialized\":true,\"port\":7337}", "");
            }
            return new HarnessSourcesWebService.CommandOutcome(0, "{\"ok\":true}", "");
        };

        HarnessSourcesWebService.DetachedLauncher launcher = (cliArgs, log) -> {
            Process child = new ProcessBuilder("sleep", "30").start();
            spawned.add(child);
            activeChild.set(child);
            Path stateFile = temp.resolve("peer/listener.json");
            Files.createDirectories(stateFile.getParent());
            Files.writeString(stateFile, "{\"pid\":" + child.pid() + ",\"port\":7337}");
            return child;
        };

        HarnessSourcesWebService service = new HarnessSourcesWebService(runner, launcher, temp);
        service.setWatchdogInitialBackoffMs(50L);
        try {
            service.startPeerListener("0.0.0.0", 7337, List.of("skills"), null, true, false, false, false, true, true);
            assertEquals(1, spawned.size());
            Process first = spawned.get(0);
            assertTrue(first.isAlive());

            // Simulate an unexpected crash of the child peer listener subprocess!
            first.destroyForcibly();
            first.waitFor();
            Files.deleteIfExists(temp.resolve("peer/listener.json"));

            // Watchdog should automatically spawn a replacement listener subprocess!
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline && spawned.size() < 2) {
                Thread.sleep(50L);
            }
            assertEquals(2, spawned.size(), "Watchdog must auto-restart an unexpectedly crashed peer listener");
            assertTrue(spawned.get(1).isAlive(), "Replacement peer listener process must be alive");
        } finally {
            service.shutdownManagedListener();
            for (Process p : spawned) {
                if (p.isAlive()) p.destroyForcibly();
            }
        }
    }
}
