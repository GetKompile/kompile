/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.harness.ModelPerformanceRecord;
import ai.kompile.cli.main.chat.harness.ModelPerformanceStore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Durable, peer-accessible evaluation tracker persisted at {@code <kompileHome>/evals/tracker.json}.
 *
 * <p>Combines explicitly recorded eval runs with auto-harvested local evidence from:
 * <ul>
 *   <li>Built-in comparison reports ({@code *-compare.json} and optional {@code *-economics.json})</li>
 *   <li>Custom suite runs ({@code <kompileHome>/eval-results.json})</li>
 *   <li>Live harness performance records ({@code <kompileHome>/perf-data.json}, aggregated per category &amp; model)</li>
 * </ul>
 * Every entry is mapped to a canonical {@link EvalCategory} so browsers and the peer task scheduler
 * can rank models by task type across local and remote peers.</p>
 */
public final class EvalTrackerStore {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_PERSISTED_RECORDS = 2_000;
    private static final double PRIOR_WEIGHT = 0.5;
    private static final double PRIOR_MEAN_SCORE = 0.50;

    private final Path kompileHome;
    private final Path workingDirectory;
    private final Path explicitEvalsDir;
    private final Path trackerFile;
    private final String localPeerLabel;
    private final String localHostname;

    public EvalTrackerStore() {
        this(KompileHome.homeDirectory().toPath(), Path.of("."), null);
    }

    public EvalTrackerStore(Path kompileHome, Path workingDirectory) {
        this(kompileHome, workingDirectory, null);
    }

    public EvalTrackerStore(Path kompileHome, Path workingDirectory, Path explicitEvalsDir) {
        this.kompileHome = (kompileHome == null ? KompileHome.homeDirectory().toPath() : kompileHome)
                .toAbsolutePath().normalize();
        this.workingDirectory = (workingDirectory == null ? Path.of(".") : workingDirectory)
                .toAbsolutePath().normalize();
        this.explicitEvalsDir = explicitEvalsDir == null ? null : explicitEvalsDir.toAbsolutePath().normalize();
        this.trackerFile = this.kompileHome.resolve("evals").resolve("tracker.json");
        this.localPeerLabel = "local";
        this.localHostname = KompileHomeIdentity.localHostname();
    }

    public Path trackerFile() {
        return trackerFile;
    }

    public Path kompileHome() {
        return kompileHome;
    }

    // ── Data model ────────────────────────────────────────────────────────

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class TrackedEvalRecord {
        @JsonProperty public String recordId;
        @JsonProperty public String source; // manual | builtin-report | eval-suite | performance-harness
        @JsonProperty public String category;
        @JsonProperty public List<String> tags = new ArrayList<>();
        @JsonProperty public String family;
        @JsonProperty public String suiteId;
        @JsonProperty public String arm;
        @JsonProperty public String model;
        @JsonProperty public String provider;
        @JsonProperty public String peer;
        @JsonProperty public String hostname;
        @JsonProperty public boolean localModel;
        @JsonProperty public double score; // normalized [0.0, 1.0]
        @JsonProperty public String primaryMetricName;
        @JsonProperty public double primaryMetricRaw;
        @JsonProperty public int passedCases;
        @JsonProperty public int totalCases;
        @JsonProperty public int errorCount;
        @JsonProperty public double latencyP50Ms;
        @JsonProperty public double tokensPerSec;
        @JsonProperty public Double costPer1MTokensUsd;
        @JsonProperty public Boolean qualityFloorPassed;
        @JsonProperty public String reportId;
        @JsonProperty public String recordedAt;

        public TrackedEvalRecord copyWithPeer(String peerName, String host) {
            TrackedEvalRecord c = new TrackedEvalRecord();
            c.recordId = recordId;
            c.source = source;
            c.category = category;
            c.tags = tags == null ? new ArrayList<>() : new ArrayList<>(tags);
            c.family = family;
            c.suiteId = suiteId;
            c.arm = arm;
            c.model = model;
            c.provider = provider;
            c.peer = peerName;
            c.hostname = (host != null && !host.isBlank()) ? host : hostname;
            c.localModel = localModel;
            c.score = score;
            c.primaryMetricName = primaryMetricName;
            c.primaryMetricRaw = primaryMetricRaw;
            c.passedCases = passedCases;
            c.totalCases = totalCases;
            c.errorCount = errorCount;
            c.latencyP50Ms = latencyP50Ms;
            c.tokensPerSec = tokensPerSec;
            c.costPer1MTokensUsd = costPer1MTokensUsd;
            c.qualityFloorPassed = qualityFloorPassed;
            c.reportId = reportId;
            c.recordedAt = recordedAt;
            return c;
        }
    }

    public record QueryFilter(
            String category,
            String family,
            String suiteId,
            String model,
            String provider,
            String peer,
            String source,
            String query,
            Double minScore,
            String sortBy,
            int limit,
            int offset
    ) {
        public static QueryFilter empty() {
            return new QueryFilter(null, null, null, null, null, null, null, null, null, "recent", 100, 0);
        }
    }

