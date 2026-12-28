/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.registry.KompileHomeIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Maintains continuous bilateral peer connectivity across server shutdowns and restarts.
 *
 * <p>When a peer listener is active, an attached {@code PeerReconnector} watches all paired
 * outbound TLS peers in {@link SyncPeerStore}:</p>
 * <ul>
 *   <li>On startup, immediately announces and verifies connectivity with every paired peer.</li>
 *   <li>While connected, runs a lightweight periodic {@code status} heartbeat to detect peer
 *       server shutdowns quickly.</li>
 *   <li>When a peer becomes unreachable (e.g., its server shut down or restarted), switches that
 *       peer to bounded exponential backoff ({@code 2s -> 4s -> 8s -> 15s -> 30s}) and
 *       automatically re-sends bilateral {@code register_peer} as soon as it comes back online.</li>
 *   <li>When a non-loopback peer's stored address is unreachable and LAN discovery is enabled,
 *       attempts cryptographically pinned LAN rediscovery (matching the peer's existing SHA-256
 *       certificate fingerprint and authenticating with the existing token before updating
 *       {@code address} in {@link SyncPeerStore}).</li>
 * </ul>
 */
public final class PeerReconnector implements AutoCloseable {

    static final long DEFAULT_TICK_INTERVAL_MS = 2_000L;
    static final long DEFAULT_INITIAL_RETRY_DELAY_MS = 2_000L;
    static final long DEFAULT_MAX_RETRY_DELAY_MS = 30_000L;
    static final long DEFAULT_HEARTBEAT_INTERVAL_MS = 30_000L;
    static final long DEFAULT_LAN_REDISCOVERY_COOLDOWN_MS = 15_000L;
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 3_000;
    static final int DEFAULT_READ_TIMEOUT_MS = 5_000;
    private static final int LAN_SCAN_TIMEOUT_MS = 700;

    private static final ConcurrentHashMap<String, Long> CLIENT_REDISCOVERY_LAST_MS = new ConcurrentHashMap<>();

    private final Path home;
    private final SyncPeerStore store;
    private final BooleanSupplier activeCheck;
    private final Supplier<ObjectNode> registrationSupplier;
    private final boolean allowLanRediscovery;
    private final int discoveryPort;
    private final long tickIntervalMs;
    private final long initialRetryDelayMs;
    private final long maxRetryDelayMs;
    private final long heartbeatIntervalMs;
    private final long lanRediscoveryCooldownMs;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;

    private final Map<String, PeerLinkState> states = new ConcurrentHashMap<>();
    private final AtomicLong lastLanScanAtMs = new AtomicLong(0L);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean tickRunning = new AtomicBoolean(false);
    private final ScheduledExecutorService scheduler;

    public PeerReconnector(Path home,
                           BooleanSupplier activeCheck,
                           Supplier<ObjectNode> registrationSupplier,
                           boolean allowLanRediscovery,
                           int discoveryPort) {
        this(home, activeCheck, registrationSupplier, allowLanRediscovery, discoveryPort,
                DEFAULT_TICK_INTERVAL_MS, DEFAULT_INITIAL_RETRY_DELAY_MS, DEFAULT_MAX_RETRY_DELAY_MS,
                DEFAULT_HEARTBEAT_INTERVAL_MS, DEFAULT_LAN_REDISCOVERY_COOLDOWN_MS,
                DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS);
    }

