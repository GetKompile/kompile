/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.coordination;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.utils.FormatUtils;
import ai.kompile.utils.StringUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/**
 * CLI command for inspecting and managing the agent coordination state.
 *
 * <pre>
 * kompile edit-coordinator status                     # dashboard
 * kompile edit-coordinator edits [--file path]        # list edit locks
 * kompile edit-coordinator agents                     # list active agents
 * kompile edit-coordinator processes                  # list active processes
     * kompile edit-coordinator release --lock-id id       # force-release a lock
     * kompile edit-coordinator release --file path        # force-release by file
     * kompile edit-coordinator release --all              # release every lock
     * kompile edit-coordinator clean                      # evict stale entries
     * kompile edit-coordinator locks                      # named locks: holders and queues
     * kompile edit-coordinator lock-run --name n -- cmd   # run cmd while holding lock n
     * kompile edit-coordinator lock-hold --name n         # hold lock n for the calling script until it exits
     * kompile edit-coordinator unlock --name n --reason r # take lock n from its holder
 * </pre>
 */
@Command(
        name = "edit-coordinator",
        description = "Inspect and manage agent coordination state (edit locks, processes, agent activity)",
        subcommands = {
                EditCoordinatorCommand.StatusCmd.class,
                EditCoordinatorCommand.EditsCmd.class,
                EditCoordinatorCommand.AgentsCmd.class,
                EditCoordinatorCommand.ProcessesCmd.class,
                EditCoordinatorCommand.ReleaseCmd.class,
                EditCoordinatorCommand.CleanCmd.class,
                EditCoordinatorCommand.LocksCmd.class,
                EditCoordinatorCommand.LockRunCmd.class,
                EditCoordinatorCommand.LockHoldCmd.class,
                EditCoordinatorCommand.UnlockCmd.class
        },
        mixinStandardHelpOptions = true
)
public class EditCoordinatorCommand implements Callable<Integer> {

    @Option(names = {"--work-dir"}, description = "Working directory (default: current directory)")
    private String workDir;

    @Override
    public Integer call() {
        // Default: show status
        return new StatusCmd().callWithWorkDir(resolveWorkDir());
    }

    private Path resolveWorkDir() {
        return workDir != null ? Paths.get(workDir) : Paths.get(System.getProperty("user.dir"));
    }

    // ── status ────────────────────────────────────────────────────────────

    @Command(name = "status", description = "Show coordination dashboard (agents, edits, processes)",
            mixinStandardHelpOptions = true)
    static class StatusCmd implements Callable<Integer> {

        @CommandLine.ParentCommand
        private EditCoordinatorCommand parent;

        @Override
        public Integer call() {
            Path wd = parent != null ? parent.resolveWorkDir()
                    : Paths.get(System.getProperty("user.dir"));
            return callWithWorkDir(wd);
        }

        int callWithWorkDir(Path wd) {
            CoordinationStateManager mgr = CoordinationStateManager.forCli(wd);
            try {
                System.out.println(mgr.statusDashboard());
            } finally {
                mgr.shutdown();
            }
            return 0;
        }
    }

    // ── edits ─────────────────────────────────────────────────────────────

    @Command(name = "edits", description = "List active file edit locks",
            mixinStandardHelpOptions = true)
    static class EditsCmd implements Callable<Integer> {

        @CommandLine.ParentCommand
        private EditCoordinatorCommand parent;

        @Option(names = {"--file"}, description = "Filter by file path")
        private String file;

        @Option(names = {"--json"}, description = "Output as JSON")
        private boolean json;