    public record CategoryModelRanking(
            String category,
            String model,
            String provider,
            String peer,
            String hostname,
            boolean localModel,
            double meanScore,
            double confidenceAdjustedScore,
            int sampleCount,
            int totalCases,
            int totalErrors,
            double errorRate,
            double avgLatencyMs,
            double avgTokensPerSec,
            Double avgCostPer1MUsd,
            String latestRecordedAt,
            String latestReportId,
            List<String> suites
    ) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static final class PersistedTracker {
        @JsonProperty public int schemaVersion = 1;
        @JsonProperty public String updatedAt;
        @JsonProperty public List<TrackedEvalRecord> records = new ArrayList<>();
    }

    // ── Write API ─────────────────────────────────────────────────────────

    /** Persists a new or updated eval record into {@code tracker.json}. */
    public synchronized TrackedEvalRecord record(TrackedEvalRecord input) throws IOException {
        Objects.requireNonNull(input, "TrackedEvalRecord is required");
        TrackedEvalRecord normalized = normalizeRecord(input);
        PersistedTracker data = loadPersisted();
        data.records.removeIf(r -> normalized.recordId.equals(r.recordId));
        data.records.add(normalized);
        if (data.records.size() > MAX_PERSISTED_RECORDS) {
            data.records = new ArrayList<>(data.records.subList(data.records.size() - MAX_PERSISTED_RECORDS, data.records.size()));
        }
        data.updatedAt = Instant.now().toString();
        savePersisted(data);
        return normalized;
    }

    /** Deletes an explicitly persisted record by ID. Returns true if removed. */
    public synchronized boolean deleteRecord(String recordId) throws IOException {
        if (recordId == null || recordId.isBlank()) {
            return false;
        }
        PersistedTracker data = loadPersisted();
        boolean removed = data.records.removeIf(r -> recordId.equals(r.recordId));
        if (removed) {
            data.updatedAt = Instant.now().toString();
            savePersisted(data);
        }
        return removed;
    }

    // ── Read / Query / Aggregation API ────────────────────────────────────

    /**
     * Loads all tracked records for this host by combining explicitly persisted records
     * with auto-harvested built-in reports, custom eval-results, and performance-harness aggregates.
     */
    public List<TrackedEvalRecord> loadAllRecords() {
        Map<String, TrackedEvalRecord> byId = new LinkedHashMap<>();

        // 1. Explicitly persisted records take precedence
        for (TrackedEvalRecord rec : loadPersisted().records) {
            TrackedEvalRecord norm = normalizeRecord(rec);
            byId.put(norm.recordId, norm);
        }

        // 2. Built-in *-compare.json reports under kompileHome and workingDirectory evals
        for (TrackedEvalRecord rec : harvestBuiltinReports()) {
            byId.putIfAbsent(rec.recordId, rec);
        }

        // 3. Custom EvalResultStore (<kompileHome>/eval-results.json)
        for (TrackedEvalRecord rec : harvestEvalResultStore()) {
            byId.putIfAbsent(rec.recordId, rec);
        }

        // 4. Live ModelPerformanceStore (<kompileHome>/perf-data.json), aggregated per (category, model, provider)
        for (TrackedEvalRecord rec : harvestModelPerformanceStore()) {
            byId.putIfAbsent(rec.recordId, rec);
        }

        return new ArrayList<>(byId.values());
    }

    /** Filters, sorts, and paginates records from a given collection. */
    public static List<TrackedEvalRecord> filterAndSort(List<TrackedEvalRecord> all, QueryFilter filter) {
        QueryFilter f = filter == null ? QueryFilter.empty() : filter;
        String catFilter = normalizeFilterCategory(f.category());
        String famFilter = norm(f.family());
        String suiteFilter = norm(f.suiteId());
        String modelFilter = norm(f.model());
        String provFilter = norm(f.provider());
        String peerFilter = norm(f.peer());
        String sourceFilter = norm(f.source());
        String query = norm(f.query());

        List<TrackedEvalRecord> matched = new ArrayList<>();
        for (TrackedEvalRecord r : all) {
            if (!catFilter.isEmpty() && !catFilter.equalsIgnoreCase(safe(r.category))) {
                continue;
            }
            if (!famFilter.isEmpty() && !famFilter.equalsIgnoreCase(safe(r.family))) {
                continue;
            }
            if (!suiteFilter.isEmpty() && !safe(r.suiteId).toLowerCase(Locale.ROOT).contains(suiteFilter)) {
                continue;
            }
            if (!modelFilter.isEmpty() && !safe(r.model).toLowerCase(Locale.ROOT).contains(modelFilter)) {
                continue;
            }
            if (!provFilter.isEmpty() && !safe(r.provider).toLowerCase(Locale.ROOT).contains(provFilter)) {
                continue;
            }
            if (!peerFilter.isEmpty() && !"all".equals(peerFilter)
                    && !peerFilter.equalsIgnoreCase(safe(r.peer))) {
                continue;
            }
            if (!sourceFilter.isEmpty() && !sourceFilter.equalsIgnoreCase(safe(r.source))) {
                continue;
            }
            if (f.minScore() != null && r.score < f.minScore()) {
                continue;
            }
            if (!query.isEmpty()) {
                boolean hit = contains(r.recordId, query)
                        || contains(r.category, query)
                        || contains(r.family, query)
                        || contains(r.suiteId, query)
                        || contains(r.arm, query)
                        || contains(r.model, query)
                        || contains(r.provider, query)
                        || contains(r.peer, query)
                        || contains(r.hostname, query)
                        || contains(r.reportId, query)
                        || (r.tags != null && r.tags.stream().anyMatch(t -> contains(t, query)));
                if (!hit) {
                    continue;
                }
            }
            matched.add(r);
        }

        String sort = norm(f.sortBy());
        Comparator<TrackedEvalRecord> cmp = switch (sort) {
            case "score", "best" -> Comparator.comparingDouble((TrackedEvalRecord r) -> r.score).reversed()
                    .thenComparing(r -> safe(r.recordedAt), Comparator.reverseOrder());
            case "latency", "fastest" -> Comparator.comparingDouble((TrackedEvalRecord r) ->
                    r.latencyP50Ms > 0 ? r.latencyP50Ms : Double.MAX_VALUE)
                    .thenComparing(Comparator.comparingDouble((TrackedEvalRecord r) -> r.score).reversed());
            case "throughput", "tok_s", "toks" -> Comparator.comparingDouble((TrackedEvalRecord r) -> r.tokensPerSec).reversed()
                    .thenComparing(Comparator.comparingDouble((TrackedEvalRecord r) -> r.score).reversed());
            default -> Comparator.comparing((TrackedEvalRecord r) -> safe(r.recordedAt), Comparator.reverseOrder())
                    .thenComparingDouble(r -> -r.score);
        };
        matched.sort(cmp);
        return matched;
    }

