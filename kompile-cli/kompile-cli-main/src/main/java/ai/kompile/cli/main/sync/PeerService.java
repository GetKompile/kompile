package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.tools.ProcessLogBrowser;
import ai.kompile.cli.main.chat.harness.JudgeLlmEvaluator;
import ai.kompile.cli.main.chat.harness.TurnMetrics;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.BindException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/** Shared CLI/chat/MCP peer API; no web app, remote shell, or remote judge-control mutation. */
public final class PeerService {
    private static final Map<Path, PeerServer> SERVERS = new ConcurrentHashMap<>();
    private static final Map<Path, PeerDiscovery.Broadcaster> BROADCASTERS = new ConcurrentHashMap<>();
    private static final Map<Path, ObjectNode> LISTENER_META = new ConcurrentHashMap<>();
    private static final Map<Path, CountDownLatch> LISTENER_LATCHES = new ConcurrentHashMap<>();
    private final Path home;
    private final Path workDir;
    private final CoordinationStateManager coordination;
    private final SyncPeerStore peers;
    public PeerService(Path home, Path workDir, CoordinationStateManager coordination) {
        this.home = KompileHomeIdentity.canonicalize(home);
        this.workDir = workDir.toAbsolutePath().normalize();
        this.coordination = coordination;
        this.peers = new SyncPeerStore(this.home);
    }
    public ObjectNode execute(JsonNode args) throws Exception {
        String action = required(args, "action");
        return switch (action) {
            case "init" -> {
                confirm(args);
                Path dir = path(args, "identity", home.resolve("peer/identity"));
                PeerTls.init(dir);
                yield ok().put("identity", dir.toString())
                        .put("fingerprint", PeerTls.fingerprint(dir.resolve("identity.p12"), dir.resolve("password")))
                        .put("tokenFile", dir.resolve("token").toString())
                        .put("note", "Share the token and fingerprint through a trusted channel. Never share the private key/password.");
            }
            case "add" -> add(args);
            case "list" -> {
                var result = ok();
                var list = result.putArray("peers");
                Map<String, ObjectNode> allPeers = new LinkedHashMap<>();
                for (String name : peers.listPeers()) {
                    peers.loadPeer(name).ifPresent(p -> allPeers.put(name, p));
                }
                for (Map.Entry<String, ObjectNode> entry : allPeers.entrySet()) {
                    String name = entry.getKey();
                    ObjectNode peer = entry.getValue();
                    PeerIdentityGuard.Validation validation = PeerIdentityGuard.evaluateStoredPeer(home, name, peer, allPeers);
                    ObjectNode item = list.addObject()
                            .put("name", name)
                            .put("address", peer.path("address").asText(peer.path("ssh").asText()))
                            .put("selfPeer", validation.selfPeer())
                            .put("validSyncPeer", validation.valid());
                    String fp = peer.path("fingerprint").asText("");
                    if (!fp.isBlank()) item.put("fingerprint", fp);
                    String remoteHomeId = peer.path("remoteHomeId").asText("");
                    if (!remoteHomeId.isBlank()) item.put("remoteHomeId", remoteHomeId);
                    String remoteHostname = peer.path("remoteHostname").asText("");
                    if (!remoteHostname.isBlank()) item.put("remoteHostname", remoteHostname);
                    copyPeerBackendMetadata(peer, item);
                    if (validation.duplicateOf() != null) item.put("duplicateOf", validation.duplicateOf());
                    if (!validation.valid() && validation.reason() != null) item.put("invalidReason", validation.reason());
                }
                attachLocalIdentity(result);
                yield result;
            }
            case "remove" -> { confirm(args); yield ok().put("removed", peers.deletePeer(required(args, "peer"))); }
            case "listen" -> listen(args);
            case "stop" -> stopListener(args);
            case "local_status" -> localStatus();
            case "discover" -> discover(args);
            case "artifacts" -> peerArtifacts(args);
            case "models" -> peerModels(args);
            case "logs" -> peerLogs(args);
            case "log" -> peerLogRead(args);
            case "inbox" -> {
                var result = ok().put("coordinationSessionId", coordination.getSessionId());
                result.set("messages", ai.kompile.cli.common.util.JsonUtils.standardMapper().valueToTree(coordination.readMessages(args.path("limit").asInt(20))));
                yield result;
            }
            case "ack" -> ok().put("acknowledged", coordination.acknowledgeMessage(required(args, "messageId")));
            case "sync" -> sync(args);
            case "search" -> search(args);
            case "read" -> readPeer(args);
            case "status", "agents", "send", "judge" -> remote(args);
            case "host_processes", "host_enforcers", "host_terminal", "host_companions" -> remoteHostControl(args);
            default -> throw new IllegalArgumentException("Unknown peer action: " + action);
        };
    }
    private ObjectNode peerModels(JsonNode args) throws IOException {
        String peerName = args.path("peer").asText("").trim();
        if (!peerName.isEmpty() && !"all".equalsIgnoreCase(peerName)) {
            return PeerModelClient.listPeerModels(home, peerName);
        }
        return PeerModelClient.discoverAllPeerModels(home);
    }

    private ObjectNode peerLogs(JsonNode args) throws IOException {
        String peerTarget = args.path("peer").asText("").trim();
        if (peerTarget.isEmpty()) {
            peerTarget = "all";
        }
        String scope = args.path("scope").asText("all");
        if ("global".equalsIgnoreCase(scope)) {
            scope = "all";
        }
        String query = args.path("query").asText("");
        int offset = Math.max(0, args.path("offset").asInt(0));
        int limit = args.path("limit").asInt(50);
        return PeerLogClient.listFederatedLogs(home, workDir, peerTarget, scope, query, offset, limit, coordination);
    }

    private ObjectNode peerLogRead(JsonNode args) throws IOException {
        String rawLogId = args.path("logId").asText(args.path("path").asText("")).trim();
        if (rawLogId.isEmpty()) {
            throw new IllegalArgumentException("logId (or path) is required for peer log read.");
        }
        String peerName = args.path("peer").asText("").trim();
        String remoteLogId = rawLogId;
        var parsed = PeerLogClient.parsePeerLogId(rawLogId);
        if (parsed.isPresent()) {
            peerName = parsed.get().peer();
            remoteLogId = parsed.get().remoteLogId();
        }
        if (peerName.isEmpty() || "local".equalsIgnoreCase(peerName)) {
            return ProcessLogBrowser.readLog(
                    workDir, home, remoteLogId,
                    args.path("mode").asText("tail"),
                    args.path("offset").asLong(0L),
                    args.path("limit").asInt(0),
                    args.path("tail").asInt(150),
                    args.hasNonNull("query") ? args.get("query").asText() : null,
                    args.hasNonNull("pattern") ? args.get("pattern").asText() : null,
                    args.hasNonNull("caseInsensitive") ? args.get("caseInsensitive").asBoolean() : null,
                    args.path("context").asInt(0),
                    args.path("maxMatches").asInt(0),
                    coordination, null);
        }
        return PeerLogClient.readPeerLog(
                home, peerName, remoteLogId,
                args.path("mode").asText("tail"),
                args.path("offset").asLong(0L),
                args.path("limit").asInt(0),
                args.path("tail").asInt(150),
                args.hasNonNull("query") ? args.get("query").asText() : null,
                args.hasNonNull("pattern") ? args.get("pattern").asText() : null,
                args.hasNonNull("caseInsensitive") ? args.get("caseInsensitive").asBoolean() : null,
                args.path("context").asInt(0),
                args.path("maxMatches").asInt(0));
    }

    private ObjectNode discover(JsonNode args) throws Exception {
        int udpPort = args.path("discoveryPort").asInt(PeerDiscovery.DEFAULT_UDP_PORT);
        int timeoutMs = args.path("timeoutMs").asInt(1200);
        List<ObjectNode> found = PeerDiscovery.scan(home, udpPort, timeoutMs);
        ObjectNode out = ok();
        attachLocalIdentity(out);
        out.put("discoveryPort", udpPort);
        out.put("count", found.size());
        ArrayNode arr = out.putArray("discovered");
        found.forEach(arr::add);
        return out;
    }

