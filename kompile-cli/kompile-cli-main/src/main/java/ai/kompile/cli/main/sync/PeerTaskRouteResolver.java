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
import ai.kompile.cli.main.chat.harness.JudgeLlmEvaluator;
import ai.kompile.cli.main.chat.harness.eval.EvalCategory;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Shared dispatch bridge turning {@link PeerTaskScheduler} decisions into concrete Kompile
 * runtime arguments for:
 * <ul>
 *   <li>MCP &amp; in-chat task dispatch ({@code task}, {@code multi_task}, {@code quorum_task})</li>
 *   <li>Model discovery ({@code resolve_model action=schedule})</li>
 *   <li>Knowledge-graph crawls ({@code crawl_source}, {@code crawl_documents})</li>
 *   <li>Live harness auto-swaps ({@code ModelRouter})</li>
 * </ul>
 *
 * <p>Never overrides an explicitly specified model/provider unless the caller passes {@code "auto"}
 * or provides a {@code task_type} without pinning a model/provider.</p>
 */
public final class PeerTaskRouteResolver {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @FunctionalInterface
    public interface SchedulerDelegate {
        PeerTaskScheduler.ScheduleDecision schedule(Path workDir, PeerTaskScheduler.ScheduleRequest request);
    }

    private static volatile SchedulerDelegate delegateOverride;

    private PeerTaskRouteResolver() { }

    /** Deterministic test seam — installs a custom scheduler delegate (pass {@code null} to reset). */
    public static void setDelegateOverride(SchedulerDelegate delegate) {
        delegateOverride = delegate;
    }

    public record ResolvedRoute(
            EvalCategory category,
            String peer,
            String provider,        // Kompile DirectLlmClient provider (e.g. kompile-peer, kompile-local, anthropic)
            String model,           // Kompile DirectLlmClient model (e.g. gpu-box/qwen3-coder-32b or claude-opus-4-6)
            String crawlProvider,   // Crawl graphExtraction.llmProvider (e.g. chat:kompile-peer, kompile-local, chat:anthropic)
            String crawlModel,      // Crawl graphExtraction.modelName
            String dispatchTarget,
            double compositeScore,
            double qualityScore,
            double availabilityScore,
            String evidenceSource,
            String reason,
            PeerTaskScheduler.CandidateScore candidate,
            PeerTaskScheduler.ScheduleDecision decision
    ) {
        public Map<String, Object> toMetadataMap() {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("scheduledBy", "peer-task-scheduler");
            meta.put("scheduledCategory", category.id());
            meta.put("scheduledPeer", peer);
            meta.put("scheduledProvider", provider);
            meta.put("scheduledModel", model);
            meta.put("scheduledDispatchTarget", dispatchTarget);
            meta.put("scheduledCompositeScore", compositeScore);
            meta.put("scheduledQualityScore", qualityScore);
            meta.put("scheduledAvailabilityScore", availabilityScore);
            meta.put("scheduledEvidenceSource", evidenceSource);
            meta.put("scheduledReason", reason);
            return meta;
        }

        public ObjectNode toTaskArgumentsJson(ObjectMapper mapper) {
            ObjectNode n = mapper.createObjectNode();
            n.put("agent", "kompile");
            if (provider != null && !provider.isBlank()) n.put("provider", provider);
            n.put("model", model);
            return n;
        }

        public ObjectNode toCrawlArgumentsJson(ObjectMapper mapper) {
            ObjectNode n = mapper.createObjectNode();
            if (crawlProvider != null && !crawlProvider.isBlank()) n.put("provider", crawlProvider);
            n.put("model", crawlModel);
            return n;
        }
    }

    /** Returns true when a model/provider selector explicitly requests automatic scheduling. */
    public static boolean isAutoToken(String value) {
        if (value == null) return false;
        String norm = value.trim().toLowerCase(Locale.ROOT);
        return "auto".equals(norm) || "best".equals(norm) || "peer:auto".equals(norm);
    }