    /** Computes per-category model leaderboard rankings from a collection of records. */
    public static List<CategoryModelRanking> computeLeaderboard(
            List<TrackedEvalRecord> records, String categoryFilter, int limit) {
        String catFilter = normalizeFilterCategory(categoryFilter);

        record Key(String category, String model, String provider, String peer) { }
        Map<Key, List<TrackedEvalRecord>> grouped = new LinkedHashMap<>();
        for (TrackedEvalRecord r : records) {
            String cat = EvalCategory.resolve(r.category).id();
            if (!catFilter.isEmpty() && !catFilter.equalsIgnoreCase(cat)) {
                continue;
            }
            String model = safe(r.model);
            if (model.isEmpty()) {
                continue;
            }
            String provider = safe(r.provider);
            String peer = safe(r.peer).isEmpty() ? "local" : r.peer;
            grouped.computeIfAbsent(new Key(cat, model, provider, peer), k -> new ArrayList<>()).add(r);
        }

        List<CategoryModelRanking> rankings = new ArrayList<>();
        for (Map.Entry<Key, List<TrackedEvalRecord>> e : grouped.entrySet()) {
            Key k = e.getKey();
            List<TrackedEvalRecord> group = e.getValue();
            int n = group.size();
            double sumScore = 0.0;
            int totalCases = 0;
            int totalErrors = 0;
            double sumLatency = 0.0;
            int latencyCount = 0;
            double sumTokS = 0.0;
            int tokSCount = 0;
            double sumCost = 0.0;
            int costCount = 0;
            boolean localModel = false;
            String hostname = "";
            String latestAt = "";
            String latestReportId = "";
            Set<String> suites = new LinkedHashSet<>();

            for (TrackedEvalRecord r : group) {
                sumScore += clamp01(r.score);
                totalCases += Math.max(0, r.totalCases);
                totalErrors += Math.max(0, r.errorCount);
                if (r.latencyP50Ms > 0) {
                    sumLatency += r.latencyP50Ms;
                    latencyCount++;
                }
                if (r.tokensPerSec > 0) {
                    sumTokS += r.tokensPerSec;
                    tokSCount++;
                }
                if (r.costPer1MTokensUsd != null && r.costPer1MTokensUsd >= 0) {
                    sumCost += r.costPer1MTokensUsd;
                    costCount++;
                }
                if (r.localModel) {
                    localModel = true;
                }
                if (hostname.isEmpty() && r.hostname != null && !r.hostname.isBlank()) {
                    hostname = r.hostname;
                }
                if (r.suiteId != null && !r.suiteId.isBlank()) {
                    suites.add(r.suiteId);
                }
                if (safe(r.recordedAt).compareTo(latestAt) >= 0) {
                    latestAt = safe(r.recordedAt);
                    if (r.reportId != null && !r.reportId.isBlank()) {
                        latestReportId = r.reportId;
                    }
                }
            }

            double meanScore = n > 0 ? sumScore / n : 0.0;
            double confidenceAdjusted = (sumScore + PRIOR_WEIGHT * PRIOR_MEAN_SCORE) / (n + PRIOR_WEIGHT);
            double errorRate = totalCases > 0 ? (double) totalErrors / totalCases : 0.0;
            double avgLatency = latencyCount > 0 ? sumLatency / latencyCount : 0.0;
            double avgTokS = tokSCount > 0 ? sumTokS / tokSCount : 0.0;
            Double avgCost = costCount > 0 ? sumCost / costCount : null;

            rankings.add(new CategoryModelRanking(
                    k.category(), k.model(), k.provider(), k.peer(), hostname, localModel,
                    round4(meanScore), round4(confidenceAdjusted), n, totalCases, totalErrors,
                    round4(errorRate), round2(avgLatency), round2(avgTokS),
                    avgCost == null ? null : round4(avgCost),
                    latestAt, latestReportId, new ArrayList<>(suites)));
        }

        rankings.sort(Comparator.comparingDouble(CategoryModelRanking::confidenceAdjustedScore).reversed()
                .thenComparingDouble(CategoryModelRanking::meanScore).reversed()
                .thenComparingInt(CategoryModelRanking::sampleCount).reversed()
                .thenComparing(CategoryModelRanking::model));

        if (limit > 0 && rankings.size() > limit) {
            return new ArrayList<>(rankings.subList(0, limit));
        }
        return rankings;
    }

