/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.graph.reasoning.community.GraphCommunitySummary;
import ai.kompile.graph.reasoning.lifecycle.UnifiedGraphReasoningLifecycle;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.resolution.UnifiedGraphEntityResolver;
import ai.kompile.graph.reasoning.simulation.GraphScenario;
import ai.kompile.graph.reasoning.simulation.PatternRecoveryScorer;
import ai.kompile.graph.reasoning.simulation.ScenarioDescriptor;
import ai.kompile.graph.reasoning.simulation.ScenarioEdge;
import ai.kompile.graph.reasoning.simulation.ScenarioNode;
import ai.kompile.graph.reasoning.simulation.ScenarioRun;
import ai.kompile.graph.reasoning.simulation.Scenarios;
import ai.kompile.graph.reasoning.simulation.TickBatch;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-Java in-memory sandbox simulator for {@code graph_simulate} in project-local CLI mode.
 *
 * <p>Uses {@link Scenarios}, {@link UnifiedGraphReasoningLifecycle}, {@link GraphCommunitySummary},
 * and {@link PatternRecoveryScorer} directly. Live {@code .kgraph} archives are never touched
 * unless the caller explicitly invokes {@code promote}.</p>
 */
final class LocalGraphSimulator {

    private static final Map<String, SandboxRun> RUNS = new ConcurrentHashMap<>();

    private LocalGraphSimulator() { }

    static final class SandboxRun {
        final String runId;
        final String name;
        final String scenarioId;
        final long seed;
        final ScenarioRun generated;
        final UnifiedGraph sandboxGraph;
        int currentTick;
        String status;
        boolean reasoned;
        Map<String, String> communityByNode = Map.of();
        List<Set<String>> resolvedGroups = List.of();
        List<PatternRecoveryScorer.RecoveredEdge> inferredEdges = List.of();

        SandboxRun(String runId, String name, ScenarioRun generated) {
            this.runId = runId;
            this.name = name;
            this.scenarioId = generated.scenarioId();
            this.seed = generated.seed();
            this.generated = generated;
            this.sandboxGraph = new UnifiedGraph().graphId("sim:" + runId);
            this.currentTick = 0;
            this.status = "CREATED";
        }
    }

    static ObjectNode listScenarios(ObjectMapper mapper) {
        ObjectNode out = mapper.createObjectNode();
        out.put("backend", "project-local");
        ArrayNode list = out.putArray("scenarios");
        for (GraphScenario scenario : Scenarios.builtIn()) {
            ScenarioDescriptor desc = scenario.describe();
            ObjectNode item = list.addObject();
            item.put("id", desc.id());
            item.put("name", desc.name());
            item.put("description", desc.description());
        }
        out.put("count", list.size());
        return out;
    }

    static ObjectNode createRun(JsonNode params, ObjectMapper mapper) {
        String scenarioId = params.path("scenario_id").asText(params.path("scenarioId").asText("")).trim();
        if (scenarioId.isEmpty()) {
            throw new IllegalArgumentException("scenario_id is required for create_run");
        }
        GraphScenario scenario = Scenarios.byId(scenarioId).orElseThrow(() ->
                new IllegalArgumentException("Unknown scenario_id '" + scenarioId + "'. Known: "
                        + Scenarios.builtIn().stream().map(s -> s.describe().id()).toList()));
        long seed = params.path("seed").asLong(42L);
        String mode = params.path("mode").asText("ALL").trim().toUpperCase(Locale.ROOT);
        String name = params.path("name").asText("local-" + scenarioId);
        boolean dryRun = params.path("dry_run").asBoolean(false);

        ScenarioRun generated = scenario.generate(seed, Map.of());
        String runId = "sim-" + UUID.randomUUID().toString().substring(0, 8);
        SandboxRun run = new SandboxRun(runId, name, generated);
        if ("ALL".equals(mode) || "PLAY".equals(mode)) {
            applyRemainingTicks(run);
        } else if (!generated.ticks().isEmpty()) {
            applyNextTick(run);
        }
        if (!dryRun) {
            RUNS.put(runId, run);
        }
        ObjectNode out = runSummary(run, mapper);
        out.put("dryRun", dryRun);
        return out;
    }

    static ObjectNode listRuns(ObjectMapper mapper) {
        ObjectNode out = mapper.createObjectNode();
        out.put("backend", "project-local");
        ArrayNode arr = out.putArray("runs");
        for (SandboxRun run : RUNS.values()) {
            arr.add(runSummary(run, mapper));
        }
        out.put("count", arr.size());
        return out;
    }

