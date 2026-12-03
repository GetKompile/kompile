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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * User-wide admission lane for memory-intensive agent activity.
 *
 * <p>Edit locks are project-local because files belong to a project. RAM and GPU capacity
 * belong to the machine, so activity reservations are stored under the user's global Kompile
 * directory and guarded by one OS file lock. Reservation failure is fail-closed: a high-memory
 * launch must not proceed when peer state cannot be checked atomically.</p>
 *
 * <p>Sessions that find the lane busy wait in arrival order ({@link #awaitTurn}). A free lane
 * goes to the first waiter: a later arrival, or a session that never waited, is refused while
 * an earlier one is still in line.</p>
 */
public final class SystemActivityCoordinator implements AutoCloseable {

    public static final String SYSTEM_ROOT_PROPERTY = "kompile.coordination.systemRoot";
    public static final String SYSTEM_ROOT_ENV = "KOMPILE_COORDINATION_SYSTEM_ROOT";

    private static final int DEFAULT_TTL_SECONDS = 180;
    /**
     * How long a place in line lasts without a readiness check. A waiter told the lane is free
     * stops checking, so this is also how long it has to retry before the next waiter is served.
     */
    private static final int WAITER_TTL_SECONDS = 120;
    /** Suffix marking a reader of a lane; see {@link #lanesConflict}. */
    public static final String READ_SUFFIX = ":read";
    /** How long a waiter that cannot start waits before its needs are reserved (design 3.4). */
    static final long DEFAULT_RESERVE_AFTER_SECONDS = 600;
    private static final int LOCK_ATTEMPTS = 40;
    private static final long LOCK_RETRY_MILLIS = 25L;
    private static final Set<PosixFilePermission> OWNER_DIRECTORY_PERMISSIONS =
            PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> OWNER_FILE_PERMISSIONS =
            PosixFilePermissions.fromString("rw-------");

    public record ReservationResult(boolean admitted,
                                    CoordinationActivity activity,
                                    List<CoordinationActivity> blockers,
                                    String reason) {
        public ReservationResult {
            blockers = blockers == null ? List.of() : List.copyOf(blockers);
        }
    }

    /**
     * One session's place in line: the lanes and declared weights it is waiting for. Lanes default
     * to the exclusive {@code "*"}; weights to none.
     */
    public record Waiter(String sessionId, String projectRoot, String kind, String description,
                         long ownerPid, Instant queuedAt, Instant lastSeen, List<String> lanes,
                         ResourceWeights weights) {
        public Waiter {
            lanes = normalizeLanes(lanes);
            weights = weights == null ? ResourceWeights.NONE : weights;
        }

        public Waiter(String sessionId, String projectRoot, String kind, String description,
                      long ownerPid, Instant queuedAt, Instant lastSeen, List<String> lanes) {
            this(sessionId, projectRoot, kind, description, ownerPid, queuedAt, lastSeen, lanes,
                    ResourceWeights.NONE);
        }

        public Waiter(String sessionId, String projectRoot, String kind, String description,
                      long ownerPid, Instant queuedAt, Instant lastSeen) {
            this(sessionId, projectRoot, kind, description, ownerPid, queuedAt, lastSeen, List.of("*"));
        }
    }

    @FunctionalInterface
    private interface LockedAction<T> {
        T run() throws Exception;
    }

    private final Path projectRoot;
    private final String sessionId;
    private final long ownerPid;
    private final Path activitiesDir;
    private final Path waitersDir;
    private final Path lockFile;
    private final ObjectMapper mapper;
    private final Consumer<String> warningSink;
    private final Set<String> ownedActivityIds = ConcurrentHashMap.newKeySet();
    private volatile boolean closed = false;
    /** Whether this session may hold a place in line, so idle sessions never touch the queue. */
    private volatile boolean queued = false;
    private volatile long reserveAfterSeconds = DEFAULT_RESERVE_AFTER_SECONDS;
    private volatile LongSupplier availableRamMb = () -> -1L;
    private volatile ToLongFunction<CoordinationActivity> holderRssMb = activity -> -1L;

    public SystemActivityCoordinator(Path stateRoot, Path projectRoot, String sessionId,
                                     ObjectMapper mapper, Consumer<String> warningSink) {
        Path root = Objects.requireNonNull(stateRoot, "stateRoot").toAbsolutePath().normalize();
        this.projectRoot = Objects.requireNonNull(projectRoot, "projectRoot")
                .toAbsolutePath().normalize();
        this.sessionId = safeComponent(sessionId, "sessionId");
        this.ownerPid = ProcessHandle.current().pid();
        this.activitiesDir = root.resolve("activities");
        this.waitersDir = root.resolve("waiters");
        this.lockFile = root.resolve(".activities.lock");
        this.mapper = Objects.requireNonNull(mapper, "mapper").copy();
        this.mapper.registerModule(new JavaTimeModule());
        this.mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.warningSink = warningSink == null ? ignored -> { } : warningSink;
    }

    public static Path defaultStateRoot() {
        String configured = System.getProperty(SYSTEM_ROOT_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(SYSTEM_ROOT_ENV);
        }
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.home"), ".kompile", "coordination", "system")
                .toAbsolutePath().normalize();
    }

    /** Atomically acquire the single user-wide high-memory activity lane. */
    public ReservationResult reserve(String agentName, String kind, String toolName,
                                     String description) {
        return reserve(agentName, kind, toolName, description, List.of("*"));
    }

    /**
     * Atomically acquire the named lanes. Refused while an active reservation shares a lane with
     * this one, or while an earlier waiter wanting a conflicting lane is queued. {@code "*"} is the
     * exclusive lane and conflicts with every other lane.
     */
    public ReservationResult reserve(String agentName, String kind, String toolName,
                                     String description, List<String> lanes) {
        return reserve(agentName, kind, toolName, description, lanes, ResourceWeights.NONE, null);
    }

    /**
     * Atomically acquire the named lanes and, when a budget is given, the declared weights
     * (docs/design/weighted-resource-admission.md 3.2-3.4). Refused on a lane overlap with an
     * active reservation, when the declared sum or the measured RAM would not fit, or when queue
     * fairness gives the capacity to an earlier waiter. The admitted record stores the weights
     * placed on a concrete GPU device.
     */
    public ReservationResult reserve(String agentName, String kind, String toolName, String description,
                                     List<String> lanes, ResourceWeights weights, ResourceBudget budget) {
        String normalizedKind = bounded(kind, "OTHER", 80).toUpperCase(Locale.ROOT);
        String normalizedTool = bounded(toolName, "unknown", 160);
        String normalizedDescription = bounded(description, normalizedTool, 2_000);
        List<String> normalizedLanes = normalizeLanes(lanes);
        ResourceWeights want = weights == null ? ResourceWeights.NONE : weights;
        try {
            return withLock(() -> {
                List<CoordinationActivity> active = readActiveLocked();
                List<CoordinationActivity> conflicting = new ArrayList<>();
                for (CoordinationActivity holder : active) {
                    if (lanesConflict(holder.getLanes(), normalizedLanes)) conflicting.add(holder);
                }
                if (!conflicting.isEmpty()) {
                    return new ReservationResult(false, null, conflicting,
                            conflictReason(conflicting, normalizedLanes));
                }
                long available = budget == null ? -1L : availableRamMb.getAsLong();
                List<WeightedAdmission.Holder> holders = holders(active);
                WeightedAdmission.Verdict fit = WeightedAdmission.fits(holders, want, budget, available);
                if (!fit.admitted()) {
                    return new ReservationResult(false, null,
                            active.stream().filter(holder -> holder.getWeights() != null).toList(), fit.reason());
                }
                String blocker = queueBlocker(readWaitersLocked(), active, holders, normalizedLanes, want,
                        budget, available);
                if (blocker != null) return new ReservationResult(false, null, List.of(), blocker);
                Instant now = Instant.now();
                CoordinationActivity activity = new CoordinationActivity(
                        UUID.randomUUID().toString(), sessionId,
                        bounded(agentName, "unknown", 160), projectRoot.toString(),
                        normalizedKind, normalizedTool, normalizedDescription,
                        ownerPid, now, DEFAULT_TTL_SECONDS);
                activity.setLanes(normalizedLanes);
                activity.setWeights(fit.placed().isNone() ? null : fit.placed());
                writeAtomically(activityFile(activity.getActivityId()), activity);
                ownedActivityIds.add(activity.getActivityId());
                return new ReservationResult(true, activity, List.of(), "admitted");
            });
        } catch (Exception e) {
            warn("Could not reserve system activity lane: " + safeMessage(e));
            return new ReservationResult(false, null, List.of(),
                    "system activity coordination unavailable: " + safeMessage(e));
        }
    }

    /**
     * Supplies the measured side of weighted admission: host MemAvailable (MB) and each admitted
     * job's process-tree RSS (MB). Either may report -1 when unknown; unknown RSS counts the whole
     * declaration as still to come.
     */
    public void setMeasuredProbe(LongSupplier availableRamMb, ToLongFunction<CoordinationActivity> holderRssMb) {
        this.availableRamMb = availableRamMb == null ? () -> -1L : availableRamMb;
        this.holderRssMb = holderRssMb == null ? activity -> -1L : holderRssMb;
    }

    void setReserveAfterSeconds(long seconds) {
        this.reserveAfterSeconds = seconds;
    }

    private List<WeightedAdmission.Holder> holders(List<CoordinationActivity> active) {
        List<WeightedAdmission.Holder> holders = new ArrayList<>();
        for (CoordinationActivity activity : active) {
            long rss = activity.getWeights() == null ? -1L : holderRssMb.applyAsLong(activity);
            holders.add(new WeightedAdmission.Holder(activity.getSessionId(), activity.getLanes(),
                    activity.getWeights(), rss));
        }
        return holders;
    }

    /**
     * Queue fairness (design 3.4). An earlier waiter refuses this candidate only when it could
     * start now and would conflict with it (a shared lane, or the two would not fit together):
     * a job waiting on capacity does not hold back unrelated work. Once a waiter has waited
     * {@code reserveAfterSeconds} without being able to start, it becomes a reservation: newer
     * candidates may not take a lane it needs, and the oldest such weighted waiter's declaration
     * counts against the budget, so a big job is not overtaken forever. Null means admissible.
     */
    private String queueBlocker(List<Waiter> waiters, List<CoordinationActivity> active,
                                List<WeightedAdmission.Holder> holders, List<String> lanes,
                                ResourceWeights want, ResourceBudget budget, long available) {
        Instant now = Instant.now();
        List<WeightedAdmission.Holder> withCandidate = new ArrayList<>(holders);
        withCandidate.add(new WeightedAdmission.Holder(sessionId, lanes, want, 0));
        List<WeightedAdmission.Holder> withReservation = new ArrayList<>(holders);
        boolean budgetReserved = false;
        List<Waiter> ahead = new ArrayList<>();
        for (Waiter waiter : aheadOfThisSession(waiters)) {
            boolean canStart = active.stream().noneMatch(holder -> lanesConflict(holder.getLanes(), waiter.lanes()))
                    && WeightedAdmission.fits(holders, waiter.weights(), budget, available).admitted();
            if (canStart) {
                boolean conflicts = lanesConflict(waiter.lanes(), lanes)
                        || budget != null && !WeightedAdmission.fits(withCandidate, waiter.weights(), budget,
                        available).admitted();
                if (conflicts) ahead.add(waiter);
                continue;
            }
            long waitedSeconds = Duration.between(waiter.queuedAt(), now).getSeconds();
            if (waitedSeconds < reserveAfterSeconds) continue;
            if (lanesConflict(waiter.lanes(), lanes)) {
                return "blocked by the reservation of " + waiter.sessionId() + " (" + waiter.kind()
                        + ", queued " + waitedSeconds / 60 + " min) on lane(s) " + String.join(", ", waiter.lanes());
            }
            if (budget != null && !budgetReserved && !waiter.weights().isNone()) {
                budgetReserved = true;
                withReservation.add(new WeightedAdmission.Holder(waiter.sessionId(), waiter.lanes(),
                        waiter.weights(), 0));
                WeightedAdmission.Verdict beside = WeightedAdmission.fits(withReservation, want, budget, available);
                if (!beside.admitted()) {
                    return "blocked by the reservation of " + waiter.sessionId() + " (" + waiter.kind()
                            + ", queued " + waitedSeconds / 60 + " min): " + beside.reason();
                }
            }
        }
        if (ahead.isEmpty()) return null;
        Waiter next = ahead.get(0);
        return ahead.size() + " session(s) are queued ahead for the high-memory lane; next is "
                + next.sessionId() + " (" + next.kind() + " in " + next.projectRoot()
                + ", waiting since " + next.queuedAt() + ")";
    }

    /**
     * Lanes an activity or waiter occupies. Null (a record written before lanes existed) is the
     * exclusive lane {@code "*"}; an empty list is a weights-only job that holds no lane.
     */
    public static List<String> normalizeLanes(List<String> lanes) {
        return lanes == null ? List.of("*") : List.copyOf(lanes);
    }

    /**
     * True when either side holds the exclusive lane {@code "*"}, or the two share a lane. A lane
     * ending in {@value #READ_SUFFIX} is a reader of its base lane: readers share it with each
     * other and conflict with its writer ({@code "pt-classes:read"} vs {@code "pt-classes"}).
     */
    public static boolean lanesConflict(List<String> a, List<String> b) {
        List<String> left = normalizeLanes(a);
        List<String> right = normalizeLanes(b);
        if (left.contains("*") || right.contains("*")) return true;
        for (String l : left) {
            for (String r : right) {
                if (laneConflict(l, r)) return true;
            }
        }
        return false;
    }

    private static boolean laneConflict(String left, String right) {
        boolean leftReads = left.endsWith(READ_SUFFIX);
        boolean rightReads = right.endsWith(READ_SUFFIX);
        String leftBase = leftReads ? left.substring(0, left.length() - READ_SUFFIX.length()) : left;
        String rightBase = rightReads ? right.substring(0, right.length() - READ_SUFFIX.length()) : right;
        return leftBase.equals(rightBase) && !(leftReads && rightReads);
    }

    private static String conflictReason(List<CoordinationActivity> conflicting, List<String> lanes) {
        if (lanes.equals(List.of("*"))
                && conflicting.stream().allMatch(holder -> holder.getLanes().equals(List.of("*")))) {
            return "another high-memory activity already owns the system lane";
        }
        List<String> shared = new ArrayList<>();
        for (String lane : lanes) {
            if (!"*".equals(lane) && !shared.contains(lane)
                    && conflicting.stream().anyMatch(holder -> holder.getLanes().stream()
                    .anyMatch(held -> laneConflict(held, lane)))) {
                shared.add(lane);
            }
        }
        if (shared.isEmpty()) return "the exclusive lane";
        return "a conflicting high-memory activity holds lane(s) " + String.join(", ", shared);
    }

    /** Active reservations across every Kompile project owned by this OS user. */
    public List<CoordinationActivity> queryActive() {
        try {
            return withLock(this::readActiveLocked);
        } catch (Exception e) {
            warn("Could not query system activities: " + safeMessage(e));
            return List.of();
        }
    }

    /**
     * Take or keep this session's place in line, and report whether the lane is free and the
     * place is first. Nothing is reserved: a watcher that probed by reserving became a blocker
     * for every other waiter and for real launches. A place lapses when its owner exits or stops
     * calling this for {@value #WAITER_TTL_SECONDS} seconds. Unreadable state is "not yet".
     */
    public boolean awaitTurn(String kind, String description) {
        return awaitTurn(kind, description, List.of("*"));
    }

    /** Lane-aware {@link #awaitTurn(String, String)} without declared weights. */
    public boolean awaitTurn(String kind, String description, List<String> lanes) {
        return awaitTurn(kind, description, lanes, ResourceWeights.NONE, null);
    }

    /**
     * Take or keep this session's place for these lanes and weights, and report whether
     * {@link #reserve} would admit it now: no active reservation shares a lane, the weights fit
     * the budget, and queue fairness gives this session the capacity. Several waiters can be ready
     * at once when their needs do not conflict.
     */
    public boolean awaitTurn(String kind, String description, List<String> lanes,
                             ResourceWeights weights, ResourceBudget budget) {
        // A readiness check still in flight at shutdown must not put the session back in line.
        if (closed) return false;
        List<String> normalizedLanes = normalizeLanes(lanes);
        ResourceWeights want = weights == null ? ResourceWeights.NONE : weights;
        try {
            return withLock(() -> {
                List<CoordinationActivity> active = readActiveLocked();
                long available = budget == null ? -1L : availableRamMb.getAsLong();
                List<WeightedAdmission.Holder> holders = holders(active);
                boolean clear = active.stream()
                        .noneMatch(holder -> lanesConflict(holder.getLanes(), normalizedLanes))
                        && WeightedAdmission.fits(holders, want, budget, available).admitted();
                List<Waiter> waiters = readWaitersLocked();
                Instant now = Instant.now();
                Instant queuedAt = waiters.stream()
                        .filter(waiter -> sessionId.equals(waiter.sessionId()))
                        .map(Waiter::queuedAt).findFirst().orElse(now);
                writeWaiter(new Waiter(sessionId, projectRoot.toString(),
                        bounded(kind, "OTHER", 80).toUpperCase(Locale.ROOT),
                        bounded(description, "high-memory work", 200), ownerPid, queuedAt, now,
                        normalizedLanes, want));
                queued = true;
                return clear && queueBlocker(waiters, active, holders, normalizedLanes, want, budget,
                        available) == null;
            });
        } catch (Exception e) {
            warn("Could not join the system activity queue: " + safeMessage(e));
            return false;
        }
    }

    /** Give up this session's place in line; its work was admitted or abandoned. */
    public void leaveQueue() {
        if (!queued || closed) return;
        try {
            withLock(() -> {
                Files.deleteIfExists(waiterFile());
                queued = false;
                return null;
            });
        } catch (Exception e) {
            warn("Could not leave the system activity queue: " + safeMessage(e));
        }
    }

    /** Sessions waiting for the lane across every project of this OS user, first in line first. */
    public List<Waiter> queryWaiters() {
        try {
            return withLock(this::readWaitersLocked);
        } catch (Exception e) {
            warn("Could not query the system activity queue: " + safeMessage(e));
            return List.of();
        }
    }

    /** Attach an admitted activity to a background process and/or asynchronous job. */
    public boolean attach(String activityId, String processId, long processPid,
                          String externalId) {
        String safeId = safeComponent(activityId, "activityId");
        try {
            return withLock(() -> {
                Path file = activityFile(safeId);
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
                CoordinationActivity activity = mapper.readValue(file.toFile(), CoordinationActivity.class);
                if (!sessionId.equals(activity.getSessionId())) return false;
                activity.setProcessId(blankToNull(processId));
                activity.setProcessPid(Math.max(0L, processPid));
                activity.setExternalId(blankToNull(externalId));
                refresh(activity, Instant.now());
                writeAtomically(file, activity);
                ownedActivityIds.add(safeId);
                return true;
            });
        } catch (Exception e) {
            warn("Could not attach system activity " + safeId + ": " + safeMessage(e));
            return false;
        }
    }

    /** Release one reservation owned by this coordination session. */
    public boolean release(String activityId) {
        String safeId = safeComponent(activityId, "activityId");
        try {
            return withLock(() -> releaseOwnedLocked(safeId));
        } catch (Exception e) {
            warn("Could not release system activity " + safeId + ": " + safeMessage(e));
            return false;
        }
    }

    /** Release an attached background process after its owning process manager observes exit. */
    public int releaseByProcess(String processId) {
        if (closed) return 0;
        String wanted = blankToNull(processId);
        if (wanted == null) return 0;
        return releaseMatching(activity -> sessionId.equals(activity.getSessionId())
                && wanted.equals(activity.getProcessId()));
    }

    /** Release an async job from any replacement session in the same project. */
    public int releaseByExternalId(String externalId) {
        String wanted = blankToNull(externalId);
        if (wanted == null) return 0;
        return releaseMatching(activity -> projectRoot.toString().equals(activity.getProjectRoot())
                && wanted.equals(activity.getExternalId()));
    }

    /** Refresh owned reservations and discard entries whose attached process has exited. */
    public void heartbeat() {
        if (ownedActivityIds.isEmpty()) return;
        try {
            withLock(() -> {
                Instant now = Instant.now();
                for (String activityId : new ArrayList<>(ownedActivityIds)) {
                    Path file = activityFile(activityId);
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                        ownedActivityIds.remove(activityId);
                        continue;
                    }
                    CoordinationActivity activity = mapper.readValue(
                            file.toFile(), CoordinationActivity.class);
                    if (!sessionId.equals(activity.getSessionId()) || attachedProcessExited(activity)) {
                        Files.deleteIfExists(file);
                        ownedActivityIds.remove(activityId);
                        continue;
                    }
                    refresh(activity, now);
                    writeAtomically(file, activity);
                }
                return null;
            });
        } catch (Exception e) {
            warn("Could not heartbeat system activities: " + safeMessage(e));
        }
    }

    @Override
    public void close() {
        try {
            if (ownedActivityIds.isEmpty() && !queued) return;
            withLock(() -> {
                if (queued) {
                    Files.deleteIfExists(waiterFile());
                    queued = false;
                }
                if (Files.isDirectory(activitiesDir)) {
                    try (DirectoryStream<Path> stream = Files.newDirectoryStream(
                            activitiesDir, "*.activity.json")) {
                        for (Path file : stream) {
                            CoordinationActivity activity;
                            try {
                                activity = mapper.readValue(file.toFile(), CoordinationActivity.class);
                            } catch (IOException ignored) {
                                continue;
                            }
                            if (sessionId.equals(activity.getSessionId())) {
                                Files.deleteIfExists(file);
                            }
                        }
                    }
                }
                ownedActivityIds.clear();
                return null;
            });
        } catch (Exception e) {
            warn("Could not release system activities during shutdown: " + safeMessage(e));
        } finally {
            // Set even on the empty-ownership early return, so a releaseByProcess call
            // that arrives after close() (e.g. from a captureOutputAndWait publication
            // that was in flight when the owning manager closed) cannot recreate this
            // coordinator's state directory or lock file on an interrupted thread.
            closed = true;
        }
    }

    private int releaseMatching(Predicate<CoordinationActivity> predicate) {
        try {
            return withLock(() -> {
                int released = 0;
                for (CoordinationActivity activity : readActiveLocked()) {
                    if (!predicate.test(activity)) continue;
                    Files.deleteIfExists(activityFile(activity.getActivityId()));
                    ownedActivityIds.remove(activity.getActivityId());
                    released++;
                }
                return released;
            });
        } catch (NoSuchFileException missingState) {
            // The owner may finish while an isolated/project state directory is
            // being removed. No directory means there is nothing left to release.
            return 0;
        } catch (Exception e) {
            warn("Could not release matching system activity: " + safeMessage(e));
            return 0;
        }
    }

    private boolean releaseOwnedLocked(String activityId) throws IOException {
        Path file = activityFile(activityId);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return false;
        CoordinationActivity activity = mapper.readValue(file.toFile(), CoordinationActivity.class);
        if (!sessionId.equals(activity.getSessionId())) return false;
        boolean deleted = Files.deleteIfExists(file);
        if (deleted) ownedActivityIds.remove(activityId);
        return deleted;
    }

    private List<CoordinationActivity> readActiveLocked() throws IOException {
        ensureStateDirectories();
        List<CoordinationActivity> active = new ArrayList<>();
        Instant now = Instant.now();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(
                activitiesDir, "*.activity.json")) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                CoordinationActivity activity;
                try {
                    activity = mapper.readValue(file.toFile(), CoordinationActivity.class);
                } catch (IOException malformed) {
                    throw new IOException("malformed activity record " + file.getFileName(), malformed);
                }
                validate(activity, file);
                if (expired(activity, now) || ownerExited(activity) || attachedProcessExited(activity)) {
                    Files.deleteIfExists(file);
                    ownedActivityIds.remove(activity.getActivityId());
                } else {
                    active.add(activity);
                }
            }
        }
        active.sort(Comparator.comparing(CoordinationActivity::getStartedAt,
                Comparator.nullsLast(Comparator.naturalOrder())));
        return List.copyOf(active);
    }

    /** Waiters that joined before this session did; all of them when it has not joined. */
    private List<Waiter> aheadOfThisSession(List<Waiter> waiters) {
        for (int index = 0; index < waiters.size(); index++) {
            if (sessionId.equals(waiters.get(index).sessionId())) return waiters.subList(0, index);
        }
        return waiters;
    }

    private List<Waiter> readWaitersLocked() throws IOException {
        if (!Files.isDirectory(waitersDir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Waiter> waiters = new ArrayList<>();
        Instant now = Instant.now();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(waitersDir, "*.waiter.json")) {
            for (Path file : stream) {
                Waiter waiter = readWaiter(file);
                // Unlike a reservation, a place nobody can claim is dropped, never honoured: an
                // unreadable or abandoned one would otherwise hold a free lane shut.
                if (waiter == null || now.isAfter(waiter.lastSeen().plusSeconds(WAITER_TTL_SECONDS))
                        || ProcessHandle.of(waiter.ownerPid()).map(handle -> !handle.isAlive()).orElse(true)) {
                    Files.deleteIfExists(file);
                } else {
                    waiters.add(waiter);
                }
            }
        }
        waiters.sort(Comparator.comparing(Waiter::queuedAt).thenComparing(Waiter::sessionId));
        return List.copyOf(waiters);
    }

    private Waiter readWaiter(Path file) {
        try {
            JsonNode node = mapper.readTree(file.toFile());
            String session = safeComponent(node.path("sessionId").asText(""), "sessionId");
            long pid = node.path("ownerPid").asLong(0);
            if (pid <= 0 || !file.getFileName().toString().equals(session + ".waiter.json")) return null;
            // A waiter without lanes (written before lanes existed) is the exclusive lane; an empty
            // array is a weights-only request holding no lane.
            List<String> lanes = null;
            if (node.path("lanes").isArray()) {
                lanes = new ArrayList<>();
                for (JsonNode lane : node.path("lanes")) {
                    if (lane.isTextual()) lanes.add(lane.asText());
                }
            }
            JsonNode weights = node.path("weights");
            ResourceWeights declared = weights.isObject()
                    ? new ResourceWeights(weights.path("cores").asDouble(0), weights.path("ramGb").asDouble(0),
                    weights.path("gpuDevice").isTextual() ? weights.path("gpuDevice").asText() : null,
                    weights.path("gpuMemGb").asDouble(0), weights.path("gpuExclusive").asBoolean(false))
                    : ResourceWeights.NONE;
            return new Waiter(session, node.path("projectRoot").asText(""),
                    node.path("kind").asText("OTHER"), node.path("description").asText(""), pid,
                    Instant.parse(node.path("queuedAt").asText("")),
                    Instant.parse(node.path("lastSeen").asText("")), lanes, declared);
        } catch (IOException | RuntimeException malformed) {
            return null;
        }
    }

    private void writeWaiter(Waiter waiter) throws IOException {
        Files.createDirectories(waitersDir);
        if (!Files.isDirectory(waitersDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("waiter state path is not a real directory: " + waitersDir);
        }
        harden(waitersDir, OWNER_DIRECTORY_PERMISSIONS);
        // A tree, not a bound class: nothing to register for reflection in the native CLI.
        ObjectNode node = mapper.createObjectNode()
                .put("sessionId", waiter.sessionId())
                .put("projectRoot", waiter.projectRoot())
                .put("kind", waiter.kind())
                .put("description", waiter.description())
                .put("ownerPid", waiter.ownerPid())
                .put("queuedAt", waiter.queuedAt().toString())
                .put("lastSeen", waiter.lastSeen().toString());
        ArrayNode lanes = node.putArray("lanes");
        for (String lane : waiter.lanes()) {
            lanes.add(lane);
        }
        if (!waiter.weights().isNone()) {
            ObjectNode weights = node.putObject("weights")
                    .put("cores", waiter.weights().cores())
                    .put("ramGb", waiter.weights().ramGb())
                    .put("gpuMemGb", waiter.weights().gpuMemGb())
                    .put("gpuExclusive", waiter.weights().gpuExclusive());
            if (waiter.weights().usesGpu()) weights.put("gpuDevice", waiter.weights().gpuDevice());
        }
        writeAtomically(waiterFile(), node);
    }

    private Path waiterFile() {
        return waitersDir.resolve(sessionId + ".waiter.json");
    }

    private static void validate(CoordinationActivity activity, Path file) throws IOException {
        try {
            safeComponent(activity.getActivityId(), "activityId");
            safeComponent(activity.getSessionId(), "sessionId");
        } catch (IllegalArgumentException e) {
            throw new IOException("unsafe activity record " + file.getFileName(), e);
        }
    }

    private static boolean expired(CoordinationActivity activity, Instant now) {
        Instant expires = activity.getExpiresAt();
        if (expires != null) return now.isAfter(expires);
        Instant heartbeat = activity.getLastHeartbeat() != null
                ? activity.getLastHeartbeat() : activity.getStartedAt();
        int ttl = activity.getTtlSeconds() > 0 ? activity.getTtlSeconds() : DEFAULT_TTL_SECONDS;
        return heartbeat == null || now.isAfter(heartbeat.plusSeconds(ttl));
    }

    private static boolean ownerExited(CoordinationActivity activity) {
        long pid = activity.getOwnerPid();
        return pid > 0 && ProcessHandle.of(pid).map(handle -> !handle.isAlive()).orElse(true);
    }

    private static boolean attachedProcessExited(CoordinationActivity activity) {
        long pid = activity.getProcessPid();
        return pid > 0 && ProcessHandle.of(pid).map(handle -> !handle.isAlive()).orElse(true);
    }

    private static void refresh(CoordinationActivity activity, Instant now) {
        int ttl = activity.getTtlSeconds() > 0 ? activity.getTtlSeconds() : DEFAULT_TTL_SECONDS;
        activity.setLastHeartbeat(now);
        activity.setExpiresAt(now.plusSeconds(ttl));
    }

    private Path activityFile(String activityId) {
        return activitiesDir.resolve(safeComponent(activityId, "activityId") + ".activity.json");
    }

    /**
     * In-JVM gate in front of the user-wide lock file, shared by every coordinator of this
     * JVM. Only the gate holder opens the lock file: POSIX drops ALL of a process's record
     * locks on a file when ANY descriptor of it is closed, so a same-JVM thread that opened
     * the file, found it busy and closed it again would release the holder's OS lock and let
     * another process into the critical section.
     */
    private static final ConcurrentHashMap<Path, ReentrantLock> JVM_LOCK_GATES = new ConcurrentHashMap<>();

    private <T> T withLock(LockedAction<T> action) throws Exception {
        ensureStateDirectories();
        ReentrantLock gate = JVM_LOCK_GATES.computeIfAbsent(
                lockFile.toAbsolutePath().normalize(), key -> new ReentrantLock());
        if (gate.isHeldByCurrentThread()) {
            throw new IOException("system activity lock is busy (nested call)");
        }
        if (!gate.tryLock(LOCK_ATTEMPTS * LOCK_RETRY_MILLIS, TimeUnit.MILLISECONDS)) {
            throw new IOException("system activity lock remained busy for "
                    + (LOCK_ATTEMPTS * LOCK_RETRY_MILLIS) + " ms");
        }
        try {
            return withFileLock(action);
        } finally {
            gate.unlock();
        }
    }

    private <T> T withFileLock(LockedAction<T> action) throws Exception {
        try (FileChannel channel = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            harden(lockFile, OWNER_FILE_PERMISSIONS);
            for (int attempt = 0; attempt < LOCK_ATTEMPTS; attempt++) {
                FileLock lock = null;
                try {
                    lock = channel.tryLock();
                    if (lock != null) return action.run();
                } catch (OverlappingFileLockException ignored) {
                    // A channel of this JVM outside the gate holds it (test harnesses only).
                } finally {
                    if (lock != null && lock.isValid()) lock.release();
                }
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("interrupted while waiting for system activity lock");
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(LOCK_RETRY_MILLIS));
            }
            throw new IOException("system activity lock remained busy for "
                    + (LOCK_ATTEMPTS * LOCK_RETRY_MILLIS) + " ms");
        }
    }

    private void ensureStateDirectories() throws IOException {
        Files.createDirectories(activitiesDir);
        if (Files.isSymbolicLink(activitiesDir)
                || !Files.isDirectory(activitiesDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("activity state path is not a real directory: " + activitiesDir);
        }
        harden(activitiesDir.getParent(), OWNER_DIRECTORY_PERMISSIONS);
        harden(activitiesDir, OWNER_DIRECTORY_PERMISSIONS);
    }

    private void writeAtomically(Path target, Object record) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            mapper.writeValue(temp.toFile(), record);
            harden(temp, OWNER_FILE_PERMISSIONS);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            harden(target, OWNER_FILE_PERMISSIONS);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void harden(Path path, Set<PosixFilePermission> permissions) {
        if (path == null || !Files.exists(path)) return;
        try {
            if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(path, permissions);
            }
        } catch (IOException | UnsupportedOperationException ignored) {
            // Best effort on non-POSIX filesystems.
        }
    }

    private static String safeComponent(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 160
                || !value.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException(field
                    + " must contain only letters, digits, '.', '_', or '-' and be at most 160 characters");
        }
        return value;
    }

    private static String bounded(String value, String fallback, int maxChars) {
        String result = value == null || value.isBlank() ? fallback : value.strip();
        return result.length() <= maxChars ? result : result.substring(0, maxChars);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String safeMessage(Exception error) {
        return error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName() : error.getMessage();
    }

    private void warn(String message) {
        warningSink.accept("[Coordination] Warning: " + message);
    }
}
