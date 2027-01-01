/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JavaRuntimeLocator;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.SafePaths;
import ai.kompile.cli.main.chat.KompileLocalServingBootstrap;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Slim-CLI orchestrator for local model adaptation &amp; evaluation workflows
 * (fine-tuning/SFT/PEFT, abliteration, RL/preference alignment, distillation,
 * PEFT create/merge, graph optimization/quantization, continued pretraining,
 * and evaluation).
 *
 * <p>Carries zero ND4J/DL4J compile dependencies: by default launches the
 * Spring-free {@code ModelWorkflowSubprocessMain} from {@code kompile-local-runtime.jar}
 * with detached stdout→{@code events.jsonl} and stderr→{@code worker.log}, or optionally
 * delegates to a running {@code kompile-model-staging} server when {@code viaStaging=true}.
 * Completed outputs are automatically registered into {@link LocalModelCatalog}.</p>
 */
public final class ModelWorkflowService {

    public static final String WORKFLOW_MAIN_CLASS = "ai.kompile.app.subprocess.ModelWorkflowSubprocessMain";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern SAFE_JOB_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");

    private static final List<String> PEFT_TYPES = List.of(
            "FULL", "LORA", "QLORA", "DORA", "LOHA", "LOKR", "ADALORA", "DYLORA", "IA3", "PROMPT_TUNING", "PREFIX_TUNING");
    private static final List<String> DSP_EXECUTION_MODES = List.of(
            "AUTO", "SLOT_BY_SLOT", "CUDA_GRAPHS", "TRITON", "VULKAN", "METAL", "ONEDNN", "PORTABLE_REPLAY");
    private static final List<String> BUCKET_STRATEGIES = List.of(
            "BUCKETED", "FIXED", "DYNAMIC");
    private static final List<String> PLAN_MANAGEMENT_MODES = List.of(
            "BUCKET_GROUPED", "STRICT_SINGLE_PLAN", "AUTO");
    private static final List<String> ALIGNMENT_ALGORITHMS = List.of(
            "DPO", "ORPO", "KTO", "SIMPO", "GRPO", "DRGRPO", "DAPO", "GSPO", "PPO");
    private static final List<String> ABLITERATION_METHODS = List.of(
            "PROJECTED", "DIFF_IN_MEANS", "PCA");
    private static final List<String> ABLITERATION_LAYER_STRATEGIES = List.of(
            "BEST_SINGLE", "TOP_K", "ALL_LAYERS");
    private static final List<String> OPTIMIZATION_PROFILES = List.of(
            "DEFAULT", "INFERENCE", "QUANTIZATION", "AGGRESSIVE");
    private static final List<String> QUANTIZATION_DTYPES = List.of(
            "fp32", "fp16", "bf16");
    private static final List<String> EVAL_BENCHMARKS = List.of(
            "verifiable", "perplexity", "mmlu", "gsm8k", "arc_easy", "arc_challenge", "hellaswag", "truthfulqa", "custom");
    private static final List<String> CHAT_TEMPLATES = List.of(
            "AUTO", "CHATML", "QWEN", "LLAMA3", "MISTRAL", "GEMMA", "PHI", "SHAREGPT", "ALPACA", "RAW");
    private static final List<String> DATASET_FORMATS = List.of(
            "AUTO", "OPENAI_MESSAGES", "SHAREGPT", "ALPACA", "PROMPT_RESPONSE", "FIM", "COMPLETION",
            "PREFERENCE_PAIR", "KTO_BINARY", "VERIFIABLE_PROMPT", "CONTRASTIVE_PROMPTS",
            "LLAVA_JSON", "OPENAI_VISION", "ASR_MANIFEST", "LIBRISPEECH", "COMMON_VOICE_TSV",
            "LJSPEECH", "MEMMAP_TOKENS", "WEBDATASET_TAR", "PARQUET", "CSV", "TSV");
    private static final List<String> LASTKV_MODES = List.of(
            "SLIDING_1C", "BLEND", "SLIDING_1C_BLEND_1C", "SHARED_LAST", "AKV_LOCAL", "REPLACE_SOURCE", "CHUNK_BLEND_PAGED");
    private static final List<String> LASTKV_ADAPTER_MODES = List.of(
            "MKMV", "XH_MKMV", "REGAIN_ROPE", "NONE");
    private static final List<String> LASTKV_STAGES = List.of(
            "DISTILL", "OPD_RL", "DISTILL_AND_OPD_RL", "RETROFIT_ONLY");
    private static final List<String> ASR_OBJECTIVES = List.of(
            "SEQ2SEQ", "CTC");
    private static final List<String> MEMMAP_TOKEN_WIDTHS = List.of(
            "UINT16", "INT32", "INT64");
    private static final List<String> LR_SCHEDULES = List.of(
            "cosine", "linear", "constant");
    private static final List<String> VERIFIER_TYPES = List.of(
            "AUTO", "MATH", "EXACT", "CONTAINS", "REGEX", "JSON", "TOOL_CALL", "COMMAND");
    private static final List<String> ALIGNMENT_VARIANTS = List.of(
            "STANDARD", "IPO", "RDPO");
    private static final int MAX_METRICS_HISTORY_POINTS = 400;

    private ModelWorkflowService() {
    }

    public record WorkflowRequest(
            String workflowType,
            String baseModelId,
            String outputModelId,
            String teacherModelId,
            String rewardModelId,
            String datasetPath,
            String fromSessions,
            String peftType,
            Integer loraRank,
            Double loraAlpha,
            Boolean mergeAdapter,
            Integer epochs,
            Integer batchSize,
            Double learningRate,
            String optimizer,
            Integer maxSeqLength,
            String abliterationMethod,
            String layerSelection,
            Integer topK,
            Double ablationStrength,
            Boolean winsorize,
            String harmfulPromptsFile,
            String harmlessPromptsFile,
            List<String> harmfulPrompts,
            List<String> harmlessPrompts,
            Integer maxPrompts,
            String alignmentAlgorithm,
            Double alignmentBeta,
            Double distillationTemperature,
            Double distillationAlpha,
            String optimizationProfile,
            String optimizationDtype,
            String evalBenchmark,
            Integer evalLimit,
            String saveFormat,
            Boolean saveToCatalog,
            Boolean viaStaging,
            Boolean waitForCompletion,
            Boolean dryRun,
            List<String> tags,
            String heapSize,
            String javaExecutable,
            String placement,
            Map<String, String> environment,
            Map<String, Object> postTrainOptions
    ) {
        public WorkflowRequest(
                String workflowType,
                String baseModelId,
                String outputModelId,
                String teacherModelId,
                String rewardModelId,
                String datasetPath,
                String fromSessions,
                String peftType,
                Integer loraRank,
                Double loraAlpha,
                Boolean mergeAdapter,
                Integer epochs,
                Integer batchSize,
                Double learningRate,
                String optimizer,
                Integer maxSeqLength,
                String abliterationMethod,
                String layerSelection,
                Integer topK,
                Double ablationStrength,
                Boolean winsorize,
                String harmfulPromptsFile,
                String harmlessPromptsFile,
                List<String> harmfulPrompts,
                List<String> harmlessPrompts,
                Integer maxPrompts,
                String alignmentAlgorithm,
                Double alignmentBeta,
                Double distillationTemperature,
                Double distillationAlpha,
                String optimizationProfile,
                String optimizationDtype,
                String evalBenchmark,
                Integer evalLimit,
                String saveFormat,
                Boolean saveToCatalog,
                Boolean viaStaging,
                Boolean waitForCompletion,
                Boolean dryRun,
                List<String> tags,
                String heapSize,
                String javaExecutable,
                String placement,
                Map<String, String> environment
        ) {
            this(workflowType, baseModelId, outputModelId, teacherModelId, rewardModelId,
                    datasetPath, fromSessions, peftType, loraRank, loraAlpha, mergeAdapter,
                    epochs, batchSize, learningRate, optimizer, maxSeqLength,
                    abliterationMethod, layerSelection, topK, ablationStrength, winsorize,
                    harmfulPromptsFile, harmlessPromptsFile, harmfulPrompts, harmlessPrompts, maxPrompts,
                    alignmentAlgorithm, alignmentBeta, distillationTemperature, distillationAlpha,
                    optimizationProfile, optimizationDtype, evalBenchmark, evalLimit,
                    saveFormat, saveToCatalog, viaStaging, waitForCompletion, dryRun, tags,
                    heapSize, javaExecutable, placement, environment, null);
        }

        public WorkflowRequest(
                String workflowType,
                String baseModelId,
                String outputModelId,
                String teacherModelId,
                String rewardModelId,
                String datasetPath,
                String fromSessions,
                String peftType,
                Integer loraRank,
                Double loraAlpha,
                Boolean mergeAdapter,
                Integer epochs,
                Integer batchSize,
                Double learningRate,
                String optimizer,
                Integer maxSeqLength,
                String abliterationMethod,
                String layerSelection,
                Integer topK,
                Double ablationStrength,
                Boolean winsorize,
                String harmfulPromptsFile,
                String harmlessPromptsFile,
                List<String> harmfulPrompts,
                List<String> harmlessPrompts,
                Integer maxPrompts,
                String alignmentAlgorithm,
                Double alignmentBeta,
                Double distillationTemperature,
                Double distillationAlpha,
                String optimizationProfile,
                String optimizationDtype,
                String evalBenchmark,
                Integer evalLimit,
                String saveFormat,
                Boolean saveToCatalog,
                Boolean viaStaging,
                Boolean waitForCompletion,
                Boolean dryRun,
                List<String> tags
        ) {
            this(workflowType, baseModelId, outputModelId, teacherModelId, rewardModelId,
                    datasetPath, fromSessions, peftType, loraRank, loraAlpha, mergeAdapter,
                    epochs, batchSize, learningRate, optimizer, maxSeqLength,
                    abliterationMethod, layerSelection, topK, ablationStrength, winsorize,
                    harmfulPromptsFile, harmlessPromptsFile, harmfulPrompts, harmlessPrompts, maxPrompts,
                    alignmentAlgorithm, alignmentBeta, distillationTemperature, distillationAlpha,
                    optimizationProfile, optimizationDtype, evalBenchmark, evalLimit,
                    saveFormat, saveToCatalog, viaStaging, waitForCompletion, dryRun, tags,
                    null, null, null, null);
        }
        public boolean effectiveSaveToCatalog() {
            return saveToCatalog == null || saveToCatalog;
        }

        public boolean effectiveMergeAdapter() {
            return mergeAdapter == null || mergeAdapter;
        }

        public boolean effectiveViaStaging() {
            return Boolean.TRUE.equals(viaStaging);
        }

        public boolean effectiveWait() {
            return Boolean.TRUE.equals(waitForCompletion);
        }

        public boolean effectiveDryRun() {
            return Boolean.TRUE.equals(dryRun);
        }
    }

    public static Path workflowsRoot(Path kompileHome) {
        Path base = kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath();
        return SafePaths.resolveTrustedPrefix(base)
                .resolve("local-models").resolve("workflows").toAbsolutePath().normalize();
    }