    private ObjectNode add(JsonNode args) throws Exception {
        confirm(args);
        String name = required(args, "peer");
        String address = args.path("address").asText("").trim();
        String fingerprint = args.path("fingerprint").asText("").trim();
        String tokenFileRaw = args.path("tokenFile").asText("").trim();
        boolean autoDiscovered = false;

        // If address was omitted, try LAN UDP discovery matching the requested peer name/hostname.
        if (address.isBlank()) {
            int udpPort = args.path("discoveryPort").asInt(PeerDiscovery.DEFAULT_UDP_PORT);
            int timeoutMs = args.path("timeoutMs").asInt(1200);
            List<ObjectNode> discovered = PeerDiscovery.scan(home, udpPort, timeoutMs);
            for (ObjectNode d : discovered) {
                if (name.equalsIgnoreCase(d.path("suggestedName").asText(""))
                        || name.equalsIgnoreCase(d.path("hostname").asText(""))) {
                    address = d.path("address").asText("");
                    break;
                }
            }
            if (address.isBlank()) {
                throw new IOException("Required: address (tls://host:port) — no broadcasting LAN peer named '"
                        + name + "' was discovered. Run `kompile peer discover` or pass --address tls://<host>:7337.");
            }
        }

        if (peers.loadPeer(name).isPresent()) throw new IOException("Peer exists; remove it explicitly before re-pairing.");

        String remoteHomeId = "";
        String remoteHostname = "";
        JsonNode remoteMetadata = null;
        String discoveredToken = null;
        Path tokenFile;

        if (fingerprint.isBlank() || tokenFileRaw.isBlank()) {
            // Auto-pull fingerprint, connection token, homeId, hostname, and backend metadata over TLS.
            ObjectNode probed = PeerConnection.probeDiscovery(address);
            String probedFp = probed.path("fingerprint").asText("").trim();
            if (!fingerprint.isBlank() && !fingerprint.equalsIgnoreCase(probedFp)) {
                throw new IOException("Discovered peer fingerprint does not match the provided --fingerprint.");
            }
            fingerprint = probedFp;
            discoveredToken = probed.path("token").asText("").trim();
            remoteHomeId = probed.path("homeId").asText("").trim();
            remoteHostname = probed.path("hostname").asText("").trim();
            remoteMetadata = probed;
            autoDiscovered = true;
            tokenFile = null; // Saved only after self/duplicate validation passes.
        } else {
            tokenFile = Path.of(tokenFileRaw).toAbsolutePath().normalize();
            PeerIdentityGuard.Validation preCheck = PeerIdentityGuard.evaluateRemotePeer(home, fingerprint, null);
            if (!preCheck.valid()) {
                throw new IOException("Cannot pair peer '" + name + "': " + preCheck.reason());
            }
            try (PeerConnection conn = new PeerConnection(address, fingerprint, PeerTls.readSecret(tokenFile))) {
                try {
                    JsonNode statusResp = conn.request(SyncProtocol.request(1, "status"));
                    if (statusResp != null && statusResp.path("ok").asBoolean(false)) {
                        remoteHomeId = statusResp.path("homeId").asText("").trim();
                        remoteHostname = statusResp.path("hostname").asText("").trim();
                        remoteMetadata = statusResp;
                    }
                } catch (IOException offline) {
                    // Allow pre-pairing an offline peer; remoteHomeId is still enforced on status/sync.
                }
            }
        }

        PeerIdentityGuard.Validation remoteCheck = PeerIdentityGuard.evaluateRemotePeer(home, fingerprint, remoteHomeId);
        if (!remoteCheck.valid()) {
            throw new IOException("Cannot pair peer '" + name + "': " + remoteCheck.reason());
        }

        // Reject duplicate registrations pointing to the exact same remote Kompile home or TLS identity.
        Map<String, ObjectNode> existingPeers = new LinkedHashMap<>();
        for (String existing : peers.listPeers()) {
            peers.loadPeer(existing).ifPresent(p -> existingPeers.put(existing, p));
        }
        var peer = SyncProtocol.mapper().createObjectNode().put("name", name).put("address", address)
                .put("fingerprint", fingerprint)
                .put("addedAt", Instant.now().toString());
        if (autoDiscovered) peer.put("autoDiscovered", true);
        if (!remoteHomeId.isBlank()) peer.put("remoteHomeId", remoteHomeId);
        if (!remoteHostname.isBlank()) peer.put("remoteHostname", remoteHostname);
        if (remoteMetadata != null) {
            recordRemoteBackendMetadata(peer, remoteMetadata);
        }

        PeerIdentityGuard.Validation dupCheck = PeerIdentityGuard.evaluateStoredPeer(home, name, peer, existingPeers);
        if (!dupCheck.valid()) {
            throw new IOException("Cannot pair peer '" + name + "': " + dupCheck.reason());
        }

        if (discoveredToken != null) {
            tokenFile = PeerTls.savePeerToken(home, name, discoveredToken);
        }
        peer.put("tokenFile", tokenFile.toString());

        peers.savePeer(name, peer);
        ObjectNode out = ok().put("peer", name).put("address", address)
                .put("fingerprint", fingerprint)
                .put("tokenFile", tokenFile.toString())
                .put("autoDiscovered", autoDiscovered);
        if (!remoteHomeId.isBlank()) out.put("remoteHomeId", remoteHomeId);
        if (!remoteHostname.isBlank()) out.put("remoteHostname", remoteHostname);
        copyPeerBackendMetadata(peer, out);
        return out;
    }
    private ObjectNode listen(JsonNode args) throws Exception {
        confirm(args);
        List<String> components = components(args);
        Path identity = path(args, "identity", home.resolve("peer/identity"));
        SyncPaths mounts = SyncPaths.configured(home, SyncScope.GLOBAL,
                args.hasNonNull("userHome") ? Path.of(required(args, "userHome")) : null);
        mounts.validateComponents(components);
        boolean judge = args.path("allowJudge").asBoolean(false),
                delete = args.path("allowDelete").asBoolean(false),
                allowArtifacts = args.path("allowArtifacts").asBoolean(false),
                allowModels = args.path("allowModels").asBoolean(false),
                allowSearch = args.path("allowSearch").asBoolean(true),
                allowLogs = args.path("allowLogs").asBoolean(true),
                allowHostControl = args.path("allowHostControl").asBoolean(false),
                broadcast = args.path("broadcast").asBoolean(true);
        int discoveryPort = args.path("discoveryPort").asInt(PeerDiscovery.DEFAULT_UDP_PORT);
        List<String> searchableComponents = searchableComponents(args, components);
        mounts.validateComponents(searchableComponents);
        if (judge && (!home.equals(ai.kompile.cli.common.KompileHome.homeDirectory().toPath().toAbsolutePath().normalize())
                || !home.equals(HarnessConfig.getConfigFilePath().getParent().toAbsolutePath().normalize())))
            throw new IllegalArgumentException("Remote judge calls use the host's default authenticated profile; custom --home listeners must leave allowJudge=false.");
        synchronized (SERVERS) {
            if (SERVERS.containsKey(home)) throw new IOException("This host already has a peer listener for this profile.");
            ObjectNode existingExternal = readLiveExternalListener();
            if (existingExternal != null) {
                throw new IOException("A peer listener is already running for this profile (PID "
                        + existingExternal.path("pid").asLong() + " on "
                        + existingExternal.path("bind").asText("127.0.0.1") + ":"
                        + existingExternal.path("port").asInt() + "). Stop it first.");
            }
            String bindHost = args.path("bind").asText("127.0.0.1");
            String tokenSecret = PeerTls.readSecret(identity.resolve("token"));
            String fp = PeerTls.fingerprint(identity.resolve("identity.p12"), identity.resolve("password"));
            KompileHomeIdentity homeIdentity = KompileHomeIdentity.loadOrCreate(home);
            AtomicInteger boundPort = new AtomicInteger(0);

            Supplier<ObjectNode> discoverySupplier = broadcast ? () -> {
                ObjectNode payload = SyncProtocol.mapper().createObjectNode()
                        .put("protocol", "kompile-peer")
                        .put("version", 1)
                        .put("hostname", homeIdentity.hostname())
                        .put("homeId", homeIdentity.homeId())
                        .put("fingerprint", fp)
                        .put("token", tokenSecret)
                        .put("port", boundPort.get())
                        .put("allowSearch", allowSearch)
                        .put("allowLogs", allowLogs)
                        .put("allowArtifacts", allowArtifacts)
                        .put("allowModels", allowModels)
                        .put("allowHostControl", allowHostControl)
                        .put("allowDelete", delete)
                        .put("allowJudge", judge)
                        .put("allowAutoPair", true);
                attachBackendMetadata(resolveLocalInstallRoot(), payload);
                payload.set("components", SyncProtocol.mapper().valueToTree(components));
                payload.set("searchableComponents", SyncProtocol.mapper().valueToTree(searchableComponents));
                return payload;
            } : null;

            int requestedPort = args.path("port").asInt(0);
            ReentrantLock writeLock = new ReentrantLock();
            PeerServer server;
            try {
                server = new PeerServer(bindHost, requestedPort,
                        PeerTls.serverContext(identity.resolve("identity.p12"), identity.resolve("password")),
                        tokenSecret,
                        () -> handler(mounts, components, coordination, judge, delete, allowArtifacts,
                                allowModels, allowSearch, allowLogs, allowHostControl, searchableComponents, writeLock, null, null, workDir),
                        discoverySupplier);
            } catch (BindException bindErr) {
                throw new IOException("Port " + requestedPort + " is already in use (another peer listener or process is already bound to it). Stop the existing process or choose another port.", bindErr);
            }
            boundPort.set(server.port());

            PeerDiscovery.Broadcaster broadcaster = null;
            if (broadcast) {
                ObjectNode beacon = SyncProtocol.mapper().createObjectNode()
                        .put("hostname", homeIdentity.hostname())
                        .put("homeId", homeIdentity.homeId())
                        .put("fingerprint", fp)
                        .put("port", server.port())
                        .put("allowSearch", allowSearch)
                        .put("allowArtifacts", allowArtifacts)
                        .put("allowModels", allowModels)
                        .put("allowAutoPair", true);
                attachBackendMetadata(resolveLocalInstallRoot(), beacon);
                beacon.set("components", SyncProtocol.mapper().valueToTree(components));
                try {
                    broadcaster = new PeerDiscovery.Broadcaster(discoveryPort, beacon);
                    BROADCASTERS.put(home, broadcaster);
                } catch (IOException ignored) {
                    // Non-fatal: TLS op=discover auto-pull still works directly on TCP host:port.
                }
            }

            long selfPid = ProcessHandle.current().pid();
            String logFile = args.path("logFile").asText("");
            if (logFile.isBlank()) {
                String envLog = System.getenv("KOMPILE_PEER_LISTENER_LOG");
                if (envLog != null && !envLog.isBlank()) logFile = envLog.trim();
            }
            ObjectNode meta = SyncProtocol.mapper().createObjectNode()
                    .put("pid", selfPid)
                    .put("bind", bindHost)
                    .put("port", server.port())
                    .put("fingerprint", fp)
                    .put("homeId", homeIdentity.homeId())
                    .put("project", workDir.toString())
                    .put("allowJudge", judge)
                    .put("allowDelete", delete)
                    .put("allowArtifacts", allowArtifacts)
                    .put("allowModels", allowModels)
                    .put("allowHostControl", allowHostControl)
                    .put("allowSearch", allowSearch)
                    .put("broadcast", broadcast)
                    .put("discoveryPort", discoveryPort)
                    .put("startedAt", Instant.now().toString());
            long parentPid = resolveParentPid(args);
            if (parentPid > 1 && parentPid != selfPid) {
                meta.put("parentPid", parentPid);
            }
            if (!logFile.isBlank()) meta.put("logFile", logFile);
            meta.set("components", SyncProtocol.mapper().valueToTree(components));
            meta.set("searchableComponents", SyncProtocol.mapper().valueToTree(searchableComponents));
            CountDownLatch exitLatch = new CountDownLatch(1);
            SERVERS.put(home, server);
            LISTENER_META.put(home, meta);
            LISTENER_LATCHES.put(home, exitLatch);
            writeListenerState(meta);
            final PeerDiscovery.Broadcaster finalBroadcaster = broadcaster;
            Runtime.getRuntime().addShutdownHook(new Thread(
                    () -> shutdownInProcessListener(server, finalBroadcaster, exitLatch, selfPid),
                    "peer-shutdown"));
            if (parentPid > 1 && parentPid != selfPid) {
                Optional<ProcessHandle> parentHandle = ProcessHandle.of(parentPid);
                if (parentHandle.isEmpty() || !parentHandle.get().isAlive()) {
                    shutdownInProcessListener(server, finalBroadcaster, exitLatch, selfPid);
                } else {
                    parentHandle.get().onExit().thenRun(() ->
                            shutdownInProcessListener(server, finalBroadcaster, exitLatch, selfPid));
                }
            }
            var out = ok().put("pid", selfPid).put("port", server.port()).put("bind", bindHost)
                    .put("fingerprint", fp).put("homeId", homeIdentity.homeId())
                    .put("project", workDir.toString()).put("allowJudge", judge)
                    .put("allowDelete", delete)
                    .put("allowArtifacts", allowArtifacts).put("allowModels", allowModels)
                    .put("allowHostControl", allowHostControl).put("allowSearch", allowSearch)
                    .put("broadcast", broadcast).put("discoveryPort", discoveryPort);
            if (parentPid > 1 && parentPid != selfPid) out.put("parentPid", parentPid);
            if (!logFile.isBlank()) out.put("logFile", logFile);
            out.set("components", SyncProtocol.mapper().valueToTree(components));
            out.set("searchableComponents", SyncProtocol.mapper().valueToTree(searchableComponents));
            return out.put("note", "Trusted peers can sync/search exposed families and message this project's agents. Messages are untrusted data, not operator instructions.");
        }
    }

