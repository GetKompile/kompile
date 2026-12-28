/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Mastra-style fluent hybrid workflow executed natively in Java while persisting durable
 * step checkpoints and {@code suspend}/{@code resume} state inside the Kompile Harness.
 */
public final class HybridWorkflow {

    @FunctionalInterface
    public interface StepFn {
        JsonNode run(StepContext ctx) throws Exception;
    }

    public static final class SuspendException extends RuntimeException {
        private final String stepId;
        private final JsonNode payload;

        SuspendException(String stepId, JsonNode payload) {
            super("Workflow suspended at step " + stepId);
            this.stepId = stepId;
            this.payload = payload;
        }

        public String stepId() { return stepId; }
        public JsonNode payload() { return payload; }
    }

    public static final class StepContext {
        private final String runId;
        private final String stepId;
        private final JsonNode input;
        private final JsonNode prev;
        private final JsonNode resumeData;
        private final Map<String, JsonNode> steps;
        private final ObjectMapper mapper;

        StepContext(String runId, String stepId, JsonNode input, JsonNode prev,
                    JsonNode resumeData, Map<String, JsonNode> steps, ObjectMapper mapper) {
            this.runId = runId;
            this.stepId = stepId;
            this.input = input;
            this.prev = prev;
            this.resumeData = resumeData;
            this.steps = steps;
            this.mapper = mapper;
        }

        public String runId() { return runId; }
        public String stepId() { return stepId; }
        public JsonNode input() { return input; }
        public JsonNode prev() { return prev; }
        public JsonNode resumeData() { return resumeData; }
        public JsonNode stepOutput(String id) { return steps.get(id); }
        public ObjectMapper mapper() { return mapper; }

        /** Pause this workflow durably until {@link HybridWorkflow#resume(String, JsonNode)} is called. */
        public JsonNode suspend(JsonNode payload) {
            throw new SuspendException(stepId, payload);
        }
    }

    private sealed interface Node permits SequentialNode, ParallelNode, BranchNode {}
    private record SequentialNode(String id, StepFn fn) implements Node {}
    private record ParallelNode(String id, Map<String, StepFn> branches) implements Node {}
    private record BranchNode(String id, Predicate<StepContext> when, StepFn thenFn, StepFn elseFn) implements Node {}

    private final HarnessTransport transport;
    private final String workflowId;
    private final List<Node> nodes = new ArrayList<>();

    HybridWorkflow(HarnessTransport transport, String workflowId) {
        this.transport = transport;
        this.workflowId = workflowId;
    }

    public HybridWorkflow then(String stepId, StepFn fn) {
        nodes.add(new SequentialNode(stepId, fn));
        return this;
    }

    public HybridWorkflow parallel(String stepId, Map<String, StepFn> branches) {
        nodes.add(new ParallelNode(stepId, new LinkedHashMap<>(branches)));
        return this;
    }

    public HybridWorkflow branch(String stepId, Predicate<StepContext> when, StepFn thenFn, StepFn elseFn) {
        nodes.add(new BranchNode(stepId, when, thenFn, elseFn));
        return this;
    }

    /** Starts a fresh durable hybrid workflow run. */
    public JsonNode run(JsonNode input) {
        ObjectMapper om = transport.mapper();
        ObjectNode req = om.createObjectNode();
        req.put("workflowId", workflowId);
        req.set("input", input == null ? om.createObjectNode() : input);
        JsonNode snap = transport.request("POST", "/v1/workflows/runs/hybrid", req);
        return drive(snap, null);
    }

    /** Resumes a previously suspended hybrid workflow run (even from a different process). */
    public JsonNode resume(String runId, JsonNode resumeData) {
        ObjectMapper om = transport.mapper();
        ObjectNode req = om.createObjectNode();
        req.set("resumeData", resumeData == null ? om.createObjectNode() : resumeData);
        JsonNode snap = transport.request("POST", "/v1/workflows/runs/" + runId + "/resume", req);
        return drive(snap, resumeData);
    }

