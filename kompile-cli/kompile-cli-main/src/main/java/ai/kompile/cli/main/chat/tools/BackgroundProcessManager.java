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

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.main.chat.render.ChatDisplayBlock;
import ai.kompile.cli.main.chat.render.SubagentTranscript;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.activity.ActivityIdentity;
import ai.kompile.cli.main.chat.activity.ActivityRecorder;
import ai.kompile.cli.main.chat.activity.ConversationActivityService;
import ai.kompile.cli.main.chat.activity.ProcessTimelineRecorder;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tracks and manages background processes launched by the chat agent.
 * Provides launching, output capture, status tracking, and kill operations.
 *
 * Output is captured to files under:
 * <ul>
 *   <li>{@code <project>/.kompile/process-output/<session-id>/} when a project .kompile
 *       directory is found in the working directory ancestry, and</li>
 *   <li>{@code ~/.kompile/process-output/<session-id>/} as fallback.</li>
 * </ul>
 * Process entries are tracked in memory and can be listed, queried, and cleaned up.
 */
public class BackgroundProcessManager implements AutoCloseable {

    /**
     * Callback invoked when a tracked background process exits.
     */
    @FunctionalInterface
    public interface ExitCallback {
        void onProcessExit(ProcessEntry entry);
    }

    /** Bounded metadata only: never commands, descriptions, environment, or output. */
    public record LifecycleEvent(LifecycleTransition transition, String id, ProcessKind kind,
                                 ProcessState state, Instant startTime, Instant endTime,
                                 Integer exitCode, Path logReference, boolean restored,
                                 Instant observedAt) {
        public LifecycleEvent {
            id = id == null ? "" : id.replaceAll("[\\p{Cntrl}]", " ").strip();
            if (id.length() > 240) id = id.substring(0, 240);
            if (logReference != null && logReference.toString().length() > 1_024) logReference = null;
        }
    }

    public enum LifecycleTransition {
        STARTED, RETAINED, TERMINAL, OUTCOME_UNKNOWN, CANCEL_REQUESTED, CANCEL_REFUSED
    }

    @FunctionalInterface
    public interface LifecycleListener {
        void onLifecycleEvent(LifecycleEvent event);
    }

    /** One-shot configuration that wakes the chat agent when a process exits. */
    public record ProcessMonitor(String processId, String message, Instant createdAt) {
        public ProcessMonitor {
            message = message == null ? "" : message.strip();
            createdAt = createdAt == null ? Instant.now() : createdAt;
        }
    }

    /** Callback invoked only when a process with an explicit monitor exits. */
    @FunctionalInterface
    public interface MonitorCallback {
        void onMonitoredProcessExit(ProcessEntry entry, ProcessMonitor monitor);
    }

    /**
     * Callback invoked for every output line as it is captured. The callback runs on
     * the process I/O thread, after the line has been flushed to the durable log.
     */
    @FunctionalInterface
    public interface OutputCallback {
        void onProcessOutput(ProcessEntry entry, String line);
    }

    /**
     * State of a tracked process.
     */
    public enum ProcessState {
        RUNNING, COMPLETED, FAILED, KILLED
    }

    /**
     * Category of tracked work. COMMAND entries are real launched OS subprocesses;
     * JUDGE and ENFORCER entries can be lightweight watcher registrations backed
     * by another component's lifecycle; SHARED entries mirror processes owned by
     * another session (published through coordination state, e.g. the MCP process
     * tool) and are refreshed by {@code SharedProcessMirror}; MCP entries hold the
     * session's MCP tool-bridge log (written with {@link #appendVirtualOutput}) so
     * it is browsable as process output instead of printing into the transcript.
     */
    public enum ProcessKind {
        COMMAND,
        JUDGE,
        ENFORCER,
        SHARED,
        MCP;

        public String label() { return name().toLowerCase(Locale.ROOT); }
    }

    /**
     * Information about a tracked process.
     */
    public static class ProcessEntry {
        private final String id;
        private final String command;
        private final long pid;
        private final Instant startTime;
        private volatile Instant endTime;
        private volatile Integer exitCode;
        private volatile ProcessState state;
        private volatile Path outputFile;
        private volatile String description;
        private final Process process;
        private final ProcessKind kind;
        private volatile Map<String, String> metadata;
        private volatile SubagentTranscript transcript;
        /** Last observed size of a shared mirror's owner log; drives live refresh. */
        private volatile long sharedOutputSize = -1L;
        private final AtomicBoolean exitNotified = new AtomicBoolean(false);
        /** Only the owning real command observes tests; virtual/shared mirrors never recapture them. */
        private TestMilestoneCapture testCapture;
        private final AtomicBoolean killRequested = new AtomicBoolean(false);
        private final AtomicBoolean timelineTerminalNotified = new AtomicBoolean(false);
        private final AtomicBoolean timelineUnknownNotified = new AtomicBoolean(false);
        /** Actual waitFor result, distinct from the legacy KILLED sentinel (-1). */
        private volatile Integer observedExitCode;
        private volatile Instant observedExitTime;
        private final AtomicBoolean timelineExitWatchArmed = new AtomicBoolean(false);
        /** Stops the work a virtual entry stands for; null when its owner cannot stop it. */
        private volatile Runnable stopHandler;
        /**
         * Asks the owning session to stop what a SHARED mirror stands for; null when this
         * session may not (the work was not launched on its behalf). See {@link #setSharedCanceller}.
         */
        private volatile Predicate<ProcessEntry> sharedCanceller;
        /** Restored from the session's process history: an earlier run of the session launched it. */
        private volatile boolean fromHistory;
        /** OS start time of {@link #pid}; tells the recorded process from a later one reusing the PID. */
        private volatile Instant osStart;
        /**
         * A virtual entry's log was created empty to reserve its id and nothing has been written to
         * it yet; closing the manager removes such a log. Changed under the entry's monitor.
         */
        private volatile boolean unwrittenReservation;
        /** This command's user-wide lease; null when it could not be recorded. See {@link ProcessLeaseRegistry}. */
        private volatile ProcessLeaseRegistry.Lease lease;
        /** Idle tracking: written only by the output thread and the watchdog thread. */
        private volatile long lastOutputNanos;
        private volatile long lastActivityNanos = System.nanoTime();
        private volatile long lastIdleCheckNanos;
        private volatile long lastTreeCpuNanos;

        ProcessEntry(String id, String command, long pid, Instant startTime,
                     Path outputFile, String description, Process process,
                     ProcessKind kind, Map<String, String> metadata) {
            this.id = id;
            this.command = command;
            this.pid = pid;
            this.startTime = startTime;
            this.endTime = null;
            this.exitCode = null;
            this.state = ProcessState.RUNNING;
            this.outputFile = outputFile;
            this.description = description;
            this.process = process;
            this.kind = kind != null ? kind : ProcessKind.COMMAND;
            this.metadata = metadata != null ? Map.copyOf(metadata) : Map.of();
        }

        public String getId() { return id; }
        public String getCommand() { return command; }
        public long getPid() { return pid; }
        public Instant getStartTime() { return startTime; }
        public Instant getEndTime() { return endTime; }
        public Integer getExitCode() { return exitCode; }
        public ProcessState getState() { return state; }
        public Path getOutputFile() { return outputFile; }
        public String getDescription() { return description; }
        public ProcessKind getKind() { return kind; }
        public Map<String, String> getMetadata() { return metadata; }
        /** Why the process watchdog stopped this process, or null when it did not. */
        public String getTerminationReason() { return metadata.get(TERMINATION_REASON); }
        /** Exempt from idle reaping (a dev server, a watcher); memory-pressure kills still apply. */
        public boolean isKeepAlive() { return "true".equals(metadata.get(KEEP_ALIVE)); }
        /** Whether the command runs a test suite, which {@code testTimeoutMinutes} limits. */
        public boolean isTestRun() { return "true".equals(metadata.get(TEST_RUN)); }
        /** Child presentation is read only by its explicitly opened browser view. */
        public synchronized List<ChatDisplayBlock> transcriptBlocks(TerminalRenderer renderer) {
            // MCP children live in another JVM. Load only an explicitly opened view,
            // and render raw typed parts with this chat's renderer, never the owner's ANSI.
            String file = metadata.get("transcript_file");
            String revision = metadata.get("transcript_revision");
            String snapshot = file == null || revision == null ? null : file + ":" + revision;
            if (snapshot != null && (kind == ProcessKind.SHARED || transcript == null || fromHistory)
                    && !snapshot.equals(loadedTranscriptSnapshot)) {
                try {
                    transcript = SubagentTranscript.readSnapshot(Path.of(file));
                    loadedTranscriptSnapshot = snapshot;
                } catch (IOException | RuntimeException ignored) {
                    // Keep the last good frame (or the legacy log) on a missing/invalid sidecar.
                }
            }
            SubagentTranscript current = transcript;
            return current == null ? List.of() : current.blocks(renderer);
        }
        private String loadedTranscriptSnapshot;
        public boolean isVirtual() { return process == null; }

        /**
         * Duration from start to end (or to now if still running).
         */
        public Duration getDuration() {
            Instant end = endTime != null ? endTime : Instant.now();
            return Duration.between(startTime, end);
        }

        /**
         * Whether the process is still running.
         */
        public boolean isRunning() {
            return state == ProcessState.RUNNING;
        }

        /**
         * Whether killing this entry stops what it stands for: an owned process, a
         * virtual entry registered with a stop handler, or a process an earlier run of
         * the session launched. A shared mirror is killable when its owner can be asked
         * to stop it (work launched on this session's behalf).
         */
        public boolean isKillable() {
            if (!isRunning()) return false;
            if (kind == ProcessKind.SHARED) return sharedCanceller != null;
            return process != null || stopHandler != null || (fromHistory && pid > 0);
        }
    }

    private static final boolean IS_UNIX =
            !System.getProperty("os.name", "").toLowerCase().startsWith("win");

    /** How long a killed process's descendants get after SIGTERM before SIGKILL, as the process itself does. */
    private static final long DESCENDANT_GRACE_MILLIS = 500;

    /** Metadata key: why the process watchdog stopped a process (memory pressure, idle, orphaned). */
    public static final String TERMINATION_REASON = "terminationReason";
    /** Metadata key: {@code "true"} exempts a command from idle reaping. */
    public static final String KEEP_ALIVE = "keepAlive";
    /** Metadata key: the launching agent's own wall-clock limit in minutes (process launch timeout_minutes). */
    public static final String TIMEOUT_MINUTES = "timeoutMinutes";
    /** Metadata key: {@code "true"} when the command runs a test suite. */
    public static final String TEST_RUN = "testRun";
    /** How often the watchdog reaps orphans, idle commands and commands past their runtime limit. */
    private static final long MAINTENANCE_INTERVAL_SECONDS = 60;
    /**
     * A tree using less than this share of one core between two idle checks counts as inactive:
     * a stuck JVM still spends a little CPU on GC and safepoints, so "zero" would never hold.
     */
    private static final double IDLE_CPU_FRACTION = 0.01;

