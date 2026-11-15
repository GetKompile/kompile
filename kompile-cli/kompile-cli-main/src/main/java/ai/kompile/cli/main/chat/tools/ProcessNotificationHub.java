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

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.SharedProcessMirror;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.ProcessCoordEntry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-host registry of agent process-notification subscriptions, backing the
 * {@code process_notify} tool and the {@code process} tool's notify actions.
 *
 * <p>An agent that looks up a process ({@code process status}, {@code process list},
 * {@code process_log}) can subscribe to it and receive a notification when the
 * process reaches a terminal state, instead of waiting on a one-shot monitor.</p>
 *
 * <p>Delivery is surface-specific through {@link Notifier}: MCP hosts install a
 * notifier that pushes {@code notifications/message}; the interactive chat leaves
 * it unset and wakes through the process manager's completion-monitor machinery
 * instead, which the hub arms for every subscription.</p>
 *
 * <p>Local processes deliver from the manager's exit listener. Processes owned by
 * another session are watched by a small coordination poller that runs only while
 * a subscription for one exists; it keeps the local mirror row fresh and delivers
 * when the owner publishes a terminal state or its entry vanishes.</p>
 */
public final class ProcessNotificationHub implements AutoCloseable {

    /** One agent's standing request to hear about a process's terminal state. */
    public record Subscription(String id, String processId, String requestedId,
                               String subscriber, String message, Instant createdAt,
                               String ownerSession, String sharedProcessId) {
        public boolean shared() {
            return !ownerSession.isBlank() && !sharedProcessId.isBlank();
        }
    }

    /** One terminal-state notice for a subscriber. */
    public record ProcessNotification(String processId, String requestedId, String state,
                                      Integer exitCode, String description, String command,
                                      String outputFile, String terminationReason,
                                      String duration, Instant endedAt,
                                      String subscriber, String message) {
        public String summary() {
            StringBuilder sb = new StringBuilder("Process ").append(processId)
                    .append(" finished: ").append(state.toLowerCase(Locale.ROOT));
            if (exitCode != null) sb.append(" (exit code ").append(exitCode).append(')');
            sb.append('.');
            if (terminationReason != null && !terminationReason.isBlank()) {
                sb.append(" Reason: ").append(terminationReason).append('.');
            }
            if (duration != null && !duration.isBlank()) sb.append(" Duration: ").append(duration).append('.');
            if (outputFile != null && !outputFile.isBlank()) {
                sb.append(" Output log: ").append(outputFile).append('.');
            }
            if (message != null && !message.isBlank()) {
                sb.append('\n').append(message);
            }
            return sb.toString();
        }
    }

    /** Host-set delivery channel; null in chat surfaces, which wake through monitors. */
    @FunctionalInterface
    public interface Notifier {
        void deliver(ProcessNotification notification);
    }

    /** The outcome of a subscribe call: a live subscription, or a process already terminal. */
    public record Registration(Subscription subscription, String currentState, Integer exitCode) {
        public boolean alreadyTerminal() { return currentState != null; }
    }

    /** How many consecutive poll passes without the entry mean its owner is gone. */
    private static final int SHARED_LOST_MISSES = 3;
    /** How often the shared watcher re-reads coordination state. */
    private static final long SHARED_POLL_SECONDS = 2;
    /** A store no host has written for this long belongs to an agent that is not coming back. */
    private static final Duration STALE_STORE_AGE = Duration.ofDays(7);

    private final BackgroundProcessManager processManager;
    private final CoordinationStateManager coordinator;
    /** Key: subscriber + '\n' + resolved process id. */
    private final Map<String, Subscription> subscriptions = new ConcurrentHashMap<>();
    /** Consecutive absent-pass counts for subscribed shared processes. */
    private final Map<String, Integer> sharedMisses = new ConcurrentHashMap<>();
    private volatile Notifier notifier;
    private final AtomicLong ids = new AtomicLong();
    private final Object pollerLock = new Object();
    private ScheduledExecutorService sharedPoller;
    private final Object storeLock = new Object();
    /** Where shared subscriptions are kept for the next host of this agent; null when not kept. */
    private volatile Path sharedStore;

