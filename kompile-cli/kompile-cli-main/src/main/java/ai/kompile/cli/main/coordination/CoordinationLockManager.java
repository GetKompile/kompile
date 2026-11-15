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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.coordination;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongPredicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Named locks of one project, held by sessions and handed over in arrival order.
 *
 * <p>A lock guards work that only one session may do at a time and that outlasts a single
 * tool call: a build lane, a shared device, a deployment. A session takes it, does the work
 * across as many calls as it needs, and releases it. A session that finds it held is queued;
 * release passes the lock straight to the first waiter, so nobody races for a free lock.</p>
 *
 * <p>Everything is plain files under the coordination directory, guarded by a
 * {@link FileChannel} lock, and liveness is {@link ProcessHandle}: no shell utility, the
 * same on every platform. Notifications go through a {@link Notifier}; the coordinator
 * sends them as durable wake mail, so a session that is down when its turn comes finds the
 * grant when it is back.</p>
 *
 * <h3>Who is told what</h3>
 * <ul>
 *   <li>the first waiter, when the lock becomes its own (released, forced, or its holder gone);</li>
 *   <li>the holder, when a session starts waiting, and again every
 *       {@link #REMINDER_INTERVAL} while one still waits;</li>
 *   <li>the holder, when the lock is taken from it by force.</li>
 * </ul>
 *
 * <p>A lock is never taken from a live holder because time passed: handing a build lane to
 * the next session while the first build still runs is the failure this exists to prevent.
 * A holder is replaced only when its process has been gone for {@link #MISSING_GRACE}; a
 * restarted tool host re-stamps its locks within that time ({@link #maintain}).</p>
 *
 * <p>A script or a command holds a lock through {@link #acquireFor}: the lock is bound to
 * that one process and is given up the moment the process is gone, which is what a
 * descriptor lock gave a script, without the descriptor. A process started by the holder
 * runs under the holder's lock, and the lock is kept for as long as such work still runs,
 * even if the holder itself has gone.</p>
 */
public final class CoordinationLockManager {

    /** Wake-mail kind suffix of lock notifications ({@code wake.lock}). */
    public static final String WAKE_KIND = "lock";

    /** Owner ids with this prefix are single processes (a script, a command), never sessions. */
    public static final String PROCESS_OWNER_PREFIX = "cli-";

    static final Duration MISSING_GRACE = Duration.ofSeconds(120);
    static final Duration REMINDER_INTERVAL = Duration.ofMinutes(15);
    static final Duration NOTICE_RETRY = Duration.ofSeconds(15);
    static final int MAX_WAITERS = 64;

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final String FILE_SUFFIX = ".lock.json";
    private static final int GUARD_ATTEMPTS = 80;
    private static final long GUARD_RETRY_MILLIS = 25L;

    /**
     * The cross-process guard stayed held by other managers for the whole retry budget
     * ({@code GUARD_ATTEMPTS} x {@code GUARD_RETRY_MILLIS}). Nothing was read or written: the
     * lock state is exactly what it was, so a caller that is waiting anyway (a queued
     * {@code lock-hold}) retries instead of treating it as a failure. Every other
     * {@link IOException} from this class is a real I/O failure.
     */
    public static final class CoordinatorBusyException extends IOException {
        public CoordinatorBusyException() {
            super("coordinator locks are busy; retry");
        }
    }

    /** A session, or one bound process, holding or waiting for a lock. */
    @Data
    @NoArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Party {
        private String owner;
        private String label;
        private long pid;
        private String purpose;
        /** When it took the lock (holder) or joined the queue (waiter). */
        private Instant since;
        /** When its process was first seen gone; null while it is alive. */
        private Instant missingSince;

        /**
         * True when this party is one process (a script, a command) and {@code pid} is that
         * process, not a session's host. Read from the owner id and not stored: a tool host
         * running an older build rewrites lock files and drops every field it does not know,
         * which on 2026-11-14 turned a script's lock back into a session's.
         */
        @JsonIgnore
        public boolean isBound() {
            return owner != null && owner.startsWith(PROCESS_OWNER_PREFIX);
        }

        /** {@code label (owner)}, or just the owner when no label was given. */
        public String display() {
            return label == null || label.isBlank() || label.equals(owner) ? owner : label + " (" + owner + ")";
        }
    }

    /** One lock: its holder and the sessions waiting for it, first in line first. */
    @Data
    @NoArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class LockState {
        private String name;
        private Party holder;
        /** False from a handoff until the new holder has been told. */
        private boolean holderNotified = true;
        /** How the current holder came by the lock, for the grant notice. */
        private String handoffNote;
        private Instant noticeAt;
        private Instant remindedAt;
        private List<Party> waiters = new ArrayList<>();
        /** Processes running under the holder's lock without owning it; the lock is kept while any lives. */
        private List<Long> workers = new ArrayList<>();
    }

    /** {@code COVERED}: the caller was started by the holder and runs under the holder's lock. */
    public enum Outcome { ACQUIRED, ALREADY_HELD, COVERED, QUEUED }

    /** {@code position} is the 1-based place in line when queued, else 0. */
    public record Acquire(Outcome outcome, LockState lock, int position) {
        public boolean held() {
            return outcome != Outcome.QUEUED;
        }
    }

    /** {@code changed} is false when the caller neither held the lock nor waited for it. */
    public record Release(boolean changed, String detail, LockState lock) { }

    @FunctionalInterface
    public interface Notifier {
        void send(String owner, String text) throws Exception;
    }

    private record Notice(String lock, String owner, String text, boolean grant) { }

    private final Path directory;
    private final Path guardFile;
    private final ObjectMapper mapper;
    private final Notifier notifier;
    private final Supplier<Instant> clock;
    private final LongPredicate alive;
    private final long pid;
    private final ReentrantLock gate = new ReentrantLock();

    public CoordinationLockManager(Path directory, ObjectMapper mapper, Notifier notifier) {
        this(directory, mapper, notifier, Instant::now,
                candidate -> ProcessHandle.of(candidate).map(ProcessHandle::isAlive).orElse(false),
                ProcessHandle.current().pid());
    }

    CoordinationLockManager(Path directory, ObjectMapper mapper, Notifier notifier,
                            Supplier<Instant> clock, LongPredicate alive, long pid) {
        this.directory = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        this.guardFile = this.directory.resolve(".named-locks.guard");
        this.mapper = Objects.requireNonNull(mapper, "mapper").copy();
        this.mapper.registerModule(new JavaTimeModule());
        this.mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.notifier = Objects.requireNonNull(notifier, "notifier");
        this.clock = clock;
        this.alive = alive;
        this.pid = pid;
    }

    /**
     * Take the lock, keep it, or join (or stay in) its queue. Calling again never loses a
     * place in line, and a holder that calls again is recorded as knowing it holds the lock.
     */
    public Acquire acquire(String name, String owner, String label, String purpose) throws IOException {
        return take(name, owner, label, purpose, null);
    }

    /**
     * Take the lock for one process (a script, a command) instead of a session.
     * {@code lineage} is that process followed by its ancestors, nearest first. The lock is
     * given up the moment the process is gone: it never comes back, so it gets no grace.
     * A process whose lineage reaches the holder, or work already running under the holder,
     * is {@link Outcome#COVERED}: it runs under the holder's lock rather than queueing
     * behind its own launcher, and the lock is kept while it runs.
     */
    public Acquire acquireFor(String name, String owner, List<Long> lineage, String label, String purpose)
            throws IOException {
        if (lineage == null || lineage.isEmpty()) {
            throw new IllegalArgumentException("the process to hold the lock for is unknown");
        }
        if (owner == null || !owner.startsWith(PROCESS_OWNER_PREFIX)) {
            throw new IllegalArgumentException("a process's owner id starts with '" + PROCESS_OWNER_PREFIX + "'");
        }
        return take(name, owner, label, purpose, List.copyOf(lineage));
    }

    /** {@code lineage} is null for a session and the bound process's lineage otherwise. */
    private Acquire take(String name, String owner, String label, String purpose, List<Long> lineage)
            throws IOException {
        String lockName = requireName(name);
        String who = requireOwner(owner);
        List<Notice> notices = new ArrayList<>();
        Acquire result = guarded(() -> {
            Instant now = clock.get();
            LockState state = read(lockName);
            adopt(state, who);
            settle(state, now, notices);
            Party holder = state.getHolder();
            if (holder != null && who.equals(holder.getOwner())) {
                // The caller reads the answer right here; mail saying the same would wake it twice.
                notices.removeIf(notice -> notice.grant() && who.equals(notice.owner()));
                refresh(holder, label, purpose);
                state.setHolderNotified(true);
                write(state);
                return new Acquire(Outcome.ALREADY_HELD, state, 0);
            }
            if (holder != null && lineage != null && covers(state, lineage)) {
                long process = lineage.get(0);
                if (process != holder.getPid() && !state.getWorkers().contains(process)) {
                    state.getWorkers().add(process);
                }
                state.getWaiters().removeIf(waiter -> who.equals(waiter.getOwner()));
                write(state);
                return new Acquire(Outcome.COVERED, state, 0);
            }
            if (holder == null) {
                state.getWaiters().removeIf(waiter -> who.equals(waiter.getOwner()));
                state.setHolder(party(who, label, purpose, now, lineage));
                state.setHolderNotified(true);
                state.setHandoffNote(null);
                state.setRemindedAt(now);
                write(state);
                return new Acquire(Outcome.ACQUIRED, state, 0);
            }
            int place = placeOf(state, who);
            if (place < 0) {
                if (state.getWaiters().size() >= MAX_WAITERS) {
                    throw new IllegalStateException("lock '" + lockName + "' already has "
                            + MAX_WAITERS + " sessions waiting");
                }
                Party waiter = party(who, label, purpose, now, lineage);
                state.getWaiters().add(waiter);
                place = state.getWaiters().size() - 1;
                state.setRemindedAt(now);
                notices.add(new Notice(lockName, holder.getOwner(), waitingText(state, waiter, now, false), false));
            } else {
                refresh(state.getWaiters().get(place), label, purpose);
            }
            write(state);
            return new Acquire(Outcome.QUEUED, state, place + 1);
        });
        deliver(notices);
        return result;
    }

    /** Give the lock up, or leave its queue. A held lock passes to the first live waiter. */
    public Release release(String name, String owner) throws IOException {
        String lockName = requireName(name);
        String who = requireOwner(owner);
        List<Notice> notices = new ArrayList<>();
        Release result = guarded(() -> {
            Instant now = clock.get();
            LockState state = read(lockName);
            boolean settled = adopt(state, who);
            settled |= settle(state, now, notices);
            Party holder = state.getHolder();
            if (holder != null && who.equals(holder.getOwner())) {
                notices.removeIf(notice -> notice.grant() && who.equals(notice.owner()));
                vacate(state);
                handOff(state, holder.display() + " released it", now, notices);
                write(state);
                return new Release(true, state.getHolder() == null
                        ? "released; nobody was waiting"
                        : "released; it is now held by " + state.getHolder().display(), state);
            }
            if (state.getWaiters().removeIf(waiter -> who.equals(waiter.getOwner()))) {
                write(state);
                return new Release(true, "left the queue", state);
            }
            if (settled) write(state);
            return new Release(false, holder == null ? "the lock is free"
                    : "held by " + holder.display() + ", not by this session", state);
        });
        deliver(notices);
        return result;
    }

    /** Take the lock from its holder, whoever it is, and tell that holder why. */
    public Release forceRelease(String name, String by, String reason) throws IOException {
        String lockName = requireName(name);
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("a reason is required to take a lock from its holder");
        }
        List<Notice> notices = new ArrayList<>();
        Release result = guarded(() -> {
            Instant now = clock.get();
            LockState state = read(lockName);
            Party holder = state.getHolder();
            if (holder == null) {
                return new Release(false, "the lock is free", state);
            }
            notices.add(new Notice(lockName, holder.getOwner(), "[Coordinator lock]\nLock `" + lockName
                    + "` was taken from you by " + by + ": " + reason.trim()
                    + "\nYou no longer hold it. Acquire it again before continuing the work it guards.", false));
            vacate(state);
            handOff(state, "it was taken from " + holder.display() + " by " + by, now, notices);
            write(state);
            return new Release(true, "taken from " + holder.display() + (state.getHolder() == null
                    ? "; nobody was waiting" : "; it is now held by " + state.getHolder().display()), state);
        });
        deliver(notices);
        return result;
    }

    public boolean holds(String name, String owner) throws IOException {
        String lockName = requireName(name);
        return guarded(() -> {
            Party holder = read(lockName).getHolder();
            return holder != null && holder.getOwner().equals(owner);
        });
    }

    /** Every lock that is held or waited for, by name. */
    public List<LockState> query() throws IOException {
        if (!Files.isDirectory(directory)) return List.of();
        return guarded(() -> {
            List<LockState> states = new ArrayList<>();
            for (String lockName : lockNames()) {
                LockState state = read(lockName);
                if (state.getHolder() != null || !state.getWaiters().isEmpty()) states.add(state);
            }
            return states;
        });
    }

    /**
     * The periodic pass every live session runs: re-stamp this session's own entries after a
     * host restart, replace holders and drop waiters that have been gone past the grace,
     * resend a grant nobody was told about, and remind a holder that others still wait.
     */
    public void maintain(String owner) throws IOException {
        if (!Files.isDirectory(directory)) return; // no lock was ever taken in this project
        List<Notice> notices = new ArrayList<>();
        guarded(() -> {
            Instant now = clock.get();
            for (String lockName : lockNames()) {
                LockState state = read(lockName);
                boolean changed = adopt(state, owner);
                changed |= settle(state, now, notices);
                Party holder = state.getHolder();
                if (holder != null && !state.isHolderNotified() && due(state.getNoticeAt(), NOTICE_RETRY, now)) {
                    state.setNoticeAt(now);
                    notices.add(new Notice(lockName, holder.getOwner(), grantText(state), true));
                    changed = true;
                }
                if (holder != null && !state.getWaiters().isEmpty()
                        && due(state.getRemindedAt(), REMINDER_INTERVAL, now)) {
                    state.setRemindedAt(now);
                    notices.add(new Notice(lockName, holder.getOwner(),
                            waitingText(state, state.getWaiters().get(0), now, true), false));
                    changed = true;
                }
                if (changed) write(state);
            }
            return null;
        });
        deliver(notices);
    }

    /** Human-readable listing shared by the tool and the command line. */
    public static String describe(List<LockState> locks) {
        if (locks.isEmpty()) return "No coordinator locks are held or waited for.";
        StringBuilder text = new StringBuilder("Coordinator locks:\n");
        for (LockState state : locks) {
            Party holder = state.getHolder();
            text.append("  ").append(state.getName()).append(": ");
            if (holder == null) {
                text.append("free");
            } else {
                text.append("held by ").append(holder.display()).append(" since ").append(holder.getSince());
                if (holder.getPurpose() != null) text.append(" — ").append(holder.getPurpose());
                if (holder.getMissingSince() != null) {
                    text.append(" [holder's process not seen since ").append(holder.getMissingSince()).append(']');
                }
                if (!state.getWorkers().isEmpty()) {
                    text.append(" [").append(state.getWorkers().size()).append(" process(es) running under it]");
                }
            }
            text.append('\n');
            int place = 1;
            for (Party waiter : state.getWaiters()) {
                text.append("    ").append(place++).append(". ").append(waiter.display())
                        .append(" waiting since ").append(waiter.getSince());
                if (waiter.getPurpose() != null) text.append(" — ").append(waiter.getPurpose());
                text.append('\n');
            }
        }
        return text.toString().stripTrailing();
    }

    // ── State transitions (all under the guard) ───────────────────────────

    /** Re-stamp this session's entries whose recorded process is gone: its host restarted. */
    private boolean adopt(LockState state, String owner) {
        boolean changed = false;
        List<Party> parties = new ArrayList<>(state.getWaiters());
        if (state.getHolder() != null) parties.add(state.getHolder());
        for (Party party : parties) {
            if (owner != null && !party.isBound() && owner.equals(party.getOwner())
                    && !alive.test(party.getPid())) {
                party.setPid(pid);
                party.setMissingSince(null);
                changed = true;
            }
        }
        return changed;
    }

    /** Note who is gone, replace or drop them once the grace has passed, and fill a free lock. */
    private boolean settle(LockState state, Instant now, List<Notice> notices) {
        boolean changed = false;
        for (var iterator = state.getWaiters().iterator(); iterator.hasNext();) {
            Party waiter = iterator.next();
            if (seenGone(waiter, now)) {
                changed = true;
                if (pastGrace(waiter, now)) iterator.remove();
            }
        }
        changed |= state.getWorkers().removeIf(worker -> !alive.test(worker));
        Party holder = state.getHolder();
        String note = null;
        if (holder != null && seenGone(holder, now)) {
            changed = true;
            // Work started under the lock keeps it: the lane is busy until that work ends.
            if (pastGrace(holder, now) && state.getWorkers().isEmpty()) {
                note = holder.display() + (holder.isBound() ? " finished" : " ended without releasing it");
                vacate(state);
            }
        }
        if (state.getHolder() == null && !state.getWaiters().isEmpty()) {
            changed |= handOff(state, note != null ? note : "it was free", now, notices);
        }
        return changed;
    }

    private static void vacate(LockState state) {
        state.setHolder(null);
        state.getWorkers().clear();
    }

    /** True when the process of {@code lineage} was started by the holder or by work running under it. */
    private static boolean covers(LockState state, List<Long> lineage) {
        return lineage.contains(state.getHolder().getPid())
                || state.getWorkers().stream().anyMatch(lineage::contains);
    }

    /** Updates {@code missingSince}; true when the record changed or the party's process is gone. */
    private boolean seenGone(Party party, Instant now) {
        if (alive.test(party.getPid())) {
            if (party.getMissingSince() == null) return false;
            party.setMissingSince(null);
            return true;
        }
        if (party.getMissingSince() == null) party.setMissingSince(now);
        return true;
    }

    /** A session's host may restart, so it gets the grace; a bound process never comes back. */
    private static boolean pastGrace(Party party, Instant now) {
        if (party.getMissingSince() == null) return false;
        return party.isBound() || !now.isBefore(party.getMissingSince().plus(MISSING_GRACE));
    }

    /** Pass a free lock to the first waiter whose process is there to take it. */
    private boolean handOff(LockState state, String why, Instant now, List<Notice> notices) {
        for (var iterator = state.getWaiters().iterator(); iterator.hasNext();) {
            Party next = iterator.next();
            if (next.getMissingSince() != null) continue;
            iterator.remove();
            String queuedAt = String.valueOf(next.getSince());
            next.setSince(now);
            state.setHolder(next);
            state.setHolderNotified(false);
            state.setNoticeAt(now);
            state.setRemindedAt(now);
            state.setHandoffNote(why + "; you had waited since " + queuedAt);
            notices.add(new Notice(state.getName(), next.getOwner(), grantText(state), true));
            return true;
        }
        return false;
    }

    private static String grantText(LockState state) {
        Party holder = state.getHolder();
        int behind = state.getWaiters().size();
        return "[Coordinator lock]\nLock `" + state.getName() + "` is now yours: "
                + (state.getHandoffNote() == null ? "it was free" : state.getHandoffNote()) + "."
                + (holder.getPurpose() == null ? "" : "\nYou asked for it for: " + holder.getPurpose())
                + "\nDo the work it guards, then release it with edit_coordinator action=release_lock lock_name="
                + state.getName() + "."
                + (behind == 0 ? "" : " " + behind + " session(s) are waiting behind you.");
    }

    private static String waitingText(LockState state, Party waiter, Instant now, boolean reminder) {
        Party holder = state.getHolder();
        return "[Coordinator lock]\n" + waiter.display() + (reminder ? " is still waiting" : " is waiting")
                + " for lock `" + state.getName() + "`, which you have held since " + holder.getSince()
                + " (" + Duration.between(holder.getSince(), now).toMinutes() + " min)"
                + (holder.getPurpose() == null ? "" : " for: " + holder.getPurpose()) + "."
                + (waiter.getPurpose() == null ? "" : "\nIt wants it for: " + waiter.getPurpose())
                + "\nWaiting now: " + state.getWaiters().size() + ". Nothing is taken from you while you hold it."
                + " Release it with edit_coordinator action=release_lock lock_name=" + state.getName()
                + " as soon as the work it guards is finished; the first waiter is woken with the lock.";
    }

    private void deliver(List<Notice> notices) {
        for (Notice notice : notices) {
            try {
                notifier.send(notice.owner(), notice.text());
            } catch (Exception undelivered) {
                continue; // a grant stays marked untold and is sent again by maintain()
            }
            if (!notice.grant()) continue;
            try {
                guarded(() -> {
                    LockState state = read(notice.lock());
                    Party holder = state.getHolder();
                    if (holder != null && holder.getOwner().equals(notice.owner()) && !state.isHolderNotified()) {
                        state.setHolderNotified(true);
                        write(state);
                    }
                    return null;
                });
            } catch (IOException ignored) {
                // Told but not recorded: maintain() tells the holder once more.
            }
        }
    }

    private Party party(String owner, String label, String purpose, Instant now, List<Long> lineage) {
        Party party = new Party();
        party.setOwner(owner);
        party.setPid(lineage != null ? lineage.get(0) : pid);
        party.setSince(now);
        refresh(party, label, purpose);
        return party;
    }

    private void refresh(Party party, String label, String purpose) {
        if (!party.isBound()) {
            // Whoever speaks for a session is its live host; a bound party is its own process.
            party.setPid(pid);
            party.setMissingSince(null);
        }
        if (label != null && !label.isBlank()) party.setLabel(bounded(label, 120));
        if (purpose != null && !purpose.isBlank()) party.setPurpose(bounded(purpose, 400));
    }

    private static int placeOf(LockState state, String owner) {
        for (int i = 0; i < state.getWaiters().size(); i++) {
            if (owner.equals(state.getWaiters().get(i).getOwner())) return i;
        }
        return -1;
    }

    private static boolean due(Instant last, Duration interval, Instant now) {
        return last == null || !now.isBefore(last.plus(interval));
    }

    private static String bounded(String value, int max) {
        String flat = value.strip().replaceAll("\\s+", " ");
        return flat.length() <= max ? flat : flat.substring(0, max);
    }

    private static String requireName(String name) {
        if (name == null || !NAME.matcher(name.trim()).matches()) {
            throw new IllegalArgumentException("lock_name must be 1-64 characters of letters, digits,"
                    + " '.', '_' or '-', starting with a letter or digit");
        }
        return name.trim();
    }

    private static String requireOwner(String owner) {
        if (owner == null || owner.isBlank()) throw new IllegalArgumentException("lock owner is blank");
        return owner;
    }

    // ── Files ─────────────────────────────────────────────────────────────

    private List<String> lockNames() throws IOException {
        List<String> names = new ArrayList<>();
        if (!Files.isDirectory(directory)) return names;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*" + FILE_SUFFIX)) {
            for (Path file : files) {
                String fileName = file.getFileName().toString();
                names.add(fileName.substring(0, fileName.length() - FILE_SUFFIX.length()));
            }
        }
        names.sort(null);
        return names;
    }

    private LockState read(String name) throws IOException {
        Path file = directory.resolve(name + FILE_SUFFIX);
        LockState state = Files.isRegularFile(file) ? mapper.readValue(file.toFile(), LockState.class) : new LockState();
        state.setName(name);
        if (state.getWaiters() == null) state.setWaiters(new ArrayList<>());
        if (state.getWorkers() == null) state.setWorkers(new ArrayList<>());
        return state;
    }

    private void write(LockState state) throws IOException {
        Path file = directory.resolve(state.getName() + FILE_SUFFIX);
        if (state.getHolder() == null && state.getWaiters().isEmpty()) {
            Files.deleteIfExists(file);
            return;
        }
        Path temp = Files.createTempFile(directory, "." + state.getName() + ".", ".tmp");
        try {
            mapper.writeValue(temp.toFile(), state);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** Run {@code action} holding the cross-process guard; a guard that stays busy is an error. */
    private <T> T guarded(Callable<T> action) throws IOException {
        boolean gated = false;
        try {
            gated = gate.tryLock(GUARD_ATTEMPTS * GUARD_RETRY_MILLIS, TimeUnit.MILLISECONDS);
            if (!gated) throw new CoordinatorBusyException();
            Files.createDirectories(directory);
            try (FileChannel channel = FileChannel.open(guardFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                for (int attempt = 0; attempt < GUARD_ATTEMPTS; attempt++) {
                    FileLock lock = null;
                    try {
                        lock = channel.tryLock();
                    } catch (OverlappingFileLockException sameJvm) {
                        // Another manager of this JVM holds it; wait like for any other holder.
                    }
                    if (lock != null) {
                        try {
                            return action.call();
                        } finally {
                            lock.release();
                        }
                    }
                    Thread.sleep(GUARD_RETRY_MILLIS);
                }
                throw new CoordinatorBusyException();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for the coordinator locks", interrupted);
        } catch (IOException | RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException(failure);
        } finally {
            if (gated) gate.unlock();
        }
    }
}