    /** How many ids {@link #reserveId} tries before it gives up. */
    private static final int MAX_ID_ATTEMPTS = 64;

    /** A log file named by {@link #nextId}, e.g. {@code proc-007.log}; group 1 is the number. */
    private static final Pattern ID_LOG_FILE = Pattern.compile("^[a-z]+-([0-9]{1,9})\\.log$");

    /**
     * The session's process history, kept beside its logs once a run calls
     * {@link #enableSessionHistory}: the commands the session launched, so a later run
     * of it (the web chat starts one per message) lists them and reads their logs.
     */
    static final String HISTORY_FILE = "processes.json";
    private static final int HISTORY_LIMIT = 200;
    /** An id {@link #nextId} produced; group 1 is the number. */
    private static final Pattern HISTORY_ID = Pattern.compile("^[a-z]+-([0-9]{1,9})$");
    private static final Pattern SAFE_SESSION_ID = Pattern.compile("[A-Za-z0-9._-]{1,160}");
    /** How far apart two readings of one process's OS start time may be. */
    private static final Duration START_TOLERANCE = Duration.ofSeconds(1);
    static final String OUTLIVED_NOTE = "exit status unknown: it outlived the run that launched it";
    private static final ObjectMapper HISTORY_JSON = JsonUtils.standardMapper();

    private final String sessionId;
    private final Path outputDir;
    private final Map<String, ProcessEntry> processes = new ConcurrentHashMap<>();
    private final Map<String, ProcessMonitor> monitors = new ConcurrentHashMap<>();
    private final AtomicInteger counter = new AtomicInteger(0);
    private final ExecutorService ioExecutor;
    private volatile ExitCallback exitCallback;
    private final Thread shutdownHook;
    private volatile boolean historyEnabled;
    /** Set once {@link #close()} has drained; a closed manager writes no more virtual output. */
    private volatile boolean closed;
    /**
     * Set when {@link #close()} or the shutdown hook begins, under {@link #launchLock}. A launch
     * holds that lock until its process is registered, so shutdown either kills it or refuses it.
     */
    private boolean stopping;
    private final Object launchLock = new Object();
    private final Object historyLock = new Object();
    private final Object timelineLock = new Object();
    private LifecycleListener timelineListener;
    private ActivityIdentity timelineIdentity;

    /** Bind once per manager/run, before launches; retain until its last process exits.
     * Late binding records at most HISTORY_LIMIT retained snapshots, never fresh starts.
     * Closing the returned binding only detaches observation; it never stops work.
     */
    public AutoCloseable bindTimeline(ActivityIdentity identity, ActivityRecorder recorder) {
        return bindTimeline(identity, new ProcessTimelineRecorder(identity, recorder, outputDir));
    }

    public AutoCloseable bindTimeline(ActivityIdentity identity, ConversationActivityService service) {
        return bindTimeline(identity, new ProcessTimelineRecorder(identity, service, outputDir));
    }

    private AutoCloseable bindTimeline(ActivityIdentity identity, LifecycleListener listener) {
        Objects.requireNonNull(identity, "identity");
        if (!sessionId.equals(identity.conversationId()) || identity.runId().isBlank()) {
            throw new IllegalArgumentException("Timeline requires this manager's stable session and explicit runId");
        }
        synchronized (timelineLock) {
            if (timelineListener != null) throw new IllegalStateException("Timeline already bound");
            if (timelineIdentity != null && !timelineIdentity.equals(identity)) {
                throw new IllegalStateException("A manager's process timeline cannot change run identity");
            }
            timelineIdentity = identity;
            timelineListener = listener;
            processes.values().stream().sorted(Comparator.comparing(ProcessEntry::getStartTime)
                    .reversed()).limit(HISTORY_LIMIT)
                    .forEach(entry -> fireLifecycle(entry, LifecycleTransition.RETAINED));
        }
        return () -> {
            synchronized (timelineLock) {
                if (timelineListener == listener) timelineListener = null;
            }
        };
    }

    private boolean retainEntry(ProcessEntry entry) {
        synchronized (timelineLock) {
            if (processes.putIfAbsent(entry.id, entry) != null) return false;
            fireLifecycle(entry, LifecycleTransition.RETAINED);
            return true;
        }
    }

    private void fireLifecycle(ProcessEntry entry, LifecycleTransition transition) {
        synchronized (timelineLock) {
            if (timelineListener == null) return;
            if (entry.kind == ProcessKind.SHARED && !sharedBelongsToTimeline(entry)) return;
            Integer code = entry.process != null ? entry.observedExitCode : entry.exitCode;
            if (code != null && code == -1 && entry.process == null) code = null;
            ProcessState state = entry.state;
            Instant end = entry.endTime;
            if (transition == LifecycleTransition.TERMINAL && entry.process != null && code != null) {
                state = entry.killRequested.get() ? ProcessState.KILLED
                        : code == 0 ? ProcessState.COMPLETED : ProcessState.FAILED;
                if (entry.observedExitTime != null) end = entry.observedExitTime;
            }
            LifecycleEvent event = new LifecycleEvent(transition, entry.id, entry.kind, state,
                    entry.startTime, end, code, entry.outputFile, entry.fromHistory, Instant.now());
            try {
                timelineListener.onLifecycleEvent(event);
            } catch (RuntimeException ignored) {
                // Observation cannot alter process control or completion delivery.
            }
        }
    }

    /**
     * A mirrored entry joins this chat's timeline only when its owner launched it for this
     * chat; other sessions' work in the same project stays in the process browser.
     */
    private boolean sharedBelongsToTimeline(ProcessEntry entry) {
        if (timelineIdentity == null) return true;
        String parent = entry.metadata == null ? null : entry.metadata.get("parentSessionId");
        return parent != null && parent.equals(timelineIdentity.conversationId());
    }

    private void fireTimelineTerminal(ProcessEntry entry) {
        synchronized (timelineLock) {
            if (timelineIdentity == null) return;
            observeTimelineTerminal(entry);
        }
    }

    private void observeTimelineTerminal(ProcessEntry entry) {
        // Shutdown may publish the legacy exit callback before the capture owner drains.
        // A dead owned process still has an actual exitValue; a live/interrupted one does not.
        if (entry.process != null && entry.observedExitCode == null) {
            try {
                entry.observedExitCode = entry.process.exitValue();
                if (entry.observedExitTime == null) entry.observedExitTime = Instant.now();
            } catch (IllegalThreadStateException ignored) {
                // Cancellation intent is not proof that the OS process has exited.
            }
        }
        // A mirror's outcome is known once its owner published an exit code.
        boolean known = entry.process != null ? entry.observedExitCode != null
                : !entry.fromHistory && (entry.kind != ProcessKind.SHARED
                        || (entry.exitCode != null && entry.exitCode != -1));
        AtomicBoolean notified = known ? entry.timelineTerminalNotified : entry.timelineUnknownNotified;
        if (notified.compareAndSet(false, true)) {
            fireLifecycle(entry, known ? LifecycleTransition.TERMINAL : LifecycleTransition.OUTCOME_UNKNOWN);
        }
        // An interrupted/failed log capture must not fabricate an OS exit or lose its
        // eventual outcome. One metadata-only exit observation; no polling/output scans.
        if (!known && entry.process != null && entry.timelineExitWatchArmed.compareAndSet(false, true)) {
            entry.process.onExit().thenRun(() -> fireTimelineTerminal(entry));
        }
    }
    private final SystemPressureMonitor pressureMonitor;
    private final ProcessLeaseRegistry leases;
    private final Path pressureRoot;
    private final java.util.concurrent.CopyOnWriteArrayList<Consumer<String>> watchdogNoticeListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Object maintenanceLock = new Object();
    private ScheduledExecutorService maintenance;
    /** The settings and ranked candidates of the latest pressure poll, read by its kill callback. */
    private volatile SystemPressureConfig.Settings watchdogSettings;
    private volatile Map<String, ProcessLeaseRegistry.Candidate> pressureCandidates = Map.of();
    /** The history last read or written, so an unchanged list is not rewritten. */
    private String lastHistory;

    // General state-change listeners (fired on launch, output, exit, kill)
    private final List<Runnable> changeListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    // Output listeners are separate from state listeners so callers can redraw the
    // currently viewed process without treating every output line as a lifecycle change.
    private final List<OutputCallback> outputListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.concurrent.CopyOnWriteArrayList<ExitCallback> exitListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.concurrent.CopyOnWriteArrayList<MonitorCallback> monitorListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Default retention for completed process entries (1 hour).
     */
    private static final Duration DEFAULT_RETENTION = Duration.ofHours(1);

    /**
     * Upper bound on how long {@link #close()} waits for an in-flight natural-exit
     * publication (a capture thread already past its read loop, finishing up in
     * {@code captureOutputAndWait}) to drain before forcing the I/O executor down.
     */
    private static final long CLOSE_DRAIN_MILLIS = 1000L;

    public BackgroundProcessManager(String sessionId) {
        this(sessionId, null);
    }

    /**
     * Create a manager with an optional working directory for log resolution.
     */
    public BackgroundProcessManager(String sessionId, Path workingDirectory) {
        this(sessionId, workingDirectory, ProcessLeaseRegistry.defaultRegistry());
    }