    public ProcessNotificationHub(BackgroundProcessManager processManager,
                                  CoordinationStateManager coordinator) {
        this.processManager = processManager;
        this.coordinator = coordinator;
        if (processManager != null) {
            processManager.addExitListener(this::onProcessExit);
            // Shared mirrors reach terminal state through their owners' publications,
            // never through fireExit; the monitor path is what consumes them in a
            // chat surface, and removing the subscription here keeps it from lingering.
            processManager.addMonitorListener((entry, monitor) -> onProcessExit(entry));
        }
    }

    /** Install the host delivery channel (MCP surfaces). */
    public void setNotifier(Notifier notifier) {
        this.notifier = notifier;
    }

    /**
     * Subscribe {@code subscriber} to the process it looked up by {@code requestedId}
     * (a local id, mirror id, {@code session/id}, or OS PID). Returns null when no
     * local or shared-pool process matches. A process that is already terminal is
     * reported back instead of subscribed.
     */
    public Registration subscribe(String requestedId, String subscriber, String message) {
        if (processManager == null || requestedId == null || requestedId.isBlank()) return null;
        BackgroundProcessManager.ProcessEntry entry = resolveEntry(requestedId.trim());
        if (entry == null) return null;
        String resolved = entry.getId();
        String cleanedMessage = message == null ? "" : message.strip();
        if (!entry.isRunning()) {
            return new Registration(new Subscription(nextId(), resolved, requestedId.trim(),
                    subscriber, cleanedMessage, Instant.now(), "", ""),
                    entry.getState().name(), entry.getExitCode());
        }
        if (entry.isVirtual() && entry.getKind() != BackgroundProcessManager.ProcessKind.SHARED) {
            return null;
        }
        String ownerSession = firstNonBlank(entry.getMetadata().get("ownerSessionId"));
        String sharedProcessId = firstNonBlank(entry.getMetadata().get("sharedProcessId"));
        Subscription subscription = new Subscription(nextId(), resolved, requestedId.trim(),
                subscriber, cleanedMessage, Instant.now(), ownerSession, sharedProcessId);
        subscriptions.put(key(subscriber, resolved), subscription);
        BackgroundProcessManager.ProcessMonitor previous = processManager.getMonitor(resolved);
        // Arms the chat wake machinery for local commands and mirrors alike; MCP
        // hosts have no monitor listeners, so this only arms the exit dispatch.
        processManager.monitor(resolved, cleanedMessage);
        // The chat that launched a local process wakes on the owner's published monitor flag,
        // so a subscription taken after an unmonitor, or with new instructions, publishes it.
        if (!subscription.shared() && coordinator != null) {
            coordinator.updateProcessMonitor(resolved, true,
                    cleanedMessage.isEmpty() && previous != null ? previous.message() : cleanedMessage);
        }
        if (subscription.shared()) {
            startSharedPoller();
            saveShared();
        }
        return new Registration(subscription, null, null);
    }

    /**
     * Cancel one subscription by {@code subscriptionId}, or the caller's subscription
     * for {@code processId} (resolved like subscribe).
     *
     * @return the removed subscription, or null when none matched
     */
    public Subscription unsubscribe(String subscriber, String subscriptionId, String processId) {
        if (subscriptionId != null && !subscriptionId.isBlank()) {
            for (Subscription subscription : subscriptions.values()) {
                if (subscription.id().equals(subscriptionId.trim())) {
                    if (subscriptions.remove(key(subscription.subscriber(), subscription.processId())) == null) {
                        return null;
                    }
                    saveShared();
                    return subscription;
                }
            }
            return null;
        }
        if (processId == null || processId.isBlank() || processManager == null) return null;
        String resolved = processId.trim();
        BackgroundProcessManager.ProcessEntry entry = resolveEntry(resolved);
        if (entry != null) resolved = entry.getId();
        Subscription removed = subscriptions.remove(key(subscriber, resolved));
        if (removed == null) removed = subscriptions.remove(key(subscriber, processId.trim()));
        // The hub armed this monitor at subscribe time; leaving it would wake the
        // agent for a subscription it cancelled. A monitor with different
        // instructions belongs to someone else and stays.
        if (removed != null) {
            BackgroundProcessManager.ProcessMonitor monitor = processManager.getMonitor(removed.processId());
            if (monitor != null && monitor.message().equals(removed.message())) {
                processManager.removeMonitor(removed.processId());
            }
            saveShared();
        }
        return removed;
    }