    /** Builds JSON response with all canonical categories plus live record counts and top models. */
    public static ObjectNode categoriesToJson(List<TrackedEvalRecord> records, ObjectMapper mapper) {
        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        ArrayNode catsArr = out.putArray("categories");

        Map<String, List<TrackedEvalRecord>> byCategory = new LinkedHashMap<>();
        for (TrackedEvalRecord r : records) {
            String catId = EvalCategory.resolve(r.category).id();
            byCategory.computeIfAbsent(catId, k -> new ArrayList<>()).add(r);
        }
        Map<String, Integer> suiteCountsByCat = new LinkedHashMap<>();
        for (BuiltinEvalCatalog.SuiteSpec spec : BuiltinEvalCatalog.suites()) {
            String catId = EvalCategory.forSuiteAndFamily(spec.id(), spec.family()).id();
            suiteCountsByCat.merge(catId, 1, Integer::sum);
        }

        int totalWithRecords = 0;
        for (EvalCategory cat : EvalCategory.all()) {
            ObjectNode cn = cat.toJson(mapper);
            List<TrackedEvalRecord> catRecs = byCategory.getOrDefault(cat.id(), List.of());
            List<CategoryModelRanking> board = computeLeaderboard(catRecs, cat.id(), 3);
            Set<String> models = new LinkedHashSet<>();
            Set<String> peers = new LinkedHashSet<>();
            String latestAt = "";
            for (TrackedEvalRecord r : catRecs) {
                if (r.model != null && !r.model.isBlank()) models.add(r.model);
                if (r.peer != null && !r.peer.isBlank()) peers.add(r.peer);
                if (safe(r.recordedAt).compareTo(latestAt) > 0) latestAt = safe(r.recordedAt);
            }
            if (!catRecs.isEmpty()) {
                totalWithRecords++;
            }
            cn.put("suiteCount", suiteCountsByCat.getOrDefault(cat.id(), 0));
            cn.put("recordCount", catRecs.size());
            cn.put("modelCount", models.size());
            ArrayNode peersArr = cn.putArray("peers");
            peers.forEach(peersArr::add);
            if (!latestAt.isEmpty()) {
                cn.put("latestRecordedAt", latestAt);
            }
            if (!board.isEmpty()) {
                CategoryModelRanking top = board.get(0);
                cn.put("bestModel", top.model());
                cn.put("bestProvider", top.provider());
                cn.put("bestPeer", top.peer());
                cn.put("bestScore", top.meanScore());
                cn.put("bestConfidenceScore", top.confidenceAdjustedScore());
                ArrayNode topModels = cn.putArray("topModels");
                for (CategoryModelRanking r : board) {
                    topModels.add(rankingToJson(r, mapper));
                }
            }
            catsArr.add(cn);
        }

        out.put("totalCategories", EvalCategory.all().size());
        out.put("populatedCategories", totalWithRecords);
        out.put("totalRecords", records.size());
        return out;
    }

    public ObjectNode queryToJson(QueryFilter filter) {
        return recordsPageToJson(loadAllRecords(), filter, MAPPER);
    }

    public static ObjectNode recordsPageToJson(List<TrackedEvalRecord> all, QueryFilter filter, ObjectMapper mapper) {
        QueryFilter f = filter == null ? QueryFilter.empty() : filter;
        List<TrackedEvalRecord> filtered = filterAndSort(all, f);
        int limit = f.limit() > 0 ? Math.min(f.limit(), 500) : 100;
        int offset = Math.max(0, f.offset());
        int end = Math.min(filtered.size(), offset + limit);
        List<TrackedEvalRecord> page = offset < filtered.size() ? filtered.subList(offset, end) : List.of();

        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        out.put("total", filtered.size());
        out.put("returned", page.size());
        out.put("offset", offset);
        out.put("limit", limit);
        ArrayNode arr = out.putArray("records");
        for (TrackedEvalRecord r : page) {
            arr.add(recordToJson(r, mapper));
        }
        return out;
    }

    public static ObjectNode leaderboardToJson(List<CategoryModelRanking> rankings, String categoryFilter, ObjectMapper mapper) {
        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        if (categoryFilter != null && !categoryFilter.isBlank() && !"all".equalsIgnoreCase(categoryFilter.trim())) {
            out.put("category", EvalCategory.resolve(categoryFilter).id());
        }
        out.put("count", rankings.size());
        ArrayNode arr = out.putArray("rankings");
        for (CategoryModelRanking r : rankings) {
            arr.add(rankingToJson(r, mapper));
        }
        return out;
    }

