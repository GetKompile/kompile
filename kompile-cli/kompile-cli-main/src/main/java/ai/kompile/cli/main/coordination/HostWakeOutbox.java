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

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Collection;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The wakes a tool host owes the chat it serves. A wake the chat cannot take right now is kept
 * on disk and retried until its mailbox takes it. The host's open resource waits and edit-lock
 * monitors are recorded beside them: they live in this JVM and end with it, so the next host of
 * the same chat tells the chat they were lost instead of leaving its model waiting for a wake
 * that can no longer come.
 *
 * <p>Each host writes only its own store,
 * {@code <project>/.kompile/coordination/wakes/<chat>/<host>.json}. A store whose host is gone is
 * taken over by the next host of that chat. A host that serves no chat keeps nothing.
 */
public final class HostWakeOutbox implements AutoCloseable {

    static final int MAX_OWED = 100;
    /** A wait older than this has expired on its own; its loss is not worth a wake. */
    static final Duration ADOPTION_AGE = Duration.ofHours(24);
    static final Duration STALE_STORE_AGE = Duration.ofDays(7);
    private static final long RETRY_SECONDS = 2;
    private static final ObjectMapper JSON = JsonUtils.standardMapper();

    /** One wake: the kind its mail carries ({@code wake.<kind>}) and the text the model reads. */
    public record Wake(String kind, String message) { }

    private final CoordinationStateManager coordinator;
    private final List<Wake> owed = new ArrayList<>();
    private List<Wake> open = List.of();
    private volatile Supplier<List<Wake>> openSource;
    private volatile ScheduledExecutorService timer;
    private volatile boolean closed;

    HostWakeOutbox(CoordinationStateManager coordinator) {
        this.coordinator = coordinator;
    }

    /**
     * Hand a wake to the chat now, or keep it until the chat can take it. Earlier owed wakes go
     * first, so the chat reads them in the order they were raised.
     *
     * @return false when it was neither sent nor kept: this host serves no chat, or already
     *         owes {@value #MAX_OWED} wakes
     */
    public synchronized boolean deliver(String kind, String message) {
        if (closed || message == null || message.isBlank()) return false;
        flush();
        if (owed.isEmpty() && send(kind, message)) return true;
        if (!coordinator.servesChat() || owed.size() >= MAX_OWED) return false;
        owed.add(new Wake(kind, message));
        save();
        startTimer();
        return true;
    }

