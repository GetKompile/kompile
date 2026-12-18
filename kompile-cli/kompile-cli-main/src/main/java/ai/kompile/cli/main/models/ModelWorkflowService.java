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
            "FULL", "LORA", "QLORA", "DORA", "ADALORA", "DYLORA", "IA3", "PROMPT_TUNING", "PREFIX_TUNING");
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
            "perplexity", "mmlu", "gsm8k", "arc", "hellaswag", "truthfulqa", "winogrande", "custom");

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
            Map<String, String> environment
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
                "Supervised fine-tuning (full weights or LoRA/QLoRA/DoRA/AdaLoRA/DyLoRA/IA3) on JSONL datasets or Kompile chat sessions.",
                true, true, false, false, true, "-finetuned"));
        workflows.add(workflowSpec("abliterate", "Abliterate (Refusal Removal)",
                "Training-free weight orthogonalization along computed refusal directions using built-in or custom harmful/harmless prompt sets.",
                false, false, false, false, true, "-abliterated"));
        workflows.add(workflowSpec("align", "Align (DPO / ORPO / GRPO / KTO / SimPO)",
                "Preference & reinforcement alignment on chosen/rejected datasets with optional PEFT adapters.",
                true, true, false, true, true, "-aligned"));
        workflows.add(workflowSpec("distill", "Knowledge Distillation",
                "Distill a larger teacher model into a smaller local student model using soft-target KL blending.",
                true, true, true, false, true, "-distilled"));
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
                "Domain-adapt a local model on raw text or JSONL corpora before instruction fine-tuning.",
                true, false, false, false, true, "-pretrained"));
        workflows.add(workflowSpec("evaluate", "Evaluate Local Model",
                "Measure perplexity or benchmark/dataset loss on any local catalog model for before/after comparison.",
                false, false, false, false, false, ""));

        out.set("peftTypes", MAPPER.valueToTree(PEFT_TYPES));
        out.set("alignmentAlgorithms", MAPPER.valueToTree(ALIGNMENT_ALGORITHMS));
        out.set("abliterationMethods", MAPPER.valueToTree(ABLITERATION_METHODS));
        out.set("abliterationLayerStrategies", MAPPER.valueToTree(ABLITERATION_LAYER_STRATEGIES));
        out.set("optimizationProfiles", MAPPER.valueToTree(OPTIMIZATION_PROFILES));
        out.set("quantizationDtypes", MAPPER.valueToTree(QUANTIZATION_DTYPES));
        out.set("evalBenchmarks", MAPPER.valueToTree(EVAL_BENCHMARKS));
        out.set("models", list.path("models"));
        out.put("catalogCount", LocalModelCatalog.list(normHome).size());
        return out;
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

        // Export chat sessions if --from-sessions requested
        String effectiveDatasetPath = req.datasetPath();
        if ((effectiveDatasetPath == null || effectiveDatasetPath.isBlank())
                && req.fromSessions() != null && !req.fromSessions().isBlank()) {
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
                jobId, normType, req, baseArtifact, teacherArtifact, rewardArtifact,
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

    /** Exports Kompile chat session transcripts under {@code ~/.kompile/sessions} to JSONL for fine-tuning. */
    static Path exportSessionsToJsonl(Path kompileHome, String sessionSelector, Path outputFile) throws IOException {
        Path sessionsDir = kompileHome.resolve("sessions");
        if (!Files.isDirectory(sessionsDir)) {
            throw new IOException("No Kompile chat sessions directory found at " + sessionsDir);
        }
        List<Path> sessionFiles;
        if ("all".equalsIgnoreCase(sessionSelector)) {
            try (Stream<Path> s = Files.list(sessionsDir)) {
                sessionFiles = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".json"))
                        .sorted()
                        .toList();
            }
        } else {
            Path single = sessionsDir.resolve(sessionSelector.endsWith(".json") ? sessionSelector : sessionSelector + ".json");
            if (!Files.isRegularFile(single)) {
                throw new IOException("Chat session not found: " + sessionSelector);
            }
            sessionFiles = List.of(single);
        }

        int exportedRows = 0;
        Files.createDirectories(outputFile.getParent());
        try (BufferedWriter out = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8)) {
            for (Path sf : sessionFiles) {
                try {
                    JsonNode root = MAPPER.readTree(sf.toFile());
                    JsonNode messages = root.has("messages") ? root.get("messages") : root.path("history");
                    if (!messages.isArray() || messages.isEmpty()) continue;
                    ArrayNode cleaned = MAPPER.createArrayNode();
                    for (JsonNode m : messages) {
                        String role = m.path("role").asText("").trim().toLowerCase(Locale.ROOT);
                        String content = m.path("content").asText("").trim();
                        if (("user".equals(role) || "assistant".equals(role) || "system".equals(role)) && !content.isEmpty()) {
                            ObjectNode entry = MAPPER.createObjectNode();
                            entry.put("role", role);
                            entry.put("content", content);
                            cleaned.add(entry);
                        }
                    }
                    if (cleaned.size() >= 2) {
                        ObjectNode row = MAPPER.createObjectNode();
                        row.set("messages", cleaned);
                        out.write(MAPPER.writeValueAsString(row));
                        out.newLine();
                        exportedRows++;
                    }
                } catch (Exception ignored) {
                    // Skip malformed session file.
                }
            }
        }
        if (exportedRows == 0) {
            throw new IOException("No user/assistant conversation turns found to export from sessions (" + sessionSelector + ").");
        }
        return outputFile;
    }

    private static ObjectNode buildSubprocessArgsJson(String jobId,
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

        ObjectNode distillCfg = root.putObject("distillationConfig");
        if (req.distillationTemperature() != null) distillCfg.put("temperature", req.distillationTemperature());
        if (req.distillationAlpha() != null) distillCfg.put("alpha", req.distillationAlpha());

        ObjectNode optCfg = root.putObject("optimizationConfig");
        if (req.optimizationProfile() != null) optCfg.put("profile", req.optimizationProfile());
        if (req.optimizationDtype() != null) optCfg.put("dtype", req.optimizationDtype());

        ObjectNode evalCfg = root.putObject("evaluationConfig");
        if (req.evalBenchmark() != null) evalCfg.put("benchmark", req.evalBenchmark());
        if (req.evalLimit() != null) evalCfg.put("limit", req.evalLimit());

        return root;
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
            case "PEFT_CREATE", "CREATE_PEFT" -> "PEFT_CREATE";
            case "PEFT_MERGE", "MERGE_PEFT", "MERGE_ADAPTER" -> "PEFT_MERGE";
            case "OPTIMIZE", "QUANTIZE", "COMPILE" -> "OPTIMIZE";
            case "PRETRAIN", "CONTINUED_PRETRAINING" -> "PRETRAIN";
            case "EVALUATE", "EVAL" -> "EVALUATE";
            default -> throw new IllegalArgumentException(
                    "Unsupported workflow '" + raw + "' (expected: finetune, abliterate, align, distill, peft-create, peft-merge, optimize, pretrain, evaluate)");
        };
    }

    private static boolean requiresDataset(String type) {
        return "FINETUNE".equals(type) || "ALIGN".equals(type) || "DISTILL".equals(type) || "PRETRAIN".equals(type);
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