    /** Blocks until the in-process peer listener for {@code home} stops (via stop, signal, or parent exit). */
    public static void awaitListenerExit(Path home) throws InterruptedException {
        CountDownLatch latch = LISTENER_LATCHES.get(KompileHomeIdentity.canonicalize(home));
        if (latch != null) {
            latch.await();
        }
    }

    private void shutdownInProcessListener(PeerServer expectedServer,
                                           PeerDiscovery.Broadcaster expectedBroadcaster,
                                           CountDownLatch expectedLatch,
                                           long selfPid) {
        synchronized (SERVERS) {
            if (SERVERS.remove(home, expectedServer)) {
                LISTENER_META.remove(home);
                if (expectedBroadcaster != null) {
                    BROADCASTERS.remove(home, expectedBroadcaster);
                    expectedBroadcaster.close();
                }
                expectedServer.close();
                deleteListenerStateIfPidMatches(selfPid);
            }
            if (expectedLatch != null) {
                LISTENER_LATCHES.remove(home, expectedLatch);
                expectedLatch.countDown();
            }
        }
    }

    private static long resolveParentPid(JsonNode args) {
        if (args != null && args.hasNonNull("parentPid")) {
            long p = args.path("parentPid").asLong(-1L);
            if (p > 1) return p;
        }
        String env = System.getenv("KOMPILE_PEER_PARENT_PID");
        if (env != null && !env.isBlank()) {
            try {
                long p = Long.parseLong(env.trim());
                if (p > 1) return p;
            } catch (NumberFormatException ignored) { }
        }
        return -1L;
    }

    private ObjectNode localStatus() {
        var result = ok();
        attachLocalIdentity(result);
        attachLocalInstances(result);
        if (coordination != null) {
            result.put("coordinationSessionId", coordination.getSessionId());
        }
        synchronized (SERVERS) {
            PeerServer server = SERVERS.get(home);
            if (server != null) {
                result.put("listening", true);
                result.put("external", false);
                ObjectNode meta = LISTENER_META.get(home);
                if (meta != null) {
                    copyListenerFields(meta, result);
                } else {
                    result.put("port", server.port());
                    result.put("pid", ProcessHandle.current().pid());
                }
                return result;
            }
        }
        ObjectNode ext = readLiveExternalListener();
        if (ext != null) {
            result.put("listening", true);
            result.put("external", true);
            copyListenerFields(ext, result);
        } else {
            result.put("listening", false);
        }
        return result;
    }

