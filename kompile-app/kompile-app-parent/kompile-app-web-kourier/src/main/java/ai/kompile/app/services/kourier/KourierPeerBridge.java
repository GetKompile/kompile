/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.kourier;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn;
import ai.kompile.cli.common.kourier.KourierModels.AgentEvent;
import ai.kompile.cli.common.kourier.KourierModels.KourierAlert;
import ai.kompile.cli.common.kourier.KourierModels.ModelOption;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleItem;
import ai.kompile.cli.common.kourier.KourierModels.ScheduleRunRecord;
import ai.kompile.cli.common.kourier.KourierModels.SessionTailSnapshot;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Slim bridge from Kourier's web layer to paired TLS peers via direct-argv {@code kompile peer ...}
 * invocations (never shell interpolation) and local peer catalog reads ({@code ~/.kompile/sync/peers/}).
 *
 * <p>Caches the last known snapshot per peer so offline or temporarily unreachable peers degrade
 * gracefully without blocking the Kourier UI.</p>
 */
@Service
public class KourierPeerBridge {

    private static final Logger log = LoggerFactory.getLogger(KourierPeerBridge.class);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final long SNAPSHOT_TTL_MS = 8_000L;
    private static final int CLI_TIMEOUT_SECONDS = 12;

    public record PairedPeerInfo(
            String name,
            String address,
            String hostname,
            boolean inboundOnly
    ) { }

    public record PeerSnapshot(
            String peer,
            boolean reachable,
            boolean inboundOnly,
            String address,
            String hostname,
            long fetchedAtMs,
            String error,
            List<AgentEvent> events,
            List<ScheduleItem> schedules,
            List<ScheduleRunRecord> runs,
            List<KourierAlert> alerts,
            List<JsonNode> coordinationMessages,
            List<JsonNode> channelInbox
    ) { }

    @FunctionalInterface
    public interface CliExecutor {
        JsonNode execute(List<String> args, int timeoutSeconds) throws IOException;
    }

