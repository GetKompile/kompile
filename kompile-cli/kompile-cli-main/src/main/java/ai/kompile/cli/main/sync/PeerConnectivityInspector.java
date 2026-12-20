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
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight, read-only snapshot of local peer identity, local peer listener state,
 * and paired peer connectivity for CLI status views ({@code kompile status},
 * interactive chat {@code /status}, and {@code kompile explain}).
 */
public final class PeerConnectivityInspector {

    private static final int PROBE_TIMEOUT_MS = 400;

    private PeerConnectivityInspector() { }

    public record ListenerInfo(
            boolean listening,
            boolean external,
            String bind,
            int port,
            long pid,
            List<String> components) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("listening", listening);
            if (listening) {
                m.put("external", external);
                if (bind != null && !bind.isBlank()) m.put("bind", bind);
                if (port > 0) m.put("port", port);
                if (pid > 0) m.put("pid", pid);
                if (!components.isEmpty()) m.put("components", components);
            }
            return m;
        }
    }

    public record PeerEntry(
            String name,
            String transport,
            String address,
            String fingerprint,
            String remoteHostname,
            boolean selfPeer,
            String state,
            long latencyMs,
            List<String> components) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("transport", transport);
            m.put("address", address);
            if (fingerprint != null && !fingerprint.isBlank()) {
                m.put("fingerprint", fingerprint);
            }
            if (remoteHostname != null && !remoteHostname.isBlank()) {
                m.put("remoteHostname", remoteHostname);
            }
            m.put("selfPeer", selfPeer);
            m.put("state", state);
            if (latencyMs >= 0) {
                m.put("latencyMs", latencyMs);
            }
            if (!components.isEmpty()) {
                m.put("components", components);
            }
            return m;
        }
    }

    public record Snapshot(
            boolean identityInitialized,
            String fingerprint,
            ListenerInfo listener,
            List<PeerEntry> peers) {

        public long reachableCount() {
            return peers.stream().filter(p -> "reachable".equals(p.state())).count();
        }

        public long unreachableCount() {
            return peers.stream().filter(p -> "unreachable".equals(p.state())).count();
        }

        public String shortFingerprint() {
            if (fingerprint == null || fingerprint.isBlank()) return "";
            return fingerprint.length() > 16 ? fingerprint.substring(0, 16) + "…" : fingerprint;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("identityInitialized", identityInitialized);
            if (fingerprint != null && !fingerprint.isBlank()) {
                m.put("fingerprint", fingerprint);
            }
            m.put("listener", listener.toMap());
            Map<String, Object> counts = new LinkedHashMap<>();
            counts.put("total", peers.size());
            counts.put("reachable", reachableCount());
            counts.put("unreachable", unreachableCount());
            m.put("counts", counts);
            m.put("peers", peers.stream().map(PeerEntry::toMap).toList());
            return m;
        }

        /** Single-line summary tailored for interactive chat {@code /status}. */
        public String formatCompactSummary() {
            List<String> parts = new ArrayList<>();
            if (listener.listening()) {
                String bind = (listener.bind() == null || listener.bind().isBlank()) ? "127.0.0.1" : listener.bind();
                parts.add("listener " + bind + ":" + listener.port()
                        + (listener.pid() > 0 ? " (pid " + listener.pid() + ")" : ""));
            } else if (identityInitialized) {
                parts.add("identity ready" + (!shortFingerprint().isEmpty() ? " (" + shortFingerprint() + ")" : "")
                        + ", listener stopped");
            } else {
                parts.add("identity not initialized");
            }

            if (peers.isEmpty()) {
                parts.add("0 paired");
            } else {
                List<String> peerBits = new ArrayList<>();
                int shown = 0;
                for (PeerEntry p : peers) {
                    if (shown >= 4) {
                        peerBits.add("+" + (peers.size() - shown) + " more");
                        break;
                    }
                    String status = p.state();
                    if ("reachable".equals(status) && p.latencyMs() >= 0) {
                        status = "reachable " + p.latencyMs() + "ms";
                    }
                    peerBits.add(p.name() + " " + status);
                    shown++;
                }
                parts.add(peers.size() + " paired (" + String.join(", ", peerBits) + ")");
            }
            return String.join(" · ", parts);
        }
    }

    public static Snapshot inspect(Path kompileHome, boolean probeConnectivity) {
        Path home = kompileHome.toAbsolutePath().normalize();
        Path idDir = home.resolve("peer").resolve("identity");
        Path ks = idDir.resolve("identity.p12");
        Path pw = idDir.resolve("password");
        boolean hasId = Files.isRegularFile(ks) && Files.isRegularFile(pw);
        String fingerprint = "";
        if (hasId) {
            try {
                fingerprint = PeerTls.fingerprint(ks, pw);
            } catch (Exception ignored) {
                // Keep empty fingerprint on unreadable keystore.
            }
        }

        ListenerInfo listener = inspectListener(home);
        List<PeerEntry> entries = inspectPeers(home, probeConnectivity);
        return new Snapshot(hasId, fingerprint, listener, entries);
    }

    private static ListenerInfo inspectListener(Path home) {
        Optional<ObjectNode> active = PeerService.inspectActiveListener(home);
        if (active.isEmpty()) {
            return new ListenerInfo(false, false, "", 0, -1L, List.of());
        }
        ObjectNode node = active.get();
        List<String> comps = new ArrayList<>();
        JsonNode arr = node.path("components");
        if (arr.isArray()) {
            arr.forEach(n -> {
                String v = n.asText("").trim();
                if (!v.isEmpty()) comps.add(v);
            });
        }
        return new ListenerInfo(
                node.path("listening").asBoolean(true),
                node.path("external").asBoolean(false),
                node.path("bind").asText(""),
                node.path("port").asInt(0),
                node.path("pid").asLong(-1L),
                List.copyOf(comps));
    }

    private static List<PeerEntry> inspectPeers(Path home, boolean probeConnectivity) {
        List<PeerRecord> records = new ArrayList<>();
        try {
            SyncPeerStore store = new SyncPeerStore(home);
            for (String name : store.listPeers()) {
                Optional<ObjectNode> docOpt = store.loadPeer(name);
                if (docOpt.isEmpty()) continue;
                ObjectNode doc = docOpt.get();
                boolean inboundOnly = doc.path("inboundOnly").asBoolean(false);
                boolean isTls = !inboundOnly && doc.path("address").asText("").startsWith("tls://");
                String transport = isTls ? "tls" : (inboundOnly ? "inbound" : "ssh");
                String address = isTls ? doc.path("address").asText("")
                        : (inboundOnly ? doc.path("remoteAddress").asText("") : doc.path("ssh").asText(""));
                String fp = doc.path("fingerprint").asText("");
                String remoteHost = doc.path("remoteHostname").asText("");
                boolean selfPeer = PeerIdentityGuard.isSelfPeer(home, doc);
                List<String> comps = extractComponents(doc);
                records.add(new PeerRecord(name, transport, address, fp, remoteHost, selfPeer, comps));
            }
        } catch (IOException ignored) {
            return List.of();
        }

        if (records.isEmpty()) {
            return List.of();
        }
        if (!probeConnectivity || records.size() == 1) {
            List<PeerEntry> out = new ArrayList<>(records.size());
            for (PeerRecord r : records) {
                out.add(probeRecord(r, probeConnectivity));
            }
            return out;
        }

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(records.size(), 6), r -> {
            Thread t = new Thread(r, "kompile-peer-probe");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Callable<PeerEntry>> tasks = records.stream()
                    .<Callable<PeerEntry>>map(r -> () -> probeRecord(r, true))
                    .toList();
            List<Future<PeerEntry>> futures = pool.invokeAll(tasks, 1500L, TimeUnit.MILLISECONDS);
            List<PeerEntry> out = new ArrayList<>(records.size());
            for (int i = 0; i < records.size(); i++) {
                PeerRecord r = records.get(i);
                Future<PeerEntry> f = futures.get(i);
                try {
                    out.add(f.isDone() && !f.isCancelled() ? f.get()
                            : new PeerEntry(r.name, r.transport, r.address, r.fingerprint, r.remoteHostname,
                            r.selfPeer, "unreachable", -1L, r.components));
                } catch (Exception ex) {
                    out.add(new PeerEntry(r.name, r.transport, r.address, r.fingerprint, r.remoteHostname,
                            r.selfPeer, "unreachable", -1L, r.components));
                }
            }
            return out;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return records.stream().map(r -> probeRecord(r, false)).toList();
        } finally {
            pool.shutdownNow();
        }
    }

    private static PeerEntry probeRecord(PeerRecord r, boolean probeConnectivity) {
        if ("inbound".equals(r.transport)) {
            return new PeerEntry(r.name, r.transport, r.address, r.fingerprint, r.remoteHostname,
                    r.selfPeer, "inbound-only", -1L, r.components);
        }
        if (!"tls".equals(r.transport)) {
            return new PeerEntry(r.name, r.transport, r.address, r.fingerprint, r.remoteHostname,
                    r.selfPeer, "ssh", -1L, r.components);
        }
        if (!probeConnectivity) {
            return new PeerEntry(r.name, r.transport, r.address, r.fingerprint, r.remoteHostname,
                    r.selfPeer, "unprobed", -1L, r.components);
        }
        HostPort hp = parseTlsAddress(r.address);
        if (hp == null) {
            return new PeerEntry(r.name, r.transport, r.address, r.fingerprint, r.remoteHostname,
                    r.selfPeer, "unreachable", -1L, r.components);
        }
        long startNs = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(hp.host, hp.port), PROBE_TIMEOUT_MS);
            long ms = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs));
            return new PeerEntry(r.name, r.transport, r.address, r.fingerprint, r.remoteHostname,
                    r.selfPeer, "reachable", ms, r.components);
        } catch (IOException ex) {
            return new PeerEntry(r.name, r.transport, r.address, r.fingerprint, r.remoteHostname,
                    r.selfPeer, "unreachable", -1L, r.components);
        }
    }

    static HostPort parseTlsAddress(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        try {
            URI uri = URI.create(trimmed.contains("://") ? trimmed : "tls://" + trimmed);
            String host = uri.getHost();
            int port = uri.getPort();
            if (host == null || host.isBlank() || port <= 0 || port > 65535) {
                return null;
            }
            return new HostPort(host, port);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static List<String> extractComponents(ObjectNode doc) {
        Set<String> out = new LinkedHashSet<>();
        for (String field : List.of("remoteComponents", "remoteSearchableComponents")) {
            JsonNode arr = doc.path(field);
            if (arr.isArray()) {
                arr.forEach(n -> {
                    String v = n.asText("").trim().toLowerCase(Locale.ROOT);
                    if (!v.isEmpty()) out.add(v);
                });
            }
        }
        return List.copyOf(out);
    }

    record HostPort(String host, int port) { }

    private record PeerRecord(
            String name,
            String transport,
            String address,
            String fingerprint,
            String remoteHostname,
            boolean selfPeer,
            List<String> components) { }
}