        @Override
        public Integer call() {
            Path wd = parent != null ? parent.resolveWorkDir()
                    : Paths.get(System.getProperty("user.dir"));
            CoordinationStateManager mgr = CoordinationStateManager.forCli(wd);
            try {
                List<EditLockEntry> edits;
                if (file != null && !file.isEmpty()) {
                    edits = mgr.queryEditsForFile(file);
                } else {
                    edits = mgr.queryEdits();
                }

                if (json) {
                    ObjectMapper om = jsonMapper();
                    System.out.println(om.writerWithDefaultPrettyPrinter().writeValueAsString(edits));
                } else if (edits.isEmpty()) {
                    System.out.println("No active file edits.");
                } else {
                    // Full lock id so `release --lock-id` can be used directly.
                    System.out.printf("%-50s %-20s %-6s %-8s %s%n",
                            "FILE", "AGENT", "TYPE", "AGE", "LOCK_ID");
                    System.out.println("-".repeat(120));
                    for (EditLockEntry e : edits) {
                        System.out.printf("%-50s %-20s %-6s %-8s %s%n",
                                StringUtils.truncate(e.getFilePath(), 50),
                                e.getAgentName(),
                                e.getEditType(),
                                formatAge(e.getAcquiredAt()),
                                e.getLockId());
                    }
                    System.out.println("\n" + edits.size() + " active edit(s)");
                }
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            } finally {
                mgr.shutdown();
            }
            return 0;
        }
    }

    // ── agents ────────────────────────────────────────────────────────────

    @Command(name = "agents", description = "List active agent sessions",
            mixinStandardHelpOptions = true)
    static class AgentsCmd implements Callable<Integer> {

        @CommandLine.ParentCommand
        private EditCoordinatorCommand parent;

        @Option(names = {"--json"}, description = "Output as JSON")
        private boolean json;

        @Option(names = {"--include-stale"}, description = "Include expired/stale agents")
        private boolean includeStale;

        @Override
        public Integer call() {
            Path wd = parent != null ? parent.resolveWorkDir()
                    : Paths.get(System.getProperty("user.dir"));
            CoordinationStateManager mgr = CoordinationStateManager.forCli(wd);
            try {
                List<AgentEntry> agents = mgr.queryAgents(includeStale);

                if (json) {
                    ObjectMapper om = jsonMapper();
                    System.out.println(om.writerWithDefaultPrettyPrinter().writeValueAsString(agents));
                } else if (agents.isEmpty()) {
                    System.out.println("No active agents.");
                } else {
                    System.out.printf("%-25s %-10s %-7s %-5s %-40s %s%n",
                            "SESSION", "AGENT", "TYPE", "DEPTH", "TASK", "RUNNING");
                    System.out.println("-".repeat(110));
                    for (AgentEntry a : agents) {
                        System.out.printf("%-25s %-10s %-7s %-5d %-40s %s%n",
                                StringUtils.truncate(a.getSessionId(), 25),
                                a.getAgentName(),
                                a.getAgentType(),
                                a.getDepth(),
                                StringUtils.truncate(a.getTask(), 40),
                                formatAge(a.getStartedAt()));
                    }
                    System.out.println("\n" + agents.size() + " agent(s)");
                }
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            } finally {
                mgr.shutdown();
            }
            return 0;
        }
    }

    // ── processes ──────────────────────────────────────────────────────────

    @Command(name = "processes", description = "List active processes across all agents",
            mixinStandardHelpOptions = true)
    static class ProcessesCmd implements Callable<Integer> {

        @CommandLine.ParentCommand
        private EditCoordinatorCommand parent;

        @Option(names = {"--json"}, description = "Output as JSON")
        private boolean json;

        @Override
        public Integer call() {
            Path wd = parent != null ? parent.resolveWorkDir()
                    : Paths.get(System.getProperty("user.dir"));
            CoordinationStateManager mgr = CoordinationStateManager.forCli(wd);
            try {
                List<ProcessCoordEntry> processes = mgr.queryProcesses();

                if (json) {
                    ObjectMapper om = jsonMapper();
                    System.out.println(om.writerWithDefaultPrettyPrinter().writeValueAsString(processes));
                } else if (processes.isEmpty()) {
                    System.out.println("No active processes.");
                } else {
                    System.out.printf("%-10s %-15s %-30s %-10s %s%n",
                            "PROC_ID", "AGENT", "COMMAND", "STATE", "DURATION");
                    System.out.println("-".repeat(90));
                    for (ProcessCoordEntry p : processes) {
                        System.out.printf("%-10s %-15s %-30s %-10s %s%n",
                                p.getProcessId(),
                                p.getAgentName(),
                                StringUtils.truncate(p.getCommand(), 30),
                                p.getState(),
                                FormatUtils.formatDuration(p.getDuration()));
                    }
                    System.out.println("\n" + processes.size() + " process(es)");
                }
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            } finally {
                mgr.shutdown();
            }
            return 0;
        }
    }

