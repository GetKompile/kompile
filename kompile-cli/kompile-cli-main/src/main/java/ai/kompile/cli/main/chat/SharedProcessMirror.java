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

package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.coordination.CoordinationLockManager;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.CoordinationActivity;
import ai.kompile.cli.main.coordination.ProcessCoordEntry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Mirrors processes owned by OTHER sessions — published to shared coordination
 * state by, for example, the MCP {@code process} tool running in its own JVM —
 * into this chat session's {@link BackgroundProcessManager} so the activity
 * panel and process browser show the real process trail with live log tails.
 *
 * <p>The mirror is a passive reader: it polls {@link
 * CoordinationStateManager#snapshotProcesses()}, upserts each entry as a
 * {@code SHARED} mirror, prunes mirrors whose coordination entries vanished,
 * and fires the manager's change listeners only when something actually
 * changed (new row, state change, or output-file size movement). Coordination
 * files are never written and owner log files are never deleted.</p>
 *
 * <p>A process that another session launched on this session's behalf (its owner
 * registered this session as its parent) and holds a completion monitor on wakes
 * the {@linkplain #setMonitorListener monitor listener} once when it ends, as a
 * local monitor would. While such a process runs, {@link #owesWake()} is true, so
 * a host that closes when idle can stay open for the wake-up.</p>
 */
public final class SharedProcessMirror implements AutoCloseable {

    /** How often coordination state is re-read. */
    static final Duration DEFAULT_INTERVAL = Duration.ofSeconds(1);

    private final BackgroundProcessManager processes;
    private final CoordinationStateManager coordinator;
    private final String localSessionId;
    private final Duration interval;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean refreshQueued = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** Poll sequencing: passes run one at a time, a scheduled one and {@link #pollOnce()} included. */
    private final Object pollLock = new Object();
    private volatile String pollFailure = "";

    private volatile BackgroundProcessManager.MonitorCallback monitorListener;
    /**
     * Receives the build/lane summary after each pass, only when it changed: which
     * agents are running builds or holding a build lane (a high-memory activity,
     * a named coordination lock) and how many sessions are queued. The summary is
     * empty when nothing is running; a failed computation keeps the last one.
     */
    private volatile Consumer<String> laneSummaryListener;
    /** Only the poll thread reads and writes this. */
    private String lastLaneSummary = "";
    /** Wake-up bookkeeping per mirror key; only a poll touches it, and polls never overlap. */
    private final Map<String, WakeState> wakes = new HashMap<>();
    /** False until the first poll, so a process already over when the chat starts never wakes it. */
    private boolean seeded;
    /** Monitored processes launched for this session that were running at the last pass. */
    private volatile int owedWakes;
    /** Processes launched for this session, monitored or not, that were running at the last pass. */
    private volatile List<SessionProcess> runningForSession = List.of();

    /** Passes in a row an awaited process may be missing before its owner is taken to be gone. */
    private static final int LOST_PASSES = 3;
    private static final Duration STALE_AWAITED_AGE = Duration.ofDays(7);
    private static final ObjectMapper JSON = JsonUtils.standardMapper();

    /** A process this session is waiting on, with what its wake needs if its record vanishes. */
    private record Awaited(String processId, String description, String outputFile,
                           String monitorMessage, Instant startedAt) {
    }

    /** Where the awaited processes are kept for the next chat on this session; null when not kept. */
    private volatile Path awaitedStore;
    /** Monitored processes whose wake this session still owes its agent; only a poll touches it. */
    private Map<String, Awaited> awaited = new LinkedHashMap<>();
    private boolean awaitedLoaded;
    private final Map<String, Integer> awaitedMisses = new HashMap<>();

    /**
     * @param processes       the session-local manager that backs the activity panel
     * @param coordinator     coordination state shared with other CLI/MCP sessions
     * @param localSessionId  this session's id; its own publishes are skipped so a
     *                        locally launched process is never rendered twice
     */
    public SharedProcessMirror(BackgroundProcessManager processes,
                               CoordinationStateManager coordinator,
                               String localSessionId) {
        this(processes, coordinator, localSessionId, DEFAULT_INTERVAL);
    }

    SharedProcessMirror(BackgroundProcessManager processes,
                        CoordinationStateManager coordinator,
                        String localSessionId,
                        Duration interval) {
        this.processes = processes;
        this.coordinator = coordinator;
        this.localSessionId = localSessionId;
        this.interval = interval == null || interval.isNegative() || interval.isZero()
                ? DEFAULT_INTERVAL : interval;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "shared-process-mirror");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Keep on disk which monitored processes this session is waiting on, so the wake survives
     * the session's own process: a chat that restarts is woken for a process that ended while
     * it was down, and for one whose owner is gone. A listener that throws has not taken the
     * wake; it stays awaited and is offered again. Call before {@link #start()}.
     */
    public void keepAwaitedWakes() {
        if (coordinator == null || localSessionId == null || localSessionId.isBlank()) return;
        Path store = coordinator.getProjectRoot().resolve(".kompile").resolve("coordination")
                .resolve("awaited").resolve(localSessionId.replaceAll("[^A-Za-z0-9._-]", "_") + ".json");
        Instant cutoff = Instant.now().minus(STALE_AWAITED_AGE);
        if (Files.isDirectory(store.getParent())) {
            try (DirectoryStream<Path> stores = Files.newDirectoryStream(store.getParent(), "*.json")) {
                for (Path other : stores) {
                    if (!other.equals(store) && Files.getLastModifiedTime(other).toInstant().isBefore(cutoff)) {
                        Files.deleteIfExists(other);
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                // Housekeeping only.
            }
        }
        awaitedStore = store;
    }

    /** Start periodic mirroring. Safe to call once; repeated calls are ignored. */
    public synchronized void start() {
        if (closed.get()) return;
        long millis = Math.max(50L, interval.toMillis());
        scheduler.scheduleWithFixedDelay(this::pollGuarded, millis, millis, TimeUnit.MILLISECONDS);
    }

    /**
     * Run one mirror pass now, after any pass already under way, so it reads
     * coordination state as it stands at the call (also used by tests).
     */
    public void pollOnce() {
        pollGuarded();
    }

    private void pollGuarded() {
        synchronized (pollLock) {
            if (closed.get()) return;
            try {
                refreshQueued.set(false);
                // Cleared first: a pass that keeps the previous state (no snapshot)
                // records why itself, and that must survive the pass.
                pollFailure = "";
                poll();
            } catch (RuntimeException failure) {
                // Mirroring is best-effort observability; never break the host session,
                // but record why so a silent mirror is still diagnosable.
                pollFailure = failure.getClass().getSimpleName()
                        + (failure.getMessage() != null ? ": " + failure.getMessage() : "");
            }
        }
    }

    /** Why the last poll failed, or empty when the last poll succeeded. */
    public String pollFailure() {
        return pollFailure;
    }

    /**
     * Receives the mirror row and a monitor carrying the owner's process id and
     * wake-up message when a monitored process launched on this session's behalf
     * ends. It runs on the poll thread.
     */
    public void setMonitorListener(BackgroundProcessManager.MonitorCallback listener) {
        this.monitorListener = listener;
    }

    /** Register the build/lane summary sink for the top bar; null clears it. */
    public void setLaneSummaryListener(Consumer<String> listener) {
        this.laneSummaryListener = listener;
    }

    private void poll() {
        List<ProcessCoordEntry> entries = coordinator.snapshotProcesses();
        if (entries == null) {
            // Transient coordination failure: keep the previous mirror state and
            // skip pruning so a lost lock race is never mistaken for eviction.
            pollFailure = "coordination snapshot unavailable";
            return;
        }
        Path store = awaitedStore;
        if (store != null && !awaitedLoaded) {
            awaited = loadAwaited(store);
            awaitedLoaded = true;
        }
        Map<String, Awaited> stillAwaited = new LinkedHashMap<>();
        Map<String, String> kept = new HashMap<>();
        List<Wake> due = new ArrayList<>();
        List<SessionProcess> running = new ArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean anyChanged = new java.util.concurrent.atomic.AtomicBoolean(false);
        int owed = 0;
        for (ProcessCoordEntry entry : entries) {
            if (entry == null || entry.getProcessId() == null || entry.getProcessId().isBlank()) {
                continue;
            }
            if (entry.getSessionId() != null && entry.getSessionId().equals(localSessionId)) {
                // This session owns the entry and renders it through its own
                // manager already; mirroring it would draw the row twice.
                continue;
            }
            String key = mirrorKey(entry);
            kept.put(key, entry.getProcessId());
            if (awaited.containsKey(key)) {
                // This session saw it running, in this chat or in the one before it.
                wakes.computeIfAbsent(key, ignored -> new WakeState(true)).eligible = true;
            }
            BackgroundProcessManager.ProcessEntry mirrored = processes.upsertShared(
                    key,
                    entry.getCommand(),
                    describe(entry),
                    entry.getPid(),
                    entry.getStartedAt(),
                    mirrorState(entry),
                    entry.getExitCode(),
                    entry.getEndedAt(),
                    ownerOutputFile(entry),
                    metadata(entry),
                    anyChanged);
            if (mirrored != null) {
                // Work the owner runs for this chat (its MCP server's task, subagent and
                // process calls) is this chat's to stop: Delete asks the owner to stop it.
                processes.setSharedCanceller(key, launchedForThisSession(entry)
                        ? ignored -> coordinator.requestProcessCancel(
                                entry.getSessionId(), entry.getProcessId(), localSessionId)
                        : null);
                // An explicit monitor this session's agent took on the shared process
                // beats the owner's publication: one wake per exit, carrying the
                // agent's own instructions under the owner's id its tools know.
                BackgroundProcessManager.ProcessMonitor held = null;
                if (!mirrored.isRunning()) {
                    held = processes.getMonitor(key);
                    if (held != null) processes.removeMonitor(key);
                }
                if (held != null) {
                    due.add(new Wake(mirrored, new BackgroundProcessManager.ProcessMonitor(
                            firstNonBlank(entry.getProcessId(), held.processId()),
                            held.message(), held.createdAt()), null, null));
                    wakes.computeIfAbsent(key, ignored -> new WakeState(seeded)).woken = true;
                } else if (dueForWake(key, entry)) {
                    due.add(new Wake(mirrored, new BackgroundProcessManager.ProcessMonitor(
                            entry.getProcessId(), entry.getMonitorMessage(), Instant.now()),
                            key, describeAwaited(entry)));
                }
                if (store != null && awaitsWake(key, entry)) {
                    stillAwaited.put(key, describeAwaited(entry));
                }
                if (mirrored.isRunning()
                        && (processes.getMonitor(key) != null || awaitsWake(key, entry))) {
                    owed++;
                }
            }
            if (entry.isRunningState() && localSessionId != null
                    && localSessionId.equals(entry.getParentSessionId())) {
                running.add(new SessionProcess(entry.getProcessId(), entry.getPid(), label(entry)));
            }
        }
        // An owner session that died takes its coordination entry with it. A mirror
        // held under a completion monitor must still end with a wake, or the agent
        // waits forever on a process that can never report a terminal state.
        for (BackgroundProcessManager.ProcessMonitor held : processes.listMonitors()) {
            String key = held.processId();
            if (!key.startsWith("shared-") || kept.containsKey(key)) continue;
            BackgroundProcessManager.ProcessEntry lost = processes.markSharedLost(key);
            if (lost == null) continue;
            processes.removeMonitor(key);
            due.add(new Wake(lost, new BackgroundProcessManager.ProcessMonitor(
                    firstNonBlank(lost.getMetadata().get("sharedProcessId"), key),
                    held.message(), held.createdAt()), null, null));
            wakes.computeIfAbsent(key, ignored -> new WakeState(seeded)).woken = true;
        }
        // An awaited process whose owner no longer reports it can never show a terminal state:
        // the owner went away, taking its entries with it. The agent is told instead of left
        // waiting. A few passes of grace cover an entry that is only briefly unreadable.
        for (Map.Entry<String, Awaited> waiting : awaited.entrySet()) {
            String key = waiting.getKey();
            if (kept.containsKey(key)) {
                awaitedMisses.remove(key);
                continue;
            }
            WakeState state = wakes.get(key);
            if (state != null && state.woken) continue;
            if (awaitedMisses.merge(key, 1, Integer::sum) < LOST_PASSES) {
                stillAwaited.put(key, waiting.getValue());
                continue;
            }
            awaitedMisses.remove(key);
            Wake lost = lostWake(key, waiting.getValue());
            if (lost == null) stillAwaited.put(key, waiting.getValue());
            else due.add(lost);
        }
        if (processes.pruneSharedEntries(kept.keySet())) {
            anyChanged.set(true);
        }
        if (anyChanged.get()) {
            processes.notifySharedChange();
        }
        wakes.keySet().retainAll(kept.keySet());
        seeded = true;
        BackgroundProcessManager.MonitorCallback listener = monitorListener;
        for (Wake wake : due) {
            boolean taken = false;
            if (listener != null) {
                try {
                    listener.onMonitoredProcessExit(wake.entry(), wake.monitor());
                    taken = true;
                } catch (RuntimeException ignored) {
                    // As for local monitors: a failed wake-up must not stop mirroring.
                }
            }
            if (!taken && store != null && wake.key() != null) {
                // Nobody took it: it stays awaited, here and on disk, and is offered again.
                stillAwaited.put(wake.key(), wake.awaited());
                WakeState state = wakes.get(wake.key());
                if (state != null) state.woken = false;
            }
        }
        if (store != null) {
            boolean changed = !stillAwaited.equals(awaited);
            awaited = stillAwaited;
            if (changed) saveAwaited(store);
        }
        // Updated only after the wake-ups went out, so a host that sees nothing owed
        // has already been handed every wake-up this pass found.
        owedWakes = owed;
        runningForSession = List.copyOf(running);
        updateLaneSummary(entries);
    }

    /** Compute this pass's build/lane summary and hand it to the listener only when it changed. */
    private void updateLaneSummary(List<ProcessCoordEntry> entries) {
        Consumer<String> listener = laneSummaryListener;
        if (listener == null) return;
        String summary;
        try {
            summary = laneSummary(entries);
        } catch (IOException | RuntimeException unavailable) {
            // Keep the last summary; the next pass retries.
            return;
        }
        if (summary.equals(lastLaneSummary)) return;
        lastLaneSummary = summary;
        try {
            listener.accept(summary);
        } catch (RuntimeException ignored) {
            // A failed redraw must never break mirroring.
        }
    }

    /**
     * Which agents are running builds or holding a build lane, as one compact line
     * for the top bar, or empty when nothing is running and nothing is queued:
     * {@code ⚒ build qwen-coder(mvn -pl :cli) · lane BUILD@claude-orch · lock build@cli-a1b2 · +2 queued}.
     */
    private String laneSummary(List<ProcessCoordEntry> entries) throws IOException {
        Map<String, String> builds = new LinkedHashMap<>();
        for (ProcessCoordEntry entry : entries) {
            if (entry == null || !entry.isRunningState() || !isBuildCommand(entry.getCommand())) continue;
            builds.putIfAbsent(displayAgent(entry) + "\u0000" + shortCommand(entry.getCommand()),
                    displayAgent(entry) + "(" + shortCommand(entry.getCommand()) + ")");
        }
        List<String> lane = new ArrayList<>();
        for (CoordinationActivity activity : coordinator.queryHighMemoryActivities()) {
            if (activity == null) continue;
            lane.add(shortLabel(activity.getKind()) + "@"
                    + shortAgent(firstNonBlank(activity.getAgentName(), activity.getSessionId())));
        }
        List<String> locks = new ArrayList<>();
        int queued = coordinator.queryHighMemoryWaiters().size();
        for (CoordinationLockManager.LockState state : coordinator.namedLocks().query()) {
            if (state == null || state.getHolder() == null) continue;
            locks.add(shortLabel(state.getName()) + "@" + shortAgent(firstNonBlank(
                    state.getHolder().getLabel(), state.getHolder().getOwner())));
            queued += state.getWaiters() == null ? 0 : state.getWaiters().size();
        }
        if (builds.isEmpty() && lane.isEmpty() && locks.isEmpty()) return "";
        List<String> parts = new ArrayList<>();
        if (!builds.isEmpty()) parts.add("build " + String.join(" ", builds.values()));
        if (!lane.isEmpty()) parts.add("lane " + String.join(" ", lane));
        if (!locks.isEmpty()) parts.add("lock " + String.join(" ", locks));
        if (queued > 0) parts.add("+" + queued + " queued");
        return String.join(" \u00b7 ", parts);
    }

    /** Maven/Gradle/make/cargo-style build commands, plus explicit build scripts. */
    private static final Pattern BUILD_COMMAND = Pattern.compile(
            "(?i)(^|[\"'\\s/])(mvnw?|gradlew?|make|cmake|ninja|cargo|bazel|buck|sbt|ant|javac)(\\s|$)"
                    + "|(?i)(^|[\"'\\s/])[\\w./-]*build[\\w.-]*\\.sh(\\s|$)");

    private static boolean isBuildCommand(String command) {
        return command != null && BUILD_COMMAND.matcher(command).find();
    }

    /** The publishing agent, else its role, else its session id — compact. */
    private static String displayAgent(ProcessCoordEntry entry) {
        String agent = entry.getAgentName();
        if (agent == null || agent.isBlank() || "unknown".equalsIgnoreCase(agent.strip())) {
            String role = entry.getRoleName();
            agent = role != null && !role.isBlank() ? role : entry.getSessionId();
        }
        return shortAgent(agent);
    }

    private static String shortAgent(String agent) {
        String flat = agent == null ? "" : agent.replaceAll("\\s+", " ").strip();
        if (flat.isEmpty()) return "?";
        return flat.length() <= 18 ? flat : flat.substring(0, 17) + "…";
    }

    private static String shortLabel(String label) {
        String flat = label == null ? "" : label.replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
        if (flat.length() > 10) flat = flat.substring(0, 9) + "…";
        return flat;
    }

    private static String shortCommand(String command) {
        String flat = command == null ? "" : command.replaceAll("\\s+", " ").strip();
        if (flat.length() > 28) flat = flat.substring(0, 27) + "…";
        return flat;
    }

    /**
     * Whether a monitored process launched on this session's behalf was still
     * running at the last pass, so its end will wake this session. A pass
     * delivers the wake-ups it finds due before it updates this. A closed mirror
     * owes nothing: it will not wake anyone.
     */
    public boolean owesWake() {
        return !closed.get() && owedWakes > 0;
    }

    /**
     * Processes other sessions launched on this session's behalf (their owners
     * registered this session as their parent) that were running at the last
     * pass, monitored or not. Such a process ends with its owner: the jobs
     * Kompile's MCP server runs for this session's agent stop when that server
     * stops. A closed mirror reports none.
     */
    public List<SessionProcess> runningForSession() {
        return closed.get() ? List.of() : runningForSession;
    }

    /** A process launched on this session's behalf: its owner's id for it, its pid and its label. */
    public record SessionProcess(String processId, long pid, String label) {
    }

    /**
     * Project a coordination entry into the local process manager as a mirror row
     * before the next poll sees it, so a completion monitor can attach at once.
     * The next pass refreshes or keeps the row under the same key.
     *
     * @return the projected mirror row
     */
    public static BackgroundProcessManager.ProcessEntry projectShared(
            BackgroundProcessManager processes, ProcessCoordEntry entry) {
        String key = mirrorKey(entry);
        return processes.upsertShared(key, entry.getCommand(), describe(entry),
                entry.getPid(), entry.getStartedAt(), mirrorState(entry),
                entry.getExitCode(), entry.getEndedAt(),
                ownerOutputFile(entry), metadata(entry));
    }

    /**
     * True once per entry: when a process this session is the parent of ends while
     * its owner monitors it. Only an entry seen running, or first seen after the
     * first poll, can wake, and the monitor flag may land after the exit.
     */
    private boolean dueForWake(String key, ProcessCoordEntry entry) {
        WakeState state = wakes.computeIfAbsent(key, ignored -> new WakeState(seeded));
        if (entry.isRunningState()) state.eligible = true;
        if (state.woken || !state.eligible || !entry.isTerminalState() || !entry.isMonitored()
                || localSessionId == null || !localSessionId.equals(entry.getParentSessionId())) {
            return false;
        }
        state.woken = true;
        return true;
    }

    /** True while a process this session is the parent of runs under its owner's monitor. */
    private boolean awaitsWake(String key, ProcessCoordEntry entry) {
        WakeState state = wakes.get(key);
        return state != null && !state.woken && entry.isRunningState() && entry.isMonitored()
                && localSessionId != null && localSessionId.equals(entry.getParentSessionId());
    }

    private static final class WakeState {
        boolean eligible;
        boolean woken;

        WakeState(boolean eligible) {
            this.eligible = eligible;
        }
    }

    /** {@code key} and {@code awaited} are set for a wake that can be offered again if nobody takes it. */
    private record Wake(BackgroundProcessManager.ProcessEntry entry,
                        BackgroundProcessManager.ProcessMonitor monitor,
                        String key, Awaited awaited) {
    }

    private static Awaited describeAwaited(ProcessCoordEntry entry) {
        Path output = ownerOutputFile(entry);
        return new Awaited(entry.getProcessId(), label(entry), output == null ? null : output.toString(),
                entry.getMonitorMessage() == null ? "" : entry.getMonitorMessage(), entry.getStartedAt());
    }

    /** The wake for an awaited process whose owner stopped reporting it; null when it cannot be built yet. */
    private Wake lostWake(String key, Awaited waited) {
        Path output = null;
        try {
            if (waited.outputFile() != null) output = Paths.get(waited.outputFile());
        } catch (RuntimeException invalid) {
            // The wake still goes out, without a log to point at.
        }
        BackgroundProcessManager.ProcessEntry row = processes.upsertShared(key, waited.description(),
                waited.description() + " (its owner no longer reports it)", -1L,
                waited.startedAt() == null ? Instant.now() : waited.startedAt(),
                BackgroundProcessManager.ProcessState.KILLED, null, Instant.now(), output,
                Map.of("sharedProcessId", waited.processId()));
        if (row == null) return null;
        return new Wake(row, new BackgroundProcessManager.ProcessMonitor(
                waited.processId(), waited.monitorMessage(), Instant.now()), key, waited);
    }

    private static Map<String, Awaited> loadAwaited(Path store) {
        Map<String, Awaited> loaded = new LinkedHashMap<>();
        try {
            if (!Files.isRegularFile(store)) return loaded;
            for (JsonNode row : JSON.readTree(store.toFile()).path("awaited")) {
                String key = row.path("key").asText("");
                String processId = row.path("processId").asText("");
                if (key.isBlank() || processId.isBlank()) continue;
                Instant started = null;
                try {
                    if (row.hasNonNull("startedAt")) started = Instant.parse(row.path("startedAt").asText());
                } catch (RuntimeException malformed) {
                    // The wake does not need it.
                }
                loaded.put(key, new Awaited(processId, row.path("description").asText("shared process"),
                        row.hasNonNull("outputFile") ? row.path("outputFile").asText() : null,
                        row.path("monitorMessage").asText(""), started));
            }
        } catch (IOException | RuntimeException unreadable) {
            // Nothing is carried over; processes seen running from now on are tracked afresh.
        }
        return loaded;
    }

    private void saveAwaited(Path store) {
        try {
            if (awaited.isEmpty()) {
                Files.deleteIfExists(store);
                return;
            }
            ObjectNode root = JSON.createObjectNode().put("version", 1);
            ArrayNode rows = root.putArray("awaited");
            awaited.forEach((key, waited) -> {
                ObjectNode row = rows.addObject().put("key", key).put("processId", waited.processId())
                        .put("description", waited.description())
                        .put("monitorMessage", waited.monitorMessage());
                if (waited.outputFile() != null) row.put("outputFile", waited.outputFile());
                if (waited.startedAt() != null) row.put("startedAt", waited.startedAt().toString());
            });
            Files.createDirectories(store.getParent());
            Path temp = store.resolveSibling(store.getFileName() + ".tmp");
            JSON.writeValue(temp.toFile(), root);
            Files.move(temp, store, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException ignored) {
            // This chat still wakes from memory; only a later chat would miss it.
        }
    }

    /** Stable per-owner mirror id: coordination ids can collide across sessions. */
    private static String mirrorKey(ProcessCoordEntry entry) {
        String owner = entry.getSessionId() == null || entry.getSessionId().isBlank()
                ? "unknown" : entry.getSessionId();
        return "shared-" + owner + "-" + entry.getProcessId();
    }

    private static String describe(ProcessCoordEntry entry) {
        String label = label(entry);
        String owner = entry.getAgentName() != null && !entry.getAgentName().isBlank()
                ? entry.getAgentName() : entry.getSessionId();
        return owner == null || owner.isBlank() ? label : label + " · " + truncate(owner, 24);
    }

    /** The entry's description, else its command, else a placeholder. */
    private static String label(ProcessCoordEntry entry) {
        String label = entry.getDescription();
        if (label == null || label.isBlank()) {
            label = entry.getCommand();
        }
        if (label == null || label.isBlank()) {
            label = "shared process";
        }
        return label;
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, Math.max(1, max - 1)) + "…";
    }

    /**
     * A live entry whose owner registered this session as its parent. A tool-call log
     * stands for a shell/build call still running on the owner, whose stop handler
     * aborts that call. A backgrounded tool call is not a process-manager entry on the
     * owner (its delegated subagents publish their own stoppable rows), so it stays
     * inspect-only.
     */
    private boolean launchedForThisSession(ProcessCoordEntry entry) {
        return localSessionId != null && !localSessionId.isBlank()
                && localSessionId.equals(entry.getParentSessionId())
                && entry.getSessionId() != null && !entry.getSessionId().isBlank()
                && !entry.isTerminalState()
                && !"background-task".equals(entry.getKind());
    }

    private static BackgroundProcessManager.ProcessState mirrorState(ProcessCoordEntry entry) {
        if (entry.isTerminalState()) {
            String normalized = entry.getState() == null ? "" : entry.getState().trim();
            return switch (normalized.toUpperCase(Locale.ROOT)) {
                case "COMPLETED" -> BackgroundProcessManager.ProcessState.COMPLETED;
                case "FAILED" -> BackgroundProcessManager.ProcessState.FAILED;
                case "KILLED", "LOST" -> BackgroundProcessManager.ProcessState.KILLED;
                default -> BackgroundProcessManager.ProcessState.FAILED;
            };
        }
        return BackgroundProcessManager.ProcessState.RUNNING;
    }

    private static Map<String, String> metadata(ProcessCoordEntry entry) {
        Map<String, String> metadata = new HashMap<>();
        if (entry.getMetadata() != null) {
            for (String key : List.of("model", "vendor", "authentication", "thinking", "input_tokens",
                    "output_tokens", "cache_read_tokens", "cache_creation_tokens", "total_tokens",
                    "stream_output_tokens", "tool_uses", "context_tokens", "transcript_file", "transcript_revision",
                    "active_ms", "budget_pct", "time_limit_min", "budget_state",
                    BackgroundProcessManager.TERMINATION_REASON)) {
                String value = entry.getMetadata().get(key);
                if (value != null) metadata.put(key, value);
            }
        }
        metadata.put("ownerSessionId", safe(entry.getSessionId()));
        // The browser is project-wide; transcript cards must retain the narrower
        // chat ownership established when the owner's MCP session registered.
        metadata.put("parentSessionId", safe(entry.getParentSessionId()));
        metadata.put("sharedProcessId", safe(entry.getProcessId()));
        if (entry.getAgentName() != null && !entry.getAgentName().isBlank()) {
            metadata.put("ownerAgent", entry.getAgentName());
        }
        if (entry.getRoleName() != null && !entry.getRoleName().isBlank()) {
            metadata.put("ownerRole", entry.getRoleName());
        }
        if (entry.getKind() != null && !entry.getKind().isBlank()) {
            metadata.put("kind", entry.getKind());
        }
        if (entry.getResourceClass() != null && !entry.getResourceClass().isBlank()) {
            metadata.put("resourceClass", entry.getResourceClass());
        }
        metadata.put("source", "coordination");
        return Map.copyOf(metadata);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second == null ? "" : second;
    }

    /** Resolve the owner's durable log path; missing/unreadable paths are skipped. */
    private static Path ownerOutputFile(ProcessCoordEntry entry) {
        String raw = entry.getOutputFile();
        if (raw == null || raw.isBlank()) return null;
        try {
            Path path = Paths.get(raw);
            return Files.isRegularFile(path) ? path : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /** Total output-file bytes across current mirrors (diagnostics/tests). */
    public long mirroredOutputBytes() throws IOException {
        long total = 0L;
        List<BackgroundProcessManager.ProcessEntry> mirrored = new ArrayList<>();
        for (BackgroundProcessManager.ProcessEntry entry : processes.listAll()) {
            if (entry.getKind() == BackgroundProcessManager.ProcessKind.SHARED
                    && entry.getOutputFile() != null) {
                mirrored.add(entry);
            }
        }
        for (BackgroundProcessManager.ProcessEntry entry : mirrored) {
            total += Files.size(entry.getOutputFile());
        }
        return total;
    }

    /** IDs currently mirrored (diagnostics/tests). */
    public Set<String> mirroredIds() {
        return processes.listAll().stream()
                .filter(entry -> entry.getKind() == BackgroundProcessManager.ProcessKind.SHARED)
                .map(BackgroundProcessManager.ProcessEntry::getId)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        scheduler.shutdownNow();
    }
}