    public static ObjectNode recordToJson(TrackedEvalRecord r, ObjectMapper mapper) {
        ObjectNode n = mapper.createObjectNode();
        n.put("recordId", safe(r.recordId));
        n.put("source", safe(r.source));
        n.put("category", EvalCategory.resolve(r.category).id());
        ArrayNode tags = n.putArray("tags");
        if (r.tags != null) {
            r.tags.forEach(tags::add);
        }
        n.put("family", safe(r.family));
        n.put("suiteId", safe(r.suiteId));
        n.put("arm", safe(r.arm));
        n.put("model", safe(r.model));
        n.put("provider", safe(r.provider));
        n.put("peer", safe(r.peer).isEmpty() ? "local" : r.peer);
        n.put("hostname", safe(r.hostname));
        n.put("localModel", r.localModel);
        n.put("score", round4(clamp01(r.score)));
        n.put("primaryMetricName", safe(r.primaryMetricName));
        n.put("primaryMetricRaw", r.primaryMetricRaw);
        n.put("passedCases", r.passedCases);
        n.put("totalCases", r.totalCases);
        n.put("errorCount", r.errorCount);
        if (r.latencyP50Ms > 0) n.put("latencyP50Ms", round2(r.latencyP50Ms));
        if (r.tokensPerSec > 0) n.put("tokensPerSec", round2(r.tokensPerSec));
        if (r.costPer1MTokensUsd != null) n.put("costPer1MTokensUsd", round4(r.costPer1MTokensUsd));
        if (r.qualityFloorPassed != null) n.put("qualityFloorPassed", r.qualityFloorPassed);
        if (r.reportId != null && !r.reportId.isBlank()) n.put("reportId", r.reportId);
        n.put("recordedAt", safe(r.recordedAt));
        return n;
    }

    public static TrackedEvalRecord recordFromJson(JsonNode n) {
        TrackedEvalRecord r = new TrackedEvalRecord();
        r.recordId = n.path("recordId").asText("");
        r.source = n.path("source").asText("manual");
        r.category = n.path("category").asText("");
        if (n.path("tags").isArray()) {
            for (JsonNode t : n.path("tags")) {
                if (t.isTextual() && !t.asText().isBlank()) {
                    r.tags.add(t.asText().trim());
                }
            }
        }
        r.family = n.path("family").asText("");
        r.suiteId = n.path("suiteId").asText("");
        r.arm = n.path("arm").asText("");
        r.model = n.path("model").asText("");
        r.provider = n.path("provider").asText("");
        r.peer = n.path("peer").asText("local");
        r.hostname = n.path("hostname").asText("");
        r.localModel = n.path("localModel").asBoolean(false);
        r.score = n.path("score").asDouble(0.0);
        r.primaryMetricName = n.path("primaryMetricName").asText("score");
        r.primaryMetricRaw = n.path("primaryMetricRaw").asDouble(r.score);
        r.passedCases = n.path("passedCases").asInt(0);
        r.totalCases = n.path("totalCases").asInt(0);
        r.errorCount = n.path("errorCount").asInt(0);
        r.latencyP50Ms = n.path("latencyP50Ms").asDouble(0.0);
        r.tokensPerSec = n.path("tokensPerSec").asDouble(0.0);
        if (n.hasNonNull("costPer1MTokensUsd") && n.get("costPer1MTokensUsd").isNumber()) {
            r.costPer1MTokensUsd = n.get("costPer1MTokensUsd").asDouble();
        }
        if (n.hasNonNull("qualityFloorPassed") && n.get("qualityFloorPassed").isBoolean()) {
            r.qualityFloorPassed = n.get("qualityFloorPassed").asBoolean();
        }
        r.reportId = n.path("reportId").asText("");
        r.recordedAt = n.path("recordedAt").asText("");
        return r;
    }

    public static ObjectNode rankingToJson(CategoryModelRanking r, ObjectMapper mapper) {
        ObjectNode n = mapper.createObjectNode();
        n.put("category", r.category());
        n.put("model", r.model());
        n.put("provider", r.provider());
        n.put("peer", r.peer());
        n.put("hostname", r.hostname());
        n.put("localModel", r.localModel());
        n.put("meanScore", r.meanScore());
        n.put("confidenceAdjustedScore", r.confidenceAdjustedScore());
        n.put("sampleCount", r.sampleCount());
        n.put("totalCases", r.totalCases());
        n.put("totalErrors", r.totalErrors());
        n.put("errorRate", r.errorRate());
        if (r.avgLatencyMs() > 0) n.put("avgLatencyMs", r.avgLatencyMs());
        if (r.avgTokensPerSec() > 0) n.put("avgTokensPerSec", r.avgTokensPerSec());
        if (r.avgCostPer1MUsd() != null) n.put("avgCostPer1MUsd", r.avgCostPer1MUsd());
        n.put("latestRecordedAt", r.latestRecordedAt());
        if (r.latestReportId() != null && !r.latestReportId().isBlank()) {
            n.put("latestReportId", r.latestReportId());
        }
        ArrayNode suites = n.putArray("suites");
        r.suites().forEach(suites::add);
        return n;
    }

    // ── Harvesting existing eval artifacts ────────────────────────────────

