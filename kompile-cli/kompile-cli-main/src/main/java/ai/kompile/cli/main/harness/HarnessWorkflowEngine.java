/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.harness;

import ai.kompile.cli.main.harness.HarnessModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Dual-mode durable workflow engine for the Kompile Harness SDK:
 * <ul>
 *   <li><b>Declarative server-side workflows</b>: register step DAGs ({@code agent}, {@code tool},
 *       {@code parallel}, {@code branch}, {@code foreach}, {@code transform}, {@code suspend})
 *       that execute directly on the harness server with durable suspend/resume checkpoints.</li>
 *   <li><b>Hybrid client-driven workflows</b>: language SDKs (TypeScript, Python, Java, Go, Rust)
 *       execute native-language step functions locally while persisting durable step outputs,
 *       suspend payloads, and resume payloads in the harness store across restarts.</li>
 * </ul>
 */
public final class HarnessWorkflowEngine {

    private static final Pattern TEMPLATE_EXPR = Pattern.compile("\\{\\{\\s*([^}]+?)\\s*}}");

    @FunctionalInterface
    public interface AgentStepExecutor {
        AgentRunResult execute(String agentId, String prompt, JsonNode outputSchema, String sessionId);
    }

    @FunctionalInterface
    public interface ToolStepExecutor {
        JsonNode execute(String toolName, JsonNode args, String sessionId);
    }

    private final Path runsDir;
    private final ObjectMapper mapper;
    private final ExecutorService executor;
    private final AgentStepExecutor agentExecutor;
    private final ToolStepExecutor toolExecutor;

    private final Map<String, WorkflowSpec> workflows = new ConcurrentHashMap<>();
    private final Map<String, WorkflowRunSnapshot> runs = new ConcurrentHashMap<>();

    public HarnessWorkflowEngine(
            Path workDir,
            ObjectMapper mapper,
            ExecutorService executor,
            AgentStepExecutor agentExecutor,
            ToolStepExecutor toolExecutor) {
        this.runsDir = workDir.toAbsolutePath().normalize()
                .resolve(".kompile").resolve("workflow-runs");
        this.mapper = mapper;
        this.executor = executor;
        this.agentExecutor = agentExecutor;
        this.toolExecutor = toolExecutor;
        loadPersistedRuns();
    }

    // ── Declarative workflow registry ───────────────────────────────────────

    public WorkflowSpec registerWorkflow(WorkflowSpec spec) {
        if (spec == null || spec.id() == null || spec.id().isBlank()) {
            throw new IllegalArgumentException("Workflow id is required");
        }
        WorkflowSpec normalized = new WorkflowSpec(
                spec.id().trim(),
                spec.name() != null && !spec.name().isBlank() ? spec.name().trim() : spec.id().trim(),
                spec.description(),
                spec.inputSchema(),
                spec.outputSchema(),
                spec.steps() == null ? List.of() : List.copyOf(spec.steps()));
        workflows.put(normalized.id(), normalized);
        return normalized;
    }

    public WorkflowSpec getWorkflow(String id) {
        return id == null ? null : workflows.get(id);
    }

    public List<WorkflowSpec> listWorkflows() {
        return workflows.values().stream()
                .sorted(Comparator.comparing(WorkflowSpec::id))
                .toList();
    }

    public boolean deleteWorkflow(String id) {
        return id != null && workflows.remove(id) != null;
    }

    // ── Declarative execution + suspend/resume ──────────────────────────────

    public WorkflowRunSnapshot startDeclarativeRun(String workflowId, JsonNode input) {
        WorkflowSpec spec = workflows.get(workflowId);
        if (spec == null) {
            throw new IllegalArgumentException("Unknown workflow: " + workflowId);
        }
        long now = System.currentTimeMillis();
        String runId = "wf-" + UUID.randomUUID().toString().substring(0, 12);
        WorkflowRunSnapshot initial = new WorkflowRunSnapshot(
                runId, spec.id(), "declarative", "running",
                input == null ? mapper.createObjectNode() : input,
                new LinkedHashMap<>(),
                null, null, null, null, null, now, now);
        persist(initial);
        return executeDeclarativeSteps(spec, initial, null);
    }

