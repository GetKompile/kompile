package ai.kompile.app.services.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bounded, process-local event replay supporting multiple concurrent subscribers (e.g., an active
 * controller plus read-only spectators on other tabs/devices). A socket is a subscriber, not the
 * owner of the run.
 */
final class HarnessReplayBuffer implements KompileCliHarnessClient.HarnessEventSink {
    /** Id of the out-of-band marker that says events were skipped; it never advances a client cursor. */
    static final long RESYNC_ID = 0;
    private static final int MAX_SUBSCRIBERS = 16;
    record Event(long id, String name, JsonNode data, int bytes) { }
    interface Connection {
        void send(Event event) throws IOException;
        void complete();
        default void superseded() { complete(); }
    }
    private final ObjectMapper mapper;
    private final int maxBytes;
    private final int maxEvents;
    private final ArrayDeque<Event> events = new ArrayDeque<>();
    private long sequence;
    private int bytes;
    private boolean terminal;
    // Activity is state, not a delta: a caught-up cursor or an overflow must not hide running work.
    private Event latestActivity;
    private Event evictedEnding;
    private final Map<String, Connection> connections = new LinkedHashMap<>();
    private final long heartbeatMillis;
    private Thread heartbeatThread;
    final long createdAt = System.currentTimeMillis();
    volatile java.util.concurrent.ScheduledFuture<?> expirationTask;

