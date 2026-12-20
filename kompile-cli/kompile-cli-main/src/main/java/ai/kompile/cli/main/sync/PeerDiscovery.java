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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Trusted-LAN UDP peer discovery (beacon broadcaster + probe scanner).
 *
 * <p>Broadcast beacons advertise only non-secret peer metadata ({@code hostname},
 * {@code homeId}, {@code fingerprint}, TLS {@code port}, exposed {@code components},
 * and {@code allowAutoPair}). Connection tokens are NEVER sent in cleartext UDP —
 * clients pull tokens over encrypted TLS ({@code op=discover}) when pairing.</p>
 */
public final class PeerDiscovery {

    public static final int DEFAULT_UDP_PORT = 7338;
    public static final String BEACON_PROTOCOL = "kompile-peer-beacon";
    public static final String PROBE_MESSAGE = "KOMPILE_PEER_PROBE_V1";
    private static final long BEACON_INTERVAL_MS = 3_000L;
    private static final int MAX_PACKET_BYTES = 4096;

    private PeerDiscovery() { }

    /**
     * Active LAN UDP broadcaster attached to a running {@link PeerServer}.
     * Replies immediately to {@value #PROBE_MESSAGE} probes and periodically announces
     * this peer's non-secret metadata to local IPv4 broadcast addresses.
     */
    public static final class Broadcaster implements AutoCloseable {
        private final int udpPort;
        private final byte[] beaconBytes;
        private final DatagramSocket listenSocket;
        private final DatagramSocket sendSocket;
        private final Thread listenerThread;
        private final Thread beaconThread;
        private volatile boolean closed;

        public Broadcaster(int udpPort, ObjectNode beaconPayload) throws IOException {
            this.udpPort = udpPort;
            ObjectNode payload = beaconPayload.deepCopy();
            payload.put("protocol", BEACON_PROTOCOL);
            payload.put("version", 1);
            this.beaconBytes = SyncProtocol.toLine(payload).getBytes(StandardCharsets.UTF_8);

            DatagramSocket bound = null;
            try {
                DatagramSocket s = new DatagramSocket(null);
                s.setReuseAddress(true);
                s.setBroadcast(true);
                s.bind(new InetSocketAddress(udpPort));
                s.setSoTimeout(500);
                bound = s;
            } catch (IOException ignored) {
                // Another listener on this host already owns the UDP port; still send periodic beacons.
            }
            this.listenSocket = bound;

            DatagramSocket sender = new DatagramSocket();
            sender.setBroadcast(true);
            this.sendSocket = sender;

            if (this.listenSocket != null) {
                this.listenerThread = new Thread(this::listenLoop, "kompile-peer-udp-probe");
                this.listenerThread.setDaemon(true);
                this.listenerThread.start();
            } else {
                this.listenerThread = null;
            }

            this.beaconThread = new Thread(this::beaconLoop, "kompile-peer-udp-beacon");
            this.beaconThread.setDaemon(true);
            this.beaconThread.start();
        }

