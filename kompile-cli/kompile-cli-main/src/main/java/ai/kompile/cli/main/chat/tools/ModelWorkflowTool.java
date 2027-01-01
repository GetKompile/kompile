/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.models.ModelWorkflowService;
import ai.kompile.cli.main.models.PostTrainDatasetService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * MCP and CLI chat tool for launching, monitoring, cancelling, and registering models from
 * local model workflows (fine-tuning/SFT/PEFT, abliteration, RL/preference alignment,
 * distillation, PEFT create/merge, graph optimization/quantization, continued pretraining,
 * and evaluation) into Kompile's local model catalog.
 */
public final class ModelWorkflowTool implements CliTool {

    private static final Set<String> ACTIONS = Set.of(
            "catalog", "run", "run_pipeline", "list_jobs", "status", "logs", "cancel",
            "register_model", "list_datasets", "inspect_dataset", "curate_dataset", "compare_jobs",
            "list_environments", "save_environment", "delete_environment", "test_environment", "get_trajectories");
    private static final Set<String> MUTATING_ACTIONS = Set.of(
            "run", "run_pipeline", "cancel", "register_model", "curate_dataset",
            "save_environment", "delete_environment");

    private final ObjectMapper mapper;

    public ModelWorkflowTool(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String id() {
        return "model_workflow";
    }

    @Override
    public String description() {
        return "Run and manage local model adaptation & evaluation workflows (finetune/SFT/PEFT, "
                + "abliterate, align DPO/ORPO/GRPO/KTO/SimPO/PPO, distill, lastkv N->1L KV retrofit/distill/OPD-RL, "
                + "lastkv-merge nullspace specialist merge, vlm-finetune, asr-finetune, tts-finetune, "
                + "peft-create, peft-merge, optimize/quantize, pretrain, evaluate) across JSONL/Parquet/WebDataset/CSV/TSV/Memmap/HF "
                + "datasets and save resulting models into the local model catalog. "
                + "Actions: catalog, run, run_pipeline, list_jobs, status, logs, cancel, register_model.";
    }

    @Override
    public String compactHint() {
        return "action=catalog|run|list_jobs|status|logs|cancel|register_model";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ArrayNode actions = props.putObject("action").put("type", "string")
                .put("description", "Workflow tool action.")
                .putArray("enum");
        ACTIONS.stream().sorted().forEach(actions::add);

        props.putObject("workflowType").put("type", "string")
                .put("description", "run: finetune | abliterate | align | distill | lastkv | lastkv-merge | vlm-finetune | asr-finetune | tts-finetune | peft-create | peft-merge | optimize | pretrain | evaluate.");
        props.putObject("baseModelId").put("type", "string")
                .put("description", "run/register_model: base model id from local catalog or path to .sdz/.fb/.gguf.");
        props.putObject("outputModelId").put("type", "string")
                .put("description", "run/register_model: target model id in local catalog (auto-generated when omitted).");
        props.putObject("sourcePath").put("type", "string")
                .put("description", "register_model: local file or directory path of the artifact to save into the catalog.");
        props.putObject("teacherModelId").put("type", "string")
                .put("description", "run (distill / lastkv-merge): teacher model or primary specialist model id/path.");
        props.putObject("rewardModelId").put("type", "string")
                .put("description", "run (align / lastkv-merge): optional reward model or secondary specialist model id/path.");
        props.putObject("datasetPath").put("type", "string")
                .put("description", "run: path to JSONL/JSON/Parquet/WebDataset(.tar/.tar.gz)/CSV/TSV/Memmap(.bin)/text dataset, directory (LibriSpeech/LJSpeech), or hf://dataset[:config[:split]].");
        props.putObject("fromSessions").put("type", "string")
                .put("description", "run (finetune): export Kompile chat sessions ('all' or sessionId) as dataset.");
        props.putObject("peftType").put("type", "string")
                .put("description", "run: FULL | LORA | QLORA | DORA | ADALORA | DYLORA | IA3 | PROMPT_TUNING | PREFIX_TUNING.");
        props.putObject("loraRank").put("type", "integer");
        props.putObject("loraAlpha").put("type", "number");
        props.putObject("mergeAdapter").put("type", "boolean").put("default", true);
        props.putObject("adapterOnly").put("type", "boolean").put("default", false);
        props.putObject("epochs").put("type", "integer");
        props.putObject("batchSize").put("type", "integer");
        props.putObject("learningRate").put("type", "number");
        props.putObject("optimizer").put("type", "string")
                .put("description", "run (finetune/align/distill/pretrain): adam | sgd | nadam | rmsprop.");
        props.putObject("maxSeqLength").put("type", "integer")
                .put("description", "run: maximum token sequence length for training/abliteration/evaluation.");
        props.putObject("maxTokensPerBatch").put("type", "integer")
                .put("description", "run (finetune/align/distill/pretrain): token budget cap per batch across bucketed sequences (0 = auto batchSize * maxSeqLength).");
        props.putObject("dspEnabled").put("type", "boolean").put("default", true)
                .put("description", "run: enable DynamicShapePlan (DSP) native execution during training (default: true).");
        props.putObject("dspExecutionMode").put("type", "string")
                .put("description", "run: DSP GraphExecutionMode (AUTO | SLOT_BY_SLOT | CUDA_GRAPHS | TRITON | VULKAN | METAL | ONEDNN | PORTABLE_REPLAY).");
        props.putObject("bucketStrategy").put("type", "string")
                .put("description", "run: sequence bucketing strategy for DSP plan reuse across batches (BUCKETED | FIXED | DYNAMIC).");
        props.putObject("seqBucketSize").put("type", "integer")
                .put("description", "run: token stride for BUCKETED sequence bucketing (default: 64).");
        props.putObject("dspPlanManagement").put("type", "string")
                .put("description", "run: DSP plan lifecycle policy across batch shapes (BUCKET_GROUPED | STRICT_SINGLE_PLAN | AUTO).");
        props.putObject("maxCachedPlans").put("type", "integer")
                .put("description", "run: max cached DSP shape plans before resetting on shape switch (default: 3).");
        props.putObject("abliterationMethod").put("type", "string")
                .put("description", "run (abliterate): PROJECTED | DIFF_IN_MEANS | PCA.");
        props.putObject("layerSelection").put("type", "string")
                .put("description", "run (abliterate): BEST_SINGLE | TOP_K | ALL_LAYERS.");
        props.putObject("topK").put("type", "integer")
                .put("description", "run (abliterate): number of top layers when layerSelection=TOP_K.");
        props.putObject("ablationStrength").put("type", "number");
        props.putObject("winsorize").put("type", "boolean")
                .put("description", "run (abliterate): clip outlier activations before refusal-direction calculation.");
        props.putObject("harmfulPromptsFile").put("type", "string");
        props.putObject("harmlessPromptsFile").put("type", "string");
        ObjectNode harmfulArr = props.putObject("harmfulPrompts").put("type", "array")
                .put("description", "run (abliterate): inline list of harmful prompts (optional; defaults to built-in set).");
        harmfulArr.putObject("items").put("type", "string");
        ObjectNode harmlessArr = props.putObject("harmlessPrompts").put("type", "array")
                .put("description", "run (abliterate): inline list of harmless prompts (optional; defaults to built-in set).");
        harmlessArr.putObject("items").put("type", "string");
        props.putObject("maxPrompts").put("type", "integer");
        props.putObject("alignmentAlgorithm").put("type", "string")
                .put("description", "run (align): DPO | ORPO | KTO | SIMPO | GRPO | DRGRPO | DAPO | GSPO | PPO.");
        props.putObject("alignmentBeta").put("type", "number");
        props.putObject("distillationTemperature").put("type", "number");
        props.putObject("distillationAlpha").put("type", "number");
        props.putObject("optimizationProfile").put("type", "string")
                .put("description", "run (optimize): DEFAULT | INFERENCE | QUANTIZATION | AGGRESSIVE.");
        props.putObject("optimizationDtype").put("type", "string")
                .put("description", "run (optimize): fp32 | fp16 | bf16.");
        props.putObject("evalBenchmark").put("type", "string")
                .put("description", "run (evaluate): perplexity | mmlu | gsm8k | arc | hellaswag | truthfulqa | winogrande | custom.");
        props.putObject("evalLimit").put("type", "integer");
        props.putObject("saveFormat").put("type", "string")
                .put("description", "run: output artifact format (sdz | fb). Default: sdz.");
        props.putObject("saveToCatalog").put("type", "boolean").put("default", true);
        ObjectNode tagsArr = props.putObject("tags").put("type", "array")
                .put("description", "run/register_model: optional catalog tags.");
        tagsArr.putObject("items").put("type", "string");
        props.putObject("heapSize").put("type", "string")
                .put("description", "run: worker JVM heap size override (e.g. '8g', '16g').");
        props.putObject("placement").put("type", "string")
                .put("description", "run: compute placement override (e.g. 'gpu', 'cpu', 'gpu:0').");
        props.putObject("javaExecutable").put("type", "string")
                .put("description", "run: optional Java binary path override for the worker subprocess.");
        props.putObject("environment").put("type", "object")
                .put("description", "run: optional environment variable overrides for the worker subprocess (e.g. CUDA_VISIBLE_DEVICES).");
        props.putObject("viaStaging").put("type", "boolean").put("default", false);
        props.putObject("wait").put("type", "boolean").put("default", false);
        props.putObject("dryRun").put("type", "boolean").put("default", false);
        props.putObject("jobId").put("type", "string")
                .put("description", "status/logs/cancel: workflow job id.");
        props.putObject("status").put("type", "string")
                .put("description", "list_jobs: all | running | completed | failed | cancelled.");
        props.putObject("postTrainOptions").put("type", "object")
                .put("description", "run: post-training config (chatTemplate, maskPromptTokens, lrSchedule, warmupRatio, gradientAccumulationSteps, maxGradNorm, weightDecay, valSplitRatio, alignmentVariant, simpoGamma, orpoLambda, klPenalty, clipEpsilon, clipEpsilonHigh, groupSize, maxNewTokens, temperature, verifierType, verifierPattern, verifierCommand, compareBaseModelId).");
        props.putObject("pipeline").put("type", "object")
                .put("description", "run_pipeline: multi-stage recipe spec ({name, baseModelId, stages:[...]}).");
        props.putObject("chatTemplate").put("type", "string")
                .put("description", "inspect_dataset/curate_dataset: AUTO | CHATML | QWEN | LLAMA3 | MISTRAL | ALPACA | RAW.");
        props.putObject("datasetName").put("type", "string")
                .put("description", "curate_dataset: target curated dataset name.");
        ObjectNode cmpIds = props.putObject("jobIds").put("type", "array")
                .put("description", "compare_jobs: list of job IDs to compare side-by-side.");
        cmpIds.putObject("items").put("type", "string");
        props.putObject("envId").put("type", "string")
                .put("description", "delete_environment/test_environment/run: managed RL environment id or preset id.");
        props.putObject("envSpec").put("type", "object")
                .put("description", "save_environment/test_environment: RL environment JSON spec ({id, name, envType, maxTurns, httpUrl, mcpUrl, mcpCommand, verifyCommand, rubric:[...]}).");
        props.putObject("tail").put("type", "integer").put("default", 100);
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() {
        return "model_workflow";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.WRITE;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) {
            return ToolResult.error("Unknown model_workflow action: " + action
                    + ". Expected one of: " + String.join(", ", ACTIONS.stream().sorted().toList()) + ".");
        }
        if (MUTATING_ACTIONS.contains(action)) {
            context.checkPermission(permissionKey(), "Run or modify local model workflow (" + action + ")");
        }
        Path home = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        Path installRoot = KompileHome.installDirectory().toPath().toAbsolutePath().normalize();
        try {
            ObjectNode result = switch (action) {
                case "catalog" -> ModelWorkflowService.catalog(home, installRoot);
                case "list_jobs" -> ModelWorkflowService.listJobs(home, optionalText(params, "status"));
                case "status", "logs" -> ModelWorkflowService.getJob(
                        home,
                        requiredText(params, "jobId"),
                        params.path("tail").asInt("logs".equals(action) ? 200 : 40));
                case "cancel" -> ModelWorkflowService.cancelJob(home, requiredText(params, "jobId"));
                case "register_model" -> ModelWorkflowService.registerModel(
                        home,
                        installRoot,
                        requiredText(params, "outputModelId"),
                        Path.of(requiredText(params, "sourcePath")),
                        optionalText(params, "baseModelId"),
                        optionalText(params, "workflowType"),
                        params.path("adapterOnly").asBoolean(false),
                        readStringList(params.path("tags")));
                case "run" -> ModelWorkflowService.startWorkflow(home, installRoot, toRequest(params), null);
                case "run_pipeline" -> ModelWorkflowService.startPipeline(home, installRoot,
                        params.has("pipeline") ? params.get("pipeline") : params);
                case "list_datasets" -> PostTrainDatasetService.listDatasets(home);
                case "inspect_dataset" -> PostTrainDatasetService.inspectDataset(
                        home, requiredText(params, "datasetPath"), optionalText(params, "chatTemplate"),
                        params.path("evalLimit").asInt(5));
                case "curate_dataset" -> PostTrainDatasetService.curateDataset(home, new PostTrainDatasetService.CurateRequest(
                        requiredText(params, "datasetName"),
                        optionalText(params, "datasetPath"),
                        optionalText(params, "fromSessions"),
                        optionalText(params, "chatTemplate"),
                        params.has("deduplicate") ? params.get("deduplicate").asBoolean() : Boolean.TRUE,
                        Boolean.TRUE, Boolean.TRUE, Boolean.TRUE, null, null,
                        optionalDouble(params, "valSplitRatio"), 42L, readStringList(params.path("tags"))));
                case "compare_jobs" -> ModelWorkflowService.compareJobs(home, readStringList(params.path("jobIds")));
                case "list_environments" -> ModelWorkflowService.listEnvironments(home);
                case "save_environment" -> ModelWorkflowService.saveEnvironment(home,
                        params.has("envSpec") ? params.get("envSpec") : params);
                case "delete_environment" -> ModelWorkflowService.deleteEnvironment(home, requiredText(params, "envId"));
                case "test_environment" -> ModelWorkflowService.testEnvironment(home,
                        params.has("envSpec") ? params.get("envSpec") : params);
                case "get_trajectories" -> ModelWorkflowService.getJobTrajectories(home, requiredText(params, "jobId"));
                default -> throw new IllegalStateException("Unhandled action: " + action);
            };
            return ToolResult.success("model_workflow " + action,
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result),
                    Map.of("action", action));
        } catch (Exception e) {
            return ToolResult.error("model_workflow " + action + " failed: " + e.getMessage());
        }
    }