    HarnessReplayBuffer(ObjectMapper mapper) { this(mapper, 4_194_304, 2000); }
    HarnessReplayBuffer(ObjectMapper mapper, int maxBytes, int maxEvents) {
        this(mapper, maxBytes, maxEvents, 15_000);
    }
    HarnessReplayBuffer(ObjectMapper mapper, int maxBytes, int maxEvents, long heartbeatMillis) {
        if (heartbeatMillis <= 0) throw new IllegalArgumentException("Heartbeat interval must be positive");
        this.mapper = mapper; this.maxBytes = maxBytes; this.maxEvents = maxEvents;
        this.heartbeatMillis = heartbeatMillis;
    }
    /** Liveness belongs to each subscriber, not the replay log or the underlying agent run. */
    private void ensureHeartbeatLocked() {
        if (terminal || connections.isEmpty() || (heartbeatThread != null && heartbeatThread.isAlive())) {
            return;
        }
        Thread thread = new Thread(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    Thread.sleep(heartbeatMillis);
                    List<Connection> snapshot;
                    synchronized (this) {
                        if (terminal || connections.isEmpty() || heartbeatThread != Thread.currentThread()) return;
                        snapshot = new ArrayList<>(connections.values());
                    }
                    // A liveness probe must never hold the replay/publish monitor during socket I/O.
                    // It is out of band: a late probe on an already detached socket changes no state.
                    Event beat = new Event(RESYNC_ID, "heartbeat", mapper.createObjectNode(), 0);
                    for (Connection conn : snapshot) {
                        try { conn.send(beat); }
                        catch (IOException | RuntimeException disconnected) { detach(conn); }
                    }
                }
            } catch (InterruptedException detached) {
                Thread.currentThread().interrupt();
            }
        }, "chat-sse-heartbeat");
        thread.setDaemon(true);
        heartbeatThread = thread;
        thread.start();
    }
    private void stopHeartbeatLocked() {
        if (heartbeatThread != null) { heartbeatThread.interrupt(); heartbeatThread = null; }
    }
    @Override public synchronized void send(String name, Object value) throws IOException {
        if (terminal) return;
        JsonNode data = mapper.valueToTree(value);
        Event event = new Event(++sequence, name, data, mapper.writeValueAsBytes(data).length + name.length() + 32);
        if (name.equals("activity")) latestActivity = event.bytes() <= maxBytes ? event : null;
        // A long final answer can evict itself. Its transcript is durable; retain only its ending.
        if (event.bytes() > maxBytes && java.util.Set.of("complete", "error", "cancelled").contains(name))
            evictedEnding = new Event(event.id(), name, mapper.valueToTree(name.equals("error")
                    ? "Run ended while the page was away; reload its saved transcript." : java.util.Map.of()), 0);
        events.addLast(event); bytes += event.bytes();
        while (bytes > maxBytes || events.size() > maxEvents) bytes -= events.removeFirst().bytes();
        deliverAllLocked(event);
    }

    /** Push an out-of-band state event (e.g. control lease transfer) to every attached subscriber. */
    void broadcastOutOfBand(String name, Object value) {
        Event event = new Event(RESYNC_ID, name, mapper.valueToTree(value), 0);
        List<Connection> snapshot;
        synchronized (this) {
            if (connections.isEmpty()) return;
            snapshot = new ArrayList<>(connections.values());
        }
        for (Connection conn : snapshot) {
            try { conn.send(event); }
            catch (IOException | RuntimeException disconnected) { detach(conn); }
        }
    }

    private void deliverAllLocked(Event event) {
        if (connections.isEmpty()) return;
        List<Map.Entry<String, Connection>> snapshot = new ArrayList<>(connections.entrySet());
        for (Map.Entry<String, Connection> entry : snapshot) {
            Connection conn = entry.getValue();
            try { conn.send(event); }
            catch (IOException | RuntimeException disconnected) {
                connections.remove(entry.getKey(), conn);
            }
        }
        if (connections.isEmpty()) stopHeartbeatLocked();
    }

    private boolean deliverToOneLocked(String key, Connection target, Event event) {
        if (connections.get(key) != target) return false;
        try {
            target.send(event);
            return true;
        } catch (IOException | RuntimeException disconnected) {
            connections.remove(key, target);
            if (connections.isEmpty()) stopHeartbeatLocked();
            return false;
        }
    }

    /** Legacy single-client attach (default client key supersedes prior default connection). */
    synchronized void attach(long after, Connection next) {
        attach(after, next, "");
    }

    /**
     * Cursor validation and replay share the publish lock: no gap between replay and live delivery.
     * Reconnecting with the same {@code clientId} supersedes only that client's previous socket;
     * distinct {@code clientId}s coexist as concurrent live subscribers without interrupting one
     * another.
     */
    synchronized void attach(long after, Connection next, String clientId) {
        long requestedAfter = after;
        long oldest = events.isEmpty() ? sequence + 1 : events.getFirst().id();
        if (after < 0 || after > sequence) throw new IllegalArgumentException("Invalid replay cursor");
        String key = clientId == null ? "" : clientId.trim();
        Connection previous = connections.get(key);
        if (previous == null && connections.size() >= MAX_SUBSCRIBERS) {
            var oldestEntry = connections.entrySet().iterator().next();
            Connection evicted = oldestEntry.getValue();
            connections.remove(oldestEntry.getKey());
            if (evicted != null) evicted.complete();
        }
        connections.put(key, next);
        if (previous != null && previous != next) previous.superseded();
        if (after < oldest - 1) {
            after = oldest - 1;
            JsonNode data = mapper.valueToTree(java.util.Map.of("after", after));
            if (!deliverToOneLocked(key, next, new Event(RESYNC_ID, "resync", data, 0))) return;
        }
        for (Event event : events) {
            if (event.id() > after && !deliverToOneLocked(key, next, event)) return;
        }
        if (evictedEnding != null && evictedEnding.id() > requestedAfter) {
            if (!deliverToOneLocked(key, next, new Event(RESYNC_ID, evictedEnding.name(), evictedEnding.data(), 0))) return;
        }
        // Out-of-band state does not advance the replay cursor. Send after deltas so old activity
        // in the window cannot overwrite the current snapshot, including when the cursor is caught up.
        if (!terminal && evictedEnding == null && latestActivity != null) {
            if (!deliverToOneLocked(key, next, new Event(RESYNC_ID, "activity", latestActivity.data(), 0))) return;
        }
        if (terminal && connections.remove(key, next)) {
            next.complete();
            return;
        }
        if (!terminal && connections.get(key) == next) ensureHeartbeatLocked();
    }

    synchronized void detach(Connection expected) {
        if (expected == null) return;
        connections.values().removeIf(conn -> conn == expected);
        if (connections.isEmpty()) stopHeartbeatLocked();
    }

    synchronized int subscriberCount() { return connections.size(); }

    synchronized boolean isTerminal() { return terminal; }

    @Override public synchronized void complete() {
        terminal = true;
        stopHeartbeatLocked();
        List<Connection> done = new ArrayList<>(connections.values());
        connections.clear();
        for (Connection conn : done) {
            conn.complete();
        }
    }
}