    public WorkflowRunSnapshot resumeRun(String runId, JsonNode resumeData) {
        WorkflowRunSnapshot existing = getRun(runId);
        if (existing == null) {
            throw new IllegalArgumentException("Unknown workflow run: " + runId);
        }
        if (!"suspended".equals(existing.status())) {
            throw new IllegalStateException(
                    "Workflow run " + runId + " is in state '" + existing.status() + "', not 'suspended'");
        }
        long now = System.currentTimeMillis();
        JsonNode normalizedResume = resumeData == null ? mapper.createObjectNode() : resumeData;

        if ("hybrid".equals(existing.mode())) {
            Map<String, WorkflowStepState> steps = new LinkedHashMap<>(
                    existing.steps() == null ? Map.of() : existing.steps());
            WorkflowRunSnapshot resumed = new WorkflowRunSnapshot(
                    existing.runId(), existing.workflowId(), "hybrid", "running",
                    existing.input(), steps,
                    null, null, normalizedResume, null, null,
                    existing.createdAtMs(), now);
            persist(resumed);
            return resumed;
        }

        WorkflowSpec spec = workflows.get(existing.workflowId());
        if (spec == null) {
            throw new IllegalStateException("Workflow definition not registered: " + existing.workflowId());
        }
        WorkflowRunSnapshot running = new WorkflowRunSnapshot(
                existing.runId(), existing.workflowId(), "declarative", "running",
                existing.input(),
                new LinkedHashMap<>(existing.steps() == null ? Map.of() : existing.steps()),
                existing.suspendedStepId(), null, normalizedResume, null, null,
                existing.createdAtMs(), now);
        persist(running);
        return executeDeclarativeSteps(spec, running, normalizedResume);
    }

    // ── Hybrid client-driven durable checkpoints ────────────────────────────

    public WorkflowRunSnapshot startHybridRun(String workflowId, JsonNode input) {
        if (workflowId == null || workflowId.isBlank()) {
            throw new IllegalArgumentException("workflowId is required");
        }
        long now = System.currentTimeMillis();
        String runId = "wf-" + UUID.randomUUID().toString().substring(0, 12);
        WorkflowRunSnapshot snap = new WorkflowRunSnapshot(
                runId, workflowId.trim(), "hybrid", "running",
                input == null ? mapper.createObjectNode() : input,
                new LinkedHashMap<>(),
                null, null, null, null, null, now, now);
        persist(snap);
        return snap;
    }

    public WorkflowRunSnapshot checkpointHybridStep(
            String runId, String stepId, String status, JsonNode output, String error) {
        WorkflowRunSnapshot existing = requireRun(runId);
        if (stepId == null || stepId.isBlank()) {
            throw new IllegalArgumentException("stepId is required");
        }
        long now = System.currentTimeMillis();
        Map<String, WorkflowStepState> steps = new LinkedHashMap<>(
                existing.steps() == null ? Map.of() : existing.steps());
        String effectiveStatus = (status == null || status.isBlank()) ? "completed" : status.trim();
        steps.put(stepId.trim(), new WorkflowStepState(stepId.trim(), effectiveStatus, output, error, now, now));
        WorkflowRunSnapshot updated = new WorkflowRunSnapshot(
                existing.runId(), existing.workflowId(), existing.mode(), existing.status(),
                existing.input(), steps,
                existing.suspendedStepId(), existing.suspendPayload(), existing.resumeData(),
                existing.output(), existing.error(), existing.createdAtMs(), now);
        persist(updated);
        return updated;
    }

    public WorkflowRunSnapshot suspendHybridRun(String runId, String stepId, JsonNode payload) {
        WorkflowRunSnapshot existing = requireRun(runId);
        long now = System.currentTimeMillis();
        Map<String, WorkflowStepState> steps = new LinkedHashMap<>(
                existing.steps() == null ? Map.of() : existing.steps());
        if (stepId != null && !stepId.isBlank()) {
            steps.put(stepId.trim(), new WorkflowStepState(stepId.trim(), "suspended", payload, null, now, now));
        }
        WorkflowRunSnapshot suspended = new WorkflowRunSnapshot(
                existing.runId(), existing.workflowId(), existing.mode(), "suspended",
                existing.input(), steps,
                stepId, payload, null, null, null,
                existing.createdAtMs(), now);
        persist(suspended);
        return suspended;
    }

