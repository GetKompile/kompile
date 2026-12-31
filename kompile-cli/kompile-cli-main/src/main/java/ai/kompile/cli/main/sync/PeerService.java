package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.gc.KnownProjects;
import ai.kompile.cli.common.kourier.KourierScheduleRunner;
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
import java.net.InetAddress;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/** Shared CLI/chat/MCP peer API; no web app, remote shell, or remote judge-control mutation. */
public final class PeerService {
    static final String OP_REGISTER_PEER = "register_peer";
    static final String LISTENER_CONFIG_FILENAME = "listener-config.json";
    private static final Map<Path, PeerServer> SERVERS = new ConcurrentHashMap<>();
    private static final Map<Path, PeerDiscovery.Broadcaster> BROADCASTERS = new ConcurrentHashMap<>();
    private static final Map<Path, PeerReconnector> RECONNECTORS = new ConcurrentHashMap<>();
    private static final Map<Path, KourierScheduleRunner> KOURIER_RUNNERS = new ConcurrentHashMap<>();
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
        if ("listen".equals(action)) {
            return listen(args);
        }
        return executeClientAction(args);
    }

    /**
     * Executes all peer actions except {@code listen}. Keeping listener startup out of this entry
     * point prevents mobile AOT native-image analysis from pulling server-only handlers (such as
     * desktop subagent execution and its full CLI tool registry) into mobile binaries.
     */
    public ObjectNode executeClientAction(JsonNode args) throws Exception {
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
                    if (peer.path("reciprocal").asBoolean(false)) item.put("reciprocal", true);
                    if (peer.path("inboundOnly").asBoolean(false)) item.put("inboundOnly", true);
                    String remoteAddress = peer.path("remoteAddress").asText("");
                    if (!remoteAddress.isBlank()) item.put("remoteAddress", remoteAddress);
                    String lastSeenAt = peer.path("lastSeenAt").asText("");
                    if (!lastSeenAt.isBlank()) item.put("lastSeenAt", lastSeenAt);
                    String reciprocalNote = peer.path("reciprocalNote").asText("");
                    if (!reciprocalNote.isBlank()) item.put("reciprocalNote", reciprocalNote);
                    copyPeerBackendMetadata(peer, item);
                    if (validation.duplicateOf() != null) item.put("duplicateOf", validation.duplicateOf());
                    if (!validation.valid() && validation.reason() != null) item.put("invalidReason", validation.reason());
                }
                attachLocalIdentity(result);
                yield result;
            }
            case "remove" -> {
                confirm(args);
                String targetPeer = args.path("peer").asText("").trim();
                if (targetPeer.isEmpty()) targetPeer = args.path("name").asText("").trim();
                if (targetPeer.isEmpty()) throw new IllegalArgumentException("Required: peer");
                yield ok().put("removed", peers.deletePeer(targetPeer));
            }
            case "test" -> {
                ObjectNode statusArgs = args.isObject() ? ((ObjectNode) args).deepCopy() : SyncProtocol.mapper().createObjectNode();
                statusArgs.put("action", "status");
                if (!statusArgs.hasNonNull("peer") && statusArgs.hasNonNull("name")) {
                    statusArgs.put("peer", statusArgs.path("name").asText(""));
                }
                yield remote(statusArgs);
            }
            case "listen" -> throw new UnsupportedOperationException(
                    "Hosting a peer listener is not supported in client-only mode.");
            case "stop" -> stopListener(args);
            case "local_status" -> localStatus();
            case "discover" -> discover(args);
            case "reconnect" -> reconnect(args);
            case "artifacts" -> peerArtifacts(args);
            case "models" -> peerModels(args);
            case "logs" -> peerLogs(args);
            case "log" -> peerLogRead(args);
            case "chats" -> peerChats(args);
            case "chat_read", "chat-read" -> peerChatRead(args);
            case "chat_resume", "chat-resume" -> peerChatResume(args);
            case "kourier_snapshot", "kourier-snapshot" -> peerKourierSnapshot(args);
            case "kourier_schedule_upsert", "kourier-schedule-upsert" -> peerKourierScheduleUpsert(args);
            case "kourier_schedule_action", "kourier-schedule-action" -> peerKourierScheduleAction(args);
            case "kourier_inbox_ack", "kourier-inbox-ack" -> peerKourierInboxAck(args);
            case "kourier_session_prompt", "kourier-session-prompt" -> peerKourierSessionPrompt(args);
            case "evals" -> peerEvals(args);
            case "eval_categories", "eval-categories" -> peerEvalCategories(args);
            case "eval_leaderboard", "eval-leaderboard" -> peerEvalLeaderboard(args);
            case "eval_report", "eval-report" -> peerEvalReport(args);
            case "resources" -> peerResources(args);
            case "schedule" -> peerSchedule(args);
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
            case "host_processes", "host_enforcers", "host_terminal", "host_companions", "host_computer" -> remoteHostControl(args);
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

    private ObjectNode peerKourierSnapshot(JsonNode args) throws IOException {
        String peerScope = args.path("peer").asText("all").trim();
        long sinceMs = Math.max(0L, args.path("sinceMs").asLong(0L));
        int limit = args.path("limit").asInt(120);
        return PeerKourierClient.fetchFederatedSnapshots(home, peerScope, sinceMs, limit);
    }

    private ObjectNode peerKourierScheduleUpsert(JsonNode args) throws IOException {
        String peerName = required(args, "peer");
        JsonNode schedule = args.has("schedule") && args.get("schedule").isObject()
                ? args.get("schedule")
                : (args.has("payload") && !args.path("payload").asText("").isBlank()
                        ? SyncProtocol.mapper().readTree(args.path("payload").asText())
                        : null);
        if (schedule == null || !schedule.isObject()) {
            throw new IllegalArgumentException("schedule JSON payload is required.");
        }
        return PeerKourierClient.upsertPeerSchedule(home, peerName, schedule);
    }

    private ObjectNode peerKourierScheduleAction(JsonNode args) throws IOException {
        String peerName = required(args, "peer");
        String scheduleId = required(args, "scheduleId");
        String subAction = required(args, "scheduleAction");
        return PeerKourierClient.actionPeerSchedule(home, peerName, scheduleId, subAction);
    }

    private ObjectNode peerKourierInboxAck(JsonNode args) throws IOException {
        String peerName = required(args, "peer");
        String itemId = args.path("itemId").asText("");
        String messageId = args.path("messageId").asText("");
        String state = args.path("state").asText("ACKED");
        long snoozeUntilMs = args.path("snoozeUntilMs").asLong(0L);
        return PeerKourierClient.ackPeerInbox(home, peerName, itemId, messageId, state, snoozeUntilMs);
    }

    private ObjectNode peerKourierSessionPrompt(JsonNode args) throws IOException {
        String peerName = required(args, "peer");
        String sessionId = required(args, "sessionId");
        String prompt = required(args, "prompt");
        String source = args.path("source").asText("kourier");
        boolean resumeIfIdle = args.path("resumeIfIdle").asBoolean(true);
        String workingDirectory = optText(args, "workingDirectory");
        return PeerKourierClient.sendPeerSessionPrompt(home, peerName, sessionId, prompt, source, resumeIfIdle, workingDirectory);
    }

    private ObjectNode peerEvals(JsonNode args) {
        String peerScope = args.path("peer").asText("all").trim();
        if (peerScope.isEmpty()) peerScope = "all";
        Double minScore = args.hasNonNull("minScore") && args.get("minScore").isNumber()
                ? args.get("minScore").asDouble() : null;
        var filter = new ai.kompile.cli.main.chat.harness.eval.EvalTrackerStore.QueryFilter(
                optText(args, "category"),
                optText(args, "family"),
                optText(args, "suite"),
                optText(args, "model"),
                optText(args, "provider"),
                null,
                optText(args, "source"),
                optText(args, "query"),
                minScore,
                optText(args, "sortBy"),
                args.path("limit").asInt(100),
                Math.max(0, args.path("offset").asInt(0)));
        return PeerEvalClient.browseTracker(home, workDir, peerScope, filter);
    }

    private ObjectNode peerEvalCategories(JsonNode args) {
        String peerScope = args.path("peer").asText("all").trim();
        return PeerEvalClient.listCategories(home, workDir, peerScope.isEmpty() ? "all" : peerScope);
    }

    private ObjectNode peerEvalLeaderboard(JsonNode args) {
        String peerScope = args.path("peer").asText("all").trim();
        int limit = args.path("limit").asInt(50);
        return PeerEvalClient.leaderboard(home, workDir, optText(args, "category"),
                peerScope.isEmpty() ? "all" : peerScope, limit);
    }

    private ObjectNode peerEvalReport(JsonNode args) throws IOException {
        String peerName = args.path("peer").asText("local").trim();
        String reportId = args.path("reportId").asText(args.path("path").asText("")).trim();
        if (reportId.isEmpty()) {
            throw new IllegalArgumentException("reportId is required for peer eval_report.");
        }
        return PeerEvalClient.fetchReport(home, workDir, peerName, reportId);
    }

    private ObjectNode peerResources(JsonNode args) {
        String peerScope = args.path("peer").asText("all").trim();
        var res = PeerEvalClient.probeAllResources(home, workDir, coordination,
                peerScope.isEmpty() ? "all" : peerScope);
        return PeerEvalClient.resourcesToJson(res);
    }

    private ObjectNode peerSchedule(JsonNode args) {
        String taskType = args.path("taskType").asText(args.path("category").asText("")).trim();
        if (taskType.isEmpty()) {
            throw new IllegalArgumentException("taskType (or category) is required for peer schedule.");
        }
        List<String> allowed = new java.util.ArrayList<>();
        if (args.path("allowedPeers").isArray()) {
            args.path("allowedPeers").forEach(n -> { if (n.isTextual() && !n.asText().isBlank()) allowed.add(n.asText().trim()); });
        } else {
            String singlePeer = optText(args, "peer");
            if (singlePeer != null && !"all".equalsIgnoreCase(singlePeer)) {
                allowed.add(singlePeer);
            }
        }
        List<String> excluded = new java.util.ArrayList<>();
        if (args.path("excludedPeers").isArray()) {
            args.path("excludedPeers").forEach(n -> { if (n.isTextual() && !n.asText().isBlank()) excluded.add(n.asText().trim()); });
        }
        var req = new PeerTaskScheduler.ScheduleRequest(
                taskType,
                args.path("localOnly").asBoolean(false),
                optText(args, "model"),
                optText(args, "provider"),
                allowed,
                excluded,
                args.hasNonNull("minScore") && args.get("minScore").isNumber() ? args.get("minScore").asDouble() : null,
                args.hasNonNull("minFreeVramMb") && args.get("minFreeVramMb").isNumber() ? args.get("minFreeVramMb").asLong() : null,
                args.hasNonNull("minFreeRamMb") && args.get("minFreeRamMb").isNumber() ? args.get("minFreeRamMb").asLong() : null,
                args.hasNonNull("maxCpuLoad") && args.get("maxCpuLoad").isNumber() ? args.get("maxCpuLoad").asDouble() : null,
                args.hasNonNull("weightQuality") && args.get("weightQuality").isNumber() ? args.get("weightQuality").asDouble() : null,
                args.hasNonNull("weightAvailability") && args.get("weightAvailability").isNumber() ? args.get("weightAvailability").asDouble() : null,
                args.hasNonNull("weightPerformance") && args.get("weightPerformance").isNumber() ? args.get("weightPerformance").asDouble() : null,
                args.path("limit").asInt(10));
        return PeerTaskScheduler.toJson(PeerTaskScheduler.schedule(home, workDir, coordination, req));
    }

    private static String optText(JsonNode args, String key) {
        if (args == null || !args.hasNonNull(key)) return null;
        String v = args.get(key).asText("").trim();
        return v.isEmpty() ? null : v;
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

    private ObjectNode peerChats(JsonNode args) throws IOException {
        String peerTarget = args.path("peer").asText("").trim();
        if (peerTarget.isEmpty()) peerTarget = "all";
        String source = args.path("source").asText("").trim();
        String query = args.path("query").asText("").trim();
        String projectFilter = args.path("projectFilter").asText("").trim();
        boolean includeNative = !args.has("includeNative") || args.path("includeNative").asBoolean(true);
        int limit = args.path("limit").asInt(50);
        return PeerChatClient.listFederatedChats(home, peerTarget, source, query, projectFilter, includeNative, limit);
    }

    private ObjectNode peerChatRead(JsonNode args) throws IOException {
        String peerName = required(args, "peer");
        String sessionId = args.path("chatSessionId").asText(
                args.path("sessionId").asText(
                        args.path("session").asText(args.path("path").asText("")))).trim();
        if (sessionId.isEmpty()) {
            throw new IllegalArgumentException("chatSessionId (or sessionId) is required for peer chat read.");
        }
        String source = args.path("source").asText("kompile").trim();
        int limit = args.path("limit").asInt(100);
        Integer before = args.has("before") && !args.path("before").isNull()
                ? args.path("before").asInt()
                : null;
        return PeerChatClient.readPeerChat(home, peerName, sessionId, source, limit, before);
    }

    private ObjectNode peerChatResume(JsonNode args) throws IOException {
        String peerName = required(args, "peer");
        String sessionId = args.path("chatSessionId").asText(
                args.path("sessionId").asText(
                        args.path("session").asText(args.path("path").asText("")))).trim();
        if (sessionId.isEmpty()) {
            throw new IllegalArgumentException("chatSessionId (or sessionId) is required for peer chat resume.");
        }
        String source = args.path("source").asText("kompile").trim();
        String projectArg = args.path("workingDirectory").asText(args.path("project").asText("")).trim();
        Path targetProjectDir = projectArg.isEmpty() ? workDir : Path.of(projectArg);
        boolean forceNew = args.path("forceNew").asBoolean(false);
        return PeerChatClient.resumePeerChat(home, peerName, sessionId, source, targetProjectDir, forceNew);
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

    public static final int DEFAULT_PEER_PORT = 7337;

    /**
     * Normalizes user-supplied peer addresses (including Tailscale MagicDNS hostnames like
     * {@code fedora.tail883e56.ts.net} or Tailscale IPs like {@code 100.64.1.2:7337}) into
     * canonical {@code tls://host:port} form.
     */
    public static String normalizePeerAddress(String rawAddress, String fallbackHost, int fallbackPort) {
        String addr = rawAddress == null ? "" : rawAddress.trim();
        if (addr.isEmpty() && fallbackHost != null && !fallbackHost.isBlank()) {
            String host = fallbackHost.trim();
            int port = fallbackPort > 0 ? fallbackPort : DEFAULT_PEER_PORT;
            addr = host.contains("://") ? host : (host.contains(":") && !host.startsWith("[") ? host : host + ":" + port);
        }
        if (addr.isEmpty()) {
            return "";
        }
        String withoutScheme = addr;
        if (withoutScheme.startsWith("tls://")) {
            withoutScheme = withoutScheme.substring("tls://".length());
        } else if (withoutScheme.startsWith("https://")) {
            withoutScheme = withoutScheme.substring("https://".length());
        } else if (withoutScheme.startsWith("http://")) {
            withoutScheme = withoutScheme.substring("http://".length());
        }
        // Strip trailing slash if pasted from a URL
        while (withoutScheme.endsWith("/")) {
            withoutScheme = withoutScheme.substring(0, withoutScheme.length() - 1);
        }
        if (withoutScheme.isEmpty()) {
            return "";
        }
        // Handle IPv6 bracketed form [addr]:port or [addr]
        if (withoutScheme.startsWith("[")) {
            int close = withoutScheme.indexOf(']');
            if (close > 0 && close + 1 < withoutScheme.length() && withoutScheme.charAt(close + 1) == ':') {
                return "tls://" + withoutScheme;
            }
            return "tls://" + withoutScheme + ":" + (fallbackPort > 0 ? fallbackPort : DEFAULT_PEER_PORT);
        }
        int lastColon = withoutScheme.lastIndexOf(':');
        int firstColon = withoutScheme.indexOf(':');
        if (lastColon > 0 && lastColon == firstColon) {
            return "tls://" + withoutScheme;
        }
        if (firstColon != lastColon) {
            // Bare IPv6 address without brackets
            return "tls://[" + withoutScheme + "]:" + (fallbackPort > 0 ? fallbackPort : DEFAULT_PEER_PORT);
        }
        return "tls://" + withoutScheme + ":" + (fallbackPort > 0 ? fallbackPort : DEFAULT_PEER_PORT);
    }

    private ObjectNode add(JsonNode args) throws Exception {
        confirm(args);
        String name = args.path("peer").asText("").trim();
        if (name.isEmpty()) {
            name = args.path("name").asText("").trim();
        }
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Required: peer");
        }
        String address = normalizePeerAddress(
                args.path("address").asText("").trim(),
                args.path("host").asText("").trim(),
                args.path("port").asInt(DEFAULT_PEER_PORT));
        String fingerprint = args.path("fingerprint").asText("").trim();
        String tokenFileRaw = args.path("tokenFile").asText("").trim();
        String rawToken = args.path("token").asText("").trim();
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

        Optional<ObjectNode> existingSameName = peers.loadPeer(name);
        if (existingSameName.isPresent() && !existingSameName.get().path("inboundOnly").asBoolean(false)) {
            throw new IOException("Peer exists; remove it explicitly before re-pairing.");
        }

        String remoteHomeId = "";
        String remoteHostname = "";
        JsonNode remoteMetadata = null;
        String discoveredToken = null;
        Path tokenFile;

        if (fingerprint.isBlank() || (tokenFileRaw.isBlank() && rawToken.isBlank())) {
            // Auto-pull fingerprint, connection token, homeId, hostname, and backend metadata over TLS.
            ObjectNode probed = PeerConnection.probeDiscovery(address);
            String probedFp = probed.path("fingerprint").asText("").trim();
            if (!fingerprint.isBlank() && !fingerprint.equalsIgnoreCase(probedFp)) {
                throw new IOException("Discovered peer fingerprint does not match the provided --fingerprint.");
            }
            fingerprint = probedFp;
            discoveredToken = !rawToken.isBlank() ? rawToken : probed.path("token").asText("").trim();
            remoteHomeId = probed.path("homeId").asText("").trim();
            remoteHostname = probed.path("hostname").asText("").trim();
            remoteMetadata = probed;
            autoDiscovered = true;
            tokenFile = null; // Saved only after self/duplicate validation passes.
        } else {
            String secret;
            if (!tokenFileRaw.isBlank()) {
                tokenFile = Path.of(tokenFileRaw).toAbsolutePath().normalize();
                secret = PeerTls.readSecret(tokenFile);
            } else {
                tokenFile = null;
                discoveredToken = rawToken;
                secret = rawToken;
            }
            PeerIdentityGuard.Validation preCheck = PeerIdentityGuard.evaluateRemotePeer(home, fingerprint, null);
            if (!preCheck.valid()) {
                throw new IOException("Cannot pair peer '" + name + "': " + preCheck.reason());
            }
            try (PeerConnection conn = new PeerConnection(address, fingerprint, secret)) {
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

        // If an inbound-only stub already existed under this name, only allow upgrading it when it refers to the same peer.
        if (existingSameName.isPresent()) {
            ObjectNode prev = existingSameName.get();
            String prevHomeId = prev.path("remoteHomeId").asText("").trim();
            String prevFp = prev.path("fingerprint").asText("").trim();
            boolean sameTarget = (!remoteHomeId.isBlank() && remoteHomeId.equals(prevHomeId))
                    || (!fingerprint.isBlank() && fingerprint.equalsIgnoreCase(prevFp));
            if (!sameTarget) {
                throw new IOException("Peer exists; remove it explicitly before re-pairing.");
            }
        }

        // Reject duplicate registrations pointing to the exact same remote Kompile home or TLS identity.
        Map<String, ObjectNode> existingPeers = new LinkedHashMap<>();
        for (String existing : peers.listPeers()) {
            peers.loadPeer(existing).ifPresent(p -> existingPeers.put(existing, p));
        }
        var peer = SyncProtocol.mapper().createObjectNode().put("name", name).put("address", address)
                .put("fingerprint", fingerprint)
                .put("addedAt", Instant.now().toString())
                .put("inboundOnly", false);
        if (autoDiscovered) peer.put("autoDiscovered", true);
        if (!remoteHomeId.isBlank()) peer.put("remoteHomeId", remoteHomeId);
        if (!remoteHostname.isBlank()) peer.put("remoteHostname", remoteHostname);
        if (remoteMetadata != null) {
            recordRemoteBackendMetadata(peer, remoteMetadata);
        }

        String replacedInboundAlias = null;
        PeerIdentityGuard.Validation dupCheck = PeerIdentityGuard.evaluateStoredPeer(home, name, peer, existingPeers);
        if (!dupCheck.valid()) {
            ObjectNode dupRecord = dupCheck.duplicateOf() != null ? existingPeers.get(dupCheck.duplicateOf()) : null;
            if (dupRecord != null && dupRecord.path("inboundOnly").asBoolean(false)) {
                replacedInboundAlias = dupCheck.duplicateOf();
            } else {
                throw new IOException("Cannot pair peer '" + name + "': " + dupCheck.reason());
            }
        }

        if (discoveredToken != null) {
            tokenFile = PeerTls.savePeerToken(home, name, discoveredToken);
        }
        peer.put("tokenFile", tokenFile.toString());

        peers.savePeer(name, peer);
        if (replacedInboundAlias != null && !replacedInboundAlias.equals(name)) {
            try { peers.deletePeer(replacedInboundAlias); } catch (IOException ignored) { }
        }

        // Bilateral automatic registration: announce this peer back to the remote listener over the authenticated TLS channel.
        ObjectNode reciprocal = registerWithRemotePeer(address, fingerprint, tokenFile);
        PeerReconnector activeReconnector = RECONNECTORS.get(home);
        if (activeReconnector != null) {
            activeReconnector.triggerImmediatePass();
        }

        ObjectNode out = ok().put("peer", name).put("address", address)
                .put("fingerprint", fingerprint)
                .put("tokenFile", tokenFile.toString())
                .put("autoDiscovered", autoDiscovered);
        if (!remoteHomeId.isBlank()) out.put("remoteHomeId", remoteHomeId);
        if (!remoteHostname.isBlank()) out.put("remoteHostname", remoteHostname);
        out.set("reciprocal", reciprocal);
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
                allowProviders = args.path("allowProviders").asBoolean(false),
                allowSearch = args.path("allowSearch").asBoolean(true),
                allowLogs = args.path("allowLogs").asBoolean(true),
                allowEvals = args.path("allowEvals").asBoolean(true),
                allowHostControl = args.path("allowHostControl").asBoolean(false),
                broadcast = args.path("broadcast").asBoolean(true);
        List<String> exposedProviders = parseStringList(args.path("exposedProviders"));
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

            boolean allowChats = allowSearch && searchableComponents.contains(SyncCatalog.TRANSCRIPTS);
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
                        .put("allowChats", allowChats)
                        .put("allowLogs", allowLogs)
                        .put("allowEvals", allowEvals)
                        .put("allowArtifacts", allowArtifacts)
                        .put("allowModels", allowModels)
                        .put("allowProviders", allowProviders)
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
            AtomicReference<Runnable> onServerClosed = new AtomicReference<>();
            PeerServer server;
            try {
                server = new PeerServer(bindHost, requestedPort,
                        PeerTls.serverContext(identity.resolve("identity.p12"), identity.resolve("password")),
                        tokenSecret,
                        () -> handler(mounts, components, coordination, judge, delete, allowArtifacts,
                                allowModels, allowProviders, exposedProviders, allowSearch, allowLogs, allowEvals, allowHostControl, searchableComponents, writeLock, null, null, null, workDir),
                        discoverySupplier,
                        () -> {
                            Runnable cleanup = onServerClosed.get();
                            if (cleanup != null) cleanup.run();
                        });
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
                        .put("allowProviders", allowProviders)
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
                    .put("identityDir", identity.toAbsolutePath().normalize().toString())
                    .put("project", workDir.toString())
                    .put("allowJudge", judge)
                    .put("allowDelete", delete)
                    .put("allowArtifacts", allowArtifacts)
                    .put("allowModels", allowModels)
                    .put("allowProviders", allowProviders)
                    .put("allowHostControl", allowHostControl)
                    .put("allowSearch", allowSearch)
                    .put("allowChats", allowChats)
                    .put("allowLogs", allowLogs)
                    .put("allowEvals", allowEvals)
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
            if (!exposedProviders.isEmpty()) {
                meta.set("exposedProviders", SyncProtocol.mapper().valueToTree(exposedProviders));
            }
            CountDownLatch exitLatch = new CountDownLatch(1);
            SERVERS.put(home, server);
            LISTENER_META.put(home, meta);
            LISTENER_LATCHES.put(home, exitLatch);
            writeListenerState(meta);
            if (args.path("persistConfig").asBoolean(true)) {
                saveListenerConfig(home, buildListenerConfigNode(meta, requestedPort, true));
            }
            PeerReconnector reconnector = new PeerReconnector(
                    home,
                    () -> SERVERS.get(home) == server && !server.isClosed(),
                    () -> buildLocalRegistrationRequest(2),
                    broadcast,
                    discoveryPort);
            RECONNECTORS.put(home, reconnector);
            KourierScheduleRunner kourierRunner = new KourierScheduleRunner(home);
            kourierRunner.start();
            KOURIER_RUNNERS.put(home, kourierRunner);
            final PeerDiscovery.Broadcaster finalBroadcaster = broadcaster;
            Runnable cleanupAction = () -> shutdownInProcessListener(
                    server, finalBroadcaster, reconnector, kourierRunner, exitLatch, selfPid);
            onServerClosed.set(cleanupAction);
            Runtime.getRuntime().addShutdownHook(new Thread(cleanupAction, "peer-shutdown"));
            if (parentPid > 1 && parentPid != selfPid) {
                Optional<ProcessHandle> parentHandle = ProcessHandle.of(parentPid);
                if (parentHandle.isEmpty() || !parentHandle.get().isAlive()) {
                    cleanupAction.run();
                } else {
                    parentHandle.get().onExit().thenRun(cleanupAction);
                }
            }
            var out = ok().put("pid", selfPid).put("port", server.port()).put("bind", bindHost)
                    .put("fingerprint", fp).put("homeId", homeIdentity.homeId())
                    .put("project", workDir.toString()).put("allowJudge", judge)
                    .put("allowDelete", delete)
                    .put("allowArtifacts", allowArtifacts).put("allowModels", allowModels)
                    .put("allowProviders", allowProviders)
                    .put("allowHostControl", allowHostControl).put("allowSearch", allowSearch)
                    .put("allowChats", allowChats).put("allowLogs", allowLogs).put("allowEvals", allowEvals)
                    .put("broadcast", broadcast).put("discoveryPort", discoveryPort)
                    .put("autoStart", args.path("persistConfig").asBoolean(true));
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
                                           PeerReconnector expectedReconnector,
                                           KourierScheduleRunner expectedKourierRunner,
                                           CountDownLatch expectedLatch,
                                           long selfPid) {
        synchronized (SERVERS) {
            if (SERVERS.remove(home, expectedServer)) {
                LISTENER_META.remove(home);
                if (expectedKourierRunner != null) {
                    KOURIER_RUNNERS.remove(home, expectedKourierRunner);
                    expectedKourierRunner.close();
                }
                if (expectedReconnector != null) {
                    RECONNECTORS.remove(home, expectedReconnector);
                    expectedReconnector.close();
                }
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
        readSavedListenerConfig(home).ifPresent(cfg ->
                result.put("autoStart", cfg.path("autoStart").asBoolean(false)));
        synchronized (SERVERS) {
            PeerServer server = SERVERS.get(home);
            if (server != null && !server.isClosed()) {
                result.put("listening", true);
                result.put("external", false);
                ObjectNode meta = LISTENER_META.get(home);
                if (meta != null) {
                    copyListenerFields(meta, result);
                } else {
                    result.put("port", server.port());
                    result.put("pid", ProcessHandle.current().pid());
                }
                PeerReconnector reconnector = RECONNECTORS.get(home);
                if (reconnector != null) {
                    result.set("reconnect", reconnector.snapshot());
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
        if (!args.path("preserveAutoStart").asBoolean(false)) {
            markListenerConfigStopped(home);
        }
        var result = ok();
        synchronized (SERVERS) {
            PeerServer server = SERVERS.remove(home);
            PeerDiscovery.Broadcaster broadcaster = BROADCASTERS.remove(home);
            PeerReconnector reconnector = RECONNECTORS.remove(home);
            KourierScheduleRunner kourierRunner = KOURIER_RUNNERS.remove(home);
            CountDownLatch latch = LISTENER_LATCHES.remove(home);
            if (kourierRunner != null) {
                kourierRunner.close();
            }
            if (reconnector != null) {
                reconnector.close();
            }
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
            if (server != null && !server.isClosed()) {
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

    public static Path listenerConfigFile(Path kompileHome) {
        return KompileHomeIdentity.canonicalize(kompileHome).resolve("peer").resolve(LISTENER_CONFIG_FILENAME);
    }

    /**
     * Reads the persisted desired listener configuration ({@code peer/listener-config.json}).
     * If absent, falls back to migrating a stale dead-PID {@code peer/listener.json} left behind
     * by an unclean server shutdown so auto-restart still recovers cleanly.
     */
    public static Optional<ObjectNode> readSavedListenerConfig(Path kompileHome) {
        Path canonical = KompileHomeIdentity.canonicalize(kompileHome);
        Path cfgFile = listenerConfigFile(canonical);
        if (Files.isRegularFile(cfgFile)) {
            try {
                JsonNode node = SyncProtocol.mapper().readTree(cfgFile.toFile());
                if (node instanceof ObjectNode obj) {
                    return Optional.of(obj);
                }
            } catch (IOException ignored) {
                // Fall through.
            }
        }
        // Fallback: uncleanly killed previous listener left listener.json behind.
        Path stateFile = canonical.resolve("peer").resolve("listener.json");
        if (Files.isRegularFile(stateFile)) {
            try {
                JsonNode node = SyncProtocol.mapper().readTree(stateFile.toFile());
                if (node instanceof ObjectNode obj && obj.path("port").asInt(0) > 0) {
                    long pid = obj.path("pid").asLong(-1L);
                    boolean alive = pid > 1 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
                    if (!alive) {
                        ObjectNode migrated = buildListenerConfigNode(obj, obj.path("port").asInt(7337), true);
                        saveListenerConfig(canonical, migrated);
                        return Optional.of(migrated);
                    }
                }
            } catch (IOException ignored) {
                // Ignore malformed state file.
            }
        }
        return Optional.empty();
    }

    /** Persists the desired peer listener configuration atomically to {@code peer/listener-config.json}. */
    public static void saveListenerConfig(Path kompileHome, ObjectNode config) {
        if (config == null) return;
        Path target = listenerConfigFile(kompileHome);
        try {
            Files.createDirectories(target.getParent());
            Path tmp = Files.createTempFile(target.getParent(), "listener-config-", ".tmp");
            try {
                SyncProtocol.mapper().writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), config);
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ignored) {
            // Non-fatal: listener still runs normally.
        }
    }

    /** Marks the saved listener config as explicitly stopped ({@code autoStart=false}) without losing its settings. */
    public static void markListenerConfigStopped(Path kompileHome) {
        Path canonical = KompileHomeIdentity.canonicalize(kompileHome);
        Path target = listenerConfigFile(canonical);
        if (!Files.isRegularFile(target)) return;
        try {
            JsonNode node = SyncProtocol.mapper().readTree(target.toFile());
            if (node instanceof ObjectNode obj) {
                obj.put("autoStart", false);
                obj.put("updatedAt", Instant.now().toString());
                saveListenerConfig(canonical, obj);
            }
        } catch (IOException ignored) {
            // Best-effort update.
        }
    }

    private static ObjectNode buildListenerConfigNode(ObjectNode meta, int requestedPort, boolean autoStart) {
        ObjectNode cfg = SyncProtocol.mapper().createObjectNode();
        cfg.put("autoStart", autoStart);
        cfg.put("bind", meta.path("bind").asText("127.0.0.1"));
        int effectivePort = requestedPort > 0 ? requestedPort : meta.path("port").asInt(7337);
        cfg.put("port", effectivePort);
        if (meta.has("components") && meta.get("components").isArray()) {
            cfg.set("components", meta.get("components").deepCopy());
        }
        if (meta.has("searchableComponents") && meta.get("searchableComponents").isArray()) {
            cfg.set("searchableComponents", meta.get("searchableComponents").deepCopy());
        }
        cfg.put("allowSearch", meta.path("allowSearch").asBoolean(true));
        cfg.put("allowLogs", meta.path("allowLogs").asBoolean(true));
        cfg.put("allowEvals", meta.path("allowEvals").asBoolean(true));
        cfg.put("allowArtifacts", meta.path("allowArtifacts").asBoolean(false));
        cfg.put("allowModels", meta.path("allowModels").asBoolean(false));
        cfg.put("allowProviders", meta.path("allowProviders").asBoolean(false));
        if (meta.has("exposedProviders") && meta.get("exposedProviders").isArray()) {
            cfg.set("exposedProviders", meta.get("exposedProviders").deepCopy());
        }
        cfg.put("allowHostControl", meta.path("allowHostControl").asBoolean(false));
        cfg.put("allowDelete", meta.path("allowDelete").asBoolean(false));
        cfg.put("allowJudge", meta.path("allowJudge").asBoolean(false));
        cfg.put("broadcast", meta.path("broadcast").asBoolean(true));
        cfg.put("discoveryPort", meta.path("discoveryPort").asInt(PeerDiscovery.DEFAULT_UDP_PORT));
        cfg.put("updatedAt", Instant.now().toString());
        return cfg;
    }

    private ObjectNode reconnect(JsonNode args) throws Exception {
        String targetPeer = optText(args, "peer");
        boolean discover = args.path("discover").asBoolean(true);
        int discoveryPort = args.path("discoveryPort").asInt(PeerDiscovery.DEFAULT_UDP_PORT);
        int timeoutMs = args.path("timeoutMs").asInt(PeerReconnector.DEFAULT_CONNECT_TIMEOUT_MS);
        ObjectNode result = PeerReconnector.reconnectAll(
                home,
                targetPeer,
                () -> buildLocalRegistrationRequest(2),
                discover,
                discoveryPort,
                timeoutMs);
        PeerReconnector active = RECONNECTORS.get(home);
        if (active != null) {
            active.triggerImmediatePass();
        }
        return result;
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
        for (String field : List.of("pid", "bind", "port", "fingerprint", "homeId", "identityDir", "project",
                "components", "searchableComponents", "allowSearch", "allowLogs", "allowEvals", "allowArtifacts",
                "allowModels", "allowProviders", "exposedProviders", "allowHostControl", "allowDelete", "allowJudge", "broadcast", "discoveryPort", "startedAt", "logFile")) {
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
        return handler(mounts, components, coordination, allowJudge, allowDelete, allowArtifacts,
                allowModels, allowSearch, allowLogs, allowHostControl, searchableComponents,
                writeLock, advisoryJudge, modelExecutor, null, fallbackProjectDir);
    }

    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete, boolean allowArtifacts,
            boolean allowModels, boolean allowSearch, boolean allowLogs, boolean allowHostControl, List<String> searchableComponents,
            ReentrantLock writeLock,
            Function<JsonNode, ObjectNode> advisoryJudge,
            PeerModelHandler.ChatExecutor modelExecutor,
            PeerModelHandler.AudioExecutor audioExecutor,
            Path fallbackProjectDir) {
        return handler(mounts, components, coordination, allowJudge, allowDelete, allowArtifacts,
                allowModels, allowSearch, allowLogs, true, allowHostControl, searchableComponents,
                writeLock, advisoryJudge, modelExecutor, audioExecutor, fallbackProjectDir);
    }

    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete, boolean allowArtifacts,
            boolean allowModels, boolean allowSearch, boolean allowLogs, boolean allowEvals, boolean allowHostControl, List<String> searchableComponents,
            ReentrantLock writeLock,
            Function<JsonNode, ObjectNode> advisoryJudge,
            PeerModelHandler.ChatExecutor modelExecutor,
            PeerModelHandler.AudioExecutor audioExecutor,
            Path fallbackProjectDir) {
        return handler(mounts, components, coordination, allowJudge, allowDelete, allowArtifacts,
                allowModels, false, List.of(), allowSearch, allowLogs, allowEvals, allowHostControl, searchableComponents,
                writeLock, advisoryJudge, modelExecutor, audioExecutor, fallbackProjectDir);
    }

    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete, boolean allowArtifacts,
            boolean allowModels, boolean allowProviders, List<String> exposedProviders,
            boolean allowSearch, boolean allowLogs, boolean allowEvals, boolean allowHostControl, List<String> searchableComponents,
            ReentrantLock writeLock,
            Function<JsonNode, ObjectNode> advisoryJudge,
            PeerModelHandler.ChatExecutor modelExecutor,
            PeerModelHandler.AudioExecutor audioExecutor,
            Path fallbackProjectDir) {
        return handler(mounts, components, coordination, allowJudge, allowDelete, allowArtifacts,
                allowModels, allowProviders, exposedProviders, allowSearch, allowLogs, allowEvals, allowHostControl,
                searchableComponents, writeLock, advisoryJudge, modelExecutor, audioExecutor,
                null, null, null, fallbackProjectDir);
    }

    static Function<JsonNode, ObjectNode> handler(SyncPaths mounts, List<String> components,
            CoordinationStateManager coordination, boolean allowJudge, boolean allowDelete, boolean allowArtifacts,
            boolean allowModels, boolean allowProviders, List<String> exposedProviders,
            boolean allowSearch, boolean allowLogs, boolean allowEvals, boolean allowHostControl, List<String> searchableComponents,
            ReentrantLock writeLock,
            Function<JsonNode, ObjectNode> advisoryJudge,
            PeerModelHandler.ChatExecutor modelExecutor,
            PeerModelHandler.AudioExecutor audioExecutor,
            PeerModelHandler.ProviderCatalogSupplier providerCatalogSupplier,
            PeerModelHandler.RemoteProviderChatExecutor remoteProviderChatExecutor,
            PeerModelHandler.SubagentExecutor subagentExecutor,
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
            private PeerChatHandler chats;
            private PeerKourierHandler kourier;
            private PeerEvalHandler evals;
            private PeerHostControlHandler hostControl;
            private final boolean allowChats = allowSearch && effectiveSearchable.contains(SyncCatalog.TRANSCRIPTS);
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
                                mounts.scopeRoot(), resolveInstallRootFor(mounts.scopeRoot()),
                                allowModels, allowProviders, exposedProviders, projectDir,
                                modelExecutor, audioExecutor,
                                providerCatalogSupplier, remoteProviderChatExecutor, subagentExecutor);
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
                    if (PeerChatHandler.isChatOp(op)) {
                        if (chats == null) chats = new PeerChatHandler(mounts.scopeRoot(), allowChats);
                        return chats.handle(request);
                    }
                    if (PeerKourierHandler.isKourierOp(op)) {
                        if (kourier == null) {
                            Path scopeRoot = mounts.scopeRoot();
                            kourier = new PeerKourierHandler(scopeRoot, coordination, true,
                                    () -> KOURIER_RUNNERS.get(KompileHomeIdentity.canonicalize(scopeRoot)));
                        }
                        return kourier.handle(request);
                    }
                    if (PeerEvalHandler.isEvalOp(op)) {
                        if (evals == null) evals = new PeerEvalHandler(
                                mounts.scopeRoot(), resolveInstallRootFor(mounts.scopeRoot()),
                                projectDir, coordination, allowEvals, allowModels, allowHostControl);
                        return evals.handle(request);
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
                                    .put("allowProviders", allowProviders)
                                    .put("allowSearch", allowSearch).put("allowChats", allowChats).put("allowLogs", allowLogs)
                                    .put("allowEvals", allowEvals)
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
                        case OP_REGISTER_PEER: {
                            effectiveLock.lock();
                            try {
                                return handleRegisterPeer(mounts.scopeRoot(), request, PeerServer.currentRemoteAddress());
                            } finally {
                                effectiveLock.unlock();
                            }
                        }
                        case "agents": {
                            var result = SyncProtocol.ok(id); var agents = result.putArray("agents");
                            String projectFilter = request.path("projectFilter").asText("").trim().toLowerCase(Locale.ROOT);
                            String requestedDir = request.path("projectDir").asText("").trim();
                            java.util.Set<String> seenSessionIds = new java.util.LinkedHashSet<>();
                            if (coordination != null) {
                                String primaryDir = coordination.getProjectRoot() != null
                                        ? coordination.getProjectRoot().toAbsolutePath().normalize().toString() : "";
                                if (matchesProjectFilter(primaryDir, requestedDir, projectFilter)) {
                                    for (var agent : coordination.queryAgents()) {
                                        if (seenSessionIds.add(agent.getSessionId())) {
                                            appendAgentItem(agents, agent, primaryDir);
                                        }
                                    }
                                }
                            }
                            for (Path projRoot : discoverAgentProjectRoots(mounts.scopeRoot(), projectDir, requestedDir)) {
                                String dirStr = projRoot.toString();
                                if (!matchesProjectFilter(dirStr, requestedDir, projectFilter)) continue;
                                if (coordination != null && coordination.getProjectRoot() != null
                                        && projRoot.equals(coordination.getProjectRoot().toAbsolutePath().normalize())) {
                                    continue;
                                }
                                CoordinationStateManager projCoord = CoordinationStateManager.forCli(
                                        projRoot, "peer-agents-query", SyncProtocol.mapper());
                                try {
                                    for (var agent : projCoord.queryAgents()) {
                                        if (seenSessionIds.add(agent.getSessionId())) {
                                            appendAgentItem(agents, agent, dirStr);
                                        }
                                    }
                                } finally {
                                    projCoord.closeLocalResources();
                                }
                            }
                            return result;
                        }
                        case "send": {
                            String requested = required(request, "targetSessionId");
                            String requestedDir = request.path("projectDir").asText("").trim();
                            CoordinationStateManager targetCoord = null;
                            CoordinationStateManager ownedTargetCoord = null;
                            String target = null;
                            try {
                                if (coordination != null && requestedDir.isBlank()) {
                                    String candidate = coordination.resolveAgentSessionId(requested);
                                    if (coordination.queryAgents().stream().anyMatch(a -> candidate.equals(a.getSessionId()))) {
                                        targetCoord = coordination;
                                        target = candidate;
                                    }
                                }
                                if (targetCoord == null) {
                                    for (Path projRoot : discoverAgentProjectRoots(mounts.scopeRoot(), projectDir, requestedDir)) {
                                        if (!requestedDir.isBlank()
                                                && !projRoot.equals(Path.of(requestedDir).toAbsolutePath().normalize())) {
                                            continue;
                                        }
                                        if (coordination != null && coordination.getProjectRoot() != null
                                                && projRoot.equals(coordination.getProjectRoot().toAbsolutePath().normalize())) {
                                            String candidate = coordination.resolveAgentSessionId(requested);
                                            if (coordination.queryAgents().stream().anyMatch(a -> candidate.equals(a.getSessionId()))) {
                                                targetCoord = coordination;
                                                target = candidate;
                                                break;
                                            }
                                            continue;
                                        }
                                        CoordinationStateManager projCoord = CoordinationStateManager.forCli(
                                                projRoot, "peer-send-relay", SyncProtocol.mapper());
                                        try {
                                            String candidate = projCoord.resolveAgentSessionId(requested);
                                            if (projCoord.queryAgents().stream().anyMatch(a -> candidate.equals(a.getSessionId()))) {
                                                targetCoord = projCoord;
                                                ownedTargetCoord = projCoord;
                                                target = candidate;
                                                break;
                                            }
                                            projCoord.closeLocalResources();
                                        } catch (Exception e) {
                                            projCoord.closeLocalResources();
                                            throw e;
                                        }
                                    }
                                }
                            } catch (IllegalArgumentException ambiguous) {
                                if (ownedTargetCoord != null) ownedTargetCoord.closeLocalResources();
                                throw new IOException(ambiguous.getMessage());
                            }
                            if (targetCoord == null || target == null) {
                                if (ownedTargetCoord != null) ownedTargetCoord.closeLocalResources();
                                throw new IOException("Target is not active in this project.");
                            }
                            try {
                                String sender = required(request, "senderSessionId");
                                if (!sender.matches("[A-Za-z0-9._-]{1,160}")) throw new IOException("Invalid sender.");
                                // Name the sending host by this host's own record of it, so a reply can be
                                // routed back over the authenticated link with a plain send_message.
                                String fromPeer = senderPeerName(mounts.scopeRoot(), request);
                                String replyAddress = fromPeer == null ? null : PeerAgentAddress.format(fromPeer, sender);
                                String replyTo = request.path("replyTo").asText("").trim();
                                boolean safeReplyTo = replyTo.matches("[A-Za-z0-9._-]{1,160}");
                                var envelope = SyncProtocol.mapper().createObjectNode().put("untrustedPeerMessage", true)
                                        .put("fromPeer", fromPeer == null ? "" : fromPeer)
                                        .put("fromHost", trimBounded(request.path("senderHostname").asText(""), 128))
                                        .put("senderSessionId", sender).put("message", bounded(request, "message", 60_000))
                                        .put("replyTo", replyTo)
                                        .put("replyWith", replyAddress != null
                                                ? "edit_coordinator action=send_message target_session_id=" + replyAddress
                                                  + " reply_to=<this message id> message=<answer>"
                                                : "The sending host is not paired back with this host; pair it "
                                                  + "(kompile peer add) before replying.");
                                boolean expectReply = replyAddress != null && request.path("expectReply").asBoolean(false);
                                var delivered = targetCoord.deliverFromPeer(
                                        replyAddress != null ? replyAddress : "peer-unpaired", target, "peer",
                                        envelope.toString(), safeReplyTo ? replyTo : null, expectReply);
                                ObjectNode okResp = SyncProtocol.ok(id).put("messageId", delivered.getMessageId())
                                        .put("targetSessionId", delivered.getTargetSessionId())
                                        .put("replyRoutable", replyAddress != null)
                                        .put("expectReply", expectReply)
                                        .put("delivery", "durable_mailbox")
                                        .put("note", "Delivered to the agent's coordination mailbox: a running chat bridge "
                                                + "hands it to the model, and its other tool calls are refused until it is "
                                                + "read and acknowledged.");
                                if (targetCoord.getProjectRoot() != null) {
                                    okResp.put("projectDir", targetCoord.getProjectRoot().toAbsolutePath().normalize().toString());
                                }
                                return okResp;
                            } finally {
                                if (ownedTargetCoord != null) ownedTargetCoord.closeLocalResources();
                            }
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
                            || PeerModelHandler.isModelOp(op) || PeerLogHandler.isLogOp(op)
                            || PeerChatHandler.isChatOp(op) || PeerEvalHandler.isEvalOp(op)
                            || PeerKourierHandler.isKourierOp(op) || PeerHostControlHandler.isHostControlOp(op)
                            || OP_REGISTER_PEER.equals(op) || "send".equals(op))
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
    private static void appendAgentItem(ArrayNode agents, ai.kompile.cli.main.coordination.AgentEntry agent, String projectDir) {
        var item = agents.addObject()
                .put("sessionId", agent.getSessionId()).put("agentName", agent.getAgentName());
        if (agent.getTask() != null) item.put("task", trimBounded(agent.getTask(), 200));
        if (agent.getAgentType() != null) item.put("agentType", trimBounded(agent.getAgentType(), 40));
        if (projectDir != null && !projectDir.isBlank()) item.put("projectDir", projectDir);
    }

    private static boolean matchesProjectFilter(String dirStr, String requestedDir, String projectFilter) {
        if (requestedDir != null && !requestedDir.isBlank()) {
            if (dirStr == null || dirStr.isBlank()) return false;
            Path normReq = Path.of(requestedDir).toAbsolutePath().normalize();
            Path normDir = Path.of(dirStr).toAbsolutePath().normalize();
            if (!normDir.equals(normReq)) return false;
        }
        if (projectFilter != null && !projectFilter.isBlank()) {
            return dirStr != null && dirStr.toLowerCase(Locale.ROOT).contains(projectFilter);
        }
        return true;
    }

    /** Discovers project roots on this host that already have an active {@code .kompile/coordination/agents} store. */
    private static List<Path> discoverAgentProjectRoots(Path kompileHome, Path primaryProjectDir, String requestedDir) {
        java.util.LinkedHashMap<Path, Path> unique = new java.util.LinkedHashMap<>();
        if (requestedDir != null && !requestedDir.isBlank()) {
            try {
                Path candidate = Path.of(requestedDir).toAbsolutePath().normalize();
                if (Files.isDirectory(candidate.resolve(".kompile").resolve("coordination").resolve("agents"))) {
                    unique.putIfAbsent(candidate, candidate);
                }
            } catch (Exception ignored) { }
        }
        if (primaryProjectDir != null) {
            Path norm = primaryProjectDir.toAbsolutePath().normalize();
            if (Files.isDirectory(norm.resolve(".kompile").resolve("coordination").resolve("agents"))) {
                unique.putIfAbsent(norm, norm);
            }
        }
        for (Path known : KnownProjects.roots(kompileHome, primaryProjectDir)) {
            Path norm = known.toAbsolutePath().normalize();
            if (Files.isDirectory(norm.resolve(".kompile").resolve("coordination").resolve("agents"))) {
                unique.putIfAbsent(norm, norm);
            }
        }
        return List.copyOf(unique.keySet());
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
    private static List<String> parseStringList(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return List.of();
        var out = new java.util.ArrayList<String>();
        if (node.isArray()) {
            node.forEach(n -> {
                String v = n.asText("").trim();
                if (!v.isEmpty()) out.add(v);
            });
        } else if (node.isTextual()) {
            for (String token : node.asText("").split(",")) {
                String v = token.trim();
                if (!v.isEmpty()) out.add(v);
            }
        }
        return List.copyOf(out);
    }
    private ObjectNode remote(JsonNode args) throws Exception {
        String action = required(args, "action");
        if ("judge".equals(action)) confirm(args);
        var request = SyncProtocol.request(1, action);
        String replyTo = args.path("replyTo").asText("").trim();
        if ("agents".equals(action) || "send".equals(action)) {
            String reqDir = args.path("workingDirectory").asText("").trim();
            if (reqDir.isEmpty()) reqDir = args.path("project").asText("").trim();
            if (!reqDir.isEmpty()) request.put("projectDir", reqDir);
            String pf = args.path("projectFilter").asText("").trim();
            if (!pf.isEmpty()) request.put("projectFilter", pf);
        }
        if ("send".equals(action)) {
            // In-process callers (edit_coordinator) sign as the mailbox replies must return to;
            // the MCP peer tool's schema does not expose this field.
            String sender = args.path("senderSessionId").asText("").isBlank()
                    ? coordination.getSessionId() : args.path("senderSessionId").asText().trim();
            request.put("senderSessionId", sender)
                    .put("targetSessionId", required(args, "targetSessionId")).put("message", bounded(args, "message", 60_000))
                    .put("replyTo", replyTo)
                    .put("expectReply", args.path("expectReply").asBoolean(false))
                    .put("senderHostname", KompileHomeIdentity.localHostname());
            try {
                request.put("senderHomeId", KompileHomeIdentity.loadOrCreate(home).homeId());
            } catch (IOException ignored) {
                KompileHomeIdentity.readIfPresent(home).ifPresent(hid -> request.put("senderHomeId", hid));
            }
        }
        if ("judge".equals(action)) request.put("prompt", bounded(args, "prompt", 16_384)).put("output", bounded(args, "output", 65_536));
        ObjectNode resp;
        try (PeerConnection connection = connection(args)) {
            if ("agents".equals(action) || "send".equals(action)) connection.withTimeouts(3_000, 12_000);
            resp = (ObjectNode) connection.request(request);
            if ("send".equals(action) && !replyTo.isEmpty() && resp != null && resp.path("ok").asBoolean(false)) {
                // The answer left over the peer link, so no local deliver() settles what was owed.
                coordination.settleReplySentOverPeer(replyTo);
            }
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
                    if (validation.valid()) {
                        // Self-heal / refresh bilateral peer record on the remote host over this authenticated connection.
                        sendReciprocalRegistrationBestEffort(connection);
                    }
                }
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
            case "host_computer" -> PeerHostControlHandler.OP_HOST_COMPUTER;
            default -> throw new IllegalArgumentException("Unknown host control action: " + action);
        };
        String subAction = args.path("subAction").asText("").trim().toLowerCase(Locale.ROOT);
        if (List.of("kill", "cleanup", "config_set", "set_process", "set_build", "launch", "input", "stop", "remove",
                "click", "double_click", "right_click", "move", "drag", "type", "key", "scroll", "batch")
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
        if (peerRecord.path("inboundOnly").asBoolean(false) || !peerRecord.path("address").asText("").startsWith("tls://")) {
            throw new IOException("Peer '" + name
                    + "' connected inbound without an active TLS listener. Start a peer listener on that host to sync from this side.");
        }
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

    static Path resolveInstallRootFor(Path scopeHome) {
        if (Files.isDirectory(scopeHome.resolve("lib"))
                || Files.isDirectory(scopeHome.resolve("extensions"))
                || ai.kompile.cli.common.util.KompileCliLauncher.resolveInstalledLauncher(scopeHome) != null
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

    static void recordRemoteBackendMetadata(ObjectNode peerRecord, JsonNode remotePayload) {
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
        if (remotePayload.has("allowModels")) {
            peerRecord.put("remoteAllowModels", remotePayload.path("allowModels").asBoolean(false));
        }
        if (remotePayload.has("allowProviders")) {
            peerRecord.put("remoteAllowProviders", remotePayload.path("allowProviders").asBoolean(false));
        }
        if (remotePayload.has("allowChats")) {
            peerRecord.put("remoteAllowChats", remotePayload.path("allowChats").asBoolean(false));
        } else if (remotePayload.has("searchableComponents") && remotePayload.path("searchableComponents").isArray()) {
            boolean hasTranscripts = false;
            for (JsonNode c : remotePayload.path("searchableComponents")) {
                if (SyncCatalog.TRANSCRIPTS.equals(c.asText(""))) {
                    hasTranscripts = true;
                    break;
                }
            }
            peerRecord.put("remoteAllowChats", remotePayload.path("allowSearch").asBoolean(true) && hasTranscripts);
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
        if (peerRecord.has("remoteAllowModels")) {
            target.put("remoteAllowModels", peerRecord.path("remoteAllowModels").asBoolean(false));
        }
        if (peerRecord.has("remoteAllowProviders")) {
            target.put("remoteAllowProviders", peerRecord.path("remoteAllowProviders").asBoolean(false));
        }
        if (peerRecord.has("remoteAllowChats")) {
            target.put("remoteAllowChats", peerRecord.path("remoteAllowChats").asBoolean(false));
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
    /** Open a persistent mTLS connection to a named peer (caller owns closing it). */
    public PeerConnection openConnection(String peerName) throws Exception {
        if (peerName == null || peerName.isBlank()) {
            throw new IllegalArgumentException("peer name is required");
        }
        return connection(SyncProtocol.mapper().createObjectNode().put("peer", peerName.trim()));
    }

    private PeerConnection connection(JsonNode args) throws Exception {
        if (args.hasNonNull("address")) {
            return new PeerConnection(required(args, "address"), required(args, "fingerprint"),
                    PeerTls.readSecret(Path.of(required(args, "tokenFile"))))
                    .withConnectRetries(1, 200L);
        }
        String peerName = required(args, "peer");
        JsonNode peer = peers.loadPeer(peerName).orElseThrow(() -> new IOException("Unknown peer."));
        if (peer.path("inboundOnly").asBoolean(false) || !peer.path("address").asText("").startsWith("tls://")) {
            throw new IOException("Peer '" + peerName
                    + "' connected inbound without an active TLS listener. Start a peer listener on that host to enable outbound calls to it.");
        }
        return PeerReconnector.openPeerWithReconnect(home, peerName, 10_000, 60_000, 1, true);
    }

    // ── Bilateral automatic peer registration ────────────────────────────────────────────────────

    record ReciprocalAddressResolution(String address, String note) { }

    static ReciprocalAddressResolution resolveReciprocalAddress(String listenerBind,
                                                                int listenerPort,
                                                                InetAddress remoteInet) {
        if (listenerPort < 1 || listenerPort > 65535) {
            return new ReciprocalAddressResolution(null, "Connecting peer did not advertise a valid listener port.");
        }
        String bind = listenerBind == null ? "" : listenerBind.trim();
        if (bind.startsWith("[") && bind.endsWith("]") && bind.length() > 2) {
            bind = bind.substring(1, bind.length() - 1);
        }
        String observedIp = remoteInet != null ? normalizeHostAddress(remoteInet.getHostAddress()) : "";
        if (isWildcardHost(bind)) {
            String host = !observedIp.isEmpty() ? observedIp : "127.0.0.1";
            return new ReciprocalAddressResolution("tls://" + formatHostForUri(host) + ":" + listenerPort, null);
        }
        if (isLoopbackHost(bind)) {
            if (remoteInet == null || remoteInet.isLoopbackAddress()) {
                String host = "localhost".equalsIgnoreCase(bind) ? "127.0.0.1" : bind;
                return new ReciprocalAddressResolution("tls://" + formatHostForUri(host) + ":" + listenerPort, null);
            }
            return new ReciprocalAddressResolution(null,
                    "Connecting peer's listener is bound to loopback (" + bind
                            + ") and cannot be reached from this host. Restart its listener with --bind 0.0.0.0 for full two-way access.");
        }
        // Explicit non-wildcard, non-loopback bind host advertised by the connecting peer.
        if (bind.contains("/") || bind.contains(" ") || bind.contains("@") || bind.contains("?") || bind.contains("#")) {
            if (!observedIp.isEmpty()) {
                return new ReciprocalAddressResolution("tls://" + formatHostForUri(observedIp) + ":" + listenerPort, null);
            }
            return new ReciprocalAddressResolution(null, "Connecting peer advertised an invalid bind host.");
        }
        return new ReciprocalAddressResolution("tls://" + formatHostForUri(bind) + ":" + listenerPort, null);
    }

    static ObjectNode handleRegisterPeer(Path localHome, JsonNode request, InetAddress remoteInet) throws IOException {
        int id = request.path("id").asInt();
        String remoteHomeId = trimBounded(request.path("homeId").asText(""), 128);
        String remoteHostname = trimBounded(request.path("hostname").asText(""), 128);
        String suggestedName = trimBounded(request.path("suggestedName").asText(""), 128);
        String remoteFp = request.path("fingerprint").asText("").trim().toLowerCase(Locale.ROOT);
        if (!remoteFp.isEmpty() && !remoteFp.matches("[a-f0-9]{64}")) {
            return SyncProtocol.error(id, "Invalid peer fingerprint.");
        }
        if (remoteHomeId.isEmpty() && remoteFp.isEmpty()) {
            return SyncProtocol.error(id, "Peer registration requires homeId or fingerprint.");
        }
        PeerIdentityGuard.Validation selfCheck = PeerIdentityGuard.evaluateRemotePeer(localHome, remoteFp, remoteHomeId);
        if (!selfCheck.valid()) {
            return SyncProtocol.error(id, "Cannot register peer: " + selfCheck.reason());
        }

        String observedIp = remoteInet != null ? normalizeHostAddress(remoteInet.getHostAddress()) : "";
        boolean listening = request.path("listening").asBoolean(false);
        int listenerPort = request.path("listenerPort").asInt(0);
        String listenerBind = trimBounded(request.path("listenerBind").asText(""), 128);
        String remoteToken = request.path("token").asText("").trim();

        String resolvedAddress = null;
        String reciprocalNote = null;
        if (listening && listenerPort >= 1 && listenerPort <= 65535
                && remoteFp.matches("[a-f0-9]{64}") && remoteToken.matches("[A-Fa-f0-9]{64}")) {
            ReciprocalAddressResolution resolution = resolveReciprocalAddress(listenerBind, listenerPort, remoteInet);
            resolvedAddress = resolution.address();
            reciprocalNote = resolution.note();
            if (resolvedAddress != null) {
                PeerConnection.validateAddress(resolvedAddress);
            }
        }

        SyncPeerStore store = new SyncPeerStore(localHome);
        Map<String, ObjectNode> existingPeers = new LinkedHashMap<>();
        for (String existing : store.listPeers()) {
            store.loadPeer(existing).ifPresent(p -> existingPeers.put(existing, p));
        }

        String matchedName = findMatchingPeerName(existingPeers, remoteHomeId, remoteFp);
        boolean updated = matchedName != null;
        String peerName = updated
                ? matchedName
                : chooseUniquePeerName(existingPeers, suggestedName, remoteHostname, observedIp);

        String now = Instant.now().toString();
        ObjectNode record = updated
                ? existingPeers.get(peerName).deepCopy()
                : SyncProtocol.mapper().createObjectNode()
                        .put("name", peerName)
                        .put("addedAt", now)
                        .put("reciprocal", true);
        record.put("name", peerName);
        record.put("lastSeenAt", now);
        if (!remoteHomeId.isEmpty()) record.put("remoteHomeId", remoteHomeId);
        if (!remoteHostname.isEmpty()) record.put("remoteHostname", remoteHostname);
        if (!observedIp.isEmpty()) record.put("remoteAddress", observedIp);
        recordRemoteBackendMetadata(record, request);

        if (resolvedAddress != null) {
            Path tokenPath = PeerTls.savePeerToken(localHome, peerName, remoteToken);
            record.put("address", resolvedAddress);
            record.put("fingerprint", remoteFp);
            record.put("tokenFile", tokenPath.toString());
            record.put("inboundOnly", false);
            record.remove("reciprocalNote");
            if (!updated) {
                record.put("autoDiscovered", true);
            }
        } else {
            boolean alreadyBilateral = updated
                    && !record.path("inboundOnly").asBoolean(false)
                    && record.path("address").asText("").startsWith("tls://")
                    && !record.path("tokenFile").asText("").isBlank();
            if (!alreadyBilateral) {
                record.remove("address");
                record.remove("tokenFile");
                if (!remoteFp.isEmpty()) {
                    record.put("fingerprint", remoteFp);
                }
                record.put("inboundOnly", true);
                record.put("reciprocalNote", reciprocalNote != null
                        ? reciprocalNote
                        : "Connected inbound without an active TLS listener. Start a peer listener on that host to upgrade automatically to full two-way access.");
            }
        }

        store.savePeer(peerName, record);

        boolean finalBilateral = !record.path("inboundOnly").asBoolean(false)
                && record.path("address").asText("").startsWith("tls://");
        ObjectNode resp = SyncProtocol.ok(id)
                .put("registered", true)
                .put("updated", updated)
                .put("peerName", peerName)
                .put("mode", finalBilateral ? "bilateral" : "inbound_only");
        if (finalBilateral) {
            resp.put("address", record.path("address").asText(""));
        } else if (record.hasNonNull("reciprocalNote")) {
            resp.put("note", record.path("reciprocalNote").asText(""));
        }
        return resp;
    }

    private ObjectNode buildLocalRegistrationRequest(int id) {
        ObjectNode req = SyncProtocol.request(id, OP_REGISTER_PEER);
        String localHostname = KompileHomeIdentity.localHostname();
        try {
            KompileHomeIdentity homeId = KompileHomeIdentity.loadOrCreate(home);
            req.put("homeId", homeId.homeId());
            if (homeId.hostname() != null && !homeId.hostname().isBlank()) {
                localHostname = homeId.hostname();
            }
        } catch (IOException ignored) {
            KompileHomeIdentity.readIfPresent(home).ifPresent(hid -> req.put("homeId", hid));
        }
        req.put("hostname", localHostname);
        req.put("suggestedName", sanitizePeerAlias(localHostname));
        attachBackendMetadata(resolveLocalInstallRoot(), req);

        Optional<ObjectNode> activeListener = inspectActiveListener(home);
        String localFp = PeerIdentityGuard.localFingerprint(home);
        if (activeListener.isPresent()) {
            ObjectNode meta = activeListener.get();
            int port = meta.path("port").asInt(0);
            String bind = meta.path("bind").asText("127.0.0.1");
            String listenerFp = meta.path("fingerprint").asText(localFp);
            Path idDir = meta.hasNonNull("identityDir") && !meta.path("identityDir").asText("").isBlank()
                    ? Path.of(meta.path("identityDir").asText())
                    : home.resolve("peer/identity");
            String token = null;
            try {
                token = PeerTls.readSecret(idDir.resolve("token"));
                if (listenerFp.isBlank()) {
                    listenerFp = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
                }
            } catch (Exception ignored) {
                // Unreadable local token -> fall back to inbound-only registration.
            }
            if (port >= 1 && port <= 65535 && listenerFp != null && listenerFp.matches("[A-Fa-f0-9]{64}")
                    && token != null && token.matches("[A-Fa-f0-9]{64}")) {
                req.put("listening", true);
                req.put("listenerPort", port);
                req.put("listenerBind", bind);
                req.put("fingerprint", listenerFp);
                req.put("token", token);
                for (String cap : List.of("allowSearch", "allowChats", "allowLogs", "allowEvals", "allowArtifacts", "allowModels",
                        "allowProviders", "allowHostControl", "allowDelete", "allowJudge")) {
                    if (meta.has(cap)) req.put(cap, meta.path(cap).asBoolean(false));
                }
                if (meta.has("exposedProviders") && meta.path("exposedProviders").isArray()) {
                    req.set("exposedProviders", meta.path("exposedProviders").deepCopy());
                }
                if (meta.has("components") && meta.path("components").isArray()) {
                    req.set("components", meta.path("components").deepCopy());
                }
                if (meta.has("searchableComponents") && meta.path("searchableComponents").isArray()) {
                    req.set("searchableComponents", meta.path("searchableComponents").deepCopy());
                }
                return req;
            }
        }
        req.put("listening", false);
        if (!localFp.isBlank()) {
            req.put("fingerprint", localFp);
        }
        return req;
    }

    private ObjectNode registerWithRemotePeer(String address, String fingerprint, Path tokenFile) {
        try (PeerConnection conn = new PeerConnection(address, fingerprint, PeerTls.readSecret(tokenFile))
                .withTimeouts(5_000, 10_000)) {
            return sendReciprocalRegistration(conn);
        } catch (Exception e) {
            return SyncProtocol.mapper().createObjectNode()
                    .put("registered", false)
                    .put("reason", "Remote peer unavailable for reciprocal registration.");
        }
    }

    private ObjectNode sendReciprocalRegistration(PeerConnection conn) {
        try {
            JsonNode resp = conn.request(buildLocalRegistrationRequest(2));
            if (resp != null && resp.path("ok").asBoolean(false)) {
                ObjectNode summary = SyncProtocol.mapper().createObjectNode()
                        .put("registered", resp.path("registered").asBoolean(true))
                        .put("updated", resp.path("updated").asBoolean(false))
                        .put("peerName", resp.path("peerName").asText(""))
                        .put("mode", resp.path("mode").asText("bilateral"));
                String resolvedAddr = resp.path("address").asText("");
                if (!resolvedAddr.isBlank()) summary.put("address", resolvedAddr);
                String note = resp.path("note").asText("");
                if (!note.isBlank()) summary.put("note", note);
                return summary;
            }
            String err = resp != null ? resp.path("error").asText("Reciprocal registration rejected.") : "Empty response.";
            return SyncProtocol.mapper().createObjectNode()
                    .put("registered", false)
                    .put("reason", err);
        } catch (Exception e) {
            return SyncProtocol.mapper().createObjectNode()
                    .put("registered", false)
                    .put("reason", "Reciprocal registration failed.");
        }
    }

    private void sendReciprocalRegistrationBestEffort(PeerConnection conn) {
        try {
            sendReciprocalRegistration(conn);
        } catch (Exception ignored) {
            // Best-effort bilateral refresh; never break caller operations.
        }
    }

    /** Package-private helper for tests to inspect the active background reconnector for {@code kompileHome}. */
    static PeerReconnector activeReconnector(Path kompileHome) {
        return RECONNECTORS.get(KompileHomeIdentity.canonicalize(kompileHome));
    }

    /**
     * This host's peer-store name for the host that sent {@code request}, matched by the home id it
     * announced; null when this host has no outbound record of it (not paired back yet).
     */
    static String senderPeerName(Path localHome, JsonNode request) {
        String homeId = trimBounded(request.path("senderHomeId").asText(""), 128);
        if (homeId.isEmpty()) return null;
        try {
            SyncPeerStore store = new SyncPeerStore(localHome);
            for (String name : store.listPeers()) {
                ObjectNode peer = store.loadPeer(name).orElse(null);
                if (peer != null && homeId.equals(peer.path("remoteHomeId").asText("").trim())) return name;
            }
        } catch (IOException ignored) {
            // No readable peer store: the message is still delivered, just not answerable.
        }
        return null;
    }

    private static String findMatchingPeerName(Map<String, ObjectNode> existingPeers,
                                               String remoteHomeId,
                                               String remoteFp) {
        if (!remoteHomeId.isEmpty()) {
            for (Map.Entry<String, ObjectNode> e : existingPeers.entrySet()) {
                if (remoteHomeId.equals(e.getValue().path("remoteHomeId").asText("").trim())) {
                    return e.getKey();
                }
            }
        }
        if (!remoteFp.isEmpty()) {
            for (Map.Entry<String, ObjectNode> e : existingPeers.entrySet()) {
                if (remoteFp.equalsIgnoreCase(e.getValue().path("fingerprint").asText("").trim())) {
                    return e.getKey();
                }
            }
        }
        return null;
    }

    private static String chooseUniquePeerName(Map<String, ObjectNode> existingPeers,
                                               String suggestedName,
                                               String hostname,
                                               String observedIp) {
        String candidate = !suggestedName.isBlank() ? suggestedName
                : (!hostname.isBlank() ? hostname : (!observedIp.isBlank() ? observedIp : "peer"));
        String base = sanitizePeerAlias(candidate);
        if (!existingPeers.containsKey(base)) {
            return base;
        }
        for (int suffix = 2; suffix < 10_000; suffix++) {
            String suffixed = base;
            String tag = "-" + suffix;
            if (suffixed.length() + tag.length() > 48) {
                suffixed = suffixed.substring(0, 48 - tag.length());
            }
            String next = suffixed + tag;
            if (!existingPeers.containsKey(next)) {
                return next;
            }
        }
        return base + "-" + System.currentTimeMillis();
    }

    static String sanitizePeerAlias(String raw) {
        String clean = raw == null ? "peer" : raw.trim().replaceAll("[^A-Za-z0-9._-]", "-");
        while (clean.startsWith("-") || clean.startsWith(".") || clean.startsWith("_")) {
            clean = clean.substring(1);
        }
        if (clean.isEmpty() || !Character.isLetterOrDigit(clean.charAt(0))) {
            clean = "peer" + (clean.isEmpty() ? "" : "-" + clean);
        }
        return clean.length() > 48 ? clean.substring(0, 48) : clean;
    }

    private static String trimBounded(String raw, int maxChars) {
        if (raw == null) return "";
        String t = raw.trim();
        return t.length() > maxChars ? t.substring(0, maxChars) : t;
    }

    private static boolean isWildcardHost(String host) {
        return host == null || host.isEmpty()
                || "0.0.0.0".equals(host)
                || "::".equals(host)
                || "0:0:0:0:0:0:0:0".equals(host)
                || "*".equals(host);
    }

    private static boolean isLoopbackHost(String host) {
        return "127.0.0.1".equals(host)
                || "::1".equals(host)
                || "0:0:0:0:0:0:0:1".equals(host)
                || "localhost".equalsIgnoreCase(host);
    }

    private static String normalizeHostAddress(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int zone = s.indexOf('%');
        if (zone > 0) {
            s = s.substring(0, zone);
        }
        return s;
    }

    private static String formatHostForUri(String host) {
        if (host.contains(":") && !host.startsWith("[")) {
            return "[" + host + "]";
        }
        return host;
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