    PeerReconnector(Path home,
                    BooleanSupplier activeCheck,
                    Supplier<ObjectNode> registrationSupplier,
                    boolean allowLanRediscovery,
                    int discoveryPort,
                    long tickIntervalMs,
                    long initialRetryDelayMs,
                    long maxRetryDelayMs,
                    long heartbeatIntervalMs,
                    long lanRediscoveryCooldownMs,
                    int connectTimeoutMs,
                    int readTimeoutMs) {
        this.home = KompileHomeIdentity.canonicalize(home);
        this.store = new SyncPeerStore(this.home);
        this.activeCheck = activeCheck != null ? activeCheck : () -> true;
        this.registrationSupplier = registrationSupplier;
        this.allowLanRediscovery = allowLanRediscovery;
        this.discoveryPort = discoveryPort > 0 ? discoveryPort : PeerDiscovery.DEFAULT_UDP_PORT;
        this.tickIntervalMs = Math.max(50L, tickIntervalMs);
        this.initialRetryDelayMs = Math.max(50L, initialRetryDelayMs);
        this.maxRetryDelayMs = Math.max(this.initialRetryDelayMs, maxRetryDelayMs);
        this.heartbeatIntervalMs = Math.max(100L, heartbeatIntervalMs);
        this.lanRediscoveryCooldownMs = Math.max(500L, lanRediscoveryCooldownMs);
        this.connectTimeoutMs = Math.max(500, connectTimeoutMs);
        this.readTimeoutMs = Math.max(1_000, readTimeoutMs);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "peer-reconnector");
            t.setDaemon(true);
            return t;
        });
        // Run first pass immediately, then tick at tickIntervalMs.
        this.scheduler.scheduleWithFixedDelay(this::runTickSafe, 0L, this.tickIntervalMs, TimeUnit.MILLISECONDS);
    }

    /** Schedules an immediate reconciliation check for all peers (resets retry timers). */
    public void triggerImmediatePass() {
        if (closed.get()) return;
        for (PeerLinkState state : states.values()) {
            state.nextAttemptAtMs = 0L;
        }
        try {
            scheduler.execute(this::runTickSafe);
        } catch (RuntimeException ignored) {
            // Scheduler already shut down.
        }
    }

    /** Returns a non-blocking JSON snapshot of current peer link states for status surfaces. */
    public ObjectNode snapshot() {
        ObjectNode out = SyncProtocol.mapper().createObjectNode();
        out.put("running", !closed.get() && activeCheck.getAsBoolean());
        out.put("allowLanRediscovery", allowLanRediscovery);
        int connectedCount = 0;
        int reconnectingCount = 0;
        ArrayNode arr = out.putArray("peers");
        List<String> sortedNames = new ArrayList<>(states.keySet());
        sortedNames.sort(String::compareTo);
        for (String name : sortedNames) {
            PeerLinkState st = states.get(name);
            if (st == null) continue;
            if (st.connected) connectedCount++;
            else reconnectingCount++;
            ObjectNode item = arr.addObject();
            item.put("peer", name);
            item.put("state", st.connected ? "connected" : (st.everConnected ? "reconnecting" : "connecting"));
            item.put("connected", st.connected);
            item.put("consecutiveFailures", st.consecutiveFailures);
            item.put("reconnectCount", st.reconnectCount);
            if (st.address != null && !st.address.isBlank()) item.put("address", st.address);
            if (st.lastConnectedAt != null) item.put("lastConnectedAt", st.lastConnectedAt.toString());
            if (st.lastAttemptAt != null) item.put("lastAttemptAt", st.lastAttemptAt.toString());
            if (st.lastError != null && !st.lastError.isBlank()) item.put("lastError", st.lastError);
            if (st.addressUpdated) item.put("addressUpdated", true);
        }
        out.put("connectedCount", connectedCount);
        out.put("reconnectingCount", reconnectingCount);
        return out;
    }

    /** Package-private hook for tests to inspect whether a named peer is currently marked connected. */
    boolean isPeerConnected(String peerName) {
        PeerLinkState st = states.get(peerName);
        return st != null && st.connected;
    }

    /** Package-private hook for tests to inspect how many times a peer has reconnected after a disconnect. */
    int reconnectCount(String peerName) {
        PeerLinkState st = states.get(peerName);
        return st != null ? st.reconnectCount : 0;
    }

    private void runTickSafe() {
        if (closed.get() || !activeCheck.getAsBoolean()) return;
        if (!tickRunning.compareAndSet(false, true)) return;
        try {
            reconcileDuePeers();
        } catch (Exception ignored) {
            // Never allow scheduled background executor to die.
        } finally {
            tickRunning.set(false);
        }
    }

    private void reconcileDuePeers() throws IOException {
        List<String> peerNames = store.listPeers();
        Set<String> present = Set.copyOf(peerNames);
        states.keySet().removeIf(name -> !present.contains(name));

        long now = System.currentTimeMillis();
        for (String peerName : peerNames) {
            if (closed.get() || !activeCheck.getAsBoolean()) return;
            Optional<ObjectNode> recOpt = store.loadPeer(peerName);
            if (recOpt.isEmpty()) continue;
            ObjectNode rec = recOpt.get();
            if (!isOutboundTlsPeer(home, rec)) {
                states.remove(peerName);
                continue;
            }
            PeerLinkState state = states.computeIfAbsent(peerName, k -> new PeerLinkState());
            String storedAddress = rec.path("address").asText("");
            if (state.address != null && !state.address.equals(storedAddress)) {
                // Peer address changed on disk (e.g. via inbound register_peer) — try immediately.
                state.address = storedAddress;
                state.nextAttemptAtMs = 0L;
                state.needsBilateralRefresh = true;
            }
            if (now < state.nextAttemptAtMs) {
                continue;
            }

            boolean allowScan = allowLanRediscovery && !isLoopbackTlsAddress(storedAddress)
                    && (now - lastLanScanAtMs.get() >= lanRediscoveryCooldownMs);
            ReconnectOutcome outcome = attemptPeerReconnect(
                    home, store, peerName, rec, registrationSupplier,
                    state.needsBilateralRefresh || !state.connected,
                    allowScan, discoveryPort, connectTimeoutMs, readTimeoutMs, lastLanScanAtMs);

            long afterNow = System.currentTimeMillis();
            state.lastAttemptAt = Instant.ofEpochMilli(afterNow);
            state.address = outcome.address() != null ? outcome.address() : storedAddress;
            state.addressUpdated = outcome.addressUpdated();
            if (outcome.connected()) {
                boolean wasDisconnected = !state.connected;
                if (wasDisconnected && state.everConnected) {
                    state.reconnectCount++;
                }
                state.connected = true;
                state.everConnected = true;
                state.consecutiveFailures = 0;
                state.lastConnectedAt = state.lastAttemptAt;
                state.lastError = null;
                state.needsBilateralRefresh = false;
                state.nextAttemptAtMs = afterNow + heartbeatIntervalMs;
            } else {
                state.connected = false;
                state.needsBilateralRefresh = true;
                state.consecutiveFailures++;
                state.lastError = outcome.error();
                int shift = Math.min(Math.max(0, state.consecutiveFailures - 1), 4);
                long backoff = Math.min(initialRetryDelayMs << shift, maxRetryDelayMs);
                state.nextAttemptAtMs = afterNow + backoff;
            }
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            scheduler.shutdownNow();
        }
    }

    // ── Static one-shot reconnect & self-healing helpers ─────────────────────────────────────────

    /**
     * Reconnects one named peer or all paired outbound TLS peers (in parallel), sending
     * {@code status} and optional bilateral {@code register_peer}, updating {@code lastSeenAt},
     * and optionally self-healing stale LAN addresses whose pinned fingerprint matches.
     */
    public static ObjectNode reconnectAll(Path kompileHome,
                                          String singlePeerName,
                                          Supplier<ObjectNode> registrationSupplier,
                                          boolean allowLanRediscovery,
                                          int discoveryPort,
                                          int connectTimeoutMs) throws IOException {
        Path home = KompileHomeIdentity.canonicalize(kompileHome);
        SyncPeerStore store = new SyncPeerStore(home);
        List<String> targetNames = new ArrayList<>();
        if (singlePeerName != null && !singlePeerName.isBlank()) {
            String trimmed = singlePeerName.trim();
            if (store.loadPeer(trimmed).isEmpty()) {
                throw new IOException("Unknown peer: " + trimmed);
            }
            targetNames.add(trimmed);
        } else {
            targetNames.addAll(store.listPeers());
        }

        Map<String, ObjectNode> targets = new LinkedHashMap<>();
        for (String name : targetNames) {
            store.loadPeer(name).ifPresent(rec -> {
                if (isOutboundTlsPeer(home, rec)) {
                    targets.put(name, rec);
                }
            });
        }

        int effTimeout = connectTimeoutMs > 0 ? Math.min(connectTimeoutMs, 15_000) : DEFAULT_CONNECT_TIMEOUT_MS;
        int effReadTimeout = Math.max(effTimeout + 2_000, DEFAULT_READ_TIMEOUT_MS);
        int effDiscoveryPort = discoveryPort > 0 ? discoveryPort : PeerDiscovery.DEFAULT_UDP_PORT;
        AtomicLong sharedLanScan = new AtomicLong(0L);

        List<ReconnectOutcome> outcomes = new ArrayList<>(targets.size());
        if (targets.size() <= 1) {
            for (Map.Entry<String, ObjectNode> entry : targets.entrySet()) {
                outcomes.add(attemptPeerReconnect(
                        home, store, entry.getKey(), entry.getValue(), registrationSupplier,
                        true, allowLanRediscovery && !isLoopbackTlsAddress(entry.getValue().path("address").asText("")),
                        effDiscoveryPort, effTimeout, effReadTimeout, sharedLanScan));
            }
        } else {
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(targets.size(), 6), r -> {
                Thread t = new Thread(r, "peer-reconnect-once");
                t.setDaemon(true);
                return t;
            });
            try {
                List<Future<ReconnectOutcome>> futures = new ArrayList<>(targets.size());
                for (Map.Entry<String, ObjectNode> entry : targets.entrySet()) {
                    final String pName = entry.getKey();
                    final ObjectNode rec = entry.getValue();
                    futures.add(pool.submit(() -> attemptPeerReconnect(
                            home, store, pName, rec, registrationSupplier,
                            true, allowLanRediscovery && !isLoopbackTlsAddress(rec.path("address").asText("")),
                            effDiscoveryPort, effTimeout, effReadTimeout, sharedLanScan)));
                }
                for (Future<ReconnectOutcome> f : futures) {
                    try {
                        outcomes.add(f.get(effTimeout + effReadTimeout + 3_000L, TimeUnit.MILLISECONDS));
                    } catch (Exception e) {
                        outcomes.add(new ReconnectOutcome("unknown", "", false, false, false, safeError(e)));
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        ObjectNode out = SyncProtocol.mapper().createObjectNode();
        out.put("ok", true);
        int connected = 0;
        int failed = 0;
        int updatedAddresses = 0;
        ArrayNode arr = out.putArray("peers");
        for (ReconnectOutcome o : outcomes) {
            if (o.connected()) connected++;
            else failed++;
            if (o.addressUpdated()) updatedAddresses++;
            ObjectNode item = arr.addObject();
            item.put("peer", o.peerName());
            item.put("address", o.address() != null ? o.address() : "");
            item.put("connected", o.connected());
            item.put("reciprocalRegistered", o.reciprocalRegistered());
            if (o.addressUpdated()) item.put("addressUpdated", true);
            if (!o.connected() && o.error() != null && !o.error().isBlank()) {
                item.put("error", o.error());
            }
        }
        out.put("attempted", outcomes.size());
        out.put("connected", connected);
        out.put("failed", failed);
        out.put("updatedAddresses", updatedAddresses);
        return out;
    }

    /**
     * Opens a pinned TLS {@link PeerConnection} to a registered peer with fast connect-refused
     * retry and optional pinned LAN address self-healing when the peer restarted on a new IP/port.
     */
    public static PeerConnection openPeerWithReconnect(Path kompileHome,
                                                       String peerName,
                                                       int connectTimeoutMs,
                                                       int readTimeoutMs,
                                                       int connectRetries,
                                                       boolean allowLanRediscovery) throws IOException {
        Path home = KompileHomeIdentity.canonicalize(kompileHome);
        SyncPeerStore store = new SyncPeerStore(home);
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (peer.path("inboundOnly").asBoolean(false) || !peer.path("address").asText("").startsWith("tls://")) {
            throw new IOException("Peer '" + peerName
                    + "' connected inbound without an active TLS listener. Start a peer listener on that host to enable outbound calls to it.");
        }
        String address = peer.path("address").asText("").trim();
        String fingerprint = peer.path("fingerprint").asText("").trim();
        String tokenFile = peer.path("tokenFile").asText("").trim();
        if (address.isBlank() || fingerprint.isBlank() || tokenFile.isBlank()) {
            throw new IOException("Peer '" + peerName + "' is missing TLS address, fingerprint, or tokenFile.");
        }
        String token = PeerTls.readSecret(Path.of(tokenFile));
        PeerConnection primary = new PeerConnection(address, fingerprint, token)
                .withTimeouts(connectTimeoutMs, readTimeoutMs)
                .withConnectRetries(connectRetries, 200L);
        if (!allowLanRediscovery || isLoopbackTlsAddress(address)) {
            return primary;
        }
        try {
            primary.reconnect();
            return primary;
        } catch (IOException primaryErr) {
            primary.close();
            if (!isAddressReachabilityFailure(primaryErr)) {
                throw primaryErr;
            }
            long now = System.currentTimeMillis();
            String cacheKey = home + "|" + peerName;
            Long prev = CLIENT_REDISCOVERY_LAST_MS.get(cacheKey);
            if (prev != null && (now - prev) < DEFAULT_LAN_REDISCOVERY_COOLDOWN_MS) {
                throw primaryErr;
            }
            CLIENT_REDISCOVERY_LAST_MS.put(cacheKey, now);
            String rediscovered = rediscoverPinnedPeerAddress(home, peer, PeerDiscovery.DEFAULT_UDP_PORT);
            if (rediscovered == null || rediscovered.equals(address)) {
                throw primaryErr;
            }
            PeerConnection healed = new PeerConnection(rediscovered, fingerprint, token)
                    .withTimeouts(connectTimeoutMs, readTimeoutMs);
            try {
                healed.reconnect();
                updateStoredPeerAddress(store, peerName, rediscovered);
                return healed;
            } catch (IOException healErr) {
                healed.close();
                primaryErr.addSuppressed(healErr);
                throw primaryErr;
            }
        }
    }

    private static ReconnectOutcome attemptPeerReconnect(Path home,
                                                         SyncPeerStore store,
                                                         String peerName,
                                                         ObjectNode rec,
                                                         Supplier<ObjectNode> registrationSupplier,
                                                         boolean sendReciprocal,
                                                         boolean allowLanRediscovery,
                                                         int discoveryPort,
                                                         int connectTimeoutMs,
                                                         int readTimeoutMs,
                                                         AtomicLong lastLanScanAtMs) {
        String address = rec.path("address").asText("").trim();
        String fingerprint = rec.path("fingerprint").asText("").trim();
        String tokenPath = rec.path("tokenFile").asText("").trim();
        if (!address.startsWith("tls://") || fingerprint.isBlank() || tokenPath.isBlank()) {
            return new ReconnectOutcome(peerName, address, false, false, false, "Missing TLS pairing fields.");
        }
        String token;
        try {
            token = PeerTls.readSecret(Path.of(tokenPath));
        } catch (IOException e) {
            return new ReconnectOutcome(peerName, address, false, false, false, "Token unreadable: " + safeError(e));
        }

        boolean addressUpdated = false;
        String activeAddress = address;
        PeerConnection conn = new PeerConnection(activeAddress, fingerprint, token)
                .withTimeouts(connectTimeoutMs, readTimeoutMs);
        try {
            try {
                conn.reconnect();
            } catch (IOException firstErr) {
                conn.close();
                if (allowLanRediscovery && isAddressReachabilityFailure(firstErr)) {
                    lastLanScanAtMs.set(System.currentTimeMillis());
                    String rediscovered = rediscoverPinnedPeerAddress(home, rec, discoveryPort);
                    if (rediscovered != null && !rediscovered.equals(address)) {
                        PeerConnection healed = new PeerConnection(rediscovered, fingerprint, token)
                                .withTimeouts(connectTimeoutMs, readTimeoutMs);
                        try {
                            healed.reconnect();
                            conn = healed;
                            activeAddress = rediscovered;
                            addressUpdated = true;
                            updateStoredPeerAddress(store, peerName, rediscovered);
                        } catch (IOException healErr) {
                            healed.close();
                            throw firstErr;
                        }
                    } else {
                        throw firstErr;
                    }
                } else {
                    throw firstErr;
                }
            }

            try (PeerConnection live = conn) {
                JsonNode statusResp = live.request(SyncProtocol.request(1, "status"));
                if (statusResp == null || !statusResp.path("ok").asBoolean(false)) {
                    String err = statusResp != null ? statusResp.path("error").asText("Status rejected.") : "Empty status response.";
                    return new ReconnectOutcome(peerName, activeAddress, false, false, addressUpdated, err);
                }
                String remoteHomeId = statusResp.path("homeId").asText("");
                PeerIdentityGuard.Validation validation = PeerIdentityGuard.evaluateRemotePeer(home, fingerprint, remoteHomeId);
                if (!validation.valid()) {
                    return new ReconnectOutcome(peerName, activeAddress, false, false, addressUpdated,
                            validation.reason() != null ? validation.reason() : "Peer identity rejected.");
                }
                refreshPeerLastSeenAndMetadata(store, peerName, activeAddress, statusResp);

                boolean reciprocalOk = false;
                if (sendReciprocal && registrationSupplier != null) {
                    try {
                        ObjectNode regReq = registrationSupplier.get();
                        if (regReq != null) {
                            JsonNode regResp = live.request(regReq);
                            reciprocalOk = regResp != null && regResp.path("ok").asBoolean(false)
                                    && regResp.path("registered").asBoolean(false);
                        }
                    } catch (Exception ignored) {
                        // Status succeeded; reciprocal registration is best-effort for older peers.
                    }
                }
                return new ReconnectOutcome(peerName, activeAddress, true, reciprocalOk, addressUpdated, null);
            }
        } catch (Exception e) {
            conn.close();
            return new ReconnectOutcome(peerName, activeAddress, false, false, addressUpdated, safeError(e));
        }
    }

    /**
     * Scans LAN UDP beacons for a peer matching the already-pinned {@code fingerprint}
     * (and {@code remoteHomeId} when stored). The returned candidate address MUST still
     * pass pinned TLS handshake + token auth before being persisted.
     */
    static String rediscoverPinnedPeerAddress(Path home, ObjectNode storedPeer, int discoveryPort) {
        String expectedFp = storedPeer.path("fingerprint").asText("").trim().toLowerCase(Locale.ROOT);
        String expectedHomeId = storedPeer.path("remoteHomeId").asText("").trim();
        if (expectedFp.isBlank()) {
            return null;
        }
        try {
            List<ObjectNode> found = PeerDiscovery.scan(home, discoveryPort, LAN_SCAN_TIMEOUT_MS);
            for (ObjectNode candidate : found) {
                String candFp = candidate.path("fingerprint").asText("").trim().toLowerCase(Locale.ROOT);
                if (!expectedFp.equals(candFp)) {
                    continue;
                }
                String candHomeId = candidate.path("homeId").asText("").trim();
                if (!expectedHomeId.isEmpty() && !candHomeId.isEmpty() && !expectedHomeId.equals(candHomeId)) {
                    continue;
                }
                String candAddress = candidate.path("address").asText("").trim();
                if (candAddress.startsWith("tls://")) {
                    return candAddress;
                }
            }
        } catch (IOException ignored) {
            // LAN discovery unavailable on this host/network.
        }
        return null;
    }

    private static void updateStoredPeerAddress(SyncPeerStore store, String peerName, String newAddress) {
        try {
            Optional<ObjectNode> currentOpt = store.loadPeer(peerName);
            if (currentOpt.isEmpty()) return;
            ObjectNode updated = currentOpt.get().deepCopy();
            updated.put("address", newAddress);
            updated.put("lastSeenAt", Instant.now().toString());
            store.savePeer(peerName, updated);
        } catch (IOException ignored) {
            // Best-effort persistence.
        }
    }

    private static void refreshPeerLastSeenAndMetadata(SyncPeerStore store,
                                                       String peerName,
                                                       String activeAddress,
                                                       JsonNode statusResp) {
        try {
            Optional<ObjectNode> currentOpt = store.loadPeer(peerName);
            if (currentOpt.isEmpty()) return;
            ObjectNode updated = currentOpt.get().deepCopy();
            updated.put("address", activeAddress);
            updated.put("lastSeenAt", Instant.now().toString());
            String remoteHomeId = statusResp.path("homeId").asText("").trim();
            if (!remoteHomeId.isEmpty()) updated.put("remoteHomeId", remoteHomeId);
            String remoteHostname = statusResp.path("hostname").asText("").trim();
            if (!remoteHostname.isEmpty()) updated.put("remoteHostname", remoteHostname);
            PeerService.recordRemoteBackendMetadata(updated, statusResp);
            store.savePeer(peerName, updated);
        } catch (IOException ignored) {
            // Non-fatal metadata refresh.
        }
    }

    static boolean isOutboundTlsPeer(Path home, ObjectNode rec) {
        if (rec == null) return false;
        if (rec.path("inboundOnly").asBoolean(false)) return false;
        if (PeerIdentityGuard.isSelfPeer(home, rec)) return false;
        String addr = rec.path("address").asText("");
        String fp = rec.path("fingerprint").asText("");
        String tokenFile = rec.path("tokenFile").asText("");
        return addr.startsWith("tls://") && !fp.isBlank() && !tokenFile.isBlank();
    }

    static boolean isLoopbackTlsAddress(String address) {
        if (address == null || address.isBlank()) return false;
        try {
            URI uri = URI.create(address.trim());
            String host = uri.getHost();
            if (host == null) return false;
            String clean = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
            return "127.0.0.1".equals(clean) || "::1".equals(clean)
                    || "0:0:0:0:0:0:0:1".equals(clean) || "localhost".equalsIgnoreCase(clean);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean isAddressReachabilityFailure(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof ConnectException
                    || cur instanceof NoRouteToHostException
                    || cur instanceof UnknownHostException
                    || cur instanceof SocketException) {
                return true;
            }
        }
        return false;
    }

    private static String safeError(Throwable t) {
        if (t == null) return "unreachable";
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String msg = root.getMessage();
        return (msg == null || msg.isBlank()) ? root.getClass().getSimpleName() : msg;
    }

    private static final class PeerLinkState {
        volatile boolean connected;
        volatile boolean everConnected;
        volatile boolean needsBilateralRefresh = true;
        volatile boolean addressUpdated;
        volatile int consecutiveFailures;
        volatile int reconnectCount;
        volatile long nextAttemptAtMs;
        volatile String address;
        volatile Instant lastConnectedAt;
        volatile Instant lastAttemptAt;
        volatile String lastError;
    }

    record ReconnectOutcome(
            String peerName,
            String address,
            boolean connected,
            boolean reciprocalRegistered,
            boolean addressUpdated,
            String error) { }
}
