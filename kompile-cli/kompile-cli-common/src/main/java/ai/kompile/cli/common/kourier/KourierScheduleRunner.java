/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.kourier;

import ai.kompile.cli.common.chat.SessionChannelInbox;
import ai.kompile.cli.common.kourier.KourierModels.*;
import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * Shared local schedule runner used by both the Kourier web server ({@code kompile-app-kourier})
 * and the peer daemon ({@code kompile peer serve}).
 *
 * <p>Coordinates across processes via non-blocking OS file locks under {@code ~/.kompile/kourier/}
 * so running both Kourier and {@code kompile peer serve} on the same machine never double-fires a
 * schedule. When a {@link ScheduleActionMode#RUN_PROMPT} reminder or recurring task fires on a
 * session without a live interactive listener, launches a real headless {@code kompile chat} turn
 * against the schedule's dedicated (or selected) chat transcript so the agent genuinely wakes up,
 * uses its tools, streams live into Kourier's real-time feed, and preserves conversation history
 * across recurring triggers.</p>
 */
public final class KourierScheduleRunner implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(KourierScheduleRunner.class);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final long TICK_INTERVAL_SECONDS = 15L;
    private static final long INITIAL_DELAY_SECONDS = 10L;
    private static final int DEFAULT_HEADLESS_TIMEOUT_SECONDS = 0;
    private static final int MAX_CONCURRENT_WAKEUPS = 3;

    public record HeadlessTurnRequest(
            Path kompileHome,
            String sessionId,
            boolean resumeExisting,
            Path workingDirectory,
            String prompt,
            int timeoutSeconds,
            String provider,
            String model,
            String agent,
            String thinking,
            String scheduleId,
            String scheduleTitle
    ) { }

    public record HeadlessTurnResult(
            boolean ok,
            int exitCode,
            String lastMessage,
            String error
    ) { }

    @FunctionalInterface
    public interface HeadlessTurnExecutor {
        HeadlessTurnResult execute(HeadlessTurnRequest request) throws IOException;
    }

    private final Path kompileHome;
    private final Path kourierDir;
    private final Path conversationsDir;
    private final KourierScheduleStore scheduleStore;
    private final KourierInboxStateStore inboxStateStore;
    private final HeadlessTurnExecutor headlessExecutor;
    private final BiConsumer<ScheduleItem, Boolean> onRunFinished;

    private final ReentrantLock tickLock = new ReentrantLock();
    private final Set<String> inFlightSchedules = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile ScheduledExecutorService ticker;
    private volatile ExecutorService wakeupPool;

    public KourierScheduleRunner(Path kompileHome) {
        this(kompileHome, new KourierScheduleStore(kompileHome), new KourierInboxStateStore(kompileHome), null, null);
    }

    public KourierScheduleRunner(
            Path kompileHome,
            KourierScheduleStore scheduleStore,
            KourierInboxStateStore inboxStateStore,
            BiConsumer<ScheduleItem, Boolean> onRunFinished,
            HeadlessTurnExecutor headlessExecutor) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.kourierDir = this.kompileHome.resolve("kourier");
        this.conversationsDir = this.kompileHome.resolve("conversations");
        this.scheduleStore = scheduleStore != null ? scheduleStore : new KourierScheduleStore(this.kompileHome);
        this.inboxStateStore = inboxStateStore != null ? inboxStateStore : new KourierInboxStateStore(this.kompileHome);
        this.onRunFinished = onRunFinished;
        this.headlessExecutor = headlessExecutor != null ? headlessExecutor : KourierScheduleRunner::runKompileHeadlessTurn;
    }

    public void start() {
        if (!started.compareAndSet(false, true) || closed.get()) {
            return;
        }
        ensureWakeupPool();
        ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "kourier-schedule-runner");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleWithFixedDelay(this::safeTick, INITIAL_DELAY_SECONDS, TICK_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService t = ticker;
        if (t != null) {
            t.shutdownNow();
        }
        ExecutorService pool = wakeupPool;
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    private synchronized ExecutorService ensureWakeupPool() {
        if (wakeupPool == null) {
            wakeupPool = Executors.newFixedThreadPool(MAX_CONCURRENT_WAKEUPS, r -> {
                Thread t = new Thread(r, "kourier-schedule-wakeup");
                t.setDaemon(true);
                return t;
            });
        }
        return wakeupPool;
    }

    private void safeTick() {
        if (closed.get()) return;
        try {
            tickDueSchedules(Instant.now());
        } catch (Exception e) {
            log.debug("Kourier schedule tick failed: {}", e.getMessage());
        }
    }

    /**
     * Evaluates all active local Kourier schedules and fires any that are due at {@code now}.
     * Uses a cross-process non-blocking file lock so concurrent processes sharing the same
     * {@code ~/.kompile} home never double-fire a schedule.
     */
    public int tickDueSchedules(Instant now) {
        return tickDueSchedules(now, true);
    }

    /** Package/test overload allowing synchronous headless execution for deterministic unit tests. */
    public int tickDueSchedules(Instant now, boolean asyncHeadless) {
        if (!tickLock.tryLock()) {
            return 0;
        }
        try {
            Files.createDirectories(kourierDir);
            Path lockPath = kourierDir.resolve(".dispatcher.lock");
            try (FileChannel channel = FileChannel.open(lockPath,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                FileLock lock;
                try {
                    lock = channel.tryLock();
                } catch (OverlappingFileLockException e) {
                    return 0;
                }
                if (lock == null) {
                    return 0;
                }
                try {
                    return scanAndFireDue(now, asyncHeadless);
                } finally {
                    try {
                        lock.release();
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (IOException e) {
            log.debug("Could not acquire Kourier dispatcher lock: {}", e.getMessage());
            return 0;
        } finally {
            tickLock.unlock();
        }
    }

    private int scanAndFireDue(Instant now, boolean asyncHeadless) {
        int fired = 0;
        List<ScheduleItem> items = scheduleStore.listAll();
        for (ScheduleItem item : items) {
            if (item.status() != ScheduleStatus.ACTIVE) continue;
            if (!KourierModels.LOCAL_PEER.equalsIgnoreCase(item.targetPeer())) continue;
            if (!"kourier".equals(item.sourceStore())) continue;

            if (isDue(item, now)) {
                try {
                    if (executeItem(item, now, asyncHeadless).isPresent()) {
                        fired++;
                    }
                } catch (Exception e) {
                    log.warn("Failed firing Kourier schedule '{}': {}", item.id(), e.getMessage());
                }
            }
        }
        return fired;
    }

    /** Manually triggers a schedule right now. Cold headless RUN_PROMPT wake-ups run asynchronously by default. */
    public Optional<ScheduleItem> runNow(String scheduleId) throws IOException {
        return runNow(scheduleId, true);
    }

    /** Manually triggers a schedule right now, optionally running cold headless wake-ups synchronously. */
    public Optional<ScheduleItem> runNow(String scheduleId, boolean asyncHeadless) throws IOException {
        Optional<ScheduleItem> found = scheduleStore.findById(scheduleId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        return executeItem(found.get(), Instant.now(), asyncHeadless);
    }

    /** Returns {@code true} if the given schedule currently has an active wake-up turn running in this JVM. */
    public boolean isRunning(String scheduleId) {
        return scheduleId != null && inFlightSchedules.contains(scheduleId);
    }

    static boolean isDue(ScheduleItem item, Instant now) {
        if (item.scheduleType() == ScheduleType.ONCE) {
            Instant due = KourierCronSupport.parseInstantOrNull(item.dueAt());
            return due != null && item.fireCount() == 0 && !due.isAfter(now);
        }
        Instant next = KourierCronSupport.parseInstantOrNull(item.nextFireAt());
        if (next != null && !next.isAfter(now)) {
            return true;
        }
        Instant anchor = KourierCronSupport.parseInstantOrNull(item.lastFiredAt());
        if (anchor == null) anchor = KourierCronSupport.parseInstantOrNull(item.createdAt());
        if (anchor == null) return false;
        Optional<Instant> computed = KourierCronSupport.nextFireAfter(item, anchor);
        return computed.isPresent() && !computed.get().isAfter(now);
    }

    private Optional<ScheduleItem> executeItem(ScheduleItem item, Instant now, boolean asyncHeadless) throws IOException {
        String scheduleId = item.id();
        String resultingSessionId = scheduleStore.ensureDedicatedChatForSchedule(item);
        int nextFireNumber = item.fireCount() + 1;

        boolean wantsRunPrompt = item.actionMode() == ScheduleActionMode.RUN_PROMPT
                && item.prompt() != null && !item.prompt().isBlank()
                && resultingSessionId != null && !resultingSessionId.isBlank();

        // 1. Live interactive listener already attached -> inject directly into SessionChannelInbox
        if (wantsRunPrompt && deliverToLiveChannelInbox(resultingSessionId, item.prompt().trim())) {
            String summary = "Delivered prompt to live session " + resultingSessionId;
            return finalizeOutcome(item, now, true, resultingSessionId, summary, null);
        }

        // 2. Cold/dedicated chat with RUN_PROMPT -> wake up a real headless kompile chat turn
        if (wantsRunPrompt) {
            ScheduleRunGuard guard = tryAcquireScheduleRunGuard(scheduleId);
            if (guard == null) {
                log.debug("Schedule '{}' is already running; skipping overlapping trigger", scheduleId);
                return Optional.empty();
            }

            if (asyncHeadless && !closed.get()) {
                ExecutorService pool = ensureWakeupPool();
                // Reload the latest ScheduleItem (with dedicated targetSessionId persisted) to return immediately.
                Optional<ScheduleItem> current = scheduleStore.findById(scheduleId);
                pool.submit(() -> {
                    try (ScheduleRunGuard g = guard) {
                        executeHeadlessAndRecord(item, resultingSessionId, now);
                    } catch (Throwable t) {
                        log.warn("Headless wake-up for schedule '{}' failed: {}", scheduleId, t.getMessage());
                    }
                });
                return current.isPresent() ? current : Optional.of(item);
            } else {
                try (ScheduleRunGuard g = guard) {
                    return executeHeadlessAndRecord(item, resultingSessionId, now);
                }
            }
        }

        // 3. NOTIFY_INBOX reminder (or prompt-less task) -> append reminder turn to dedicated/bound chat + post alert
        String summary = item.prompt() != null && !item.prompt().isBlank()
                ? item.prompt().trim()
                : "Reminder triggered: " + item.title();

        if (resultingSessionId != null && !resultingSessionId.isBlank()) {
            String kindLabel = item.kind() == ScheduleKind.RECURRING_TASK ? "Recurring trigger" : "Reminder";
            StringBuilder turnText = new StringBuilder();
            turnText.append("[").append(kindLabel).append(" #").append(nextFireNumber).append("] **")
                    .append(item.title()).append("**");
            if (item.prompt() != null && !item.prompt().isBlank()) {
                turnText.append("\n\n").append(item.prompt().trim());
            }
            try {
                scheduleStore.appendReminderChatTurn(
                        resultingSessionId,
                        item.title(),
                        item.workingDirectory(),
                        "assistant",
                        turnText.toString(),
                        now);
            } catch (IOException e) {
                log.debug("Could not append reminder turn to chat {}: {}", resultingSessionId, e.getMessage());
            }
        }

        return finalizeOutcome(item, now, true, resultingSessionId, summary, null);
    }

    private Optional<ScheduleItem> executeHeadlessAndRecord(
            ScheduleItem item,
            String sessionId,
            Instant startedAt) throws IOException {
        Path wd = resolveWorkingDirectory(item.workingDirectory());
        boolean resumeExisting = Files.isRegularFile(conversationsDir.resolve(sessionId + ".txt"));
        HeadlessTurnResult res;
        try {
            res = headlessExecutor.execute(new HeadlessTurnRequest(
                    kompileHome,
                    sessionId,
                    resumeExisting,
                    wd,
                    item.prompt().trim(),
                    DEFAULT_HEADLESS_TIMEOUT_SECONDS,
                    item.provider(),
                    item.model(),
                    item.agent(),
                    item.thinking(),
                    item.id(),
                    item.title()));
        } catch (Exception e) {
            res = new HeadlessTurnResult(false, -1, null, e.getMessage());
        }

        Instant finishedAt = Instant.now();
        Instant recordAt = finishedAt.isAfter(startedAt) ? finishedAt : startedAt;
        boolean ok = res != null && res.ok();
        String summary;
        String error = null;
        if (ok) {
            String msg = res.lastMessage();
            summary = (msg != null && !msg.isBlank())
                    ? truncate(msg.trim(), 600)
                    : "Completed scheduled chat turn in " + sessionId;
        } else {
            error = res != null && res.error() != null && !res.error().isBlank()
                    ? truncate(res.error().trim(), 400)
                    : "Headless chat turn failed (exit " + (res != null ? res.exitCode() : -1) + ")";
            summary = "Failed scheduled turn in " + sessionId + ": " + error;
        }
        return finalizeOutcome(item, recordAt, ok, sessionId, summary, error);
    }

    private Optional<ScheduleItem> finalizeOutcome(
            ScheduleItem item,
            Instant firedAt,
            boolean ok,
            String sessionId,
            String summary,
            String error) throws IOException {
        InboxItemKind alertKind = item.kind() == ScheduleKind.REMINDER
                ? InboxItemKind.REMINDER_FIRED
                : InboxItemKind.SCHEDULE_RUN;
        Priority priority = !ok
                ? Priority.URGENT
                : (item.kind() == ScheduleKind.REMINDER ? Priority.HIGH : Priority.NORMAL);
        inboxStateStore.appendAlert(new KourierAlert(
                "alert-" + UUID.randomUUID().toString().substring(0, 8),
                alertKind,
                priority,
                KourierModels.LOCAL_PEER,
                item.title(),
                summary,
                firedAt.toEpochMilli(),
                item.id(),
                sessionId,
                "kompile",
                item.workingDirectory()
        ));

        Optional<ScheduleItem> updated = scheduleStore.recordFireOutcome(
                item.id(), firedAt, ok, sessionId, summary, error);
        if (onRunFinished != null) {
            try {
                onRunFinished.accept(updated.orElse(item), ok);
            } catch (Exception ignored) {
            }
        }
        return updated;
    }

    private boolean deliverToLiveChannelInbox(String sessionId, String prompt) {
        if (sessionId == null || sessionId.isBlank() || !SessionChannelInbox.isSafeSessionId(sessionId)) {
            return false;
        }
        if (!SessionChannelInbox.isLiveListener(conversationsDir, sessionId)) {
            return false;
        }
        try {
            Path inboxDir = SessionChannelInbox.inboxDir(conversationsDir, sessionId);
            Files.createDirectories(inboxDir);
            String reqId = "kourier-" + UUID.randomUUID().toString().substring(0, 8);
            SessionChannelInbox.Request reqObj = new SessionChannelInbox.Request(
                    reqId, "kourier-schedule", prompt, Instant.now().toString());
            Path tmp = Files.createTempFile(inboxDir, ".req-", ".tmp");
            Path target = inboxDir.resolve("req-" + System.currentTimeMillis() + "-" + reqId + ".json");
            Files.writeString(tmp, MAPPER.writeValueAsString(reqObj), StandardCharsets.UTF_8);
            Files.move(tmp, target);
            return true;
        } catch (IOException e) {
            log.debug("Failed writing to live SessionChannelInbox for {}: {}", sessionId, e.getMessage());
            return false;
        }
    }

    private ScheduleRunGuard tryAcquireScheduleRunGuard(String scheduleId) {
        if (scheduleId == null || scheduleId.isBlank()) {
            return null;
        }
        if (!inFlightSchedules.add(scheduleId)) {
            return null;
        }
        String safeName = scheduleId.replaceAll("[^A-Za-z0-9._-]", "_");
        FileChannel channel = null;
        FileLock lock = null;
        try {
            Files.createDirectories(kourierDir);
            Path lockFile = kourierDir.resolve(".running-" + safeName + ".lock");
            channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                lock = null;
            }
            if (lock == null) {
                closeQuietly(channel);
                inFlightSchedules.remove(scheduleId);
                return null;
            }
            return new ScheduleRunGuard(scheduleId, channel, lock);
        } catch (IOException e) {
            closeQuietly(channel);
            inFlightSchedules.remove(scheduleId);
            return null;
        }
    }

    private final class ScheduleRunGuard implements AutoCloseable {
        private final String scheduleId;
        private final FileChannel channel;
        private final FileLock lock;

        private ScheduleRunGuard(String scheduleId, FileChannel channel, FileLock lock) {
            this.scheduleId = scheduleId;
            this.channel = channel;
            this.lock = lock;
        }

        @Override
        public void close() {
            try {
                if (lock != null && lock.isValid()) {
                    lock.release();
                }
            } catch (IOException ignored) {
            }
            closeQuietly(channel);
            inFlightSchedules.remove(scheduleId);
        }
    }

    private static void closeQuietly(FileChannel ch) {
        if (ch != null) {
            try {
                ch.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static Path resolveWorkingDirectory(String workingDirectory) {
        if (workingDirectory != null && !workingDirectory.isBlank()) {
            try {
                Path p = Path.of(workingDirectory.trim()).toAbsolutePath().normalize();
                if (Files.isDirectory(p)) {
                    return p;
                }
            } catch (Exception ignored) {
            }
        }
        Path home = Path.of(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
        return Files.isDirectory(home) ? home : Path.of(".").toAbsolutePath().normalize();
    }

    /**
     * Default headless wake-up executor: launches {@code kompile chat} non-interactively against the
     * target session so the agent wakes up, uses its tools, streams live into {@code CliLiveEventLog},
     * and writes its final assistant reply to {@code --output-last-message}.
     */
    public static HeadlessTurnResult runKompileHeadlessTurn(HeadlessTurnRequest req) throws IOException {
        Path tmpDir = req.kompileHome().resolve("kourier");
        Files.createDirectories(tmpDir);
        Path outFile = Files.createTempFile(tmpDir, ".last-msg-", ".txt");
        try {
            List<String> cmd = new ArrayList<>(resolveKompileCommand(req.kompileHome()));
            cmd.add("chat");
            if (req.resumeExisting()) {
                cmd.add("--resume");
                cmd.add(req.sessionId());
            } else {
                cmd.add("--session-id");
                cmd.add(req.sessionId());
            }
            cmd.add("--working-dir");
            cmd.add(req.workingDirectory().toString());
            if (req.provider() != null && !req.provider().isBlank()) {
                cmd.add("--provider");
                cmd.add(req.provider().trim());
            }
            if (req.model() != null && !req.model().isBlank()) {
                cmd.add("--model");
                cmd.add(req.model().trim());
            }
            if (req.agent() != null && !req.agent().isBlank()) {
                cmd.add("--agent");
                cmd.add(req.agent().trim());
            }
            if (req.thinking() != null && !req.thinking().isBlank()) {
                cmd.add("--thinking");
                cmd.add(req.thinking().trim());
            }
            cmd.add("--output-last-message");
            cmd.add(outFile.toString());
            if (req.timeoutSeconds() > 0) {
                cmd.add("--timeout");
                cmd.add(Integer.toString(req.timeoutSeconds()));
            }
            cmd.add("--prompt");
            cmd.add(req.prompt());

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(req.workingDirectory().toFile());
            pb.environment().put("KOMPILE_HOME", req.kompileHome().toString());
            if (req.scheduleId() != null && !req.scheduleId().isBlank()) {
                pb.environment().put("KOMPILE_KOURIER_SCHEDULE_ID", req.scheduleId().trim());
            }
            if (req.scheduleTitle() != null && !req.scheduleTitle().isBlank()) {
                pb.environment().put("KOMPILE_KOURIER_SCHEDULE_TITLE", req.scheduleTitle().trim());
            }
            String peerHost = KompileHomeIdentity.localHostname();
            if (peerHost != null && !peerHost.isBlank()) {
                pb.environment().put("KOMPILE_KOURIER_PEER_HOST", peerHost.trim());
            }
            Process process = pb.start();
            // Immediately close stdin so non-interactive tool permission prompts never block on stdin.
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
            }

            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            ByteArrayOutputStream stderr = new ByteArrayOutputStream();
            Thread outReader = drainAsync(process.getInputStream(), stdout);
            Thread errReader = drainAsync(process.getErrorStream(), stderr);

            try {
                if (req.timeoutSeconds() > 0) {
                    long waitSeconds = Math.max(30L, req.timeoutSeconds() + 20L);
                    boolean finished = process.waitFor(waitSeconds, TimeUnit.SECONDS);
                    if (!finished) {
                        process.destroyForcibly();
                        return new HeadlessTurnResult(false, -1, null,
                                "Timed out waiting for scheduled chat turn after " + waitSeconds + "s");
                    }
                } else {
                    process.waitFor();
                }
                outReader.join(2_000);
                errReader.join(2_000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
                return new HeadlessTurnResult(false, -1, null, "Interrupted during scheduled chat turn");
            }

            int exitCode = process.exitValue();
            String lastMsg = Files.isRegularFile(outFile)
                    ? Files.readString(outFile, StandardCharsets.UTF_8).trim()
                    : "";
            String outStr = stdout.toString(StandardCharsets.UTF_8).trim();
            String errStr = stderr.toString(StandardCharsets.UTF_8).trim();

            if (exitCode == 0) {
                String summary = !lastMsg.isEmpty() ? lastMsg : (!outStr.isEmpty() ? outStr : null);
                return new HeadlessTurnResult(true, 0, summary, null);
            }
            String errDetail = !errStr.isEmpty() ? errStr : (!outStr.isEmpty() ? outStr : "Exit code " + exitCode);
            return new HeadlessTurnResult(false, exitCode, lastMsg.isEmpty() ? null : lastMsg, errDetail);
        } finally {
            try {
                Files.deleteIfExists(outFile);
            } catch (IOException ignored) {
            }
        }
    }

    static List<String> resolveKompileCommand(Path kompileHome) {
        String configured = System.getProperty("kompile.cli.bin");
        if (configured != null && !configured.isBlank() && Files.isExecutable(Path.of(configured))) {
            return List.of(configured);
        }
        Path binWrapper = kompileHome.resolve("bin").resolve("kompile");
        if (Files.isExecutable(binWrapper)) {
            return List.of(binWrapper.toString());
        }
        Path cliJar = kompileHome.resolve("lib").resolve("kompile-cli.jar");
        if (Files.isRegularFile(cliJar)) {
            return List.of(resolveJavaBinary(), "-jar", cliJar.toString());
        }
        return List.of("kompile");
    }

    private static String resolveJavaBinary() {
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isBlank()) {
            Path candidate = Path.of(javaHome, "bin", "java");
            if (Files.isExecutable(candidate)) {
                return candidate.toString();
            }
        }
        return "java";
    }

    private static Thread drainAsync(InputStream in, ByteArrayOutputStream target) {
        Thread t = new Thread(() -> {
            try (in) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (target.size() < 2 * 1024 * 1024) {
                        target.write(buf, 0, n);
                    }
                }
            } catch (IOException ignored) {
            }
        }, "kourier-wakeup-drain");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s;
        return s.substring(0, Math.max(0, max - 3)) + "...";
    }
}