    /**
     * Resolves whether a task dispatch should use {@link PeerTaskScheduler}, and if so computes the
     * optimal {@link ResolvedRoute}. Returns {@link Optional#empty()} when explicit model/provider
     * overrides are already supplied (and not {@code "auto"}), or when no eligible candidate exists.
     */
    public static Optional<ResolvedRoute> resolveForTask(
            Path workDir,
            String taskType,
            String explicitModel,
            String explicitProvider,
            String roleOrAgent,
            String descriptionAndPrompt,
            boolean localOnly,
            Long minFreeVramMb,
            Double minQualityScore) {

        boolean modelAuto = isAutoToken(explicitModel);
        boolean providerAuto = isAutoToken(explicitProvider);
        boolean hasExplicitTaskType = taskType != null && !taskType.isBlank();
        boolean hasConcreteModel = explicitModel != null && !explicitModel.isBlank() && !modelAuto;
        boolean hasConcreteProvider = explicitProvider != null && !explicitProvider.isBlank() && !providerAuto;

        if (!hasExplicitTaskType && !modelAuto && !providerAuto) {
            return Optional.empty();
        }
        if (hasConcreteModel && hasConcreteProvider) {
            return Optional.empty();
        }

        String effectiveTaskType = hasExplicitTaskType
                ? taskType.trim()
                : inferTaskType(roleOrAgent, descriptionAndPrompt);

        PeerTaskScheduler.ScheduleRequest req = new PeerTaskScheduler.ScheduleRequest(
                effectiveTaskType,
                localOnly,
                hasConcreteModel ? explicitModel.trim() : null,
                hasConcreteProvider ? explicitProvider.trim() : null,
                List.of(),
                List.of(),
                minQualityScore,
                minFreeVramMb,
                null,
                null,
                null,
                null,
                null,
                10);

        PeerTaskScheduler.ScheduleDecision decision = invokeScheduler(workDir, req);
        if (decision == null || decision.recommended() == null) {
            return Optional.empty();
        }
        return Optional.of(toResolvedRoute(decision.category(), decision.recommended(), decision));
    }