    private List<TrackedEvalRecord> harvestBuiltinReports() {
        List<TrackedEvalRecord> out = new ArrayList<>();
        Set<Path> dirs = new LinkedHashSet<>();

        Path homeEvals = kompileHome.resolve("evals");
        addIfDir(dirs, homeEvals.resolve("runs"));
        addIfDir(dirs, homeEvals.resolve("runs").resolve("long-context"));
        addIfDir(dirs, homeEvals.resolve("runs").resolve("computer-use"));
        // Also scan any nested subdirectories under <kompileHome>/evals/runs/
        Path homeRuns = homeEvals.resolve("runs");
        if (Files.isDirectory(homeRuns)) {
            try (Stream<Path> s = Files.list(homeRuns)) {
                s.filter(Files::isDirectory).forEach(dirs::add);
            } catch (IOException ignored) { }
        }

        // Only scan repo evalsDir when running against the default user home (avoid leaking host reports into isolated peer tests)
        Path defaultHome = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        if (explicitEvalsDir != null || kompileHome.equals(defaultHome)) {
            BuiltinEvalService svc = new BuiltinEvalService(
                    workingDirectory, homeEvals.resolve("jobs"), explicitEvalsDir);
            Optional<Path> evalsDirOpt = svc.resolveEvalsDir();
            if (evalsDirOpt.isPresent()) {
                Path ed = evalsDirOpt.get();
                for (String sub : List.of("runs", "graph/runs", "retrieval/runs", "memory/runs",
                        "officeqa/runs", "multihop/runs", "throughput/runs", "long-context/runs", "computer-use/runs")) {
                    addIfDir(dirs, ed.resolve(sub));
                }
            }
        }

        Set<Path> seenFiles = new LinkedHashSet<>();
        for (Path dir : dirs) {
            try (Stream<Path> s = Files.list(dir)) {
                s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith("-compare.json"))
                        .forEach(p -> seenFiles.add(p.toAbsolutePath().normalize()));
            } catch (IOException ignored) { }
        }

