/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.harness.eval.BuiltinEvalService;
import ai.kompile.cli.main.chat.harness.eval.EvalTrackerStore;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Federated mTLS client that queries tracked evaluations, category leaderboards, reports, and
 * live host resource snapshots across the local node and all paired TLS peers in parallel.
 */
public final class PeerEvalClient {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int CONNECT_TIMEOUT_MS = 3_000;
    private static final int READ_TIMEOUT_MS = 10_000;
    private static final int FEDERATED_TIMEOUT_SECONDS = 12;

    private PeerEvalClient() { }

    public record FederatedRecordsResult(
            List<EvalTrackerStore.TrackedEvalRecord> records,
            List<String> peersQueried,
            List<String> peerErrors
    ) { }

    public record FederatedResourcesResult(
            List<PeerResourceSnapshot.Snapshot> peers,
            List<String> peerErrors
    ) { }

    /**
     * Collects tracked eval records across {@code peerScope} ({@code null}/{@code "all"} = local + all paired TLS peers,
     * {@code "local"} = local only, or a specific peer name).
     */
    public static FederatedRecordsResult collectRecords(
            Path kompileHome,
            Path workDir,
            String peerScope,
            EvalTrackerStore.QueryFilter remotePushdownFilter) {

        Path home = normalizeHome(kompileHome);
        Path wd = workDir == null ? home : workDir.toAbsolutePath().normalize();
        String scope = peerScope == null ? "all" : peerScope.trim();
        boolean includeLocal = scope.isEmpty() || "all".equalsIgnoreCase(scope) || "local".equalsIgnoreCase(scope);
        boolean includeRemote = scope.isEmpty() || "all".equalsIgnoreCase(scope) || !"local".equalsIgnoreCase(scope);

        List<EvalTrackerStore.TrackedEvalRecord> merged = new ArrayList<>();
        List<String> peersQueried = new ArrayList<>();
        List<String> peerErrors = new ArrayList<>();

        if (includeLocal) {
            peersQueried.add("local");
            EvalTrackerStore localStore = new EvalTrackerStore(home, wd);
            merged.addAll(localStore.loadAllRecords());
        }

        if (includeRemote) {
            List<String> targets = resolveTargetPeers(home, scope, peerErrors);
            if (!targets.isEmpty()) {
                ExecutorService pool = Executors.newFixedThreadPool(Math.min(6, targets.size()), r -> {
                    Thread t = new Thread(r, "kompile-peer-eval-query");
                    t.setDaemon(true);
                    return t;
                });
                try {
                    record PeerFuture(String peer, Future<List<EvalTrackerStore.TrackedEvalRecord>> future) { }
                    List<PeerFuture> futures = new ArrayList<>();
                    for (String peerName : targets) {
                        peersQueried.add(peerName);
                        Callable<List<EvalTrackerStore.TrackedEvalRecord>> task =
                                () -> fetchPeerRecords(home, peerName, remotePushdownFilter);
                        futures.add(new PeerFuture(peerName, pool.submit(task)));
                    }
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(FEDERATED_TIMEOUT_SECONDS);
                    for (PeerFuture pf : futures) {
                        long remMs = Math.max(250L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                        try {
                            merged.addAll(pf.future().get(remMs, TimeUnit.MILLISECONDS));
                        } catch (TimeoutException te) {
                            pf.future().cancel(true);
                            peerErrors.add(pf.peer() + ": timed out after " + FEDERATED_TIMEOUT_SECONDS + "s");
                        } catch (ExecutionException ee) {
                            peerErrors.add(pf.peer() + ": " + safeError(ee.getCause()));
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            peerErrors.add(pf.peer() + ": interrupted");
                        }
                    }
                } finally {
                    pool.shutdownNow();
                }
            }
        }

        return new FederatedRecordsResult(merged, peersQueried, peerErrors);
    }

    /** Returns federated category summaries across local + paired peers. */
    public static ObjectNode listCategories(Path kompileHome, Path workDir, String peerScope) {
        FederatedRecordsResult fed = collectRecords(kompileHome, workDir, peerScope, null);
        ObjectNode out = EvalTrackerStore.categoriesToJson(fed.records(), MAPPER);
        attachPeerMeta(out, peerScope, fed.peersQueried(), fed.peerErrors());
        return out;
    }

    /** Browses tracked eval records across local + paired peers with filtering, sorting, and pagination. */
    public static ObjectNode browseTracker(
            Path kompileHome,
            Path workDir,
            String peerScope,
            EvalTrackerStore.QueryFilter filter) {
        FederatedRecordsResult fed = collectRecords(kompileHome, workDir, peerScope, filter);
        // Apply unified filter/sort/page across merged records (ignoring peer filter if scope already narrowed)
        EvalTrackerStore.QueryFilter mergedFilter = filter == null
                ? EvalTrackerStore.QueryFilter.empty()
                : new EvalTrackerStore.QueryFilter(
                        filter.category(), filter.family(), filter.suiteId(), filter.model(),
                        filter.provider(), null, filter.source(), filter.query(),
                        filter.minScore(), filter.sortBy(), filter.limit(), filter.offset());
        ObjectNode out = EvalTrackerStore.recordsPageToJson(fed.records(), mergedFilter, MAPPER);
        attachPeerMeta(out, peerScope, fed.peersQueried(), fed.peerErrors());
        return out;
    }

    /** Returns global per-category model leaderboard aggregated across local + paired peers. */
    public static ObjectNode leaderboard(
            Path kompileHome,
            Path workDir,
            String categoryFilter,
            String peerScope,
            int limit) {
        EvalTrackerStore.QueryFilter pushdown = new EvalTrackerStore.QueryFilter(
                categoryFilter, null, null, null, null, null, null, null, null, "score", 500, 0);
        FederatedRecordsResult fed = collectRecords(kompileHome, workDir, peerScope, pushdown);
        List<EvalTrackerStore.CategoryModelRanking> rankings =
                EvalTrackerStore.computeLeaderboard(fed.records(), categoryFilter, limit > 0 ? limit : 50);
        ObjectNode out = EvalTrackerStore.leaderboardToJson(rankings, categoryFilter, MAPPER);
        attachPeerMeta(out, peerScope, fed.peersQueried(), fed.peerErrors());
        return out;
    }

    /** Fetches a full saved eval report from {@code "local"} or a specific remote peer. */
    public static ObjectNode fetchReport(Path kompileHome, Path workDir, String peerName, String reportId) throws IOException {
        if (reportId == null || reportId.isBlank()) {
            throw new IllegalArgumentException("reportId is required");
        }
        Path home = normalizeHome(kompileHome);
        Path wd = workDir == null ? home : workDir.toAbsolutePath().normalize();
        if (peerName == null || peerName.isBlank() || "local".equalsIgnoreCase(peerName.trim())) {
            BuiltinEvalService svc = new BuiltinEvalService(wd, home.resolve("evals").resolve("jobs"), null);
            ObjectNode report = svc.getReport(reportId.trim());
            report.put("peer", "local");
            return report;
        }
        String cleanPeer = peerName.trim();
        ObjectNode req = SyncProtocol.request(1, PeerEvalHandler.OP_EVAL_REPORT);
        req.put("reportId", reportId.trim());
        JsonNode resp = sendPeerRequest(home, cleanPeer, req);
        ObjectNode out = resp.isObject() ? ((ObjectNode) resp).deepCopy() : MAPPER.createObjectNode();
        out.put("peer", cleanPeer);
        return out;
    }

    /** Probes live resource availability and hosted models across local + paired TLS peers in parallel. */
    public static FederatedResourcesResult probeAllResources(
            Path kompileHome,
            Path workDir,
            CoordinationStateManager coordination,
            String peerScope) {

        Path home = normalizeHome(kompileHome);
        Path wd = workDir == null ? home : workDir.toAbsolutePath().normalize();
        String scope = peerScope == null ? "all" : peerScope.trim();
        boolean includeLocal = scope.isEmpty() || "all".equalsIgnoreCase(scope) || "local".equalsIgnoreCase(scope);
        boolean includeRemote = scope.isEmpty() || "all".equalsIgnoreCase(scope) || !"local".equalsIgnoreCase(scope);

        List<PeerResourceSnapshot.Snapshot> snapshots = new ArrayList<>();
        List<String> peerErrors = new ArrayList<>();

        if (includeLocal) {
            Path installRoot = PeerService.resolveInstallRootFor(home);
            snapshots.add(PeerResourceSnapshot.sampleLocal(
                    "local", home, installRoot, wd, coordination, true, true, true));
        }

        if (includeRemote) {
            List<String> targets = resolveTargetPeers(home, scope, peerErrors);
            if (!targets.isEmpty()) {
                ExecutorService pool = Executors.newFixedThreadPool(Math.min(6, targets.size()), r -> {
                    Thread t = new Thread(r, "kompile-peer-resource-probe");
                    t.setDaemon(true);
                    return t;
                });
                try {
                    record PeerFuture(String peer, Future<PeerResourceSnapshot.Snapshot> future) { }
                    List<PeerFuture> futures = new ArrayList<>();
                    for (String peerName : targets) {
                        futures.add(new PeerFuture(peerName, pool.submit(() -> probeRemoteResources(home, peerName))));
                    }
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(FEDERATED_TIMEOUT_SECONDS);
                    for (PeerFuture pf : futures) {
                        long remMs = Math.max(250L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                        try {
                            PeerResourceSnapshot.Snapshot snap = pf.future().get(remMs, TimeUnit.MILLISECONDS);
                            snapshots.add(snap);
                            if (!snap.online() && snap.error() != null) {
                                peerErrors.add(pf.peer() + ": " + snap.error());
                            }
                        } catch (TimeoutException te) {
                            pf.future().cancel(true);
                            String msg = "timed out after " + FEDERATED_TIMEOUT_SECONDS + "s";
                            snapshots.add(PeerResourceSnapshot.offline(pf.peer(), msg));
                            peerErrors.add(pf.peer() + ": " + msg);
                        } catch (ExecutionException ee) {
                            String msg = safeError(ee.getCause());
                            snapshots.add(PeerResourceSnapshot.offline(pf.peer(), msg));
                            peerErrors.add(pf.peer() + ": " + msg);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            snapshots.add(PeerResourceSnapshot.offline(pf.peer(), "interrupted"));
                            peerErrors.add(pf.peer() + ": interrupted");
                        }
                    }
                } finally {
                    pool.shutdownNow();
                }
            }
        }

        snapshots.sort(Comparator.comparing((PeerResourceSnapshot.Snapshot s) -> !"local".equals(s.peer()))
                .thenComparing(Comparator.comparingDouble(PeerResourceSnapshot.Snapshot::availabilityScore).reversed())
                .thenComparing(PeerResourceSnapshot.Snapshot::peer));
        return new FederatedResourcesResult(snapshots, peerErrors);
    }

    public static ObjectNode resourcesToJson(FederatedResourcesResult res) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("peerCount", res.peers().size());
        long onlineCount = res.peers().stream().filter(PeerResourceSnapshot.Snapshot::online).count();
        out.put("onlineCount", onlineCount);
        ArrayNode arr = out.putArray("peers");
        for (PeerResourceSnapshot.Snapshot snap : res.peers()) {
            arr.add(PeerResourceSnapshot.toJson(snap, MAPPER));
        }
        if (!res.peerErrors().isEmpty()) {
            ArrayNode errs = out.putArray("peerErrors");
            res.peerErrors().forEach(errs::add);
        }
        return out;
    }

    // ── Single-peer wire helpers ──────────────────────────────────────────

    private static List<EvalTrackerStore.TrackedEvalRecord> fetchPeerRecords(
            Path home, String peerName, EvalTrackerStore.QueryFilter filter) throws IOException {
        ObjectNode req = SyncProtocol.request(1, PeerEvalHandler.OP_EVAL_RECORDS);
        req.put("limit", 500);
        req.put("offset", 0);
        if (filter != null) {
            if (filter.category() != null && !filter.category().isBlank()) req.put("category", filter.category());
            if (filter.family() != null && !filter.family().isBlank()) req.put("family", filter.family());
            if (filter.suiteId() != null && !filter.suiteId().isBlank()) req.put("suite", filter.suiteId());
            if (filter.model() != null && !filter.model().isBlank()) req.put("model", filter.model());
            if (filter.provider() != null && !filter.provider().isBlank()) req.put("provider", filter.provider());
            if (filter.source() != null && !filter.source().isBlank()) req.put("source", filter.source());
            if (filter.query() != null && !filter.query().isBlank()) req.put("query", filter.query());
            if (filter.minScore() != null) req.put("minScore", filter.minScore());
        }
        JsonNode resp = sendPeerRequest(home, peerName, req);
        List<EvalTrackerStore.TrackedEvalRecord> out = new ArrayList<>();
        JsonNode recs = resp.path("records");
        if (recs.isArray()) {
            for (JsonNode r : recs) {
                EvalTrackerStore.TrackedEvalRecord parsed = EvalTrackerStore.recordFromJson(r);
                out.add(parsed.copyWithPeer(peerName, parsed.hostname));
            }
        }
        return out;
    }

    private static PeerResourceSnapshot.Snapshot probeRemoteResources(Path home, String peerName) {
        try {
            ObjectNode req = SyncProtocol.request(1, PeerEvalHandler.OP_EVAL_RESOURCES);
            JsonNode resp = sendPeerRequest(home, peerName, req);
            JsonNode resNode = resp.path("resources");
            if (resNode.isObject()) {
                return PeerResourceSnapshot.fromJson(peerName, resNode);
            }
            return PeerResourceSnapshot.offline(peerName, "Peer returned empty resource snapshot.");
        } catch (Exception e) {
            return PeerResourceSnapshot.offline(peerName, safeError(e));
        }
    }

    private static JsonNode sendPeerRequest(Path home, String peerName, ObjectNode request) throws IOException {
        SyncPeerStore store = new SyncPeerStore(home);
        ObjectNode peer = store.loadPeer(peerName)
                .orElseThrow(() -> new IOException("Unknown peer: " + peerName));
        if (!isTlsPeer(peer)) {
            throw new IOException("Peer '" + peerName + "' is not a reachable TLS peer.");
        }
        String address = peer.path("address").asText("");
        String fingerprint = peer.path("fingerprint").asText("");
        String token = PeerTls.readSecret(Path.of(peer.path("tokenFile").asText("")));
        try (PeerConnection conn = new PeerConnection(address, fingerprint, token)
                .withTimeouts(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)) {
            JsonNode resp = conn.request(request);
            if (!resp.path("ok").asBoolean(false)) {
                throw new IOException(resp.path("error").asText("Peer rejected " + request.path("op").asText() + " request."));
            }
            return resp;
        }
    }

    private static List<String> resolveTargetPeers(Path home, String scope, List<String> peerErrors) {
        Set<String> targets = new LinkedHashSet<>();
        SyncPeerStore store = new SyncPeerStore(home);
        try {
            if (scope == null || scope.isBlank() || "all".equalsIgnoreCase(scope)) {
                for (String name : store.listPeers()) {
                    store.loadPeer(name).ifPresent(peer -> {
                        if (isTlsPeer(peer)) {
                            targets.add(name);
                        }
                    });
                }
            } else if (!"local".equalsIgnoreCase(scope)) {
                var opt = store.loadPeer(scope);
                if (opt.isEmpty()) {
                    peerErrors.add(scope + ": unknown peer");
                } else if (!isTlsPeer(opt.get())) {
                    peerErrors.add(scope + ": inbound-only or non-TLS peer (no reachable address)");
                } else {
                    targets.add(scope);
                }
            }
        } catch (IOException e) {
            peerErrors.add("peer-store: " + safeError(e));
        }
        return new ArrayList<>(targets);
    }

    private static boolean isTlsPeer(ObjectNode peer) {
        String address = peer.path("address").asText("").trim();
        String fingerprint = peer.path("fingerprint").asText("").trim();
        String tokenFile = peer.path("tokenFile").asText("").trim();
        return !address.isEmpty() && !fingerprint.isEmpty() && !tokenFile.isEmpty();
    }

    private static void attachPeerMeta(ObjectNode out, String peerScope, List<String> peersQueried, List<String> peerErrors) {
        out.put("peerScope", peerScope == null || peerScope.isBlank() ? "all" : peerScope.trim());
        ArrayNode queried = out.putArray("peersQueried");
        peersQueried.forEach(queried::add);
        if (!peerErrors.isEmpty()) {
            ArrayNode errs = out.putArray("peerErrors");
            peerErrors.forEach(errs::add);
        }
    }

    private static Path normalizeHome(Path kompileHome) {
        return (kompileHome == null ? KompileHome.homeDirectory().toPath() : kompileHome)
                .toAbsolutePath().normalize();
    }

    private static String safeError(Throwable t) {
        if (t == null) return "unknown error";
        String m = t.getMessage();
        return (m == null || m.isBlank()) ? t.getClass().getSimpleName() : m;
    }
}