    // ── release ───────────────────────────────────────────────────────────

    @Command(name = "release", description = "Force-release edit locks by ID, file path, or all",
            mixinStandardHelpOptions = true)
    static class ReleaseCmd implements Callable<Integer> {

        @CommandLine.ParentCommand
        private EditCoordinatorCommand parent;

        @Option(names = {"--lock-id"}, description = "Lock ID to release")
        private String lockId;

        @Option(names = {"--file"}, description = "File path to release all locks on")
        private String file;

        @Option(names = {"--all"}, description = "Release every active edit lock regardless of owner")
        private boolean all;

        @Override
        public Integer call() {
            if (lockId == null && file == null && !all) {
                System.err.println("Either --all, --lock-id or --file is required");
                return 1;
            }

            Path wd = parent != null ? parent.resolveWorkDir()
                    : Paths.get(System.getProperty("user.dir"));
            CoordinationStateManager mgr = CoordinationStateManager.forCli(wd);
            try {
                if (all) {
                    int released = mgr.forceReleaseAllLocks();
                    System.out.println("Released " + released + " active edit lock(s).");
                } else if (lockId != null) {
                    boolean released = mgr.releaseEditLock(lockId);
                    System.out.println(released ? "Lock " + lockId + " released."
                            : "Lock " + lockId + " not found.");
                } else {
                    boolean released = mgr.forceReleaseLockByFile(file);
                    System.out.println(released ? "All locks on " + file + " released."
                            : "No locks found for " + file + ".");
                }
            } finally {
                mgr.shutdown();
            }
            return 0;
        }
    }

    // ── clean ─────────────────────────────────────────────────────────────

    @Command(name = "clean", description = "Evict all stale (TTL-expired) coordination entries",
            mixinStandardHelpOptions = true)
    static class CleanCmd implements Callable<Integer> {

        @CommandLine.ParentCommand
        private EditCoordinatorCommand parent;

        @Override
        public Integer call() {
            Path wd = parent != null ? parent.resolveWorkDir()
                    : Paths.get(System.getProperty("user.dir"));
            CoordinationStateManager mgr = CoordinationStateManager.forCli(wd);
            try {
                int evicted = mgr.evictStale();
                System.out.println("Evicted " + evicted + " stale entries.");
            } finally {
                mgr.shutdown();
            }
            return 0;
        }
    }

    // ── named locks ───────────────────────────────────────────────────────

    @Command(name = "locks", description = "List the coordinator's named locks with their holders and queues",
            mixinStandardHelpOptions = true)
    static class LocksCmd implements Callable<Integer> {

        @CommandLine.ParentCommand
        private EditCoordinatorCommand parent;

        @Override
        public Integer call() throws Exception {
            Path wd = parent != null ? parent.resolveWorkDir()
                    : Paths.get(System.getProperty("user.dir"));
            CoordinationStateManager mgr = CoordinationStateManager.forCli(wd);
            try {
                // Settle first: a script that has exited no longer holds anything.
                mgr.namedLocks().maintain(null);
                System.out.println(CoordinationLockManager.describe(mgr.namedLocks().query()));
            } finally {
                mgr.shutdown();
            }
            return 0;
        }
    }

    /**
     * Runs a command while holding a named lock: what a script uses where it would have
     * used {@code flock}. The lock is the coordinator's, so sessions see the holder, queue
     * behind it in order and are woken when it is released; it works on every platform.
     */
    @Command(name = "lock-run", description = "Run a command while holding a named coordinator lock",
            mixinStandardHelpOptions = true)
    static class LockRunCmd implements Callable<Integer> {

        /** Exit code when the lock could not be taken in time (sysexits EX_TEMPFAIL). */
        static final int BUSY_EXIT_CODE = 75;

        @CommandLine.ParentCommand
        private EditCoordinatorCommand parent;

        @Option(names = {"--name"}, required = true, description = "Lock name")
        private String name;

        @Option(names = {"--wait"}, description = "Seconds to wait in the queue (default 0: fail at once when held)")
        private long waitSeconds;

        @Option(names = {"--purpose"}, description = "What the lock is wanted for (shown to other sessions)")
        private String purpose;

        @CommandLine.Parameters(arity = "1..*", paramLabel = "COMMAND", description = "Command and its arguments")
        private List<String> command;