    /**
     * Resolves up to {@code count} ranked routes for a quorum or multi-voter dispatch on a task type.
     */
    public static List<ResolvedRoute> resolveTopRoutesForTask(
            Path workDir,
            String taskType,
            String explicitModel,
            String explicitProvider,
            String roleOrAgent,
            String descriptionAndPrompt,
            boolean localOnly,
            int count) {

        boolean modelAuto = isAutoToken(explicitModel);
        boolean providerAuto = isAutoToken(explicitProvider);
        boolean hasExplicitTaskType = taskType != null && !taskType.isBlank();
        boolean hasConcreteModel = explicitModel != null && !explicitModel.isBlank() && !modelAuto;
        boolean hasConcreteProvider = explicitProvider != null && !explicitProvider.isBlank() && !providerAuto;

        if (!hasExplicitTaskType && !modelAuto && !providerAuto) {
            return List.of();
        }
        if (hasConcreteModel && hasConcreteProvider) {
            return List.of();
        }

        String effectiveTaskType = hasExplicitTaskType
                ? taskType.trim()
                : inferTaskType(roleOrAgent, descriptionAndPrompt);

        PeerTaskScheduler.ScheduleRequest req = new PeerTaskScheduler.ScheduleRequest(
                effectiveTaskType,
                localOnly,
                hasConcreteModel ? explicitModel.trim() : null,
                hasConcreteProvider ? explicitProvider.trim() : null,
                List.of(),
                List.of(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Math.max(1, count));

        PeerTaskScheduler.ScheduleDecision decision = invokeScheduler(workDir, req);
        if (decision == null || decision.rankedCandidates().isEmpty()) {
            return List.of();
        }
        List<ResolvedRoute> out = new ArrayList<>();
        for (PeerTaskScheduler.CandidateScore cand : decision.rankedCandidates()) {
            out.add(toResolvedRoute(decision.category(), cand, decision));
            if (out.size() >= count) {
                break;
            }
        }
        return out;
    }

    /**
     * Resolves a crawl's extraction model/provider via {@link PeerTaskScheduler} when {@code taskType}
     * is supplied (or {@code model}/{@code provider} is {@code "auto"}).
     */
    public static Optional<ResolvedRoute> resolveForCrawl(
            Path workDir,
            JsonNode params,
            String explicitProvider,
            String explicitModel) {

        String explicitTaskType = firstNonBlank(
                optText(params, "taskType"),
                optText(params, "task_type"),
                optText(params, "evalCategory"));
        boolean localOnly = params != null && (params.path("localOnly").asBoolean(false)
                || params.path("local_only").asBoolean(false));
        boolean autoRequested = isAutoToken(explicitModel) || isAutoToken(explicitProvider)
                || (params != null && params.path("autoSchedule").asBoolean(false));

        if (explicitTaskType == null && !autoRequested) {
            return Optional.empty();
        }
        boolean hasConcreteModel = explicitModel != null && !explicitModel.isBlank() && !isAutoToken(explicitModel);
        boolean hasConcreteProvider = explicitProvider != null && !explicitProvider.isBlank() && !isAutoToken(explicitProvider);
        if (hasConcreteModel && hasConcreteProvider) {
            return Optional.empty();
        }

        String category = explicitTaskType != null ? explicitTaskType : inferCrawlTaskType(params);
        Long minVram = params != null && params.hasNonNull("minFreeVramMb") && params.get("minFreeVramMb").isNumber()
                ? params.get("minFreeVramMb").asLong() : null;
        Double minScore = params != null && params.hasNonNull("minQualityScore") && params.get("minQualityScore").isNumber()
                ? params.get("minQualityScore").asDouble() : null;

        return resolveForTask(workDir, category, explicitModel, explicitProvider,
                "crawl", "", localOnly, minVram, minScore);
    }

    /** Direct scheduling helper for {@code resolve_model action=schedule}. */
    public static PeerTaskScheduler.ScheduleDecision scheduleDirect(
            Path workDir, PeerTaskScheduler.ScheduleRequest request) {
        return invokeScheduler(workDir, request);
    }

    /** Converts a {@link PeerTaskScheduler.CandidateScore} into concrete Kompile task &amp; crawl routes. */
    public static ResolvedRoute toResolvedRoute(
            EvalCategory category,
            PeerTaskScheduler.CandidateScore cand,
            PeerTaskScheduler.ScheduleDecision decision) {

        String peer = cand.peer() == null || cand.peer().isBlank() ? "local" : cand.peer().trim();
        String rawModel = cand.model() == null ? "" : cand.model().trim();
        String rawProvider = cand.provider() == null ? "" : cand.provider().trim();

        String taskProvider;
        String taskModel;
        String crawlProvider;
        String crawlModel;

        if (cand.localModel() && !"local".equalsIgnoreCase(peer)) {
            // Remote local model hosted on a paired mTLS peer: DirectLlmClient uses provider="kompile-peer",
            // model="<peer>/<modelId>".
            taskProvider = "kompile-peer";
            taskModel = rawModel.startsWith(peer + "/") ? rawModel : peer + "/" + rawModel;
            crawlProvider = "chat:kompile-peer";
            crawlModel = taskModel;
        } else if (cand.localModel()) {
            // Local model on this host
            taskProvider = rawProvider.isEmpty() || "kompile-serving".equalsIgnoreCase(rawProvider)
                    ? "kompile-local" : rawProvider;
            taskModel = rawModel;
            crawlProvider = "kompile-local".equalsIgnoreCase(taskProvider)
                    ? "kompile-local" : "chat:" + taskProvider;
            crawlModel = rawModel;
        } else if (!"local".equalsIgnoreCase(peer) && !rawProvider.isEmpty()) {
            // Remote/subscription provider hosted on a paired mTLS peer: route through kompile-peer
            // as "<peer>/<provider>/<model>" so execution runs on that peer with its credentials.
            taskProvider = "kompile-peer";
            if (rawModel.startsWith(peer + "/")) {
                taskModel = rawModel;
            } else if (rawModel.startsWith(rawProvider + "/") || rawModel.startsWith(rawProvider + ":")) {
                taskModel = peer + "/" + rawModel;
            } else {
                taskModel = peer + "/" + rawProvider + "/" + rawModel;
            }
            crawlProvider = "chat:kompile-peer";
            crawlModel = taskModel;
        } else {
            // Direct remote / cloud chat provider (anthropic, openai, gemini, zai, openrouter, ...)
            taskProvider = rawProvider;
            taskModel = rawModel;
            crawlProvider = rawProvider.isEmpty() ? "chat" : "chat:" + rawProvider;
            crawlModel = rawModel;
        }

        return new ResolvedRoute(
                category, peer, taskProvider, taskModel, crawlProvider, crawlModel,
                cand.dispatchTarget(), cand.compositeScore(), cand.qualityScore(),
                cand.availabilityScore(), cand.evidenceSource(), cand.reason(), cand, decision);
    }

    /** Infers canonical eval category for a crawl request based on its sources/documents/codeProjects. */
    public static String inferCrawlTaskType(JsonNode params) {
        if (params == null) {
            return EvalCategory.GROUNDING.id();
        }
        if (params.path("codeProjects").isArray() && !params.path("codeProjects").isEmpty()) {
            return EvalCategory.CODING.id();
        }
        String path = optText(params, "path");
        if (path != null) {
            String lower = path.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".java") || lower.endsWith(".ts") || lower.endsWith(".py")
                    || lower.endsWith(".cpp") || lower.endsWith(".cu") || lower.endsWith(".rs")
                    || lower.endsWith(".go") || lower.endsWith(".kt")) {
                return EvalCategory.CODING.id();
            }
            if (lower.endsWith(".xlsx") || lower.endsWith(".xls") || lower.endsWith(".csv")
                    || lower.endsWith(".pdf") || lower.endsWith(".docx")) {
                return EvalCategory.STRUCTURED_DATA.id();
            }
        }
        JsonNode docs = params.path("documents");
        if (docs.isArray() && !docs.isEmpty()) {
            for (JsonNode d : docs) {
                String dp = d.path("path").asText("").toLowerCase(Locale.ROOT);
                if (dp.endsWith(".xlsx") || dp.endsWith(".csv") || dp.endsWith(".pdf")) {
                    return EvalCategory.STRUCTURED_DATA.id();
                }
            }
        }
        return EvalCategory.GROUNDING.id();
    }

    private static String inferTaskType(String roleOrAgent, String descriptionAndPrompt) {
        if (roleOrAgent != null && !roleOrAgent.isBlank()) {
            Optional<EvalCategory> direct = EvalCategory.fromIdOrAlias(roleOrAgent);
            if (direct.isPresent()) {
                return direct.get().id();
            }
        }
        String detected = JudgeLlmEvaluator.detectTaskType(roleOrAgent, descriptionAndPrompt);
        return EvalCategory.resolve(detected).id();
    }

    private static PeerTaskScheduler.ScheduleDecision invokeScheduler(
            Path workDir, PeerTaskScheduler.ScheduleRequest request) {
        SchedulerDelegate override = delegateOverride;
        if (override != null) {
            return override.schedule(workDir, request);
        }
        Path home = KompileHome.homeDirectory().toPath();
        Path wd = workDir == null ? Path.of(System.getProperty("user.dir", ".")) : workDir.toAbsolutePath().normalize();
        CoordinationStateManager coord = new CoordinationStateManager(wd, "peer-route-resolver", MAPPER);
        try {
            return PeerTaskScheduler.schedule(home, wd, coord, request);
        } finally {
            try {
                coord.shutdown();
            } catch (Exception ignored) { }
        }
    }

    private static String optText(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return null;
        String v = node.get(field).asText("").trim();
        return v.isEmpty() ? null : v;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }
}