    private final Path kompileHome;
    private final CliExecutor cliExecutor;
    private final ConcurrentHashMap<String, PeerSnapshot> snapshotCache = new ConcurrentHashMap<>();
    private final AtomicBoolean refreshInFlight = new AtomicBoolean(false);
    private final AtomicBoolean peerModelsRefreshInFlight = new AtomicBoolean(false);
    private volatile List<ModelOption> cachedPeerModels = List.of();
    private volatile long lastPeerModelsFetchMs = 0L;
    private static final long PEER_MODELS_TTL_MS = 30_000L;
    private final ExecutorService asyncRefreshExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kourier-peer-refresh");
        t.setDaemon(true);
        return t;
    });
    private volatile long lastFederatedFetchMs = 0L;

    @Autowired
    public KourierPeerBridge() {
        this(KompileHome.homeDirectory().toPath(), null);
    }

    public KourierPeerBridge(Path kompileHome, CliExecutor cliExecutor) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.cliExecutor = cliExecutor != null ? cliExecutor : this::invokeKompileCli;
    }

    /** Reads configured paired peers directly from {@code ~/.kompile/sync/peers/*.json} without blocking on I/O. */
    public List<PairedPeerInfo> listPairedPeers() {
        Path peersDir = kompileHome.resolve("sync").resolve("peers");
        if (!Files.isDirectory(peersDir)) {
            return List.of();
        }
        List<PairedPeerInfo> out = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(peersDir, "*.json")) {
            for (Path file : ds) {
                if (!Files.isRegularFile(file)) continue;
                String name = file.getFileName().toString().replaceFirst("\\.json$", "");
                try {
                    JsonNode n = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
                    out.add(new PairedPeerInfo(
                            name,
                            n.path("address").asText(""),
                            n.path("hostname").asText(name),
                            n.path("inboundOnly").asBoolean(false)
                    ));
                } catch (Exception ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    /**
     * Non-blocking read of currently cached peer snapshots, seeded with paired peer entries from disk
     * so HTTP handlers never stall on remote mTLS handshakes or CLI subprocess launches.
     */
    public Map<String, PeerSnapshot> getCachedSnapshots() {
        List<PairedPeerInfo> paired = listPairedPeers();
        if (paired.isEmpty()) {
            snapshotCache.clear();
            return Map.of();
        }
        Map<String, PeerSnapshot> out = new LinkedHashMap<>();
        for (PairedPeerInfo info : paired) {
            PeerSnapshot existing = snapshotCache.get(info.name());
            if (existing != null) {
                out.put(info.name(), existing);
            } else {
                out.put(info.name(), new PeerSnapshot(
                        info.name(), false, info.inboundOnly(), info.address(), info.hostname(),
                        0L, "Syncing peer…", List.of(), List.of(), List.of(), List.of(), List.of(), List.of()));
            }
        }
        return out;
    }

    /**
     * Triggers a deduplicated background peer snapshot refresh (no-op if one is already running).
     */
    public void refreshAllSnapshotsAsync(boolean forceRefresh, Runnable onComplete) {
        if (!refreshInFlight.compareAndSet(false, true)) {
            return;
        }
        asyncRefreshExecutor.execute(() -> {
            try {
                fetchAllSnapshots(forceRefresh);
                if (onComplete != null) {
                    onComplete.run();
                }
            } catch (Exception e) {
                log.debug("Async Kourier peer refresh failed: {}", e.getMessage());
            } finally {
                refreshInFlight.set(false);
            }
        });
    }

    /**
     * Tails a remote peer session's rich turns over mTLS via {@code kompile peer chat-read}.
     */
    public SessionTailSnapshot readRemoteSessionTail(String peerName, String source, String sessionId, int limit) {
        String effectiveSource = (source == null || source.isBlank()) ? "kompile" : source.trim();
        int cap = limit <= 0 ? 20 : Math.min(limit, 100);
        try {
            JsonNode resp = cliExecutor.execute(List.of(
                    "peer", "chat-read", peerName, sessionId,
                    "--source", effectiveSource,
                    "--limit", String.valueOf(cap),
                    "--home", kompileHome.toString()), CLI_TIMEOUT_SECONDS);
            if (resp == null || !resp.path("ok").asBoolean(false)) {
                String err = resp != null ? resp.path("error").asText("Unable to read remote session") : "No response from peer";
                return new SessionTailSnapshot(peerName, effectiveSource, effectiveSource, sessionId,
                        sessionId, null, false, null, "", 0L, 0, List.of(), err);
            }
            List<RichTurn> turns = parseList(resp.path("turns"), RichTurn.class);
            boolean active = resp.path("liveActive").asBoolean(false);
            String activeReason = resp.path("activeReason").asText(null);
            int totalTurns = resp.path("totalTurns").asInt(turns.size());
            long lastMod = resp.path("lastModifiedMillis").asLong(System.currentTimeMillis());
            String title = resp.path("title").asText(sessionId);
            String wd = resp.path("workingDirectory").asText(null);
            String sourceDisplay = resp.path("sourceDisplayName").asText(effectiveSource);
            RichTurn last = turns.isEmpty() ? null : turns.get(turns.size() - 1);
            String fp = peerName + "|" + totalTurns + "|" + lastMod + "|" + active + "|"
                    + (last != null && last.content() != null ? last.content().length() : 0);
            return new SessionTailSnapshot(peerName, effectiveSource, sourceDisplay, sessionId,
                    title, wd, active, activeReason, fp, lastMod, totalTurns, turns, null);
        } catch (Exception e) {
            return new SessionTailSnapshot(peerName, effectiveSource, effectiveSource, sessionId,
                    sessionId, null, false, null, "", 0L, 0, List.of(), e.getMessage());
        }
    }

    /**
     * Returns snapshots for all paired peers, refreshing over mTLS when the cache TTL has elapsed
     * or {@code forceRefresh} is true.
     */
    public Map<String, PeerSnapshot> fetchAllSnapshots(boolean forceRefresh) {
        List<PairedPeerInfo> paired = listPairedPeers();
        if (paired.isEmpty()) {
            snapshotCache.clear();
            return Map.of();
        }
        long now = System.currentTimeMillis();
        if (!forceRefresh && (now - lastFederatedFetchMs) < SNAPSHOT_TTL_MS && !snapshotCache.isEmpty()) {
            return new LinkedHashMap<>(snapshotCache);
        }
        try {
            JsonNode resp = cliExecutor.execute(
                    List.of("peer", "kourier-snapshot", "all", "--home", kompileHome.toString(), "--limit", "120"),
                    CLI_TIMEOUT_SECONDS);
            if (resp != null && resp.path("peers").isArray()) {
                for (JsonNode p : resp.path("peers")) {
                    String peerName = p.path("peer").asText("");
                    if (peerName.isBlank()) continue;
                    PeerSnapshot snap = parsePeerSnapshot(peerName, p, now);
                    if (snap.reachable()) {
                        snapshotCache.put(peerName, snap);
                    } else {
                        PeerSnapshot prev = snapshotCache.get(peerName);
                        if (prev != null && !prev.events().isEmpty()) {
                            // Keep last known events/schedules cached while marking unreachable
                            snapshotCache.put(peerName, new PeerSnapshot(
                                    peerName, false, snap.inboundOnly(), snap.address(), snap.hostname(),
                                    prev.fetchedAtMs(), snap.error(),
                                    prev.events(), prev.schedules(), prev.runs(), prev.alerts(),
                                    prev.coordinationMessages(), prev.channelInbox()));
                        } else {
                            snapshotCache.put(peerName, snap);
                        }
                    }
                }
                lastFederatedFetchMs = now;
            }
        } catch (Exception e) {
            log.debug("Federated Kourier peer snapshot skipped/failed: {}", e.getMessage());
            for (PairedPeerInfo info : paired) {
                snapshotCache.computeIfAbsent(info.name(), k -> new PeerSnapshot(
                        info.name(), false, info.inboundOnly(), info.address(), info.hostname(),
                        0L, e.getMessage(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of()));
            }
            lastFederatedFetchMs = now;
        }
        return new LinkedHashMap<>(snapshotCache);
    }

    public JsonNode upsertRemoteSchedule(String peerName, ScheduleItem item) throws IOException {
        String payload = MAPPER.writeValueAsString(item);
        JsonNode res = cliExecutor.execute(List.of(
                "peer", "kourier-schedule-upsert", peerName,
                "--home", kompileHome.toString(),
                "--payload", payload), CLI_TIMEOUT_SECONDS);
        invalidateCache();
        return res;
    }

    public JsonNode actionRemoteSchedule(String peerName, String scheduleId, String action) throws IOException {
        JsonNode res = cliExecutor.execute(List.of(
                "peer", "kourier-schedule-action", peerName,
                "--home", kompileHome.toString(),
                "--schedule-id", scheduleId,
                "--schedule-action", action), CLI_TIMEOUT_SECONDS);
        invalidateCache();
        return res;
    }

    public JsonNode ackRemoteInbox(String peerName, String itemId, String messageId, String state, long snoozeUntilMs)
            throws IOException {
        List<String> args = new ArrayList<>();
        args.addAll(List.of("peer", "kourier-inbox-ack", peerName, "--home", kompileHome.toString()));
        if (itemId != null && !itemId.isBlank()) {
            args.add("--item-id");
            args.add(itemId);
        }
        if (messageId != null && !messageId.isBlank()) {
            args.add("--message-id");
            args.add(messageId);
        }
        if (state != null && !state.isBlank()) {
            args.add("--state");
            args.add(state);
        }
        if (snoozeUntilMs > 0) {
            args.add("--snooze-until-ms");
            args.add(Long.toString(snoozeUntilMs));
        }
        JsonNode res = cliExecutor.execute(args, CLI_TIMEOUT_SECONDS);
        invalidateCache();
        return res;
    }

    public JsonNode sendRemoteMessage(String peerName, String targetSessionId, String message, String replyTo)
            throws IOException {
        List<String> args = new ArrayList<>();
        args.addAll(List.of("peer", "send", peerName, "--home", kompileHome.toString(), "--message", message));
        if (targetSessionId != null && !targetSessionId.isBlank()) {
            args.add("--target-session");
            args.add(targetSessionId);
        }
        if (replyTo != null && !replyTo.isBlank()) {
            args.add("--reply-to");
            args.add(replyTo);
        }
        JsonNode res = cliExecutor.execute(args, CLI_TIMEOUT_SECONDS);
        invalidateCache();
        return res;
    }

    public JsonNode sendRemoteSessionPrompt(String peerName, String sessionId, String prompt) throws IOException {
        JsonNode res = cliExecutor.execute(List.of(
                "peer", "kourier-session-prompt", peerName, sessionId,
                "--home", kompileHome.toString(),
                "--prompt", prompt), CLI_TIMEOUT_SECONDS);
        invalidateCache();
        return res;
    }

    public void invalidateCache() {
        lastFederatedFetchMs = 0L;
    }

    /** Returns cached peer-hosted models non-blockingly and refreshes asynchronously when stale. */
    public List<ModelOption> getCachedPeerModels() {
        long now = System.currentTimeMillis();
        if ((now - lastPeerModelsFetchMs) >= PEER_MODELS_TTL_MS && !listPairedPeers().isEmpty()) {
            triggerPeerModelsRefresh();
        }
        return cachedPeerModels;
    }

    public void triggerPeerModelsRefresh() {
        if (!peerModelsRefreshInFlight.compareAndSet(false, true)) {
            return;
        }
        asyncRefreshExecutor.submit(() -> {
            try {
                JsonNode resp = cliExecutor.execute(
                        List.of("peer", "models", "--home", kompileHome.toString()),
                        CLI_TIMEOUT_SECONDS);
                List<ModelOption> discovered = new ArrayList<>();
                if (resp != null && resp.path("peers").isArray()) {
                    for (JsonNode p : resp.path("peers")) {
                        if (!p.path("ok").asBoolean(false)) continue;
                        String peerName = p.path("peer").asText("").trim();
                        if (peerName.isEmpty()) continue;
                        JsonNode models = p.path("models");
                        if (models.isArray()) {
                            for (JsonNode m : models) {
                                String mid = m.path("id").asText("").trim();
                                if (mid.isEmpty()) continue;
                                boolean serving = m.path("serving").asBoolean(false);
                                String qualifiedId = "peer:" + peerName + "/" + mid;
                                String label = mid + " (" + peerName + (serving ? " · live" : "") + ")";
                                discovered.add(new ModelOption(
                                        qualifiedId, label, "peer", peerName, "peer-model", serving));
                            }
                        }
                    }
                }
                cachedPeerModels = List.copyOf(discovered);
                lastPeerModelsFetchMs = System.currentTimeMillis();
            } catch (Exception e) {
                log.debug("Async peer models discovery failed: {}", e.getMessage());
                lastPeerModelsFetchMs = System.currentTimeMillis();
            } finally {
                peerModelsRefreshInFlight.set(false);
            }
        });
    }

    private PeerSnapshot parsePeerSnapshot(String peerName, JsonNode p, long nowMs) {
        boolean reachable = p.path("reachable").asBoolean(false);
        boolean inboundOnly = p.path("inboundOnly").asBoolean(false);
        String address = p.path("address").asText("");
        String hostname = p.path("hostname").asText(peerName);
        String error = p.path("error").asText(null);

        List<AgentEvent> events = parseList(p.path("events"), AgentEvent.class);
        List<ScheduleItem> schedules = parseList(p.path("schedules"), ScheduleItem.class);
        List<ScheduleRunRecord> runs = parseList(p.path("runs"), ScheduleRunRecord.class);
        List<KourierAlert> alerts = parseList(p.path("alerts"), KourierAlert.class);

        List<JsonNode> coordMsgs = new ArrayList<>();
        if (p.path("coordinationMessages").isArray()) {
            p.path("coordinationMessages").forEach(coordMsgs::add);
        }
        List<JsonNode> chanInbox = new ArrayList<>();
        if (p.path("channelInbox").isArray()) {
            p.path("channelInbox").forEach(chanInbox::add);
        }
        return new PeerSnapshot(peerName, reachable, inboundOnly, address, hostname,
                nowMs, error, events, schedules, runs, alerts, coordMsgs, chanInbox);
    }

    private <T> List<T> parseList(JsonNode node, Class<T> type) {
        if (node == null || !node.isArray()) return List.of();
        List<T> out = new ArrayList<>();
        for (JsonNode n : node) {
            try {
                out.add(MAPPER.treeToValue(n, type));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private JsonNode invokeKompileCli(List<String> args, int timeoutSeconds) throws IOException {
        List<String> cmd = resolveKompileCommand();
        if (cmd.isEmpty()) {
            throw new IOException("Kompile CLI binary not found for peer federation.");
        }
        List<String> full = new ArrayList<>(cmd);
        full.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(full);
        pb.redirectErrorStream(false);
        Process process = pb.start();

        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        Thread outReader = drainAsync(process.getInputStream(), stdout);
        Thread errReader = drainAsync(process.getErrorStream(), stderr);

        boolean finished;
        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IOException("Timed out running kompile " + String.join(" ", args));
            }
            outReader.join(1_000);
            errReader.join(1_000);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Interrupted running kompile CLI");
        }

        String outStr = stdout.toString(StandardCharsets.UTF_8).trim();
        String errStr = stderr.toString(StandardCharsets.UTF_8).trim();
        if (outStr.isEmpty()) {
            throw new IOException(errStr.isEmpty() ? "Empty output from kompile CLI" : errStr);
        }
        int jsonStart = outStr.indexOf('{');
        String candidate = jsonStart >= 0 ? outStr.substring(jsonStart) : outStr;
        return MAPPER.readTree(candidate);
    }

    private List<String> resolveKompileCommand() {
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
            if (Files.isExecutable(candidate)) return candidate.toString();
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
        }, "kourier-cli-drain");
        t.setDaemon(true);
        t.start();
        return t;
    }
}
