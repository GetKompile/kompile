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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.CustomAgentLoader;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.enforcer.EnforcerToolCallDecision;
import ai.kompile.cli.main.chat.enforcer.EnforcerToolCallGuard;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolRegistryFactory;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.harness.HarnessModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Transport-agnostic runtime engine behind Kompile's Mastra-like multi-language Harness SDK
 * and {@code /v1/**} HTTP/SSE control plane.
 *
 * <p>Unifies built-in Kompile agents, tools, Enforcer guardrails, persistent memory,
 * knowledge-graph reasoning, eval scorers, host-language callback tools/hooks, and dual-mode
 * (declarative + hybrid) durable workflows behind one cohesive Java API.</p>
 */
public final class HarnessRuntimeService implements AutoCloseable {

    private static final int DEFAULT_MAX_STEPS = 16;
    private static final int MAX_SCHEMA_REPAIR_RETRIES = 2;
    private static final long DEFAULT_HOST_CALLBACK_TIMEOUT_MS = 120_000L;

    @FunctionalInterface
    public interface EventListener {
        void onEvent(String eventType, ObjectNode data);
    }

    /** Handle for an active streaming/async agent run. */
    public static final class ActiveRun {
        private final String runId;
        private final String agentId;
        private final String sessionId;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicLong seq = new AtomicLong(0);
        private final Map<String, CompletableFuture<ToolResultSubmission>> pendingHostTools = new ConcurrentHashMap<>();
        private final Map<String, CompletableFuture<HookResultSubmission>> pendingHostHooks = new ConcurrentHashMap<>();
        private final CompletableFuture<AgentRunResult> completion = new CompletableFuture<>();
        private volatile AgentRunResult latestSnapshot;

        ActiveRun(String runId, String agentId, String sessionId) {
            this.runId = runId;
            this.agentId = agentId;
            this.sessionId = sessionId;
            this.latestSnapshot = new AgentRunResult(
                    runId, agentId, sessionId, "running", "", null, null, List.of(), null, 0);
        }

        public String runId() { return runId; }
        public String agentId() { return agentId; }
        public String sessionId() { return sessionId; }
        public CompletableFuture<AgentRunResult> completion() { return completion; }
        public AgentRunResult snapshot() { return latestSnapshot; }
        public long nextSeq() { return seq.incrementAndGet(); }

        public void cancel() {
            cancelled.set(true);
            for (CompletableFuture<ToolResultSubmission> f : pendingHostTools.values()) {
                f.cancel(true);
            }
            for (CompletableFuture<HookResultSubmission> f : pendingHostHooks.values()) {
                f.cancel(true);
            }
        }
    }

    private final Path workDir;
    private final ObjectMapper mapper;
    private final ToolRegistry toolRegistry;
    private final AgentRegistry builtinAgentRegistry;
    private final PermissionService permissionService;
    private final HarnessLlmBackend llmBackend;
    private final EnforcerToolCallGuard enforcerGuard;
    private final ExecutorService executor;
    private final long hostCallbackTimeoutMs;

    private final Map<String, AgentSpec> registeredAgents = new ConcurrentHashMap<>();
    private final Map<String, ActiveRun> runs = new ConcurrentHashMap<>();
    private final HarnessWorkflowEngine workflowEngine;
    private volatile GuardrailPolicy globalGuardrails = new GuardrailPolicy(
            "advisory", List.of(), null, DEFAULT_MAX_STEPS, null, null);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** Creates a workspace-backed harness runtime wired to Kompile's real tools and DirectLlmClient. */
    public static HarnessRuntimeService forWorkspace(Path workDir) {
        return forWorkspace(workDir, null, null);
    }

    /** Creates a workspace-backed harness runtime with optional baseUrl / custom LLM backend. */
    public static HarnessRuntimeService forWorkspace(
            Path workDir, String serverBaseUrl, HarnessLlmBackend customLlm) {
        Path normalized = (workDir == null ? Path.of(".") : workDir).toAbsolutePath().normalize();
        ObjectMapper om = JsonUtils.standardMapper();
        AgentRegistry agentReg = new AgentRegistry();
        try {
            Map<String, AgentConfig> custom = new CustomAgentLoader(normalized).loadAll();
            for (AgentConfig cfg : custom.values()) {
                agentReg.register(cfg);
            }
        } catch (Exception ignored) {
        }
        PermissionService perms = new PermissionService();
        TerminalRenderer renderer = new TerminalRenderer(false);
        BackgroundProcessManager procMgr = new BackgroundProcessManager("harness-sdk", normalized);
        ChatConfig chatCfg = ChatConfig.load();
        ToolRegistry tools = ToolRegistryFactory.create(
                om, serverBaseUrl, agentReg, perms, renderer, procMgr, chatCfg, null);
        EnforcerToolCallGuard guard = EnforcerToolCallGuard.fromEnvironment(om, normalized);
        HarnessLlmBackend backend = customLlm != null
                ? customLlm : new HarnessLlmBackend.DirectLlmHarnessBackend(normalized, om);
        return new HarnessRuntimeService(
                normalized, om, tools, agentReg, perms, backend, guard, DEFAULT_HOST_CALLBACK_TIMEOUT_MS);
    }

    public HarnessRuntimeService(
            Path workDir,
            ObjectMapper mapper,
            ToolRegistry toolRegistry,
            AgentRegistry builtinAgentRegistry,
            PermissionService permissionService,
            HarnessLlmBackend llmBackend,
            EnforcerToolCallGuard enforcerGuard,
            long hostCallbackTimeoutMs) {
        this.workDir = workDir.toAbsolutePath().normalize();
        this.mapper = mapper != null ? mapper : JsonUtils.standardMapper();
        this.toolRegistry = toolRegistry;
        this.builtinAgentRegistry = builtinAgentRegistry != null ? builtinAgentRegistry : new AgentRegistry();
        this.permissionService = permissionService != null ? permissionService : new PermissionService();
        this.llmBackend = llmBackend;
        this.enforcerGuard = enforcerGuard;
        this.hostCallbackTimeoutMs = hostCallbackTimeoutMs > 0
                ? hostCallbackTimeoutMs : DEFAULT_HOST_CALLBACK_TIMEOUT_MS;
        AtomicInteger threadIds = new AtomicInteger();
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "kompile-harness-" + threadIds.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.workflowEngine = new HarnessWorkflowEngine(
                this.workDir,
                this.mapper,
                this.executor,
                (agentId, prompt, outputSchema, sessionId) -> generate(
                        agentId,
                        new AgentRunRequest(
                                prompt, sessionId, sessionId, null,
                                null, null, null, null,
                                null, null, null, outputSchema,
                                null, null, null, null)),
                (toolName, args, sessionId) -> callTool(toolName, args, sessionId));
        seedBuiltinAgents();
    }

    private void seedBuiltinAgents() {
        for (AgentConfig cfg : builtinAgentRegistry.all()) {
            List<String> tools = cfg.getEnabledTools() == null
                    ? List.of("*") : new ArrayList<>(cfg.getEnabledTools());
            registeredAgents.putIfAbsent(cfg.getName(), new AgentSpec(
                    cfg.getName(),
                    cfg.getDisplayName() != null ? cfg.getDisplayName() : cfg.getName(),
                    cfg.getDescription(),
                    cfg.getSystemPrompt(),
                    cfg.getProviderOverride(),
                    cfg.getModelOverride(),
                    cfg.getThinkingOverride(),
                    tools,
                    List.of(),
                    List.of(),
                    null,
                    null,
                    null,
                    Boolean.TRUE));
        }
    }

    public Path workDir() { return workDir; }
    public ObjectMapper mapper() { return mapper; }
    public HarnessWorkflowEngine workflows() { return workflowEngine; }

    // ── Agents CRUD ─────────────────────────────────────────────────────────

    public AgentSpec registerAgent(AgentSpec spec) {
        if (spec == null) {
            throw new IllegalArgumentException("Agent specification is required");
        }
        String id = (spec.id() != null && !spec.id().isBlank())
                ? spec.id().trim()
                : (spec.name() != null && !spec.name().isBlank() ? spec.name().trim() : null);
        if (id == null) {
            throw new IllegalArgumentException("Agent id or name is required");
        }
        AgentSpec normalized = new AgentSpec(
                id,
                spec.name() != null && !spec.name().isBlank() ? spec.name().trim() : id,
                spec.description(),
                spec.instructions() != null ? spec.instructions() : "",
                spec.provider(),
                spec.model(),
                spec.thinking(),
                spec.tools() != null ? List.copyOf(spec.tools()) : List.of("*"),
                spec.deniedTools() != null ? List.copyOf(spec.deniedTools()) : List.of(),
                spec.hostTools() != null ? List.copyOf(spec.hostTools()) : List.of(),
                spec.hostHooks(),
                spec.guardrails(),
                spec.memory(),
                Boolean.FALSE);
        registeredAgents.put(id, normalized);
        return normalized;
    }

    public AgentSpec getAgent(String id) {
        return id == null ? null : registeredAgents.get(id);
    }

    public List<AgentSpec> listAgents() {
        return registeredAgents.values().stream()
                .sorted(Comparator.comparing(AgentSpec::id))
                .toList();
    }

    public boolean deleteAgent(String id) {
        if (id == null) return false;
        AgentSpec existing = registeredAgents.get(id);
        if (existing == null || Boolean.TRUE.equals(existing.builtin())) {
            return false;
        }
        return registeredAgents.remove(id) != null;
    }

    // ── Agent Execution (generate + streaming with host tool/hook callbacks) ─

    public AgentRunResult generate(String agentId, AgentRunRequest request) {
        ActiveRun run = startRun(agentId, request, null);
        return run.completion().join();
    }

    public ActiveRun startRun(String agentId, AgentRunRequest request, EventListener listener) {
        if (request == null || request.prompt() == null || request.prompt().isBlank()) {
            throw new IllegalArgumentException("prompt is required");
        }
        AgentSpec agent = agentId != null ? registeredAgents.get(agentId) : null;
        if (agent == null) {
            // Allow ad-hoc anonymous agent invocation when caller supplies instructions/model directly.
            agent = new AgentSpec(
                    agentId != null && !agentId.isBlank() ? agentId : "default",
                    agentId != null && !agentId.isBlank() ? agentId : "default",
                    null,
                    request.instructions() != null ? request.instructions() : "",
                    request.provider(), request.model(), request.thinking(),
                    request.tools() != null ? request.tools() : List.of("*"),
                    List.of(),
                    request.hostTools() != null ? request.hostTools() : List.of(),
                    request.hostHooks(),
                    request.guardrails(),
                    request.memory(),
                    Boolean.FALSE);
        }

        String runId = "run-" + UUID.randomUUID().toString().substring(0, 12);
        String sessionId = resolveSessionId(request, agent);
        ActiveRun active = new ActiveRun(runId, agent.id(), sessionId);
        runs.put(runId, active);

        AgentSpec resolvedAgent = agent;
        executor.submit(() -> executeRunLoop(active, resolvedAgent, request, listener));
        return active;
    }

    public AgentRunResult getRun(String runId) {
        ActiveRun active = runId == null ? null : runs.get(runId);
        return active == null ? null : active.snapshot();
    }

    public boolean cancelRun(String runId) {
        ActiveRun active = runId == null ? null : runs.get(runId);
        if (active == null) return false;
        active.cancel();
        return true;
    }

    public boolean submitToolResult(String runId, ToolResultSubmission submission) {
        ActiveRun active = runId == null ? null : runs.get(runId);
        if (active == null || submission == null || submission.callId() == null) {
            return false;
        }
        CompletableFuture<ToolResultSubmission> pending = active.pendingHostTools.remove(submission.callId());
        if (pending == null) return false;
        return pending.complete(submission);
    }

    public boolean submitHookResult(String runId, HookResultSubmission submission) {
        ActiveRun active = runId == null ? null : runs.get(runId);
        if (active == null || submission == null || submission.hookCallId() == null) {
            return false;
        }
        CompletableFuture<HookResultSubmission> pending = active.pendingHostHooks.remove(submission.hookCallId());
        if (pending == null) return false;
        return pending.complete(submission);
    }

    private void executeRunLoop(
            ActiveRun active,
            AgentSpec agent,
            AgentRunRequest request,
            EventListener listener) {
        long runStartMs = System.currentTimeMillis();
        List<RecordedToolCall> recordedCalls = new ArrayList<>();
        long totalInTokens = 0;
        long totalOutTokens = 0;
        long totalCacheRead = 0;
        long totalCacheCreate = 0;
        boolean anyTokensMeasured = false;
        double totalCostUsd = 0.0;
        boolean anyCostMeasured = false;

        try {
            emit(active, listener, "session", n -> {
                n.put("runId", active.runId());
                n.put("agentId", agent.id());
                n.put("sessionId", active.sessionId());
                if (firstNonBlank(request.model(), agent.model()) != null) {
                    n.put("model", firstNonBlank(request.model(), agent.model()));
                }
            });

            GuardrailPolicy effectiveGuardrails = mergeGuardrails(
                    globalGuardrails, agent.guardrails(), request.guardrails());
            int maxSteps = request.maxSteps() != null && request.maxSteps() > 0
                    ? request.maxSteps()
                    : (effectiveGuardrails.maxSteps() != null && effectiveGuardrails.maxSteps() > 0
                            ? effectiveGuardrails.maxSteps() : DEFAULT_MAX_STEPS);

            Map<String, HostToolSpec> hostToolsByName = new LinkedHashMap<>();
            if (agent.hostTools() != null) {
                for (HostToolSpec ht : agent.hostTools()) {
                    if (ht != null && ht.name() != null && !ht.name().isBlank()) {
                        hostToolsByName.put(ht.name().trim(), ht);
                    }
                }
            }
            if (request.hostTools() != null) {
                for (HostToolSpec ht : request.hostTools()) {
                    if (ht != null && ht.name() != null && !ht.name().isBlank()) {
                        hostToolsByName.put(ht.name().trim(), ht);
                    }
                }
            }

            HostHooksSpec effectiveHooks = request.hostHooks() != null
                    ? request.hostHooks() : agent.hostHooks();
            boolean usePreHook = effectiveHooks != null && effectiveHooks.hasPreToolUse() && listener != null;
            boolean usePostHook = effectiveHooks != null && effectiveHooks.hasPostToolUse() && listener != null;

            List<String> allowedToolNames = request.tools() != null ? request.tools() : agent.tools();
            Set<String> deniedToolNames = new LinkedHashSet<>();
            if (agent.deniedTools() != null) deniedToolNames.addAll(agent.deniedTools());
            if (effectiveGuardrails.deniedTools() != null) deniedToolNames.addAll(effectiveGuardrails.deniedTools());

            ArrayNode toolDefs = buildToolDefs(allowedToolNames, deniedToolNames, hostToolsByName);
            String systemPrompt = buildSystemPrompt(agent, request);
            String providerOverride = firstNonBlank(request.provider(), agent.provider());
            String modelOverride = firstNonBlank(request.model(), agent.model());
            String thinkingOverride = firstNonBlank(request.thinking(), agent.thinking());

            String currentPrompt = request.prompt();
            List<ToolCallResultInput> pendingToolResults = null;
            StringBuilder fullText = new StringBuilder();
            JsonNode structuredOutput = null;
            int schemaRepairs = 0;
            int steps = 0;

            while (steps < maxSteps) {
                if (active.cancelled.get()) {
                    finishCancelled(active, listener, fullText.toString(), recordedCalls,
                            buildUsage(anyTokensMeasured, totalInTokens, totalOutTokens,
                                    totalCacheRead, totalCacheCreate, anyCostMeasured, totalCostUsd,
                                    System.currentTimeMillis() - runStartMs),
                            steps);
                    return;
                }
                steps++;

                HarnessLlmBackend.TurnResult turn = llmBackend.executeTurn(
                        new HarnessLlmBackend.TurnRequest(
                                active.sessionId(),
                                currentPrompt,
                                systemPrompt,
                                toolDefs.isEmpty() ? null : toolDefs,
                                pendingToolResults,
                                providerOverride,
                                modelOverride,
                                thinkingOverride,
                                List.of(),
                                active.cancelled),
                        new HarnessLlmBackend.StreamCallbacks() {
                            @Override
                            public void onTextDelta(String delta) {
                                emit(active, listener, "text", n -> n.put("delta", delta));
                            }

                            @Override
                            public void onThinkingDelta(String delta) {
                                emit(active, listener, "thinking", n -> n.put("delta", delta));
                            }
                        });

                if (turn.inputTokens() != null || turn.outputTokens() != null) {
                    anyTokensMeasured = true;
                    long inT = turn.inputTokens() != null ? turn.inputTokens() : 0L;
                    long outT = turn.outputTokens() != null ? turn.outputTokens() : 0L;
                    long crT = turn.cacheReadTokens() != null ? turn.cacheReadTokens() : 0L;
                    long ccT = turn.cacheCreationTokens() != null ? turn.cacheCreationTokens() : 0L;
                    totalInTokens += inT;
                    totalOutTokens += outT;
                    totalCacheRead += crT;
                    totalCacheCreate += ccT;
                    final Double roundCost = turn.vendorCostUsd();
                    if (roundCost != null) {
                        anyCostMeasured = true;
                        totalCostUsd += roundCost;
                    }
                    emit(active, listener, "usage", n -> {
                        n.put("inputTokens", inT);
                        n.put("outputTokens", outT);
                        if (crT > 0) n.put("cacheReadTokens", crT);
                        if (ccT > 0) n.put("cacheCreationTokens", ccT);
                        if (roundCost != null) n.put("costUsd", roundCost);
                    });
                }

                if (turn.cancelled() || active.cancelled.get()) {
                    finishCancelled(active, listener, fullText.toString(), recordedCalls,
                            buildUsage(anyTokensMeasured, totalInTokens, totalOutTokens,
                                    totalCacheRead, totalCacheCreate, anyCostMeasured, totalCostUsd,
                                    System.currentTimeMillis() - runStartMs),
                            steps);
                    return;
                }
                if (turn.failed()) {
                    finishFailed(active, listener, turn.failureMessage(), fullText.toString(), recordedCalls,
                            buildUsage(anyTokensMeasured, totalInTokens, totalOutTokens,
                                    totalCacheRead, totalCacheCreate, anyCostMeasured, totalCostUsd,
                                    System.currentTimeMillis() - runStartMs),
                            steps);
                    return;
                }

                // Budget guardrail check
                if (effectiveGuardrails.maxCostUsd() != null && anyCostMeasured
                        && totalCostUsd > effectiveGuardrails.maxCostUsd()) {
                    finishFailed(active, listener,
                            "Cost guardrail exceeded: $" + totalCostUsd + " > $" + effectiveGuardrails.maxCostUsd(),
                            fullText.toString(), recordedCalls,
                            buildUsage(anyTokensMeasured, totalInTokens, totalOutTokens,
                                    totalCacheRead, totalCacheCreate, anyCostMeasured, totalCostUsd,
                                    System.currentTimeMillis() - runStartMs),
                            steps);
                    return;
                }
                if (effectiveGuardrails.maxTokens() != null && anyTokensMeasured
                        && (totalInTokens + totalOutTokens) > effectiveGuardrails.maxTokens()) {
                    finishFailed(active, listener,
                            "Token guardrail exceeded: " + (totalInTokens + totalOutTokens)
                                    + " > " + effectiveGuardrails.maxTokens(),
                            fullText.toString(), recordedCalls,
                            buildUsage(anyTokensMeasured, totalInTokens, totalOutTokens,
                                    totalCacheRead, totalCacheCreate, anyCostMeasured, totalCostUsd,
                                    System.currentTimeMillis() - runStartMs),
                            steps);
                    return;
                }

                if (turn.text() != null && !turn.text().isEmpty()) {
                    if (fullText.length() > 0 && (turn.toolCalls() == null || turn.toolCalls().isEmpty())) {
                        fullText.append("\n");
                    }
                    fullText.append(turn.text());
                }

                List<ToolCallOutput> calls = turn.toolCalls();
                if (calls != null && !calls.isEmpty()) {
                    List<ToolCallResultInput> roundResults = new ArrayList<>();
                    for (ToolCallOutput call : calls) {
                        if (active.cancelled.get()) break;
                        String callId = (call.id != null && !call.id.isBlank())
                                ? call.id : "call-" + UUID.randomUUID().toString().substring(0, 8);
                        String toolName = call.name == null ? "" : call.name.trim();
                        JsonNode args = call.arguments != null ? call.arguments : mapper.createObjectNode();

                        long callStart = System.currentTimeMillis();
                        emit(active, listener, "tool_start", n -> {
                            n.put("callId", callId);
                            n.put("tool", toolName);
                            n.set("args", args);
                        });

                        // 1. Deterministic guardrail & enforcer check
                        String blockReason = checkToolGuardrails(toolName, args, deniedToolNames, effectiveGuardrails);
                        if (blockReason != null) {
                            long dur = System.currentTimeMillis() - callStart;
                            String msg = "Blocked by Kompile guardrail: " + blockReason;
                            recordedCalls.add(new RecordedToolCall(callId, toolName, "blocked", args, msg, false, dur));
                            roundResults.add(new ToolCallResultInput(callId, toolName, msg, true));
                            emit(active, listener, "tool_end", n -> {
                                n.put("callId", callId);
                                n.put("tool", toolName);
                                n.put("ok", false);
                                n.put("output", msg);
                                n.put("durationMs", dur);
                            });
                            continue;
                        }

                        // 2. Optional host-language PreToolUse hook
                        JsonNode effectiveArgs = args;
                        if (usePreHook) {
                            HookResultSubmission pre = awaitHostHook(
                                    active, listener, "PreToolUse", callId, toolName, effectiveArgs, null);
                            if (pre != null && "deny".equalsIgnoreCase(pre.action())) {
                                long dur = System.currentTimeMillis() - callStart;
                                String msg = "Denied by PreToolUse hook: "
                                        + (pre.reason() != null ? pre.reason() : "blocked");
                                recordedCalls.add(new RecordedToolCall(callId, toolName, "blocked", effectiveArgs, msg, false, dur));
                                roundResults.add(new ToolCallResultInput(callId, toolName, msg, true));
                                emit(active, listener, "tool_end", n -> {
                                    n.put("callId", callId);
                                    n.put("tool", toolName);
                                    n.put("ok", false);
                                    n.put("output", msg);
                                    n.put("durationMs", dur);
                                });
                                continue;
                            }
                            if (pre != null && "rewrite".equalsIgnoreCase(pre.action())
                                    && pre.rewrittenArgs() != null) {
                                effectiveArgs = pre.rewrittenArgs();
                            }
                        }

                        // 3. Execute either host-language callback tool OR built-in Kompile tool
                        String outputText;
                        boolean ok;
                        String source;
                        if (hostToolsByName.containsKey(toolName)) {
                            source = "host";
                            if (listener == null) {
                                ok = false;
                                outputText = "Host tool '" + toolName
                                        + "' requires streaming/callback transport (POST /v1/agents/{id}/stream)";
                            } else {
                                ToolResultSubmission hostRes = awaitHostTool(active, listener, callId, toolName, effectiveArgs);
                                if (hostRes == null) {
                                    ok = false;
                                    outputText = "Host tool '" + toolName + "' timed out or was cancelled";
                                } else if (Boolean.TRUE.equals(hostRes.isError())) {
                                    ok = false;
                                    outputText = hostRes.error() != null && !hostRes.error().isBlank()
                                            ? hostRes.error()
                                            : (hostRes.output() != null ? hostRes.output() : "Host tool failed");
                                } else {
                                    ok = true;
                                    outputText = hostRes.output() != null
                                            ? hostRes.output()
                                            : (hostRes.data() != null ? hostRes.data().toString() : "");
                                }
                            }
                        } else {
                            source = "builtin";
                            ToolResult res = executeBuiltinTool(toolName, effectiveArgs, active.sessionId(), agent);
                            ok = !res.isError();
                            outputText = res.getOutput() != null ? res.getOutput() : "";
                        }

                        // 4. Optional host-language PostToolUse hook
                        if (usePostHook) {
                            HookResultSubmission post = awaitHostHook(
                                    active, listener, "PostToolUse", callId, toolName, effectiveArgs, outputText);
                            if (post != null && "rewrite".equalsIgnoreCase(post.action())
                                    && post.rewrittenOutput() != null) {
                                outputText = post.rewrittenOutput();
                            }
                        }

                        long dur = System.currentTimeMillis() - callStart;
                        final String finalOut = outputText;
                        final boolean finalOk = ok;
                        recordedCalls.add(new RecordedToolCall(
                                callId, toolName, source, effectiveArgs, finalOut, finalOk, dur));
                        roundResults.add(new ToolCallResultInput(callId, toolName, finalOut, !finalOk));
                        emit(active, listener, "tool_end", n -> {
                            n.put("callId", callId);
                            n.put("tool", toolName);
                            n.put("ok", finalOk);
                            n.put("output", finalOut);
                            n.put("durationMs", dur);
                        });
                    }
                    pendingToolResults = roundResults;
                    currentPrompt = null;
                    continue;
                }

                // No tool calls -> validate optional structured outputSchema
                if (request.outputSchema() != null && !request.outputSchema().isNull()) {
                    JsonNode candidate = HarnessJsonSchemaValidator.extractJson(mapper, turn.text());
                    List<String> schemaErrors = candidate == null
                            ? List.of("Response was not valid JSON matching the required outputSchema")
                            : HarnessJsonSchemaValidator.validate(request.outputSchema(), candidate);
                    if (!schemaErrors.isEmpty() && schemaRepairs < MAX_SCHEMA_REPAIR_RETRIES && steps < maxSteps) {
                        schemaRepairs++;
                        pendingToolResults = null;
                        currentPrompt = "Your previous response did not match the required JSON Schema:\n- "
                                + String.join("\n- ", schemaErrors)
                                + "\nReturn ONLY valid JSON conforming strictly to the schema.";
                        fullText.setLength(0);
                        continue;
                    }
                    if (!schemaErrors.isEmpty()) {
                        finishFailed(active, listener,
                                "Structured output validation failed: " + String.join("; ", schemaErrors),
                                fullText.toString(), recordedCalls,
                                buildUsage(anyTokensMeasured, totalInTokens, totalOutTokens,
                                        totalCacheRead, totalCacheCreate, anyCostMeasured, totalCostUsd,
                                        System.currentTimeMillis() - runStartMs),
                                steps);
                        return;
                    }
                    structuredOutput = candidate;
                }
                break;
            }

            long totalDurationMs = System.currentTimeMillis() - runStartMs;
            UsageSummary usage = buildUsage(
                    anyTokensMeasured, totalInTokens, totalOutTokens,
                    totalCacheRead, totalCacheCreate, anyCostMeasured, totalCostUsd, totalDurationMs);
            String finalText = fullText.toString();

            // Persist memory if memory.save == true
            MemoryOptions memOpts = request.memory() != null ? request.memory() : agent.memory();
            if (memOpts != null && Boolean.TRUE.equals(memOpts.save()) && !finalText.isBlank()) {
                try {
                    String title = "agent-" + agent.id() + "-" + active.runId();
                    memorySave(title, finalText, "project", "project",
                            memOpts.resourceId() != null ? List.of(memOpts.resourceId()) : List.of());
                } catch (Exception ignored) {
                }
            }

            AgentRunResult completed = new AgentRunResult(
                    active.runId(), agent.id(), active.sessionId(), "completed",
                    finalText, structuredOutput, null, List.copyOf(recordedCalls), usage, steps);
            active.latestSnapshot = completed;
            emit(active, listener, "result", n -> n.setAll((ObjectNode) mapper.valueToTree(completed)));
            active.completion.complete(completed);
        } catch (Exception e) {
            long totalDurationMs = System.currentTimeMillis() - runStartMs;
            finishFailed(active, listener,
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
                    "", recordedCalls,
                    buildUsage(anyTokensMeasured, totalInTokens, totalOutTokens,
                            totalCacheRead, totalCacheCreate, anyCostMeasured, totalCostUsd, totalDurationMs),
                    0);
        }
    }

    private ToolResultSubmission awaitHostTool(
            ActiveRun active, EventListener listener, String callId, String toolName, JsonNode args) {
        CompletableFuture<ToolResultSubmission> future = new CompletableFuture<>();
        active.pendingHostTools.put(callId, future);
        emit(active, listener, "host_tool_call", n -> {
            n.put("runId", active.runId());
            n.put("callId", callId);
            n.put("tool", toolName);
            n.set("args", args);
        });
        try {
            return future.get(hostCallbackTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            active.pendingHostTools.remove(callId);
            return null;
        }
    }

    private HookResultSubmission awaitHostHook(
            ActiveRun active, EventListener listener, String event, String callId,
            String toolName, JsonNode args, String output) {
        String hookCallId = "hook-" + UUID.randomUUID().toString().substring(0, 8);
        CompletableFuture<HookResultSubmission> future = new CompletableFuture<>();
        active.pendingHostHooks.put(hookCallId, future);
        emit(active, listener, "hook_call", n -> {
            n.put("runId", active.runId());
            n.put("hookCallId", hookCallId);
            n.put("event", event);
            n.put("callId", callId);
            n.put("tool", toolName);
            if (args != null) n.set("args", args);
            if (output != null) n.put("output", output);
        });
        try {
            return future.get(hostCallbackTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            active.pendingHostHooks.remove(hookCallId);
            return null;
        }
    }

    private String checkToolGuardrails(
            String toolName, JsonNode args, Set<String> deniedTools, GuardrailPolicy policy) {
        if (deniedTools.contains(toolName) || deniedTools.contains("*")) {
            return "tool '" + toolName + "' is denied by policy";
        }
        if (policy != null && policy.allowedTools() != null && !policy.allowedTools().isEmpty()
                && !policy.allowedTools().contains("*") && !policy.allowedTools().contains(toolName)) {
            return "tool '" + toolName + "' is not in allowedTools";
        }
        if (enforcerGuard != null && (policy == null || !"off".equalsIgnoreCase(policy.mode()))) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> argMap = mapper.convertValue(args, Map.class);
                EnforcerToolCallDecision decision = enforcerGuard.evaluate(toolName, argMap);
                if (decision != null && decision.getAction() == EnforcerToolCallDecision.Action.BLOCK) {
                    return decision.getReason();
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private ToolResult executeBuiltinTool(String toolName, JsonNode args, String sessionId, AgentSpec agent) {
        if (toolRegistry == null) {
            return ToolResult.error("Tool registry unavailable");
        }
        CliTool tool = toolRegistry.get(toolName);
        if (tool == null) {
            return ToolResult.error("Unknown tool: " + toolName);
        }
        AgentConfig agentCfg = builtinAgentRegistry.get(agent.id());
        if (agentCfg == null) {
            agentCfg = builtinAgentRegistry.get("coder");
        }
        ToolContext ctx = new ToolContext(sessionId, agentCfg, permissionService, workDir, toolRegistry);
        ctx.setAutoApproveAll(true);
        try {
            return tool.execute(args != null ? args : mapper.createObjectNode(), ctx);
        } catch (Exception e) {
            return ToolResult.error(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    // ── Direct Tool invocation ──────────────────────────────────────────────

    public List<ObjectNode> listTools() {
        List<ObjectNode> out = new ArrayList<>();
        if (toolRegistry == null) return out;
        AgentConfig coder = builtinAgentRegistry.get("coder");
        List<CliTool> tools = coder != null
                ? toolRegistry.getToolsForAgent(coder)
                : List.of();
        for (CliTool t : tools) {
            ObjectNode item = mapper.createObjectNode();
            item.put("name", t.id());
            item.put("description", t.description() != null ? t.description() : "");
            item.put("permissionKey", t.permissionKey() != null ? t.permissionKey() : t.id());
            if (t.parameterSchema() != null) {
                item.set("inputSchema", t.parameterSchema());
            }
            out.add(item);
        }
        out.sort(Comparator.comparing(n -> n.path("name").asText("")));
        return out;
    }

    public JsonNode callTool(String toolName, JsonNode args, String sessionId) {
        String sid = (sessionId == null || sessionId.isBlank()) ? "sdk-direct" : sessionId;
        GuardrailPolicy policy = globalGuardrails;
        Set<String> denied = policy != null && policy.deniedTools() != null
                ? Set.copyOf(policy.deniedTools()) : Set.of();
        String blocked = checkToolGuardrails(toolName, args == null ? mapper.createObjectNode() : args, denied, policy);
        if (blocked != null) {
            ObjectNode res = mapper.createObjectNode();
            res.put("ok", false);
            res.put("tool", toolName);
            res.put("error", "Blocked by Kompile guardrail: " + blocked);
            return res;
        }
        long start = System.currentTimeMillis();
        ToolResult result = executeBuiltinTool(toolName, args, sid, registeredAgents.getOrDefault("coder",
                new AgentSpec("coder", "Coder", null, "", null, null, null, List.of("*"),
                        List.of(), List.of(), null, null, null, Boolean.TRUE)));
        long dur = System.currentTimeMillis() - start;
        ObjectNode out = mapper.createObjectNode();
        out.put("ok", !result.isError());
        out.put("tool", toolName);
        out.put("title", result.getTitle() != null ? result.getTitle() : "");
        out.put("output", result.getOutput() != null ? result.getOutput() : "");
        out.put("durationMs", dur);
        if (result.getMetadata() != null && !result.getMetadata().isEmpty()) {
            out.set("metadata", mapper.valueToTree(result.getMetadata()));
        }
        return out;
    }

    // ── Memory, Knowledge Graph & RAG facades ───────────────────────────────

    public JsonNode memoryRecall(String query, Integer topK, Boolean includeHarnesses, Boolean includePeers) {
        ObjectNode args = mapper.createObjectNode();
        args.put("action", "recall");
        if (query != null) args.put("query", query);
        if (topK != null && topK > 0) args.put("top_k", topK);
        if (Boolean.TRUE.equals(includeHarnesses)) args.put("include_harnesses", true);
        if (Boolean.TRUE.equals(includePeers)) args.put("include_peers", true);
        return callTool("memory", args, "sdk-memory");
    }

    public JsonNode memorySave(String name, String content, String memoryType, String scope, List<String> tags) {
        ObjectNode args = mapper.createObjectNode();
        args.put("action", "save");
        args.put("name", name != null && !name.isBlank() ? name : "note-" + System.currentTimeMillis());
        args.put("content", content != null ? content : "");
        args.put("memoryType", memoryType != null && !memoryType.isBlank() ? memoryType : "project");
        args.put("scope", scope != null && !scope.isBlank() ? scope : "project");
        if (tags != null && !tags.isEmpty()) {
            ArrayNode arr = args.putArray("tags");
            tags.forEach(arr::add);
        }
        return callTool("memory", args, "sdk-memory");
    }

    public JsonNode memoryList(String scope) {
        ObjectNode args = mapper.createObjectNode();
        args.put("action", "list");
        if (scope != null && !scope.isBlank()) args.put("scope", scope);
        return callTool("memory", args, "sdk-memory");
    }

    public JsonNode memorySearch(String query, Integer topK) {
        ObjectNode args = mapper.createObjectNode();
        args.put("action", "search");
        if (query != null) args.put("query", query);
        if (topK != null && topK > 0) args.put("top_k", topK);
        return callTool("memory", args, "sdk-memory");
    }

    public JsonNode graphVerify(String atom, String factSheetId) {
        ObjectNode args = mapper.createObjectNode();
        args.put("atom", atom != null ? atom : "");
        if (factSheetId != null && !factSheetId.isBlank()) args.put("factSheetId", factSheetId);
        return callTool("ask_graph_verify", args, "sdk-graph");
    }

    public JsonNode graphQuery(JsonNode conjuncts, String factSheetId) {
        ObjectNode args = mapper.createObjectNode();
        args.set("conjuncts", conjuncts != null ? conjuncts : mapper.createArrayNode());
        if (factSheetId != null && !factSheetId.isBlank()) args.put("factSheetId", factSheetId);
        return callTool("ask_graph_query", args, "sdk-graph");
    }

    public JsonNode graphExplain(String atom, String factSheetId) {
        ObjectNode args = mapper.createObjectNode();
        args.put("atom", atom != null ? atom : "");
        if (factSheetId != null && !factSheetId.isBlank()) args.put("factSheetId", factSheetId);
        return callTool("ask_graph_explain", args, "sdk-graph");
    }

    public JsonNode ragSearch(String query, Integer topK) {
        ObjectNode args = mapper.createObjectNode();
        args.put("query", query != null ? query : "");
        if (topK != null && topK > 0) args.put("top_k", topK);
        return callTool("rag_search", args, "sdk-rag");
    }

    // ── Sessions ────────────────────────────────────────────────────────────

    public List<ObjectNode> listSessions() {
        List<ObjectNode> out = new ArrayList<>();
        try {
            for (ChatHistory.ConversationSummary s : ChatHistory.listConversations()) {
                ObjectNode n = mapper.createObjectNode();
                n.put("sessionId", s.sessionId());
                if (s.title() != null) n.put("title", s.title());
                if (s.started() != null) n.put("started", s.started());
                if (s.agent() != null) n.put("agent", s.agent());
                n.put("lastModified", s.lastModified());
                out.add(n);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public ObjectNode getSession(String sessionId) {
        ChatHistory history = new ChatHistory(sessionId);
        ObjectNode out = mapper.createObjectNode();
        out.put("sessionId", sessionId);
        String title = history.readSessionTitle();
        if (title != null) out.put("title", title);
        ArrayNode turns = out.putArray("turns");
        try {
            for (ChatHistory.Turn t : history.readTurns()) {
                ObjectNode tn = turns.addObject();
                tn.put("role", t.role() != null ? t.role() : "");
                tn.put("content", t.content() != null ? t.content() : "");
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public boolean deleteSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()
                || sessionId.contains("/") || sessionId.contains("\\") || sessionId.contains("..")) {
            return false;
        }
        llmBackend.clearSession(sessionId);
        try {
            Path convDir = KompileHome.homeDirectory().toPath().resolve("conversations");
            boolean deletedTxt = Files.deleteIfExists(convDir.resolve(sessionId + ".txt"));
            boolean deletedJsonl = Files.deleteIfExists(convDir.resolve(sessionId + ".jsonl"));
            return deletedTxt || deletedJsonl;
        } catch (Exception e) {
            return false;
        }
    }

    // ── Guardrails ──────────────────────────────────────────────────────────

    public GuardrailPolicy getGuardrails() {
        return globalGuardrails;
    }

    public GuardrailPolicy setGuardrails(GuardrailPolicy policy) {
        if (policy != null) {
            this.globalGuardrails = policy;
        }
        return this.globalGuardrails;
    }

    // ── Evals / Scorers ─────────────────────────────────────────────────────

    public EvalScoreResult scoreEval(EvalScoreRequest req) {
        if (req == null || req.scorer() == null || req.scorer().isBlank()) {
            throw new IllegalArgumentException("scorer is required");
        }
        String scorer = req.scorer().trim().toLowerCase(Locale.ROOT);
        String out = req.output() == null ? "" : req.output();
        String expected = req.expected() == null ? "" : req.expected();

        return switch (scorer) {
            case "exact" -> {
                boolean pass = out.trim().equals(expected.trim());
                yield new EvalScoreResult("exact", pass ? 1.0 : 0.0, pass,
                        pass ? "Exact match" : "Expected '" + expected + "' but got '" + out + "'");
            }
            case "contains" -> {
                boolean pass = out.contains(expected);
                yield new EvalScoreResult("contains", pass ? 1.0 : 0.0, pass,
                        pass ? "Output contains expected substring" : "Missing substring: " + expected);
            }
            case "not_contains" -> {
                boolean pass = !out.contains(expected);
                yield new EvalScoreResult("not_contains", pass ? 1.0 : 0.0, pass,
                        pass ? "Output excludes forbidden substring" : "Found forbidden substring: " + expected);
            }
            case "regex" -> {
                boolean pass = Pattern.compile(expected, Pattern.DOTALL).matcher(out).find();
                yield new EvalScoreResult("regex", pass ? 1.0 : 0.0, pass,
                        pass ? "Matched regex" : "Did not match regex: " + expected);
            }
            case "json_schema" -> {
                JsonNode parsed = HarnessJsonSchemaValidator.extractJson(mapper, out);
                List<String> errs = parsed == null
                        ? List.of("Output is not valid JSON")
                        : HarnessJsonSchemaValidator.validate(req.schema(), parsed);
                boolean pass = errs.isEmpty();
                yield new EvalScoreResult("json_schema", pass ? 1.0 : 0.0, pass,
                        pass ? "Valid JSON matching schema" : String.join("; ", errs));
            }
            case "llm_judge" -> {
                String rubric = req.rubric() != null && !req.rubric().isBlank()
                        ? req.rubric() : "Evaluate whether the output accurately satisfies the input.";
                String judgePrompt = "Input:\n" + (req.input() != null ? req.input() : "")
                        + "\n\nOutput:\n" + out
                        + (expected.isBlank() ? "" : "\n\nExpected:\n" + expected)
                        + "\n\nRubric:\n" + rubric
                        + "\n\nReturn ONLY JSON: {\"score\": <0.0-1.0>, \"passed\": <boolean>, \"reason\": \"...\"}";
                HarnessLlmBackend.TurnResult tr = llmBackend.executeTurn(
                        new HarnessLlmBackend.TurnRequest(
                                "eval-judge-" + UUID.randomUUID().toString().substring(0, 8),
                                judgePrompt,
                                "You are a strict evaluation judge. Respond ONLY with valid JSON.",
                                null, null,
                                req.provider(), req.model(), null, List.of(), new AtomicBoolean(false)),
                        new HarnessLlmBackend.StreamCallbacks() {});
                JsonNode parsed = HarnessJsonSchemaValidator.extractJson(mapper, tr.text());
                if (parsed == null || !parsed.isObject()) {
                    yield new EvalScoreResult("llm_judge", 0.0, false,
                            "Judge did not return valid JSON: " + tr.text());
                }
                double score = parsed.path("score").asDouble(0.0);
                boolean passed = parsed.path("passed").asBoolean(score >= 0.5);
                String reason = parsed.path("reason").asText("");
                yield new EvalScoreResult("llm_judge", score, passed, reason);
            }
            default -> throw new IllegalArgumentException("Unknown scorer: " + scorer);
        };
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private ArrayNode buildToolDefs(
            List<String> allowedTools, Set<String> deniedTools, Map<String, HostToolSpec> hostTools) {
        ArrayNode defs = mapper.createArrayNode();
        boolean allowAll = allowedTools == null || allowedTools.isEmpty() || allowedTools.contains("*");
        Set<String> allowSet = allowAll ? Set.of() : Set.copyOf(allowedTools);
        Set<String> added = new LinkedHashSet<>();

        // Host tools always take precedence when explicitly attached
        for (HostToolSpec ht : hostTools.values()) {
            if (deniedTools.contains(ht.name())) continue;
            ObjectNode fn = defs.addObject();
            fn.put("name", ht.name());
            fn.put("description", ht.description() != null ? ht.description() : "");
            fn.set("input_schema", ht.inputSchema() != null ? ht.inputSchema() : defaultEmptySchema());
            added.add(ht.name());
        }

        if (toolRegistry != null) {
            AgentConfig coder = builtinAgentRegistry.get("coder");
            List<CliTool> builtins = coder != null ? toolRegistry.getToolsForAgent(coder) : List.of();
            for (CliTool t : builtins) {
                if (added.contains(t.id()) || deniedTools.contains(t.id())) continue;
                if (!allowAll && !allowSet.contains(t.id())) continue;
                ObjectNode fn = defs.addObject();
                fn.put("name", t.id());
                fn.put("description", t.description() != null ? t.description() : "");
                fn.set("input_schema", t.parameterSchema() != null ? t.parameterSchema() : defaultEmptySchema());
                added.add(t.id());
            }
        }
        return defs;
    }

    private ObjectNode defaultEmptySchema() {
        ObjectNode s = mapper.createObjectNode();
        s.put("type", "object");
        s.putObject("properties");
        return s;
    }

    private String buildSystemPrompt(AgentSpec agent, AgentRunRequest request) {
        StringBuilder sb = new StringBuilder();
        String base = firstNonBlank(request.instructions(), agent.instructions());
        if (base != null) {
            sb.append(base);
        }
        MemoryOptions memOpts = request.memory() != null ? request.memory() : agent.memory();
        if (memOpts != null && Boolean.TRUE.equals(memOpts.recall())) {
            try {
                JsonNode recalled = memoryRecall(
                        request.prompt(), memOpts.topK(), memOpts.includeHarnesses(), memOpts.includePeers());
                String memText = recalled.path("output").asText("");
                if (!memText.isBlank()) {
                    if (sb.length() > 0) sb.append("\n\n");
                    sb.append("<memory_context>\n").append(memText).append("\n</memory_context>");
                }
            } catch (Exception ignored) {
            }
        }
        if (request.outputSchema() != null && !request.outputSchema().isNull()) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append("You MUST respond with valid JSON conforming strictly to this JSON Schema:\n")
                    .append(request.outputSchema().toPrettyString());
        }
        return sb.toString();
    }

    private static String resolveSessionId(AgentRunRequest request, AgentSpec agent) {
        if (request.sessionId() != null && !request.sessionId().isBlank()) return request.sessionId().trim();
        if (request.threadId() != null && !request.threadId().isBlank()) return request.threadId().trim();
        if (request.memory() != null && request.memory().threadId() != null && !request.memory().threadId().isBlank()) {
            return request.memory().threadId().trim();
        }
        if (agent.memory() != null && agent.memory().threadId() != null && !agent.memory().threadId().isBlank()) {
            return agent.memory().threadId().trim();
        }
        return "sdk-" + UUID.randomUUID().toString().substring(0, 12);
    }

    private static GuardrailPolicy mergeGuardrails(GuardrailPolicy... policies) {
        String mode = "advisory";
        List<String> denied = new ArrayList<>();
        List<String> allowed = null;
        Integer maxSteps = null;
        Double maxCost = null;
        Long maxTokens = null;
        for (GuardrailPolicy p : policies) {
            if (p == null) continue;
            if (p.mode() != null && !p.mode().isBlank()) mode = p.mode();
            if (p.deniedTools() != null) denied.addAll(p.deniedTools());
            if (p.allowedTools() != null) allowed = p.allowedTools();
            if (p.maxSteps() != null) maxSteps = p.maxSteps();
            if (p.maxCostUsd() != null) maxCost = p.maxCostUsd();
            if (p.maxTokens() != null) maxTokens = p.maxTokens();
        }
        return new GuardrailPolicy(mode, List.copyOf(denied), allowed, maxSteps, maxCost, maxTokens);
    }

    private static UsageSummary buildUsage(
            boolean hasTokens, long inTok, long outTok, long cacheRead, long cacheCreate,
            boolean hasCost, double costUsd, long durationMs) {
        return new UsageSummary(
                hasTokens ? inTok : null,
                hasTokens ? outTok : null,
                cacheRead > 0 ? cacheRead : null,
                cacheCreate > 0 ? cacheCreate : null,
                hasCost ? costUsd : null,
                durationMs >= 0 ? durationMs : null);
    }

    private void finishCancelled(
            ActiveRun active, EventListener listener, String text,
            List<RecordedToolCall> calls, UsageSummary usage, int steps) {
        AgentRunResult res = new AgentRunResult(
                active.runId(), active.agentId(), active.sessionId(), "cancelled",
                text, null, "Cancelled", List.copyOf(calls), usage, steps);
        active.latestSnapshot = res;
        emit(active, listener, "cancelled", n -> n.setAll((ObjectNode) mapper.valueToTree(res)));
        active.completion.complete(res);
    }

    private void finishFailed(
            ActiveRun active, EventListener listener, String error, String text,
            List<RecordedToolCall> calls, UsageSummary usage, int steps) {
        AgentRunResult res = new AgentRunResult(
                active.runId(), active.agentId(), active.sessionId(), "failed",
                text, null, error, List.copyOf(calls), usage, steps);
        active.latestSnapshot = res;
        emit(active, listener, "error", n -> n.setAll((ObjectNode) mapper.valueToTree(res)));
        active.completion.complete(res);
    }

    private void emit(ActiveRun active, EventListener listener, String eventType,
                      java.util.function.Consumer<ObjectNode> filler) {
        if (listener == null) return;
        ObjectNode node = mapper.createObjectNode();
        node.put("seq", active.nextSeq());
        node.put("type", eventType);
        if (filler != null) filler.accept(node);
        try {
            listener.onEvent(eventType, node);
        } catch (Exception ignored) {
        }
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        if (b != null && !b.isBlank()) return b.trim();
        return null;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (ActiveRun run : runs.values()) {
            run.cancel();
        }
        executor.shutdownNow();
        try {
            llmBackend.close();
        } catch (Exception ignored) {
        }
        if (enforcerGuard != null) {
            try {
                enforcerGuard.close();
            } catch (Exception ignored) {
            }
        }
    }
}