        @Override
        public Integer call() throws Exception {
            Path wd = parent != null ? parent.resolveWorkDir()
                    : Paths.get(System.getProperty("user.dir"));
            CoordinationStateManager mgr = CoordinationStateManager.forCli(wd);
            CoordinationLockManager locks = mgr.namedLocks();
            long pid = ProcessHandle.current().pid();
            String owner = CoordinationLockManager.PROCESS_OWNER_PREFIX + pid + "-" + System.currentTimeMillis();
            String label = "command line (pid " + pid + ")";
            String wanted = purpose != null && !purpose.isBlank() ? purpose : String.join(" ", command);
            // Started under the lock's holder (a session, or a script holding it): run under that lock.
            List<Long> lineage = lineage(ProcessHandle.current());
            Thread releaseOnExit = new Thread(() -> {
                try {
                    locks.release(name, owner);
                } catch (Exception ignored) {
                    // The lock is reclaimed once this process is seen gone.
                }
            }, "lock-run-release");
            Runtime.getRuntime().addShutdownHook(releaseOnExit);
            try {
                CoordinationLockManager.Acquire taken = locks.acquireFor(name, owner, lineage, label, wanted);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(0, waitSeconds));
                while (!taken.held()) {
                    if (System.nanoTime() >= deadline) {
                        locks.release(name, owner);
                        System.err.println("Lock '" + name + "' is held by " + taken.lock().getHolder().display()
                                + " since " + taken.lock().getHolder().getSince() + "; not run.");
                        return BUSY_EXIT_CODE;
                    }
                    Thread.sleep(1000);
                    locks.maintain(owner);
                    taken = locks.acquireFor(name, owner, lineage, label, wanted);
                }
                return new ProcessBuilder(command).directory(wd.toFile()).inheritIO().start().waitFor();
            } finally {
                locks.release(name, owner);
                try {
                    Runtime.getRuntime().removeShutdownHook(releaseOnExit);
                } catch (IllegalStateException exiting) {
                    // The JVM is already shutting down; the hook finds nothing left to release.
                }
                mgr.shutdown();
            }
        }
    }

    /**
     * Holds a named lock for the script that calls it, until that script exits: what a
     * script uses where it would have opened a descriptor and called {@code flock} on it.
     * Nothing stays running and nothing has to be released. A script started by the holder
     * (a session that took the lock, or another script holding it) runs under that lock.
     */
    @Command(name = "lock-hold",
            description = "Hold a named coordinator lock for the calling script until that script exits",
            mixinStandardHelpOptions = true)
    static class LockHoldCmd implements Callable<Integer> {

        @CommandLine.ParentCommand
        private EditCoordinatorCommand parent;

        @Option(names = {"--name"}, required = true, description = "Lock name")
        private String name;

        @Option(names = {"--wait"}, description = "Seconds to wait in the queue (default 0: fail at once when held)")
        private long waitSeconds;

        @Option(names = {"--purpose"}, description = "What the lock is wanted for (shown to other sessions)")
        private String purpose;

        @Option(names = {"--pid"},
                description = "Process to hold the lock for (default: the process that ran this command)")
        private Long pid;

        @Override
        public Integer call() throws Exception {
            Path wd = parent != null ? parent.resolveWorkDir()
                    : Paths.get(System.getProperty("user.dir"));
            ProcessHandle script = (pid != null ? ProcessHandle.of(pid) : ProcessHandle.current().parent())
                    .filter(ProcessHandle::isAlive).orElse(null);
            if (script == null) {
                System.err.println("Lock '" + name + "': there is no live process to hold it for"
                        + (pid != null ? " (pid " + pid + ")" : "") + ".");
                return 2;
            }
            CoordinationStateManager mgr = CoordinationStateManager.forCli(wd);
            try {
                CoordinationLockManager locks = mgr.namedLocks();
                String owner = processOwner(script);
                String label = "script (pid " + script.pid() + ")";
                String wanted = purpose != null && !purpose.isBlank() ? purpose
                        : script.info().commandLine().orElse(null);
                List<Long> lineage = lineage(script);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(0, waitSeconds));
                // A busy coordinator guard (other managers polling the same files) is not an
                // answer about the lock: nothing was read or changed, so a caller that is
                // waiting anyway asks again instead of exiting 1 and dropping out of the queue.
                CoordinationLockManager.Acquire taken = acquireOrBusy(locks, owner, lineage, label, wanted);
                while (taken == null || !taken.held()) {
                    if (System.nanoTime() >= deadline) {
                        try {
                            locks.release(name, owner);
                        } catch (CoordinationLockManager.CoordinatorBusyException busy) {
                            // The waiter entry is bound to the script's process and settles when it exits.
                        }
                        System.err.println(taken == null
                                ? "Lock '" + name + "': the coordinator stayed busy until the wait ended; not taken."
                                : "Lock '" + name + "' is held by " + taken.lock().getHolder().display()
                                        + " since " + taken.lock().getHolder().getSince() + "; not taken.");
                        return LockRunCmd.BUSY_EXIT_CODE;
                    }
                    Thread.sleep(1000);
                    CoordinationLockManager.Acquire next = acquireOrBusy(locks, owner, lineage, label, wanted);
                    if (next != null) taken = next;
                }
                // On stderr: the calling script's own output may be read by its caller.
                System.err.println(taken.outcome() == CoordinationLockManager.Outcome.COVERED
                        ? "Lock '" + name + "': pid " + script.pid() + " runs under its holder, "
                                + taken.lock().getHolder().display() + "."
                        : "Lock '" + name + "' is held for pid " + script.pid() + " until it exits.");
                return 0;
            } finally {
                mgr.shutdown();
            }
        }

        /** One acquire attempt; null when the coordinator guard stayed busy (state unchanged). */
        private CoordinationLockManager.Acquire acquireOrBusy(CoordinationLockManager locks, String owner,
                List<Long> lineage, String label, String wanted) throws IOException {
            try {
                return locks.acquireFor(name, owner, lineage, label, wanted);
            } catch (CoordinationLockManager.CoordinatorBusyException busy) {
                return null;
            }
        }
    }

    /** {@code start} and its ancestors, nearest first: what a process was started under. */
    static List<Long> lineage(ProcessHandle start) {
        List<Long> pids = new ArrayList<>();
        Optional<ProcessHandle> next = Optional.of(start);
        while (next.isPresent() && pids.size() < 64) {
            pids.add(next.get().pid());
            next = next.get().parent();
        }
        return pids;
    }

    /** One owner per process: the start time tells it from a later process given the same pid. */
    static String processOwner(ProcessHandle process) {
        return CoordinationLockManager.PROCESS_OWNER_PREFIX + process.pid() + "-"
                + process.info().startInstant().map(Instant::toEpochMilli).orElse(0L);
    }

    @Command(name = "unlock", description = "Take a named lock from its holder and pass it to the first waiter",
            mixinStandardHelpOptions = true)
    static class UnlockCmd implements Callable<Integer> {

        @CommandLine.ParentCommand
        private EditCoordinatorCommand parent;

        @Option(names = {"--name"}, required = true, description = "Lock name")
        private String name;

        @Option(names = {"--reason"}, required = true, description = "Why; sent to the holder it is taken from")
        private String reason;

        @Override
        public Integer call() throws Exception {
            Path wd = parent != null ? parent.resolveWorkDir()
                    : Paths.get(System.getProperty("user.dir"));
            CoordinationStateManager mgr = CoordinationStateManager.forCli(wd);
            try {
                CoordinationLockManager.Release result =
                        mgr.namedLocks().forceRelease(name, "the user (command line)", reason);
                System.out.println("Lock '" + name + "': " + result.detail() + ".");
                return result.changed() ? 0 : 1;
            } finally {
                mgr.shutdown();
            }
        }
    }

    // ── Shared utilities ──────────────────────────────────────────────────

    private static ObjectMapper jsonMapper() {
        return JsonUtils.standardMapper();
    }

    private static String formatAge(Instant since) {
        Duration d = Duration.between(since, Instant.now());
        long totalSeconds = d.getSeconds();
        if (totalSeconds < 60) return totalSeconds + "s";
        long minutes = totalSeconds / 60;
        long seconds = totalSeconds % 60;
        if (minutes < 60) return minutes + "m" + seconds + "s";
        long hours = minutes / 60;
        minutes = minutes % 60;
        return hours + "h" + minutes + "m";
    }

}