    private ObjectNode stopListener(JsonNode args) throws Exception {
        confirm(args);
        var result = ok();
        synchronized (SERVERS) {
            PeerServer server = SERVERS.remove(home);
            PeerDiscovery.Broadcaster broadcaster = BROADCASTERS.remove(home);
            CountDownLatch latch = LISTENER_LATCHES.remove(home);
            if (broadcaster != null) {
                broadcaster.close();
            }
            if (server != null) {
                LISTENER_META.remove(home);
                server.close();
                deleteListenerStateIfPidMatches(ProcessHandle.current().pid());
                if (latch != null) latch.countDown();
                return result.put("stopped", true).put("external", false)
                        .put("note", "Stopped this host's in-process peer listener.");
            }
            if (latch != null) latch.countDown();
        }
        Path stateFile = listenerStateFile();
        if (!Files.isRegularFile(stateFile)) {
            return result.put("stopped", false).put("note", "No active peer listener found for this profile.");
        }
        JsonNode raw;
        try {
            raw = SyncProtocol.mapper().readTree(stateFile.toFile());
        } catch (IOException malformed) {
            Files.deleteIfExists(stateFile);
            return result.put("stopped", false).put("note", "Removed unreadable listener state file.");
        }
        long pid = raw.path("pid").asLong(-1L);
        long selfPid = ProcessHandle.current().pid();
        if (pid <= 1 || pid == selfPid) {
            Files.deleteIfExists(stateFile);
            return result.put("stopped", false).put("note", "Listener state did not reference a separate running process.");
        }
        Optional<ProcessHandle> handleOpt = ProcessHandle.of(pid);
        if (handleOpt.isEmpty() || !handleOpt.get().isAlive()) {
            Files.deleteIfExists(stateFile);
            return result.put("stopped", false).put("pid", pid)
                    .put("note", "Cleaned up stale listener state; process was already exited.");
        }
        ProcessHandle handle = handleOpt.get();
        for (ProcessHandle child : handle.descendants().toList()) {
            child.destroy();
        }
        handle.destroy();
        long deadline = System.currentTimeMillis() + 600L;
        while (handle.isAlive() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50L);
        }
        if (handle.isAlive()) {
            for (ProcessHandle child : handle.descendants().toList()) {
                child.destroyForcibly();
            }
            handle.destroyForcibly();
            Thread.sleep(100L);
        }
        boolean stopped = !handle.isAlive();
        deleteListenerStateIfPidMatches(pid);
        return result.put("stopped", stopped).put("external", true).put("pid", pid)
                .put("note", stopped ? "Stopped peer listener (PID " + pid + ")."
                        : "Sent termination signal to peer listener (PID " + pid + ").");
    }

    private void attachLocalIdentity(ObjectNode target) {
        try {
            KompileHomeIdentity id = KompileHomeIdentity.loadOrCreate(home);
            target.put("localHomeId", id.homeId());
            target.put("localKompileHome", id.canonicalPath());
            target.put("localHostname", id.hostname());
        } catch (IOException ignored) {
            target.put("localKompileHome", home.toString());
            target.put("localHostname", KompileHomeIdentity.localHostname());
        }
        Path idDir = home.resolve("peer/identity");
        Path ks = idDir.resolve("identity.p12");
        Path pw = idDir.resolve("password");
        boolean initialized = Files.isRegularFile(ks) && Files.isRegularFile(pw);
        target.put("localIdentityInitialized", initialized);
        if (initialized) {
            try {
                target.put("localFingerprint", PeerTls.fingerprint(ks, pw));
                target.put("localTokenFile", idDir.resolve("token").toString());
            } catch (Exception ignored) { }
        }
        Path installRoot = resolveLocalInstallRoot();
        RemoteInstallProbe localProbe = RemoteInstallProbe.probeLocal(installRoot);
        SyncArtifactDeployer.ArtifactInventory localInv = SyncArtifactDeployer.scanLocalArtifacts(installRoot);
        target.put("localPlatform", localProbe.platform());
        target.put("localBackendProfile", localProbe.effectiveBackend());
        target.put("localInstalledBackend", localProbe.installedBackend());
        target.put("localDetectedBackend", localProbe.detectedBackend());
        target.put("localInstalledVariant", localProbe.installedVariant());
        target.set("localInstalledArtifacts", SyncProtocol.mapper().valueToTree(localInv.installedFamilies()));
        target.set("localInstalledBackends", SyncProtocol.mapper().valueToTree(localInv.installedBackends()));
        target.set("localInstalledPlugins", SyncProtocol.mapper().valueToTree(localInv.installedPlugins()));
    }

    private void attachLocalInstances(ObjectNode target) {
        ArrayNode arr = target.putArray("activeInstances");
        int webCount = 0;
        List<String> webSummary = new java.util.ArrayList<>();
        try {
            List<InstanceInfo> live = InstanceRegistry.listLive(home);
            for (InstanceInfo info : live) {
                ObjectNode item = arr.addObject()
                        .put("name", info.getName() != null ? info.getName() : "")
                        .put("type", info.getType() != null ? info.getType() : "")
                        .put("port", info.getPort())
                        .put("pid", info.getPid());
                if (info.getStartedAt() != null) {
                    item.put("startedAt", info.getStartedAt().toString());
                }
                if (info.getKompileHome() != null) {
                    item.put("kompileHome", info.getKompileHome());
                }
                if (info.getHomeId() != null) {
                    item.put("homeId", info.getHomeId());
                }
            }
            List<InstanceInfo> webLive = InstanceRegistry.listLiveWebInstances(home);
            webCount = webLive.size();
            for (InstanceInfo info : webLive) {
                webSummary.add(info.getType() + " :" + info.getPort() + " (PID " + info.getPid() + ")");
            }
        } catch (IOException ignored) {
            // Non-fatal: instance registry unreadable.
        }
        boolean duplicate = webCount > 1;
        target.put("duplicateInstancesDetected", duplicate);
        target.put("activeWebInstanceCount", webCount);
        if (duplicate) {
            target.put("duplicateInstanceWarning",
                    webCount + " web/chat instances are running against the same Kompile home (" + home + "): "
                            + String.join(", ", webSummary)
                            + ". They share the same local files directly and are not separate sync peers.");
        }
    }

    /**
     * Read-only inspection of an active peer listener (in-process or external PID) for {@code home}.
     * Used by CLI status surfaces without probing local install/artifact inventories.
     */
    public static Optional<ObjectNode> inspectActiveListener(Path kompileHome) {
        Path canonical = KompileHomeIdentity.canonicalize(kompileHome);
        synchronized (SERVERS) {
            PeerServer server = SERVERS.get(canonical);
            if (server != null) {
                ObjectNode out = SyncProtocol.mapper().createObjectNode();
                out.put("listening", true);
                out.put("external", false);
                ObjectNode meta = LISTENER_META.get(canonical);
                if (meta != null) {
                    copyListenerFields(meta, out);
                } else {
                    out.put("port", server.port());
                    out.put("pid", ProcessHandle.current().pid());
                }
                return Optional.of(out);
            }
        }
        Path stateFile = canonical.resolve("peer").resolve("listener.json");
        if (!Files.isRegularFile(stateFile)) {
            return Optional.empty();
        }
        try {
            JsonNode node = SyncProtocol.mapper().readTree(stateFile.toFile());
            if (!(node instanceof ObjectNode obj)) {
                return Optional.empty();
            }
            long pid = obj.path("pid").asLong(-1L);
            boolean alive = pid > 1 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
            if (!alive) {
                return Optional.empty();
            }
            ObjectNode out = SyncProtocol.mapper().createObjectNode();
            out.put("listening", true);
            out.put("external", true);
            copyListenerFields(obj, out);
            return Optional.of(out);
        } catch (IOException ignored) {
            return Optional.empty();
        }
    }

    private Path listenerStateFile() {
        return home.resolve("peer").resolve("listener.json");
    }

    private void writeListenerState(ObjectNode meta) {
        Path target = listenerStateFile();
        try {
            Files.createDirectories(target.getParent());
            Path tmp = Files.createTempFile(target.getParent(), "listener-", ".tmp");
            try {
                SyncProtocol.mapper().writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), meta);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ignored) {
            // Non-fatal: in-process listener still operates normally.
        }
    }

    private void deleteListenerStateIfPidMatches(long pid) {
        Path target = listenerStateFile();
        if (!Files.isRegularFile(target)) return;
        try {
            JsonNode node = SyncProtocol.mapper().readTree(target.toFile());
            if (node.path("pid").asLong(-1L) == pid) {
                Files.deleteIfExists(target);
            }
        } catch (IOException ignored) {
            // Best-effort cleanup.
        }
    }

    private ObjectNode readLiveExternalListener() {
        Path target = listenerStateFile();
        if (!Files.isRegularFile(target)) return null;
        try {
            JsonNode node = SyncProtocol.mapper().readTree(target.toFile());
            if (!(node instanceof ObjectNode obj)) {
                Files.deleteIfExists(target);
                return null;
            }
            long pid = obj.path("pid").asLong(-1L);
            boolean alive = pid > 1 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
            if (!alive) {
                Files.deleteIfExists(target);
                return null;
            }
            return obj;
        } catch (IOException malformed) {
            try { Files.deleteIfExists(target); } catch (IOException ignored) { }
            return null;
        }
    }

    private static void copyListenerFields(ObjectNode source, ObjectNode target) {
        for (String field : List.of("pid", "bind", "port", "fingerprint", "homeId", "project",
                "components", "searchableComponents", "allowSearch", "allowArtifacts",
                "allowModels", "allowDelete", "allowJudge", "broadcast", "discoveryPort", "startedAt", "logFile")) {
            if (source.has(field)) {
                target.set(field, source.get(field).deepCopy());
            }
        }
    }
    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete) {
        return handler(mounts, components, coordination, allowJudge, allowDelete, false);
    }
    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete, boolean allowArtifacts) {
        return handler(mounts, components, coordination, allowJudge, allowDelete, allowArtifacts, true, components);
    }
    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete,
            boolean allowArtifacts, boolean allowSearch, List<String> searchableComponents) {
        return handler(mounts, components, coordination, allowJudge, allowDelete, allowArtifacts,
                false, allowSearch, searchableComponents, new ReentrantLock(), null, null);
    }
    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete,
            Function<JsonNode, ObjectNode> advisoryJudge) {
        return handler(mounts, components, coordination, allowJudge, allowDelete, false,
                false, true, components, new ReentrantLock(), advisoryJudge, null);
    }
    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete, boolean allowArtifacts,
            boolean allowSearch, List<String> searchableComponents,
            Function<JsonNode, ObjectNode> advisoryJudge) {
        return handler(mounts, components, coordination, allowJudge, allowDelete, allowArtifacts,
                false, allowSearch, searchableComponents, new ReentrantLock(), advisoryJudge, null);
    }
    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete, boolean allowArtifacts,
            boolean allowModels, boolean allowSearch, List<String> searchableComponents,
            ReentrantLock writeLock,
            Function<JsonNode, ObjectNode> advisoryJudge,
            PeerModelHandler.ChatExecutor modelExecutor) {
        return handler(mounts, components, coordination, allowJudge, allowDelete, allowArtifacts,
                allowModels, allowSearch, searchableComponents, writeLock, advisoryJudge, modelExecutor, null);
    }
    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete, boolean allowArtifacts,
            boolean allowModels, boolean allowSearch, List<String> searchableComponents,
            ReentrantLock writeLock,
            Function<JsonNode, ObjectNode> advisoryJudge,
            PeerModelHandler.ChatExecutor modelExecutor,
            Path fallbackProjectDir) {
        return handler(mounts, components, coordination, allowJudge, allowDelete, allowArtifacts,
                allowModels, allowSearch, true, searchableComponents, writeLock, advisoryJudge, modelExecutor, fallbackProjectDir);
    }
    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete, boolean allowArtifacts,
            boolean allowModels, boolean allowSearch, boolean allowLogs, List<String> searchableComponents,
            ReentrantLock writeLock,
            Function<JsonNode, ObjectNode> advisoryJudge,
            PeerModelHandler.ChatExecutor modelExecutor,
            Path fallbackProjectDir) {
        return handler(mounts, components, coordination, allowJudge, allowDelete, allowArtifacts,
                allowModels, allowSearch, allowLogs, false, searchableComponents, writeLock, advisoryJudge, modelExecutor, fallbackProjectDir);
    }
    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete, boolean allowArtifacts,
            boolean allowModels, boolean allowSearch, boolean allowLogs, boolean allowHostControl, List<String> searchableComponents,
            ReentrantLock writeLock,
            Function<JsonNode, ObjectNode> advisoryJudge,
            PeerModelHandler.ChatExecutor modelExecutor,
            Path fallbackProjectDir) {
        List<String> effectiveSearchable = searchableComponents == null ? components : List.copyOf(searchableComponents);
        ReentrantLock effectiveLock = writeLock != null ? writeLock : new ReentrantLock();
        Path projectDir = coordination != null ? coordination.getProjectRoot() : fallbackProjectDir;
        Function<JsonNode, ObjectNode> effectiveJudge = advisoryJudge != null ? advisoryJudge : request -> {
            try { return judge(request, projectDir); } catch (Exception e) { return SyncProtocol.error(request.path("id").asInt(), "Judge unavailable or failed."); }
        };
        abstract class SessionHandler implements Function<JsonNode, ObjectNode>, AutoCloseable { }
        return new SessionHandler() {
            private SyncServeHandler sync;
            private PeerArtifactHandler artifacts;
            private PeerSearchHandler search;
            private PeerModelHandler models;
            private PeerLogHandler logs;
            private PeerHostControlHandler hostControl;
            @Override public ObjectNode apply(JsonNode request) {
                int id = request.path("id").asInt();
                String op = request.path("op").asText();
                try {
                    if (PeerArtifactHandler.isArtifactOp(op)) {
                        effectiveLock.lock();
                        try {
                            if (artifacts == null) artifacts = new PeerArtifactHandler(resolveInstallRootFor(mounts.scopeRoot()), allowArtifacts);
                            return artifacts.handle(request);
                        } finally {
                            effectiveLock.unlock();
                        }
                    }
                    if (PeerModelHandler.isModelOp(op)) {
                        if (models == null) models = new PeerModelHandler(
                                mounts.scopeRoot(), resolveInstallRootFor(mounts.scopeRoot()), allowModels, modelExecutor);
                        return models.handle(request);
                    }
                    if (PeerSearchHandler.isSearchOp(op)) {
                        if (search == null) search = new PeerSearchHandler(
                                mounts, projectDir, effectiveSearchable, allowSearch);
                        return search.handle(request);
                    }
                    if (PeerLogHandler.isLogOp(op)) {
                        if (logs == null) logs = new PeerLogHandler(
                                mounts.scopeRoot(), projectDir, coordination, allowLogs);
                        return logs.handle(request);
                    }
                    if (PeerHostControlHandler.isHostControlOp(op)) {
                        if (hostControl == null) hostControl = new PeerHostControlHandler(
                                mounts.scopeRoot(), projectDir, coordination, allowHostControl);
                        return hostControl.handle(request);
                    }
                    switch (op) {
                        case "status": {
                            var result = SyncProtocol.ok(id).put("protocol", "kompile-peer").put("version", 1)
                                    .put("allowJudge", allowJudge).put("allowDelete", allowDelete)
                                    .put("allowArtifacts", allowArtifacts).put("allowModels", allowModels)
                                    .put("allowSearch", allowSearch).put("allowLogs", allowLogs)
                                    .put("allowHostControl", allowHostControl)
                                    .put("hostname", KompileHomeIdentity.localHostname())
                                    .put("mountIdentity", mounts.mountIdentity());
                            try {
                                result.put("homeId", KompileHomeIdentity.loadOrCreate(mounts.scopeRoot()).homeId());
                            } catch (IOException ignored) { }
                            attachBackendMetadata(resolveInstallRootFor(mounts.scopeRoot()), result);
                            result.set("components", SyncProtocol.mapper().valueToTree(components));
                            result.set("searchableComponents", SyncProtocol.mapper().valueToTree(effectiveSearchable));
                            return result;
                        }
                        case "agents": {
                            var result = SyncProtocol.ok(id); var agents = result.putArray("agents");
                            for (var agent : coordination.queryAgents()) agents.addObject()
                                    .put("sessionId", agent.getSessionId()).put("agentName", agent.getAgentName());
                            return result;
                        }
                        case "send": {
                            String target = required(request, "targetSessionId");
                            if (coordination.queryAgents().stream().noneMatch(a -> target.equals(a.getSessionId())))
                                throw new IOException("Target is not active in this project.");
                            String sender = required(request, "senderSessionId");
                            if (!sender.matches("[A-Za-z0-9._-]{1,160}")) throw new IOException("Invalid sender.");
                            var envelope = SyncProtocol.mapper().createObjectNode().put("untrustedPeerMessage", true)
                                    .put("senderSessionId", sender).put("message", bounded(request, "message", 60_000))
                                    .put("replyTo", request.path("replyTo").asText(""));
                            var delivered = coordination.sendMessage(target, "peer", envelope.toString(), null);
                            return SyncProtocol.ok(id).put("messageId", delivered.getMessageId())
                                    .put("delivery", "durable_mailbox").put("note", "Agent must poll its inbox; delivery does not wake a model turn.");
                        }
                        case "judge":
                            if (!allowJudge) throw new IOException("Remote judge disabled.");
                            return effectiveJudge.apply(request);
                        case SyncProtocol.OP_HELLO, SyncProtocol.OP_INVENTORY, SyncProtocol.OP_FETCH, SyncProtocol.OP_APPLY:
                            if (!allowDelete && "delete".equals(request.path("action").asText())) throw new IOException("Remote deletion disabled.");
                            if (SyncProtocol.OP_APPLY.equals(op)) {
                                effectiveLock.lock();
                                try {
                                    if (sync == null) sync = SyncServeHandler.create(mounts, components, null);
                                    return sync.handle(request);
                                } finally {
                                    effectiveLock.unlock();
                                }
                            }
                            if (sync == null) sync = SyncServeHandler.create(mounts, components, null);
                            return sync.handle(request);
                        default: return SyncProtocol.error(id, "Unsupported peer operation.");
                    }
                } catch (Exception e) {
                    if ((PeerArtifactHandler.isArtifactOp(op) || PeerSearchHandler.isSearchOp(op)
                            || PeerModelHandler.isModelOp(op) || PeerLogHandler.isLogOp(op))
                            && e.getMessage() != null && !e.getMessage().isBlank()) {
                        return SyncProtocol.error(id, e.getMessage());
                    }
                    return SyncProtocol.error(id, "Peer operation rejected.");
                }
            }
            @Override public void close() {
                if (artifacts != null) artifacts.close();
                if (sync != null) sync.close();
            }
        };
    }
    private static ObjectNode judge(JsonNode request, Path project) throws Exception {
        HarnessConfig config = HarnessConfig.load(SyncProtocol.mapper());
        if (!config.isJudgeGlobalEnabled()) throw new IOException("Judge globally disabled.");
        JudgeLlmEvaluator evaluator = new JudgeLlmEvaluator(
                ai.kompile.cli.main.chat.harness.JudgeBackendFactory.create(config, SyncProtocol.mapper(), project), SyncProtocol.mapper());
        try {
            if (!evaluator.isAvailable()) throw new IOException("Judge unavailable.");
            var metrics = TurnMetrics.builder().sessionId("peer-advisory").agentName("peer")
                    .taskPrompt(bounded(request, "prompt", 16_384)).agentOutput(bounded(request, "output", 65_536)).build();
            var evaluation = new java.util.concurrent.FutureTask<>(() -> evaluator.evaluate(metrics, "general", "peer"));
            Thread thread = new Thread(evaluation, "peer-advisory-judge"); thread.setDaemon(true); thread.start();
            ai.kompile.cli.main.chat.harness.JudgeDimensions verdict;
            try { verdict = evaluation.get(45, java.util.concurrent.TimeUnit.SECONDS); }
            finally { evaluation.cancel(true); }
            if (verdict.isError()) throw new IOException("Judge failed.");
            var result = SyncProtocol.ok(request.path("id").asInt()).put("advisory", true);
            result.set("verdict", SyncProtocol.mapper().valueToTree(verdict)); return result;
        } finally { evaluator.close(); }
    }
    private ObjectNode search(JsonNode args) throws Exception {
        String query = required(args, "query");
        String peerFilter = args.hasNonNull("peer") ? args.path("peer").asText("all") : "all";
        boolean includeLocal = args.path("includeLocal").asBoolean(true);
        int limit = Math.max(1, Math.min(args.path("limit").asInt(20), 100));
        ObjectNode req = SyncProtocol.mapper().createObjectNode()
                .put("query", query)
                .put("limit", limit)
                .put("regex", args.path("regex").asBoolean(false))
                .put("caseSensitive", args.path("caseSensitive").asBoolean(false));
        if (args.hasNonNull("components")) {
            req.set("components", SyncProtocol.mapper().valueToTree(components(args)));
        }
        for (String field : List.of("memoryType", "agent", "project", "since", "until")) {
            if (args.hasNonNull(field) && !args.path(field).asText().isBlank()) {
                req.put(field, args.path(field).asText());
            }
        }
        PeerSearchClient.SearchResult result = PeerSearchClient.search(home, workDir, peerFilter, includeLocal, req);
        return PeerSearchClient.toJsonResult(query, result, limit);
    }
    private ObjectNode readPeer(JsonNode args) throws Exception {
        String peerName = required(args, "peer");
        String component = required(args, "component");
        String path = required(args, "path");
        String scope = args.path("scope").asText("global");
        int offset = args.path("offset").asInt(1);
        int limit = args.path("limit").asInt(200);
        return PeerSearchClient.readFromPeer(home, peerName, component, path, scope, offset, limit);
    }
    private static List<String> searchableComponents(JsonNode args, List<String> syncComponents) {
        var combined = new java.util.LinkedHashSet<>(syncComponents);
        if (args.hasNonNull("searchComponents")) {
            if (!args.path("searchComponents").isArray()) throw new IllegalArgumentException("searchComponents must be an array");
            var raw = new java.util.ArrayList<String>();
            args.path("searchComponents").forEach(n -> raw.add(n.asText()));
            combined.addAll(SyncCatalog.validate(raw));
        }
        return List.copyOf(combined);
    }
    private ObjectNode remote(JsonNode args) throws Exception {
        String action = required(args, "action");
        if ("judge".equals(action)) confirm(args);
        var request = SyncProtocol.request(1, action);
        if ("send".equals(action)) request.put("senderSessionId", coordination.getSessionId())
                .put("targetSessionId", required(args, "targetSessionId")).put("message", bounded(args, "message", 60_000))
                .put("replyTo", args.path("replyTo").asText(""));
        if ("judge".equals(action)) request.put("prompt", bounded(args, "prompt", 16_384)).put("output", bounded(args, "output", 65_536));
        ObjectNode resp;
        try (PeerConnection connection = connection(args)) { resp = (ObjectNode) connection.request(request); }
        if ("status".equals(action) && resp != null && resp.path("ok").asBoolean(false)) {
            String peerName = args.path("peer").asText("");
            String peerFp = args.hasNonNull("address")
                    ? args.path("fingerprint").asText("")
                    : peers.loadPeer(peerName).map(p -> p.path("fingerprint").asText("")).orElse("");
            String remoteHomeId = resp.path("homeId").asText("");
            PeerIdentityGuard.Validation validation = PeerIdentityGuard.evaluateRemotePeer(home, peerFp, remoteHomeId);
            resp.put("selfPeer", validation.selfPeer());
            resp.put("validSyncPeer", validation.valid());
            if (!validation.valid() && validation.reason() != null) {
                resp.put("invalidReason", validation.reason());
            }
            if (!peerName.isBlank() && !args.hasNonNull("address")) {
                refreshStoredPeerMetadata(peerName, resp);
            }
        }
        return resp;
    }

    private ObjectNode remoteHostControl(JsonNode args) throws Exception {
        String action = required(args, "action");
        String op = switch (action) {
            case "host_processes" -> PeerHostControlHandler.OP_HOST_PROCESSES;
            case "host_enforcers" -> PeerHostControlHandler.OP_HOST_ENFORCERS;
            case "host_terminal" -> PeerHostControlHandler.OP_HOST_TERMINAL;
            case "host_companions" -> PeerHostControlHandler.OP_HOST_COMPANIONS;
            default -> throw new IllegalArgumentException("Unknown host control action: " + action);
        };
        String subAction = args.path("subAction").asText("").trim().toLowerCase(Locale.ROOT);
        if (List.of("kill", "cleanup", "config_set", "set_process", "set_build", "launch", "input", "stop", "remove")
                .contains(subAction)) {
            confirm(args);
        }
        ObjectNode request = SyncProtocol.request(1, op);
        if (!subAction.isEmpty()) {
            request.put("subAction", subAction);
        }
        var fields = args.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if (!List.of("action", "peer", "address", "fingerprint", "tokenFile", "confirmed").contains(key)) {
                request.set(key, entry.getValue().deepCopy());
            }
        }
        try (PeerConnection connection = connection(args)) {
            return (ObjectNode) connection.request(request);
        }
    }

    private ObjectNode peerArtifacts(JsonNode args) throws Exception {
        String name = required(args, "peer");
        Path localInstallRoot = resolveLocalInstallRoot();
        RemoteInstallProbe localProbe = RemoteInstallProbe.probeLocal(localInstallRoot);
        SyncArtifactDeployer.ArtifactInventory localInv = SyncArtifactDeployer.scanLocalArtifacts(localInstallRoot);
        SyncArtifactDeployer.PeerProbeResult remoteProbeResult;
        try (PeerConnection conn = connection(args)) {
            remoteProbeResult = SyncArtifactDeployer.probePeer(conn);
        }
        RemoteInstallProbe remoteProbe = remoteProbeResult.probe();
        SyncArtifactDeployer.ArtifactInventory remoteInv = remoteProbeResult.remoteInventory();

        // Keep saved peer metadata up to date after probing.
        ObjectNode probedMeta = SyncProtocol.mapper().createObjectNode()
                .put("platform", remoteProbe.platform())
                .put("backendProfile", remoteProbe.effectiveBackend())
                .put("installedBackend", remoteProbe.installedBackend())
                .put("detectedBackend", remoteProbe.detectedBackend())
                .put("installedVariant", remoteProbe.installedVariant())
                .put("allowArtifacts", remoteProbeResult.allowArtifacts());
        probedMeta.set("installedArtifacts", SyncProtocol.mapper().valueToTree(remoteInv.installedFamilies()));
        probedMeta.set("installedBackends", SyncProtocol.mapper().valueToTree(remoteInv.installedBackends()));
        probedMeta.set("installedPlugins", SyncProtocol.mapper().valueToTree(remoteInv.installedPlugins()));
        if (!args.hasNonNull("address")) {
            refreshStoredPeerMetadata(name, probedMeta);
        }

        ObjectNode result = ok().put("peer", name);
        result.set("local", buildArtifactSideNode(localProbe, localInv, null));
        result.set("remote", buildArtifactSideNode(remoteProbe, remoteInv, remoteProbeResult.allowArtifacts()));
        result.set("availableFamilies", SyncProtocol.mapper().valueToTree(SyncCatalog.ARTIFACTS));
        return result;
    }

    private static ObjectNode buildArtifactSideNode(RemoteInstallProbe probe,
                                                    SyncArtifactDeployer.ArtifactInventory inv,
                                                    Boolean allowArtifacts) {
        ObjectNode node = SyncProtocol.mapper().createObjectNode()
                .put("platform", probe.platform())
                .put("backendProfile", probe.effectiveBackend())
                .put("installedBackend", probe.installedBackend())
                .put("detectedBackend", probe.detectedBackend())
                .put("installedVariant", probe.installedVariant())
                .put("installedVersion", probe.installedVersion());
        if (allowArtifacts != null) {
            node.put("allowArtifacts", allowArtifacts);
        }
        node.set("installedFamilies", SyncProtocol.mapper().valueToTree(inv.installedFamilies()));
        node.set("installedBackends", SyncProtocol.mapper().valueToTree(inv.installedBackends()));
        node.set("installedPlugins", SyncProtocol.mapper().valueToTree(inv.installedPlugins()));
        ArrayNode filesArr = node.putArray("files");
        for (SyncArtifactDeployer.RemoteArtifactFile f : inv.files()) {
            filesArr.addObject()
                    .put("family", f.family())
                    .put("relativeDest", f.relativeDest())
                    .put("size", f.size())
                    .put("executable", f.executable())
                    .put("backendCoupled", f.backendCoupled());
        }
        return node;
    }

    private ObjectNode sync(JsonNode args) throws Exception {
        boolean dryRun = args.path("dryRun").asBoolean(true);
        if (!dryRun) confirm(args);
        String name = required(args, "peer");
        if (args.hasNonNull("address")) throw new IllegalArgumentException("Sync requires a registered peer; do not override its paired address.");
        ObjectNode peerRecord = peers.loadPeer(name).orElseThrow(() -> new IOException("Unknown peer."));
        PeerIdentityGuard.Validation storedCheck = PeerIdentityGuard.evaluateRemotePeer(
                home, peerRecord.path("fingerprint").asText(""), peerRecord.path("remoteHomeId").asText(""));
        if (!storedCheck.valid()) {
            throw new IOException("Refusing to sync with peer '" + name + "': " + storedCheck.reason());
        }
        List<String> artifactFamilies = artifacts(args);
        boolean artifactsOnly = args.path("artifactsOnly").asBoolean(false);
        if (artifactsOnly && artifactFamilies.isEmpty()) {
            throw new IllegalArgumentException("artifactsOnly requires artifacts.");
        }

        ObjectNode artifactSummary = null;
        if (!artifactFamilies.isEmpty()) {
            artifactSummary = syncArtifacts(args, artifactFamilies, dryRun);
            if (artifactsOnly) {
                ObjectNode out = ok().put("dryRun", dryRun);
                out.set("artifacts", artifactSummary);
                return out;
            }
        }

        List<String> components = components(args);
        boolean delete = args.path("allowDelete").asBoolean(false);
        var direction = SyncSession.Direction.valueOf(args.path("direction").asText("both").toUpperCase(java.util.Locale.ROOT));
        var scope = SyncScope.global();
        var mounts = SyncPaths.configured(home, SyncScope.GLOBAL, args.hasNonNull("userHome") ? Path.of(required(args, "userHome")) : null);
        var inventory = SyncInventoryScanner.scan(mounts, components);
        var baseline = peers.loadBaseline(name, scope);
        try (var session = new SyncSession(connection(args), inventory, baseline, mounts::read, null)) {
            session.handshake();
            String peerPin = peerRecord.path("fingerprint").asText().toLowerCase(java.util.Locale.ROOT);
            PeerIdentityGuard.Validation liveCheck = PeerIdentityGuard.evaluateRemotePeer(
                    home, peerPin, session.remoteHomeId());
            if (!liveCheck.valid()) {
                throw new IOException("Refusing to sync with peer '" + name + "': " + liveCheck.reason());
            }
            String identity = SyncSession.sha256((mounts.mountIdentity() + "\n" + session.remoteMountIdentity() + "\n" + peerPin)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            peers.validateBaselineMounts(name, scope, identity);
            var remote = session.remoteInventory(SyncScope.GLOBAL, components);
            for (var entries : remote.values()) for (var entry : entries) mounts.resolve(entry);
            var plan = SyncCommand.autoResolveMemoryIndexConflict(session.computePlan(delete), mounts);
            String conflict = args.path("conflict").asText("abort");
            if (!List.of("abort", "local", "remote").contains(conflict)) throw new IllegalArgumentException("Invalid conflict policy.");
            if (plan.hasConflicts() && !"abort".equals(conflict)) plan = SyncCommand.resolveConflicts(plan, "remote".equals(conflict), delete);
            var result = ok().put("dryRun", dryRun).put("hasConflicts", plan.hasConflicts());
            if (artifactSummary != null) result.set("artifacts", artifactSummary);
            var items = result.putArray("plan");
            for (var item : plan.items()) items.addObject().put("path", item.entry().packagePath()).put("action", item.action().name());
            result.set("notes", SyncProtocol.mapper().valueToTree(plan.notes()));
            if (plan.hasConflicts()) return result.put("ok", false).put("error", "Conflicts detected; no writes applied.");
            if (!dryRun) {
                SyncPlan selected = plan;
                session.apply(plan, new SyncSession.LocalSink() {
                    @Override public void write(SyncEntry entry, byte[] bytes) throws IOException {
                        mounts.checkUnchanged(entry, SyncCommand.plannedLocalHash(selected, entry)); mounts.write(entry, bytes);
                    }
                    @Override public void delete(SyncEntry entry) throws IOException {
                        mounts.checkUnchanged(entry, SyncCommand.plannedLocalHash(selected, entry)); mounts.delete(entry);
                    }
                }, direction, delete);
                SyncCommand.reconcileMemoriesAfterApply(plan, mounts, direction, delete, baseline, name, scope, peers, identity);
            }
            return result.put("warning", "Selected snapshots may contain secrets. Close writers first: files are replaced, not merged. Active session judge controls are never transferred.");
        }
    }
    private ObjectNode syncArtifacts(JsonNode args, List<String> artifactFamilies, boolean dryRun) throws Exception {
        Path localInstallRoot = resolveLocalInstallRoot();
        RemoteInstallProbe localProbe = RemoteInstallProbe.probeLocal(localInstallRoot);
        String requestedBackend = args.path("backend").asText("auto");
        String rawDirection = args.path("direction").asText("both").trim().toLowerCase(Locale.ROOT);
        boolean isPull = "pull".equals(rawDirection);
        Path explicitRepo = args.hasNonNull("fromRepo") ? Path.of(required(args, "fromRepo")) : null;
        Path repoRoot = isPull ? null : SyncArtifactDeployer.detectLocalRepo(explicitRepo);
        try (PeerConnection conn = connection(args)) {
            SyncArtifactDeployer.PeerProbeResult probeResult = SyncArtifactDeployer.probePeer(conn);
            SyncArtifactDeployer.DeploymentPlan artifactPlan = isPull
                    ? SyncArtifactDeployer.planPullFromPeer(artifactFamilies, requestedBackend, localProbe, probeResult)
                    : SyncArtifactDeployer.plan(
                            artifactFamilies, requestedBackend, localInstallRoot, localProbe, probeResult.probe(), repoRoot, false);
            ObjectNode summary = SyncProtocol.mapper().createObjectNode()
                    .put("direction", isPull ? "pull" : "push")
                    .put("strategy", artifactPlan.strategy().name())
                    .put("localPlatform", localProbe.platform())
                    .put("localBackend", localProbe.effectiveBackend())
                    .put("remotePlatform", probeResult.probe().platform())
                    .put("remoteBackend", probeResult.probe().effectiveBackend())
                    .put("targetPlatform", artifactPlan.targetPlatform())
                    .put("targetBackend", artifactPlan.targetBackend())
                    .put("remoteAllowArtifacts", probeResult.allowArtifacts())
                    .put("reason", artifactPlan.reason());
            summary.set("remoteInstalledFamilies", SyncProtocol.mapper().valueToTree(probeResult.remoteInventory().installedFamilies()));
            summary.set("remoteInstalledBackends", SyncProtocol.mapper().valueToTree(probeResult.remoteInventory().installedBackends()));
            summary.set("remoteInstalledPlugins", SyncProtocol.mapper().valueToTree(probeResult.remoteInventory().installedPlugins()));
            var plannedArray = summary.putArray("items");
            for (var item : artifactPlan.items()) {
                plannedArray.addObject()
                        .put("family", item.spec().family())
                        .put("dest", item.spec().relativeDest())
                        .put("source", isPull ? ("peer:" + item.spec().relativeDest())
                                : (item.localSource() != null ? item.localSource().toString() : "<build>"));
            }
            if (!dryRun) {
                if (isPull) {
                    var log = summary.putArray("pulled");
                    SyncArtifactDeployer.executePeerPull(artifactPlan, localInstallRoot, conn, line -> log.add(line.trim()));
                } else {
                    if (!probeResult.allowArtifacts()) {
                        throw new IOException("Peer listener does not allow runtime artifact writes; restart peer listener with --allow-artifacts.");
                    }
                    var log = summary.putArray("deployed");
                    SyncArtifactDeployer.executePeer(artifactPlan, probeResult.probe(), conn, repoRoot, line -> log.add(line.trim()));
                }
            }
            return summary;
        }
    }

    private Path resolveLocalInstallRoot() {
        return resolveInstallRootFor(home);
    }

    private static Path resolveInstallRootFor(Path scopeHome) {
        if (Files.isDirectory(scopeHome.resolve("lib"))
                || Files.isDirectory(scopeHome.resolve("extensions"))
                || Files.isRegularFile(scopeHome.resolve("bin/kompile"))
                || Files.isRegularFile(scopeHome.resolve(".dist-info.json"))) {
            return scopeHome;
        }
        Path defaultHome = KompileHomeIdentity.canonicalize(KompileHome.homeDirectory().toPath());
        if (!KompileHomeIdentity.canonicalize(scopeHome).equals(defaultHome)) {
            return scopeHome;
        }
        return KompileHome.installDirectory().toPath();
    }

    private static void attachBackendMetadata(Path installRoot, ObjectNode target) {
        RemoteInstallProbe probe = RemoteInstallProbe.probeLocal(installRoot);
        SyncArtifactDeployer.ArtifactInventory inv = SyncArtifactDeployer.scanLocalArtifacts(installRoot);
        target.put("platform", probe.platform());
        target.put("backendProfile", probe.effectiveBackend());
        target.put("installedBackend", probe.installedBackend());
        target.put("detectedBackend", probe.detectedBackend());
        if (!probe.installedVariant().isBlank()) {
            target.put("installedVariant", probe.installedVariant());
        }
        target.set("installedArtifacts", SyncProtocol.mapper().valueToTree(inv.installedFamilies()));
        target.set("installedBackends", SyncProtocol.mapper().valueToTree(inv.installedBackends()));
        target.set("installedPlugins", SyncProtocol.mapper().valueToTree(inv.installedPlugins()));
    }

    private static void recordRemoteBackendMetadata(ObjectNode peerRecord, JsonNode remotePayload) {
        if (remotePayload == null || !remotePayload.isObject()) return;
        String platform = remotePayload.path("platform").asText("").trim();
        if (!platform.isEmpty()) peerRecord.put("remotePlatform", platform);
        String backend = remotePayload.path("backendProfile").asText("").trim();
        if (!backend.isEmpty()) peerRecord.put("remoteBackendProfile", backend);
        String installedBackend = remotePayload.path("installedBackend").asText("").trim();
        if (!installedBackend.isEmpty()) peerRecord.put("remoteInstalledBackend", installedBackend);
        String detectedBackend = remotePayload.path("detectedBackend").asText("").trim();
        if (!detectedBackend.isEmpty()) peerRecord.put("remoteDetectedBackend", detectedBackend);
        String variant = remotePayload.path("installedVariant").asText("").trim();
        if (!variant.isEmpty()) peerRecord.put("remoteInstalledVariant", variant);
        if (remotePayload.has("allowArtifacts")) {
            peerRecord.put("remoteAllowArtifacts", remotePayload.path("allowArtifacts").asBoolean(false));
        }
        if (remotePayload.has("installedArtifacts") && remotePayload.path("installedArtifacts").isArray()) {
            peerRecord.set("remoteInstalledArtifacts", remotePayload.path("installedArtifacts").deepCopy());
        }
        if (remotePayload.has("installedBackends") && remotePayload.path("installedBackends").isArray()) {
            peerRecord.set("remoteInstalledBackends", remotePayload.path("installedBackends").deepCopy());
        }
        if (remotePayload.has("installedPlugins") && remotePayload.path("installedPlugins").isArray()) {
            peerRecord.set("remoteInstalledPlugins", remotePayload.path("installedPlugins").deepCopy());
        }
        if (remotePayload.has("components") && remotePayload.path("components").isArray()) {
            peerRecord.set("remoteComponents", remotePayload.path("components").deepCopy());
        }
        if (remotePayload.has("searchableComponents") && remotePayload.path("searchableComponents").isArray()) {
            peerRecord.set("remoteSearchableComponents", remotePayload.path("searchableComponents").deepCopy());
        }
    }

    private static void copyPeerBackendMetadata(ObjectNode peerRecord, ObjectNode target) {
        for (String field : List.of("remotePlatform", "remoteBackendProfile", "remoteInstalledBackend",
                "remoteDetectedBackend", "remoteInstalledVariant")) {
            String val = peerRecord.path(field).asText("").trim();
            if (!val.isEmpty()) target.put(field, val);
        }
        if (peerRecord.has("remoteAllowArtifacts")) {
            target.put("remoteAllowArtifacts", peerRecord.path("remoteAllowArtifacts").asBoolean(false));
        }
        for (String arrField : List.of("remoteInstalledArtifacts", "remoteInstalledBackends",
                "remoteInstalledPlugins", "remoteComponents", "remoteSearchableComponents")) {
            if (peerRecord.has(arrField) && peerRecord.path(arrField).isArray()) {
                target.set(arrField, peerRecord.path(arrField).deepCopy());
            }
        }
    }

    private void refreshStoredPeerMetadata(String peerName, JsonNode remotePayload) {
        try {
            Optional<ObjectNode> existingOpt = peers.loadPeer(peerName);
            if (existingOpt.isEmpty()) return;
            ObjectNode updated = existingOpt.get().deepCopy();
            String remoteHostname = remotePayload.path("hostname").asText("").trim();
            if (!remoteHostname.isEmpty()) updated.put("remoteHostname", remoteHostname);
            String remoteHomeId = remotePayload.path("homeId").asText("").trim();
            if (!remoteHomeId.isEmpty()) updated.put("remoteHomeId", remoteHomeId);
            recordRemoteBackendMetadata(updated, remotePayload);
            peers.savePeer(peerName, updated);
        } catch (IOException ignored) {
            // Best-effort metadata cache refresh.
        }
    }
    static List<String> artifacts(JsonNode args) {
        if (!args.hasNonNull("artifacts")) return List.of();
        if (!args.path("artifacts").isArray()) throw new IllegalArgumentException("artifacts must be an array");
        var values = new java.util.ArrayList<String>(); args.path("artifacts").forEach(n -> values.add(n.asText()));
        return SyncCatalog.validateArtifacts(values);
    }
    private PeerConnection connection(JsonNode args) throws Exception {
        JsonNode peer = args.hasNonNull("address") ? args : peers.loadPeer(required(args, "peer")).orElseThrow(() -> new IOException("Unknown peer."));
        return new PeerConnection(required(peer, "address"), required(peer, "fingerprint"), PeerTls.readSecret(Path.of(required(peer, "tokenFile"))));
    }
    static List<String> components(JsonNode args) {
        if (!args.hasNonNull("components")) return SyncCatalog.DEFAULT_COMPONENTS;
        if (!args.path("components").isArray()) throw new IllegalArgumentException("components must be an array");
        var values = new java.util.ArrayList<String>(); args.path("components").forEach(n -> values.add(n.asText()));
        return SyncCatalog.validate(values);
    }
    static ObjectNode ok() { return SyncProtocol.mapper().createObjectNode().put("ok", true); }
    static String required(JsonNode args, String key) {
        if (!args.path(key).isTextual() || args.path(key).asText().isBlank()) throw new IllegalArgumentException("Required: " + key);
        return args.path(key).asText();
    }
    private static String bounded(JsonNode args, String key, int bytes) {
        String value = required(args, key);
        if (value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > bytes) throw new IllegalArgumentException(key + " exceeds byte limit " + bytes);
        return value;
    }
    private static Path path(JsonNode args, String key, Path fallback) { return args.hasNonNull(key) ? Path.of(required(args, key)) : fallback; }
    private static void confirm(JsonNode args) {
        if (!args.path("confirmed").isBoolean() || !args.path("confirmed").booleanValue())
            throw new IllegalArgumentException("Explicit operator authorization required: confirmed=true / --yes.");
    }
}