        private void listenLoop() {
            byte[] buf = new byte[512];
            while (!closed) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    listenSocket.receive(pkt);
                    String msg = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8).trim();
                    if (PROBE_MESSAGE.equals(msg)) {
                        DatagramPacket reply = new DatagramPacket(
                                beaconBytes, beaconBytes.length, pkt.getAddress(), pkt.getPort());
                        listenSocket.send(reply);
                    }
                } catch (SocketTimeoutException ignored) {
                    // Check closed flag.
                } catch (IOException e) {
                    if (!closed) {
                        try { Thread.sleep(250L); } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                }
            }
        }

        private void beaconLoop() {
            while (!closed) {
                broadcastOnce();
                try {
                    Thread.sleep(BEACON_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        private void broadcastOnce() {
            for (InetAddress target : broadcastTargets()) {
                try {
                    DatagramPacket pkt = new DatagramPacket(beaconBytes, beaconBytes.length, target, udpPort);
                    sendSocket.send(pkt);
                } catch (IOException ignored) {
                    // Best-effort per interface.
                }
            }
        }

        @Override
        public void close() {
            closed = true;
            if (listenSocket != null) listenSocket.close();
            sendSocket.close();
            if (beaconThread != null) beaconThread.interrupt();
            if (listenerThread != null) listenerThread.interrupt();
        }
    }

    /**
     * Scans the local network (and loopback for separate local profiles) for broadcasting
     * Kompile peers. Automatically excludes beacons pointing to {@code kompileHome} itself
     * (via {@link PeerIdentityGuard}) and tags any peer that is already paired.
     */
    public static List<ObjectNode> scan(Path kompileHome, int udpPort, int timeoutMs) throws IOException {
        int effectiveTimeout = Math.max(200, Math.min(timeoutMs, 10_000));
        SyncPeerStore store = new SyncPeerStore(kompileHome);
        Map<String, ObjectNode> pairedPeers = new LinkedHashMap<>();
        for (String name : store.listPeers()) {
            store.loadPeer(name).ifPresent(p -> pairedPeers.put(name, p));
        }

        Map<String, ObjectNode> byKey = new LinkedHashMap<>();
        byte[] probe = PROBE_MESSAGE.getBytes(StandardCharsets.UTF_8);

        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            socket.setSoTimeout(200);

            for (InetAddress target : broadcastTargets()) {
                try {
                    socket.send(new DatagramPacket(probe, probe.length, target, udpPort));
                } catch (IOException ignored) { }
            }
            try {
                socket.send(new DatagramPacket(probe, probe.length, InetAddress.getLoopbackAddress(), udpPort));
            } catch (IOException ignored) { }

            long deadline = System.currentTimeMillis() + effectiveTimeout;
            byte[] buf = new byte[MAX_PACKET_BYTES];
            while (System.currentTimeMillis() < deadline) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    String raw = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8).trim();
                    JsonNode parsed = SyncProtocol.mapper().readTree(raw);
                    if (parsed == null || !parsed.isObject()) continue;
                    if (!BEACON_PROTOCOL.equals(parsed.path("protocol").asText(""))) continue;

                    int tlsPort = parsed.path("port").asInt(0);
                    if (tlsPort < 1 || tlsPort > 65535) continue;

                    String homeId = parsed.path("homeId").asText("").trim();
                    String fingerprint = parsed.path("fingerprint").asText("").trim();
                    String hostname = parsed.path("hostname").asText("").trim();
                    String hostIp = pkt.getAddress().getHostAddress();

                    // Never present our own Kompile home (including duplicate local web instances) as a remote peer!
                    PeerIdentityGuard.Validation selfCheck = PeerIdentityGuard.evaluateRemotePeer(kompileHome, fingerprint, homeId);
                    if (selfCheck.selfPeer()) {
                        continue;
                    }

                    String dedupKey = !homeId.isEmpty() ? homeId : (!fingerprint.isEmpty() ? fingerprint : hostIp + ":" + tlsPort);
                    // Prefer non-loopback IP if we receive both loopback and LAN interface replies for the same peer.
                    ObjectNode existing = byKey.get(dedupKey);
                    if (existing != null && !existing.path("host").asText("").equals("127.0.0.1")) {
                        continue;
                    }

                    String address = "tls://" + hostIp + ":" + tlsPort;
                    String suggestedName = sanitizeName(!hostname.isBlank() ? hostname : hostIp);
                    String pairedName = findPairedName(pairedPeers, fingerprint, homeId, address);

                    ObjectNode entry = SyncProtocol.mapper().createObjectNode()
                            .put("suggestedName", suggestedName)
                            .put("hostname", hostname)
                            .put("host", hostIp)
                            .put("port", tlsPort)
                            .put("address", address)
                            .put("fingerprint", fingerprint)
                            .put("homeId", homeId)
                            .put("allowAutoPair", parsed.path("allowAutoPair").asBoolean(true))
                            .put("allowSearch", parsed.path("allowSearch").asBoolean(true))
                            .put("allowArtifacts", parsed.path("allowArtifacts").asBoolean(false))
                            .put("allowModels", parsed.path("allowModels").asBoolean(false))
                            .put("alreadyPaired", pairedName != null);
                    if (pairedName != null) {
                        entry.put("pairedName", pairedName);
                    }
                    copyTextIfPresent(parsed, entry, "platform");
                    copyTextIfPresent(parsed, entry, "backendProfile");
                    copyTextIfPresent(parsed, entry, "installedBackend");
                    copyTextIfPresent(parsed, entry, "detectedBackend");
                    copyTextIfPresent(parsed, entry, "installedVariant");
                    if (parsed.has("installedArtifacts") && parsed.path("installedArtifacts").isArray()) {
                        entry.set("installedArtifacts", parsed.path("installedArtifacts").deepCopy());
                    }
                    if (parsed.has("installedBackends") && parsed.path("installedBackends").isArray()) {
                        entry.set("installedBackends", parsed.path("installedBackends").deepCopy());
                    }
                    if (parsed.has("installedPlugins") && parsed.path("installedPlugins").isArray()) {
                        entry.set("installedPlugins", parsed.path("installedPlugins").deepCopy());
                    }
                    if (parsed.has("components") && parsed.path("components").isArray()) {
                        entry.set("components", parsed.path("components").deepCopy());
                    } else {
                        ArrayNode arr = entry.putArray("components");
                        SyncCatalog.DEFAULT_COMPONENTS.forEach(arr::add);
                    }
                    byKey.put(dedupKey, entry);
                } catch (SocketTimeoutException ignored) {
                    // Continue until deadline.
                } catch (Exception ignored) {
                    // Ignore malformed UDP packets on the LAN.
                }
            }
        }
        return new ArrayList<>(byKey.values());
    }

    private static void copyTextIfPresent(JsonNode source, ObjectNode target, String field) {
        String value = source.path(field).asText("").trim();
        if (!value.isEmpty()) {
            target.put(field, value);
        }
    }

    private static String findPairedName(Map<String, ObjectNode> pairedPeers, String fp, String homeId, String address) {
        for (Map.Entry<String, ObjectNode> e : pairedPeers.entrySet()) {
            ObjectNode p = e.getValue();
            if (p == null || p.path("inboundOnly").asBoolean(false)) continue;
            if (!fp.isEmpty() && fp.equalsIgnoreCase(p.path("fingerprint").asText(""))) return e.getKey();
            if (!homeId.isEmpty() && homeId.equals(p.path("remoteHomeId").asText(""))) return e.getKey();
            if (address.equals(p.path("address").asText(""))) return e.getKey();
        }
        return null;
    }

    private static String sanitizeName(String raw) {
        String clean = raw == null ? "peer" : raw.trim().replaceAll("[^A-Za-z0-9._-]", "-");
        if (clean.isEmpty() || !Character.isLetterOrDigit(clean.charAt(0))) {
            clean = "peer-" + clean;
        }
        return clean.length() > 48 ? clean.substring(0, 48) : clean;
    }

    static Set<InetAddress> broadcastTargets() {
        Set<InetAddress> targets = new LinkedHashSet<>();
        try {
            targets.add(InetAddress.getByName("255.255.255.255"));
        } catch (IOException ignored) { }
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback()) continue;
                for (InterfaceAddress ia : iface.getInterfaceAddresses()) {
                    InetAddress bcast = ia.getBroadcast();
                    if (bcast instanceof Inet4Address) {
                        targets.add(bcast);
                    }
                }
            }
        } catch (IOException ignored) { }
        return targets;
    }
}