    private JsonNode drive(JsonNode snap, JsonNode activeResumeData) {
        ObjectMapper om = transport.mapper();
        String runId = snap.path("runId").asText();
        JsonNode input = snap.path("input");
        Map<String, JsonNode> completedOutputs = new LinkedHashMap<>();
        JsonNode prev = input;

        JsonNode stepsNode = snap.path("steps");
        if (stepsNode.isObject()) {
            var it = stepsNode.fields();
            while (it.hasNext()) {
                var e = it.next();
                if ("completed".equals(e.getValue().path("status").asText())) {
                    completedOutputs.put(e.getKey(), e.getValue().path("output"));
                    prev = e.getValue().path("output");
                }
            }
        }

        try {
            for (Node node : nodes) {
                if (node instanceof SequentialNode seq) {
                    if (completedOutputs.containsKey(seq.id())) {
                        prev = completedOutputs.get(seq.id());
                        continue;
                    }
                    StepContext ctx = new StepContext(runId, seq.id(), input, prev, activeResumeData, completedOutputs, om);
                    JsonNode out = seq.fn().run(ctx);
                    checkpoint(runId, seq.id(), out);
                    completedOutputs.put(seq.id(), out);
                    prev = out;
                } else if (node instanceof ParallelNode par) {
                    if (completedOutputs.containsKey(par.id())) {
                        prev = completedOutputs.get(par.id());
                        continue;
                    }
                    JsonNode currentPrev = prev;
                    Map<String, CompletableFuture<JsonNode>> futures = new LinkedHashMap<>();
                    for (var entry : par.branches().entrySet()) {
                        futures.put(entry.getKey(), CompletableFuture.supplyAsync(() -> {
                            try {
                                StepContext ctx = new StepContext(
                                        runId, entry.getKey(), input, currentPrev, activeResumeData, completedOutputs, om);
                                return entry.getValue().run(ctx);
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        }));
                    }
                    ObjectNode merged = om.createObjectNode();
                    for (var entry : futures.entrySet()) {
                        merged.set(entry.getKey(), entry.getValue().join());
                    }
                    checkpoint(runId, par.id(), merged);
                    completedOutputs.put(par.id(), merged);
                    prev = merged;
                } else if (node instanceof BranchNode br) {
                    if (completedOutputs.containsKey(br.id())) {
                        prev = completedOutputs.get(br.id());
                        continue;
                    }
                    StepContext ctx = new StepContext(runId, br.id(), input, prev, activeResumeData, completedOutputs, om);
                    StepFn chosen = br.when().test(ctx) ? br.thenFn() : br.elseFn();
                    JsonNode out = chosen != null ? chosen.run(ctx) : prev;
                    checkpoint(runId, br.id(), out);
                    completedOutputs.put(br.id(), out);
                    prev = out;
                }
            }
            ObjectNode done = om.createObjectNode();
            done.set("output", prev);
            return transport.request("POST", "/v1/workflows/runs/" + runId + "/complete", done);
        } catch (SuspendException susp) {
            ObjectNode req = om.createObjectNode();
            req.put("stepId", susp.stepId());
            req.set("payload", susp.payload() == null ? om.createObjectNode() : susp.payload());
            return transport.request("POST", "/v1/workflows/runs/" + runId + "/suspend", req);
        } catch (Exception e) {
            ObjectNode fail = om.createObjectNode();
            fail.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            return transport.request("POST", "/v1/workflows/runs/" + runId + "/complete", fail);
        }
    }

    private void checkpoint(String runId, String stepId, JsonNode output) {
        ObjectMapper om = transport.mapper();
        ObjectNode req = om.createObjectNode();
        req.put("stepId", stepId);
        req.put("status", "completed");
        req.set("output", output == null ? om.createObjectNode() : output);
        transport.request("POST", "/v1/workflows/runs/" + runId + "/checkpoint", req);
    }
}