    public static Path jobDir(Path kompileHome, String jobId) {
        if (jobId == null || !SAFE_JOB_ID.matcher(jobId.trim()).matches() || jobId.contains("..")) {
            throw new IllegalArgumentException("Invalid workflow jobId: " + jobId);
        }
        Path root = workflowsRoot(kompileHome);
        Path dir = root.resolve(jobId.trim()).normalize();
        if (!dir.startsWith(root) || dir.equals(root)) {
            throw new IllegalArgumentException("Invalid workflow jobId outside workflows directory: " + jobId);
        }
        return dir;
    }

    /** Returns the workflow catalog, supported options, runtime readiness, and local catalog models. */
    public static ObjectNode catalog(Path kompileHome, Path installRoot) throws IOException {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath());
        Path normInstall = SafePaths.resolveTrustedPrefix(installRoot != null ? installRoot : normHome);
        ObjectNode status = LocalModelManagerService.status(normHome, normInstall);
        ObjectNode list = LocalModelManagerService.list(normHome, normInstall);

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("localRuntimeInstalled", status.path("localRuntimeInstalled").asBoolean(false));
        out.put("stagingHealthy", status.path("stagingHealthy").asBoolean(false));
        out.put("stagingUrl", status.path("stagingUrl").asText(LocalModelManagerService.stagingBaseUrl()));
        out.put("catalogRoot", LocalModelCatalog.catalogRoot(normHome).toString());

        ArrayNode workflows = out.putArray("workflows");
        workflows.add(workflowSpec("finetune", "Fine-Tune (SFT / PEFT)",
                "Supervised fine-tuning (full weights or LoRA/QLoRA/DoRA/AdaLoRA/DyLoRA/IA3) on JSONL/Parquet/WebDataset/CSV/TSV/Memmap/HF datasets or Kompile chat sessions.",
                true, true, false, false, true, "-finetuned"));
        workflows.add(workflowSpec("abliterate", "Abliterate (Refusal Removal)",
                "Training-free weight orthogonalization along computed refusal directions using built-in, paired, or combined contrastive prompt sets (JSONL/Parquet/CSV/TSV).",
                false, false, false, false, true, "-abliterated"));
        workflows.add(workflowSpec("align", "Align (DPO / ORPO / GRPO / KTO / SimPO)",
                "Preference & reinforcement alignment on chosen/rejected, KTO, or verifiable RLVR datasets with optional PEFT adapters.",
                true, true, false, true, true, "-aligned"));
        workflows.add(workflowSpec("distill", "Knowledge Distillation",
                "Distill a larger teacher model into a smaller local student model using soft-target KL blending.",
                true, true, true, false, true, "-distilled"));
        workflows.add(workflowSpec("lastkv", "LastKV Post-Training (N->1L KV Retrofit)",
                "Retrofit an N-layer CausalLM into a 1-layer LastKV model (SLIDING_1C / BLEND / SLIDING_1C_BLEND_1C) with same-weight Full-KV -> 1-KV Deep-Chunk KL distillation and optional OPD-RL.",
                true, false, false, false, true, "-lastkv"));
        workflows.add(workflowSpec("lastkv-merge", "LastKV Nullspace Model Merge",
                "Merge two fine-tuned/specialist checkpoints onto a base model using randomized-SVD nullspace orthogonal grafting on 2D/3D weights and Polyak bus-EMA on adapters/gates/norms.",
                false, false, true, true, true, "-lastkv-merged"));
        workflows.add(workflowSpec("vlm-finetune", "VLM Fine-Tune (Vision-Language)",
                "Multimodal vision-language SFT via DL4J VlmTrainingPipeline (LLaVA JSON, OpenAI Vision, COCO, Parquet, WebDataset, Video-QA) with vision encoder freezing and LoRA/projector tuning.",
                true, true, false, false, true, "-vlm-finetuned"));
        workflows.add(workflowSpec("asr-finetune", "ASR Fine-Tune (Speech-to-Text)",
                "Speech recognition fine-tuning (SEQ2SEQ / CTC) via DL4J AsrTrainingPipeline on NeMo manifests, LibriSpeech, CommonVoice TSV, Parquet, or WebDataset shards.",
                true, true, false, false, true, "-asr-finetuned"));
        workflows.add(workflowSpec("tts-finetune", "TTS Fine-Tune (Text-to-Speech)",
                "Text-to-speech fine-tuning via DL4J TtsTrainingPipeline on LJSpeech, pipe-delimited, Parquet, or WebDataset audio corpora with waveform resampling and speaker conditioning.",
                true, true, false, false, true, "-tts-finetuned"));
        workflows.add(workflowSpec("peft-create", "Create PEFT Adapter",
                "Attach trainable LoRA/QLoRA/DoRA/AdaLoRA/DyLoRA/IA3/Prompt/Prefix adapters to a base model.",
                false, true, false, false, true, "-peft-lora"));
        workflows.add(workflowSpec("peft-merge", "Merge PEFT Adapter",
                "Merge trained LoRA/PEFT adapter weights back into base weights to produce a zero-overhead standalone catalog model.",
                false, false, false, false, true, "-merged"));
        workflows.add(workflowSpec("optimize", "Optimize & Quantize",
                "Apply SameDiff graph optimization passes (fusion, dead-code elimination, quantization) and weight precision casting.",
                false, false, false, false, true, "-optimized"));
        workflows.add(workflowSpec("pretrain", "Continued Pretraining",
                "Domain-adapt a local model on raw text, JSONL, Parquet, WebDataset, or pre-tokenized Memmap (.bin) shards before instruction fine-tuning.",
                true, false, false, false, true, "-pretrained"));
        workflows.add(workflowSpec("evaluate", "Evaluate Local Model",
                "Measure perplexity or benchmark/dataset loss on any local catalog model for before/after comparison.",
                false, false, false, false, false, ""));