        for (Path jsonFile : seenFiles) {
            out.addAll(parseBuiltinCompareReport(jsonFile));
        }
        return out;
    }

    private List<TrackedEvalRecord> parseBuiltinCompareReport(Path jsonFile) {
        List<TrackedEvalRecord> out = new ArrayList<>();
        try {
            JsonNode root = MAPPER.readTree(jsonFile.toFile());
            if (!root.isObject()) {
                return out;
            }
            String fileName = jsonFile.getFileName().toString();
            String reportId = fileName.endsWith("-compare.json")
                    ? fileName.substring(0, fileName.length() - "-compare.json".length())
                    : fileName;
            String track = root.path("track").asText("");
            String family = inferFamilyFromTrackAndPath(track, jsonFile);
            EvalCategory category = EvalCategory.forSuiteAndFamily(track, family);
            String modifiedAt = Instant.ofEpochMilli(Files.getLastModifiedTime(jsonFile).toMillis()).toString();

            String targetModel = root.path("targetModel").asText(root.path("model").asText("")).trim();
            String targetProvider = root.path("targetProvider").asText(root.path("provider").asText("")).trim();
            Double econCost = null;
            Boolean econFloor = null;
            double econGoodput = 0.0;

            Path econFile = jsonFile.resolveSibling(reportId + "-economics.json");
            if (Files.isRegularFile(econFile)) {
                try {
                    JsonNode econ = MAPPER.readTree(econFile.toFile());
                    if (targetModel.isEmpty()) targetModel = econ.path("targetModel").asText("").trim();
                    if (targetProvider.isEmpty()) targetProvider = econ.path("targetProvider").asText("").trim();
                    JsonNode armEcons = econ.path("armEconomics");
                    if (armEcons.isArray() && !armEcons.isEmpty()) {
                        JsonNode first = armEcons.get(0);
                        if (first.path("bestCostPer1MValidSlaTokensUsd").isNumber()) {
                            econCost = first.path("bestCostPer1MValidSlaTokensUsd").asDouble();
                        }
                        econFloor = first.path("meetsQualityFloorAtMaxContext").asBoolean(false);
                        econGoodput = first.path("peakValidGoodputTokPerSec").asDouble(0.0);
                    }
                } catch (Exception ignored) { }
            }

            JsonNode arms = root.path("arms");
            if (arms.isArray() && !arms.isEmpty()) {
                int idx = 0;
                for (JsonNode arm : arms) {
                    idx++;
                    String armName = arm.path("arm").asText("arm-" + idx);
                    String model = arm.path("model").asText(targetModel).trim();
                    if (model.isEmpty()) {
                        model = armName;
                    }
                    String provider = arm.path("provider").asText(targetProvider).trim();
                    if (provider.isEmpty()) {
                        provider = inferProviderFromModelOrArm(model, armName);
                    }
                    double rawScore = arm.path("primaryScore").asDouble(0.0);
                    double normScore = normalizeScore(rawScore);
                    int totalCases = arm.path("totalCases").asInt(0);
                    int errors = arm.path("errors").asInt(0);
                    double p50Ms = arm.path("metrics").path("p50_ms").asDouble(
                            arm.path("p50Ms").asDouble(0.0));
                    double tokS = arm.path("metrics").path("output_tok_per_sec").asDouble(
                            arm.path("metrics").path("tokens_per_sec").asDouble(
                                    arm.path("metrics").path("tok_per_sec").asDouble(econGoodput)));

                    TrackedEvalRecord rec = new TrackedEvalRecord();
                    rec.recordId = "builtin:" + reportId + ":" + armName;
                    rec.source = "builtin-report";
                    rec.category = category.id();
                    rec.family = family;
                    rec.suiteId = track.isEmpty() ? reportId : track;
                    rec.arm = armName;
                    rec.model = model;
                    rec.provider = provider;
                    rec.peer = localPeerLabel;
                    rec.hostname = localHostname;
                    rec.localModel = isLocalProvider(provider);
                    rec.score = normScore;
                    rec.primaryMetricName = arm.path("primaryMetricName").asText("primaryScore");
                    rec.primaryMetricRaw = rawScore;
                    rec.totalCases = totalCases;
                    rec.errorCount = errors;
                    rec.passedCases = totalCases > 0 ? (int) Math.round(normScore * Math.max(0, totalCases - errors)) : 0;
                    rec.latencyP50Ms = p50Ms;
                    rec.tokensPerSec = tokS;
                    rec.costPer1MTokensUsd = econCost;
                    rec.qualityFloorPassed = econFloor;
                    rec.reportId = reportId;
                    rec.recordedAt = modifiedAt;
                    out.add(rec);
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    private List<TrackedEvalRecord> harvestEvalResultStore() {
        List<TrackedEvalRecord> out = new ArrayList<>();
        Path evalResultsFile = kompileHome.resolve("eval-results.json");
        if (!Files.isRegularFile(evalResultsFile)) {
            return out;
        }
        try {
            EvalResultStore store = new EvalResultStore(evalResultsFile);
            store.load();
            for (EvalRunResult run : store.getRecentRuns(null, 500)) {
                String suiteName = safe(run.getSuiteName());
                EvalCategory cat = EvalCategory.resolve(suiteName);
                String model = "";
                String provider = "";
                if (run.getCaseResults() != null) {
                    for (EvalCaseResult cr : run.getCaseResults()) {
                        if (model.isEmpty() && cr.getModel() != null && !cr.getModel().isBlank()) {
                            model = cr.getModel().trim();
                        } else if (model.isEmpty() && cr.getAgent() != null && !cr.getAgent().isBlank()) {
                            model = cr.getAgent().trim();
                        }
                        if (provider.isEmpty() && cr.getProvider() != null && !cr.getProvider().isBlank()) {
                            provider = cr.getProvider().trim();
                        }
                    }
                }
                if (model.isEmpty()) {
                    model = "kompile-default";
                }
                TrackedEvalRecord rec = new TrackedEvalRecord();
                rec.recordId = "suite:" + (run.getRunId() != null ? run.getRunId() : UUID.randomUUID());
                rec.source = "eval-suite";
                rec.category = cat.id();
                rec.family = "custom";
                rec.suiteId = suiteName;
                rec.arm = "suite";
                rec.model = model;
                rec.provider = provider;
                rec.peer = localPeerLabel;
                rec.hostname = localHostname;
                rec.localModel = isLocalProvider(provider);
                rec.score = clamp01(run.getPassRate());
                rec.primaryMetricName = "pass_rate";
                rec.primaryMetricRaw = run.getPassRate();
                rec.passedCases = run.getPassedCases();
                rec.totalCases = run.getTotalCases();
                rec.errorCount = run.getFailedCases();
                rec.latencyP50Ms = run.getTotalCases() > 0 ? (double) run.getTotalDurationMs() / run.getTotalCases() : run.getTotalDurationMs();
                rec.reportId = run.getRunId();
                rec.recordedAt = run.getEndTime() != null ? run.getEndTime().toString()
                        : (run.getStartTime() != null ? run.getStartTime().toString() : Instant.now().toString());
                out.add(rec);
            }
        } catch (Exception ignored) { }
        return out;
    }

    private List<TrackedEvalRecord> harvestModelPerformanceStore() {
        List<TrackedEvalRecord> out = new ArrayList<>();
        Path perfFile = kompileHome.resolve("perf-data.json");
        if (!Files.isRegularFile(perfFile)) {
            return out;
        }
        try {
            ModelPerformanceStore store = new ModelPerformanceStore();
            store.loadFromFile(perfFile);
            record PerfKey(String category, String model, String provider) { }
            Map<PerfKey, List<ModelPerformanceRecord>> grouped = new LinkedHashMap<>();
            for (ModelPerformanceRecord r : store.getRecords()) {
                if (r.getModel() == null || r.getModel().isBlank() || r.getQualityScore() <= 0) {
                    continue;
                }
                String cat = EvalCategory.resolve(r.getTaskType()).id();
                String prov = safe(r.getProvider());
                grouped.computeIfAbsent(new PerfKey(cat, r.getModel().trim(), prov), k -> new ArrayList<>()).add(r);
            }
            for (Map.Entry<PerfKey, List<ModelPerformanceRecord>> e : grouped.entrySet()) {
                PerfKey k = e.getKey();
                List<ModelPerformanceRecord> list = e.getValue();
                double avgQuality5 = list.stream().mapToDouble(ModelPerformanceRecord::getQualityScore).average().orElse(0.0);
                double avgLatency = list.stream().mapToLong(ModelPerformanceRecord::getLatencyMs).average().orElse(0.0);
                int errors = (int) list.stream().filter(ModelPerformanceRecord::isHadEscape).count();
                String latest = list.stream()
                        .map(ModelPerformanceRecord::getTimestamp)
                        .filter(Objects::nonNull)
                        .max(Comparator.naturalOrder())
                        .map(Instant::toString)
                        .orElseGet(() -> Instant.now().toString());

                TrackedEvalRecord rec = new TrackedEvalRecord();
                rec.recordId = "perf:" + k.category() + ":" + k.provider() + ":" + k.model();
                rec.source = "performance-harness";
                rec.category = k.category();
                rec.family = "harness";
                rec.suiteId = "live-harness:" + k.category();
                rec.arm = "live";
                rec.model = k.model();
                rec.provider = k.provider();
                rec.peer = localPeerLabel;
                rec.hostname = localHostname;
                rec.localModel = isLocalProvider(k.provider());
                rec.score = clamp01(avgQuality5 / 5.0);
                rec.primaryMetricName = "judge_quality_5";
                rec.primaryMetricRaw = round2(avgQuality5);
                rec.totalCases = list.size();
                rec.errorCount = errors;
                rec.passedCases = Math.max(0, list.size() - errors);
                rec.latencyP50Ms = avgLatency;
                rec.recordedAt = latest;
                out.add(rec);
            }
        } catch (Exception ignored) { }
        return out;
    }

    // ── Persistence & helpers ─────────────────────────────────────────────

    private PersistedTracker loadPersisted() {
        if (!Files.isRegularFile(trackerFile)) {
            return new PersistedTracker();
        }
        try {
            PersistedTracker data = MAPPER.readValue(trackerFile.toFile(), PersistedTracker.class);
            if (data == null) {
                return new PersistedTracker();
            }
            if (data.records == null) {
                data.records = new ArrayList<>();
            }
            return data;
        } catch (IOException e) {
            return new PersistedTracker();
        }
    }

    private void savePersisted(PersistedTracker data) throws IOException {
        Files.createDirectories(trackerFile.getParent());
        Path tmp = trackerFile.resolveSibling(trackerFile.getFileName() + ".tmp." + UUID.randomUUID());
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), data);
            try {
                Files.move(tmp, trackerFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, trackerFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private TrackedEvalRecord normalizeRecord(TrackedEvalRecord in) {
        TrackedEvalRecord r = in.copyWithPeer(
                safe(in.peer).isEmpty() ? localPeerLabel : in.peer.trim(),
                safe(in.hostname).isEmpty() ? localHostname : in.hostname.trim());
        if (r.recordId == null || r.recordId.isBlank()) {
            r.recordId = "eval-" + UUID.randomUUID().toString().substring(0, 12);
        }
        if (r.source == null || r.source.isBlank()) {
            r.source = "manual";
        }
        EvalCategory resolved = (r.category != null && !r.category.isBlank())
                ? EvalCategory.resolve(r.category)
                : EvalCategory.forSuiteAndFamily(r.suiteId, r.family);
        r.category = resolved.id();
        r.score = clamp01(normalizeScore(r.score));
        if (r.primaryMetricName == null || r.primaryMetricName.isBlank()) {
            r.primaryMetricName = "score";
        }
        if (r.primaryMetricRaw == 0.0 && r.score > 0.0) {
            r.primaryMetricRaw = r.score;
        }
        if (r.provider == null) {
            r.provider = "";
        }
        if (!r.localModel && isLocalProvider(r.provider)) {
            r.localModel = true;
        }
        if (r.recordedAt == null || r.recordedAt.isBlank()) {
            r.recordedAt = Instant.now().toString();
        }
        return r;
    }

    private static void addIfDir(Set<Path> dirs, Path candidate) {
        if (candidate != null && Files.isDirectory(candidate)) {
            dirs.add(candidate.toAbsolutePath().normalize());
        }
    }

    private static String inferFamilyFromTrackAndPath(String track, Path jsonFile) {
        if (track != null && !track.isBlank()) {
            Optional<BuiltinEvalCatalog.SuiteSpec> exact = BuiltinEvalCatalog.find(track);
            if (exact.isPresent()) {
                return exact.get().family();
            }
        }
        String p = jsonFile.toString().toLowerCase(Locale.ROOT);
        if (p.contains("long-context")) return "long-context";
        if (p.contains("computer-use")) return "computer-use";
        if (p.contains("throughput")) return "throughput";
        if (p.contains("memory")) return "memory";
        if (p.contains("officeqa")) return "officeqa";
        if (p.contains("multihop")) return "multihop";
        return "core";
    }

    private static String inferProviderFromModelOrArm(String model, String armName) {
        String lower = (safe(model) + " " + safe(armName)).toLowerCase(Locale.ROOT);
        if (lower.contains("kompile-serving") || lower.contains("kompile-local") || lower.contains("samediff")) {
            return "kompile-serving";
        }
        if (lower.contains("claude") || lower.contains("opus") || lower.contains("sonnet") || lower.contains("haiku")) {
            return "anthropic";
        }
        if (lower.contains("gpt-") || lower.contains("o1") || lower.contains("o3") || lower.contains("codex")) {
            return "openai";
        }
        if (lower.contains("gemini")) {
            return "gemini";
        }
        if (lower.contains("ollama")) {
            return "ollama";
        }
        return "";
    }

    public static boolean isLocalProvider(String provider) {
        String p = norm(provider);
        return "kompile-local".equals(p)
                || "kompile-serving".equals(p)
                || "samediff-llm".equals(p)
                || "ollama".equals(p)
                || "lmstudio".equals(p)
                || "local".equals(p)
                || "peer".equals(p);
    }

    private static double normalizeScore(double raw) {
        if (Double.isNaN(raw) || Double.isInfinite(raw) || raw < 0.0) {
            return 0.0;
        }
        if (raw > 1.0 && raw <= 100.0) {
            return raw / 100.0;
        }
        return Math.min(1.0, raw);
    }

    private static double clamp01(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0.0;
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static String normalizeFilterCategory(String raw) {
        String n = norm(raw);
        if (n.isEmpty() || "all".equals(n)) {
            return "";
        }
        return EvalCategory.resolve(n).id();
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static boolean contains(String haystack, String needleLower) {
        return haystack != null && haystack.toLowerCase(Locale.ROOT).contains(needleLower);
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
