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
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.tools.ResourcePolicy;
import ai.kompile.cli.main.project.LocalSubprocessWatchdog;
import ai.kompile.project.KompileProjectStore;
import ai.kompile.utils.FormatUtils;
import ai.kompile.utils.StringUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * File-based message bus and coordination state manager for multi-agent environments.
 *
 * <p>All state is persisted as individual JSON files under
 * {@code <projectRoot>/.kompile/coordination/}. Cross-process safety is achieved
 * via a {@link FileLock} on a sentinel file during mutations (held for
 * milliseconds only). Edit locks are advisory for callers without an agent identity —
 * they warn of conflicts but do not block writes; an edit made under an agent identity is
 * guarded ({@link #guardAgentEdit}) and is refused on a file another live owner holds.
 *
 * <p>A daemon heartbeat thread updates the current session's agent file and
 * edit lock files every 30 seconds. It also heartbeats user-wide high-memory
 * activity reservations so builds, tests, and crawls can coordinate before launch.
 * Stale entries (past TTL) are lazily evicted on query operations.
 */
public class CoordinationStateManager {

    private static final int DEFAULT_EDIT_TTL_SECONDS = 60;
    private static final int DEFAULT_AGENT_TTL_SECONDS = 120;
    private static final int DEFAULT_PROCESS_TTL_SECONDS = 120;
    private static final int DEFAULT_TERMINAL_PROCESS_TTL_SECONDS = 900;
    /**
     * How long a dead PID may stay RUNNING while its owner session is alive but has not yet
     * published the exit. The owner copies the job's output before it records the exit, and
     * that has trailed the job by 40-110 s under swap or filesystem pressure; promoting
     * sooner announced finished builds as lost.
     */
    private static final Duration PROCESS_EXIT_RECONCILIATION_GRACE = Duration.ofSeconds(120);
    /**
     * How old a heartbeat may get before a session whose PID is still alive counts as ended.
     * A stalled JVM misses heartbeats without having gone anywhere; a reused PID must not
     * keep a dead session forever.
     */
    private static final Duration STALLED_AGENT_LIMIT = Duration.ofMinutes(10);
    private static final long PROCESS_LIFECYCLE_LOCK_WAIT_MS = 500L;
    private static final int DEFAULT_MESSAGE_TTL_SECONDS = 86_400;
    private static final int MAX_MESSAGE_BYTES = 65_536;
    private static final int MAX_MESSAGE_RESULTS = 100;
    private static final int HEARTBEAT_INTERVAL_SECONDS = 30;
    /** {@link #requireSafeComponent} bound; lock ids double as file-name components. */
    private static final int MAX_COMPONENT_LENGTH = 160;
    /** Longest sanitized agent-name component embedded in an agent-scoped lock id. */
    private static final int MAX_OWNER_AGENT_LENGTH = 64;
    /**
     * Bounded wait for every edit-lock operation that must not silently fail on a busy
     * coordinator: owner-checked releases, agent-scoped acquires, the agent edit guard and
     * lease renewal.
     * A caller that cannot get the coordinator lock within it gets an explicit busy outcome.
     */
    private static final long EDIT_LOCK_WAIT_MS = 500L;
    /** Bounded wait for releasing an ended agent's locks before the unlocked fallback. */
    private static final long AGENT_RELEASE_LOCK_WAIT_MS = 2_000L;
    /**
     * Shortest agent lease: two heartbeat intervals, so an agent pausing between turns (a
     * long model response, a build) does not lose its locks to a too-aggressive setting.
     */
    private static final Duration MIN_AGENT_LEASE = Duration.ofSeconds(2L * HEARTBEAT_INTERVAL_SECONDS);
    /** Upper bound of the lease-renewal write throttle (see {@link #renewAgentLease}). */
    private static final Duration MAX_LEASE_RENEW_SLACK = Duration.ofSeconds(15);
    private static final Set<PosixFilePermission> OWNER_DIRECTORY_PERMISSIONS =
            PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> OWNER_FILE_PERMISSIONS =
            PosixFilePermissions.fromString("rw-------");

    private final Path projectRoot;
    private final Path coordinationDir;
    private final Path editsDir;
    private final Path agentsDir;
    private final Path processesDir;
    private final Path messagesDir;
    /**
     * Stop requests for published processes, one directory per owning session
     * ({@code <owner>/<processId>.json}). See {@link #requestProcessCancel}.
     */
    private final Path cancelRequestsDir;
    /** Stops one of this session's published processes by id; null until the owner installs it. */
    private volatile Predicate<String> processCancelHandler;
    /**
     * Ack journal root ({@code YYYY-MM.jsonl} per month). The mailbox deletes a message on
     * acknowledgment, so this is the only record that it was acked and how long that took; see
     * {@link #acknowledgeMessage(String)}.
     */
    private final Path messageAcksDir;
    /** Serializes this JVM's journal appends; cross-JVM appends rely on O_APPEND atomicity. */
    private final Object ackJournalLock = new Object();
    /**
     * Per-session sequence counters: {@code <session>.sent.json} (target -> last sequence this
     * session sent it) and {@code <session>.received.json} (sender -> highest sequence this
     * session acknowledged). A receiver uses them to tell that an earlier message never arrived.
     */
    private final Path messageSequenceDir;
    private static final String SENT_SEQUENCES = ".sent.json";
    private static final String RECEIVED_SEQUENCES = ".received.json";
    private static final int MAX_SEQUENCE_PEERS = 512;
    private final Object sequenceLock = new Object();
    /**
     * Broadcast topic subscriptions: {@code subscriptions.json} maps a mailbox id to the
     * topic names it wants delivered. A {@code broadcast_message} with a topic reaches only
     * subscribed mailboxes; without a topic it still reaches every active peer.
     */
    private final Path subscriptionsPath;
    private static final int MAX_TOPIC_SUBSCRIPTIONS = 16;
    private final Object subscriptionLock = new Object();
    /** Per sending identity (this session or a subagent it hosts): target → last sequence. */
    private final Map<String, Map<String, Long>> sentSequences = new HashMap<>();
    /** Per receiving mailbox (this session or a subagent it hosts): sender → last sequence. */
    private final Map<String, Map<String, Long>> receivedSequences = new HashMap<>();
    /**
     * In-process subagents this session hosts on the bus while they run. Each has its own
     * agent file and mailbox; the heartbeat keeps their presence alive with this session's.
     */
    private final Set<String> hostedAgents = ConcurrentHashMap.newKeySet();
    private final Path corruptDir;
    private final Path lockFile;
    private final String sessionId;
    private final ObjectMapper mapper;
    private final SystemActivityCoordinator systemActivityCoordinator;
    private final ActivityWaitRegistry activityWaits = new ActivityWaitRegistry();
    private final EditLockMonitorRegistry editLockMonitors;
    private final HostWakeOutbox wakeOutbox = new HostWakeOutbox(this);
    /** Retries, sender wakes and owed replies for agent mail; see {@link MessageDeliveryTracker}. */
    private final MessageDeliveryTracker deliveryTracker;
    /** How often this session follows up the mail it sent. */
    private static final int DELIVERY_SWEEP_SECONDS = 10;
    /** How often this session looks for stop requests addressed to its published processes. */
    private static final long CANCEL_REQUEST_POLL_MILLIS = 500L;
    private final CoordinationLockManager namedLocks;
    private final ScheduledExecutorService heartbeatExecutor;
    private final Object agentEntryLock = new Object();
    private final Set<String> ownedLockIds = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Consumer<String>> warningSink = new AtomicReference<>();
    private volatile boolean shutdown = false;
    private final Thread shutdownHook;
    /** Parent session of the registered agent, stamped on every process it publishes. */
    private volatile String registeredParentSessionId;
    private volatile String registeredToolSessionId;
    private volatile boolean wakeBridgeAdvertised;
    /** Lease of an agent-owned edit lock (from {@link HarnessConfig#getEditLockLeaseSeconds()}). */
    private final Duration agentLease;
    /**
     * Harness enforcement mode for file-mutating tools ({@code edit}, {@code write},
     * {@code edit_batch}, {@code edit_patch}, {@code patch}, LSP rename, shell file-writes),
     * resolved ONCE at construction from {@link EditEnforcement#fromConfig(String)} with
     * {@link HarnessConfig#getEditCoordinationMode()}. Fixed per session on purpose: a
     * mid-session mode change would let a caller act on a lock decision that a mode flip
     * invalidates a moment later.
     */
    private final EditEnforcement editEnforcement;
    /**
     * Renewal write throttle. Every persisted lease end is {@code activity + lease + slack},
     * and a lock is rewritten only when its persisted end (read from disk inside the
     * coordinator critical section) is less than {@code now + lease}; so the lease never ends
     * earlier than {@code lease} after the agent's last activity, while a busy agent writes
     * its lock files at most once per slack.
     */
    private final Duration leaseRenewSlack;
    /** Time source for agent leases; the system UTC clock outside tests. */
    private final Clock leaseClock;
    /**
     * Test seam: run once per bounded coordinator-lock wait, when the first attempt finds the
     * lock busy and the caller starts waiting. Lets tests synchronise on "the caller is now
     * blocked on the coordinator" with a latch instead of sleeping. Null in production.
     */
    private volatile Runnable coordinatorBusyObserver;
    /**
     * The bounded coordinator wait of edit-lock operations; {@link #EDIT_LOCK_WAIT_MS} outside
     * tests. Tests that hold the coordinator while asserting on blocked callers raise it so
     * the callers cannot time out before the test lets them go.
     */
    private volatile long editLockWaitMillis = EDIT_LOCK_WAIT_MS;

    /**
     * Create a new coordination state manager.
     *
     * @param workDir   the project working directory
     * @param sessionId unique session identifier for this MCP server instance
     * @param mapper    Jackson ObjectMapper (will be configured for Instant support)
     */
    public CoordinationStateManager(Path workDir, String sessionId, ObjectMapper mapper) {
        this(workDir, sessionId, mapper, SystemActivityCoordinator.defaultStateRoot());
    }

    /**
     * Create a manager with an explicit user-wide activity state root. The overload is
     * primarily useful for isolated harnesses and tests; production callers share the
     * default root under {@code ~/.kompile/coordination/system}.
     */
    public CoordinationStateManager(Path workDir, String sessionId, ObjectMapper mapper,
                                    Path systemActivityStateRoot) {
        this(workDir, sessionId, mapper, systemActivityStateRoot, configuredAgentLease(),
                Clock.systemUTC());
    }

    /**
     * Create a manager with an explicit agent edit-lock lease and lease clock. Production
     * callers take the lease from {@code ~/.kompile/harness-config.json}
     * ({@code editLockLeaseSeconds}); tests pass a controllable clock.
     *
     * @param agentLease lease of an agent-owned edit lock; null means the configured default,
     *                   and anything shorter than 60 seconds is raised to 60 seconds
     * @param leaseClock time source for agent leases only (session heartbeats use wall time)
     */
    public CoordinationStateManager(Path workDir, String sessionId, ObjectMapper mapper,
                                    Path systemActivityStateRoot, Duration agentLease,
                                    Clock leaseClock) {
        Duration lease = agentLease == null ? configuredAgentLease() : agentLease;
        this.agentLease = lease.compareTo(MIN_AGENT_LEASE) < 0 ? MIN_AGENT_LEASE : lease;
        this.editEnforcement = EditEnforcement.fromConfig(
                HarnessConfig.load(mapper).getEditCoordinationMode());
        Duration quarter = this.agentLease.dividedBy(4);
        this.leaseRenewSlack = quarter.compareTo(MAX_LEASE_RENEW_SLACK) < 0
                ? quarter : MAX_LEASE_RENEW_SLACK;
        this.leaseClock = Objects.requireNonNull(leaseClock, "leaseClock");
        Path normalizedWorkDir = Objects.requireNonNull(workDir, "workDir")
                .toAbsolutePath().normalize();
        this.projectRoot = new KompileProjectStore().findProjectRoot(normalizedWorkDir)
                .orElse(normalizedWorkDir);
        this.coordinationDir = projectRoot.resolve(".kompile").resolve("coordination");
        this.editsDir = coordinationDir.resolve("edits");
        this.agentsDir = coordinationDir.resolve("agents");
        this.processesDir = coordinationDir.resolve("processes");
        this.messagesDir = coordinationDir.resolve("messages");
        this.cancelRequestsDir = coordinationDir.resolve("cancel-requests");
        this.messageAcksDir = coordinationDir.resolve("message-acks");
        this.messageSequenceDir = coordinationDir.resolve("message-seq");
        this.subscriptionsPath = coordinationDir.resolve("subscriptions.json");
        this.corruptDir = coordinationDir.resolve("corrupt");
        this.lockFile = coordinationDir.resolve(".coordinator.lock");
        this.sessionId = requireSafeComponent(sessionId, "sessionId");

        // Configure mapper for java.time.Instant serialization
        this.mapper = mapper.copy();
        this.mapper.registerModule(new JavaTimeModule());
        this.mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.systemActivityCoordinator = new SystemActivityCoordinator(
                Objects.requireNonNull(systemActivityStateRoot, "systemActivityStateRoot"),
                projectRoot, this.sessionId, this.mapper, this::notifyWarning);
        // A cancelled or expired last watch gives up this host's place in the user-wide line.
        this.activityWaits.setDrainedListener(this.systemActivityCoordinator::leaveQueue);
        // Weighted admission's measured rule: host MemAvailable and each admitted job's tree RSS.
        this.systemActivityCoordinator.setMeasuredProbe(LocalSubprocessWatchdog::hostAvailableRamMb,
                activity -> activity.getProcessPid() > 0
                        ? ProcessHandle.of(activity.getProcessPid()).map(LocalSubprocessWatchdog::treeRssMb).orElse(-1L)
                        : -1L);
        // Lock monitors read the ACTIVE lock ledger (path -> lockId); an unreadable read
        // returns null so a monitor fails closed instead of reporting a phantom release.
        this.editLockMonitors = new EditLockMonitorRegistry(this::readActiveLockLedger);
        this.namedLocks = new CoordinationLockManager(
                coordinationDir.resolve("locks"), this.mapper, this::sendLockNotice);
        this.deliveryTracker = new MessageDeliveryTracker(this, this.mapper, coordinationDir);

        // Ensure directories exist
        try {
            Files.createDirectories(editsDir);
            Files.createDirectories(agentsDir);
            Files.createDirectories(processesDir);
            Files.createDirectories(messagesDir);
            Files.createDirectories(corruptDir);
            hardenPermissions(coordinationDir, OWNER_DIRECTORY_PERMISSIONS);
            hardenPermissions(editsDir, OWNER_DIRECTORY_PERMISSIONS);
            hardenPermissions(agentsDir, OWNER_DIRECTORY_PERMISSIONS);
            hardenPermissions(processesDir, OWNER_DIRECTORY_PERMISSIONS);
            hardenPermissions(messagesDir, OWNER_DIRECTORY_PERMISSIONS);
            hardenPermissions(corruptDir, OWNER_DIRECTORY_PERMISSIONS);
        } catch (IOException e) {
            notifyWarning("[Coordination] Warning: Could not create coordination directories: " + e.getMessage());
        }

        // Start heartbeat daemon
        this.heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "coord-heartbeat-" + sessionId);
            t.setDaemon(true);
            return t;
        });
        this.heartbeatExecutor.scheduleAtFixedRate(
                this::heartbeat,
                HEARTBEAT_INTERVAL_SECONDS,
                HEARTBEAT_INTERVAL_SECONDS,
                TimeUnit.SECONDS
        );
        this.heartbeatExecutor.scheduleWithFixedDelay(
                this::sweepDeliveries,
                DELIVERY_SWEEP_SECONDS,
                DELIVERY_SWEEP_SECONDS,
                TimeUnit.SECONDS
        );
        // A user's Delete on a mirrored row should stop the work within a second or so.
        this.heartbeatExecutor.scheduleWithFixedDelay(
                this::drainProcessCancelRequests,
                CANCEL_REQUEST_POLL_MILLIS,
                CANCEL_REQUEST_POLL_MILLIS,
                TimeUnit.MILLISECONDS
        );
        // SIGTERM/System.exit do not unwind the REPL's finally blocks.
        this.shutdownHook = new Thread(this::shutdown, "coord-shutdown-" + sessionId);
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    /**
     * Create a manager for CLI-only use (no heartbeat, read-only queries).
     */
    public static CoordinationStateManager forCli(Path workDir) {
        return forCli(workDir, "cli-" + System.currentTimeMillis(), JsonUtils.standardMapper());
    }

    /**
     * Create a short-lived manager with a specific session id and mapper (no heartbeat thread or
     * JVM shutdown hook). Call {@link #closeLocalResources()} in a {@code finally} block when done
     * so any lazily started local registries are also stopped without touching on-disk registrations
     * owned by another live session sharing {@code sessionId}.
     */
    public static CoordinationStateManager forCli(Path workDir, String sessionId, ObjectMapper mapper) {
        CoordinationStateManager mgr = new CoordinationStateManager(
                workDir, sessionId, mapper == null ? JsonUtils.standardMapper() : mapper);
        mgr.heartbeatExecutor.shutdownNow();
        mgr.removeShutdownHook(); // Short-lived managers must not accumulate JVM hooks or threads.
        return mgr;
    }

    /** The edit-lock lease length from the coordinator's JSON config (harness-config.json). */
    private static Duration configuredAgentLease() {
        return Duration.ofSeconds(HarnessConfig.load().getEditLockLeaseSeconds());
    }

    public String getSessionId() {
        return sessionId;
    }

    /** Effective lease of an agent-owned edit lock. */
    public Duration getAgentLease() {
        return agentLease;
    }

    /** Harness enforcement mode this coordinator was constructed with. */
    public EditEnforcement getEditEnforcement() {
        return editEnforcement;
    }

    public Path getProjectRoot() {
        return projectRoot;
    }

    /**
     * Route non-fatal coordination diagnostics through a session-owned UI lane.
     * Headless callers retain stderr fallback. The returned cleanup only removes
     * this exact registration, so a newer sink cannot be cleared accidentally.
     */
    public Runnable installWarningSink(Consumer<String> sink) {
        if (sink == null) return () -> { };
        warningSink.set(sink);
        return () -> warningSink.compareAndSet(sink, null);
    }

    // ── Edit Lock Operations ──────────────────────────────────────────────
    //
    // Ownership contract. A lock is owned by the pair (sessionId, ownerAgent):
    //  * ownerAgent == null  -> session-level lock (no agent_name given). Every caller in
    //    the same session shares it: re-acquire succeeds and any caller in the session may
    //    release it. This is the historical behaviour and what pre-ownership lock files
    //    deserialize to. Lock id: <sessionId>-<fileHash>.
    //  * ownerAgent != null  -> agent-scoped lock (agent_name given, sanitized by
    //    ownerAgentKey). Subagents that share ONE MCP connection share the sessionId, so
    //    the agent name is what tells them apart: a live lock held by the same session
    //    under a DIFFERENT agent is a conflict, the same agent re-acquires idempotently,
    //    and only that agent may release it. Lock id: <sessionId>-<ownerAgent>-<fileHash>.
    //  * A live lock held by another session always conflicts, whatever the agent names.
    //  * A session-level lock and an agent-scoped lock of the same session never conflict
    //    with each other: a caller without agent_name has no identity to arbitrate on.
    //  Stale and provably-dead-holder locks never conflict; they are evicted.
    //
    // Liveness contract. A lock is stale when EITHER clock runs out:
    //  * Session liveness: lastHeartbeat + TTL (60s), refreshed by the owning session's
    //    heartbeat while the session runs. Another session's lock whose holder is provably
    //    dead (stale presence or dead PID) is evicted as well.
    //  * Agent liveness (agent-scoped locks only): leaseExpiresAt, a per-(session, agent)
    //    lease of HarnessConfig.editLockLeaseSeconds (default 600s). It is moved forward ONLY
    //    by that agent's own activity — any edit_coordinator call, edit-tool call or register
    //    made under its agent name (renewAgentLease, guardAgentEdit) and every acquire — never by the session
    //    heartbeat. So a lock a sibling agent forgot expires one lease after its last
    //    activity even though the session is alive, and is then reclaimed through the same
    //    stale-cleanup path as a dead holder's lock. A lock renewed within its lease is never
    //    stale through the lease: every persisted end is >= last activity + lease.
    //  * Renewal is SYNCHRONOUS with the activity that triggers it; there is no deferred or
    //    retried renewal. Renewal and reclaim both run inside the coordinator critical
    //    section and read the lease clock and the lock files inside it, so they are
    //    serialized: a renewal that commits first always wins (the reclaimer then sees the
    //    renewed lease), and a reclaim that commits first is seen by the renewal.
    //  * An edit-tool call under an agent identity runs guardAgentEdit BEFORE it mutates a
    //    file: one critical section that renews the agent's leases AND re-verifies that no
    //    other live owner holds the target file. A busy coordinator is waited for
    //    (EDIT_LOCK_WAIT_MS); on timeout the edit fails and nothing is written. A file whose
    //    lock was lost to another owner (lease expired, then reclaimed) fails with CONFLICT
    //    naming the new holder. After the guard commits, the agent's locks are good for at
    //    least one full lease, so the immediately following write never lands on a file
    //    whose lock the agent no longer holds.
    //  * An in-process subagent's locks are released outright when its run ends
    //    (releaseAgentLocks, called by the subagent runners on completion, failure or cancel).
    //  Session-level locks carry no lease.

    /**
     * Lock-ownership key for an agent name, or null for session-level ownership.
     *
     * <p>Blank names and the historical {@code "unknown"} placeholder mean "no agent
     * identity". Any other name is trimmed and reduced to the coordinator's safe
     * component alphabet ({@code [A-Za-z0-9._-]}); when that changes the name or it is
     * longer than 64 characters, a hash of the original
     * name is appended so distinct names never collapse onto one owner.
     */
    public static String ownerAgentKey(String agentName) {
        if (agentName == null) return null;
        String trimmed = agentName.trim();
        if (trimmed.isEmpty() || "unknown".equalsIgnoreCase(trimmed)) return null;
        String safe = trimmed.replaceAll("[^A-Za-z0-9._-]", "_");
        if (!safe.equals(trimmed) || safe.length() > MAX_OWNER_AGENT_LENGTH) {
            String hash = Integer.toHexString(trimmed.hashCode());
            int keep = MAX_OWNER_AGENT_LENGTH - hash.length() - 1;
            if (safe.length() > keep) safe = safe.substring(0, keep);
            safe = safe + "-" + hash;
        }
        return requireSafeComponent(safe, "agentName");
    }

    /**
     * Attempt to acquire a session-level advisory edit lock on a file.
     *
     * @param filePath  absolute path to the file being edited
     * @param editType  "edit" or "write"
     * @return result indicating whether the lock was acquired or a conflict exists
     */
    public EditLockResult tryAcquireEditLock(String filePath, String editType) {
        return tryAcquireEditLock(filePath, editType, null);
    }

    /**
     * Attempt to acquire an advisory edit lock on a file.
     *
     * @param filePath  absolute path to the file being edited
     * @param editType  "edit" or "write"
     * @param agentName optional agent name; when present it both labels the lock and scopes
     *                  its ownership to that agent within this session (see the ownership
     *                  contract above); when absent the lock is session-level
     * @return result indicating whether the lock was acquired or a conflict exists
     */
    public EditLockResult tryAcquireEditLock(String filePath, String editType, String agentName) {
        return tryAcquireEditLock(filePath, editType, agentName, agentName);
    }

    /**
     * Attempt to acquire an advisory edit lock with an ownership identity distinct from
     * its display label (for example an internal auto-locker acting for a known caller).
     *
     * @param ownerAgentName agent identity that owns the lock, or null for session-level
     * @param displayName    label shown to other agents; defaults to the owner name
     */
    public EditLockResult tryAcquireEditLock(String filePath, String editType,
                                             String ownerAgentName, String displayName) {
        String owner = ownerAgentKey(ownerAgentName);
        String label = displayLabel(displayName, ownerAgentName);
        String lockId = lockIdFor(owner, filePath);

        try {
            // Staleness is judged inside the critical section, so a lease renewal that
            // committed first is always seen here. An agent-scoped acquire (it renews and
            // reclaims leases) waits a bounded time for a busy coordinator; a session-level
            // acquire stays single-attempt and fails open, so chat never blocks on it.
            return withCoordinatorLock(acquireWaitMillis(owner), () -> {
                requireActive();
                Instant now = leaseClock.instant();
                boolean alreadyHeld = false;
                for (EditLockEntry entry : readEditLocks()) {
                    if (!filePath.equals(entry.getAbsolutePath())) continue;
                    if (!heldByAnotherOwner(entry, owner)) {
                        alreadyHeld |= lockId.equals(entry.getLockId());
                        continue;
                    }
                    if (!isStale(entry, now) && !holderIsDead(entry)) {
                        // A refused register is still the agent's activity.
                        if (owner != null) extendLeases(owner, now, Set.of());
                        return EditLockResult.conflict(entry, conflictMessage(filePath, entry));
                    }
                    // TTL- or lease-expired, or provably dead holder: clear it instead of conflict.
                    Files.deleteIfExists(lockPath(entry.getLockId()));
                }

                writeEditLock(lockPath(lockId),
                        newLockEntry(lockId, owner, label, filePath, editType, now));
                ownedLockIds.add(lockId);
                // Acquiring is agent activity: it renews the lease of the agent's other locks.
                if (owner != null) extendLeases(owner, now, Set.of());
                return EditLockResult.acquired(lockId, alreadyHeld);
            });
        } catch (Exception e) {
            if (owner != null || shutdown) {
                // An agent-scoped acquire (or a closed session) never fakes success: the caller would edit under a
                // lock (and a lease) that was neither taken nor renewed.
                notifyWarning("[Coordination] Warning: Could not acquire edit lock for agent '"
                        + owner + "': " + e.getMessage());
                return EditLockResult.busy(busyMessage(owner, "acquire the edit lock on " + filePath,
                        e, "nothing was acquired or renewed"));
            }
            // Session-level locks keep failing open: don't block the edit, warn instead.
            notifyWarning("[Coordination] Warning: Could not acquire edit lock: " + e.getMessage());
            return EditLockResult.acquired(lockId);
        }
    }

    /** Checked inside the coordinator lock so a queued tool cannot resurrect an ended session. */
    private void requireActive() {
        if (shutdown) throw new IllegalStateException("Coordination session is shut down");
    }

    /** Coordinator wait of an acquire: bounded for an agent owner, single-attempt otherwise. */
    private long acquireWaitMillis(String owner) {
        return owner == null ? 0L : editLockWaitMillis;
    }

    /** Explanation of a busy-coordinator failure under an agent identity. */
    private String busyMessage(String owner, String what, Exception cause, String consequence) {
        return "Coordinator busy: could not " + what + " for agent '" + owner + "' within "
                + editLockWaitMillis + " ms (" + cause.getMessage() + "); " + consequence + " — retry.";
    }

    /**
     * Administrative release of an advisory edit lock by id, WITHOUT an ownership check.
     * Used by this session's own lifecycle (shutdown, internal auto-lockers releasing
     * locks they just created) and by the {@code kompile edit-coordinator release} CLI
     * escape hatch. Agent-facing release goes through {@link #releaseEditLock(String, String)}.
     *
     * @param lockId the lock ID returned by {@link #tryAcquireEditLock}
     * @return true if the lock was found and released
     */
    public boolean releaseEditLock(String lockId) {
        if (lockId == null || !isSafeComponent(lockId)) return false;
        try {
            boolean deleted = Files.deleteIfExists(lockPath(lockId));
            ownedLockIds.remove(lockId);
            return deleted;
        } catch (IOException e) {
            notifyWarning("[Coordination] Warning: Could not release edit lock: " + e.getMessage());
            return false;
        }
    }

    /** Outcome of an owner-checked {@link #releaseEditLock(String, String)}. */
    public enum ReleaseStatus {
        RELEASED,
        /** No such lock (already released, expired and evicted, or never existed). */
        NOT_FOUND,
        /** The lock is live and owned by another agent or another session; left in place. */
        NOT_OWNER,
        /** The coordinator could not be consulted; the lock was left in place. */
        FAILED
    }

    /**
     * Per-lock outcome of an owner-checked release.
     *
     * @param holder  the lock entry as found (null when absent or unreadable)
     * @param message human-readable explanation, naming the holder on NOT_OWNER
     */
    public record ReleaseResult(String lockId, ReleaseStatus status,
                                EditLockEntry holder, String message) {
        public boolean released() {
            return status == ReleaseStatus.RELEASED;
        }
    }

    /**
     * Owner-checked release used by the {@code edit_coordinator} tool.
     *
     * <p>A live lock may be released only by its owner: the same session and, for an
     * agent-scoped lock, the same agent name (sanitized with {@link #ownerAgentKey}).
     * Session-level locks may be released by any caller in the owning session, as before.
     * Stale, dead-holder and unreadable lock files are released by anyone — they are
     * evicted on the next coordination read anyway. An agent can therefore no longer drop
     * a sibling subagent's lock in the same MCP session by lock id.
     *
     * @param agentName the releasing agent's name, or null for a caller without identity
     */
    public ReleaseResult releaseEditLock(String lockId, String agentName) {
        if (lockId == null || !isSafeComponent(lockId)) {
            return new ReleaseResult(lockId, ReleaseStatus.NOT_FOUND, null,
                    "Lock " + lockId + " not found (not a valid lock id)");
        }
        String owner = ownerAgentKey(agentName);
        try {
            return withCoordinatorLock(editLockWaitMillis, () -> {
                Path lockPath = lockPath(lockId);
                if (!Files.exists(lockPath, LinkOption.NOFOLLOW_LINKS)) {
                    ownedLockIds.remove(lockId);
                    return new ReleaseResult(lockId, ReleaseStatus.NOT_FOUND, null,
                            "Lock " + lockId + " not found (may have already expired)");
                }
                EditLockEntry holder = readLockQuietly(lockPath);
                if (holder != null && !mayRelease(holder, owner)) {
                    return new ReleaseResult(lockId, ReleaseStatus.NOT_OWNER, holder,
                            notOwnerMessage(lockId, holder, owner));
                }
                boolean deleted = Files.deleteIfExists(lockPath);
                ownedLockIds.remove(lockId);
                return deleted
                        ? new ReleaseResult(lockId, ReleaseStatus.RELEASED, holder,
                                "Edit lock " + lockId + " released")
                        : new ReleaseResult(lockId, ReleaseStatus.NOT_FOUND, holder,
                                "Lock " + lockId + " not found (may have already expired)");
            });
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not release edit lock: " + e.getMessage());
            return new ReleaseResult(lockId, ReleaseStatus.FAILED, null,
                    "Could not release lock " + lockId + ": " + e.getMessage() + " (retry)");
        }
    }

    /** Owner-checked batch release; per-lock outcomes in input order (duplicates collapse). */
    public Map<String, ReleaseResult> releaseEditLocks(List<String> lockIds, String agentName) {
        Map<String, ReleaseResult> results = new LinkedHashMap<>();
        for (String lockId : new LinkedHashSet<>(lockIds)) {
            results.put(lockId, releaseEditLock(lockId, agentName));
        }
        return results;
    }

    /** Release permission for a caller identified by (this session, {@code owner}). */
    private boolean mayRelease(EditLockEntry holder, String owner) {
        if (holder.getSessionId() == null || holder.getLastHeartbeat() == null) return true;
        if (isStale(holder) || holderIsDead(holder)) return true;
        if (!sessionId.equals(holder.getSessionId())) return false;
        return holder.getOwnerAgent() == null || holder.getOwnerAgent().equals(owner);
    }

    private String notOwnerMessage(String lockId, EditLockEntry holder, String owner) {
        String caller = owner == null ? "a caller without agent_name" : "agent '" + owner + "'";
        if (!sessionId.equals(holder.getSessionId())) {
            return "Lock " + lockId + " on " + holder.getAbsolutePath() + " is held by "
                    + holder.getAgentName() + " (session " + holder.getSessionId()
                    + "), not by this session; only its owner can release it. Coordinate with "
                    + "that agent, wait for it to expire, or force it with "
                    + "`kompile edit-coordinator release --lock-id " + lockId + "`.";
        }
        return "Lock " + lockId + " on " + holder.getAbsolutePath() + " is owned by agent '"
                + holder.getOwnerAgent() + "' (session " + holder.getSessionId() + "), not by "
                + caller + "; an agent cannot release another agent's lock. Only the owning "
                + "agent can release it, using the same agent_name it registered with. "
                + "Coordinate with that agent, or force it with "
                + "`kompile edit-coordinator release --lock-id " + lockId + "`.";
    }

    private EditLockEntry readLockQuietly(Path lockPath) {
        try {
            return mapper.readValue(lockPath.toFile(), EditLockEntry.class);
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * True when {@code entry} belongs to an owner other than (this session, {@code owner}).
     * Another session always differs. Within this session only two agent-scoped owners can
     * differ; a session-level lock or a caller without agent identity shares the session.
     */
    private boolean heldByAnotherOwner(EditLockEntry entry, String owner) {
        if (!sessionId.equals(entry.getSessionId())) return true;
        String holder = entry.getOwnerAgent();
        return owner != null && holder != null && !owner.equals(holder);
    }

    private static String conflictMessage(String path, EditLockEntry holder) {
        return path + " is actively being edited by " + holder.getAgentName()
                + " (session " + holder.getSessionId() + ")";
    }

    private String lockIdFor(String owner, String path) {
        String fileHash = Integer.toHexString(path.hashCode());
        if (owner == null) return fitLockId("-" + fileHash);
        String id = sessionId + "-" + owner + "-" + fileHash;
        if (id.length() <= MAX_COMPONENT_LENGTH) return id;
        // Keep long session/agent combinations inside the safe-component bound.
        return fitLockId("-a" + Integer.toHexString(owner.hashCode()) + "-" + fileHash);
    }

    /**
     * {@code sessionId + suffix}, shortened to the safe-component bound when needed: an
     * over-long session id is truncated and tagged with a hash of the FULL session id, so
     * the result stays readable by {@link #readJsonFiles} and distinct per session.
     */
    private String fitLockId(String suffix) {
        if (sessionId.length() + suffix.length() <= MAX_COMPONENT_LENGTH) return sessionId + suffix;
        String sessionTag = "-s" + Integer.toHexString(sessionId.hashCode());
        int keep = MAX_COMPONENT_LENGTH - suffix.length() - sessionTag.length();
        return sessionId.substring(0, keep) + sessionTag + suffix;
    }

    private static String displayLabel(String displayName, String ownerAgentName) {
        if (displayName != null && !displayName.isBlank()) return displayName.trim();
        if (ownerAgentName != null && !ownerAgentName.isBlank()) return ownerAgentName.trim();
        return "unknown";
    }

    /**
     * A fresh lock entry. An agent-scoped lock starts with a full lease from
     * {@code activity}; a session-level lock has none.
     */
    private EditLockEntry newLockEntry(String lockId, String owner, String label,
                                       String path, String editType, Instant activity) {
        EditLockEntry entry = new EditLockEntry(lockId, sessionId, owner, label, path, path,
                editType, Instant.now(), DEFAULT_EDIT_TTL_SECONDS);
        if (owner != null) entry.setLeaseExpiresAt(leaseEnd(activity));
        return entry;
    }

    /** Persisted lease end for activity at {@code activity}; see {@link #leaseRenewSlack}. */
    private Instant leaseEnd(Instant activity) {
        return activity.plus(agentLease).plus(leaseRenewSlack);
    }

    /**
     * Edit-lock staleness: the holder session's heartbeat TTL (wall time) or the holder
     * agent's lease (lease clock) has run out. The single staleness test of every edit-lock
     * path — acquire, batch acquire, conflict probe, query, release check and eviction.
     */
    private boolean isStale(EditLockEntry entry) {
        return isStale(entry, leaseClock.instant());
    }

    /**
     * {@link #isStale(EditLockEntry)} against a lease-clock reading the caller took inside
     * its coordinator critical section.
     */
    private boolean isStale(EditLockEntry entry, Instant leaseNow) {
        return entry.isHeartbeatExpired(Instant.now()) || entry.isLeaseExpired(leaseNow);
    }

    /**
     * Renew the lease of every edit lock {@code agentName} holds in this session, as one
     * unit of agent activity, synchronously: the call holds the coordinator lock (waiting up
     * to {@link #EDIT_LOCK_WAIT_MS} for it) and reads the lease clock inside that critical
     * section, so it is serialized with every reclaim. Used for edit_coordinator calls that
     * are not themselves acquires; edit tools use {@link #guardAgentEdit}, which also
     * re-verifies ownership. A no-op for a caller without agent identity.
     *
     * <p>Renewal never shortens a lease and is throttled from disk: a lock is rewritten only
     * when its persisted lease end is less than one lease ahead of now (so at most once per
     * slack of 15 seconds or a quarter lease).
     *
     * @return false when the coordinator stayed busy for the whole wait: nothing was renewed,
     *         and the caller must report that rather than proceed as if it had been
     */
    public boolean renewAgentLease(String agentName) {
        String owner = ownerAgentKey(agentName);
        if (shutdown) return false;
        if (owner == null) return true;
        try {
            withCoordinatorLock(editLockWaitMillis, () -> {
                requireActive();
                extendLeases(owner, leaseClock.instant(), Set.of());
                return null;
            });
            return true;
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not renew the edit-lock lease of agent '"
                    + owner + "': " + e.getMessage());
            return false;
        }
    }

    /** Outcome kind of {@link #guardAgentEdit}. */
    public enum EditGuardStatus {
        /** Leases renewed, no other live owner holds any target file: the edit may proceed. */
        ALLOWED,
        /** Leases renewed, but at least one target file is held by another live owner. */
        CONFLICT,
        /** The coordinator stayed busy for the whole bounded wait; nothing was renewed. */
        BUSY
    }

    /**
     * Result of {@link #guardAgentEdit}.
     *
     * @param conflicts   target path -> the other live owner's lock, for CONFLICT paths
     * @param lost        CONFLICT paths this agent had locked whose lock was reclaimed by the
     *                    holder in {@code conflicts} after its lease expired
     * @param busyMessage explanation for BUSY, else null
     */
    public record AgentEditGuard(EditGuardStatus status, Map<String, EditLockEntry> conflicts,
                                 Set<String> lost, String busyMessage) {

        static AgentEditGuard allowed() {
            return new AgentEditGuard(EditGuardStatus.ALLOWED, Map.of(), Set.of(), null);
        }

        static AgentEditGuard busy(String message) {
            return new AgentEditGuard(EditGuardStatus.BUSY, Map.of(), Set.of(), message);
        }

        public boolean isBusy() {
            return status == EditGuardStatus.BUSY;
        }

        /** The other owner's live lock on {@code path}, or null when the edit may write it. */
        public EditLockEntry conflictFor(String path) {
            return conflicts.get(path);
        }

        /**
         * The CONFLICT explanation for {@code path}, naming the holder; null when
         * {@code path} is not in conflict. Always contains "locked by &lt;holder&gt;".
         */
        public String conflictMessage(String path) {
            EditLockEntry holder = conflicts.get(path);
            if (holder == null) return null;
            String head = "CONFLICT: " + path + " is locked by " + holder.getAgentName()
                    + " (session " + holder.getSessionId() + ", lock_id " + holder.getLockId()
                    + ") via edit_coordinator";
            if (lost.contains(path)) {
                return head + " — your lock on it expired (no activity for a full lease) and "
                        + holder.getAgentName() + " reclaimed it; nothing was written. Coordinate "
                        + "with that agent and register the file again once it is free.";
            }
            return head + "; nothing was written. Wait, coordinate, or register the file with "
                    + "register_edits once it is free.";
        }
    }

    /**
     * Pre-mutation guard of an edit-tool call (edit, write, edit_batch, edit_patch) made under
     * an agent identity. In ONE coordinator critical section — waiting up to
     * {@link #EDIT_LOCK_WAIT_MS} for a busy coordinator — it reads the lease clock and the
     * lock files, renews every lease of (this session, {@code agentName}), and re-verifies
     * each target file:
     * <ul>
     *   <li>held by another live owner (another session, or a sibling agent of this session)
     *       -> CONFLICT naming that holder; if this agent had held it, the loss is reported
     *       (its lease expired and the holder reclaimed it);</li>
     *   <li>this agent's own lock, even lease-expired but not yet evicted -> renewed in place
     *       (a renewal that commits before any reclaim wins);</li>
     *   <li>this agent's lock was evicted but nobody holds the file -> the lock is
     *       re-established for the agent, who is demonstrably active again.</li>
     * </ul>
     * After an ALLOWED or CONFLICT guard every lock of the agent has at least one full lease
     * left, so the caller's immediately following write cannot be overtaken by a reclaim.
     * On BUSY nothing was renewed or verified and the caller must not write.
     *
     * @param absolutePaths the files the call is about to mutate
     * @return ALLOWED for a caller without agent identity (session semantics; no lease)
     */
    public AgentEditGuard guardAgentEdit(String agentName, Collection<String> absolutePaths) {
        if (shutdown) return AgentEditGuard.busy("Coordination session is shut down; nothing was written.");
        String owner = ownerAgentKey(agentName);
        if (owner == null) return AgentEditGuard.allowed();
        Set<String> paths = new LinkedHashSet<>(absolutePaths);
        try {
            return withCoordinatorLock(editLockWaitMillis, () -> {
                requireActive();
                Instant now = leaseClock.instant();
                List<EditLockEntry> locks = readEditLocks();
                Map<String, EditLockEntry> conflicts = new LinkedHashMap<>();
                Set<String> lost = new LinkedHashSet<>();
                for (String path : paths) {
                    String lockId = lockIdFor(owner, path);
                    boolean held = false;
                    EditLockEntry conflict = null;
                    for (EditLockEntry entry : locks) {
                        if (!path.equals(entry.getAbsolutePath())) continue;
                        if (lockId.equals(entry.getLockId())) {
                            held = true;
                        } else if (conflict == null && heldByAnotherOwner(entry, owner)
                                && !isStale(entry, now) && !holderIsDead(entry)) {
                            conflict = entry;
                        }
                    }
                    boolean ownedHere = ownedLockIds.contains(lockId);
                    if (conflict != null) {
                        conflicts.put(path, conflict);
                        if (!held && ownedHere) lost.add(path);
                    } else if (!held && ownedHere) {
                        // Evicted (lease ran out) but never reclaimed: the active agent keeps it.
                        writeEditLock(lockPath(lockId),
                                newLockEntry(lockId, owner, owner, path, "edit", now));
                    }
                }
                extendLeases(owner, now, paths);
                return conflicts.isEmpty()
                        ? AgentEditGuard.allowed()
                        : new AgentEditGuard(EditGuardStatus.CONFLICT,
                                Collections.unmodifiableMap(conflicts),
                                Collections.unmodifiableSet(lost), null);
            });
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not guard an edit of agent '" + owner
                    + "': " + e.getMessage());
            return AgentEditGuard.busy(busyMessage(owner,
                    "renew the edit-lock lease and verify lock ownership", e, "nothing was written"));
        }
    }

    /**
     * Renew every lock of (this session, {@code owner}) whose persisted lease end is less
     * than one lease ahead of {@code activity}, to {@code activity + lease + slack}; also
     * refresh the session heartbeat of the owner's locks on {@code activePaths} when it is
     * older than one heartbeat interval, so a lock about to be written through cannot go
     * TTL-stale under the write either. Caller holds the coordinator lock and read
     * {@code activity} inside it. Expired-but-not-yet-evicted locks are renewed too: the
     * owner is demonstrably active again.
     */
    private void extendLeases(String owner, Instant activity, Collection<String> activePaths)
            throws IOException {
        Instant renewBelow = activity.plus(agentLease);
        Instant until = leaseEnd(activity);
        Instant wallNow = Instant.now();
        Instant heartbeatBelow = wallNow.minusSeconds(HEARTBEAT_INTERVAL_SECONDS);
        for (EditLockEntry entry : readEditLocks()) {
            if (!sessionId.equals(entry.getSessionId()) || !owner.equals(entry.getOwnerAgent())) continue;
            boolean renewLease = entry.getLeaseExpiresAt() == null
                    || entry.getLeaseExpiresAt().isBefore(renewBelow);
            boolean refreshHeartbeat = activePaths.contains(entry.getAbsolutePath())
                    && (entry.getLastHeartbeat() == null
                    || entry.getLastHeartbeat().isBefore(heartbeatBelow));
            if (!renewLease && !refreshHeartbeat) continue;
            if (renewLease) entry.setLeaseExpiresAt(until);
            if (refreshHeartbeat) entry.setLastHeartbeat(wallNow);
            writeEditLock(lockPath(entry.getLockId()), entry);
        }
    }

    /**
     * Pre-mutation guard of an edit-tool call made WITHOUT an agent identity under
     * {@link EditEnforcement#ENFORCE}: the session-level counterpart of
     * {@link #guardAgentEdit}. In ONE coordinator critical section — waiting up to
     * {@link #EDIT_LOCK_WAIT_MS} for a busy coordinator — it judges every target file:
     * <ul>
     *   <li>held by another LIVE owner (another session; per the ownership contract a
     *       sibling agent of this session does not conflict with session semantics) —
     *       CONFLICT naming that holder;</li>
     *   <li>held by a stale or provably-dead holder — the lock is evicted;</li>
     *   <li>free — this session's session-level lock is AUTO-ACQUIRED, so the write is
     *       registered in the ledger and subsequent calls from any host refuse;</li>
     *   <li>already this session's own lock — kept, heartbeat refreshed.</li>
     * </ul>
     * A BUSY coordinator (whole bounded wait) refuses the call: nothing was verified or
     * acquired, so nothing may be written. Unlike {@link #tryAcquireEditLock}, session
     * semantics do NOT fail open here — under ENFORCE the guard is the correctness
     * invariant, and fail-open would silently reintroduce the clobber it exists to prevent.
     *
     * <p>Auto-locks carry no lease (session-level form); liveness is the session heartbeat
     * TTL plus dead-holder eviction, exactly like any other session lock, and any caller of
     * this session may release them via the coordinator as usual.
     *
     * @return ALLOWED for callers when this manager runs in OFF/ADVISORY mode — callers
     *         must check {@link #getEditEnforcement()} first; this returns ALLOWED only as a
     *         defensive default so an unchecked call never blocks a legacy flow.
     */
    public AgentEditGuard guardSessionEdit(Collection<String> absolutePaths) {
        if (shutdown) return AgentEditGuard.busy("Coordination session is shut down; nothing was written.");
        if (editEnforcement != EditEnforcement.ENFORCE) return AgentEditGuard.allowed();
        Set<String> paths = new LinkedHashSet<>(absolutePaths);
        try {
            return withCoordinatorLock(editLockWaitMillis, () -> {
                requireActive();
                Instant now = leaseClock.instant();
                Instant wallNow = Instant.now();
                Map<String, EditLockEntry> conflicts = new LinkedHashMap<>();
                for (String path : paths) {
                    String lockId = lockIdFor(null, path);
                    boolean held = false;
                    EditLockEntry conflict = null;
                    List<EditLockEntry> evict = new ArrayList<>();
                    for (EditLockEntry entry : readEditLocks()) {
                        if (!path.equals(entry.getAbsolutePath())) continue;
                        if (lockId.equals(entry.getLockId())) {
                            held = true;
                        } else if (conflict == null && heldByAnotherOwner(entry, null)) {
                            if (isStale(entry, now) || holderIsDead(entry)) {
                                evict.add(entry); // stale/dead: clear it instead of conflict
                            } else {
                                conflict = entry;
                            }
                        }
                    }
                    if (conflict != null) {
                        conflicts.put(path, conflict);
                        continue;
                    }
                    for (EditLockEntry stale : evict) {
                        Files.deleteIfExists(lockPath(stale.getLockId()));
                    }
                    if (!held) {
                        // Auto-acquire: register the write so later calls refuse.
                        writeEditLock(lockPath(lockId),
                                newLockEntry(lockId, null, SESSION_AUTO_LOCK_LABEL, path, "edit", now));
                        ownedLockIds.add(lockId);
                    } else {
                        // Own lock: keep it, defensively refresh its session heartbeat.
                        EditLockEntry own = readLockQuietly(lockPath(lockId));
                        if (own != null && !wallNow.equals(own.getLastHeartbeat())) {
                            own.setLastHeartbeat(wallNow);
                            writeEditLock(lockPath(lockId), own);
                        }
                    }
                }
                return conflicts.isEmpty()
                        ? AgentEditGuard.allowed()
                        : new AgentEditGuard(EditGuardStatus.CONFLICT,
                                Collections.unmodifiableMap(conflicts),
                                Collections.unmodifiableSet(new LinkedHashSet<>()), null);
            });
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not guard a session edit: " + e.getMessage());
            return AgentEditGuard.busy("Coordinator busy: could not verify and auto-acquire the "
                    + "session edit locks within " + editLockWaitMillis + " ms (" + e.getMessage()
                    + "); nothing was written — retry.");
        }
    }

    /** Display label of an auto-lock a session guard took for an identity-less caller. */
    static final String SESSION_AUTO_LOCK_LABEL = "session auto-lock";

    /**
     * Release every edit lock {@code agentName} holds in this session, at once, whatever its
     * lease. Called by the in-process subagent runners when a subagent's run ends (completion,
     * failure or cancel) so its files are free immediately rather than one lease later.
     * A no-op for a caller without agent identity: session-level locks are untouched.
     *
     * @return number of lock files removed
     */
    public int releaseAgentLocks(String agentName) {
        String owner = ownerAgentKey(agentName);
        if (owner == null) return 0;
        try {
            return withCoordinatorLock(AGENT_RELEASE_LOCK_WAIT_MS, () -> deleteAgentLocks(owner));
        } catch (Exception e) {
            // The agent has ended, so nothing renews these locks. Delete them without the
            // coordinator lock (as the administrative release does); having dropped them from
            // ownedLockIds first, no heartbeat of this session refreshes them again.
            notifyWarning("[Coordination] Warning: Coordinator busy while releasing the edit locks of "
                    + "agent '" + owner + "'; releasing them directly: " + e.getMessage());
            try {
                return deleteAgentLocks(owner);
            } catch (IOException failure) {
                notifyWarning("[Coordination] Warning: Could not release the edit locks of agent '"
                        + owner + "' (they expire with their lease): " + failure.getMessage());
                return 0;
            }
        }
    }

    private int deleteAgentLocks(String owner) throws IOException {
        int released = 0;
        for (EditLockEntry entry : readEditLocks()) {
            if (!sessionId.equals(entry.getSessionId()) || !owner.equals(entry.getOwnerAgent())) continue;
            ownedLockIds.remove(entry.getLockId());
            if (Files.deleteIfExists(lockPath(entry.getLockId()))) released++;
        }
        return released;
    }

    private Path lockPath(String lockId) {
        return editsDir.resolve(lockId + ".lock.json");
    }

    /**
     * Attempt to acquire advisory edit locks on several files in ONE coordinator
     * pass (one file-lock round instead of N sequential tool calls).
     *
     * <p>All-or-nothing by default: when any file is locked by another live
     * owner (another session, or another agent of this session — see the ownership
     * contract above), nothing is acquired — conflicting files report CONFLICT and the
     * rest report SKIPPED. With {@code allowPartial=true} the non-conflicting
     * files are locked anyway.
     *
     * @param filePaths absolute paths (duplicates collapse to one lock)
     * @param agentName optional agent name; labels the locks and scopes their ownership
     * @return per-path results in input order
     */
    public BatchAcquireResult tryAcquireEditLocks(List<String> filePaths, String editType,
                                                  String agentName, boolean allowPartial) {
        return tryAcquireEditLocks(filePaths, editType, agentName, agentName, allowPartial);
    }

    /**
     * Batch acquire with an ownership identity distinct from the display label.
     *
     * @param ownerAgentName agent identity that owns the locks, or null for session-level
     * @param displayName    label shown to other agents; defaults to the owner name
     */
    public BatchAcquireResult tryAcquireEditLocks(List<String> filePaths, String editType,
                                                  String ownerAgentName, String displayName,
                                                  boolean allowPartial) {
        LinkedHashSet<String> paths = new LinkedHashSet<>(filePaths);
        String owner = ownerAgentKey(ownerAgentName);
        String label = displayLabel(displayName, ownerAgentName);
        try {
            // In-section staleness and the same wait policy as the single acquire.
            return withCoordinatorLock(acquireWaitMillis(owner), () -> {
                requireActive();
                Instant now = leaseClock.instant();
                List<EditLockEntry> existing = readEditLocks();
                Map<String, EditLockResult> results = new LinkedHashMap<>();
                Map<String, EditLockEntry> conflicts = new LinkedHashMap<>();
                Set<String> alreadyHeld = new HashSet<>();
                for (String path : paths) {
                    String lockId = lockIdFor(owner, path);
                    for (EditLockEntry entry : existing) {
                        if (!path.equals(entry.getAbsolutePath())) continue;
                        if (!heldByAnotherOwner(entry, owner)) {
                            if (lockId.equals(entry.getLockId())) alreadyHeld.add(path);
                            continue;
                        }
                        if (!isStale(entry, now) && !holderIsDead(entry)) {
                            conflicts.put(path, entry);
                            break;
                        }
                        Files.deleteIfExists(lockPath(entry.getLockId()));
                    }
                }

                boolean aborted = !conflicts.isEmpty() && !allowPartial;
                for (String path : paths) {
                    EditLockEntry conflict = conflicts.get(path);
                    if (conflict != null) {
                        results.put(path, EditLockResult.conflict(conflict,
                                conflictMessage(path, conflict)));
                    } else if (aborted) {
                        results.put(path, EditLockResult.skipped(
                                "not acquired — batch aborted because other files conflict "
                                        + "(pass allow_partial=true to lock what is free)"));
                    } else {
                        String lockId = lockIdFor(owner, path);
                        writeEditLock(lockPath(lockId),
                                newLockEntry(lockId, owner, label, path, editType, now));
                        ownedLockIds.add(lockId);
                        results.put(path, EditLockResult.acquired(lockId, alreadyHeld.contains(path)));
                    }
                }
                // A register is agent activity even when it aborts: renew the agent's leases.
                if (owner != null) extendLeases(owner, now, Set.of());
                return new BatchAcquireResult(results, aborted);
            });
        } catch (Exception e) {
            Map<String, EditLockResult> results = new LinkedHashMap<>();
            if (owner != null || shutdown) {
                // Agent-scoped or closed: never report locks that did not happen.
                notifyWarning("[Coordination] Warning: Could not batch-acquire edit locks for agent '"
                        + owner + "': " + e.getMessage());
                String message = busyMessage(owner, "acquire the edit locks", e,
                        "nothing was acquired or renewed");
                for (String path : paths) {
                    results.put(path, EditLockResult.busy(message));
                }
                return new BatchAcquireResult(results, true);
            }
            // Session-level: coordination failure never blocks edits — report all paths
            // acquired with deterministic lock ids, matching tryAcquireEditLock.
            notifyWarning("[Coordination] Warning: Could not batch-acquire edit locks: " + e.getMessage());
            for (String path : paths) {
                results.put(path, EditLockResult.acquired(lockIdFor(owner, path)));
            }
            return new BatchAcquireResult(results, false);
        }
    }

    /** Per-path outcome of {@link #tryAcquireEditLocks}. */
    public record BatchAcquireResult(Map<String, EditLockResult> results, boolean aborted) {
        public long acquiredCount() {
            return results.values().stream().filter(EditLockResult::isAcquired).count();
        }
        public long conflictCount() {
            return results.values().stream().filter(EditLockResult::hasConflict).count();
        }
        /** True when the coordinator stayed busy and nothing was acquired (agent-scoped only). */
        public boolean busy() {
            return results.values().stream().anyMatch(EditLockResult::isBusy);
        }
    }

    /**
     * Administrative release of several advisory edit locks in one call, WITHOUT an
     * ownership check (see {@link #releaseEditLock(String)}); agent-facing callers use
     * {@link #releaseEditLocks(List, String)}.
     *
     * @return per-lock-id released flag, in input order
     */
    public Map<String, Boolean> releaseEditLocks(List<String> lockIds) {
        Map<String, Boolean> results = new LinkedHashMap<>();
        for (String lockId : new LinkedHashSet<>(lockIds)) {
            results.put(lockId, releaseEditLock(lockId));
        }
        return results;
    }

    /**
     * Read-only conflict probe for a caller without agent identity: the first non-stale
     * edit lock on {@code absolutePath} held by ANOTHER session, or null.
     */
    public EditLockEntry findConflictingLock(String absolutePath) {
        return findConflictingLock(absolutePath, null);
    }

    /**
     * Read-only conflict probe: the first non-stale edit lock on {@code absolutePath}
     * held by another owner than (this session, {@code agentName}), or null. With a null
     * agent name only other sessions conflict (session semantics); with an agent name a
     * sibling agent's lock in this session conflicts too. Reads without the coordinator
     * file lock — an advisory report for callers without agent identity and for display;
     * it never reclaims a stale lock, and its dead-holder eviction takes the lock. Edits
     * under an agent identity use {@link #guardAgentEdit} instead.
     */
    public EditLockEntry findConflictingLock(String absolutePath, String agentName) {
        String owner = ownerAgentKey(agentName);
        for (EditLockEntry entry : readEditLocks()) {
            if (absolutePath.equals(entry.getAbsolutePath())
                    && heldByAnotherOwner(entry, owner)
                    && !isStale(entry)) {
                if (holderIsDead(entry)) {
                    evictDeadHolderLock(entry.getLockId());
                    continue;
                }
                return entry;
            }
        }
        return null;
    }

    /**
     * Evict a dead holder's lock found by the lock-free conflict probe. Like every other
     * eviction it runs inside the coordinator critical section and re-reads and re-checks
     * the lock there, so it never deletes a lock that was refreshed or replaced meanwhile.
     * A busy coordinator skips it; the next coordination pass retries.
     */
    private void evictDeadHolderLock(String lockId) {
        try {
            withCoordinatorLock(() -> {
                Path lockPath = lockPath(lockId);
                EditLockEntry current = readLockQuietly(lockPath);
                if (current != null && holderIsDead(current)) Files.deleteIfExists(lockPath);
                return null;
            });
        } catch (Exception ignored) {
            // The next coordination pass retries the eviction.
        }
    }

    /**
     * Force-release all edit locks on a specific file path.
     *
     * @return true if any locks were released
     */
    public boolean forceReleaseLockByFile(String filePath) {
        try {
            return withCoordinatorLock(() -> {
                boolean released = false;
                List<EditLockEntry> locks = readEditLocks();
                for (EditLockEntry lock : locks) {
                    if (lock.getAbsolutePath().equals(filePath)) {
                        Path lockPath = editsDir.resolve(lock.getLockId() + ".lock.json");
                        Files.deleteIfExists(lockPath);
                        // Released on purpose: the edit guard must not re-establish it.
                        ownedLockIds.remove(lock.getLockId());
                        released = true;
                    }
                }
                return released;
            });
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not force-release lock: " + e.getMessage());
            return false;
        }
    }

    /**
     * Release every active edit lock regardless of owner. CLI escape hatch for
     * wedged coordination state; advisory locks only, so this is always safe.
     *
     * @return number of lock files removed
     */
    public int forceReleaseAllLocks() {
        int released = 0;
        for (EditLockEntry lock : queryEdits()) {
            try {
                if (Files.deleteIfExists(editsDir.resolve(lock.getLockId() + ".lock.json"))) released++;
                ownedLockIds.remove(lock.getLockId());
            } catch (IOException e) {
                notifyWarning("[Coordination] Warning: Could not release lock "
                        + lock.getLockId() + ": " + e.getMessage());
            }
        }
        return released;
    }

    /**
     * Positive-evidence orphan check for a foreign edit lock. A lock is orphaned
     * when its holder's presence file is TTL-stale or its recorded PID is
     * provably dead. Missing presence is inconclusive (a holder may never have
     * registered) and keeps the lock; TTL eviction still applies.
     *
     * <p>This check is per SESSION: agents of one session share its process and presence
     * file, so a lock held by this session (any agent) is never "dead" here. Per-AGENT
     * liveness is the lease ({@link EditLockEntry#getLeaseExpiresAt()}): a sibling agent's
     * forgotten lock goes stale one lease after that agent's last activity even while the
     * session heartbeats it, and in-process subagents' locks are released when they end.
     */
    private boolean holderIsDead(EditLockEntry entry) {
        if (entry == null || entry.getSessionId() == null
                || entry.getSessionId().equals(sessionId)) return false;
        Path agentFile = agentsDir.resolve(entry.getSessionId() + ".agent.json");
        if (!Files.isRegularFile(agentFile, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            AgentEntry holder = mapper.readValue(agentFile.toFile(), AgentEntry.class);
            return agentHasEnded(holder);
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private boolean agentHasEnded(AgentEntry agent) {
        boolean other = !sessionId.equals(agent.getSessionId());
        if (other && agent.getPid() > 0 && !isProcessAlive(agent.getPid())) return true;
        if (!agent.isStale()) return false;
        // A missed heartbeat is not an exit: under swap or filesystem pressure a JVM stalls for
        // minutes while it and its builds keep running. A live PID keeps the session, and its
        // locks and processes, until the stall has outlasted anything a healthy JVM recovers from.
        return !(other && agent.getPid() > 0 && !heartbeatOlderThan(agent, STALLED_AGENT_LIMIT));
    }

    private static boolean heartbeatOlderThan(AgentEntry agent, Duration limit) {
        Instant heartbeat = agent.getLastHeartbeat() != null
                ? agent.getLastHeartbeat() : agent.getStartedAt();
        return heartbeat == null || Instant.now().isAfter(heartbeat.plus(limit));
    }

    /**
     * Query all active (non-stale) edit locks, evicting stale ones.
     */
    public List<EditLockEntry> queryEdits() {
        List<EditLockEntry> active = readActiveEdits();
        return active == null ? Collections.emptyList() : active;
    }

    /**
     * The active-lock read behind {@link #queryEdits()} and the edit-lock monitors: evicts
     * stale/dead-holder locks exactly as queryEdits always has.
     *
     * @return the active locks, or null when the coordinator state is unreadable — monitors
     *         treat null as "cannot judge" and keep waiting rather than reporting a release
     */
    private List<EditLockEntry> readActiveEdits() {
        try {
            return withCoordinatorLock(() -> {
                List<EditLockEntry> all = readEditLocks();
                List<EditLockEntry> active = new ArrayList<>();
                for (EditLockEntry entry : all) {
                    if (isStale(entry) || holderIsDead(entry)) {
                        Path lockPath = editsDir.resolve(entry.getLockId() + ".lock.json");
                        Files.deleteIfExists(lockPath);
                    } else {
                        active.add(entry);
                    }
                }
                return active;
            });
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not query edits: " + e.getMessage());
            return null;
        }
    }

    /** Live ledger for {@link EditLockMonitorRegistry}: absolute path -> owning lock id. */
    private Map<String, String> readActiveLockLedger() {
        List<EditLockEntry> active = readActiveEdits();
        if (active == null) return null;
        Map<String, String> ledger = new LinkedHashMap<>();
        for (EditLockEntry entry : active) {
            ledger.put(entry.getAbsolutePath(), entry.getLockId());
        }
        return ledger;
    }

    /**
     * Query edit locks for a specific file path.
     */
    public List<EditLockEntry> queryEditsForFile(String filePath) {
        List<EditLockEntry> all = queryEdits();
        List<EditLockEntry> result = new ArrayList<>();
        for (EditLockEntry entry : all) {
            if (entry.getAbsolutePath().equals(filePath)) {
                result.add(entry);
            }
        }
        return result;
    }

    // ── Agent Registration ────────────────────────────────────────────────

    /**
     * Register an agent session in the coordination state.
     */
    public void registerAgent(String task, String parentSessionId, String agentName,
                              int depth, long pid) {
        registerAgent(task, parentSessionId, agentName, depth, pid, sessionId, null);
    }

    /** Register presence together with the tool-call stream and optional role it owns. */
    public void registerAgent(String task, String parentSessionId, String agentName,
                              int depth, long pid, String toolSessionId, String roleName) {
        registeredParentSessionId = parentSessionId == null || parentSessionId.isBlank()
                ? null : parentSessionId.trim();
        try {
            synchronized (agentEntryLock) {
                if (shutdown) return;
                String resolvedToolSessionId = toolSessionId == null || toolSessionId.isBlank()
                        ? sessionId : requireSafeComponent(toolSessionId.trim(), "toolSessionId");
                AgentEntry entry = new AgentEntry(
                        sessionId, agentName != null ? agentName : "unknown",
                        parentSessionId != null ? "subagent" : "parent",
                        parentSessionId, depth, task,
                        projectRoot.toString(),
                        pid, Instant.now(), DEFAULT_AGENT_TTL_SECONDS
                );
                entry.setToolSessionId(resolvedToolSessionId);
                registeredToolSessionId = resolvedToolSessionId;
                entry.setWakeBridge(wakeBridgeAdvertised);
                entry.setRoleName(roleName == null || roleName.isBlank() ? null : roleName.trim());
                writeJsonAtomically(agentsDir.resolve(sessionId + ".agent.json"), entry);
            }
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not register agent: " + e.getMessage());
        }
    }

    /**
     * Put an in-process subagent this session runs on the bus for the length of its run: its
     * own agent entry (parent = this session, same PID) and so its own mailbox, which peers can
     * address and the subagent drains through edit_coordinator. This session's heartbeat keeps
     * the entry alive until {@link #deregisterHostedAgent} or shutdown.
     */
    public void registerHostedAgent(String childSessionId, String task, String agentName, int depth) {
        try {
            // Never throws: a subagent that cannot join the bus still runs, as before.
            String safeChildSessionId = requireSafeComponent(childSessionId, "childSessionId");
            synchronized (agentEntryLock) {
                if (shutdown) return;
                AgentEntry entry = new AgentEntry(
                        safeChildSessionId, agentName != null ? agentName : "unknown",
                        "subagent", sessionId, depth, task,
                        projectRoot.toString(),
                        ProcessHandle.current().pid(), Instant.now(), DEFAULT_AGENT_TTL_SECONDS
                );
                entry.setToolSessionId(safeChildSessionId);
                writeJsonAtomically(agentsDir.resolve(safeChildSessionId + ".agent.json"), entry);
                hostedAgents.add(safeChildSessionId);
            }
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not register subagent " + childSessionId
                    + ": " + e.getMessage());
        }
    }

    /** Take a hosted subagent off the bus when its run ends; its mailbox stays for a resume. */
    public void deregisterHostedAgent(String childSessionId) {
        if (childSessionId == null || !hostedAgents.remove(childSessionId)) return;
        deregisterAgent(childSessionId);
    }

    /**
     * Deregister an ended agent session and release ALL its persisted edit locks, including
     * locks acquired by another manager of that session. Remove locks before presence: a
     * missing presence file alone is not proof that a holder died.
     */
    public void deregisterAgent(String agentSessionId) {
        String endedSession = requireSafeComponent(agentSessionId, "agentSessionId");
        try {
            withCoordinatorLock(AGENT_RELEASE_LOCK_WAIT_MS, () -> {
                deleteSessionLocks(endedSession);
                synchronized (agentEntryLock) {
                    Files.deleteIfExists(agentsDir.resolve(endedSession + ".agent.json"));
                }
                return null;
            });
        } catch (Exception e) {
            // Like releaseAgentLocks, terminal cleanup must not leave locks heartbeating
            // forever just because another coordinator call is busy. The session has ended;
            // remove only its records, and retain presence if any lock deletion fails.
            notifyWarning("[Coordination] Warning: Could not deregister agent under the coordinator lock; "
                    + "releasing its locks directly: " + e.getMessage());
            try {
                deleteSessionLocks(endedSession);
                synchronized (agentEntryLock) {
                    Files.deleteIfExists(agentsDir.resolve(endedSession + ".agent.json"));
                }
            } catch (IOException failure) {
                notifyWarning("[Coordination] Warning: Could not release ended session '" + endedSession
                        + "': " + failure.getMessage());
            }
        }
    }

    /** Ownership comes from the record, not a filename prefix; normally called under the coordinator lock. */
    private int deleteSessionLocks(String endedSession) throws IOException {
        int released = 0;
        for (EditLockEntry entry : readEditLocks()) {
            if (!endedSession.equals(entry.getSessionId())) continue;
            ownedLockIds.remove(entry.getLockId());
            if (Files.deleteIfExists(lockPath(entry.getLockId()))) released++;
        }
        return released;
    }

    /**
     * Query all active (non-stale) agent sessions, evicting stale ones.
     */
    public List<AgentEntry> queryAgents() {
        return queryAgents(false);
    }

    /**
     * Read-only agent snapshot for passive observers (activity dashboard).
     * Agent files are published atomically via rename, so lock-free stat+cache reads
     * avoid contending on the global coordinator lock across concurrent chats.
     */
    public List<AgentEntry> snapshotAgents() {
        return readJsonFilesReadOnly(agentsDir, "*.agent.json", AgentEntry.class, agentSnapshotCache);
    }

    /**
     * Query agent sessions, optionally including stale entries.
     */
    public List<AgentEntry> queryAgents(boolean includeStale) {
        try {
            return withCoordinatorLock(() -> {
                List<AgentEntry> all = readAgentEntries();
                if (includeStale) return all;

                List<AgentEntry> active = new ArrayList<>();
                for (AgentEntry entry : all) {
                    if (agentHasEnded(entry)) {
                        deleteSessionLocks(entry.getSessionId());
                        Path agentFile = agentsDir.resolve(entry.getSessionId() + ".agent.json");
                        Files.deleteIfExists(agentFile);
                    } else {
                        active.add(entry);
                    }
                }
                return active;
            });
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not query agents: " + e.getMessage());
            return Collections.emptyList();
        }
    }

    // ── Project-local Agent Mailbox ───────────────────────────────────────

    /**
     * Deliver an immutable message to another coordination session. Delivery is
     * durable and does not imply that an externally owned model turn was woken.
     */
    public CoordinationMessage sendMessage(String targetSessionId, String kind,
                                           String message, String replyTo) throws IOException {
        return sendMessageAs(sessionId, targetSessionId, kind, message, replyTo);
    }

    /**
     * {@link #sendMessage} under another sending identity this session speaks for: an
     * in-process subagent it hosts, so replies reach that subagent's mailbox, not the host's.
     */
    public CoordinationMessage sendMessageAs(String senderSessionId, String targetSessionId, String kind,
                                             String message, String replyTo) throws IOException {
        return deliver(senderSessionId, targetSessionId, kind, message, replyTo, null);
    }

    /**
     * Agent mail with delivery follow-up: {@code requestedTarget} is resolved to the mailbox it
     * is read from, and the message is retried while unacknowledged and its sender woken when
     * it never arrives — or, with {@code expectReply}, when no reply comes (see
     * {@link MessageDeliveryTracker}). The returned message names the mailbox it went to.
     *
     * @throws IllegalArgumentException when the target names several active sessions, or the
     *                                  message is blank or too large
     */
    public CoordinationMessage sendTrackedMessageAs(String senderSessionId, String requestedTarget,
                                                    String kind, String message, String replyTo,
                                                    boolean expectReply) throws IOException {
        String mailbox = resolveMailTarget(resolveAgentSessionId(requestedTarget));
        CoordinationMessage delivered = deliver(senderSessionId, mailbox, kind, message, replyTo,
                expectReply ? Boolean.TRUE : null);
        deliveryTracker.track(delivered, requestedTarget, Instant.now());
        return delivered;
    }

    /**
     * Mail relayed from an agent on a paired peer host. {@code peerSender} is the routable
     * {@code peer__<peer>__<session>} address replies travel back over. The target resolves like
     * local mail (a truncated id, or the bridged chat a tool host serves). It is not retried and
     * no local sender is woken: the sender lives on the other host.
     */
    public CoordinationMessage deliverFromPeer(String peerSender, String requestedTarget, String kind,
                                               String message, String replyTo, boolean expectReply)
            throws IOException {
        String mailbox = resolveMailTarget(resolveAgentSessionId(requestedTarget));
        return deliver(peerSender, mailbox, kind, message, replyTo, expectReply ? Boolean.TRUE : null);
    }

    /**
     * A reply to {@code messageId} left this host over a peer link instead of a local mailbox:
     * settle the reply this project owed for it, exactly as a local reply would.
     */
    public void settleReplySentOverPeer(String messageId) {
        if (messageId == null || messageId.isBlank()) return;
        deliveryTracker.replied(requireSafeComponent(messageId.trim(), "replyTo"));
    }

    private CoordinationMessage deliver(String senderSessionId, String targetSessionId, String kind,
                                        String message, String replyTo, Boolean expectReply)
            throws IOException {
        String sender = senderSessionId == null || senderSessionId.isBlank()
                ? sessionId : requireSafeComponent(senderSessionId.trim(), "senderSessionId");
        String target = requireSafeComponent(targetSessionId, "targetSessionId");
        String normalizedKind = kind == null || kind.isBlank() ? "message" : kind.trim();
        requireSafeComponent(normalizedKind, "kind");
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message must not be blank");
        }
        if (message.getBytes(StandardCharsets.UTF_8).length > MAX_MESSAGE_BYTES) {
            throw new IllegalArgumentException(
                    "message exceeds " + MAX_MESSAGE_BYTES + " UTF-8 bytes");
        }
        String normalizedReplyTo = replyTo == null || replyTo.isBlank()
                ? null : requireSafeComponent(replyTo, "replyTo");

        Instant now = Instant.now();
        CoordinationMessage delivered = new CoordinationMessage(
                UUID.randomUUID().toString(), sender, target, normalizedKind,
                message, normalizedReplyTo, now,
                now.plusSeconds(DEFAULT_MESSAGE_TTL_SECONDS));
        delivered.setExpectReply(expectReply);
        Path inbox = messagesDir.resolve(target);
        Files.createDirectories(inbox);
        if (Files.isSymbolicLink(inbox) || !Files.isDirectory(inbox, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("mailbox path is not a real directory: " + inbox);
        }
        hardenPermissions(inbox, OWNER_DIRECTORY_PERMISSIONS);
        synchronized (sequenceLock) {
            Map<String, Long> sent = sentSequences.computeIfAbsent(sender,
                    owner -> loadSequences(owner, SENT_SEQUENCES));
            long next = sent.getOrDefault(target, 0L) + 1;
            delivered.setSequence(next);
            // The number is spent only once the message is in the mailbox: a failed send must
            // not look to the recipient like a message that went missing.
            writeJsonAtomically(inbox.resolve(delivered.getMessageId() + ".message.json"), delivered);
            rememberSequence(sent, target, next);
            saveSequences(sender, SENT_SEQUENCES, sent);
        }
        // A reply settles what its recipient was waiting for and what its sender owed.
        if (normalizedReplyTo != null) deliveryTracker.replied(normalizedReplyTo);
        return delivered;
    }

    private Map<String, Long> loadSequences(String owner, String suffix) {
        Map<String, Long> loaded = new LinkedHashMap<>();
        Path file = messageSequenceDir.resolve(owner + suffix);
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                mapper.readTree(file.toFile()).fields().forEachRemaining(entry -> {
                    if (entry.getValue().canConvertToLong()) loaded.put(entry.getKey(), entry.getValue().asLong());
                });
            }
        } catch (IOException | RuntimeException unreadable) {
            // Counting starts again; a lower number is never reported as a gap.
        }
        return loaded;
    }

    private void saveSequences(String owner, String suffix, Map<String, Long> sequences) {
        try {
            Files.createDirectories(messageSequenceDir);
            writeJsonAtomically(messageSequenceDir.resolve(owner + suffix), sequences);
        } catch (IOException | RuntimeException e) {
            // The counters continue in memory for this session.
        }
    }

    /** Most recently used last, so the oldest peer is the one dropped at the cap. */
    private static void rememberSequence(Map<String, Long> sequences, String peer, long sequence) {
        sequences.remove(peer);
        sequences.put(peer, sequence);
        if (sequences.size() > MAX_SEQUENCE_PEERS) {
            sequences.remove(sequences.keySet().iterator().next());
        }
    }

    /**
     * Note the sequence of a message this session is acknowledging. When it skips past numbers
     * that are neither acknowledged nor still waiting in the mailbox, those messages expired or
     * were removed unread, and the session is told how many.
     */
    private void noteReceived(String mailbox, CoordinationMessage message) {
        Long sequence = message.getSequence();
        String sender = message.getSenderSessionId();
        if (sequence == null || sender == null || sender.isBlank()) return;
        long missing = 0;
        synchronized (sequenceLock) {
            Map<String, Long> received = receivedSequences.computeIfAbsent(mailbox,
                    owner -> loadSequences(owner, RECEIVED_SEQUENCES));
            Long last = received.get(sender);
            if (last != null && sequence <= last) return;
            if (last != null && sequence > last + 1) {
                long waiting = readMessages(mailbox, MAX_MESSAGE_RESULTS).stream()
                        .filter(pending -> sender.equals(pending.getSenderSessionId())
                                && pending.getSequence() != null
                                && pending.getSequence() > last && pending.getSequence() < sequence)
                        .count();
                missing = sequence - last - 1 - waiting;
            }
            rememberSequence(received, sender, sequence);
            saveSequences(mailbox, RECEIVED_SEQUENCES, received);
        }
        if (missing > 0) {
            notifyWarning("[Coordination] Warning: " + missing + " earlier message"
                    + (missing == 1 ? "" : "s") + " from " + sender + " never reached "
                    + (mailbox.equals(sessionId) ? "this session" : mailbox)
                    + " (before sequence " + sequence + "); they expired or were removed unread.");
        }
    }

    /** Return pending messages for this session without acknowledging them. */
    public List<CoordinationMessage> readMessages(int maxResults) {
        return readMessages(sessionId, maxResults);
    }

    /**
     * Return pending messages of {@code mailbox} without acknowledging them: this session's
     * own, or that of an in-process subagent it hosts, which has a mailbox of its own.
     */
    public List<CoordinationMessage> readMessages(String mailbox, int maxResults) {
        String owner = mailbox == null || mailbox.isBlank()
                ? sessionId : requireSafeComponent(mailbox.trim(), "mailbox");
        int limit = Math.max(1, Math.min(MAX_MESSAGE_RESULTS, maxResults));
        Path inbox = messagesDir.resolve(owner);
        if (!Files.isDirectory(inbox)) return List.of();

        List<CoordinationMessage> pending = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(inbox, "*.message.json")) {
            for (Path file : stream) {
                try {
                    CoordinationMessage message = mapper.readValue(file.toFile(), CoordinationMessage.class);
                    if (message.isExpired()) {
                        if (Files.deleteIfExists(file)) recordExpiry(message);
                    } else if (owner.equals(message.getTargetSessionId())) {
                        pending.add(message);
                    }
                } catch (IOException e) {
                    notifyWarning("[Coordination] Warning: Could not read message " + file + ": " + e.getMessage());
                }
            }
        } catch (IOException e) {
            notifyWarning("[Coordination] Warning: Could not list mailbox " + inbox + ": " + e.getMessage());
            return List.of();
        }
        pending.sort(Comparator
                .comparing(CoordinationMessage::getSentAt,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(CoordinationMessage::getMessageId,
                        Comparator.nullsLast(Comparator.naturalOrder())));
        return List.copyOf(pending.subList(0, Math.min(limit, pending.size())));
    }

    /** Acknowledge and remove one message from this session's mailbox. */
    public boolean acknowledgeMessage(String messageId) {
        return acknowledgeMessage(sessionId, messageId);
    }

    /** Acknowledge and remove one message from {@code mailbox} (see {@link #readMessages(String, int)}). */
    public boolean acknowledgeMessage(String mailbox, String messageId) {
        String owner = mailbox == null || mailbox.isBlank()
                ? sessionId : requireSafeComponent(mailbox.trim(), "mailbox");
        String safeMessageId = requireSafeComponent(messageId, "messageId");
        Path file = messagesDir.resolve(owner).resolve(safeMessageId + ".message.json");
        try {
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            Instant ackedAt = Instant.now();
            CoordinationMessage acked = recordAck(owner, file, ackedAt);
            boolean removed = Files.deleteIfExists(file);
            if (removed && acked != null) deliveryTracker.owe(owner, acked, ackedAt);
            return removed;
        } catch (IOException e) {
            notifyWarning("[Coordination] Warning: Could not acknowledge message: " + e.getMessage());
            return false;
        }
    }

    /** Acknowledge and remove every pending message from this session's mailbox. */
    public int acknowledgeAllMessages() {
        return acknowledgeAllMessages(sessionId);
    }

    /** Acknowledge and remove every pending message from {@code mailbox}. */
    public int acknowledgeAllMessages(String mailbox) {
        int acknowledged = 0;
        List<CoordinationMessage> pending = readMessages(mailbox, MAX_MESSAGE_RESULTS);
        while (!pending.isEmpty()) {
            int before = acknowledged;
            for (CoordinationMessage message : pending) {
                if (acknowledgeMessage(mailbox, message.getMessageId())) acknowledged++;
            }
            // A file this session cannot delete would otherwise be re-read forever.
            if (acknowledged == before) break;
            pending = readMessages(mailbox, MAX_MESSAGE_RESULTS);
        }
        return acknowledged;
    }

    /** What became of a message its sender asks about. */
    public enum ReceiptState { PENDING, ACKNOWLEDGED, EXPIRED, UNKNOWN }

    /** A sender's view of one message: where it is, and when its recipient took it. */
    public record MessageReceipt(String messageId, ReceiptState state, String targetSessionId,
                                 Instant sentAt, Instant ackedAt, Long latencyMs) { }

    /**
     * Report what became of a message, for the session that sent it. PENDING: it is still in a
     * mailbox. ACKNOWLEDGED: the recipient took it out of its mailbox; for a chat that is its
     * host, which holds the message for the model, so this is not proof the model acted on it.
     * EXPIRED: nobody took it within its 24 hours. UNKNOWN: no trace, because it was settled
     * before last month or was never sent in this project.
     */
    public MessageReceipt messageStatus(String messageId) {
        String id = resolveMessageId(requireSafeComponent(messageId, "messageId"));
        try (DirectoryStream<Path> inboxes = Files.newDirectoryStream(messagesDir)) {
            for (Path inbox : inboxes) {
                Path file = inbox.resolve(id + ".message.json");
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                CoordinationMessage pending = mapper.readValue(file.toFile(), CoordinationMessage.class);
                return new MessageReceipt(id,
                        pending.isExpired() ? ReceiptState.EXPIRED : ReceiptState.PENDING,
                        pending.getTargetSessionId(), pending.getSentAt(), null, null);
            }
        } catch (IOException | RuntimeException unreadable) {
            // An unreadable mailbox says nothing about this message; the journal may still know.
        }
        YearMonth month = YearMonth.now(ZoneId.systemDefault());
        for (YearMonth journalMonth : List.of(month, month.minusMonths(1))) {
            Path journal = messageAcksDir.resolve(journalMonth + ".jsonl");
            if (!Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                for (String line : Files.readAllLines(journal, StandardCharsets.UTF_8)) {
                    if (!line.contains(id)) continue;
                    JsonNode ack = mapper.readTree(line);
                    if (!id.equals(ack.path("messageId").asText())) continue;
                    if (ack.path("expired").asBoolean(false)) {
                        return new MessageReceipt(id, ReceiptState.EXPIRED,
                                ack.path("targetSessionId").asText(null),
                                journalInstant(ack.path("sentAt")), null, null);
                    }
                    return new MessageReceipt(id, ReceiptState.ACKNOWLEDGED,
                            ack.path("targetSessionId").asText(null),
                            journalInstant(ack.path("sentAt")), journalInstant(ack.path("ackedAt")),
                            ack.has("latencyMs") ? ack.path("latencyMs").asLong() : null);
                }
            } catch (IOException | RuntimeException unreadable) {
                notifyWarning("[Coordination] Warning: Could not read the ack journal " + journal
                        + ": " + unreadable.getMessage());
            }
        }
        return new MessageReceipt(id, ReceiptState.UNKNOWN, null, null, null, null);
    }

    /**
     * The full id a shortened message id names. Listings and replies print the first 8
     * characters; a receipt asked for by that prefix must find the message rather than say it
     * was never sent. A full UUID, or a prefix nothing matches, is returned as given.
     *
     * @throws IllegalArgumentException when the prefix names several messages
     */
    private String resolveMessageId(String id) {
        if (id.length() >= 36) return id;
        Set<String> matches = new TreeSet<>();
        try (DirectoryStream<Path> inboxes = Files.newDirectoryStream(messagesDir)) {
            for (Path inbox : inboxes) {
                if (!Files.isDirectory(inbox, LinkOption.NOFOLLOW_LINKS)) continue;
                try (DirectoryStream<Path> files = Files.newDirectoryStream(inbox, id + "*.message.json")) {
                    for (Path file : files) {
                        String name = file.getFileName().toString();
                        matches.add(name.substring(0, name.length() - ".message.json".length()));
                    }
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            // The journal below may still know it.
        }
        YearMonth month = YearMonth.now(ZoneId.systemDefault());
        for (YearMonth journalMonth : List.of(month, month.minusMonths(1))) {
            Path journal = messageAcksDir.resolve(journalMonth + ".jsonl");
            if (!Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                for (String line : Files.readAllLines(journal, StandardCharsets.UTF_8)) {
                    if (!line.contains(id)) continue;
                    String full = mapper.readTree(line).path("messageId").asText("");
                    if (full.startsWith(id)) matches.add(full);
                }
            } catch (IOException | RuntimeException unreadable) {
                // messageStatus reports an unreadable journal itself.
            }
        }
        if (matches.size() > 1) {
            throw new IllegalArgumentException("message id '" + id + "' matches several messages: "
                    + String.join(", ", matches) + "; give the full id");
        }
        return matches.isEmpty() ? id : matches.iterator().next();
    }

    private static Instant journalInstant(JsonNode value) {
        try {
            return value.isTextual() ? Instant.parse(value.asText()) : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    /**
     * Append one journal line for an acknowledged message before its file is deleted: message id,
     * sender, target, kind, sent time, ack time and the send→ack latency. A journal failure never
     * blocks the ack itself — the message still leaves the mailbox — but it is disclosed.
     *
     * @return the acknowledged message, or null when it could not be read
     */
    private CoordinationMessage recordAck(String mailbox, Path messageFile, Instant ackedAt) {
        CoordinationMessage message = null;
        try {
            message = mapper.readValue(messageFile.toFile(), CoordinationMessage.class);
            ObjectNode line = mapper.createObjectNode();
            line.put("messageId", message.getMessageId());
            line.put("senderSessionId", message.getSenderSessionId());
            line.put("targetSessionId", mailbox);
            line.put("kind", message.getKind());
            if (message.getSentAt() != null) {
                line.put("sentAt", message.getSentAt().toString());
                line.put("latencyMs", Math.max(0, Duration.between(message.getSentAt(), ackedAt).toMillis()));
            }
            line.put("ackedAt", ackedAt.toString());
            if (message.getSequence() != null) line.put("sequence", message.getSequence());
            appendAckJournal(line, ackedAt);
            noteReceived(mailbox, message);
        } catch (IOException | RuntimeException e) {
            notifyWarning("[Coordination] Warning: Could not record message ack: " + e.getMessage());
        }
        return message;
    }

    /** Journal a message nobody took before it expired, so its sender's receipt says so. */
    private void recordExpiry(CoordinationMessage message) {
        try {
            Instant now = Instant.now();
            ObjectNode line = mapper.createObjectNode();
            line.put("messageId", message.getMessageId());
            line.put("senderSessionId", message.getSenderSessionId());
            line.put("targetSessionId", message.getTargetSessionId());
            line.put("kind", message.getKind());
            if (message.getSentAt() != null) line.put("sentAt", message.getSentAt().toString());
            if (message.getSequence() != null) line.put("sequence", message.getSequence());
            line.put("expired", true);
            line.put("expiredAt", now.toString());
            appendAckJournal(line, now);
        } catch (IOException | RuntimeException e) {
            notifyWarning("[Coordination] Warning: Could not record message expiry: " + e.getMessage());
        }
        notifySenderOfExpiry(message);
    }

    /**
     * Tell a message's sender, by mail in their own mailbox, that nobody took the message
     * before it expired. The notice is informational — it appears when the sender reads mail
     * but never stops their next tool call — and is never sent for a notice itself, so expiry
     * cannot cascade. A sender whose session is gone still finds the notice when it resumes.
     * A failed notice is disclosed but never blocks the purge or the journal.
     */
    private void notifySenderOfExpiry(CoordinationMessage message) {
        String sender = message.getSenderSessionId();
        if (sender == null || sender.isBlank()
                || CoordinationMessage.EXPIRY_NOTICE_KIND.equals(message.getKind())
                || sender.equals(sessionId)) {
            return;
        }
        String target = message.getTargetSessionId() == null || message.getTargetSessionId().isBlank()
                ? "its recipient" : message.getTargetSessionId();
        String text = "Your message " + message.getMessageId()
                + " (kind=" + message.getKind()
                + (message.getSentAt() == null ? "" : ", sent " + message.getSentAt())
                + ") to " + target + " expired unread and was removed from their mailbox.";
        try {
            sendMessage(resolveMailTarget(sender), CoordinationMessage.EXPIRY_NOTICE_KIND, text, null);
        } catch (IOException | IllegalArgumentException e) {
            notifyWarning("[Coordination] Warning: Could not notify " + sender + " that message "
                    + message.getMessageId() + " expired: " + e.getMessage());
        }
    }

    private void appendAckJournal(ObjectNode line, Instant at) throws IOException {
        synchronized (ackJournalLock) {
            Files.createDirectories(messageAcksDir);
            hardenPermissions(messageAcksDir, OWNER_DIRECTORY_PERMISSIONS);
            Path journal = messageAcksDir.resolve(
                    YearMonth.from(at.atZone(ZoneId.systemDefault())) + ".jsonl");
            Files.writeString(journal, mapper.writeValueAsString(line) + "\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    // ── Wake bridge and mail routing ──────────────────────────────────────

    /**
     * Record that this session drains its mailbox into its model's turn (the interactive
     * chat's queue bridge). Tool hosts launched for this session then send wakes and mail
     * here instead of to a mailbox nothing reads while the model is idle.
     */
    public void advertiseWakeBridge(boolean available) {
        wakeBridgeAdvertised = available;
        Path agentFile = agentsDir.resolve(sessionId + ".agent.json");
        try {
            synchronized (agentEntryLock) {
                if (shutdown || !Files.isRegularFile(agentFile, LinkOption.NOFOLLOW_LINKS)) return;
                AgentEntry entry = mapper.readValue(agentFile.toFile(), AgentEntry.class);
                if (entry.isWakeBridge() == available) return;
                entry.setWakeBridge(available);
                writeJsonAtomically(agentFile, entry);
            }
        } catch (IOException e) {
            notifyWarning("[Coordination] Warning: Could not advertise the wake bridge: " + e.getMessage());
        }
    }

    /**
     * The session whose mailbox bridge can hand a message to the model this tool host serves:
     * the registered parent, when it is alive and advertises a bridge. Null for a host with
     * no parent chat (an external MCP client, a subagent's tool host).
     */
    public String wakeBridgeSessionId() {
        String parent = registeredParentSessionId;
        AgentEntry chat = readAgentEntry(parent);
        return chat != null && chat.isWakeBridge() && !agentHasEnded(chat) ? parent : null;
    }

    /**
     * Whether this session is the tool host of a chat, so a wake it raises belongs in that
     * chat's turn even when the chat's bridge is not up right now.
     */
    public boolean servesChat() {
        String parent = registeredParentSessionId;
        return parent != null && parent.equals(registeredToolSessionId);
    }

    /** The chat this session is the tool host of, or null when it serves none. */
    public String servedChatSessionId() {
        return servesChat() ? registeredParentSessionId : null;
    }

    /** The wakes this host owes its chat, and the waits that would end with this host. */
    public HostWakeOutbox wakeOutbox() {
        return wakeOutbox;
    }

    /**
     * Hand a host-raised wake to the parent chat, which injects it into the model's turn.
     *
     * @return false when no chat bridge can take it; the caller keeps the wake pending
     */
    public boolean sendWake(String kind, String message) {
        String target = wakeBridgeSessionId();
        if (target == null) return false;
        try {
            sendMessage(target, CoordinationMessage.WAKE_KIND_PREFIX + kind, message, null);
            return true;
        } catch (IOException | IllegalArgumentException e) {
            notifyWarning("[Coordination] Warning: Could not deliver wake to " + target
                    + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * Resolve a session id as an agent typed it, possibly the truncated form listings print,
     * to the one active session it names. An id that matches nothing active is returned
     * unchanged: a closed session still collects its mail when it resumes.
     *
     * @throws IllegalArgumentException when the id is blank or names several active sessions
     */
    public String resolveAgentSessionId(String requested) {
        String wanted = requested == null ? "" : requested.trim();
        while (wanted.endsWith(".") || wanted.endsWith("…")) {
            wanted = wanted.substring(0, wanted.length() - 1);
        }
        if (wanted.isEmpty()) throw new IllegalArgumentException("target session id is blank");
        List<String> matches = new ArrayList<>();
        for (AgentEntry agent : queryAgents()) {
            String id = agent.getSessionId();
            if (id == null) continue;
            if (id.equals(wanted)) return id;
            if (id.startsWith(wanted)) matches.add(id);
        }
        if (matches.size() > 1) {
            throw new IllegalArgumentException("target session id '" + wanted
                    + "' matches several active sessions: " + String.join(", ", matches));
        }
        return matches.isEmpty() ? wanted : matches.get(0);
    }

    /**
     * The mailbox mail for {@code target} belongs in. A tool host that serves a bridged chat
     * cannot interrupt its own model, so its mail goes to that chat.
     */
    public String resolveMailTarget(String target) {
        AgentEntry agent = readAgentEntry(target);
        String chat = agent == null ? null : bridgedChatOf(agent);
        return chat != null ? chat : target;
    }

    /** The bridged chat {@code agent} is the tool host of, or null. */
    private String bridgedChatOf(AgentEntry agent) {
        String parent = agent.getParentSessionId();
        if (parent == null || parent.isBlank() || !parent.equals(agent.getToolSessionId())) return null;
        AgentEntry chat = readAgentEntry(parent);
        return chat != null && chat.isWakeBridge() && !agentHasEnded(chat) ? parent : null;
    }

    /** Whether {@code sessionId} is a live chat whose mailbox bridge hands mail to its model. */
    public boolean isBridgedChat(String sessionId) {
        AgentEntry chat = readAgentEntry(sessionId);
        return chat != null && chat.isWakeBridge() && !agentHasEnded(chat);
    }

    /**
     * The id this session's own mail is signed with, so replies come back where they are read.
     * A tool host of a bridged chat signs as that chat: its own {@code mcp-stdio-*} id changes
     * with every launch, and a reply sent there was never read once the host had exited.
     */
    public String mailIdentity() {
        String chat = servedChatSessionId();
        return chat != null && isBridgedChat(chat) ? chat : sessionId;
    }

    /**
     * Replies {@code mailbox} owes: messages it acknowledged that expect an answer it has not
     * sent. Null or blank means this session — together with the chat it is the tool host of,
     * whose mail the chat's bridge acknowledges but whose model makes its calls here.
     */
    public List<OwedReply> owedReplies(String mailbox) {
        Set<String> owners = new HashSet<>();
        if (mailbox == null || mailbox.isBlank() || mailbox.trim().equals(sessionId)) {
            owners.add(sessionId);
            String chat = servedChatSessionId();
            if (chat != null) owners.add(chat);
        } else {
            owners.add(mailbox.trim());
        }
        return deliveryTracker.owedReplies(owners, Instant.now());
    }

    /**
     * Replies {@code mailbox} owes in the project around {@code workDir}, read without a manager
     * (no heartbeat, no registration): for the provider's pre-tool hook, a fresh JVM per call.
     * Fails open — an unreadable record or directory reports nothing owed.
     */
    public static List<OwedReply> owedRepliesIn(Path workDir, String mailbox) {
        if (workDir == null || mailbox == null || mailbox.isBlank()) return List.of();
        try {
            Path normalized = workDir.toAbsolutePath().normalize();
            Path root = new KompileProjectStore().findProjectRoot(normalized).orElse(normalized);
            ObjectMapper reader = JsonUtils.standardMapper().copy();
            reader.registerModule(new JavaTimeModule());
            return MessageDeliveryTracker.readOwedReplies(
                    MessageDeliveryTracker.owedDirectory(root.resolve(".kompile").resolve("coordination")),
                    reader, Set.of(mailbox.trim()), Instant.now(), false);
        } catch (IOException | RuntimeException unreadable) {
            return List.of();
        }
    }

    /** Follow up the mail this session and the subagents it hosts have sent. */
    private void sweepDeliveries() {
        if (shutdown) return;
        try {
            sweepDeliveries(Instant.now());
        } catch (RuntimeException e) {
            notifyWarning("[Coordination] Warning: Could not follow up sent messages: " + e.getMessage());
        }
    }

    /** {@link #sweepDeliveries()} as of {@code now}; tests drive the clock through it. */
    void sweepDeliveries(Instant now) {
        Set<String> senders = new HashSet<>(hostedAgents);
        senders.add(sessionId);
        deliveryTracker.sweep(senders, now);
    }

    /**
     * Move a pending message to the mailbox its recipient is read from now. The copy lands
     * before the original goes, so the message is never missing from both.
     *
     * @return false when the message is no longer in {@code fromMailbox} or could not be moved
     */
    boolean moveMessage(String messageId, String fromMailbox, String toMailbox) {
        try {
            String id = requireSafeComponent(messageId, "messageId");
            Path source = messagesDir.resolve(requireSafeComponent(fromMailbox, "mailbox"))
                    .resolve(id + ".message.json");
            if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) return false;
            CoordinationMessage message = mapper.readValue(source.toFile(), CoordinationMessage.class);
            String target = requireSafeComponent(toMailbox, "mailbox");
            message.setTargetSessionId(target);
            Path inbox = messagesDir.resolve(target);
            ensurePrivateDirectory(inbox);
            writeJsonAtomically(inbox.resolve(id + ".message.json"), message);
            Files.deleteIfExists(source);
            return true;
        } catch (IOException | RuntimeException e) {
            notifyWarning("[Coordination] Warning: Could not redeliver message " + messageId
                    + " to " + toMailbox + ": " + e.getMessage());
            return false;
        }
    }

    /** Create {@code directory} (a real one, never a link) readable by this user only. */
    void ensurePrivateDirectory(Path directory) throws IOException {
        Files.createDirectories(directory);
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("not a real directory: " + directory);
        }
        hardenPermissions(directory, OWNER_DIRECTORY_PERMISSIONS);
    }

    /** Report a coordination problem where this session shows its diagnostics. */
    void warn(String message) {
        notifyWarning(message);
    }

    private AgentEntry readAgentEntry(String agentSessionId) {
        if (agentSessionId == null || agentSessionId.isBlank()) return null;
        try {
            Path agentFile = agentsDir.resolve(
                    requireSafeComponent(agentSessionId, "sessionId") + ".agent.json");
            if (!Files.isRegularFile(agentFile, LinkOption.NOFOLLOW_LINKS)) return null;
            return mapper.readValue(agentFile.toFile(), AgentEntry.class);
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * One mailbox per recipient. A chat and the tool host it launched are the same agent:
     * mail for both goes to the chat when its bridge can deliver it, and a session never
     * broadcasts to its own chat or its own tool host.
     */
    private Set<String> broadcastTargets() {
        String ownChat = registeredParentSessionId != null
                && registeredParentSessionId.equals(registeredToolSessionId)
                ? registeredParentSessionId : null;
        Set<String> targets = new LinkedHashSet<>();
        for (AgentEntry agent : queryAgents()) {
            String target = agent.getSessionId();
            if (target == null || target.equals(sessionId)) continue;
            if (sessionId.equals(agent.getParentSessionId())
                    && sessionId.equals(agent.getToolSessionId())) continue;
            String chat = bridgedChatOf(agent);
            targets.add(chat != null ? chat : target);
        }
        targets.remove(sessionId);
        if (ownChat != null) targets.remove(ownChat);
        return targets;
    }

    /** Deliver the same durable message to every other active project agent. */
    public List<CoordinationMessage> broadcastMessage(String kind, String message,
                                                      String replyTo) {
        return broadcastMessageAs(sessionId, kind, message, replyTo);
    }

    /**
     * {@link #broadcastMessage} sent by an in-process subagent this session hosts: it reaches
     * every other active agent, this session (its host) included, and never the subagent itself.
     */
    public List<CoordinationMessage> broadcastMessageAs(String senderSessionId, String kind,
                                                        String message, String replyTo) {
        String sender = senderSessionId == null || senderSessionId.isBlank()
                ? sessionId : senderSessionId.trim();
        Set<String> targets = broadcastTargets();
        if (!sender.equals(sessionId)) {
            targets.add(resolveMailTarget(sessionId));
            targets.remove(sender);
        }
        return deliverToAll(sender, targets, kind, message, replyTo);
    }

    /**
     * {@link #broadcastMessage} for a chat this manager only relays for, such as a web chat
     * between runs that sends through a short-lived {@link #forCli} manager: it reaches every
     * other active agent and never the sender or this relay. It is not hosted here, so unlike
     * {@link #broadcastMessageAs} the relay's own mailbox gets no copy.
     */
    public List<CoordinationMessage> relayBroadcast(String senderSessionId, String kind,
                                                    String message, String replyTo) {
        String sender = requireSafeComponent(
                Objects.requireNonNull(senderSessionId, "senderSessionId").trim(), "senderSessionId");
        Set<String> targets = new LinkedHashSet<>();
        for (String target : broadcastTargets()) {
            if (target.equals(sender)) continue;
            AgentEntry agent = readAgentEntry(target);
            // The sender's own tool host is the sender, as broadcastTargets treats this session's.
            if (agent != null && sender.equals(agent.getParentSessionId())
                    && sender.equals(agent.getToolSessionId())) continue;
            targets.add(target);
        }
        return deliverToAll(sender, targets, kind, message, replyTo);
    }

    /**
     * {@code broadcast_message topic=<t>}: the same durable message to every active peer that
     * subscribed to the topic with {@link #subscribeTopics(String, List)} — unrelated agents
     * never receive it. The sender never receives its own broadcast, and a hosted subagent's
     * host chat is included only when that chat subscribed.
     */
    public List<CoordinationMessage> broadcastToTopic(String senderSessionId, String topic,
                                                      String kind, String message, String replyTo) {
        String sender = senderSessionId == null || senderSessionId.isBlank()
                ? sessionId : senderSessionId.trim();
        Set<String> allowed = topicSubscribers(topic);
        Set<String> targets = broadcastTargets();
        targets.retainAll(allowed);
        if (!sender.equals(sessionId)) {
            String hostMailbox = resolveMailTarget(sessionId);
            if (allowed.contains(hostMailbox)) targets.add(hostMailbox);
            targets.remove(sender);
        }
        return deliverToAll(sender, targets, kind, message, replyTo);
    }

    private List<CoordinationMessage> deliverToAll(String sender, Set<String> targets,
                                                   String kind, String message, String replyTo) {
        List<CoordinationMessage> delivered = new ArrayList<>();
        for (String target : targets) {
            try {
                delivered.add(sendMessageAs(sender, target, kind, message, replyTo));
            } catch (IOException | IllegalArgumentException e) {
                notifyWarning("[Coordination] Warning: Could not broadcast to " + target
                        + ": " + e.getMessage());
            }
        }
        return List.copyOf(delivered);
    }

    // ── Broadcast topic subscriptions ────────────────────────────────────

    /**
     * Replace {@code mailbox}'s broadcast topic subscriptions and return the active list.
     * Passing none clears the subscription; a mailbox without subscriptions only receives
     * topic-less broadcasts and direct mail.
     */
    public List<String> subscribeTopics(String mailbox, List<String> topics) throws IOException {
        String owner = mailbox == null || mailbox.isBlank()
                ? sessionId : requireSafeComponent(mailbox.trim(), "mailbox");
        List<String> cleaned = topics == null ? List.of() : topics.stream()
                .filter(topic -> topic != null && !topic.isBlank())
                .map(topic -> requireSafeComponent(topic.trim(), "topic"))
                .distinct()
                .limit(MAX_TOPIC_SUBSCRIPTIONS)
                .toList();
        synchronized (subscriptionLock) {
            Map<String, List<String>> subscriptions = readSubscriptions();
            if (cleaned.isEmpty()) {
                subscriptions.remove(owner);
            } else {
                subscriptions.put(owner, cleaned);
            }
            writeJsonAtomically(subscriptionsPath, subscriptions);
        }
        return cleaned;
    }

    /** Topics {@code mailbox} is subscribed to; empty when it is not subscribed to any. */
    public List<String> subscribedTopics(String mailbox) {
        String owner = mailbox == null || mailbox.isBlank() ? sessionId : mailbox.trim();
        synchronized (subscriptionLock) {
            List<String> topics = readSubscriptions().get(owner);
            return topics == null ? List.of() : List.copyOf(topics);
        }
    }

    private Set<String> topicSubscribers(String topic) {
        synchronized (subscriptionLock) {
            Set<String> subscribers = new HashSet<>();
            for (Map.Entry<String, List<String>> entry : readSubscriptions().entrySet()) {
                if (entry.getValue().contains(topic)) {
                    subscribers.add(entry.getKey());
                }
            }
            return subscribers;
        }
    }

    /** An unreadable subscription file costs the topic nothing but this one delivery. */
    private Map<String, List<String>> readSubscriptions() {
        if (!Files.exists(subscriptionsPath)) return new LinkedHashMap<>();
        try {
            return mapper.readValue(subscriptionsPath.toFile(),
                    new TypeReference<LinkedHashMap<String, List<String>>>() { });
        } catch (IOException | IllegalArgumentException corrupt) {
            return new LinkedHashMap<>();
        }
    }

    // ── User-wide High-memory Activity Coordination ───────────────────────

    public ActivityWaitRegistry activityWaits() {
        return activityWaits;
    }

    /** One-shot wake-me-when-this-file-unlocks monitors; see {@link EditLockMonitorRegistry}. */
    public EditLockMonitorRegistry editLockMonitors() {
        return editLockMonitors;
    }

    // ── Named Locks ───────────────────────────────────────────────────────

    /** Named locks held across tool calls and handed over in arrival order. */
    public CoordinationLockManager namedLocks() {
        return namedLocks;
    }

    /**
     * The identity this session holds named locks under: the chat it is the tool host of, so
     * a lock outlives a host restart and its notifications reach the model, else itself.
     */
    public String lockOwnerSession() {
        String chat = servedChatSessionId();
        return chat != null ? chat : sessionId;
    }

    /** Lock notifications are wake mail: durable, acknowledged, and injected into the turn. */
    private void sendLockNotice(String owner, String text) throws IOException {
        // A script or command holding a lock has nobody reading mail.
        if (owner.startsWith(CoordinationLockManager.PROCESS_OWNER_PREFIX)) return;
        sendMessage(resolveMailTarget(owner),
                CoordinationMessage.WAKE_KIND_PREFIX + CoordinationLockManager.WAKE_KIND, text, null);
    }

    public SystemActivityCoordinator.ReservationResult reserveHighMemoryActivity(
            String agentName, String kind, String toolName, String description) {
        return reserveHighMemoryActivity(agentName, kind, toolName, description, List.of("*"));
    }

    public SystemActivityCoordinator.ReservationResult reserveHighMemoryActivity(
            String agentName, String kind, String toolName, String description, List<String> lanes) {
        return reserveHighMemoryActivity(agentName, kind, toolName, description, lanes,
                ResourceWeights.NONE, null);
    }

    /** Weighted admission: lanes plus declared weights against {@code budget} (null: lanes only). */
    public SystemActivityCoordinator.ReservationResult reserveHighMemoryActivity(
            String agentName, String kind, String toolName, String description, List<String> lanes,
            ResourceWeights weights, ResourceBudget budget) {
        return systemActivityCoordinator.reserve(
                resolvePublishedAgentName(agentName), kind, toolName, description, lanes, weights, budget);
    }

    public List<CoordinationActivity> queryHighMemoryActivities() {
        return systemActivityCoordinator.queryActive();
    }

    /**
     * Take or keep this session's place in line for the high-memory lane and report whether the
     * lane is free and the place is first. An unreadable lane reads as "not yet".
     */
    public boolean awaitHighMemoryTurn(String kind, String description) {
        return awaitHighMemoryTurn(kind, description, List.of("*"));
    }

    public boolean awaitHighMemoryTurn(String kind, String description, List<String> lanes) {
        return systemActivityCoordinator.awaitTurn(kind, description, lanes);
    }

    public boolean awaitHighMemoryTurn(String kind, String description, List<String> lanes,
                                       ResourceWeights weights, ResourceBudget budget) {
        return systemActivityCoordinator.awaitTurn(kind, description, lanes, weights, budget);
    }

    /** Give up the place in line once this session's work has been admitted. */
    public void leaveHighMemoryQueue() {
        systemActivityCoordinator.leaveQueue();
    }

    /** Sessions waiting for the high-memory lane, first in line first. */
    public List<SystemActivityCoordinator.Waiter> queryHighMemoryWaiters() {
        return systemActivityCoordinator.queryWaiters();
    }

    public boolean attachHighMemoryActivity(String activityId, String processId,
                                            long processPid, String externalId) {
        return systemActivityCoordinator.attach(
                activityId, processId, processPid, externalId);
    }

    public boolean releaseHighMemoryActivity(String activityId) {
        return systemActivityCoordinator.release(activityId);
    }

    public int releaseHighMemoryActivityByExternalId(String externalId) {
        return systemActivityCoordinator.releaseByExternalId(externalId);
    }

    // ── Process Publication ───────────────────────────────────────────────

    /**
     * Publish a background process to the shared coordination state.
     */
    public void publishProcess(String processId, String command, String description,
                               long pid, String state, String outputFile, String agentName) {
        publishProcess(processId, command, description, pid, state, outputFile,
                agentName, null, null, Instant.now(), null, null);
    }

    /** Publish a process with enough owner and terminal metadata for live dashboards. */
    public void publishProcess(String processId, String command, String description,
                               long pid, String state, String outputFile, String agentName,
                               String roleName, String kind, Instant startedAt,
                               Instant endedAt, Integer exitCode) {
        ResourcePolicy.Decision decision = ResourcePolicy.classify(projectRoot,
                "process", mapper.createObjectNode().put("action", "launch").put("command", command));
        publishProcess(processId, command, description, pid, state, outputFile, agentName, roleName, kind,
                startedAt, endedAt, exitCode, decision.resourceClass(), decision.lanes());
    }

    public void publishProcess(String processId, String command, String description,
                               long pid, String state, String outputFile, String agentName,
                               String roleName, String kind, Instant startedAt,
                               Instant endedAt, Integer exitCode, String resourceClass) {
        publishProcess(processId, command, description, pid, state, outputFile, agentName, roleName, kind,
                startedAt, endedAt, exitCode, resourceClass, null);
    }

    public void publishProcess(String processId, String command, String description,
                               long pid, String state, String outputFile, String agentName,
                               String roleName, String kind, Instant startedAt,
                               Instant endedAt, Integer exitCode, String resourceClass,
                               List<String> lanes) {
        String safeProcessId = requireSafeComponent(processId, "processId");
        String resolvedState = state == null || state.isBlank() ? "RUNNING" : state.trim();
        Instant now = Instant.now();
        try {
            withCoordinatorLock(PROCESS_LIFECYCLE_LOCK_WAIT_MS, () -> {
                ProcessCoordEntry entry = new ProcessCoordEntry(
                        safeProcessId, sessionId, resolvePublishedAgentName(agentName),
                        command, description, pid, resolvedState,
                        startedAt != null ? startedAt : now, outputFile,
                        DEFAULT_PROCESS_TTL_SECONDS
                );
                entry.setRoleName(roleName == null || roleName.isBlank() ? null : roleName.trim());
                entry.setKind(kind == null || kind.isBlank() ? null : kind.trim());
                entry.setResourceClass(resourceClass);
                entry.setLanes(lanes);
                entry.setEndedAt(endedAt);
                entry.setExitCode(exitCode);
                entry.setParentSessionId(registeredParentSessionId);
                if (entry.isTerminalState()) {
                    entry.setEndedAt(endedAt != null ? endedAt : now);
                    entry.setLastHeartbeat(entry.getEndedAt());
                    entry.setTtlSeconds(DEFAULT_TERMINAL_PROCESS_TTL_SECONDS);
                }
                Path procFile = processFile(sessionId, safeProcessId);
                writeJsonAtomically(procFile, entry);
                return null;
            });
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not publish process: " + e.getMessage());
        }
    }

    /**
     * Update the state of a published process.
     */
    public void updateProcessState(String processId, String state) {
        updateProcessState(processId, state, null, null);
    }

    /** Update a published process, retaining terminal time and exit status when available. */
    public void updateProcessState(String processId, String state,
                                   Instant endedAt, Integer exitCode) {
        updateProcessState(processId, state, endedAt, exitCode, null);
    }

    /**
     * Operator-initiated state update (e.g. kill from {@code kompile processes kill}) targeting
     * a published process entry owned by another session in the same project coordination store.
     */
    public boolean updateForeignProcessState(String ownerSessionId, String processId, String state,
                                             Instant endedAt, Integer exitCode) {
        String safeOwner = requireSafeComponent(ownerSessionId, "ownerSessionId");
        String safeProcessId = requireSafeComponent(processId, "processId");
        try {
            Path procFile = processFile(safeOwner, safeProcessId);
            if (!Files.exists(procFile)) {
                return false;
            }
            Boolean updated = withCoordinatorLock(PROCESS_LIFECYCLE_LOCK_WAIT_MS, () -> {
                if (shutdown || !Files.exists(procFile)) {
                    return false;
                }
                ProcessCoordEntry entry = mapper.readValue(procFile.toFile(), ProcessCoordEntry.class);
                entry.setState(state);
                Instant now = Instant.now();
                if (entry.isTerminalState()) {
                    entry.setEndedAt(endedAt != null ? endedAt : now);
                    entry.setExitCode(exitCode);
                    entry.setTtlSeconds(DEFAULT_TERMINAL_PROCESS_TTL_SECONDS);
                }
                entry.setLastHeartbeat(now);
                writeJsonAtomically(procFile, entry);
                return true;
            });
            if (!isRunningProcessState(state)) {
                systemActivityCoordinator.releaseByProcess(safeProcessId);
            }
            return Boolean.TRUE.equals(updated);
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not update process state: " + e.getMessage());
            return false;
        }
    }

    /** Publish child display metadata with the same ownership/locking rules as lifecycle state. */
    public void updateProcessState(String processId, String state,
                                   Instant endedAt, Integer exitCode, Map<String, String> metadata) {
        String safeProcessId = requireSafeComponent(processId, "processId");
        try {
            Path procFile = processFile(sessionId, safeProcessId);
            if (Files.exists(procFile)) {
                // Coalesced child telemetry may be the last update before a long pause.
                // Unlike a disposable heartbeat, it must survive simultaneous sibling publications.
                withCoordinatorLock(isRunningProcessState(state) && metadata == null
                        ? 0L : PROCESS_LIFECYCLE_LOCK_WAIT_MS, () -> {
                    // Re-check inside the lock: shutdown() deletes proc files under this
                    // same lock, and a publication that started before shutdown() can
                    // otherwise reach here after the file is gone and resurrect it.
                    if (shutdown || !Files.exists(procFile)) {
                        return null;
                    }
                    ProcessCoordEntry entry = mapper.readValue(procFile.toFile(), ProcessCoordEntry.class);
                    entry.setState(state);
                    if (metadata != null) entry.setMetadata(Map.copyOf(metadata));
                    Instant now = Instant.now();
                    if (entry.isTerminalState()) {
                        entry.setEndedAt(endedAt != null ? endedAt : now);
                        entry.setExitCode(exitCode);
                        entry.setTtlSeconds(DEFAULT_TERMINAL_PROCESS_TTL_SECONDS);
                    }
                    entry.setLastHeartbeat(now);
                    writeJsonAtomically(procFile, entry);
                    return null;
                });
            }
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not update process state: " + e.getMessage());
        }
        if (!isRunningProcessState(state)) {
            systemActivityCoordinator.releaseByProcess(safeProcessId);
        }
    }

    /**
     * Record whether this session holds a completion monitor on a published process,
     * so the parent session can be woken when the process ends.
     */
    public void updateProcessMonitor(String processId, boolean monitored, String message) {
        String safeProcessId = requireSafeComponent(processId, "processId");
        String resolvedMessage = !monitored || message == null || message.isBlank()
                ? null : message.strip();
        try {
            Path procFile = processFile(sessionId, safeProcessId);
            if (Files.exists(procFile)) {
                withCoordinatorLock(PROCESS_LIFECYCLE_LOCK_WAIT_MS, () -> {
                    // Same in-lock re-check as updateProcessState: shutdown() may delete
                    // this proc file under the lock between the check above and here.
                    if (shutdown || !Files.exists(procFile)) {
                        return null;
                    }
                    ProcessCoordEntry entry = mapper.readValue(procFile.toFile(), ProcessCoordEntry.class);
                    entry.setMonitored(monitored);
                    entry.setMonitorMessage(resolvedMessage);
                    writeJsonAtomically(procFile, entry);
                    return null;
                });
            }
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not update process monitor: " + e.getMessage());
        }
    }

    /**
     * Remove a process from the shared coordination state.
     */
    public boolean unpublishProcess(String processId) {
        String safeProcessId = requireSafeComponent(processId, "processId");
        try {
            Path procFile = processFile(sessionId, safeProcessId);
            boolean deleted = Files.deleteIfExists(procFile);
            systemActivityCoordinator.releaseByProcess(safeProcessId);
            return deleted;
        } catch (IOException e) {
            notifyWarning("[Coordination] Warning: Could not unpublish process: " + e.getMessage());
            return false;
        }
    }

    // ── Cross-session process cancellation ────────────────────────────────

    /**
     * Ask the session that published {@code processId} to stop it. A chat's MCP
     * server runs its task/subagent/process work in its own JVM, so the chat that
     * mirrors those rows cannot stop them itself; the owner drains these requests
     * and stops its own entry, then publishes the terminal state as usual.
     *
     * @param requesterSessionId the chat asking; the owner honors only its registered parent
     * @return whether the request was recorded (not whether the work has stopped yet)
     */
    public boolean requestProcessCancel(String ownerSessionId, String processId, String requesterSessionId) {
        try {
            String owner = requireSafeComponent(ownerSessionId, "ownerSessionId");
            String process = requireSafeComponent(processId, "processId");
            String requester = requesterSessionId == null || requesterSessionId.isBlank()
                    ? sessionId : requesterSessionId.trim();
            ObjectNode request = mapper.createObjectNode()
                    .put("processId", process)
                    .put("requesterSessionId", requester)
                    .put("requestedAt", Instant.now().toString());
            writeJsonAtomically(cancelRequestsDir.resolve(owner).resolve(process + ".json"), request);
            return true;
        } catch (IOException | IllegalArgumentException e) {
            notifyWarning("[Coordination] Warning: Could not request process cancel: " + e.getMessage());
            return false;
        }
    }

    /**
     * Install how this session stops one of its own published processes when its
     * parent chat asks (see {@link #requestProcessCancel}). Without a handler,
     * requests addressed to this session are left for a later install.
     */
    public void setProcessCancelHandler(Predicate<String> handler) {
        this.processCancelHandler = handler;
    }

    private void drainProcessCancelRequests() {
        Predicate<String> handler = processCancelHandler;
        if (shutdown || handler == null) return;
        try {
            Path inbox = cancelRequestsDir.resolve(sessionId);
            if (!Files.isDirectory(inbox)) return;
            List<Path> requests = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(inbox, "*.json")) {
                stream.forEach(requests::add);
            }
            for (Path file : requests) {
                JsonNode request = null;
                try {
                    request = mapper.readTree(file.toFile());
                } catch (IOException malformed) {
                    // Dropped below; a requester whose write was torn can press Delete again.
                }
                Files.deleteIfExists(file);
                String processId = request == null ? "" : request.path("processId").asText("");
                String requester = request == null ? "" : request.path("requesterSessionId").asText("");
                if (processId.isBlank()) continue;
                String parent = registeredParentSessionId;
                if (!sessionId.equals(requester) && (parent == null || !parent.equals(requester))) {
                    notifyWarning("[Coordination] Ignoring stop request for " + processId
                            + " from " + requester + ": only this session's parent chat may stop its work");
                    continue;
                }
                try {
                    handler.test(processId);
                } catch (RuntimeException failure) {
                    notifyWarning("[Coordination] Warning: Could not stop " + processId + ": " + failure.getMessage());
                }
            }
        } catch (Exception e) {
            // A scheduled task that throws is never run again; keep draining.
            notifyWarning("[Coordination] Warning: Could not read stop requests: " + e.getMessage());
        }
    }

    /**
     * Query all active (non-stale) processes across all agents, evicting stale ones.
     */
    public List<ProcessCoordEntry> queryProcesses() {
        try {
            return withCoordinatorLock(() -> {
                List<ProcessCoordEntry> all = readProcessEntries();
                List<ProcessCoordEntry> active = new ArrayList<>();
                for (ProcessCoordEntry entry : all) {
                    if (!hasSafeProcessIdentity(entry)) {
                        notifyWarning("[Coordination] Warning: Ignoring process entry with invalid identity");
                        continue;
                    }
                    Path procFile = processFile(entry.getSessionId(), entry.getProcessId());
                    reconcileProcessLiveness(entry, procFile);
                    if (shouldEvictProcess(entry)) {
                        Files.deleteIfExists(procFile);
                    } else {
                        active.add(entry);
                    }
                }
                return active;
            });
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not query processes: " + e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Read-only process snapshot for passive observers such as the chat activity
     * panel's shared-process mirror. Unlike {@link #queryProcesses()} this never
     * rewrites coordination files, never promotes LOST state, and stays silent on
     * unreadable entries — polling must not churn the coordinator lock or spam the
     * user's screen. A quietly-dead RUNNING entry is still returned so the mirror
     * can render it as running; liveness reconciliation remains the owner's job.
     */
    public List<ProcessCoordEntry> snapshotProcesses() {
        try {
            List<ProcessCoordEntry> all = readJsonFilesReadOnly(
                    processesDir, "*.proc.json", ProcessCoordEntry.class, processSnapshotCache);
            List<ProcessCoordEntry> active = new ArrayList<>();
            for (ProcessCoordEntry entry : all) {
                if (!hasSafeProcessIdentity(entry) || entry.isStale()) {
                    continue;
                }
                active.add(entry);
            }
            return active;
        } catch (Exception e) {
            // Transient failures return null rather than an empty list: a passive
            // observer must never mistake a transient I/O race for mass eviction.
            return null;
        }
    }

    // ── Staleness Eviction ────────────────────────────────────────────────

    /**
     * Evict all stale entries across edits, agents, and processes.
     *
     * @return total number of entries evicted
     */
    public int evictStale() {
        int count = 0;
        try {
            count += withCoordinatorLock(() -> {
                int evicted = 0;
                for (EditLockEntry e : readEditLocks()) {
                    if (isStale(e) || holderIsDead(e)) {
                        Files.deleteIfExists(editsDir.resolve(e.getLockId() + ".lock.json"));
                        evicted++;
                    }
                }
                for (AgentEntry e : readAgentEntries()) {
                    if (agentHasEnded(e)) {
                        evicted += deleteSessionLocks(e.getSessionId());
                        Files.deleteIfExists(agentsDir.resolve(e.getSessionId() + ".agent.json"));
                        evicted++;
                    }
                }
                for (ProcessCoordEntry e : readProcessEntries()) {
                    if (hasSafeProcessIdentity(e)) {
                        Path procFile = processFile(e.getSessionId(), e.getProcessId());
                        reconcileProcessLiveness(e, procFile);
                        if (!shouldEvictProcess(e)) continue;
                        Files.deleteIfExists(procFile);
                        evicted++;
                    }
                }
                return evicted;
            });
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not evict stale entries: " + e.getMessage());
        }
        count += evictExpiredMessages();
        return count;
    }

    /**
     * Remove an empty inbox whose session is gone once it has sat untouched for a full message
     * lifetime. Mail to a mistyped or long-closed session otherwise leaves its directory forever.
     */
    private void pruneAbandonedInbox(Path inbox) {
        try {
            String owner = inbox.getFileName().toString();
            if (owner.equals(sessionId) || Files.exists(agentsDir.resolve(owner + ".agent.json"))) return;
            Instant modified = Files.getLastModifiedTime(inbox, LinkOption.NOFOLLOW_LINKS).toInstant();
            if (modified.plusSeconds(DEFAULT_MESSAGE_TTL_SECONDS).isAfter(Instant.now())) return;
            try (DirectoryStream<Path> remaining = Files.newDirectoryStream(inbox)) {
                if (remaining.iterator().hasNext()) return;
            }
            Files.deleteIfExists(inbox);
        } catch (IOException | RuntimeException kept) {
            // A delivery that raced the check keeps the directory; the next pass looks again.
        }
    }

    private int evictExpiredMessages() {
        if (!Files.isDirectory(messagesDir)) return 0;
        int evicted = 0;
        try (DirectoryStream<Path> inboxes = Files.newDirectoryStream(messagesDir)) {
            for (Path inbox : inboxes) {
                if (!Files.isDirectory(inbox)) continue;
                try (DirectoryStream<Path> files = Files.newDirectoryStream(inbox, "*.message.json")) {
                    for (Path file : files) {
                        try {
                            CoordinationMessage message = mapper.readValue(file.toFile(), CoordinationMessage.class);
                            if (message.isExpired() && Files.deleteIfExists(file)) {
                                evicted++;
                                recordExpiry(message);
                            }
                        } catch (IOException e) {
                            notifyWarning("[Coordination] Warning: Could not inspect message "
                                    + file + ": " + e.getMessage());
                        }
                    }
                }
                pruneAbandonedInbox(inbox);
            }
        } catch (IOException e) {
            notifyWarning("[Coordination] Warning: Could not evict expired messages: " + e.getMessage());
        }
        return evicted;
    }

    // ── Shutdown ──────────────────────────────────────────────────────────

    /**
     * Clean shutdown: deregister this session, release all owned locks, stop heartbeat.
     */
    public synchronized void shutdown() {
        if (shutdown) return;
        shutdown = true;
        removeShutdownHook();

        heartbeatExecutor.shutdownNow();
        // Before the registries: closing them cancels every wait, and the outbox's record of
        // the waits still open is what tells the next host they were lost.
        wakeOutbox.close();
        activityWaits.close();
        editLockMonitors.close();
        systemActivityCoordinator.close();

        // Release persisted locks as well as locally tracked ones, then remove presence.
        for (String hosted : List.copyOf(hostedAgents)) deregisterHostedAgent(hosted);
        deregisterAgent(sessionId);

        // Remove this session's process entries. Locked so a concurrent
        // updateProcessState/updateProcessMonitor call sees either the file or its
        // absence atomically, and never writes one back after this deletes it.
        try {
            withCoordinatorLock(PROCESS_LIFECYCLE_LOCK_WAIT_MS, () -> {
                if (Files.exists(processesDir)) {
                    try (DirectoryStream<Path> stream = Files.newDirectoryStream(processesDir,
                            sessionId + "-*.proc.json")) {
                        for (Path file : stream) {
                            Files.deleteIfExists(file);
                        }
                    }
                }
                return null;
            });
        } catch (Exception e) {
            notifyWarning("[Coordination] Warning: Could not clean up process entries: " + e.getMessage());
        }
        // Stop requests for processes that no longer exist.
        Path cancelInbox = cancelRequestsDir.resolve(sessionId);
        if (Files.isDirectory(cancelInbox)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(cancelInbox)) {
                for (Path file : stream) Files.deleteIfExists(file);
                Files.deleteIfExists(cancelInbox);
            } catch (IOException | DirectoryIteratorException e) {
                notifyWarning("[Coordination] Warning: Could not clean up stop requests: " + e.getMessage());
            }
        }
    }

    /**
     * Release only in-JVM resources (shutdown hook, heartbeat executor, and lazy registries)
     * without deregistering on-disk agent presence or process files for {@link #sessionId}.
     * Safe for short-lived CLI/tool callers that may inspect a live session's mailbox.
     */
    public synchronized void closeLocalResources() {
        removeShutdownHook();
        heartbeatExecutor.shutdownNow();
        wakeOutbox.close();
        activityWaits.close();
        editLockMonitors.close();
        systemActivityCoordinator.close();
    }

    private void removeShutdownHook() {
        if (Thread.currentThread() == shutdownHook) return;
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            // JVM shutdown has already started; the hook and explicit close are idempotent.
        }
    }

    // ── Status Dashboard ──────────────────────────────────────────────────

    /**
     * Generate a human-readable status dashboard.
     */
    public String statusDashboard() {
        List<AgentEntry> agents = queryAgents();
        List<EditLockEntry> edits = queryEdits();
        List<ProcessCoordEntry> processes = queryProcesses();
        List<CoordinationMessage> messages = readMessages(MAX_MESSAGE_RESULTS);
        List<CoordinationActivity> activities = queryHighMemoryActivities();

        StringBuilder sb = new StringBuilder();
        sb.append("=== Kompile Agent Coordination Dashboard ===\n");
        sb.append("Time: ").append(Instant.now()).append("\n\n");

        // Agents
        sb.append("ACTIVE AGENTS (").append(agents.size()).append(")\n");
        if (agents.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (AgentEntry a : agents) {
                String dur = FormatUtils.formatDuration(Duration.between(a.getStartedAt(), Instant.now()));
                sb.append(String.format("  %-30s %-10s depth=%d  \"%s\"  %s\n",
                        a.getSessionId(), a.getAgentName(), a.getDepth(),
                        StringUtils.truncate(a.getTask(), 40), dur));
            }
        }

        sb.append("\nACTIVE EDITS (").append(edits.size()).append(")\n");
        if (edits.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (EditLockEntry e : edits) {
                String age = FormatUtils.formatDuration(Duration.between(e.getAcquiredAt(), Instant.now()));
                // Full lock id (never truncated) so a reader can release it.
                sb.append(String.format("  %-50s %-20s %-6s %-8s lock_id=%s\n",
                        StringUtils.truncate(e.getFilePath(), 50),
                        e.getAgentName(), e.getEditType(), age, e.getLockId()));
            }
        }

        sb.append("\nACTIVE PROCESSES (").append(processes.size()).append(")\n");
        if (processes.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (ProcessCoordEntry p : processes) {
                String dur = FormatUtils.formatDuration(p.getDuration());
                sb.append(String.format("  %-10s %-20s %-30s %-10s %s\n",
                        p.getProcessId(), p.getSessionId(),
                        StringUtils.truncate(p.getCommand(), 30), p.getState(), dur));
            }
        }

        sb.append("\nPENDING MESSAGES (").append(messages.size()).append(")\n");
        if (messages.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (CoordinationMessage message : messages) {
                sb.append(String.format("  %-36s %-20s %-10s %s\n",
                        message.getMessageId(),
                        StringUtils.truncate(message.getSenderSessionId(), 20),
                        message.getKind(),
                        StringUtils.truncate(message.getMessage().replace('\n', ' '), 60)));
            }
        }

        sb.append("\nSYSTEM HIGH-MEMORY ACTIVITIES (").append(activities.size()).append(")\n");
        if (activities.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (CoordinationActivity activity : activities) {
                String age = activity.getStartedAt() == null ? "unknown"
                        : FormatUtils.formatDuration(
                                Duration.between(activity.getStartedAt(), Instant.now()));
                sb.append(String.format("  %-10s %-20s %-20s %-12s %s\n",
                        activity.getKind(),
                        StringUtils.truncate(activity.getAgentName(), 20),
                        StringUtils.truncate(activity.getToolName(), 20),
                        age,
                        StringUtils.truncate(activity.getDescription(), 70)));
            }
        }

        return sb.toString();
    }

    // ── Internal: Heartbeat ───────────────────────────────────────────────

    private void heartbeat() {
        if (shutdown) return;
        try {
            // Update agent file heartbeats: this session's and those of the subagents it hosts.
            List<String> present = new ArrayList<>();
            present.add(sessionId);
            present.addAll(hostedAgents);
            for (String agentSession : present) {
                Path agentFile = agentsDir.resolve(agentSession + ".agent.json");
                if (!Files.exists(agentFile)) continue;
                synchronized (agentEntryLock) {
                    if (!shutdown && Files.exists(agentFile)) {
                        try {
                            AgentEntry entry = mapper.readValue(agentFile.toFile(), AgentEntry.class);
                            entry.setLastHeartbeat(Instant.now());
                            writeJsonAtomically(agentFile, entry);
                        } catch (IOException malformedAgent) {
                            Path quarantined = quarantineCorruptRecord(agentFile);
                            notifyWarning("[Coordination] Heartbeat error: Could not read "
                                    + agentFile + quarantineSuffix(quarantined) + ": "
                                    + malformedAgent.getMessage());
                        }
                    }
                }
            }

            // Update owned edit lock heartbeats (session liveness only). The heartbeat never
            // touches an agent lease: leases move only with the agent's own activity.
            for (String lockId : ownedLockIds) {
                Path lockPath = editsDir.resolve(lockId + ".lock.json");
                if (Files.exists(lockPath)) {
                    withCoordinatorLock(() -> {
                        if (!shutdown && ownedLockIds.contains(lockId) && Files.exists(lockPath)) {
                            EditLockEntry entry = mapper.readValue(lockPath.toFile(), EditLockEntry.class);
                            if (!sessionId.equals(entry.getSessionId())) return null;
                            entry.setLastHeartbeat(Instant.now());
                            writeEditLock(lockPath, entry);
                        }
                        return null;
                    });
                }
            }

            // Update only live owned processes. Terminal records retain their
            // completion timestamp and age out; dead RUNNING records become LOST.
            if (Files.exists(processesDir)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(processesDir,
                        sessionId + "-*.proc.json")) {
                    for (Path procFile : stream) {
                        withCoordinatorLock(() -> {
                            if (Files.exists(procFile)) {
                                try {
                                    ProcessCoordEntry entry = mapper.readValue(
                                            procFile.toFile(), ProcessCoordEntry.class);
                                    if (entry.isRunningState()) {
                                        reconcileProcessLiveness(entry, procFile);
                                        if (entry.isRunningState()) {
                                            entry.setLastHeartbeat(Instant.now());
                                            writeJsonAtomically(procFile, entry);
                                        }
                                    }
                                } catch (IOException malformedProcess) {
                                    Path quarantined = quarantineCorruptRecord(procFile);
                                    notifyWarning("[Coordination] Heartbeat error: Could not read "
                                            + procFile + quarantineSuffix(quarantined) + ": "
                                            + malformedProcess.getMessage());
                                }
                            }
                            return null;
                        });
                    }
                }
            }
        } catch (Exception e) {
            // Heartbeat failures are non-fatal
            notifyWarning("[Coordination] Heartbeat error: " + e.getMessage());
        }
        systemActivityCoordinator.heartbeat();
        try {
            namedLocks.maintain(lockOwnerSession());
        } catch (IOException | RuntimeException e) {
            notifyWarning("[Coordination] Named-lock upkeep failed: " + e.getMessage());
        }
    }

    private static boolean isRunningProcessState(String state) {
        if (state == null || state.isBlank()) return true;
        String normalized = state.trim().toUpperCase(Locale.ROOT);
        return normalized.equals("RUNNING") || normalized.equals("STARTING")
                || normalized.equals("ACTIVE");
    }

    /**
     * Fence both sides of a lock write: terminal cleanup may have fallen back to an
     * unlocked scan while this call was already serializing inside the critical section.
     * In that case the writer must remove its late commit, not resurrect an ended session.
     */
    private void writeEditLock(Path target, EditLockEntry entry) throws IOException {
        requireActive();
        writeJsonAtomically(target, entry);
        if (shutdown) {
            ownedLockIds.remove(entry.getLockId());
            Files.deleteIfExists(target);
            requireActive();
        }
    }

    /** Replace state without ever exposing a truncated JSON document to another process. */
    void writeJsonAtomically(Path target, Object value) throws IOException {
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(
                target.getParent(), "." + target.getFileName() + ".", ".tmp");
        try {
            mapper.writeValue(temp.toFile(), value);
            hardenPermissions(temp, OWNER_FILE_PERMISSIONS);
            try {
                Files.move(temp, target,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void notifyWarning(String message) {
        Consumer<String> sink = warningSink.get();
        if (sink != null) {
            try {
                sink.accept(message);
                return;
            } catch (RuntimeException ignored) {
                // A closing TUI must not hide coordination diagnostics.
            }
        }
        System.err.println(message);
    }

    private void hardenPermissions(Path path, Set<PosixFilePermission> permissions) {
        try {
            Files.setPosixFilePermissions(path, permissions);
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystems use their platform access-control defaults.
        } catch (IOException e) {
            notifyWarning("[Coordination] Warning: Could not restrict permissions on "
                    + path + ": " + e.getMessage());
        }
    }

    private static String requireSafeComponent(String value, String fieldName) {
        if (value == null || value.isBlank() || value.length() > 160
                || !value.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException(fieldName
                    + " must contain only letters, digits, '.', '_', or '-' and be at most 160 characters");
        }
        return value;
    }

    // ── Internal: File Reading ─────────────────────────────────────────────

    private List<EditLockEntry> readEditLocks() {
        return readJsonFiles(editsDir, "*.lock.json", EditLockEntry.class);
    }

    private List<AgentEntry> readAgentEntries() {
        return readJsonFiles(agentsDir, "*.agent.json", AgentEntry.class);
    }

    private List<ProcessCoordEntry> readProcessEntries() {
        return readJsonFiles(processesDir, "*.proc.json", ProcessCoordEntry.class);
    }

    private record CachedCoordEntry<T>(long modifiedMillis, long size, T value) {}
    private final ConcurrentHashMap<Path, CachedCoordEntry<ProcessCoordEntry>> processSnapshotCache =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Path, CachedCoordEntry<AgentEntry>> agentSnapshotCache =
            new ConcurrentHashMap<>();

    private <T> List<T> readJsonFilesReadOnly(Path dir, String glob, Class<T> type,
                                              ConcurrentHashMap<Path, CachedCoordEntry<T>> cache) {
        List<T> result = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            cache.clear();
            return result;
        }
        Set<Path> seen = new HashSet<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, glob)) {
            for (Path file : stream) {
                seen.add(file);
                try {
                    java.nio.file.attribute.BasicFileAttributes attrs = Files.readAttributes(
                            file, java.nio.file.attribute.BasicFileAttributes.class);
                    long mtime = attrs.lastModifiedTime().toMillis();
                    long size = attrs.size();
                    CachedCoordEntry<T> cached = cache.get(file);
                    if (cached != null && cached.modifiedMillis() == mtime && cached.size() == size) {
                        result.add(cached.value());
                        continue;
                    }
                    T entry = mapper.readValue(file.toFile(), type);
                    if (!hasRequiredIdentity(entry)) {
                        cache.remove(file);
                        continue;
                    }
                    cache.put(file, new CachedCoordEntry<>(mtime, size, entry));
                    result.add(entry);
                } catch (IOException ignored) {
                    // Passive observer: skip vanished or mid-transition files without mutating/quarantining.
                }
            }
        } catch (IOException ignored) {
            // Transient listing failure — preserve cache for next pass.
        }
        cache.keySet().retainAll(seen);
        return result;
    }

    private <T> List<T> readJsonFiles(Path dir, String glob, Class<T> type) {
        List<T> result = new ArrayList<>();
        if (!Files.exists(dir)) return result;

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, glob)) {
            for (Path file : stream) {
                try {
                    T entry = mapper.readValue(file.toFile(), type);
                    if (!hasRequiredIdentity(entry)) {
                        throw new IOException("record is missing a safe coordination identity");
                    }
                    result.add(entry);
                } catch (IOException e) {
                    Path quarantined = quarantineCorruptRecord(file);
                    notifyWarning("[Coordination] Warning: Could not read " + file
                            + quarantineSuffix(quarantined) + ": " + e.getMessage());
                }
            }
        } catch (IOException e) {
            notifyWarning("[Coordination] Warning: Could not list " + dir + ": " + e.getMessage());
        }
        return result;
    }

    private Path processFile(String ownerSessionId, String processId) {
        return processesDir.resolve(
                requireSafeComponent(ownerSessionId, "ownerSessionId") + "-"
                        + requireSafeComponent(processId, "processId") + ".proc.json");
    }

    private boolean hasSafeProcessIdentity(ProcessCoordEntry entry) {
        if (entry == null) return false;
        try {
            requireSafeComponent(entry.getSessionId(), "ownerSessionId");
            requireSafeComponent(entry.getProcessId(), "processId");
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private boolean hasRequiredIdentity(Object entry) {
        if (entry instanceof AgentEntry agent) {
            return isSafeComponent(agent.getSessionId())
                    && (agent.getToolSessionId() == null
                    || isSafeComponent(agent.getToolSessionId()))
                    && agent.getStartedAt() != null;
        }
        if (entry instanceof ProcessCoordEntry process) {
            return hasSafeProcessIdentity(process) && process.getStartedAt() != null;
        }
        if (entry instanceof EditLockEntry edit) {
            return isSafeComponent(edit.getLockId()) && isSafeComponent(edit.getSessionId());
        }
        return entry != null;
    }

    private static boolean isSafeComponent(String value) {
        try {
            requireSafeComponent(value, "component");
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private void reconcileProcessLiveness(ProcessCoordEntry entry, Path procFile) throws IOException {
        if (entry == null || !entry.isRunningState() || entry.getPid() <= 0
                || isProcessAlive(entry.getPid())) {
            return;
        }
        Instant now = Instant.now();
        if (hasLiveOwnerPresence(entry.getSessionId())) {
            if (entry.getEndedAt() == null) {
                // Remember the first dead-PID observation without racing the
                // owner's exit callback. A later poll promotes it to LOST only
                // if the owner still has not published a terminal state.
                entry.setEndedAt(now);
                writeJsonAtomically(procFile, entry);
                return;
            }
            if (now.isBefore(entry.getEndedAt().plus(PROCESS_EXIT_RECONCILIATION_GRACE))) {
                return;
            }
        }
        entry.setState("LOST");
        entry.setEndedAt(now);
        entry.setExitCode(null);
        entry.setLastHeartbeat(now);
        entry.setTtlSeconds(DEFAULT_TERMINAL_PROCESS_TTL_SECONDS);
        writeJsonAtomically(procFile, entry);
    }

    private boolean hasLiveOwnerPresence(String ownerSessionId) {
        if (ownerSessionId == null || ownerSessionId.isBlank()) return false;
        Path agentFile = agentsDir.resolve(ownerSessionId + ".agent.json");
        if (!Files.isRegularFile(agentFile, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            AgentEntry owner = mapper.readValue(agentFile.toFile(), AgentEntry.class);
            return isProcessAlive(owner.getPid()) && !agentHasEnded(owner);
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private boolean shouldEvictProcess(ProcessCoordEntry entry) {
        if (entry == null || !entry.isStale()) return false;
        return !entry.isRunningState() || entry.getPid() <= 0 || !isProcessAlive(entry.getPid());
    }

    private static boolean isProcessAlive(long pid) {
        if (pid <= 0) return false;
        try {
            return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private String resolvePublishedAgentName(String requested) {
        if (requested != null && !requested.isBlank()
                && !requested.equals(sessionId) && !"unknown".equalsIgnoreCase(requested)) {
            return requested;
        }
        Path agentFile = agentsDir.resolve(sessionId + ".agent.json");
        if (Files.isRegularFile(agentFile, LinkOption.NOFOLLOW_LINKS)) {
            try {
                AgentEntry owner = mapper.readValue(agentFile.toFile(), AgentEntry.class);
                if (owner.getAgentName() != null && !owner.getAgentName().isBlank()) {
                    return owner.getAgentName();
                }
            } catch (IOException ignored) {
                // The normal coordination read path reports/quarantines malformed presence.
            }
        }
        return "unknown";
    }

    private Path quarantineCorruptRecord(Path file) {
        if (file == null || !Files.exists(file)) return null;
        try {
            Files.createDirectories(corruptDir);
            hardenPermissions(corruptDir, OWNER_DIRECTORY_PERMISSIONS);
            String name = file.getFileName() + "." + System.currentTimeMillis()
                    + "-" + Long.toUnsignedString(System.nanoTime()) + ".corrupt";
            Path target = corruptDir.resolve(name);
            try {
                return Files.move(file, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                return Files.move(file, target);
            }
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String quarantineSuffix(Path quarantined) {
        return quarantined == null ? "" : " (quarantined as " + quarantined + ")";
    }

    // ── Internal: File Locking ─────────────────────────────────────────────

    /**
     * Execute a callable while holding the coordinator file lock.
     * The lock is held for the duration of the callable (should be milliseconds).
     * Ordinary coordination remains single-attempt and non-blocking. Lifecycle
     * publication can opt into a short bounded wait because permanently losing a
     * terminal process state is worse than delaying its background callback briefly;
     * agent-scoped edit-lock acquire, owner-checked release, lease renewal and the agent
     * edit guard wait up to {@link #EDIT_LOCK_WAIT_MS} and then fail explicitly.
     */
    private <T> T withCoordinatorLock(CoordinatedAction<T> action) throws Exception {
        return withCoordinatorLock(0L, action);
    }

    /**
     * Test seam (package-private): {@code observer} runs once per bounded coordinator-lock
     * wait, on the waiting thread, right after its first attempt found the lock busy. Pass
     * null to clear.
     */
    void onCoordinatorBusyWait(Runnable observer) {
        this.coordinatorBusyObserver = observer;
    }

    /**
     * Test seam (package-private): the bounded coordinator wait of edit-lock operations
     * (default {@link #EDIT_LOCK_WAIT_MS}).
     */
    void setEditLockWaitMillis(long waitMillis) {
        this.editLockWaitMillis = Math.max(0L, waitMillis);
    }

    /**
     * In-JVM gate in front of each project's coordinator file lock, shared by every manager
     * of this JVM. Only the gate holder ever opens the lock file, which matters for
     * cross-process exclusion: POSIX releases ALL of a process's record locks on a file
     * when ANY descriptor of that file is closed, so a same-JVM thread that opened the lock
     * file, found it busy and closed its channel again would silently drop the holder's OS
     * lock and let another process into the critical section. With the gate, same-JVM
     * contention is resolved before any descriptor is opened.
     */
    private static final ConcurrentHashMap<Path, ReentrantLock> JVM_COORDINATOR_GATES =
            new ConcurrentHashMap<>();

    private <T> T withCoordinatorLock(long waitMillis, CoordinatedAction<T> action)
            throws Exception {
        Files.createDirectories(coordinationDir);
        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, waitMillis));
        ReentrantLock gate = JVM_COORDINATOR_GATES.computeIfAbsent(
                lockFile.toAbsolutePath().normalize(), key -> new ReentrantLock());
        if (gate.isHeldByCurrentThread()) {
            // Nested coordination from inside a critical section: busy, as it always was,
            // and without opening (and then closing) a second descriptor of the lock file.
            throw new IOException("Coordinator lock is busy (nested coordination call)");
        }
        boolean waiting = false;
        if (!gate.tryLock()) {
            if (waitMillis <= 0L) throw new IOException("Coordinator lock is busy");
            waiting = true;
            notifyBusyWait();
            boolean gated;
            try {
                gated = gate.tryLock(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while waiting for coordinator lock", interrupted);
            }
            if (!gated) throw new IOException("Coordinator lock is busy");
        }
        try (FileChannel channel = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            hardenPermissions(lockFile, OWNER_FILE_PERMISSIONS);
            while (true) {
                FileLock fileLock = null;
                try {
                    fileLock = channel.tryLock();
                } catch (OverlappingFileLockException ignored) {
                    // A channel of this JVM outside the gate holds it (test harnesses only).
                }
                if (fileLock != null) {
                    try {
                        return action.execute();
                    } finally {
                        if (fileLock.isValid()) fileLock.release();
                    }
                }
                // Another process holds the coordinator lock.
                if (waitMillis <= 0L || System.nanoTime() >= deadline) {
                    throw new IOException("Coordinator lock is busy");
                }
                if (!waiting) {
                    waiting = true;
                    notifyBusyWait();
                }
                try {
                    Thread.sleep(Math.min(5L, Math.max(1L, waitMillis)));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(
                            "Interrupted while waiting for coordinator lock", interrupted);
                }
            }
        } finally {
            gate.unlock();
        }
    }

    private void notifyBusyWait() {
        Runnable observer = coordinatorBusyObserver;
        if (observer != null) observer.run();
    }

    @FunctionalInterface
    private interface CoordinatedAction<T> {
        T execute() throws Exception;
    }

}