    private static ModelWorkflowService.WorkflowRequest toRequest(JsonNode p) {
        boolean adapterOnly = p.path("adapterOnly").asBoolean(false);
        boolean merge = !adapterOnly && p.path("mergeAdapter").asBoolean(true);
        Map<String, Object> ptOpts = readObjectMap(p.path("postTrainOptions"));
        Map<String, Object> mergedPtOpts = ptOpts != null ? new java.util.LinkedHashMap<>(ptOpts) : new java.util.LinkedHashMap<>();
        Integer maxTok = optionalInt(p, "maxTokensPerBatch");
        if (maxTok == null) maxTok = optionalInt(p, "maxTokens");
        if (maxTok != null) mergedPtOpts.putIfAbsent("maxTokensPerBatch", maxTok);
        if (p.has("dspEnabled") && !p.path("dspEnabled").isNull()) mergedPtOpts.putIfAbsent("dspEnabled", p.path("dspEnabled").asBoolean());
        String dspMode = optionalText(p, "dspExecutionMode");
        if (dspMode != null) mergedPtOpts.putIfAbsent("dspExecutionMode", dspMode);
        String bucketStrat = optionalText(p, "bucketStrategy");
        if (bucketStrat != null) mergedPtOpts.putIfAbsent("bucketStrategy", bucketStrat);
        Integer bucketSize = optionalInt(p, "seqBucketSize");
        if (bucketSize != null) mergedPtOpts.putIfAbsent("seqBucketSize", bucketSize);
        String planMgmt = optionalText(p, "dspPlanManagement");
        if (planMgmt != null) mergedPtOpts.putIfAbsent("dspPlanManagement", planMgmt);
        Integer maxCached = optionalInt(p, "maxCachedPlans");
        if (maxCached != null) mergedPtOpts.putIfAbsent("maxCachedPlans", maxCached);
        return new ModelWorkflowService.WorkflowRequest(
                requiredText(p, "workflowType"),
                requiredText(p, "baseModelId"),
                optionalText(p, "outputModelId"),
                optionalText(p, "teacherModelId"),
                optionalText(p, "rewardModelId"),
                optionalText(p, "datasetPath"),
                optionalText(p, "fromSessions"),
                optionalText(p, "peftType"),
                optionalInt(p, "loraRank"),
                optionalDouble(p, "loraAlpha"),
                merge,
                optionalInt(p, "epochs"),
                optionalInt(p, "batchSize"),
                optionalDouble(p, "learningRate"),
                optionalText(p, "optimizer"),
                optionalInt(p, "maxSeqLength"),
                optionalText(p, "abliterationMethod"),
                optionalText(p, "layerSelection"),
                optionalInt(p, "topK"),
                optionalDouble(p, "ablationStrength"),
                p.has("winsorize") ? p.path("winsorize").asBoolean() : null,
                optionalText(p, "harmfulPromptsFile"),
                optionalText(p, "harmlessPromptsFile"),
                readStringList(p.path("harmfulPrompts")),
                readStringList(p.path("harmlessPrompts")),
                optionalInt(p, "maxPrompts"),
                optionalText(p, "alignmentAlgorithm"),
                optionalDouble(p, "alignmentBeta"),
                optionalDouble(p, "distillationTemperature"),
                optionalDouble(p, "distillationAlpha"),
                optionalText(p, "optimizationProfile"),
                optionalText(p, "optimizationDtype"),
                optionalText(p, "evalBenchmark"),
                optionalInt(p, "evalLimit"),
                optionalText(p, "saveFormat"),
                p.path("saveToCatalog").asBoolean(true),
                p.path("viaStaging").asBoolean(false),
                p.path("wait").asBoolean(false),
                p.path("dryRun").asBoolean(false),
                readStringList(p.path("tags")),
                optionalText(p, "heapSize"),
                optionalText(p, "javaExecutable"),
                optionalText(p, "placement"),
                readStringMap(p.path("environment")),
                mergedPtOpts.isEmpty() ? null : mergedPtOpts
        );
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readObjectMap(JsonNode node) {
        if (node == null || !node.isObject() || node.isEmpty()) return null;
        return ai.kompile.cli.common.util.JsonUtils.standardMapper().convertValue(node, java.util.LinkedHashMap.class);
    }

    private static Map<String, String> readStringMap(JsonNode node) {
        if (node == null || !node.isObject() || node.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new java.util.LinkedHashMap<>();
        node.fields().forEachRemaining(e -> {
            if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null && !e.getValue().isNull()) {
                out.put(e.getKey().trim(), e.getValue().asText());
            }
        });
        return out;
    }

    private static String requiredText(JsonNode node, String field) {
        String value = optionalText(node, field);
        if (value == null) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static String optionalText(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return null;
        String value = node.path(field).asText("").trim();
        return value.isEmpty() ? null : value;
    }

    private static Integer optionalInt(JsonNode node, String field) {
        return (node != null && node.hasNonNull(field) && node.get(field).isNumber())
                ? node.get(field).asInt() : null;
    }

    private static Double optionalDouble(JsonNode node, String field) {
        return (node != null && node.hasNonNull(field) && node.get(field).isNumber())
                ? node.get(field).asDouble() : null;
    }

    private static List<String> readStringList(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) {
            if (n.isTextual() && !n.asText().isBlank()) out.add(n.asText().trim());
        }
        return out;
    }
}