        out.set("peftTypes", MAPPER.valueToTree(PEFT_TYPES));
        out.set("alignmentAlgorithms", MAPPER.valueToTree(ALIGNMENT_ALGORITHMS));
        out.set("alignmentVariants", MAPPER.valueToTree(ALIGNMENT_VARIANTS));
        out.set("abliterationMethods", MAPPER.valueToTree(ABLITERATION_METHODS));
        out.set("abliterationLayerStrategies", MAPPER.valueToTree(ABLITERATION_LAYER_STRATEGIES));
        out.set("optimizationProfiles", MAPPER.valueToTree(OPTIMIZATION_PROFILES));
        out.set("quantizationDtypes", MAPPER.valueToTree(QUANTIZATION_DTYPES));
        out.set("evalBenchmarks", MAPPER.valueToTree(EVAL_BENCHMARKS));
        out.set("chatTemplates", MAPPER.valueToTree(CHAT_TEMPLATES));
        out.set("datasetFormats", MAPPER.valueToTree(DATASET_FORMATS));
        out.set("lastkvModes", MAPPER.valueToTree(LASTKV_MODES));
        out.set("lastkvAdapterModes", MAPPER.valueToTree(LASTKV_ADAPTER_MODES));
        out.set("lastkvStages", MAPPER.valueToTree(LASTKV_STAGES));
        out.set("asrObjectives", MAPPER.valueToTree(ASR_OBJECTIVES));
        out.set("memmapTokenWidths", MAPPER.valueToTree(MEMMAP_TOKEN_WIDTHS));
        out.set("lrSchedules", MAPPER.valueToTree(LR_SCHEDULES));
        out.set("dspExecutionModes", MAPPER.valueToTree(DSP_EXECUTION_MODES));
        out.set("bucketStrategies", MAPPER.valueToTree(BUCKET_STRATEGIES));
        out.set("planManagementModes", MAPPER.valueToTree(PLAN_MANAGEMENT_MODES));
        out.set("verifierTypes", MAPPER.valueToTree(VERIFIER_TYPES));
        out.set("environmentTypes", MAPPER.valueToTree(PostTrainEnvironmentService.environmentTypes()));
        out.set("rubricCriterionTypes", MAPPER.valueToTree(PostTrainEnvironmentService.rubricCriterionTypes()));
        out.set("environmentPresets", MAPPER.valueToTree(PostTrainEnvironmentService.environmentPresets()));
        out.set("environments", MAPPER.valueToTree(new PostTrainEnvironmentService(normHome.resolve("local-models")).listEnvironments()));
        out.set("recipePresets", buildRecipePresets());
        out.set("datasets", PostTrainDatasetService.listDatasets(normHome).path("datasets"));
        out.set("models", list.path("models"));
        out.put("catalogCount", LocalModelCatalog.list(normHome).size());
        return out;
    }

    private static ArrayNode buildRecipePresets() {
        ArrayNode presets = MAPPER.createArrayNode();
        ObjectNode chatDpo = presets.addObject();
        chatDpo.put("id", "chat-sft-dpo-eval");
        chatDpo.put("label", "Chat SFT -> DPO -> Eval");
        chatDpo.put("description", "Assistant-masked LoRA SFT on chat conversations, followed by DPO preference alignment and base-vs-candidate evaluation.");
        ArrayNode s1 = chatDpo.putArray("stages");
        s1.addObject().put("name", "Masked SFT").put("workflowType", "finetune").put("peftType", "LORA").put("epochs", 2).put("learningRate", 2e-4);
        s1.addObject().put("name", "DPO Alignment").put("workflowType", "align").put("alignmentAlgorithm", "DPO").put("alignmentBeta", 0.1).put("peftType", "LORA").put("epochs", 1).put("learningRate", 5e-5);
        s1.addObject().put("name", "Eval Gate").put("workflowType", "evaluate").put("evalBenchmark", "verifiable").put("evalLimit", 32);

        ObjectNode rlvr = presets.addObject();
        rlvr.put("id", "reasoning-sft-grpo-eval");
        rlvr.put("label", "Reasoning SFT -> GRPO (RLVR) -> Eval");
        rlvr.put("description", "Cold-start SFT followed by online GRPO reinforcement learning with verifiable rewards (math/JSON/tool-call/command verifiers) and pass@1 gating.");
        ArrayNode s2 = rlvr.putArray("stages");
        s2.addObject().put("name", "Cold-Start SFT").put("workflowType", "finetune").put("peftType", "LORA").put("epochs", 1).put("learningRate", 1e-4);
        s2.addObject().put("name", "GRPO (RLVR)").put("workflowType", "align").put("alignmentAlgorithm", "GRPO").put("peftType", "LORA").put("epochs", 1).put("learningRate", 1e-5);
        s2.addObject().put("name", "Verifiable Eval Gate").put("workflowType", "evaluate").put("evalBenchmark", "verifiable").put("evalLimit", 32);

        ObjectNode simpoOpt = presets.addObject();
        simpoOpt.put("id", "sft-simpo-optimize");
        simpoOpt.put("label", "SFT -> SimPO (Ref-Free) -> Optimize");
        simpoOpt.put("description", "Memory-efficient reference-free SimPO alignment after SFT, followed by inference graph fusion and precision cast.");
        ArrayNode s3 = simpoOpt.putArray("stages");
        s3.addObject().put("name", "Masked SFT").put("workflowType", "finetune").put("peftType", "LORA").put("epochs", 1).put("learningRate", 2e-4);
        s3.addObject().put("name", "SimPO Alignment").put("workflowType", "align").put("alignmentAlgorithm", "SIMPO").put("alignmentBeta", 2.0).put("peftType", "LORA").put("epochs", 1).put("learningRate", 5e-5);
        s3.addObject().put("name", "Inference Optimize").put("workflowType", "optimize").put("optimizationProfile", "INFERENCE").put("optimizationDtype", "bf16");

        ObjectNode lastkvPreset = presets.addObject();
        lastkvPreset.put("id", "lastkv-retrofit-distill-eval");
        lastkvPreset.put("label", "LastKV N->1L Retrofit + Distill -> Eval");
        lastkvPreset.put("description", "Retrofit a CausalLM to 1-layer LastKV (SLIDING_1C + MKMV) via same-weight Full-KV -> 1-KV Deep-Chunk KL distillation and OPD-RL, then evaluate perplexity.");
        ArrayNode s4 = lastkvPreset.putArray("stages");
        s4.addObject().put("name", "LastKV Retrofit & Distill").put("workflowType", "lastkv").put("epochs", 1).put("learningRate", 2e-3);
        s4.addObject().put("name", "Perplexity Eval Gate").put("workflowType", "evaluate").put("evalBenchmark", "perplexity").put("evalLimit", 32);
        return presets;
    }

    /** Launches a model workflow (standalone local-runtime subprocess or via staging). */
    public static ObjectNode startWorkflow(Path kompileHome,
                                           Path installRoot,
                                           WorkflowRequest req,
                                           Consumer<JsonNode> progressListener) throws IOException, InterruptedException {
        if (req == null || req.workflowType() == null || req.workflowType().isBlank()) {
            throw new IllegalArgumentException("workflowType is required");
        }
        String normType = canonicalWorkflowType(req.workflowType());
        if (req.baseModelId() == null || req.baseModelId().isBlank()) {
            throw new IllegalArgumentException("baseModelId is required for workflow " + normType);
        }

        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath());
        Path normInstall = SafePaths.resolveTrustedPrefix(installRoot != null ? installRoot : normHome);

        String jobId = "wf-" + normType.toLowerCase(Locale.ROOT).replace('_', '-') + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        Path dir = jobDir(normHome, jobId);
        Files.createDirectories(dir);

        // Export chat sessions if --from-sessions requested, or resolve managed dataset ID
        String effectiveDatasetPath = req.datasetPath();
        if (effectiveDatasetPath != null && !effectiveDatasetPath.isBlank()) {
            if (!effectiveDatasetPath.trim().toLowerCase(Locale.ROOT).startsWith("hf://")) {
                Path resolvedDs = PostTrainDatasetService.resolveDatasetPath(normHome, effectiveDatasetPath);
                if (resolvedDs != null && Files.exists(resolvedDs)) {
                    effectiveDatasetPath = resolvedDs.toString();
                }
            }
        } else if (req.fromSessions() != null && !req.fromSessions().isBlank()) {
            Path exported = exportSessionsToJsonl(normHome, req.fromSessions().trim(), dir.resolve("sessions-dataset.jsonl"));
            effectiveDatasetPath = exported.toString();
        }

        if (requiresDataset(normType) && (effectiveDatasetPath == null || effectiveDatasetPath.isBlank())) {
            throw new IllegalArgumentException(
                    "Workflow '" + normType + "' requires --dataset <path> (or --from-sessions <all|sessionId>)");
        }
        if ("DISTILL".equals(normType) && (req.teacherModelId() == null || req.teacherModelId().isBlank())) {
            throw new IllegalArgumentException("Workflow 'DISTILL' requires --teacher <model-id>");
        }
        if ("LASTKV_MERGE".equals(normType)
                && ((req.teacherModelId() == null || req.teacherModelId().isBlank())
                || (req.rewardModelId() == null || req.rewardModelId().isBlank()))) {
            throw new IllegalArgumentException(
                    "Workflow 'LASTKV_MERGE' requires --teacher <primary-specialist-id> and --reward-model <secondary-specialist-id>");
        }

        String outputModelId = producesModel(normType)
                ? LocalModelCatalog.sanitizeModelId(resolveOutputModelId(normType, req))
                : null;
        Path outputModelDir = (outputModelId != null)
                ? (req.effectiveSaveToCatalog()
                ? LocalModelCatalog.modelDirectory(normHome, outputModelId)
                : dir.resolve("output").resolve(outputModelId))
                : null;

        // Staging delegation path
        if (req.effectiveViaStaging()) {
            return runViaStaging(normHome, dir, jobId, normType, req, effectiveDatasetPath, outputModelId);
        }

        // Resolve base (and optional teacher/reward) model files on local disk
        ResolvedArtifact baseArtifact = resolveLocalModelArtifact(normHome, normInstall, req.baseModelId());
        ResolvedArtifact teacherArtifact = (req.teacherModelId() != null && !req.teacherModelId().isBlank())
                ? resolveLocalModelArtifact(normHome, normInstall, req.teacherModelId())
                : null;
        ResolvedArtifact rewardArtifact = (req.rewardModelId() != null && !req.rewardModelId().isBlank())
                ? resolveLocalModelArtifact(normHome, normInstall, req.rewardModelId())
                : null;

        // Build subprocess args payload
        ObjectNode argsJson = buildSubprocessArgsJson(
                normHome, normInstall, jobId, normType, req, baseArtifact, teacherArtifact, rewardArtifact,
                effectiveDatasetPath, outputModelId, outputModelDir);

        if (req.effectiveDryRun()) {
            ObjectNode dry = MAPPER.createObjectNode();
            dry.put("ok", true);
            dry.put("dryRun", true);
            dry.put("jobId", jobId);
            dry.put("workflowType", normType);
            dry.put("baseModelId", req.baseModelId());
            if (outputModelId != null) dry.put("outputModelId", outputModelId);
            if (outputModelDir != null) dry.put("outputDir", outputModelDir.toString());
            dry.put("saveToCatalog", req.effectiveSaveToCatalog());
            dry.set("args", argsJson);
            return dry;
        }

        // Convert GGUF/SafeTensors/ONNX -> cached canonical .sdz if needed before spawning worker
        Path stagedBasePath = KompileLocalServingBootstrap.resolveAndStageSameDiffArtifact(
                normHome, normInstall, baseArtifact.modelFile(), req.baseModelId(), baseArtifact.tokenizerFile());
        argsJson.put("baseModelPath", stagedBasePath.toString());
        if (teacherArtifact != null) {
            Path stagedTeacher = KompileLocalServingBootstrap.resolveAndStageSameDiffArtifact(
                    normHome, normInstall, teacherArtifact.modelFile(), req.teacherModelId(), teacherArtifact.tokenizerFile());
            argsJson.put("teacherModelPath", stagedTeacher.toString());
        }
        if (rewardArtifact != null) {
            Path stagedReward = KompileLocalServingBootstrap.resolveAndStageSameDiffArtifact(
                    normHome, normInstall, rewardArtifact.modelFile(), req.rewardModelId(), rewardArtifact.tokenizerFile());
            argsJson.put("rewardModelPath", stagedReward.toString());
        }

        Path argsFile = dir.resolve("args.json");
        Path eventsFile = dir.resolve("events.jsonl");
        Path logFile = dir.resolve("worker.log");
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(argsFile.toFile(), argsJson);

        List<String> command = buildWorkerCommand(normHome, normInstall, argsFile, req);

        ObjectNode jobState = MAPPER.createObjectNode();
        jobState.put("jobId", jobId);
        jobState.put("workflowType", normType);
        jobState.put("status", "RUNNING");
        jobState.put("phase", "STARTING");
        jobState.put("progress", 0.0);
        jobState.put("baseModelId", req.baseModelId());
        if (baseArtifact.modelDir() != null) {
            jobState.put("baseModelDir", baseArtifact.modelDir().toString());
        }
        if (outputModelId != null) jobState.put("outputModelId", outputModelId);
        if (outputModelDir != null) jobState.put("outputDir", outputModelDir.toString());
        if (effectiveDatasetPath != null && !effectiveDatasetPath.isBlank()) {
            jobState.put("datasetPath", effectiveDatasetPath);
        }
        jobState.put("saveToCatalog", req.effectiveSaveToCatalog());
        jobState.put("registeredInCatalog", false);
        jobState.put("startedAt", Instant.now().toString());
        jobState.put("eventsFile", eventsFile.toString());
        jobState.put("logFile", logFile.toString());
        if (req.tags() != null && !req.tags().isEmpty()) {
            jobState.set("tags", MAPPER.valueToTree(req.tags()));
        }

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(normHome.toFile());
        if (req.environment() != null && !req.environment().isEmpty()) {
            Map<String, String> env = pb.environment();
            for (Map.Entry<String, String> entry : req.environment().entrySet()) {
                if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
                    env.put(entry.getKey().trim(), entry.getValue());
                }
            }
        }

        if (req.effectiveWait() || progressListener != null) {
            pb.redirectError(logFile.toFile());
            Process proc = pb.start();
            jobState.put("pid", proc.pid());
            writeJobState(dir, jobState);

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
                 BufferedWriter evOut = Files.newBufferedWriter(eventsFile, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    evOut.write(line);
                    evOut.newLine();
                    evOut.flush();
                    applyEventToJobState(jobState, line, progressListener);
                    writeJobState(dir, jobState);
                }
            }
            int exitCode = proc.waitFor();
            finalizeJob(normHome, dir, jobState, exitCode);
            jobState.put("ok", "COMPLETED".equals(jobState.path("status").asText()));
            return jobState;
        } else {
            // Detached: child writes JSONL events directly to eventsFile so it survives parent CLI exit
            pb.redirectOutput(eventsFile.toFile());
            pb.redirectError(logFile.toFile());
            Process proc = pb.start();
            jobState.put("pid", proc.pid());
            writeJobState(dir, jobState);
            jobState.put("ok", true);
            jobState.put("detached", true);
            jobState.put("message", "Started " + normType + " job '" + jobId + "' (PID " + proc.pid() + ").");
            return jobState;
        }
    }

    /** Lists all tracked workflow jobs (reconciling live PIDs, events.jsonl, and auto-catalog registration). */
    public static ObjectNode listJobs(Path kompileHome, String statusFilter) throws IOException {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath());
        Path root = workflowsRoot(normHome);
        String filter = statusFilter == null ? "all" : statusFilter.trim().toLowerCase(Locale.ROOT);
        List<ObjectNode> jobs = new ArrayList<>();
        if (Files.isDirectory(root)) {
            try (Stream<Path> dirs = Files.list(root)) {
                for (Path d : dirs.filter(Files::isDirectory).toList()) {
                    Path stateFile = d.resolve("job.json");
                    if (!Files.isRegularFile(stateFile)) continue;
                    try {
                        ObjectNode job = reconcileJob(normHome, d, 0);
                        String st = job.path("status").asText("").toLowerCase(Locale.ROOT);
                        if ("all".equals(filter) || filter.isEmpty() || st.equals(filter)) {
                            jobs.add(job);
                        }
                    } catch (Exception ignored) {
                        // Skip unreadable job directory.
                    }
                }
            }
        }
        jobs.sort(Comparator.comparing((ObjectNode n) -> n.path("startedAt").asText("")).reversed());
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("count", jobs.size());
        ArrayNode arr = out.putArray("jobs");
        jobs.forEach(arr::add);
        return out;
    }

    /** Gets full status, metrics, and log tail for one workflow job. */
    public static ObjectNode getJob(Path kompileHome, String jobId, int tailLines) throws IOException {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath());
        Path dir = jobDir(normHome, jobId);
        if (!Files.isRegularFile(dir.resolve("job.json"))) {
            throw new IOException("Workflow job not found: " + jobId);
        }
        ObjectNode job = reconcileJob(normHome, dir, Math.max(0, tailLines));
        job.put("ok", true);
        return job;
    }

    /** Cancels a running workflow job by PID. */
    public static ObjectNode cancelJob(Path kompileHome, String jobId) throws IOException {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath());
        Path dir = jobDir(normHome, jobId);
        Path stateFile = dir.resolve("job.json");
        if (!Files.isRegularFile(stateFile)) {
            throw new IOException("Workflow job not found: " + jobId);
        }
        ObjectNode job = (ObjectNode) MAPPER.readTree(stateFile.toFile());
        long pid = job.path("pid").asLong(-1L);
        boolean killed = false;
        if (pid > 0) {
            Optional<ProcessHandle> handle = ProcessHandle.of(pid);
            if (handle.isPresent() && handle.get().isAlive()) {
                handle.get().destroy();
                killed = true;
            }
        }
        job.put("status", "CANCELLED");
        job.put("phase", "CANCELLED");
        job.put("finishedAt", Instant.now().toString());
        writeJobState(dir, job);
        job.put("ok", true);
        job.put("cancelled", true);
        job.put("processSignalled", killed);
        job.put("message", killed ? "Cancelled workflow job '" + jobId + "' (PID " + pid + ")."
                : "Marked workflow job '" + jobId + "' as cancelled.");
        return job;
    }

    /** Registers an external/local model file or output directory directly into {@link LocalModelCatalog}. */
    public static ObjectNode registerModel(Path kompileHome,
                                           Path installRoot,
                                           String modelId,
                                           Path sourcePath,
                                           String baseModelId,
                                           String workflowType,
                                           boolean adapterOnly,
                                           List<String> tags) throws IOException {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath());
        Path normInstall = SafePaths.resolveTrustedPrefix(installRoot != null ? installRoot : normHome);
        Path baseDir = null;
        if (baseModelId != null && !baseModelId.isBlank()) {
            try {
                baseDir = resolveLocalModelArtifact(normHome, normInstall, baseModelId).modelDir();
            } catch (IOException ignored) {
                // Base model optional for companion asset lookup.
            }
        }
        LocalModelCatalog.Entry entry = LocalModelCatalog.register(
                normHome,
                modelId,
                sourcePath,
                baseModelId,
                baseDir,
                workflowType != null && !workflowType.isBlank() ? workflowType : "IMPORTED",
                adapterOnly ? LocalModelCatalog.KIND_PEFT_ADAPTER : LocalModelCatalog.KIND_MODEL,
                Map.of(),
                Map.of(),
                tags);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.set("model", LocalModelCatalog.toJsonNode(entry));
        out.put("message", "Registered '" + entry.id() + "' in local model catalog (" + entry.path() + ").");
        return out;
    }

    // ==================== Reconciliation, Resolution & Staging Helpers ====================

    private static ObjectNode reconcileJob(Path normHome, Path dir, int tailLines) throws IOException {
        Path stateFile = dir.resolve("job.json");
        ObjectNode job = (ObjectNode) MAPPER.readTree(stateFile.toFile());
        Path eventsFile = dir.resolve("events.jsonl");
        List<String> logLines = new ArrayList<>();

        if (Files.isRegularFile(eventsFile)) {
            try (BufferedReader br = Files.newBufferedReader(eventsFile, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    applyEventToJobState(job, line, null);
                    if (tailLines > 0) {
                        logLines.add(line);
                    }
                }
            }
        }

        String status = job.path("status").asText("RUNNING");
        if ("RUNNING".equals(status)) {
            long pid = job.path("pid").asLong(-1L);
            boolean alive = pid > 0 && ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
            if (!alive) {
                if (job.has("completedPayload") && job.path("completedPayload").path("ok").asBoolean(false)) {
                    finalizeJob(normHome, dir, job, 0);
                } else if (job.has("error") && !job.path("error").asText("").isBlank()) {
                    finalizeJob(normHome, dir, job, 1);
                } else {
                    finalizeJob(normHome, dir, job, 1);
                }
            }
        } else if ("COMPLETED".equals(status) && job.path("saveToCatalog").asBoolean(true)
                && !job.path("registeredInCatalog").asBoolean(false)) {
            maybeRegisterCatalogOutput(normHome, job);
            writeJobState(dir, job);
        }

        if (tailLines > 0) {
            Path logFile = dir.resolve("worker.log");
            List<String> stderrLines = Files.isRegularFile(logFile)
                    ? Files.readAllLines(logFile, StandardCharsets.UTF_8) : List.of();
            ArrayNode logsArr = job.putArray("logs");
            int startEv = Math.max(0, logLines.size() - tailLines);
            for (int i = startEv; i < logLines.size(); i++) {
                logsArr.add(logLines.get(i));
            }
            ArrayNode stderrArr = job.putArray("stderrTail");
            int startErr = Math.max(0, stderrLines.size() - tailLines);
            for (int i = startErr; i < stderrLines.size(); i++) {
                stderrArr.add(stderrLines.get(i));
            }
        }
        return job;
    }

    private static void applyEventToJobState(ObjectNode jobState, String line, Consumer<JsonNode> listener) {
        if (line == null || line.isBlank() || !line.trim().startsWith("{")) return;
        try {
            JsonNode ev = MAPPER.readTree(line);
            if (listener != null) {
                listener.accept(ev);
            }
            String type = ev.path("type").asText("");
            if (ev.has("progress") && ev.get("progress").isNumber()) {
                jobState.put("progress", ev.get("progress").asDouble());
            }
            switch (type) {
                case "phase" -> {
                    jobState.put("phase", ev.path("phase").asText("RUNNING"));
                    if (ev.has("message")) jobState.put("message", ev.path("message").asText());
                }
                case "metrics" -> {
                    if (ev.has("epoch")) jobState.put("currentEpoch", ev.path("epoch").asInt());
                    if (ev.has("totalEpochs")) jobState.put("totalEpochs", ev.path("totalEpochs").asInt());
                    if (ev.has("step")) jobState.put("currentStep", ev.path("step").asLong());
                    if (ev.has("totalSteps")) jobState.put("totalSteps", ev.path("totalSteps").asLong());
                    if (ev.has("loss")) jobState.put("loss", ev.path("loss").asDouble());
                    if (ev.has("learningRate")) jobState.put("learningRate", ev.path("learningRate").asDouble());
                    ArrayNode history = jobState.has("metricsHistory") && jobState.get("metricsHistory").isArray()
                            ? (ArrayNode) jobState.get("metricsHistory")
                            : jobState.putArray("metricsHistory");
                    ObjectNode point = MAPPER.createObjectNode();
                    if (ev.has("step")) point.put("step", ev.path("step").asLong());
                    if (ev.has("epoch")) point.put("epoch", ev.path("epoch").asInt());
                    if (ev.has("loss")) point.put("loss", ev.path("loss").asDouble());
                    if (ev.has("learningRate")) point.put("learningRate", ev.path("learningRate").asDouble());
                    JsonNode extraM = ev.get("metrics");
                    if (extraM != null && extraM.isObject()) {
                        extraM.fields().forEachRemaining(e -> {
                            if (e.getValue().isNumber()) {
                                point.set(e.getKey(), e.getValue());
                            }
                        });
                    }
                    if (history.size() >= MAX_METRICS_HISTORY_POINTS) {
                        history.remove(0);
                    }
                    history.add(point);
                }
                case "complete" -> {
                    jobState.put("status", "COMPLETED");
                    jobState.put("phase", "COMPLETED");
                    jobState.put("progress", 100.0);
                    jobState.set("completedPayload", ev);
                    if (ev.has("outputModelId")) jobState.put("outputModelId", ev.path("outputModelId").asText());
                    if (ev.has("outputDir")) jobState.put("outputDir", ev.path("outputDir").asText());
                    if (ev.has("modelPath")) jobState.put("modelPath", ev.path("modelPath").asText());
                    if (ev.has("manifestPath")) jobState.put("manifestPath", ev.path("manifestPath").asText());
                    if (ev.has("artifactKind")) jobState.put("artifactKind", ev.path("artifactKind").asText());
                    if (ev.has("deployable")) jobState.put("deployable", ev.path("deployable").asBoolean());
                    if (ev.has("metrics")) jobState.set("metrics", ev.get("metrics"));
                }
                case "error" -> {
                    jobState.put("status", "FAILED");
                    jobState.put("phase", "FAILED");
                    jobState.put("error", ev.path("error").asText("Workflow failed"));
                }
                default -> {
                    // log event
                }
            }
        } catch (Exception ignored) {
            // Non-JSON line on stdout.
        }
    }

    private static void finalizeJob(Path normHome, Path dir, ObjectNode jobState, int exitCode) throws IOException {
        if (!"CANCELLED".equals(jobState.path("status").asText())) {
            if (exitCode == 0 && !"FAILED".equals(jobState.path("status").asText())) {
                jobState.put("status", "COMPLETED");
                jobState.put("phase", "COMPLETED");
                jobState.put("progress", 100.0);
                maybeRegisterCatalogOutput(normHome, jobState);
            } else {
                jobState.put("status", "FAILED");
                jobState.put("phase", "FAILED");
                if (!jobState.has("error") || jobState.path("error").asText("").isBlank()) {
                    jobState.put("error", "Workflow subprocess exited with code " + exitCode);
                }
            }
        }
        jobState.put("exitCode", exitCode);
        if (!jobState.has("finishedAt")) {
            jobState.put("finishedAt", Instant.now().toString());
        }
        writeJobState(dir, jobState);
    }

    private static void maybeRegisterCatalogOutput(Path normHome, ObjectNode jobState) {
        if (!jobState.path("saveToCatalog").asBoolean(true)) return;
        String outputModelId = jobState.path("outputModelId").asText("").trim();
        String outputDirStr = jobState.path("outputDir").asText("").trim();
        if (outputModelId.isEmpty() || outputDirStr.isEmpty()) return;
        Path outDir = Path.of(outputDirStr);
        if (!Files.exists(outDir)) return;
        try {
            String baseDirStr = jobState.path("baseModelDir").asText("").trim();
            Path baseDir = baseDirStr.isEmpty() ? null : Path.of(baseDirStr);
            List<String> tags = new ArrayList<>();
            if (jobState.has("tags") && jobState.get("tags").isArray()) {
                for (JsonNode t : jobState.get("tags")) tags.add(t.asText());
            }
            LocalModelCatalog.Entry entry = LocalModelCatalog.register(
                    normHome,
                    outputModelId,
                    outDir,
                    jobState.path("baseModelId").asText(""),
                    baseDir,
                    jobState.path("workflowType").asText("FINETUNE"),
                    jobState.path("artifactKind").asText(LocalModelCatalog.KIND_MODEL),
                    null,
                    null,
                    tags);
            jobState.put("registeredInCatalog", true);
            jobState.set("catalogEntry", LocalModelCatalog.toJsonNode(entry));
        } catch (Exception e) {
            jobState.put("catalogRegistrationWarning", e.getMessage());
        }
    }

    private static ObjectNode runViaStaging(Path normHome,
                                            Path jobDir,
                                            String jobId,
                                            String normType,
                                            WorkflowRequest req,
                                            String datasetPath,
                                            String outputModelId) throws IOException, InterruptedException {
        String stagingUrl = LocalModelManagerService.stagingBaseUrl();
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

        String endpoint;
        ObjectNode body = MAPPER.createObjectNode();
        switch (normType) {
            case "ABLITERATE" -> {
                endpoint = stagingUrl + "/api/abliteration/apply";
                body.put("modelId", req.baseModelId());
                if (outputModelId != null) body.put("outputModelId", outputModelId);
                if (req.abliterationMethod() != null) body.put("method", req.abliterationMethod());
                if (req.layerSelection() != null) body.put("layerSelectionStrategy", req.layerSelection());
                if (req.topK() != null) body.put("topK", req.topK());
                if (req.ablationStrength() != null) body.put("ablationStrength", req.ablationStrength());
                if (req.winsorize() != null) body.put("winsorize", req.winsorize());
                if (req.harmfulPrompts() != null && !req.harmfulPrompts().isEmpty()) {
                    body.set("harmfulPrompts", MAPPER.valueToTree(req.harmfulPrompts()));
                }
                if (req.harmlessPrompts() != null && !req.harmlessPrompts().isEmpty()) {
                    body.set("harmlessPrompts", MAPPER.valueToTree(req.harmlessPrompts()));
                }
                if ((req.harmfulPrompts() == null || req.harmfulPrompts().isEmpty())
                        && (req.harmlessPrompts() == null || req.harmlessPrompts().isEmpty())) {
                    body.put("useDefaultPrompts", true);
                }
                if (req.maxPrompts() != null) body.put("maxPrompts", req.maxPrompts());
            }
            case "PEFT_CREATE" -> {
                endpoint = stagingUrl + "/api/peft/create";
                body.put("baseModelId", req.baseModelId());
                body.put("peftType", req.peftType() != null ? req.peftType() : "LORA");
            }
            case "PEFT_MERGE" -> {
                endpoint = stagingUrl + "/api/peft/" + req.baseModelId() + "/merge";
            }
            case "ALIGN" -> {
                endpoint = stagingUrl + "/api/alignment/start";
                body.put("baseModelId", req.baseModelId());
                body.put("algorithm", req.alignmentAlgorithm() != null ? req.alignmentAlgorithm() : "DPO");
                if (datasetPath != null) body.put("datasetId", datasetPath);
                if (req.alignmentBeta() != null) body.put("beta", req.alignmentBeta());
            }
            case "DISTILL" -> {
                endpoint = stagingUrl + "/api/distillation/start";
                body.put("teacherModelId", req.teacherModelId());
                body.put("studentModelId", req.baseModelId());
                if (datasetPath != null) body.put("datasetId", datasetPath);
                if (req.distillationTemperature() != null) body.put("temperature", req.distillationTemperature());
                if (req.distillationAlpha() != null) body.put("alpha", req.distillationAlpha());
            }
            case "OPTIMIZE" -> {
                endpoint = stagingUrl + "/api/compiler/optimize";
                body.put("modelId", req.baseModelId());
                if (req.optimizationProfile() != null) body.put("profile", req.optimizationProfile());
            }
            case "EVALUATE" -> {
                endpoint = stagingUrl + "/api/evaluation/run";
                body.put("modelId", req.baseModelId());
                if (req.evalBenchmark() != null) body.put("benchmark", req.evalBenchmark());
            }
            default -> {
                endpoint = stagingUrl + "/api/training/start";
                body.put("modelId", req.baseModelId());
                if (datasetPath != null) body.put("datasetId", datasetPath);
                body.put("trainingType", req.peftType() != null && !"FULL".equalsIgnoreCase(req.peftType()) ? "LORA" : "FINETUNE");
                if (req.epochs() != null) body.put("epochs", req.epochs());
                if (req.batchSize() != null) body.put("batchSize", req.batchSize());
                if (req.learningRate() != null) body.put("learningRate", req.learningRate());
                if (req.maxSeqLength() != null) body.put("maxSeqLength", req.maxSeqLength());
                copyOpt(req.postTrainOptions(), body,
                        "maxTokensPerBatch", "maxTokens", "dspEnabled", "dspExecutionMode",
                        "bucketStrategy", "seqBucketSize", "dspPlanManagement", "maxCachedPlans");
            }
        }

        HttpRequest httpReq = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofMinutes(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                .build();
        HttpResponse<String> resp = client.send(httpReq, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("Model staging returned HTTP " + resp.statusCode() + " from " + endpoint + ": " + resp.body());
        }
        JsonNode parsed = MAPPER.readTree(resp.body());

        ObjectNode jobState = MAPPER.createObjectNode();
        jobState.put("ok", true);
        jobState.put("jobId", jobId);
        jobState.put("workflowType", normType);
        jobState.put("viaStaging", true);
        jobState.put("stagingUrl", stagingUrl);
        jobState.put("baseModelId", req.baseModelId());
        if (outputModelId != null) jobState.put("outputModelId", outputModelId);
        jobState.put("startedAt", Instant.now().toString());
        jobState.set("stagingResponse", parsed);

        String stagingOutDir = parsed.path("outputDir").asText("");
        if (!stagingOutDir.isBlank() && Files.isDirectory(Path.of(stagingOutDir))) {
            jobState.put("status", "COMPLETED");
            jobState.put("phase", "COMPLETED");
            jobState.put("progress", 100.0);
            jobState.put("outputDir", stagingOutDir);
            jobState.put("saveToCatalog", req.effectiveSaveToCatalog());
            maybeRegisterCatalogOutput(normHome, jobState);
        } else {
            jobState.put("status", parsed.path("status").asText("RUNNING"));
            jobState.put("phase", "STAGING_REMOTE");
            if (parsed.has("jobId")) {
                jobState.put("stagingJobId", parsed.path("jobId").asText());
            }
        }
        writeJobState(jobDir, jobState);
        return jobState;
    }

    private record ResolvedArtifact(Path modelFile, Path modelDir, Path tokenizerFile) {
    }

    private static ResolvedArtifact resolveLocalModelArtifact(Path kompileHome, Path installRoot, String modelIdOrPath) throws IOException {
        String clean = modelIdOrPath.trim();
        // 1. Direct file or directory path
        Path direct = Path.of(clean);
        if (Files.isRegularFile(direct)) {
            return new ResolvedArtifact(direct.toAbsolutePath().normalize(),
                    direct.toAbsolutePath().normalize().getParent(),
                    findTokenizerInDir(direct.toAbsolutePath().normalize().getParent()));
        }
        if (Files.isDirectory(direct)) {
            Path file = findModelWeightFile(direct);
            if (file != null) {
                return new ResolvedArtifact(file, direct.toAbsolutePath().normalize(), findTokenizerInDir(direct));
            }
        }

        // 2. LocalModelCatalog entry
        Optional<LocalModelCatalog.Entry> cat = LocalModelCatalog.find(kompileHome, clean);
        if (cat.isPresent()) {
            Path dir = Path.of(cat.get().path());
            Path file = !cat.get().modelFile().isBlank() ? dir.resolve(cat.get().modelFile()) : findModelWeightFile(dir);
            if (file != null && Files.isRegularFile(file)) {
                return new ResolvedArtifact(file, dir, findTokenizerInDir(dir));
            }
        }

        // 3. Installed models from LocalModelManagerService.list()
        ObjectNode list = LocalModelManagerService.list(kompileHome, installRoot);
        for (JsonNode n : list.path("models")) {
            if (clean.equalsIgnoreCase(n.path("id").asText(""))) {
                String pStr = n.path("path").asText("");
                if (!pStr.isBlank()) {
                    Path p = Path.of(pStr);
                    if (Files.isRegularFile(p)) {
                        return new ResolvedArtifact(p, p.getParent(), findTokenizerInDir(p.getParent()));
                    }
                    if (Files.isDirectory(p)) {
                        Path file = findModelWeightFile(p);
                        if (file != null) {
                            return new ResolvedArtifact(file, p, findTokenizerInDir(p));
                        }
                    }
                }
            }
        }

        // 4. KompileLocalServingBootstrap installed model path
        Path installed = KompileLocalServingBootstrap.installedModelPath(clean);
        if (installed != null) {
            if (Files.isRegularFile(installed)) {
                return new ResolvedArtifact(installed, installed.getParent(), findTokenizerInDir(installed.getParent()));
            }
            if (Files.isDirectory(installed)) {
                Path file = findModelWeightFile(installed);
                if (file != null) {
                    return new ResolvedArtifact(file, installed, findTokenizerInDir(installed));
                }
            }
        }

        throw new IOException("Local model not found in catalog or cache: '" + modelIdOrPath
                + "'. Run 'kompile local-models list' to see installed models or pass a local .sdz/.fb/.gguf path.");
    }

    private static Path findModelWeightFile(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) return null;
        List<Path> files;
        try (Stream<Path> s = Files.walk(dir, 2)) {
            files = s.filter(Files::isRegularFile).sorted().toList();
        }
        for (String ext : List.of(".sdz", ".fb", ".gguf", ".safetensors")) {
            for (Path f : files) {
                String lower = f.getFileName().toString().toLowerCase(Locale.ROOT);
                if (lower.endsWith(ext) && !lower.contains("mmproj")) {
                    return f;
                }
            }
        }
        return null;
    }

    private static Path findTokenizerInDir(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return null;
        for (String name : List.of("tokenizer.json", "tokenizer.model")) {
            Path p = dir.resolve(name);
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }

    private static List<String> buildWorkerCommand(Path kompileHome,
                                                   Path installRoot,
                                                   Path argsFile,
                                                   WorkflowRequest req) throws IOException {
        return KompileLocalServingBootstrap.buildLocalRuntimeWorkerCommand(
                kompileHome,
                installRoot,
                WORKFLOW_MAIN_CLASS,
                argsFile,
                req != null ? req.heapSize() : null,
                req != null ? req.javaExecutable() : null,
                req != null ? req.placement() : null);
    }

    /** Exports Kompile chat session transcripts under {@code ~/.kompile/sessions} to JSONL for fine-tuning, preserving tool calls &amp; thinking blocks. */
    static Path exportSessionsToJsonl(Path kompileHome, String sessionSelector, Path outputFile) throws IOException {
        List<ObjectNode> rows = PostTrainDatasetService.extractSessionsRows(
                kompileHome, sessionSelector, true, true, true);
        if (rows.isEmpty()) {
            throw new IOException("No user/assistant conversation turns found to export from sessions (" + sessionSelector + ").");
        }
        Files.createDirectories(outputFile.getParent());
        try (BufferedWriter out = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8)) {
            for (ObjectNode row : rows) {
                out.write(MAPPER.writeValueAsString(row));
                out.newLine();
            }
        }
        return outputFile;
    }

    private static ObjectNode buildSubprocessArgsJson(Path normHome,
                                                      Path normInstall,
                                                      String jobId,
                                                      String normType,
                                                      WorkflowRequest req,
                                                      ResolvedArtifact base,
                                                      ResolvedArtifact teacher,
                                                      ResolvedArtifact reward,
                                                      String datasetPath,
                                                      String outputModelId,
                                                      Path outputDir) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("jobId", jobId);
        root.put("workflowType", normType);
        root.put("baseModelId", req.baseModelId());
        root.put("baseModelPath", base.modelFile().toString());
        if (base.modelDir() != null) root.put("baseModelDir", base.modelDir().toString());
        if (base.tokenizerFile() != null) root.put("tokenizerPath", base.tokenizerFile().toString());
        if (teacher != null) {
            root.put("teacherModelId", req.teacherModelId());
            root.put("teacherModelPath", teacher.modelFile().toString());
        }
        if (reward != null) {
            root.put("rewardModelId", req.rewardModelId());
            root.put("rewardModelPath", reward.modelFile().toString());
        }
        if (datasetPath != null && !datasetPath.isBlank()) {
            root.put("datasetPath", datasetPath);
        }
        if (outputModelId != null) root.put("outputModelId", outputModelId);
        if (outputDir != null) root.put("outputDir", outputDir.toString());
        root.put("saveFormat", req.saveFormat() != null && !req.saveFormat().isBlank() ? req.saveFormat() : "sdz");
        root.put("mergeAdapter", req.effectiveMergeAdapter());
        if (req.peftType() != null && !req.peftType().isBlank()) {
            root.put("peftType", req.peftType().trim().toUpperCase(Locale.ROOT));
        }

        ObjectNode peftCfg = root.putObject("peftConfig");
        if (req.peftType() != null) peftCfg.put("peftType", req.peftType().trim().toUpperCase(Locale.ROOT));
        if (req.loraRank() != null) peftCfg.put("rank", req.loraRank());
        if (req.loraAlpha() != null) peftCfg.put("alpha", req.loraAlpha());

        ObjectNode trainCfg = root.putObject("trainingConfig");
        if (req.epochs() != null) trainCfg.put("epochs", req.epochs());
        if (req.batchSize() != null) trainCfg.put("batchSize", req.batchSize());
        if (req.learningRate() != null) trainCfg.put("learningRate", req.learningRate());
        if (req.optimizer() != null && !req.optimizer().isBlank()) trainCfg.put("optimizer", req.optimizer());
        if (req.maxSeqLength() != null) trainCfg.put("maxSeqLength", req.maxSeqLength());
        Map<String, Object> pt = req.postTrainOptions() != null ? req.postTrainOptions() : Map.of();
        if (pt.get("datasetFormat") != null && !String.valueOf(pt.get("datasetFormat")).isBlank()) {
            root.put("datasetFormat", String.valueOf(pt.get("datasetFormat")).trim());
        }
        copyOpt(pt, trainCfg, "chatTemplate", "maskPromptTokens", "lrSchedule", "warmupRatio",
                "gradientAccumulationSteps", "maxGradNorm", "weightDecay", "valSplitRatio",
                "evalEverySteps", "saveEverySteps", "maxSamples", "deduplicate", "seed",
                "memmapTokenWidth",
                "maxTokensPerBatch", "maxTokens", "dspEnabled", "dspExecutionMode",
                "bucketStrategy", "seqBucketSize", "dspPlanManagement", "planManagement", "maxCachedPlans");

        ObjectNode ablitCfg = root.putObject("abliterationConfig");
        if (req.abliterationMethod() != null) ablitCfg.put("method", req.abliterationMethod());
        if (req.layerSelection() != null) ablitCfg.put("layerSelectionStrategy", req.layerSelection());
        if (req.topK() != null) ablitCfg.put("topK", req.topK());
        if (req.ablationStrength() != null) ablitCfg.put("ablationStrength", req.ablationStrength());
        if (req.winsorize() != null) ablitCfg.put("winsorize", req.winsorize());
        if (req.maxPrompts() != null) ablitCfg.put("maxPrompts", req.maxPrompts());

        if (req.harmfulPrompts() != null && !req.harmfulPrompts().isEmpty()) {
            root.set("harmfulPrompts", MAPPER.valueToTree(req.harmfulPrompts()));
        }
        if (req.harmlessPrompts() != null && !req.harmlessPrompts().isEmpty()) {
            root.set("harmlessPrompts", MAPPER.valueToTree(req.harmlessPrompts()));
        }
        if (req.harmfulPromptsFile() != null && !req.harmfulPromptsFile().isBlank()) {
            root.put("harmfulPromptsFile", req.harmfulPromptsFile());
        }
        if (req.harmlessPromptsFile() != null && !req.harmlessPromptsFile().isBlank()) {
            root.put("harmlessPromptsFile", req.harmlessPromptsFile());
        }

        ObjectNode alignCfg = root.putObject("alignmentConfig");
        if (req.alignmentAlgorithm() != null) alignCfg.put("algorithm", req.alignmentAlgorithm());
        if (req.alignmentBeta() != null) alignCfg.put("beta", req.alignmentBeta());
        // Resolve managed RL Environment spec first so inline postTrainOptions can override individual knobs
        Object rawEnvId = pt.get("envId");
        if (rawEnvId != null && !String.valueOf(rawEnvId).isBlank()) {
            PostTrainEnvironmentService envSvc = new PostTrainEnvironmentService(normHome.resolve("local-models"));
            Map<String, Object> envSpec = envSvc.getEnvironment(String.valueOf(rawEnvId).trim());
            if (envSpec != null && !envSpec.isEmpty()) {
                alignCfg.set("environment", MAPPER.valueToTree(envSpec));
                copyOpt(envSpec, alignCfg, "envType", "maxTurns", "gamma", "rlEpochs",
                        "dynamicSampling", "maskTruncatedCompletions", "overlongPenalty",
                        "parallelRollouts", "replayBufferSize", "curriculumEnabled",
                        "httpUrl", "mcpUrl", "mcpCommand", "workspacePath", "useBubblewrap",
                        "disableNetwork", "commandTimeoutSeconds", "verifyCommand", "rubric");
            }
        }
        copyOpt(pt, alignCfg, "variant", "alignmentVariant", "labelSmoothing", "simpoGamma", "orpoLambda",
                "lossAversion", "klPenalty", "clipEpsilon", "clipEpsilonHigh", "groupSize", "maxNewTokens",
                "temperature", "verifierType", "verifierPattern", "verifierCommand",
                "envId", "envType", "maxTurns", "gamma", "rlEpochs", "dynamicSampling",
                "maxResampleAttempts", "maskTruncatedCompletions", "overlongPenalty",
                "parallelRollouts", "replayBufferSize", "curriculumEnabled",
                "httpUrl", "mcpUrl", "mcpCommand", "workspacePath", "useBubblewrap",
                "disableNetwork", "commandTimeoutSeconds", "verifyCommand", "rubric", "environment",
                "trajectoriesOutputPath");
        if (alignCfg.has("alignmentVariant") && !alignCfg.has("variant")) {
            alignCfg.set("variant", alignCfg.get("alignmentVariant"));
        }

        ObjectNode distillCfg = root.putObject("distillationConfig");
        if (req.distillationTemperature() != null) distillCfg.put("temperature", req.distillationTemperature());
        if (req.distillationAlpha() != null) distillCfg.put("alpha", req.distillationAlpha());
        copyOpt(pt, distillCfg, "temperatureAnnealing", "initialTemperature", "finalTemperature");

        ObjectNode optCfg = root.putObject("optimizationConfig");
        if (req.optimizationProfile() != null) optCfg.put("profile", req.optimizationProfile());
        if (req.optimizationDtype() != null) optCfg.put("dtype", req.optimizationDtype());

        ObjectNode evalCfg = root.putObject("evaluationConfig");
        if (req.evalBenchmark() != null) evalCfg.put("benchmark", req.evalBenchmark());
        if (req.evalLimit() != null) evalCfg.put("limit", req.evalLimit());
        copyOpt(pt, evalCfg, "chatTemplate", "maxNewTokens", "contextLength", "stride",
                "verifierType", "verifierPattern", "verifierCommand", "compareBaseModelId");
        Object cmpId = pt.get("compareBaseModelId");
        if (cmpId != null && !String.valueOf(cmpId).isBlank()) {
            try {
                ResolvedArtifact cmpArt = resolveLocalModelArtifact(normHome, normInstall, String.valueOf(cmpId).trim());
                evalCfg.put("compareBaseModelPath", cmpArt.modelFile().toString());
            } catch (Exception ignored) {
                // Best effort; subprocess skips comparison if path absent
            }
        }

        if (!pt.isEmpty()) {
            root.set("options", MAPPER.valueToTree(pt));
        }
        return root;
    }

    private static void copyOpt(Map<String, Object> src, ObjectNode dst, String... keys) {
        if (src == null || src.isEmpty()) return;
        for (String k : keys) {
            Object v = src.get(k);
            if (v != null && !(v instanceof String s && s.isBlank())) {
                dst.set(k, MAPPER.valueToTree(v));
            }
        }
    }

    /**
     * Compares 2 or more workflow runs side-by-side (hyperparams, metrics, eval scores, and sample outputs).
     */
    public static ObjectNode compareJobs(Path kompileHome, List<String> jobIds) throws IOException {
        if (jobIds == null || jobIds.isEmpty()) {
            throw new IllegalArgumentException("At least one jobId is required for comparison");
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        ArrayNode runs = out.putArray("runs");
        for (String id : jobIds) {
            if (id == null || id.isBlank()) continue;
            try {
                ObjectNode job = getJob(kompileHome, id.trim(), 0);
                ObjectNode summary = MAPPER.createObjectNode();
                summary.put("jobId", job.path("jobId").asText(id.trim()));
                summary.put("workflowType", job.path("workflowType").asText(""));
                summary.put("status", job.path("status").asText(""));
                summary.put("baseModelId", job.path("baseModelId").asText(""));
                summary.put("outputModelId", job.path("outputModelId").asText(""));
                summary.put("startedAt", job.path("startedAt").asText(""));
                summary.put("finishedAt", job.path("finishedAt").asText(""));
                if (job.has("loss")) summary.put("loss", job.path("loss").asDouble());
                if (job.has("metrics")) summary.set("metrics", job.get("metrics"));
                if (job.has("metricsHistory")) summary.set("metricsHistory", job.get("metricsHistory"));
                if (job.has("stages")) summary.set("stages", job.get("stages"));
                runs.add(summary);
            } catch (Exception ignored) {
                // skip unknown job id
            }
        }
        out.put("count", runs.size());
        return out;
    }

    public static ObjectNode listEnvironments(Path kompileHome) {
        PostTrainEnvironmentService svc = new PostTrainEnvironmentService(kompileHome.resolve("local-models"));
        List<Map<String, Object>> envs = svc.listEnvironments();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.set("environments", MAPPER.valueToTree(envs));
        out.set("presets", MAPPER.valueToTree(PostTrainEnvironmentService.environmentPresets()));
        out.set("environmentTypes", MAPPER.valueToTree(PostTrainEnvironmentService.environmentTypes()));
        out.set("rubricCriterionTypes", MAPPER.valueToTree(PostTrainEnvironmentService.rubricCriterionTypes()));
        out.put("count", envs.size());
        return out;
    }

    @SuppressWarnings("unchecked")
    public static ObjectNode saveEnvironment(Path kompileHome, JsonNode spec) throws IOException {
        if (spec == null || !spec.isObject()) {
            throw new IllegalArgumentException("Environment JSON spec is required");
        }
        PostTrainEnvironmentService svc = new PostTrainEnvironmentService(kompileHome.resolve("local-models"));
        Map<String, Object> saved = svc.saveEnvironment(MAPPER.convertValue(spec, LinkedHashMap.class));
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.set("environment", MAPPER.valueToTree(saved));
        return out;
    }

    public static ObjectNode deleteEnvironment(Path kompileHome, String envId) throws IOException {
        PostTrainEnvironmentService svc = new PostTrainEnvironmentService(kompileHome.resolve("local-models"));
        boolean deleted = svc.deleteEnvironment(envId);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("envId", envId);
        out.put("deleted", deleted);
        return out;
    }

    @SuppressWarnings("unchecked")
    public static ObjectNode testEnvironment(Path kompileHome, JsonNode request) {
        PostTrainEnvironmentService svc = new PostTrainEnvironmentService(kompileHome.resolve("local-models"));
        Map<String, Object> reqMap = request != null && request.isObject()
                ? MAPPER.convertValue(request, LinkedHashMap.class)
                : Map.of();
        Map<String, Object> res = svc.testEnvironment(reqMap);
        return (ObjectNode) MAPPER.valueToTree(res);
    }

    /**
     * Returns captured multi-turn rollout trajectories for a completed or running RLVR/RLE job
     * (from {@code trajectories.json} if persisted on disk, else from {@code metrics.recentTrajectories}).
     */
    public static ObjectNode getJobTrajectories(Path kompileHome, String jobId) throws IOException {
        ObjectNode job = getJob(kompileHome, jobId, 0);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("jobId", job.path("jobId").asText(jobId));
        out.put("workflowType", job.path("workflowType").asText(""));
        out.put("status", job.path("status").asText(""));

        JsonNode metrics = job.path("metrics");
        String trajPathStr = metrics.path("trajectoriesPath").asText("");
        JsonNode trajectories = null;
        if (!trajPathStr.isBlank()) {
            Path p = Path.of(trajPathStr);
            if (Files.isRegularFile(p)) {
                trajectories = MAPPER.readTree(p.toFile());
            }
        }
        if (trajectories == null && metrics.has("recentTrajectories")) {
            trajectories = metrics.get("recentTrajectories");
        }
        if (trajectories == null) {
            trajectories = MAPPER.createArrayNode();
        }
        out.set("trajectories", trajectories);
        out.put("count", trajectories.isArray() ? trajectories.size() : 0);
        if (metrics.has("criterionAverages")) out.set("criterionAverages", metrics.get("criterionAverages"));
        if (metrics.has("envType")) out.put("envType", metrics.path("envType").asText(""));
        if (metrics.has("meanTurns")) out.put("meanTurns", metrics.path("meanTurns").asDouble());
        if (metrics.has("truncationRate")) out.put("truncationRate", metrics.path("truncationRate").asDouble());
        if (metrics.has("skippedZeroVarGroups")) out.put("skippedZeroVarGroups", metrics.path("skippedZeroVarGroups").asLong());
        return out;
    }

    /**
     * Orchestrates a multi-stage post-training pipeline (e.g. SFT -&gt; Eval Gate -&gt; DPO/GRPO -&gt; Eval Gate -&gt; Optimize),
     * chaining each stage's output model into the next stage and enforcing optional eval regression gates.
     */
    public static ObjectNode startPipeline(Path kompileHome,
                                           Path installRoot,
                                           JsonNode pipelineSpec) throws IOException {
        if (pipelineSpec == null || !pipelineSpec.isObject()) {
            throw new IllegalArgumentException("Pipeline spec object is required");
        }
        String baseModelId = pipelineSpec.path("baseModelId").asText("").trim();
        if (baseModelId.isBlank()) {
            throw new IllegalArgumentException("Pipeline requires baseModelId");
        }
        JsonNode stagesNode = pipelineSpec.path("stages");
        if (!stagesNode.isArray() || stagesNode.isEmpty()) {
            throw new IllegalArgumentException("Pipeline requires at least one stage");
        }
        String pipelineName = pipelineSpec.path("name").asText("posttrain-recipe").trim();
        boolean dryRun = pipelineSpec.path("dryRun").asBoolean(false);
        boolean saveToCatalog = pipelineSpec.path("saveToCatalog").asBoolean(true);

        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath());
        Path normInstall = SafePaths.resolveTrustedPrefix(installRoot != null ? installRoot : normHome);

        String jobId = "wf-pipeline-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        Path dir = jobDir(normHome, jobId);
        Files.createDirectories(dir);

        ObjectNode jobState = MAPPER.createObjectNode();
        jobState.put("ok", true);
        jobState.put("jobId", jobId);
        jobState.put("workflowType", "PIPELINE");
        jobState.put("pipelineName", pipelineName);
        jobState.put("baseModelId", baseModelId);
        jobState.put("status", dryRun ? "COMPLETED" : "RUNNING");
        jobState.put("phase", dryRun ? "DRY_RUN" : "STAGE_1");
        jobState.put("progress", dryRun ? 100.0 : 0.0);
        jobState.put("dryRun", dryRun);
        jobState.put("saveToCatalog", saveToCatalog);
        jobState.put("startedAt", Instant.now().toString());
        ArrayNode stageStates = jobState.putArray("stages");
        for (int i = 0; i < stagesNode.size(); i++) {
            JsonNode st = stagesNode.get(i);
            ObjectNode ss = stageStates.addObject();
            ss.put("index", i);
            ss.put("name", st.path("name").asText("Stage " + (i + 1)));
            ss.put("workflowType", st.path("workflowType").asText("finetune"));
            ss.put("status", dryRun ? "VALIDATED" : "PENDING");
        }
        if (dryRun) {
            jobState.put("finishedAt", Instant.now().toString());
            jobState.put("message", "Dry-run validated " + stagesNode.size() + "-stage post-training pipeline.");
            writeJobState(dir, jobState);
            return jobState;
        }
        writeJobState(dir, jobState);

        Thread runner = new Thread(() -> {
            String currentModelId = baseModelId;
            try {
                for (int i = 0; i < stagesNode.size(); i++) {
                    JsonNode st = stagesNode.get(i);
                    ObjectNode ss = (ObjectNode) stageStates.get(i);
                    String stageWf = st.path("workflowType").asText("finetune");
                    ss.put("status", "RUNNING");
                    ss.put("baseModelId", currentModelId);
                    jobState.put("phase", "STAGE_" + (i + 1) + "_" + stageWf.toUpperCase(Locale.ROOT));
                    jobState.put("progress", (100.0 * i) / stagesNode.size());
                    writeJobState(dir, jobState);

                    Map<String, Object> opts = new LinkedHashMap<>();
                    st.fields().forEachRemaining(e -> opts.put(e.getKey(), MAPPER.convertValue(e.getValue(), Object.class)));
                    if ("evaluate".equalsIgnoreCase(stageWf) && !opts.containsKey("compareBaseModelId")) {
                        opts.put("compareBaseModelId", baseModelId);
                    }

                    WorkflowRequest stageReq = new WorkflowRequest(
                            stageWf,
                            currentModelId,
                            textOrNull(st, "outputModelId"),
                            textOrNull(st, "teacherModelId"),
                            textOrNull(st, "rewardModelId"),
                            textOrNull(st, "datasetPath"),
                            textOrNull(st, "fromSessions"),
                            textOrNull(st, "peftType"),
                            intOrNull(st, "loraRank"),
                            doubleOrNull(st, "loraAlpha"),
                            st.has("mergeAdapter") ? st.get("mergeAdapter").asBoolean() : true,
                            intOrNull(st, "epochs"),
                            intOrNull(st, "batchSize"),
                            doubleOrNull(st, "learningRate"),
                            textOrNull(st, "optimizer"),
                            intOrNull(st, "maxSeqLength"),
                            textOrNull(st, "abliterationMethod"),
                            textOrNull(st, "layerSelection"),
                            intOrNull(st, "topK"),
                            doubleOrNull(st, "ablationStrength"),
                            st.has("winsorize") ? st.get("winsorize").asBoolean() : null,
                            textOrNull(st, "harmfulPromptsFile"),
                            textOrNull(st, "harmlessPromptsFile"),
                            null, null,
                            intOrNull(st, "maxPrompts"),
                            textOrNull(st, "alignmentAlgorithm"),
                            doubleOrNull(st, "alignmentBeta"),
                            doubleOrNull(st, "distillationTemperature"),
                            doubleOrNull(st, "distillationAlpha"),
                            textOrNull(st, "optimizationProfile"),
                            textOrNull(st, "optimizationDtype"),
                            textOrNull(st, "evalBenchmark"),
                            intOrNull(st, "evalLimit"),
                            textOrNull(st, "saveFormat"),
                            saveToCatalog,
                            st.path("viaStaging").asBoolean(false),
                            true, // wait for each stage synchronously inside pipeline thread
                            false,
                            null, null, null, null, null,
                            opts
                    );

                    ObjectNode stageRes = startWorkflow(normHome, normInstall, stageReq, null);
                    ss.put("jobId", stageRes.path("jobId").asText(""));
                    ss.put("status", stageRes.path("status").asText("FAILED"));
                    if (stageRes.has("outputModelId")) {
                        String produced = stageRes.path("outputModelId").asText("");
                        ss.put("outputModelId", produced);
                        if (!produced.isBlank()) {
                            currentModelId = produced;
                            jobState.put("outputModelId", produced);
                        }
                    }
                    if (stageRes.has("metrics")) ss.set("metrics", stageRes.get("metrics"));

                    if (!"COMPLETED".equalsIgnoreCase(stageRes.path("status").asText())) {
                        String err = stageRes.path("error").asText("Stage " + (i + 1) + " failed");
                        ss.put("error", err);
                        jobState.put("status", "FAILED");
                        jobState.put("phase", "FAILED");
                        jobState.put("error", "Pipeline failed at stage " + (i + 1) + " (" + ss.path("name").asText() + "): " + err);
                        jobState.put("finishedAt", Instant.now().toString());
                        writeJobState(dir, jobState);
                        return;
                    }

                    // Optional regression gate on evaluation stages
                    JsonNode metrics = stageRes.path("metrics");
                    String gateFail = checkEvalGate(st, metrics);
                    if (gateFail != null) {
                        ss.put("gatePassed", false);
                        ss.put("gateReason", gateFail);
                        jobState.put("status", "FAILED");
                        jobState.put("phase", "GATE_FAILED");
                        jobState.put("error", "Eval regression gate failed at stage " + (i + 1) + ": " + gateFail);
                        jobState.put("finishedAt", Instant.now().toString());
                        writeJobState(dir, jobState);
                        return;
                    }
                    ss.put("gatePassed", true);
                    writeJobState(dir, jobState);
                }

                jobState.put("status", "COMPLETED");
                jobState.put("phase", "COMPLETED");
                jobState.put("progress", 100.0);
                jobState.put("outputModelId", currentModelId);
                jobState.put("deployable", true);
                jobState.put("finishedAt", Instant.now().toString());
                writeJobState(dir, jobState);
            } catch (Exception e) {
                jobState.put("status", "FAILED");
                jobState.put("phase", "FAILED");
                jobState.put("error", e.getMessage() != null ? e.getMessage() : e.toString());
                jobState.put("finishedAt", Instant.now().toString());
                try { writeJobState(dir, jobState); } catch (IOException ignored) {}
            }
        }, "kompile-posttrain-pipeline-" + jobId);
        runner.setDaemon(true);
        runner.start();
        return jobState;
    }

    private static String checkEvalGate(JsonNode stageSpec, JsonNode metrics) {
        if (stageSpec.has("minPassRate") && stageSpec.get("minPassRate").isNumber() && metrics.has("passRate")) {
            double req = stageSpec.get("minPassRate").asDouble();
            double got = metrics.path("passRate").asDouble();
            if (got < req) return String.format(Locale.ROOT, "passRate %.3f < threshold %.3f", got, req);
        }
        if (stageSpec.has("minAccuracy") && stageSpec.get("minAccuracy").isNumber() && metrics.has("accuracy")) {
            double req = stageSpec.get("minAccuracy").asDouble();
            double got = metrics.path("accuracy").asDouble();
            if (got < req) return String.format(Locale.ROOT, "accuracy %.3f < threshold %.3f", got, req);
        }
        if (stageSpec.has("maxPerplexity") && stageSpec.get("maxPerplexity").isNumber() && metrics.has("perplexity")) {
            double req = stageSpec.get("maxPerplexity").asDouble();
            double got = metrics.path("perplexity").asDouble();
            if (got > req) return String.format(Locale.ROOT, "perplexity %.3f > max %.3f", got, req);
        }
        return null;
    }

    private static String textOrNull(JsonNode n, String field) {
        JsonNode c = n.get(field);
        return (c != null && c.isTextual() && !c.asText().isBlank()) ? c.asText().trim() : null;
    }

    private static Integer intOrNull(JsonNode n, String field) {
        JsonNode c = n.get(field);
        return (c != null && c.isNumber()) ? c.asInt() : null;
    }

    private static Double doubleOrNull(JsonNode n, String field) {
        JsonNode c = n.get(field);
        return (c != null && c.isNumber()) ? c.asDouble() : null;
    }

    private static void writeJobState(Path dir, ObjectNode state) throws IOException {
        Files.createDirectories(dir);
        Path target = dir.resolve("job.json");
        Path tmp = Files.createTempFile(dir, ".job-", ".tmp");
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), state);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static ObjectNode workflowSpec(String id, String label, String description,
                                           boolean requiresDataset, boolean supportsPeft,
                                           boolean supportsTeacher, boolean supportsReward,
                                           boolean producesModel, String defaultSuffix) {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("id", id);
        n.put("label", label);
        n.put("description", description);
        n.put("requiresDataset", requiresDataset);
        n.put("supportsPeft", supportsPeft);
        n.put("supportsTeacher", supportsTeacher);
        n.put("supportsReward", supportsReward);
        n.put("producesModel", producesModel);
        n.put("defaultOutputSuffix", defaultSuffix);
        return n;
    }

    public static String canonicalWorkflowType(String raw) {
        String norm = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        return switch (norm) {
            case "FINETUNE", "FINE_TUNE", "SFT", "LORA" -> "FINETUNE";
            case "ABLITERATE", "ABLITERATION" -> "ABLITERATE";
            case "ALIGN", "ALIGNMENT", "DPO", "ORPO", "KTO", "SIMPO", "GRPO", "DRGRPO", "DAPO", "GSPO", "PPO" -> "ALIGN";
            case "DISTILL", "DISTILLATION" -> "DISTILL";
            case "LASTKV", "LAST_KV" -> "LASTKV";
            case "LASTKV_MERGE", "NULLSPACE_MERGE", "MODEL_MERGE" -> "LASTKV_MERGE";
            case "VLM_FINETUNE", "VLM", "VLM_SFT" -> "VLM_FINETUNE";
            case "ASR_FINETUNE", "ASR", "ASR_SFT" -> "ASR_FINETUNE";
            case "TTS_FINETUNE", "TTS_SFT" -> "TTS_FINETUNE";
            case "PEFT_CREATE", "CREATE_PEFT" -> "PEFT_CREATE";
            case "PEFT_MERGE", "MERGE_PEFT", "MERGE_ADAPTER" -> "PEFT_MERGE";
            case "OPTIMIZE", "QUANTIZE", "COMPILE" -> "OPTIMIZE";
            case "PRETRAIN", "CONTINUED_PRETRAINING" -> "PRETRAIN";
            case "EVALUATE", "EVAL" -> "EVALUATE";
            default -> throw new IllegalArgumentException(
                    "Unsupported workflow '" + raw + "' (expected: finetune, abliterate, align, distill, lastkv, lastkv-merge, vlm-finetune, asr-finetune, tts-finetune, peft-create, peft-merge, optimize, pretrain, evaluate)");
        };
    }

    private static boolean requiresDataset(String type) {
        return "FINETUNE".equals(type) || "ALIGN".equals(type) || "DISTILL".equals(type)
                || "PRETRAIN".equals(type) || "VLM_FINETUNE".equals(type)
                || "ASR_FINETUNE".equals(type) || "TTS_FINETUNE".equals(type);
    }

    private static boolean producesModel(String type) {
        return !"EVALUATE".equals(type);
    }

    private static String resolveOutputModelId(String normType, WorkflowRequest req) {
        if (req.outputModelId() != null && !req.outputModelId().isBlank()) {
            return req.outputModelId().trim();
        }
        String base = LocalModelCatalog.sanitizeModelId(req.baseModelId());
        return switch (normType) {
            case "FINETUNE" -> (req.peftType() != null && !"FULL".equalsIgnoreCase(req.peftType()))
                    ? base + "-" + req.peftType().trim().toLowerCase(Locale.ROOT)
                    : base + "-finetuned";
            case "ABLITERATE" -> base + "-abliterated";
            case "ALIGN" -> base + "-" + (req.alignmentAlgorithm() != null
                    ? req.alignmentAlgorithm().trim().toLowerCase(Locale.ROOT) : "aligned");
            case "DISTILL" -> base + "-distilled";
            case "LASTKV" -> base + "-lastkv";
            case "LASTKV_MERGE" -> base + "-lastkv-merged";
            case "VLM_FINETUNE" -> base + "-vlm-finetuned";
            case "ASR_FINETUNE" -> base + "-asr-finetuned";
            case "TTS_FINETUNE" -> base + "-tts-finetuned";
            case "PEFT_CREATE" -> base + "-peft-" + (req.peftType() != null
                    ? req.peftType().trim().toLowerCase(Locale.ROOT) : "lora");
            case "PEFT_MERGE" -> base + "-merged";
            case "OPTIMIZE" -> base + "-opt-" + (req.optimizationDtype() != null && !req.optimizationDtype().isBlank()
                    ? req.optimizationDtype().trim().toLowerCase(Locale.ROOT)
                    : (req.optimizationProfile() != null ? req.optimizationProfile().trim().toLowerCase(Locale.ROOT) : "default"));
            case "PRETRAIN" -> base + "-pretrained";
            default -> base + "-output";
        };
    }

    public record SlashOutcome(boolean ok, String text, ObjectNode data) {
    }

    /** Shared implementation of the {@code /model-workflows} slash command for terminal and web chat. */
    public static SlashOutcome handleSlashCommand(String rest, Path kompileHome, Path installRoot) {
        String trimmed = rest == null ? "" : rest.trim();
        String[] parts = trimmed.isEmpty() ? new String[0] : trimmed.split("\\s+");
        String sub = parts.length == 0 ? "jobs" : parts[0].toLowerCase(Locale.ROOT);
        try {
            return switch (sub) {
                case "catalog", "list", "help" -> {
                    ObjectNode cat = catalog(kompileHome, installRoot);
                    yield new SlashOutcome(true, formatWorkflowCatalogText(cat), cat);
                }
                case "jobs" -> {
                    String filter = parts.length > 1 ? parts[1] : "all";
                    ObjectNode jobs = listJobs(kompileHome, filter);
                    String text = jobs.path("count").asInt(0) == 0
                            ? formatWorkflowCatalogText(catalog(kompileHome, installRoot)) + "\n" + formatJobsText(jobs)
                            : formatJobsText(jobs);
                    yield new SlashOutcome(true, text, jobs);
                }
                case "status", "job" -> {
                    if (parts.length < 2) {
                        yield new SlashOutcome(false, "Usage: /model-workflows status <job-id>", null);
                    }
                    ObjectNode job = getJob(kompileHome, parts[1], 30);
                    String text = String.format(Locale.ROOT,
                            "Job %s [%s] %s (%s -> %s) %.0f%%%s",
                            job.path("jobId").asText(),
                            job.path("status").asText(),
                            job.path("workflowType").asText(),
                            job.path("baseModelId").asText(),
                            job.path("outputModelId").asText("-"),
                            job.path("progress").asDouble(0.0),
                            job.has("error") ? " — " + job.path("error").asText() : "");
                    yield new SlashOutcome(true, text, job);
                }
                case "cancel" -> {
                    if (parts.length < 2) {
                        yield new SlashOutcome(false, "Usage: /model-workflows cancel <job-id>", null);
                    }
                    ObjectNode cancelled = cancelJob(kompileHome, parts[1]);
                    yield new SlashOutcome(true, cancelled.path("message").asText("Cancelled."), cancelled);
                }
                default -> new SlashOutcome(false,
                        "Usage: /model-workflows [catalog | jobs [status] | status <job-id> | cancel <job-id>]", null);
            };
        } catch (Exception e) {
            return new SlashOutcome(false, "Model workflows error: " + e.getMessage(), null);
        }
    }

    /** Human-readable summary for CLI text mode. */
    public static String formatWorkflowCatalogText(ObjectNode catalog) {
        StringBuilder sb = new StringBuilder();
        sb.append("Model Workflows (local-runtime: ")
                .append(catalog.path("localRuntimeInstalled").asBoolean() ? "ready" : "missing")
                .append(", staging: ")
                .append(catalog.path("stagingHealthy").asBoolean() ? "online" : "offline")
                .append(", catalog models: ")
                .append(catalog.path("catalogCount").asInt(0))
                .append(")\n");
        for (JsonNode w : catalog.path("workflows")) {
            sb.append("  ").append(String.format("%-12s", w.path("id").asText()))
                    .append(" — ").append(w.path("label").asText())
                    .append("\n               ").append(w.path("description").asText()).append("\n");
        }
        return sb.toString();
    }

    public static String formatJobsText(ObjectNode jobsResp) {
        StringBuilder sb = new StringBuilder();
        JsonNode arr = jobsResp.path("jobs");
        if (!arr.isArray() || arr.isEmpty()) {
            return "No model workflow jobs found.\n";
        }
        sb.append("Model Workflow Jobs (").append(arr.size()).append("):\n");
        for (JsonNode j : arr) {
            sb.append("  ").append(j.path("jobId").asText())
                    .append("  [").append(j.path("status").asText()).append("]")
                    .append("  ").append(j.path("workflowType").asText())
                    .append("  ").append(j.path("baseModelId").asText());
            if (!j.path("outputModelId").asText("").isBlank()) {
                sb.append(" -> ").append(j.path("outputModelId").asText());
            }
            sb.append(String.format(Locale.ROOT, " (%.0f%%)", j.path("progress").asDouble(0.0)));
            if (j.has("loss")) {
                sb.append(String.format(Locale.ROOT, " loss=%.4f", j.path("loss").asDouble()));
            }
            sb.append("\n");
        }
        return sb.toString();
    }
}
