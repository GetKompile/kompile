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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.harness.eval.BuiltinEvalService;
import ai.kompile.cli.main.chat.harness.eval.EvalTrackerStore;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * Server-side mTLS peer handler exposing read-only evaluation categories, tracked eval results,
 * per-category model leaderboards, saved comparison reports, and live passive host resource
 * availability snapshots for peer-based task scheduling.
 *
 * <p>Enabled by default on peer listeners ({@code allowEvals=true}, matching {@code allowSearch}
 * and {@code allowLogs}), and can be disabled with {@code --no-allow-evals}.</p>
 */
public final class PeerEvalHandler {

    public static final String OP_EVAL_CATEGORIES = "peer_eval_categories";
    public static final String OP_EVAL_RECORDS = "peer_eval_records";
    public static final String OP_EVAL_LEADERBOARD = "peer_eval_leaderboard";
    public static final String OP_EVAL_REPORT = "peer_eval_report";
    public static final String OP_EVAL_RESOURCES = "peer_eval_resources";

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_RECORDS_LIMIT = 500;

    private final Path kompileHome;
    private final Path installRoot;
    private final Path projectDir;
    private final CoordinationStateManager coordination;
    private final boolean allowEvals;
    private final boolean allowModels;
    private final boolean allowHostControl;
    private final EvalTrackerStore trackerStore;

    public PeerEvalHandler(
            Path kompileHome,
            Path installRoot,
            Path projectDir,
            CoordinationStateManager coordination,
            boolean allowEvals,
            boolean allowModels,
            boolean allowHostControl) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.installRoot = installRoot == null ? null : installRoot.toAbsolutePath().normalize();
        this.projectDir = projectDir == null ? this.kompileHome : projectDir.toAbsolutePath().normalize();
        this.coordination = coordination;
        this.allowEvals = allowEvals;
        this.allowModels = allowModels;
        this.allowHostControl = allowHostControl;
        this.trackerStore = new EvalTrackerStore(this.kompileHome, this.projectDir);
    }

    public static boolean isEvalOp(String op) {
        return OP_EVAL_CATEGORIES.equals(op)
                || OP_EVAL_RECORDS.equals(op)
                || OP_EVAL_LEADERBOARD.equals(op)
                || OP_EVAL_REPORT.equals(op)
                || OP_EVAL_RESOURCES.equals(op);
    }

    public ObjectNode handle(JsonNode request) throws IOException {
        int id = request.path("id").asInt();
        String op = request.path("op").asText("");
        if (!allowEvals) {
            return SyncProtocol.error(id,
                    "Remote peer eval tracking and resource inspection is disabled on this listener. "
                            + "Restart the peer listener with --allow-evals to enable it.");
        }
        return switch (op) {
            case OP_EVAL_CATEGORIES -> handleCategories(id);
            case OP_EVAL_RECORDS -> handleRecords(id, request);
            case OP_EVAL_LEADERBOARD -> handleLeaderboard(id, request);
            case OP_EVAL_REPORT -> handleReport(id, request);
            case OP_EVAL_RESOURCES -> handleResources(id);
            default -> SyncProtocol.error(id, "Unsupported eval peer op: " + op);
        };
    }

    private ObjectNode handleCategories(int id) {
        List<EvalTrackerStore.TrackedEvalRecord> all = trackerStore.loadAllRecords();
        ObjectNode body = EvalTrackerStore.categoriesToJson(all, MAPPER);
        ObjectNode out = SyncProtocol.ok(id);
        out.setAll(body);
        return out;
    }

    private ObjectNode handleRecords(int id, JsonNode request) {
        int limit = Math.max(1, Math.min(MAX_RECORDS_LIMIT, request.path("limit").asInt(100)));
        int offset = Math.max(0, request.path("offset").asInt(0));
        Double minScore = request.hasNonNull("minScore") && request.get("minScore").isNumber()
                ? request.get("minScore").asDouble() : null;

        EvalTrackerStore.QueryFilter filter = new EvalTrackerStore.QueryFilter(
                text(request, "category"),
                text(request, "family"),
                text(request, "suite"),
                text(request, "model"),
                text(request, "provider"),
                null, // local host records; caller stamps peer provenance
                text(request, "source"),
                text(request, "query"),
                minScore,
                text(request, "sortBy"),
                limit,
                offset);
        ObjectNode body = trackerStore.queryToJson(filter);
        ObjectNode out = SyncProtocol.ok(id);
        out.setAll(body);
        return out;
    }

    private ObjectNode handleLeaderboard(int id, JsonNode request) {
        String category = text(request, "category");
        int limit = Math.max(1, Math.min(MAX_RECORDS_LIMIT, request.path("limit").asInt(50)));
        List<EvalTrackerStore.TrackedEvalRecord> all = trackerStore.loadAllRecords();
        List<EvalTrackerStore.CategoryModelRanking> rankings =
                EvalTrackerStore.computeLeaderboard(all, category, limit);
        ObjectNode body = EvalTrackerStore.leaderboardToJson(rankings, category, MAPPER);
        ObjectNode out = SyncProtocol.ok(id);
        out.setAll(body);
        return out;
    }

    private ObjectNode handleReport(int id, JsonNode request) throws IOException {
        String reportId = text(request, "reportId");
        if (reportId == null || reportId.isBlank()) {
            return SyncProtocol.error(id, "reportId is required for peer_eval_report.");
        }
        BuiltinEvalService svc = new BuiltinEvalService(
                projectDir, kompileHome.resolve("evals").resolve("jobs"), null);
        ObjectNode report = svc.getReport(reportId);
        ObjectNode out = SyncProtocol.ok(id);
        out.setAll(report);
        return out;
    }

    private ObjectNode handleResources(int id) {
        PeerResourceSnapshot.Snapshot snap = PeerResourceSnapshot.sampleLocal(
                "local", kompileHome, installRoot, projectDir, coordination,
                allowModels, allowEvals, allowHostControl);
        ObjectNode out = SyncProtocol.ok(id);
        out.set("resources", PeerResourceSnapshot.toJson(snap, MAPPER));
        return out;
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String v = node.get(field).asText("").trim();
        return v.isEmpty() ? null : v;
    }
}