    /** The caller's active subscriptions, oldest first. */
    public List<Subscription> list(String subscriber) {
        List<Subscription> mine = new ArrayList<>();
        for (Subscription subscription : subscriptions.values()) {
            if (subscription.subscriber().equals(subscriber)) mine.add(subscription);
        }
        mine.sort((a, b) -> a.createdAt().compareTo(b.createdAt()));
        return mine;
    }

    public boolean isEmpty() {
        return subscriptions.isEmpty();
    }

    /**
     * Whether a notification from this host reaches the subscribing model. A chat surface wakes
     * through its monitors; an MCP host does only when the chat it serves runs a mailbox bridge.
     * The MCP log notification alone is not shown to a model.
     */
    public boolean reachesAgent() {
        return notifier == null || (coordinator != null && coordinator.wakeBridgeSessionId() != null);
    }

    private BackgroundProcessManager.ProcessEntry resolveEntry(String requestedId) {
        BackgroundProcessManager.ProcessEntry entry = processManager.get(requestedId);
        if (entry != null) return entry;
        ProcessCoordEntry shared = ProcessManagementTool.findSharedProcess(coordinator, requestedId);
        if (shared == null) return null;
        return SharedProcessMirror.projectShared(processManager, shared);
    }

    /** Called on every terminal event the manager publishes: consume matching subscriptions. */
    private void onProcessExit(BackgroundProcessManager.ProcessEntry entry) {
        if (entry == null) return;
        List<Subscription> consumed = removeMatching(entry.getId());
        for (Subscription subscription : consumed) {
            deliver(subscription, notificationFromEntry(subscription, entry));
        }
        if (consumed.stream().anyMatch(Subscription::shared)) saveShared();
        sharedMisses.remove(entry.getId());
        stopSharedPollerWhenIdle();
    }

    private List<Subscription> removeMatching(String processId) {
        List<Subscription> consumed = new ArrayList<>();
        for (Map.Entry<String, Subscription> candidate : subscriptions.entrySet()) {
            if (candidate.getValue().processId().equals(processId)
                    && subscriptions.remove(candidate.getKey(), candidate.getValue())) {
                consumed.add(candidate.getValue());
            }
        }
        return consumed;
    }

    private ProcessNotification notificationFromEntry(Subscription subscription,
                                                      BackgroundProcessManager.ProcessEntry entry) {
        return new ProcessNotification(
                subscription.shared() ? subscription.sharedProcessId : subscription.processId,
                subscription.requestedId(), entry.getState().name(), entry.getExitCode(),
                entry.getDescription(), entry.getCommand(),
                entry.getOutputFile() == null ? "" : entry.getOutputFile().toString(),
                entry.getTerminationReason(),
                ProcessManagementTool.formatDuration(entry.getDuration()), entry.getEndTime(),
                subscription.subscriber(), subscription.message());
    }

    private void deliver(Subscription subscription, ProcessNotification notification) {
        // The chat's own completion wake follows only what was launched for it. A process another
        // session owns reaches the subscribing model through the chat's mailbox bridge instead.
        if (subscription.shared() && coordinator != null) {
            String wake = "[System process completion]\n" + notification.summary()
                    + "\nThis process belongs to another session; read its output before acting on it.";
            // The subscription is already consumed. A chat that is restarting cannot take the
            // wake yet, so the host's outbox keeps it and retries; a host with no chat owes nothing.
            coordinator.wakeOutbox().deliver("process", wake);
        }
        Notifier channel = notifier;
        if (channel == null) return;
        try {
            channel.deliver(notification);
        } catch (RuntimeException ignored) {
            // A failed delivery must not break process cleanup or other subscribers.
        }
    }

    // ── Shared-process watcher ─────────────────────────────────────────────