    public WorkflowRunSnapshot completeHybridRun(String runId, JsonNode output, String error) {
        WorkflowRunSnapshot existing = requireRun(runId);
        long now = System.currentTimeMillis();
        boolean failed = error != null && !error.isBlank();
        WorkflowRunSnapshot terminal = new WorkflowRunSnapshot(
                existing.runId(), existing.workflowId(), existing.mode(),
                failed ? "failed" : "completed",
                existing.input(),
                existing.steps() == null ? Map.of() : new LinkedHashMap<>(existing.steps()),
                null, null, existing.resumeData(),
                output, failed ? error : null,
                existing.createdAtMs(), now);
        persist(terminal);
        return terminal;
    }

    public WorkflowRunSnapshot cancelRun(String runId) {
        WorkflowRunSnapshot existing = requireRun(runId);
        long now = System.currentTimeMillis();
        WorkflowRunSnapshot cancelled = new WorkflowRunSnapshot(
                existing.runId(), existing.workflowId(), existing.mode(), "cancelled",
                existing.input(),
                existing.steps() == null ? Map.of() : new LinkedHashMap<>(existing.steps()),
                null, null, existing.resumeData(),
                existing.output(), "Cancelled",
                existing.createdAtMs(), now);
        persist(cancelled);
        return cancelled;
    }