    /**
     * Take over what earlier hosts of the same chat left behind: the wakes they could not send,
     * and a wake for each wait that ended with them. A store whose host is still running is
     * left to it.
     */
    public synchronized void adopt() {
        Path directory = directory();
        if (closed || directory == null) return;
        sweepStaleStores(directory.getParent());
        if (!Files.isDirectory(directory)) return;
        Path own = directory.resolve(storeName());
        long self = ProcessHandle.current().pid();
        try (DirectoryStream<Path> stores = Files.newDirectoryStream(directory, "*.json")) {
            for (Path store : stores) {
                if (store.equals(own)) continue;
                try {
                    JsonNode saved = JSON.readTree(store.toFile());
                    long owner = saved.path("ownerPid").asLong(0);
                    if (owner != self && ProcessHandle.of(owner).map(ProcessHandle::isAlive).orElse(false)) {
                        continue;
                    }
                    if (Files.getLastModifiedTime(store).toInstant().isAfter(Instant.now().minus(ADOPTION_AGE))) {
                        for (String field : List.of("owed", "open")) {
                            for (JsonNode wake : saved.path(field)) {
                                String message = wake.path("message").asText("");
                                if (!message.isBlank() && owed.size() < MAX_OWED) {
                                    owed.add(new Wake(wake.path("kind").asText("process"), message));
                                }
                            }
                        }
                    }
                    Files.deleteIfExists(store);
                } catch (IOException | RuntimeException unreadable) {
                    // Left for the stale sweep: a half-written store is not evidence of anything.
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Nothing adopted; the stores stay for the next host.
        }
        if (!owed.isEmpty()) {
            save();
            flush();
            startTimer();
        }
    }

    /**
     * Name the waits that end with this host. The source is read on the outbox's own thread and
     * whenever {@link #refreshSoon()} is called; it must not block.
     */
    public void trackOpen(Supplier<List<Wake>> source) {
        openSource = source;
        startTimer();
        tick();
    }

    /** Re-read the open waits shortly, without blocking the caller. */
    public void refreshSoon() {
        ScheduledExecutorService running = timer;
        if (running == null || closed) return;
        try {
            running.execute(this::tick);
        } catch (RejectedExecutionException shuttingDown) {
            // The store keeps what it had: that is what the next host should see.
        }
    }

    /** The waits of these tool sessions that are still open, as the wake their loss calls for. */
    public static List<Wake> openWaits(CoordinationStateManager coordinator, Collection<String> sessions) {
        List<Wake> open = new ArrayList<>();
        for (String session : sessions) {
            for (ActivityWaitRegistry.Snapshot wait : coordinator.activityWaits().list(session)) {
                if (wait.state() == ActivityWaitRegistry.State.WAITING) {
                    open.add(new Wake("resource", wait.lostNotification()));
                }
            }
            for (EditLockMonitorRegistry.Snapshot monitor : coordinator.editLockMonitors().list(session)) {
                if (monitor.state() == EditLockMonitorRegistry.State.WAITING) {
                    open.add(new Wake("edit-lock", monitor.lostNotification()));
                }
            }
        }
        return open;
    }

    /** One pass: retry what is owed and record the waits open now. */
    private void tick() {
        try {
            // Read before taking this lock: the registries call deliver() under their own.
            Supplier<List<Wake>> source = openSource;
            List<Wake> current = source == null ? null : List.copyOf(source.get());
            synchronized (this) {
                if (closed) return;
                flush();
                if (current != null && !current.equals(open)) {
                    open = current;
                    save();
                }
            }
        } catch (RuntimeException ignored) {
            // The next pass retries; the outbox must never break its host.
        }
    }

    private void flush() {
        boolean sent = false;
        while (!owed.isEmpty() && send(owed.get(0).kind(), owed.get(0).message())) {
            owed.remove(0);
            sent = true;
        }
        if (sent) save();
    }

    private boolean send(String kind, String message) {
        try {
            return coordinator.sendWake(kind, message);
        } catch (RuntimeException failed) {
            return false;
        }
    }

    private void startTimer() {
        if (timer != null || closed) return;
        synchronized (this) {
            if (timer != null || closed) return;
            ScheduledExecutorService created = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "coord-host-wake-outbox");
                thread.setDaemon(true);
                return thread;
            });
            created.scheduleWithFixedDelay(this::tick, RETRY_SECONDS, RETRY_SECONDS, TimeUnit.SECONDS);
            timer = created;
        }
    }

    private Path directory() {
        String chat = coordinator.servedChatSessionId();
        if (chat == null) return null;
        return coordinator.getProjectRoot().resolve(".kompile").resolve("coordination")
                .resolve("wakes").resolve(chat.replaceAll("[^A-Za-z0-9._-]", "_"));
    }

    private String storeName() {
        return coordinator.getSessionId().replaceAll("[^A-Za-z0-9._-]", "_") + ".json";
    }

    private void save() {
        Path directory = directory();
        if (directory == null) return;
        Path store = directory.resolve(storeName());
        try {
            if (owed.isEmpty() && open.isEmpty()) {
                Files.deleteIfExists(store);
                return;
            }
            ObjectNode root = JSON.createObjectNode().put("ownerPid", ProcessHandle.current().pid());
            write(root.putArray("owed"), owed);
            write(root.putArray("open"), open);
            Files.createDirectories(directory);
            Path temp = store.resolveSibling(store.getFileName() + ".tmp");
            JSON.writeValue(temp.toFile(), root);
            Files.move(temp, store, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException ignored) {
            // Still held in memory and retried from here; only a later host would miss it.
        }
    }

    private static void write(ArrayNode rows, List<Wake> wakes) {
        for (Wake wake : wakes) rows.addObject().put("kind", wake.kind()).put("message", wake.message());
    }

    /** Stores no host came back for: every chat's, since a chat that never returns adopts nothing. */
    private static void sweepStaleStores(Path root) {
        if (root == null || !Files.isDirectory(root)) return;
        Instant cutoff = Instant.now().minus(STALE_STORE_AGE);
        try (DirectoryStream<Path> chats = Files.newDirectoryStream(root)) {
            for (Path chat : chats) {
                if (!Files.isDirectory(chat)) continue;
                boolean empty = true;
                try (DirectoryStream<Path> stores = Files.newDirectoryStream(chat)) {
                    for (Path store : stores) {
                        if (Files.getLastModifiedTime(store).toInstant().isBefore(cutoff)) {
                            Files.deleteIfExists(store);
                        } else {
                            empty = false;
                        }
                    }
                }
                if (empty) Files.deleteIfExists(chat);
            }
        } catch (IOException | RuntimeException ignored) {
            // Housekeeping only.
        }
    }

    /** Stops retrying. What is on disk stays there for the next host of this chat. */
    @Override
    public void close() {
        closed = true;
        ScheduledExecutorService running = timer;
        if (running != null) running.shutdownNow();
    }
}