    private void startSharedPoller() {
        synchronized (pollerLock) {
            if (sharedPoller != null) return;
            sharedPoller = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "process-notify-poll");
                thread.setDaemon(true);
                return thread;
            });
            sharedPoller.scheduleWithFixedDelay(this::pollShared, SHARED_POLL_SECONDS,
                    SHARED_POLL_SECONDS, TimeUnit.SECONDS);
        }
    }

    private void stopSharedPollerWhenIdle() {
        synchronized (pollerLock) {
            if (sharedPoller == null) return;
            if (subscriptions.values().stream().anyMatch(Subscription::shared)) return;
            sharedPoller.shutdownNow();
            sharedPoller = null;
        }
    }

    /** One watcher pass: refresh watched mirror rows, deliver terminal or vanished entries. */
    private void pollShared() {
        try {
            List<Subscription> shared = subscriptions.values().stream()
                    .filter(Subscription::shared).toList();
            if (shared.isEmpty()) {
                stopSharedPollerWhenIdle();
                return;
            }
            List<ProcessCoordEntry> entries;
            try {
                entries = coordinator.snapshotProcesses();
            } catch (RuntimeException failed) {
                return;
            }
            if (entries == null) return;
            for (Subscription subscription : shared) {
                ProcessCoordEntry match = entries.stream()
                        .filter(candidate -> candidate != null
                                && subscription.ownerSession().equals(firstNonBlank(candidate.getSessionId()))
                                && subscription.sharedProcessId().equals(firstNonBlank(candidate.getProcessId())))
                        .findFirst().orElse(null);
                if (match == null) {
                    int misses = sharedMisses.merge(subscription.processId(), 1, Integer::sum);
                    if (misses >= SHARED_LOST_MISSES) {
                        sharedMisses.remove(subscription.processId());
                        subscriptions.remove(key(subscription.subscriber(), subscription.processId()));
                        saveShared();
                        deliver(subscription, new ProcessNotification(
                                subscription.sharedProcessId(), subscription.requestedId(), "KILLED",
                                null, null, null, "", "owning session vanished or process unpublished",
                                null, Instant.now(), subscription.subscriber(), subscription.message()));
                    }
                    continue;
                }
                sharedMisses.remove(subscription.processId());
                if (match.isTerminalState()) {
                    subscriptions.remove(key(subscription.subscriber(), subscription.processId()));
                    saveShared();
                    // Record the real outcome on the local mirror row so later
                    // list/status calls do not resurrect a finished process.
                    processManager.upsertShared(subscription.processId(), match.getCommand(),
                            match.getDescription(), match.getPid(), match.getStartedAt(),
                            mirrorState(match.getState()), match.getExitCode(), match.getEndedAt(),
                            outputPath(match.getOutputFile()), Map.of());
                    deliver(subscription, notificationFromCoordination(subscription, match));
                } else {
                    processManager.upsertShared(subscription.processId(), match.getCommand(),
                            match.getDescription(), match.getPid(), match.getStartedAt(),
                            BackgroundProcessManager.ProcessState.RUNNING, null, null,
                            outputPath(match.getOutputFile()), Map.of());
                }
            }
        } catch (RuntimeException ignored) {
            // The next pass retries; watching must never break the host.
        }
    }

    private ProcessNotification notificationFromCoordination(Subscription subscription,
                                                             ProcessCoordEntry entry) {
        return new ProcessNotification(
                entry.getProcessId() == null || entry.getProcessId().isBlank()
                        ? subscription.sharedProcessId : entry.getProcessId(),
                subscription.requestedId(), normalizeState(entry.getState()), entry.getExitCode(),
                entry.getDescription(), entry.getCommand(),
                firstNonBlank(entry.getOutputFile()), "",
                ProcessManagementTool.formatDuration(entry.getDuration()), entry.getEndedAt(),
                subscription.subscriber(), subscription.message());
    }

    private static String normalizeState(String state) {
        String normalized = state == null ? "" : state.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "COMPLETED" -> "COMPLETED";
            case "RUNNING", "STARTING", "ACTIVE", "" -> "RUNNING";
            default -> normalized;
        };
    }

    /** Mirror a coordination state onto the manager's process states. */
    private static BackgroundProcessManager.ProcessState mirrorState(String state) {
        return switch (normalizeState(state)) {
            case "COMPLETED" -> BackgroundProcessManager.ProcessState.COMPLETED;
            case "KILLED", "LOST" -> BackgroundProcessManager.ProcessState.KILLED;
            default -> BackgroundProcessManager.ProcessState.FAILED;
        };
    }

    private static java.nio.file.Path outputPath(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return java.nio.file.Path.of(raw);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    // ── Shared subscriptions across a host restart ─────────────────────────

    /**
     * Keep this agent's subscriptions to other sessions' processes on disk and take up the ones
     * a previous host of the same agent left behind: a tool host can be restarted under a chat
     * that is still waiting on them. Processes that ended in between are delivered now. A store
     * another live host owns is left alone, and this hub then keeps nothing on disk.
     */
    public void persistSharedFor(String agentSessionId) {
        if (coordinator == null || agentSessionId == null || agentSessionId.isBlank()) return;
        Path file = coordinator.getProjectRoot().resolve(".kompile").resolve("coordination")
                .resolve("notify").resolve(agentSessionId.replaceAll("[^A-Za-z0-9._-]", "_") + ".json");
        JsonNode saved = null;
        try {
            if (Files.isRegularFile(file)) {
                saved = JsonUtils.standardMapper().readTree(file.toFile());
                long owner = saved.path("ownerPid").asLong(0);
                if (owner != ProcessHandle.current().pid()
                        && ProcessHandle.of(owner).map(ProcessHandle::isAlive).orElse(false)) {
                    return;
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            saved = null;
        }
        sweepStaleStores(file);
        sharedStore = file;
        if (saved != null) {
            for (JsonNode subscription : saved.path("subscriptions")) restore(subscription);
            // Wakes a host of the previous version kept in this store move to the outbox.
            for (JsonNode wake : saved.path("owedWakes")) {
                if (wake.isTextual()) coordinator.wakeOutbox().deliver("process", wake.asText());
            }
        }
        saveShared();
    }

    private void restore(JsonNode saved) {
        String owner = saved.path("ownerSession").asText("");
        String processId = saved.path("processId").asText("");
        String subscriber = saved.path("subscriber").asText("");
        String message = saved.path("message").asText("");
        if (owner.isBlank() || processId.isBlank() || subscriber.isBlank()) return;
        String requested = owner + "/" + processId;
        Registration registration = subscribe(requested, subscriber, message);
        if (registration != null && !registration.alreadyTerminal()) return;
        boolean gone = registration == null;
        deliver(new Subscription(nextId(), processId, requested, subscriber, message, Instant.now(),
                        owner, processId),
                new ProcessNotification(processId, requested,
                        gone ? "KILLED" : registration.currentState(),
                        gone ? null : registration.exitCode(), null, null, "",
                        gone ? "owning session vanished or process unpublished"
                                : "it ended while this host was restarting",
                        null, Instant.now(), subscriber, message));
    }

    private void saveShared() {
        Path file = sharedStore;
        if (file == null) return;
        synchronized (storeLock) {
            try {
                // Written even when empty: the owner pid is what keeps a second host of the
                // same agent from adopting subscriptions this one is still serving.
                ObjectNode root = JsonUtils.standardMapper().createObjectNode()
                        .put("ownerPid", ProcessHandle.current().pid());
                ArrayNode rows = root.putArray("subscriptions");
                for (Subscription subscription : subscriptions.values()) {
                    if (!subscription.shared()) continue;
                    rows.addObject().put("ownerSession", subscription.ownerSession())
                            .put("processId", subscription.sharedProcessId())
                            .put("subscriber", subscription.subscriber())
                            .put("message", subscription.message());
                }
                Files.createDirectories(file.getParent());
                Path temp = file.resolveSibling(file.getFileName() + ".tmp");
                JsonUtils.standardMapper().writeValue(temp.toFile(), root);
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException | RuntimeException ignored) {
                // Best effort: the live subscription still delivers from this host.
            }
        }
    }

    private static void sweepStaleStores(Path keep) {
        Path directory = keep.getParent();
        if (!Files.isDirectory(directory)) return;
        Instant cutoff = Instant.now().minus(STALE_STORE_AGE);
        try (DirectoryStream<Path> stores = Files.newDirectoryStream(directory, "*.json")) {
            for (Path store : stores) {
                if (!store.equals(keep) && Files.getLastModifiedTime(store).toInstant().isBefore(cutoff)) {
                    Files.deleteIfExists(store);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Housekeeping only.
        }
    }

    private static String key(String subscriber, String processId) {
        return subscriber + "\n" + processId;
    }

    private String nextId() {
        return String.format("notify-%03d", ids.incrementAndGet());
    }

    private static String firstNonBlank(String value) {
        return value == null ? "" : value.trim();
    }

    @Override
    public void close() {
        synchronized (pollerLock) {
            if (sharedPoller != null) {
                sharedPoller.shutdownNow();
                sharedPoller = null;
            }
        }
        // What is on disk now is for the next host of this agent; an empty store is just removed.
        Path store = sharedStore;
        sharedStore = null;
        if (store != null && subscriptions.values().stream().noneMatch(Subscription::shared)) {
            try {
                Files.deleteIfExists(store);
            } catch (IOException ignored) {
                // Swept later as a stale store.
            }
        }
        subscriptions.clear();
        sharedMisses.clear();
    }
}