    public WorkflowRunSnapshot getRun(String runId) {
        if (runId == null || runId.isBlank()) return null;
        WorkflowRunSnapshot cached = runs.get(runId);
        if (cached != null) return cached;
        Path file = runFile(runId);
        if (Files.isRegularFile(file)) {
            try {
                WorkflowRunSnapshot loaded = mapper.readValue(file.toFile(), WorkflowRunSnapshot.class);
                runs.put(loaded.runId(), loaded);
                return loaded;
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    public List<WorkflowRunSnapshot> listRuns(String workflowId) {
        return runs.values().stream()
                .filter(r -> workflowId == null || workflowId.isBlank() || workflowId.equals(r.workflowId()))
                .sorted(Comparator.comparingLong(WorkflowRunSnapshot::updatedAtMs).reversed())
                .toList();
    }

    // ── Declarative step interpreter ────────────────────────────────────────

    private static final class SuspendSignal extends RuntimeException {
        final String stepId;
        final JsonNode payload;

        SuspendSignal(String stepId, JsonNode payload) {
            super("Suspended at step " + stepId);
            this.stepId = stepId;
            this.payload = payload;
        }
    }

    private WorkflowRunSnapshot executeDeclarativeSteps(
            WorkflowSpec spec, WorkflowRunSnapshot initial, JsonNode activeResumeData) {
        Map<String, WorkflowStepState> stepStates = new LinkedHashMap<>(
                initial.steps() == null ? Map.of() : initial.steps());
        JsonNode lastOutput = initial.input();
        for (WorkflowStepState st : stepStates.values()) {
            if ("completed".equals(st.status()) && st.output() != null) {
                lastOutput = st.output();
            }
        }

        try {
            lastOutput = runStepList(
                    spec.steps(), initial.runId(), initial.input(),
                    stepStates, activeResumeData, initial.suspendedStepId(), lastOutput);
            long now = System.currentTimeMillis();
            WorkflowRunSnapshot completed = new WorkflowRunSnapshot(
                    initial.runId(), initial.workflowId(), "declarative", "completed",
                    initial.input(), stepStates,
                    null, null, activeResumeData, lastOutput, null,
                    initial.createdAtMs(), now);
            persist(completed);
            return completed;
        } catch (SuspendSignal sig) {
            long now = System.currentTimeMillis();
            stepStates.put(sig.stepId, new WorkflowStepState(
                    sig.stepId, "suspended", sig.payload, null, now, now));
            WorkflowRunSnapshot suspended = new WorkflowRunSnapshot(
                    initial.runId(), initial.workflowId(), "declarative", "suspended",
                    initial.input(), stepStates,
                    sig.stepId, sig.payload, null, null, null,
                    initial.createdAtMs(), now);
            persist(suspended);
            return suspended;
        } catch (Exception e) {
            long now = System.currentTimeMillis();
            WorkflowRunSnapshot failed = new WorkflowRunSnapshot(
                    initial.runId(), initial.workflowId(), "declarative", "failed",
                    initial.input(), stepStates,
                    null, null, activeResumeData, null,
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
                    initial.createdAtMs(), now);
            persist(failed);
            return failed;
        }
    }

    private JsonNode runStepList(
            List<WorkflowStepSpec> steps,
            String runId,
            JsonNode input,
            Map<String, WorkflowStepState> stepStates,
            JsonNode resumeData,
            String resumedFromStepId,
            JsonNode currentPrev) {
        JsonNode prev = currentPrev;
        if (steps == null) return prev;
        for (WorkflowStepSpec step : steps) {
            prev = runSingleStep(step, runId, input, stepStates, resumeData, resumedFromStepId, prev);
        }
        return prev;
    }

    private JsonNode runSingleStep(
            WorkflowStepSpec step,
            String runId,
            JsonNode input,
            Map<String, WorkflowStepState> stepStates,
            JsonNode resumeData,
            String resumedFromStepId,
            JsonNode prev) {
        String stepId = (step.id() != null && !step.id().isBlank())
                ? step.id().trim() : "step-" + (stepStates.size() + 1);
        WorkflowStepState prior = stepStates.get(stepId);
        if (prior != null && "completed".equals(prior.status())) {
            return prior.output() != null ? prior.output() : prev;
        }

        long started = System.currentTimeMillis();
        ObjectNode ctx = buildContext(input, stepStates, prev, resumeData);
        String type = step.type() == null ? "transform" : step.type().trim().toLowerCase(Locale.ROOT);

        JsonNode result;
        switch (type) {
            case "suspend" -> {
                boolean isResumingThisStep = resumeData != null && stepId.equals(resumedFromStepId);
                if (isResumingThisStep) {
                    result = resumeData;
                } else {
                    boolean shouldSuspend = step.suspendWhen() == null
                            || evaluateCondition(step.suspendWhen(), ctx);
                    if (shouldSuspend) {
                        JsonNode payload = step.suspendPayload() != null
                                ? resolveNode(step.suspendPayload(), ctx)
                                : prev;
                        throw new SuspendSignal(stepId, payload);
                    }
                    result = prev;
                }
            }
            case "agent" -> {
                String agentId = step.agentId() != null && !step.agentId().isBlank()
                        ? step.agentId().trim() : "coder";
                String prompt = resolveString(step.prompt() != null ? step.prompt() : "", ctx);
                AgentRunResult runResult = agentExecutor.execute(
                        agentId, prompt, step.outputSchema(), runId);
                if (!"completed".equals(runResult.status())) {
                    throw new IllegalStateException("Agent step '" + stepId + "' failed: " + runResult.error());
                }
                ObjectNode out = mapper.createObjectNode();
                out.put("text", runResult.text() == null ? "" : runResult.text());
                if (runResult.output() != null) {
                    out.set("output", runResult.output());
                }
                out.put("runId", runResult.runId());
                result = out;
            }
            case "tool" -> {
                if (step.tool() == null || step.tool().isBlank()) {
                    throw new IllegalArgumentException("Tool step '" + stepId + "' missing tool name");
                }
                JsonNode args = step.args() != null ? resolveNode(step.args(), ctx) : mapper.createObjectNode();
                result = toolExecutor.execute(step.tool().trim(), args, runId);
            }
            case "parallel" -> {
                List<WorkflowStepSpec> subSteps = step.steps() == null ? List.of() : step.steps();
                Map<String, CompletableFuture<JsonNode>> futures = new LinkedHashMap<>();
                for (int i = 0; i < subSteps.size(); i++) {
                    WorkflowStepSpec sub = subSteps.get(i);
                    String subId = (sub.id() != null && !sub.id().isBlank())
                            ? sub.id().trim() : stepId + "_" + i;
                    futures.put(subId, CompletableFuture.supplyAsync(() -> {
                        Map<String, WorkflowStepState> localStates = new ConcurrentHashMap<>(stepStates);
                        JsonNode subOut = runSingleStep(sub, runId, input, localStates, resumeData, resumedFromStepId, prev);
                        synchronized (stepStates) {
                            stepStates.putAll(localStates);
                        }
                        return subOut;
                    }, executor));
                }
                ObjectNode merged = mapper.createObjectNode();
                for (Map.Entry<String, CompletableFuture<JsonNode>> entry : futures.entrySet()) {
                    JsonNode val = entry.getValue().join();
                    merged.set(entry.getKey(), val == null ? NullNode.getInstance() : val);
                }
                result = merged;
            }
            case "branch" -> {
                List<WorkflowStepSpec> chosen = null;
                if (step.branches() != null) {
                    for (WorkflowBranch br : step.branches()) {
                        if (br.when() == null || evaluateCondition(br.when(), ctx)) {
                            chosen = br.steps();
                            break;
                        }
                    }
                }
                if (chosen == null) {
                    chosen = step.otherwise();
                }
                result = chosen != null
                        ? runStepList(chosen, runId, input, stepStates, resumeData, resumedFromStepId, prev)
                        : prev;
            }
            case "foreach" -> {
                JsonNode items = resolvePath(ctx, step.itemsPath());
                ArrayNode results = mapper.createArrayNode();
                if (items != null && items.isArray() && step.itemStep() != null) {
                    for (int i = 0; i < items.size(); i++) {
                        JsonNode item = items.get(i);
                        WorkflowStepSpec inner = step.itemStep();
                        String innerId = stepId + "[" + i + "]";
                        WorkflowStepSpec indexed = new WorkflowStepSpec(
                                innerId, inner.type(), inner.agentId(), inner.prompt(),
                                inner.outputSchema(), inner.tool(), inner.args(),
                                inner.steps(), inner.branches(), inner.otherwise(),
                                inner.itemsPath(), inner.itemStep(), inner.template(),
                                inner.suspendPayload(), inner.suspendWhen());
                        JsonNode itemOut = runSingleStep(
                                indexed, runId, input, stepStates, resumeData, resumedFromStepId, item);
                        results.add(itemOut == null ? NullNode.getInstance() : itemOut);
                    }
                }
                result = results;
            }
            case "transform" -> {
                result = step.template() != null ? resolveNode(step.template(), ctx) : prev;
            }
            default -> throw new IllegalArgumentException("Unsupported workflow step type: " + type);
        }

        long finished = System.currentTimeMillis();
        stepStates.put(stepId, new WorkflowStepState(stepId, "completed", result, null, started, finished));
        return result;
    }

    // ── Template & Condition helpers ────────────────────────────────────────

    private ObjectNode buildContext(
            JsonNode input,
            Map<String, WorkflowStepState> stepStates,
            JsonNode prev,
            JsonNode resumeData) {
        ObjectNode ctx = mapper.createObjectNode();
        ctx.set("input", input == null ? mapper.createObjectNode() : input);
        ctx.set("prev", prev == null ? NullNode.getInstance() : prev);
        ctx.set("item", prev == null ? NullNode.getInstance() : prev);
        if (resumeData != null) {
            ctx.set("resume", resumeData);
        }
        ObjectNode stepsObj = ctx.putObject("steps");
        for (Map.Entry<String, WorkflowStepState> e : stepStates.entrySet()) {
            ObjectNode st = stepsObj.putObject(e.getKey());
            st.put("status", e.getValue().status());
            if (e.getValue().output() != null) {
                st.set("output", e.getValue().output());
            }
        }
        return ctx;
    }

    private JsonNode resolveNode(JsonNode node, ObjectNode ctx) {
        if (node == null || node.isNull()) return NullNode.getInstance();
        if (node.isTextual()) {
            String raw = node.asText();
            Matcher full = TEMPLATE_EXPR.matcher(raw.trim());
            if (full.matches() && raw.trim().startsWith("{{") && raw.trim().endsWith("}}")) {
                JsonNode resolved = resolvePath(ctx, full.group(1).trim());
                return resolved != null ? resolved.deepCopy() : NullNode.getInstance();
            }
            return TextNode.valueOf(resolveString(raw, ctx));
        }
        if (node.isObject()) {
            ObjectNode out = mapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                out.set(entry.getKey(), resolveNode(entry.getValue(), ctx));
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = mapper.createArrayNode();
            for (JsonNode elem : node) {
                out.add(resolveNode(elem, ctx));
            }
            return out;
        }
        return node.deepCopy();
    }

    private String resolveString(String template, ObjectNode ctx) {
        if (template == null || !template.contains("{{")) return template == null ? "" : template;
        Matcher m = TEMPLATE_EXPR.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            JsonNode val = resolvePath(ctx, m.group(1).trim());
            String rep;
            if (val == null || val.isNull() || val.isMissingNode()) {
                rep = "";
            } else if (val.isValueNode()) {
                rep = val.asText();
            } else {
                rep = val.toString();
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static JsonNode resolvePath(JsonNode root, String path) {
        if (root == null || path == null || path.isBlank()) return null;
        JsonNode cur = root;
        for (String part : path.trim().split("\\.")) {
            if (cur == null || cur.isMissingNode() || cur.isNull()) return null;
            if (cur.isArray()) {
                try {
                    cur = cur.get(Integer.parseInt(part));
                } catch (NumberFormatException e) {
                    return null;
                }
            } else {
                cur = cur.get(part);
            }
        }
        return cur;
    }

    private static boolean evaluateCondition(WorkflowCondition cond, ObjectNode ctx) {
        if (cond == null) return true;
        JsonNode actual = resolvePath(ctx, cond.path());
        String op = cond.operator() == null ? "eq" : cond.operator().trim().toLowerCase(Locale.ROOT);
        JsonNode expected = cond.value();
        return switch (op) {
            case "exists" -> actual != null && !actual.isNull() && !actual.isMissingNode();
            case "eq" -> actual != null && expected != null && valuesEqual(actual, expected);
            case "neq" -> actual == null || expected == null || !valuesEqual(actual, expected);
            case "contains" -> actual != null && expected != null
                    && actual.asText("").contains(expected.asText(""));
            case "gt" -> actual != null && expected != null && actual.isNumber() && expected.isNumber()
                    && actual.asDouble() > expected.asDouble();
            case "lt" -> actual != null && expected != null && actual.isNumber() && expected.isNumber()
                    && actual.asDouble() < expected.asDouble();
            case "in" -> {
                if (actual == null || expected == null || !expected.isArray()) yield false;
                for (JsonNode item : expected) {
                    if (valuesEqual(actual, item)) yield true;
                }
                yield false;
            }
            default -> false;
        };
    }

    private static boolean valuesEqual(JsonNode a, JsonNode b) {
        if (a.equals(b)) return true;
        if (a.isNumber() && b.isNumber()) return Double.compare(a.asDouble(), b.asDouble()) == 0;
        return a.isValueNode() && b.isValueNode() && a.asText().equals(b.asText());
    }

    // ── Persistence ─────────────────────────────────────────────────────────

    private WorkflowRunSnapshot requireRun(String runId) {
        WorkflowRunSnapshot snap = getRun(runId);
        if (snap == null) {
            throw new IllegalArgumentException("Unknown workflow run: " + runId);
        }
        return snap;
    }

    private Path runFile(String runId) {
        String safe = runId.replaceAll("[^A-Za-z0-9._-]", "_");
        return runsDir.resolve(safe + ".json");
    }

    private void persist(WorkflowRunSnapshot snapshot) {
        runs.put(snapshot.runId(), snapshot);
        try {
            Files.createDirectories(runsDir);
            Path target = runFile(snapshot.runId());
            Path tmp = runsDir.resolve(snapshot.runId() + ".tmp");
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot);
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ignored) {
            // Fall back to non-atomic write if filesystem doesn't support ATOMIC_MOVE.
            try {
                Files.createDirectories(runsDir);
                Files.writeString(runFile(snapshot.runId()),
                        mapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot),
                        StandardCharsets.UTF_8);
            } catch (IOException ignored2) {
            }
        }
    }

    private void loadPersistedRuns() {
        if (!Files.isDirectory(runsDir)) return;
        try (Stream<Path> stream = Files.list(runsDir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(p -> {
                try {
                    WorkflowRunSnapshot snap = mapper.readValue(p.toFile(), WorkflowRunSnapshot.class);
                    if (snap != null && snap.runId() != null) {
                        runs.put(snap.runId(), snap);
                    }
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