    BackgroundProcessManager(String sessionId, Path workingDirectory, ProcessLeaseRegistry leases) {
        this.sessionId = sessionId;
        this.leases = leases;
        this.outputDir = locateOutputRoot(workingDirectory)
                .resolve("process-output")
                .resolve(sessionId);
        // A session can outlive its manager: the web chat starts one per run and a
        // resumed session starts a fresh one. Numbering continues after the ids the
        // session's logs already use, so a launch never truncates an earlier log.
        this.counter.set(highestUsedIdNumber(outputDir));
        this.ioExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "bg-proc-io");
            t.setDaemon(true);
            return t;
        });

        this.pressureRoot = workingDirectory != null ? workingDirectory : Path.of(System.getProperty("user.dir"));
        this.pressureMonitor = SystemPressureMonitor.create(pressureRoot, this::pressureTargets, this::killForPressure);
        // A session that died without its shutdown hooks left its commands running: reap them now.
        ioExecutor.submit(this::reapOrphans);

        // Register shutdown hook to kill all running processes
        this.shutdownHook = new Thread(() -> {
            stopLaunching();
            pressureMonitor.close();
            stopMaintenance();
            killAllRunning();
            releaseEndedLeases();
            discardUnwrittenReservations();
            ioExecutor.shutdownNow();
        }, "bg-proc-manager-shutdown-" + sessionId);
        Runtime.getRuntime().addShutdownHook(this.shutdownHook);
    }

    /**
     * Resolve where process-output logs should be rooted.
     * Uses the nearest ancestor's {@code .kompile} directory when available,
     * with fallback to {@code ~/.kompile}.
     */
    public static Path locateOutputRoot(Path workingDirectory) {
        Path current = workingDirectory != null
                ? workingDirectory.toAbsolutePath().normalize()
                : Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();

        while (current != null) {
            Path candidate = current.resolve(".kompile");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        return KompileHome.homeDirectory().toPath();
    }

    /**
     * Highest id number among the process logs in {@code dir}; 0 when there are none
     * or the directory cannot be listed.
     */
    static int highestUsedIdNumber(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return 0;
        }
        int highest = 0;
        try (DirectoryStream<Path> logs = Files.newDirectoryStream(dir, "*.log")) {
            for (Path log : logs) {
                Matcher matcher = ID_LOG_FILE.matcher(log.getFileName().toString());
                if (matcher.matches()) {
                    highest = Math.max(highest, Integer.parseInt(matcher.group(1)));
                }
            }
        } catch (IOException | DirectoryIteratorException e) {
            // Unlistable: number from 1, as a fresh session does.
        }
        return highest;
    }

    /**
     * Whether {@code sessionId} can name a session's log directory. The constructor
     * resolves it as a path segment, so an id that arrives from outside this process
     * must pass this check first.
     */
    public static boolean isSafeSessionId(String sessionId) {
        return sessionId != null && SAFE_SESSION_ID.matcher(sessionId).matches()
                && !sessionId.equals(".") && !sessionId.equals("..");
    }

    /** Whether process {@code pid} that started at {@code start} still runs (never a later reuse of the pid). */
    public static boolean isProcessAlive(long pid, Instant start) {
        return ProcessLeaseRegistry.matching(pid, start).isPresent();
    }

    /**
     * Restore the session's process history (see {@link #restoreSessionHistory}) and keep
     * it current from now on: every change rewrites it and {@link #close} records the
     * final states.
     *
     * @return number of entries restored
     */
    public int enableSessionHistory() {
        int restored = restoreSessionHistory();
        historyEnabled = true;
        return restored;
    }

    /**
     * Load the processes earlier runs of this session recorded, writing nothing. They
     * list and tail like this run's own. A recorded RUNNING process stays RUNNING, and
     * killable, only while the same OS process (PID and start time) is alive; otherwise
     * it reads as KILLED with an unknown exit status.
     *
     * @return number of entries restored
     */
    public int restoreSessionHistory() {
        String text;
        JsonNode records;
        try {
            Path file = outputDir.resolve(HISTORY_FILE);
            if (!Files.isRegularFile(file)) {
                return 0;
            }
            text = Files.readString(file);
            records = HISTORY_JSON.readTree(text).path("processes");
        } catch (IOException | RuntimeException e) {
            // An unreadable history leaves this run with its own processes only.
            return 0;
        }
        synchronized (historyLock) {
            lastHistory = text;
        }
        int restored = 0;
        int highest = 0;
        for (JsonNode record : records) {
            ProcessEntry entry = fromHistoryRecord(record);
            if (entry != null && retainEntry(entry)) {
                Matcher matcher = HISTORY_ID.matcher(entry.id);
                if (matcher.matches()) {
                    highest = Math.max(highest, Integer.parseInt(matcher.group(1)));
                }
                restored++;
            }
        }
        counter.accumulateAndGet(highest, Math::max);
        return restored;
    }

    /** One recorded process as a restored entry; null when the record is unusable. */
    private ProcessEntry fromHistoryRecord(JsonNode record) {
        String id = record.path("id").asText("");
        Instant start = historyInstant(record.path("startTime"));
        ProcessState state = historyState(record.path("state").asText(""));
        if (!HISTORY_ID.matcher(id).matches() || start == null || state == null) {
            return null;
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        record.path("metadata").fields().forEachRemaining(field -> {
            if (field.getValue().isTextual()) {
                metadata.put(field.getKey(), field.getValue().asText());
            }
        });
        long pid = record.path("pid").asLong(-1L);
        Path log = outputDir.resolve(id + ".log");
        JsonNode description = record.path("description");
        ProcessEntry entry = new ProcessEntry(id, record.path("command").asText(""), pid, start, log,
                description.isTextual() ? description.asText() : null, null, ProcessKind.COMMAND, metadata);
        entry.fromHistory = true;
        entry.osStart = historyInstant(record.path("osStart"));
        if (state != ProcessState.RUNNING) {
            Instant end = historyInstant(record.path("endTime"));
            entry.state = state;
            entry.exitCode = record.path("exitCode").isInt() ? record.path("exitCode").intValue() : null;
            entry.endTime = end != null ? end : start;
        } else if (recordedProcess(pid, entry.osStart) == null) {
            markOutlived(entry);
        }
        return entry;
    }

    private static Instant historyInstant(JsonNode node) {
        if (!node.isTextual()) {
            return null;
        }
        try {
            return Instant.parse(node.asText());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static ProcessState historyState(String name) {
        try {
            return ProcessState.valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The live OS process a record names. The start time must match too, so a PID the
     * system has since handed to another process never does.
     */
    private static ProcessHandle recordedProcess(long pid, Instant osStart) {
        if (pid <= 0 || osStart == null) {
            return null;
        }
        return ProcessHandle.of(pid)
                .filter(ProcessHandle::isAlive)
                .filter(handle -> handle.info().startInstant()
                        .map(start -> Duration.between(start, osStart).abs().compareTo(START_TOLERANCE) <= 0)
                        .orElse(false))
                .orElse(null);
    }

    /**
     * Close out a recorded RUNNING process that is gone. The run that launched it ended
     * first, so nothing recorded how it ended; its last output bounds when.
     */
    private static void markOutlived(ProcessEntry entry) {
        Instant end = entry.startTime;
        try {
            Instant modified = Files.getLastModifiedTime(entry.outputFile).toInstant();
            if (modified.isAfter(end)) {
                end = modified;
            }
        } catch (IOException | RuntimeException e) {
            // No log: the start time is the only bound.
        }
        Map<String, String> metadata = new LinkedHashMap<>(entry.metadata);
        metadata.put("note", OUTLIVED_NOTE);
        entry.metadata = Map.copyOf(metadata);
        entry.state = ProcessState.KILLED;
        entry.exitCode = null;
        entry.endTime = end;
    }

    /**
     * Rewrite the session's process history if it changed: this run's commands and the
     * entries restored from earlier runs, the newest {@value #HISTORY_LIMIT}. It is written
     * beside the file and moved over it, so a reader never sees a partial list.
     */
    private void persistHistory() {
        if (!historyEnabled) {
            return;
        }
        synchronized (historyLock) {
            List<ProcessEntry> recorded = new ArrayList<>();
            for (ProcessEntry entry : processes.values()) {
                if (entry.fromHistory || (entry.process != null && entry.kind == ProcessKind.COMMAND)) {
                    recorded.add(entry);
                }
            }
            recorded.sort(Comparator.comparing(ProcessEntry::getStartTime).thenComparing(ProcessEntry::getId));
            if (recorded.size() > HISTORY_LIMIT) {
                recorded = recorded.subList(recorded.size() - HISTORY_LIMIT, recorded.size());
            }
            Path file = outputDir.resolve(HISTORY_FILE);
            if (recorded.isEmpty() && lastHistory == null && !Files.exists(file)) {
                return;
            }
            ObjectNode root = HISTORY_JSON.createObjectNode();
            root.put("version", 1);
            ArrayNode list = root.putArray("processes");
            for (ProcessEntry entry : recorded) {
                ObjectNode record = list.addObject();
                record.put("id", entry.id);
                record.put("command", entry.command);
                String description = entry.description;
                if (description != null) record.put("description", description);
                record.put("pid", entry.pid);
                record.put("state", entry.state.name());
                record.put("startTime", entry.startTime.toString());
                Instant end = entry.endTime;
                if (end != null) record.put("endTime", end.toString());
                Integer exit = entry.exitCode;
                if (exit != null) record.put("exitCode", exit.intValue());
                Instant osStart = entry.osStart;
                if (osStart != null) record.put("osStart", osStart.toString());
                if (!entry.metadata.isEmpty()) {
                    ObjectNode metadata = record.putObject("metadata");
                    new TreeMap<>(entry.metadata).forEach(metadata::put);
                }
            }
            try {
                String json = HISTORY_JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root);
                if (json.equals(lastHistory)) {
                    return;
                }
                Files.createDirectories(outputDir);
                Path temp = Files.createTempFile(outputDir, "." + HISTORY_FILE + ".", ".tmp");
                try {
                    Files.writeString(temp, json);
                    try {
                        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(temp);
                }
                lastHistory = json;
            } catch (IOException e) {
                // The history serves later runs; this run's processes are unaffected.
            }
        }
    }

    /**
     * Set a callback invoked when any tracked process exits.
     */
    public void setExitCallback(ExitCallback callback) {
        this.exitCallback = callback;
    }

    public void addExitListener(ExitCallback listener) {
        if (listener != null) exitListeners.addIfAbsent(listener);
    }

    public void removeExitListener(ExitCallback listener) {
        exitListeners.remove(listener);
    }

    public void addMonitorListener(MonitorCallback listener) {
        if (listener != null) monitorListeners.addIfAbsent(listener);
    }

    public void removeMonitorListener(MonitorCallback listener) {
        monitorListeners.remove(listener);
    }

    /**
     * Create or replace a one-shot completion monitor for a running local command
     * or a running shared mirror of another pool session's process. The entry lock
     * closes the race between registration and terminal-state publication.
     */
    public ProcessMonitor monitor(String processId, String message) {
        ProcessEntry entry = processes.get(processId);
        if (entry == null) return null;
        ProcessMonitor monitor;
        synchronized (entry) {
            boolean monitorableKind = entry.getKind() == ProcessKind.COMMAND
                    || entry.getKind() == ProcessKind.SHARED;
            // A virtual COMMAND row (judge/enforcer watcher, history entry) has no
            // local lifecycle to observe; a mirror does, through its owner's publications.
            boolean virtualCommand = entry.getKind() == ProcessKind.COMMAND && entry.isVirtual();
            if (!entry.isRunning() || !monitorableKind || virtualCommand) {
                return null;
            }
            monitor = new ProcessMonitor(entry.getId(), message, Instant.now());
            monitors.put(entry.getId(), monitor);
        }
        fireChange();
        return monitor;
    }

    /**
     * Finalize a shared mirror whose owning session vanished: its coordination
     * entry was evicted while the mirror still looked running. The mirror row is
     * about to be pruned; recording a terminal state here lets a held completion
     * monitor still wake the agent with a truthful outcome.
     *
     * @return the finalized entry, or null when there is no running SHARED row
     */
    public ProcessEntry markSharedLost(String processId) {
        ProcessEntry entry = processId == null ? null : processes.get(processId);
        if (entry == null || entry.getKind() != ProcessKind.SHARED) return null;
        synchronized (entry) {
            if (entry.isRunning()) {
                entry.state = ProcessState.KILLED;
                entry.exitCode = null;
                entry.endTime = Instant.now();
                Map<String, String> updated = new java.util.LinkedHashMap<>(entry.metadata);
                updated.put(TERMINATION_REASON, "owning session vanished");
                entry.metadata = Map.copyOf(updated);
            }
        }
        fireChange();
        return entry;
    }

    public boolean removeMonitor(String processId) {
        boolean removed = processId != null && monitors.remove(processId) != null;
        if (removed) fireChange();
        return removed;
    }

    public ProcessMonitor getMonitor(String processId) {
        return processId == null ? null : monitors.get(processId);
    }

    public List<ProcessMonitor> listMonitors() {
        List<ProcessMonitor> result = new ArrayList<>(monitors.values());
        result.sort(Comparator.comparing(ProcessMonitor::createdAt));
        return result;
    }

    /**
     * Register a listener invoked on any process state change (launch, exit, kill).
     * Useful for status bar redraws.
     */
    public void addChangeListener(Runnable listener) {
        if (listener != null) {
            changeListeners.add(listener);
        }
    }

    public void removeChangeListener(Runnable listener) {
        changeListeners.remove(listener);
    }

    /** Register a listener for live output from every real process. */
    public void addOutputListener(OutputCallback listener) {
        if (listener != null) {
            outputListeners.add(listener);
        }
    }

    public void removeOutputListener(OutputCallback listener) {
        outputListeners.remove(listener);
    }

    /** Update a virtual watcher's visible state without replacing its process entry. */
    public boolean updateVirtual(String processId, String description, Map<String, String> metadata) {
        return updateVirtual(processId, description, metadata, true);
    }

    /** Streaming owners can reuse the coalesced output refresh instead of redrawing on each delta. */
    public boolean updateVirtual(String processId, String description, Map<String, String> metadata, boolean notify) {
        ProcessEntry entry = processes.get(processId);
        if (entry == null || !entry.isVirtual() || !entry.isRunning()) {
            return false;
        }
        if (description != null && !description.isBlank()) {
            entry.description = description;
        }
        if (metadata != null) {
            entry.metadata = Map.copyOf(metadata);
        }
        if (notify) fireChange();
        return true;
    }

    /**
     * Append one line to a running virtual entry's durable log and notify output
     * listeners, exactly as captured subprocess output is recorded. Virtual entries
     * have no OS stream of their own; this is how their owner gives them output.
     *
     * @return false when the manager is closed, the entry is not a running virtual
     *         entry, or the log cannot be written
     */
    public boolean appendVirtualOutput(String processId, String line) {
        return appendVirtualOutput(processId, line, true);
    }

    /** Attach typed presentation to an owned live child; never to foreign log mirrors. */
    public boolean setVirtualTranscript(String processId, SubagentTranscript transcript) {
        ProcessEntry entry = processId == null ? null : processes.get(processId);
        if (entry == null || transcript == null) return false;
        synchronized (entry) {
            if (closed || !entry.isVirtual() || !entry.isRunning() || entry.fromHistory
                    || entry.kind == ProcessKind.SHARED) return false;
            entry.transcript = transcript;
        }
        fireChange();
        return true;
    }

    /** Append streamed text without inserting a newline between model deltas. */
    public boolean appendVirtualOutputChunk(String processId, String chunk) {
        return appendVirtualOutput(processId, chunk, false);
    }

    private boolean appendVirtualOutput(String processId, String line, boolean newline) {
        ProcessEntry entry = processId != null ? processes.get(processId) : null;
        if (closed || entry == null || !entry.isVirtual() || !entry.isRunning() || line == null) {
            return false;
        }
        Path file = entry.outputFile;
        if (file == null) {
            return false;
        }
        synchronized (entry) {
            // close() can have removed the unwritten logs, and the folder with them, since the check above.
            if (closed) {
                return false;
            }
            try {
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(file, newline ? line + System.lineSeparator() : line,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                return false;
            }
            entry.unwrittenReservation = false;
        }
        fireOutput(entry, line);
        return true;
    }

    /**
     * Create or refresh a mirror of a process owned by ANOTHER session (published
     * through coordination state, e.g. the MCP process tool's own JVM). Repeated
     * polls with the same {@code localId} update the entry in place. The output
     * file is the owner's durable log: this manager only reads it for tails and
     * never deletes it. A locally killed mirror stays KILLED until the owner
     * publishes a terminal state, and terminal owner state always wins so a stale
     * RUNNING snapshot cannot resurrect a finished row.
     *
     * @return the mirrored entry
     */
    public ProcessEntry upsertShared(String localId, String command, String description,
                                     long pid, Instant startTime, ProcessState state,
                                     Integer exitCode, Instant endTime, Path outputFile,
                                     Map<String, String> metadata) {
        return upsertShared(localId, command, description, pid, startTime, state,
                exitCode, endTime, outputFile, metadata, null);
    }

    /**
     * Variant that accumulates whether any field changed into {@code changedOut} so a bulk
     * mirror pass can coalesce listener notifications into a single UI refresh.
     */
    public ProcessEntry upsertShared(String localId, String command, String description,
                                     long pid, Instant startTime, ProcessState state,
                                     Integer exitCode, Instant endTime, Path outputFile,
                                     Map<String, String> metadata,
                                     java.util.concurrent.atomic.AtomicBoolean changedOut) {
        ProcessState resolvedState = state != null ? state : ProcessState.RUNNING;
        Map<String, String> resolvedMetadata = metadata != null ? Map.copyOf(metadata) : Map.of();
        ProcessEntry entry = processes.get(localId);
        boolean changed;
        if (entry == null || entry.getKind() != ProcessKind.SHARED) {
            entry = new ProcessEntry(localId,
                    command != null ? command : "shared process",
                    pid,
                    startTime != null ? startTime : Instant.now(),
                    outputFile,
                    description != null && !description.isBlank() ? description : "shared process",
                    null, ProcessKind.SHARED, resolvedMetadata);
            if (resolvedState != ProcessState.RUNNING) {
                entry.state = resolvedState;
                entry.exitCode = exitCode;
                entry.endTime = endTime != null ? endTime : Instant.now();
            }
            synchronized (timelineLock) {
                processes.put(localId, entry);
                fireLifecycle(entry, LifecycleTransition.RETAINED);
            }
            changed = true;
        } else {
            changed = false;
            if (description != null && !description.isBlank()
                    && !description.equals(entry.description)) {
                entry.description = description;
                changed = true;
            }
            if (!resolvedMetadata.equals(entry.metadata)) {
                entry.metadata = resolvedMetadata;
                changed = true;
            }
            if (outputFile != null && !outputFile.equals(entry.outputFile)) {
                entry.outputFile = outputFile;
                changed = true;
            }
            if (resolvedState != ProcessState.RUNNING) {
                Instant newEnd = endTime != null ? endTime
                        : (entry.endTime != null ? entry.endTime : Instant.now());
                if (entry.state != resolvedState
                        || !Objects.equals(entry.exitCode, exitCode)
                        || !newEnd.equals(entry.endTime)) {
                    entry.state = resolvedState;
                    entry.exitCode = exitCode;
                    entry.endTime = newEnd;
                    changed = true;
                    // The owner's terminal state closes the row the timeline opened
                    // when it first saw the mirror running (once per outcome kind).
                    fireTimelineTerminal(entry);
                }
            }
            // RUNNING snapshots keep the current state: they must not resurrect a
            // locally killed or already terminal mirror.
        }
        long size = -1L;
        if (entry.outputFile != null) {
            try {
                size = Files.size(entry.outputFile);
            } catch (IOException ignored) {
                size = -1L;
            }
        }
        if (size != entry.sharedOutputSize) {
            entry.sharedOutputSize = size;
            changed = true;
        }
        if (changed) {
            if (changedOut != null) {
                changedOut.set(true);
            } else {
                notifyChangeListeners();
            }
        }
        return entry;
    }

    /**
     * Remove shared mirrors whose coordination entries are gone. Output files are
     * never deleted — they belong to the owning session.
     */
    public void pruneShared(Set<String> keepLocalIds) {
        if (pruneSharedEntries(keepLocalIds)) {
            notifyChangeListeners();
        }
    }

    /**
     * Remove stale shared mirrors without immediately firing listeners; returns true if any
     * mirror was removed so a caller can coalesce notifications across a poll pass.
     */
    public boolean pruneSharedEntries(Set<String> keepLocalIds) {
        boolean changed = false;
        for (ProcessEntry entry : processes.values()) {
            if (entry.getKind() == ProcessKind.SHARED
                    && (keepLocalIds == null || !keepLocalIds.contains(entry.getId()))) {
                if (processes.remove(entry.getId()) != null) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    /** Fire change listeners after a coalesced shared-mirror pass (shared entries are never persisted to history). */
    public void notifySharedChange() {
        notifyChangeListeners();
    }

    private void fireOutput(ProcessEntry entry, String line) {
        for (OutputCallback listener : outputListeners) {
            try {
                listener.onProcessOutput(entry, line);
            } catch (RuntimeException ignored) {
                // A redraw listener must not interrupt output capture.
            }
        }
    }

    private void notifyChangeListeners() {
        for (Runnable l : changeListeners) {
            try {
                l.run();
            } catch (RuntimeException e) {
                // Swallow — a buggy listener must not break the REPL.
            }
        }
    }

    private void fireChange() {
        notifyChangeListeners();
        persistHistory();
    }

    /**
     * Launch a background process from a command string.
     *
     * @param command     shell command to execute
     * @param description human-readable description of the process
     * @param workDir     working directory for the process
     * @return the new ProcessEntry
     * @throws IOException if the manager is closed, the process cannot be started or the output
     *                     directory cannot be created
     */
    public ProcessEntry launch(String command, String description, Path workDir) throws IOException {
        return launchMonitored(command, description, workDir, "");
    }

    /** Launch a command with a one-shot completion monitor installed before output capture starts. */
    public ProcessEntry launchMonitored(String command, String description, Path workDir,
                                        String monitorMessage) throws IOException {
        return launchMonitored(command, description, workDir, monitorMessage, null);
    }

    /**
     * Launch a command whose test-milestone capture is tagged with the delegated surface that
     * invoked it (e.g. {@code "subagent"} when the process tool runs inside kompile.task).
     */
    public ProcessEntry launchMonitored(String command, String description, Path workDir,
                                        String monitorMessage, String captureOrigin) throws IOException {
        return launchMonitored(command, description, workDir, monitorMessage, captureOrigin, 0L);
    }

    /**
     * As above, recording the RAM the command's resource-policy rule declared, so the pressure
     * watchdog can tell a tree that broke its declaration from one within it.
     */
    public ProcessEntry launchMonitored(String command, String description, Path workDir,
                                        String monitorMessage, String captureOrigin,
                                        long declaredRamMb) throws IOException {
        String[] shellArgs = ai.kompile.cli.main.chat.render.ProcessManager.shellCommand(command)
                .toArray(new String[0]);
        return launch(shellArgs, command, description, workDir,
                true, monitorMessage, captureOrigin, declaredRamMb);
    }

    /**
     * Launch a background process from an argument array.
     *
     * @param args        command and arguments
     * @param description human-readable description of the process
     * @param workDir     working directory for the process
     * @return the new ProcessEntry
     * @throws IOException if the manager is closed, the process cannot be started or the output
     *                     directory cannot be created
     */
    public ProcessEntry launch(String[] args, String description, Path workDir) throws IOException {
        String command = String.join(" ", args);
        return launch(args, command, description, workDir, true, "", null);
    }

    private ProcessEntry launch(String[] args, String command, String description, Path workDir,
                                boolean monitored, String monitorMessage) throws IOException {
        return launch(args, command, description, workDir, monitored, monitorMessage, null);
    }

    private ProcessEntry launch(String[] args, String command, String description, Path workDir,
                                boolean monitored, String monitorMessage, String captureOrigin) throws IOException {
        return launch(args, command, description, workDir, monitored, monitorMessage, captureOrigin, 0L);
    }

    private ProcessEntry launch(String[] args, String command, String description, Path workDir,
                                boolean monitored, String monitorMessage, String captureOrigin,
                                long declaredRamMb) throws IOException {
        ProcessEntry entry;
        synchronized (launchLock) {
            // A process started past close() would run on with no one left to kill it.
            if (stopping) {
                throw new IOException("Background process manager for session " + sessionId
                        + " is closed");
            }
            String processBan = ai.kompile.cli.main.chat.enforcer.ProcessEnforcerPolicy.commandViolation(command);
            if (processBan != null) {
                throw new IOException(processBan);
            }
            int cap = processLimits().concurrencyCap();
            if (cap > 0) {
                long running = processes.values().stream()
                        .filter(e -> e.kind == ProcessKind.COMMAND && e.isRunning()).count();
                if (running >= cap) {
                    throw new IOException("this session already runs " + running + " background command(s), the "
                            + "maxConcurrent limit set with /process-config. Wait for one to finish (process "
                            + "action=monitor) or kill one before launching another.");
                }
            }
            ProcessBuilder pb = new ProcessBuilder(args);
            pb.directory(workDir != null ? workDir.toFile() : new File("."));
            pb.redirectErrorStream(true);
            pb.redirectInput(ProcessBuilder.Redirect.from(
                    ai.kompile.cli.main.chat.render.ProcessManager.nullInputDevice()));

            // Inherit the same baseline environment used by managed agent subprocesses.
            Map<String, String> env = pb.environment();
            for (String key : List.of("PATH", "HOME", "USER", "SHELL", "LANG", "LC_ALL",
                    "JAVA_HOME", "MAVEN_HOME", "M2_HOME", "TERM", "COLORTERM",
                    "DISPLAY", "WAYLAND_DISPLAY", "XAUTHORITY", "DBUS_SESSION_BUS_ADDRESS", "XDG_RUNTIME_DIR",
                    "ANTHROPIC_API_KEY", "OPENAI_API_KEY", "GOOGLE_API_KEY")) {
                String val = System.getenv(key);
                if (val != null) env.put(key, val);
            }
            env.put("GEMINI_CLI_TRUST_WORKSPACE", "true");
            // mktemp, tempfile and ${TMPDIR:-/tmp} script fallbacks write to the session scratch dir.
            SessionTmpPaths.applyTmpEnvironment(env, sessionId);
            // Chromium-family browsers bind $TMPDIR/.com.google.Chrome.XXXXXX/SingletonSocket
            // (Unix sun_path limit 108 bytes); clamp long session TMPDIR to /tmp so they don't SIGTRAP (133).
            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                    && isChromiumBrowserCommand(command)) {
                String curTmp = env.get("TMPDIR");
                if (curTmp != null && curTmp.length() > 60) {
                    env.put("TMPDIR", "/tmp");
                    env.put("TMP", "/tmp");
                    env.put("TEMP", "/tmp");
                }
            }

            String id = reserveId(ProcessKind.COMMAND);
            Path outputFile = outputDir.resolve(id + ".log");
            Process process;
            TestMilestoneCapture capture = TestMilestoneCapture.start(command,
                    workDir != null ? workDir : Path.of(System.getProperty("user.dir")),
                    sessionId, sessionId + ":" + id, captureOrigin, null);
            try {
                process = pb.start();
                try { process.getOutputStream().close(); } catch (IOException ignored) { }
            } catch (IOException | RuntimeException e) {
                if (capture != null) capture.finish(-1, false, false, outputFile);
                // Nothing will write the reserved log: free its name.
                try {
                    Files.deleteIfExists(outputFile);
                } catch (IOException cleanup) {
                    e.addSuppressed(cleanup);
                }
                throw e;
            }
            entry = new ProcessEntry(
                    id, command, process.pid(), Instant.now(), outputFile, description, process,
                    ProcessKind.COMMAND, TestRunDetector.runsTests(command) ? Map.of(TEST_RUN, "true") : Map.of());
            entry.testCapture = capture;
            entry.osStart = process.info().startInstant().orElse(null);
            entry.lease = leases.register(sessionId, id, process.toHandle(), entry.osStart, command, outputFile,
                    declaredRamMb);
            // Armed before the entry is listed: an observer never sees a monitored launch without
            // its monitor, which the web harness reads as a cancelled wake-up.
            if (monitored) {
                monitors.put(id, new ProcessMonitor(id, monitorMessage, Instant.now()));
            }
            synchronized (timelineLock) {
                processes.put(id, entry);
                fireLifecycle(entry, LifecycleTransition.STARTED);
            }

            // Start daemon thread to capture output and watch for exit
            ioExecutor.submit(() -> captureOutputAndWait(entry));
        }

        pressureMonitor.start();
        startMaintenance();
        fireChange();
        return entry;
    }

    /** Refuses every later launch; one already past the check finishes registering first. */
    private void stopLaunching() {
        synchronized (launchLock) {
            stopping = true;
        }
    }

    /**
     * Detects Chromium-family browser invocations whose Unix singleton socket lives under
     * {@code $TMPDIR/.com.google.Chrome.XXXXXX/SingletonSocket} (108-byte {@code sun_path} limit).
     */
    static boolean isChromiumBrowserCommand(String command) {
        if (command == null || command.isBlank()) return false;
        String lower = command.toLowerCase(Locale.ROOT);
        return lower.contains("google-chrome")
                || lower.contains("chromium-browser")
                || lower.contains("chromium")
                || lower.contains("brave-browser")
                || lower.contains("microsoft-edge");
    }

    /**
     * Register a non-owned process or logical watcher in the same process list
     * used by the chat status bar. The caller owns its lifecycle and should call
     * {@link #complete(String)} or {@link #fail(String, int)} when finished.
     */
    public ProcessEntry registerVirtual(ProcessKind kind, String command, String description,
                                        Map<String, String> metadata) {
        return registerVirtual(kind, command, description, -1L, metadata);
    }

    /**
     * Register a non-owned process or logical watcher with a known OS PID.
     */
    public ProcessEntry registerVirtual(ProcessKind kind, String command, String description,
                                        long pid, Map<String, String> metadata) {
        return registerVirtual(kind, command, description, pid, metadata, null);
    }

    /**
     * Register a virtual entry whose owner can stop the work it stands for. Killing the
     * entry marks it killed and then runs {@code stop} once; completing or failing it does not.
     */
    public ProcessEntry registerVirtual(ProcessKind kind, String command, String description,
                                        Map<String, String> metadata, Runnable stop) {
        return registerVirtual(kind, command, description, -1L, metadata, stop);
    }

    private ProcessEntry registerVirtual(ProcessKind kind, String command, String description,
                                         long pid, Map<String, String> metadata, Runnable stop) {
        ProcessKind resolvedKind = kind != null ? kind : ProcessKind.COMMAND;
        // Reserved like a launch's id, so the other manager numbering ids in the session's folder
        // never hands it out while this entry lives. A closed manager creates nothing there.
        String id = null;
        if (!closed) {
            try {
                id = reserveId(resolvedKind);
            } catch (IOException e) {
                // An unwritable folder: the entry is still listed and its writes report the failure.
            }
        }
        boolean reserved = id != null;
        if (!reserved) {
            id = nextId(resolvedKind);
        }
        Path outputFile = outputDir.resolve(id + ".log");
        ProcessEntry entry = new ProcessEntry(
                id,
                command != null ? command : resolvedKind.label(),
                pid,
                Instant.now(),
                outputFile,
                description != null ? description : resolvedKind.label(),
                null,
                resolvedKind,
                metadata);
        entry.stopHandler = stop;
        entry.unwrittenReservation = reserved;
        synchronized (timelineLock) {
            processes.put(id, entry);
            fireLifecycle(entry, LifecycleTransition.STARTED);
        }
        // close() may have swept the unwritten logs before this entry was listed.
        if (closed && discardUnwrittenReservation(entry)) {
            removeOutputDirIfEmpty();
        }
        fireChange();
        return entry;
    }

    /**
     * Capture stdout/stderr to the output file and update the entry when the process exits.
     */
    private void captureOutputAndWait(ProcessEntry entry) {
        try (InputStream is = entry.process.getInputStream();
             BufferedReader reader = new BufferedReader(new InputStreamReader(is));
             BufferedWriter writer = Files.newBufferedWriter(entry.outputFile,
                     StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {

            String line;
            while ((line = reader.readLine()) != null) {
                writer.write(line);
                writer.newLine();
                writer.flush();
                entry.lastOutputNanos = System.nanoTime();
                // Notify after the durable log is updated so an activity view can
                // immediately re-read the complete line without racing the writer.
                if (entry.testCapture != null) entry.testCapture.accept(line);
                fireOutput(entry, line);
            }

            // Process has exited; get exit code
            int exitCode = entry.process.waitFor();
            // Another session's watchdog leaves its reason beside the lease before it kills.
            leases.takeReason(entry.lease).ifPresent(reason -> {
                entry.killRequested.set(true);
                putMetadata(entry, TERMINATION_REASON, reason);
            });
            String terminationReason = entry.getTerminationReason();
            if (terminationReason != null) {
                writer.newLine();
                writer.write(ProcessLeaseRegistry.LOG_PREFIX + "killed: " + terminationReason);
                writer.newLine();
                writer.flush();
            }
            synchronized (entry) {
                entry.endTime = Instant.now();
                entry.observedExitCode = exitCode;
                entry.observedExitTime = entry.endTime;
                if (entry.killRequested.get()) {
                    entry.exitCode = -1;
                    entry.state = ProcessState.KILLED;
                } else {
                    entry.exitCode = exitCode;
                    entry.state = exitCode == 0
                            ? ProcessState.COMPLETED : ProcessState.FAILED;
                }
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            synchronized (entry) {
                entry.endTime = Instant.now();
                entry.exitCode = -1;
                entry.state = ProcessState.KILLED;
            }
        } catch (IOException e) {
            synchronized (entry) {
                entry.endTime = Instant.now();
                entry.exitCode = -1;
                entry.state = entry.killRequested.get()
                        ? ProcessState.KILLED : ProcessState.FAILED;
            }
        }

        leases.release(entry.lease);
        if (entry.testCapture != null) {
            entry.testCapture.finish(entry.observedExitCode != null ? entry.observedExitCode : entry.exitCode,
                    false, entry.state == ProcessState.KILLED, entry.outputFile);
        }

        // Independent of the legacy exit callback CAS: shutdown can have delivered it
        // while the outcome was still unknown, and the waiter now supplies the real exit.
        fireTimelineTerminal(entry);
        fireExit(entry);
        fireChange();
    }

    private void fireExit(ProcessEntry entry) {
        if (entry == null || !entry.exitNotified.compareAndSet(false, true)) return;
        fireTimelineTerminal(entry);
        ProcessMonitor monitor = monitors.remove(entry.getId());
        ExitCallback cb = exitCallback;
        if (cb != null) {
            try {
                cb.onProcessExit(entry);
            } catch (Exception ignored) {
                // Don't let callback errors propagate
            }
        }
        for (ExitCallback listener : exitListeners) {
            try {
                listener.onProcessExit(entry);
            } catch (RuntimeException ignored) {
                // Completion observation must never break process cleanup.
            }
        }
        if (monitor != null) {
            for (MonitorCallback listener : monitorListeners) {
                try {
                    listener.onMonitoredProcessExit(entry, monitor);
                } catch (RuntimeException ignored) {
                    // Agent wake-up failures must never break process cleanup.
                }
            }
        }
    }

    /** Runtime resource watchdog status; reads do not advance sampling or enforcement. */
    public Map<String, Object> resourceMonitorStatus() {
        return pressureMonitor.status();
    }

    /**
     * Memory-pressure kill order: the background commands of every kompile session on this box
     * (from their leases), none smaller than {@code minKillRssMb}, ordered by
     * {@link ProcessLeaseRegistry#orderForKill}: trees over their declared RAM first, then
     * undeclared trees by size, then declared trees newest first. Subagents and other processes
     * are never candidates.
     */
    List<String> pressureTargets(SystemPressureConfig.Settings settings) {
        watchdogSettings = settings;
        Map<String, ProcessLeaseRegistry.Candidate> ranked = new LinkedHashMap<>();
        for (ProcessLeaseRegistry.Candidate candidate : leases.rankedForKill(settings.minKillRssMb())) {
            ranked.put(candidate.lease().key(), candidate);
        }
        pressureCandidates = ranked;
        return List.copyOf(ranked.keySet());
    }

    /** Kill one ranked candidate, at most one box-wide per cooldown; its owner reports the reason. */
    boolean killForPressure(String key, String reason) {
        ProcessLeaseRegistry.Candidate candidate = pressureCandidates.get(key);
        if (candidate == null || ProcessLeaseRegistry.command(candidate.lease()).isEmpty()) return false;
        SystemPressureConfig.Settings settings = watchdogSettings;
        if (!leases.claimPressureKill(settings != null ? settings.cooldownMs() : 30_000L)) return false;
        ProcessLeaseRegistry.Lease lease = candidate.lease();
        String fullReason = reason + "; " + ProcessLeaseRegistry.victimReason(candidate);
        ProcessEntry own = ownEntry(lease);
        boolean killed = own != null ? killWithReason(own, fullReason) : leases.killOwnedElsewhere(lease, fullReason);
        if (killed) {
            leases.record("pressure-killed", lease, candidate.treeRssMb(), fullReason);
            if (own == null) {
                // The owner tells its own consumers; this session's user should still hear it.
                notifyWatchdog("Process watchdog killed " + lease.label() + " ["
                        + ProcessLeaseRegistry.abbreviate(lease.command()) + "]: " + fullReason);
            }
        }
        return killed;
    }

    private ProcessEntry ownEntry(ProcessLeaseRegistry.Lease lease) {
        ProcessEntry entry = processes.get(lease.processId());
        return entry != null && entry.lease != null && entry.lease.file().equals(lease.file()) ? entry : null;
    }

    /**
     * Kill one of this session's commands with its whole tree, recording why. The reason reaches
     * every exit consumer through {@link ProcessEntry#getTerminationReason()} and the process log.
     */
    private boolean killWithReason(ProcessEntry entry, String reason) {
        if (entry.kind != ProcessKind.COMMAND || entry.process == null
                || !entry.isRunning() || !entry.process.isAlive()) return false;
        putMetadata(entry, TERMINATION_REASON, reason);
        // A bash wrapper alone is not the workload. Capture identity-bearing handles
        // before terminating it so its owned children cannot survive the kill.
        List<ProcessHandle> descendants = entry.process.descendants().toList();
        boolean killed = kill(entry.id);
        if (killed) {
            for (int i = descendants.size() - 1; i >= 0; i--) {
                ProcessHandle child = descendants.get(i);
                if (child.isAlive()) child.destroyForcibly();
            }
        }
        return killed;
    }

    private static void putMetadata(ProcessEntry entry, String key, String value) {
        synchronized (entry) {
            Map<String, String> metadata = new LinkedHashMap<>(entry.metadata);
            metadata.put(key, value);
            entry.metadata = Map.copyOf(metadata);
        }
    }

    /** Exempt a command from idle reaping, e.g. a dev server that legitimately sits quiet. */
    public void setKeepAlive(String processId, boolean keepAlive) {
        ProcessEntry entry = processes.get(processId);
        if (entry != null) putMetadata(entry, KEEP_ALIVE, Boolean.toString(keepAlive));
    }

    /**
     * Give one command a wall-clock limit of its own (process launch {@code timeout_minutes}). It
     * only tightens: the configured limits still apply, and the shortest one wins.
     */
    public void setTimeoutMinutes(String processId, long minutes) {
        ProcessEntry entry = processes.get(processId);
        if (entry != null && minutes > 0) putMetadata(entry, TIMEOUT_MINUTES, Long.toString(minutes));
    }

    /** The limits {@code /process-config} set for this session; none when a file is unreadable. */
    public ProcessLimitsConfig.Limits processLimits() {
        try {
            return ProcessLimitsConfig.load(ProcessLimitsConfig.globalFile(), ProcessLimitsConfig.sessionFile(outputDir));
        } catch (IOException | RuntimeException invalid) {
            // A broken config file must not block launches or kill anything.
            return ProcessLimitsConfig.Limits.NONE;
        }
    }

    /** {@code /process-config} for this session: show, or edit the session's or the global limits. */
    public String configureLimits(String args) {
        return ProcessLimitsConfig.command(args, ProcessLimitsConfig.sessionFile(outputDir));
    }

    /** The shortest wall-clock limit that applies to a command, and which setting it comes from. */
    record RuntimeLimit(long minutes, String source) { }

    /** The runtime limit for {@code entry} under {@code limits}; null when none applies. */
    static RuntimeLimit runtimeLimit(ProcessEntry entry, ProcessLimitsConfig.Limits limits) {
        RuntimeLimit shortest = null;
        long own = 0;
        try {
            own = Long.parseLong(entry.metadata.getOrDefault(TIMEOUT_MINUTES, "0"));
        } catch (NumberFormatException ignored) {
            // Never written by anything but setTimeoutMinutes.
        }
        if (own > 0) shortest = new RuntimeLimit(own, "timeout_minutes given at launch");
        // Disabled limits or a user exclusion leave only the agent's own choice in force.
        if (limits.exempts(entry.command)) return shortest;
        boolean test = entry.isTestRun() || limits.matchesTestPattern(entry.command);
        if (test && limits.testTimeoutMinutes() > 0
                && (shortest == null || limits.testTimeoutMinutes() < shortest.minutes())) {
            shortest = new RuntimeLimit(limits.testTimeoutMinutes(), "testTimeoutMinutes");
        }
        // keep_alive marks a dev server or watcher, which is meant to outlive any general limit.
        if (!entry.isKeepAlive() && limits.maxRuntimeMinutes() > 0
                && (shortest == null || limits.maxRuntimeMinutes() < shortest.minutes())) {
            shortest = new RuntimeLimit(limits.maxRuntimeMinutes(), "maxRuntimeMinutes");
        }
        return shortest;
    }

    /** A one-line description of the runtime limit on a process, or null when it has none. */
    public String describeRuntimeLimit(String processId) {
        ProcessEntry entry = processes.get(processId);
        if (entry == null || entry.kind != ProcessKind.COMMAND) return null;
        ProcessLimitsConfig.Limits limits = processLimits();
        RuntimeLimit limit = runtimeLimit(entry, limits);
        if (limit == null && limits.enabled() && limits.matchesExcludePattern(entry.command)) {
            return "none (the user excluded this command from runtime limits)";
        }
        return limit == null ? null
                : "killed after " + ProcessLimitsConfig.formatMinutes(limit.minutes()) + " (" + limit.source() + ")";
    }

    /**
     * Kill this session's commands that have run longer than their runtime limit (see
     * {@link #runtimeLimit}). Returns how many were killed.
     */
    int reapOverdue(ProcessLimitsConfig.Limits limits) {
        return reapOverdue(limits, Instant.now());
    }

    int reapOverdue(ProcessLimitsConfig.Limits limits, Instant now) {
        int killed = 0;
        for (ProcessEntry entry : processes.values()) {
            if (entry.kind != ProcessKind.COMMAND || entry.process == null || !entry.isRunning()
                    || !entry.process.isAlive()) continue;
            RuntimeLimit limit = runtimeLimit(entry, limits);
            if (limit == null || Duration.between(entry.startTime, now).toMinutes() < limit.minutes()) continue;
            String reason = "exceeded its " + ProcessLimitsConfig.formatMinutes(limit.minutes()) + " runtime limit ("
                    + limit.source() + "); change limits with /process-config";
            long rss = ProcessLeaseRegistry.treeRssMb(entry.process.toHandle());
            if (killWithReason(entry, reason)) {
                killed++;
                if (entry.lease != null) leases.record("timeout-killed", entry.lease, rss, reason);
                notifyWatchdog("Killed [" + entry.id + "] " + entry.description + ": " + reason);
            }
        }
        return killed;
    }

    /**
     * Kill this session's commands that produced no output and used (almost) no CPU for
     * {@code idleTimeout}. Keep-alive commands are exempt. Returns how many were killed.
     */
    int reapIdle(Duration idleTimeout) {
        if (idleTimeout == null || idleTimeout.isZero() || idleTimeout.isNegative()) return 0;
        int killed = 0;
        for (ProcessEntry entry : processes.values()) {
            if (entry.kind != ProcessKind.COMMAND || entry.process == null || !entry.isRunning()
                    || !entry.process.isAlive() || entry.isKeepAlive()) continue;
            long now = System.nanoTime();
            long cpu = treeCpuNanos(entry.process.toHandle());
            if (entry.lastIdleCheckNanos != 0) {
                long cpuDelta = cpu - entry.lastTreeCpuNanos;
                // A shrinking total means a child exited: the tree is doing work.
                if (cpuDelta < 0 || cpuDelta > (now - entry.lastIdleCheckNanos) * IDLE_CPU_FRACTION) {
                    entry.lastActivityNanos = now;
                }
            }
            entry.lastTreeCpuNanos = cpu;
            entry.lastIdleCheckNanos = now;
            long lastActive = Math.max(entry.lastActivityNanos, entry.lastOutputNanos);
            if (now - lastActive < idleTimeout.toNanos()) continue;
            String reason = "inactive for " + ProcessManagementTool.formatDuration(idleTimeout)
                    + ": no output and no CPU use (launch with keep_alive=true to exempt a quiet command)";
            long rss = ProcessLeaseRegistry.treeRssMb(entry.process.toHandle());
            if (killWithReason(entry, reason)) {
                killed++;
                if (entry.lease != null) leases.record("idle-killed", entry.lease, rss, reason);
            }
        }
        return killed;
    }

    private static long treeCpuNanos(ProcessHandle root) {
        long total = root.info().totalCpuDuration().map(Duration::toNanos).orElse(0L);
        for (ProcessHandle child : root.descendants().toList()) {
            total += child.info().totalCpuDuration().map(Duration::toNanos).orElse(0L);
        }
        return total;
    }

    /** Kill commands whose owning kompile session died without stopping them. */
    int reapOrphans() {
        try {
            return leases.reapOrphans(this::notifyWatchdog);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** Receives a one-line notice for every watchdog kill this session's user would not otherwise see. */
    public void addWatchdogNoticeListener(Consumer<String> listener) {
        if (listener != null) watchdogNoticeListeners.addIfAbsent(listener);
    }

    public void removeWatchdogNoticeListener(Consumer<String> listener) {
        watchdogNoticeListeners.remove(listener);
    }

    private void notifyWatchdog(String notice) {
        for (Consumer<String> listener : watchdogNoticeListeners) {
            try {
                listener.accept(notice);
            } catch (RuntimeException ignored) {
                // A notice consumer must never break enforcement.
            }
        }
    }

    /** The watchdog's user-wide event log (every kill and reap, from every session). */
    public Path watchdogEventLog() {
        return leases.eventLog();
    }

    private void startMaintenance() {
        synchronized (maintenanceLock) {
            if (maintenance != null || closed) return;
            maintenance = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "bg-proc-watchdog-" + sessionId);
                thread.setDaemon(true);
                return thread;
            });
            maintenance.scheduleWithFixedDelay(this::runMaintenance, MAINTENANCE_INTERVAL_SECONDS,
                    MAINTENANCE_INTERVAL_SECONDS, TimeUnit.SECONDS);
        }
    }

    private void stopMaintenance() {
        synchronized (maintenanceLock) {
            if (maintenance != null) maintenance.shutdownNow();
            maintenance = null;
        }
    }

    private void runMaintenance() {
        try {
            reapOrphans();
            SystemPressureConfig.Settings settings;
            try {
                settings = SystemPressureMonitor.settings(pressureRoot);
            } catch (Exception invalid) {
                // A broken config file must not switch idle reaping off.
                settings = SystemPressureConfig.settings(SystemPressureConfig.defaults());
            }
            ProcessLimitsConfig.Limits limits = processLimits();
            reapOverdue(limits);
            // A /process-config idle timeout overrides the watchdog's for this session.
            Long idle = limits.idleOverride();
            reapIdle(Duration.ofMinutes(idle != null ? idle : settings.idleTimeoutMinutes()));
        } catch (RuntimeException ignored) {
            // The next pass retries.
        }
    }

    /** Drop the leases of this session's commands that are gone; a survivor keeps its lease for the orphan sweep. */
    private void releaseEndedLeases() {
        for (ProcessEntry entry : processes.values()) {
            if (entry.lease != null && (entry.process == null || !entry.process.isAlive())) {
                leases.release(entry.lease);
            }
        }
    }

    /** Kill an explicitly selected tracked process; returns whether a kill was attempted. */
    public boolean kill(String processId) {
        ProcessEntry entry = processes.get(processId);
        if (entry == null) return false;
        if (entry.getKind() == ProcessKind.SHARED) {
            fireLifecycle(entry, LifecycleTransition.CANCEL_REQUESTED);
            // Another session owns the work: ask it to stop and let the mirror follow
            // the owner's published terminal state instead of faking one locally.
            Predicate<ProcessEntry> canceller = entry.sharedCanceller;
            boolean requested = false;
            if (entry.isRunning() && canceller != null) {
                try {
                    requested = canceller.test(entry);
                } catch (RuntimeException failed) {
                    requested = false;
                }
            }
            if (!requested) fireLifecycle(entry, LifecycleTransition.CANCEL_REFUSED);
            return requested;
        }
        return killProcess(entry);
    }

    /**
     * Route Delete/kill on a SHARED mirror to the session that owns it; null makes the
     * row inspect-only. Set by the mirror on every pass, so ownership changes follow.
     */
    public void setSharedCanceller(String localId, Predicate<ProcessEntry> canceller) {
        ProcessEntry entry = localId == null ? null : processes.get(localId);
        if (entry == null || entry.getKind() != ProcessKind.SHARED) return;
        boolean changed = (entry.sharedCanceller == null) != (canceller == null);
        entry.sharedCanceller = canceller;
        if (changed) fireChange();
    }

    /**
     * Kill a tracked process by its OS PID.
     *
     * @return true if a matching process was found and kill was attempted
     */
    public boolean killByPid(long pid) {
        for (ProcessEntry entry : processes.values()) {
            if (entry.pid == pid && entry.isRunning()) {
                return kill(entry.id);
            }
        }
        return false;
    }

    private boolean killProcess(ProcessEntry entry) {
        fireLifecycle(entry, LifecycleTransition.CANCEL_REQUESTED);
        boolean accepted = performKillProcess(entry);
        if (!accepted) fireLifecycle(entry, LifecycleTransition.CANCEL_REFUSED);
        return accepted;
    }

    private boolean performKillProcess(ProcessEntry entry) {
        if (entry.fromHistory) {
            return killRecorded(entry);
        }
        synchronized (entry) {
            if (!entry.isRunning()) {
                return false;
            }
            if (entry.process == null) {
                entry.killRequested.set(true);
                entry.endTime = Instant.now();
                entry.state = ProcessState.KILLED;
                entry.exitCode = -1;
            } else {
                if (!entry.process.isAlive()) {
                    // The capture owner still has to drain output and record the
                    // real exit code. Its synchronized publication will make this
                    // terminal before any later kill can claim the entry.
                    return false;
                }
                // Publish intent atomically with the RUNNING-state check. The waiter
                // cannot publish a natural terminal event between these operations.
                entry.killRequested.set(true);
            }
        }

        if (entry.process == null) {
            if (entry.pid > 0) {
                ProcessHandle.of(entry.pid).ifPresent(handle -> {
                    List<ProcessHandle> descendants = descendantsOf(handle);
                    handle.destroy();
                    try {
                        if (handle.isAlive()) {
                            Thread.sleep(500);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    if (handle.isAlive()) {
                        handle.destroyForcibly();
                    }
                    stopDescendants(descendants);
                });
            }
            Runnable stop = entry.stopHandler;
            entry.stopHandler = null;
            if (stop != null) {
                try {
                    stop.run();
                } catch (RuntimeException ignored) {
                    // The entry is already killed; its owner reports its own stop failures.
                }
            }
            fireExit(entry);
            fireChange();
            return true;
        }

        long pid = entry.pid;
        if (IS_UNIX) {
            // The launched pid is usually a bash -c wrapper; the workload (a Maven JVM and
            // the npm it started) runs in its children, which a signal to it never reaches.
            List<ProcessHandle> descendants = descendantsOf(entry.process.toHandle());
            try {
                new ProcessBuilder("kill", "-TERM", String.valueOf(pid))
                        .redirectErrorStream(true).start().waitFor(1, TimeUnit.SECONDS);
            } catch (Exception e) {
                entry.process.destroy();
            }

            try {
                boolean exited = entry.process.waitFor(500, TimeUnit.MILLISECONDS);
                if (!exited) {
                    try {
                        new ProcessBuilder("kill", "-9", String.valueOf(pid))
                                .redirectErrorStream(true).start().waitFor(1, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        entry.process.destroyForcibly();
                    }
                }
            } catch (InterruptedException e) {
                entry.process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
            stopDescendants(descendants);
        } else {
            // /t stops the whole tree.
            try {
                new ProcessBuilder("taskkill", "/pid", String.valueOf(pid), "/f", "/t")
                        .redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                entry.process.destroyForcibly();
            }
        }

        synchronized (entry) {
            entry.endTime = Instant.now();
            entry.state = ProcessState.KILLED;
            entry.exitCode = -1;
        }

        fireChange();
        return true;
    }

    /**
     * Stop a process an earlier run of the session launched, and the processes it
     * started. Only the recorded OS process and its descendants are signalled, through
     * handles that carry their start times, so a reused PID is never touched. One that
     * is already gone is closed out and false returned.
     */
    private boolean killRecorded(ProcessEntry entry) {
        ProcessHandle handle;
        synchronized (entry) {
            if (!entry.isRunning()) {
                return false;
            }
            handle = recordedProcess(entry.pid, entry.osStart);
            if (handle == null) {
                markOutlived(entry);
            } else {
                entry.killRequested.set(true);
                entry.endTime = Instant.now();
                entry.state = ProcessState.KILLED;
                entry.exitCode = -1;
            }
        }
        if (handle != null) {
            List<ProcessHandle> descendants = descendantsOf(handle);
            handle.destroy();
            try {
                if (handle.isAlive()) {
                    Thread.sleep(500);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (handle.isAlive()) {
                handle.destroyForcibly();
            }
            stopDescendants(descendants);
        }
        fireExit(entry);
        fireChange();
        return handle != null;
    }

    /**
     * Every process {@code root} has started, children before grandchildren. Taken
     * before the root is signalled: once it dies they are re-parented and no longer
     * reachable through it. Each handle carries its process's start time, so a later
     * signal never reaches a process that has since reused the PID.
     */
    private static List<ProcessHandle> descendantsOf(ProcessHandle root) {
        try {
            return root.descendants().toList();
        } catch (RuntimeException e) {
            // The process table is unreadable; the root itself is still signalled.
            return List.of();
        }
    }

    /**
     * Stop the descendants {@link #descendantsOf} captured before their root was
     * signalled: SIGTERM, up to {@link #DESCENDANT_GRACE_MILLIS} to exit, then SIGKILL
     * for any still running. Left alone they outlive the kill and, holding the captured
     * stdout pipe, delay the exit's publication until they end on their own.
     */
    private static void stopDescendants(List<ProcessHandle> descendants) {
        if (descendants.isEmpty()) return;
        // In snapshot order, parents before their children: a shell that saw its child
        // die first could start its next command, which the snapshot does not hold.
        descendants.forEach(ProcessHandle::destroy);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DESCENDANT_GRACE_MILLIS);
        try {
            while (System.nanoTime() < deadline
                    && descendants.stream().anyMatch(ProcessHandle::isAlive)) {
                Thread.sleep(20);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (ProcessHandle child : descendants) {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    /**
     * Mark a tracked virtual/owned process completed.
     */
    public boolean complete(String processId) {
        ProcessEntry entry = processes.get(processId);
        if (entry == null) return false;
        synchronized (entry) {
            if (!entry.isRunning()) return false;
            entry.endTime = Instant.now();
            entry.exitCode = 0;
            entry.state = ProcessState.COMPLETED;
            // Release any closure (e.g. ToolContext/ToolRegistry) once the virtual task is terminal.
            entry.stopHandler = null;
        }
        if (entry.process == null) fireTimelineTerminal(entry);
        fireChange();
        return true;
    }

    /**
     * Mark a tracked virtual/owned process failed.
     */
    public boolean fail(String processId, int exitCode) {
        ProcessEntry entry = processes.get(processId);
        if (entry == null) return false;
        synchronized (entry) {
            if (!entry.isRunning()) return false;
            entry.endTime = Instant.now();
            entry.exitCode = exitCode;
            entry.state = ProcessState.FAILED;
            entry.stopHandler = null;
        }
        if (entry.process == null) fireTimelineTerminal(entry);
        fireChange();
        return true;
    }

    /**
     * Mark a tracked virtual/owned process failed with a generic exit code.
     */
    public boolean fail(String processId) {
        return fail(processId, -1);
    }

    private String nextId(ProcessKind kind) {
        String prefix = switch (kind != null ? kind : ProcessKind.COMMAND) {
            case JUDGE -> "judge";
            case ENFORCER -> "enforcer";
            case SHARED -> "shared";
            case MCP -> "mcp";
            case COMMAND -> "proc";
        };
        return prefix + "-" + String.format("%03d", counter.incrementAndGet());
    }

    /**
     * Hand out the next id and reserve it by creating its log, {@code <id>.log}, as a new file.
     * Another manager can number ids in the same folder: a chat and its MCP stdio server share
     * the session's, each with its own counter. A name already on disk moves numbering past
     * every log in the folder and tries again, so no two managers hand out one id or write one log.
     *
     * @throws IOException if the folder or the log cannot be created
     */
    private String reserveId(ProcessKind kind) throws IOException {
        for (int attempt = 0; attempt < MAX_ID_ATTEMPTS; attempt++) {
            Files.createDirectories(outputDir);
            String id = nextId(kind);
            try {
                Files.createFile(outputDir.resolve(id + ".log"));
                return id;
            } catch (FileAlreadyExistsException taken) {
                counter.accumulateAndGet(highestUsedIdNumber(outputDir), Math::max);
            } catch (NoSuchFileException folderRemoved) {
                // The other manager's close() removed the emptied folder in between.
            }
        }
        throw new IOException("No free process id in " + outputDir + " after "
                + MAX_ID_ATTEMPTS + " attempts");
    }

    /**
     * Remove the log reserved for a virtual entry if nothing was ever written to it.
     *
     * @return whether the log was removed
     */
    private static boolean discardUnwrittenReservation(ProcessEntry entry) {
        synchronized (entry) {
            if (!entry.unwrittenReservation) {
                return false;
            }
            entry.unwrittenReservation = false;
            try {
                // Empty only: a build that does not reserve ids may share the folder and write to it.
                return Files.size(entry.outputFile) == 0 && Files.deleteIfExists(entry.outputFile);
            } catch (IOException e) {
                return false;
            }
        }
    }

    /**
     * Remove the logs reserved for virtual entries that never wrote a line, and the session's
     * folder when that empties it, so a watcher that stayed silent leaves nothing behind.
     */
    private void discardUnwrittenReservations() {
        boolean removed = false;
        for (ProcessEntry entry : processes.values()) {
            removed |= discardUnwrittenReservation(entry);
        }
        if (removed) {
            removeOutputDirIfEmpty();
        }
    }

    private void removeOutputDirIfEmpty() {
        try {
            Files.deleteIfExists(outputDir);
        } catch (IOException notEmpty) {
            // Other logs or the session history are still in it.
        }
    }

    /**
     * Get a process entry by ID.
     */
    public ProcessEntry get(String processId) {
        return processes.get(processId);
    }

    /**
     * List all tracked processes.
     */
    public List<ProcessEntry> listAll() {
        List<ProcessEntry> list = new ArrayList<>(processes.values());
        list.sort(Comparator.comparing(ProcessEntry::getStartTime));
        return list;
    }

    /**
     * List only running processes.
     */
    public List<ProcessEntry> listRunning() {
        List<ProcessEntry> list = new ArrayList<>();
        for (ProcessEntry entry : processes.values()) {
            if (entry.isRunning()) {
                list.add(entry);
            }
        }
        list.sort(Comparator.comparing(ProcessEntry::getStartTime));
        return list;
    }

    /**
     * Read the last N lines of a process's captured output.
     *
     * @param processId the process ID
     * @param tailLines number of lines to return from the end
     * @return the output lines, or an error message if unavailable
     */
    public String readOutput(String processId, int tailLines) {
        ProcessEntry entry = processes.get(processId);
        if (entry == null) {
            return "Process not found: " + processId;
        }
        return readOutputFile(entry.outputFile, tailLines);
    }

    /**
     * Read the last N lines of a captured output file. Safe for running processes:
     * captureOutputAndWait flushes every line, so callers can use this as a live tail.
     */
    public static String readOutputFile(Path file, int tailLines) {
        if (file == null || !Files.exists(file)) {
            return "(no output captured yet)";
        }
        try {
            TailResult tail = tailOutputFile(file, tailLines);
            if (tail.lines().isEmpty()) {
                return "(no output)";
            }
            StringBuilder sb = new StringBuilder();
            if (tail.omittedLines() > 0) {
                sb.append("... (").append(tail.omittedLines()).append(" earlier lines omitted)\n");
            }
            for (String line : tail.lines()) {
                sb.append(line).append("\n");
            }
            return sb.toString().stripTrailing();
        } catch (IOException e) {
            return "Error reading output: " + e.getMessage();
        }
    }

    /** Return the last N lines and omission count for a possibly still-growing output file. */
    public static TailResult tailOutputFile(Path file, int tailLines) throws IOException {
        if (file == null || tailLines <= 0 || !Files.exists(file)) {
            return new TailResult(List.of(), 0);
        }
        Deque<String> tail = new ArrayDeque<>();
        long total = 0;
        try (java.util.stream.Stream<String> lines = Files.lines(file)) {
            Iterator<String> iterator = lines.iterator();
            while (iterator.hasNext()) {
                total++;
                tail.addLast(iterator.next());
                while (tail.size() > tailLines) {
                    tail.removeFirst();
                }
            }
        }
        return new TailResult(new ArrayList<>(tail), Math.max(0, total - tail.size()));
    }

    public record TailResult(List<String> lines, long omittedLines) {}

    /**
     * Remove completed/failed/killed process entries older than the default retention period.
     *
     * @return number of entries removed
     */
    public int cleanup() {
        return cleanup(DEFAULT_RETENTION);
    }

    /**
     * Remove completed/failed/killed process entries older than the given retention.
     *
     * @return number of entries removed
     */
    public int cleanup(Duration retention) {
        Instant cutoff = Instant.now().minus(retention);
        int removed = 0;

        Iterator<Map.Entry<String, ProcessEntry>> it = processes.entrySet().iterator();
        while (it.hasNext()) {
            ProcessEntry entry = it.next().getValue();
            // Shared mirrors own nothing: their logs belong to the owning session
            // and their removal is driven by coordination eviction, not retention.
            if (entry.getKind() == ProcessKind.SHARED) {
                continue;
            }
            if (!entry.isRunning() && entry.endTime != null && entry.endTime.isBefore(cutoff)) {
                it.remove();
                monitors.remove(entry.getId());
                // Only owned files: a mirror must never delete its owner's log or sidecar.
                try {
                    Files.deleteIfExists(entry.outputFile);
                    Files.deleteIfExists(entry.outputFile.resolveSibling(
                            entry.outputFile.getFileName() + ".transcript.json"));
                } catch (IOException ignored) {}
                removed++;
            }
        }

        if (removed > 0) {
            persistHistory();
        }
        return removed;
    }

    /**
     * Get the output directory for this session's process logs.
     */
    public Path getOutputDir() {
        return outputDir;
    }

    /**
     * Get the session ID this manager is tracking for.
     */
    public String getSessionId() {
        return sessionId;
    }

    /**
     * Kill every process still running under this manager and publish its exit before
     * returning. {@code killProcess}'s real-process branch marks the entry KILLED but,
     * unlike the virtual-process branch, does not call {@link #fireExit}: normally the
     * {@code bg-proc-io} capture thread publishes it once the process's stdout pipe
     * reaches EOF. Callers of this method are about to interrupt that thread, so it
     * publishes here instead, on the calling thread, which is never interrupted.
     * {@code fireExit} is a once-only CAS, so this is a harmless no-op for the
     * virtual-process branch, which already published.
     *
     * <p>Monitors are cleared first so a kill from here never wakes an agent: {@code
     * close()} and the JVM shutdown hook are both terminal, unattended shutdowns, not a
     * user-directed kill.
     */
    private void killAllRunning() {
        monitors.clear();
        monitorListeners.clear();
        for (ProcessEntry entry : processes.values()) {
            if (entry.isRunning() && entry.process != null && entry.process.isAlive()) {
                if (killProcess(entry)) {
                    fireExit(entry);
                }
            }
        }
    }

    /**
     * Shuts down this manager: kills all running processes, publishes each of their
     * exits, shuts down the I/O executor, and removes the JVM shutdown hook to prevent
     * accumulation across multiple sessions. Should be called when the chat session ends.
     */
    @Override
    public void close() {
        stopLaunching();
        pressureMonitor.close();
        stopMaintenance();
        // Kill all running processes and publish their exits. Ones restored from an
        // earlier run are not this run's to stop: they stay recorded as running for a
        // later run to kill.
        killAllRunning();
        persistHistory();
        historyEnabled = false;

        // Bound-wait for any natural-exit publication already in flight (a capture
        // thread past its read loop, e.g. one whose process just exited on its own)
        // before forcing the executor down. shutdownNow() only interrupts; it does not
        // wait, and a killed process's descendant can keep the stdout pipe open past
        // its own exit, so the wait stays bounded rather than joining the thread.
        ioExecutor.shutdown();
        try {
            if (!ioExecutor.awaitTermination(CLOSE_DRAIN_MILLIS, TimeUnit.MILLISECONDS)) {
                ioExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            ioExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        // The log directory can go with its session, so a late writer (a diagnostics
        // sink still registered) must not recreate it.
        closed = true;
        releaseEndedLeases();
        discardUnwrittenReservations();

        // Remove shutdown hook to prevent leak
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException e) {
            // JVM is already shutting down — hook can't be removed, which is fine
        }
    }
}