    static SandboxRun requireRun(JsonNode params) {
        String runId = params.path("run_id").asText(params.path("runId").asText("")).trim();
        if (runId.isEmpty()) {
            throw new IllegalArgumentException("run_id is required");
        }
        SandboxRun run = RUNS.get(runId);
        if (run == null) {
            throw new IllegalArgumentException("Simulation run not found: " + runId);
        }
        return run;
    }

    static ObjectNode getRun(JsonNode params, ObjectMapper mapper) {
        return runSummary(requireRun(params), mapper);
    }

    static ObjectNode step(JsonNode params, ObjectMapper mapper) {
        SandboxRun run = requireRun(params);
        applyNextTick(run);
        return runSummary(run, mapper);
    }

    static ObjectNode play(JsonNode params, ObjectMapper mapper) {
        SandboxRun run = requireRun(params);
        applyRemainingTicks(run);
        return runSummary(run, mapper);
    }

    static ObjectNode pause(JsonNode params, ObjectMapper mapper) {
        SandboxRun run = requireRun(params);
        if (!"COMPLETED".equals(run.status)) {
            run.status = "PAUSED";
        }
        return runSummary(run, mapper);
    }

    static ObjectNode reason(JsonNode params, ObjectMapper mapper) {
        SandboxRun run = requireRun(params);
        UnifiedGraphReasoningLifecycle.Summary summary =
                UnifiedGraphReasoningLifecycle.learn(run.sandboxGraph, UnifiedGraphReasoningLifecycle.Config.defaults());
        GraphCommunitySummary.Report comm = GraphCommunitySummary.analyze(run.sandboxGraph, "LOUVAIN", 1.0);
        Map<String, String> byNode = new LinkedHashMap<>();
        comm.entityToCommunity().forEach((k, v) -> byNode.put(k, String.valueOf(v)));
        run.communityByNode = byNode;

        // Run entity resolution on a copy to collect merge clusters without mutating scenario keys
        UnifiedGraph copy = new UnifiedGraph().graphId(run.sandboxGraph.graphId());
        run.sandboxGraph.entities().forEach(copy::addEntity);
        run.sandboxGraph.relations().forEach(copy::addRelation);
        UnifiedGraphEntityResolver.Result resolved = new UnifiedGraphEntityResolver()
                .resolve(copy, UnifiedGraphEntityResolver.Config.defaults());
        List<Set<String>> groups = new ArrayList<>();
        if (resolved.entitiesMerged() > 0) {
            Map<String, Set<String>> mergedByCanonical = new LinkedHashMap<>();
            for (Map.Entry<String, String> alias : resolved.canonicalIds().entrySet()) {
                mergedByCanonical.computeIfAbsent(alias.getValue(), ignored -> new LinkedHashSet<>())
                        .add(alias.getKey());
                mergedByCanonical.get(alias.getValue()).add(alias.getValue());
            }
            mergedByCanonical.values().stream().filter(s -> s.size() > 1).forEach(groups::add);
        }
        run.resolvedGroups = groups;

        // Derive 2-hop transitive candidate edges for recovery scoring
        List<PatternRecoveryScorer.RecoveredEdge> inferred = new ArrayList<>();
        Set<String> observedTriples = new LinkedHashSet<>();
        for (GraphRelation r : run.sandboxGraph.relations()) {
            observedTriples.add(r.sourceId() + "|" + r.type() + "|" + r.targetId());
        }
        for (GraphRelation r1 : run.sandboxGraph.relations()) {
            for (GraphRelation r2 : run.sandboxGraph.outgoing(r1.targetId())) {
                if (r1.sourceId().equals(r2.targetId())) continue;
                if (r1.type().equals(r2.type())) {
                    String key = r1.sourceId() + "|" + r1.type() + "|" + r2.targetId();
                    if (!observedTriples.contains(key)) {
                        double conf = Math.max(0.0, Math.min(1.0, r1.confidence() * r2.confidence()));
                        inferred.add(new PatternRecoveryScorer.RecoveredEdge(
                                r1.sourceId(), r1.type(), r2.targetId(), conf));
                    }
                }
            }
        }
        run.inferredEdges = inferred;
        run.reasoned = true;

        ObjectNode out = runSummary(run, mapper);
        out.put("pslRuleCount", summary.pslRuleCount());
        out.put("mebnFragmentCount", summary.mebnFragmentCount());
        out.put("communityCount", comm.communityCount());
        out.put("modularity", comm.modularity());
        out.put("entitiesMerged", resolved.entitiesMerged());
        out.put("derivedEdgeCount", inferred.size());
        return out;
    }

    static ObjectNode groundTruth(JsonNode params, ObjectMapper mapper) {
        SandboxRun run = requireRun(params);
        if (!run.reasoned) {
            reason(params, mapper);
        }
        PatternRecoveryScorer.RecoveredState state = new PatternRecoveryScorer.RecoveredState(
                run.inferredEdges, run.resolvedGroups, run.communityByNode);
        PatternRecoveryScorer.ScoreReport score =
                PatternRecoveryScorer.score(run.generated.groundTruth(), state);

        ObjectNode out = runSummary(run, mapper);
        out.put("macroF1", score.macroF1());
        out.put("ece", score.ece());
        out.put("forbiddenViolations", score.forbiddenViolations());
        out.put("hallucinatedEdgeCount", score.hallucinatedEdges().size());
        ArrayNode families = out.putArray("families");
        for (PatternRecoveryScorer.FamilyScore f : score.families()) {
            ObjectNode fn = families.addObject();
            fn.put("family", f.family());
            fn.put("truthCount", f.truthCount());
            fn.put("recoveredCount", f.recoveredCount());
            fn.put("truePositives", f.truePositives());
            fn.put("precision", f.precision());
            fn.put("recall", f.recall());
            fn.put("f1", f.f1());
        }
        return out;
    }

    static ObjectNode deleteRun(JsonNode params, ObjectMapper mapper) {
        SandboxRun run = requireRun(params);
        RUNS.remove(run.runId);
        ObjectNode out = mapper.createObjectNode();
        out.put("backend", "project-local");
        out.put("runId", run.runId);
        out.put("deleted", true);
        return out;
    }

    static int mergeIntoGraph(SandboxRun run, UnifiedGraph target) {
        int added = 0;
        for (GraphEntity e : run.sandboxGraph.entities()) {
            if (target.entity(e.id()).isEmpty()) {
                target.addEntity(e);
                added++;
            }
        }
        for (GraphRelation r : run.sandboxGraph.relations()) {
            if (target.relation(r.id()).isEmpty()) {
                target.addRelation(r);
                added++;
            }
        }
        return added;
    }

    private static void applyRemainingTicks(SandboxRun run) {
        while (run.currentTick < run.generated.ticks().size()) {
            applyNextTick(run);
        }
    }

    private static void applyNextTick(SandboxRun run) {
        if (run.currentTick >= run.generated.ticks().size()) {
            run.status = "COMPLETED";
            return;
        }
        TickBatch tick = run.generated.ticks().get(run.currentTick);
        for (ScenarioNode node : tick.nodes()) {
            var builder = GraphEntity.builder(node.key())
                    .type(node.entityType())
                    .label(node.name())
                    .tag("simulated")
                    .attributes(node.metadata());
            if (node.occurredAtEpochMs() != null) {
                builder.timestamp(Instant.ofEpochMilli(node.occurredAtEpochMs()));
            }
            run.sandboxGraph.addEntity(builder.build());
        }
        for (ScenarioEdge edge : tick.edges()) {
            String edgeId = "sim-edge:" + edge.sourceKey() + ":" + edge.relationType() + ":" + edge.targetKey();
            run.sandboxGraph.addRelation(GraphRelation.builder(edgeId, edge.sourceKey(), edge.targetKey())
                    .type(edge.relationType())
                    .weight(edge.confidence())
                    .confidence(edge.confidence())
                    .directed(true)
                    .tag("simulated")
                    .attributes(edge.metadata())
                    .build());
        }
        run.currentTick++;
        run.status = run.currentTick >= run.generated.ticks().size() ? "COMPLETED" : "RUNNING";
    }

    private static ObjectNode runSummary(SandboxRun run, ObjectMapper mapper) {
        ObjectNode out = mapper.createObjectNode();
        out.put("backend", "project-local");
        out.put("runId", run.runId);
        out.put("name", run.name);
        out.put("scenarioId", run.scenarioId);
        out.put("seed", run.seed);
        out.put("status", run.status);
        out.put("currentTick", run.currentTick);
        out.put("totalTicks", run.generated.ticks().size());
        out.put("entityCount", run.sandboxGraph.entityCount());
        out.put("relationCount", run.sandboxGraph.relationCount());
        out.put("reasoned", run.reasoned);
        return out;
    }
}
