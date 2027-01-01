/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.agent;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Slim web-harness bridge to {@code kompile local-models ... --json} for model adaptation
 * workflows (fine-tuning/SFT/PEFT, abliteration, RL/preference alignment, distillation,
 * PEFT create/merge, graph optimization/quantization, continued pretraining, and local
 * evaluation) and local model catalog registration.
 *
 * <p>Keeps zero ML/ND4J dependencies in {@code kompile-app-web-chat-harness}.</p>
 */
@Service
public class HarnessModelWorkflowsWebService {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int DEFAULT_TIMEOUT_SECONDS = 45;
    private static final int MAX_OUTPUT_CHARS = 2 * 1024 * 1024;
    private static final long STREAM_POLL_INTERVAL_MS = 1_000L;
    private static final long STREAM_HEARTBEAT_INTERVAL_MS = 15_000L;
    private static final long STREAM_MAX_DURATION_MS = TimeUnit.MINUTES.toMillis(30);
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");
    private static final Set<String> VALID_STATUSES = Set.of("all", "running", "completed", "failed", "cancelled");
    private static final Set<String> VALID_WORKFLOWS = Set.of(
            "finetune", "abliterate", "align", "distill",
            "lastkv", "lastkv-merge", "vlm-finetune", "asr-finetune", "tts-finetune",
            "peft-create", "peft-merge", "optimize", "pretrain", "evaluate");

    @FunctionalInterface
    public interface CommandRunner {
        CommandOutcome run(List<String> cliArgs, int timeoutSeconds) throws IOException;
    }

    public record CommandOutcome(int exitCode, String stdout, String stderr) {
    }

    public record StartWorkflowRequest(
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
            Boolean adapterOnly,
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
            Boolean dryRun,
            List<String> tags,
            java.util.Map<String, Object> postTrainOptions
    ) {
        public StartWorkflowRequest(
                String workflowType, String baseModelId, String outputModelId, String teacherModelId,
                String rewardModelId, String datasetPath, String fromSessions, String peftType,
                Integer loraRank, Double loraAlpha, Boolean mergeAdapter, Boolean adapterOnly,
                Integer epochs, Integer batchSize, Double learningRate, String optimizer, Integer maxSeqLength,
                String abliterationMethod, String layerSelection, Integer topK, Double ablationStrength,
                Boolean winsorize, String harmfulPromptsFile, String harmlessPromptsFile, Integer maxPrompts,
                String alignmentAlgorithm, Double alignmentBeta, Double distillationTemperature,
                Double distillationAlpha, String optimizationProfile, String optimizationDtype,
                String evalBenchmark, Integer evalLimit, String saveFormat, Boolean saveToCatalog,
                Boolean viaStaging, Boolean dryRun, List<String> tags) {
            this(workflowType, baseModelId, outputModelId, teacherModelId, rewardModelId, datasetPath,
                    fromSessions, peftType, loraRank, loraAlpha, mergeAdapter, adapterOnly, epochs, batchSize,
                    learningRate, optimizer, maxSeqLength, abliterationMethod, layerSelection, topK,
                    ablationStrength, winsorize, harmfulPromptsFile, harmlessPromptsFile, maxPrompts,
                    alignmentAlgorithm, alignmentBeta, distillationTemperature, distillationAlpha,
                    optimizationProfile, optimizationDtype, evalBenchmark, evalLimit, saveFormat,
                    saveToCatalog, viaStaging, dryRun, tags, null);
        }
    }

    public record InspectDatasetRequest(
            String datasetPath,
            String chatTemplate,
            Integer limit
    ) {
    }

    public record CurateDatasetRequest(
            String name,
            String sourcePath,
            String fromSessions,
            String chatTemplate,
            Boolean deduplicate,
            Boolean includeToolCalls,
            Boolean includeThinking,
            Boolean requireAssistant,
            Integer minChars,
            Integer maxChars,
            Double valSplitRatio,
            Long seed,
            List<String> tags
    ) {
    }

    public record RegisterModelRequest(
            String modelId,
            String sourcePath,
            String baseModelId,
            String workflowType,
            Boolean adapterOnly,
            List<String> tags
    ) {
    }

    private final CommandRunner runner;

    @Autowired
    public HarnessModelWorkflowsWebService() {
        this(HarnessModelWorkflowsWebService::executeLauncher);
    }

    public HarnessModelWorkflowsWebService(CommandRunner runner) {
        this.runner = runner;
    }

    public ObjectNode catalog() throws IOException {
        return runJson(List.of("local-models", "workflows", "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode listJobs(String status) throws IOException {
        String st = (status == null || status.isBlank()) ? "all" : status.trim().toLowerCase(Locale.ROOT);
        if (!VALID_STATUSES.contains(st)) {
            throw new IllegalArgumentException("Invalid status filter: " + status);
        }
        return runJson(List.of("local-models", "jobs", "--status-filter", st, "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode getJob(String jobId, Integer tail) throws IOException {
        String validId = validateSafeId(jobId, "jobId");
        List<String> args = new ArrayList<>(List.of("local-models", "job", validId));
        if (tail != null && tail > 0) {
            args.add("--tail");
            args.add(String.valueOf(Math.min(tail, 1000)));
        }
        args.add("--json");
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode cancelJob(String jobId) throws IOException {
        String validId = validateSafeId(jobId, "jobId");
        return runJson(List.of("local-models", "cancel-job", validId, "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode startWorkflow(StartWorkflowRequest req) throws IOException {
        if (req == null) {
            throw new IllegalArgumentException("Request body is required");
        }
        String wf = normalizeWorkflow(req.workflowType());
        String baseModel = requireValue(req.baseModelId(), "baseModelId", 512);

        List<String> args = new ArrayList<>(List.of("local-models", wf, baseModel));
        addOpt(args, "--output", req.outputModelId(), 128);
        addOpt(args, "--teacher", req.teacherModelId(), 512);
        addOpt(args, "--reward-model", req.rewardModelId(), 512);
        addOpt(args, "--dataset", req.datasetPath(), 1024);
        addOpt(args, "--from-sessions", req.fromSessions(), 128);
        addOpt(args, "--peft", req.peftType(), 64);
        addIntOpt(args, "--rank", req.loraRank());
        addDoubleOpt(args, "--alpha", req.distillationAlpha() != null ? req.distillationAlpha() : req.loraAlpha());
        if (Boolean.FALSE.equals(req.mergeAdapter())) {
            args.add("--no-merge");
        }
        if (Boolean.TRUE.equals(req.adapterOnly())) {
            args.add("--adapter-only");
        }
        addIntOpt(args, "--epochs", req.epochs());
        addIntOpt(args, "--batch-size", req.batchSize());
        addDoubleOpt(args, "--lr", req.learningRate());
        addOpt(args, "--optimizer", req.optimizer(), 32);
        addIntOpt(args, "--max-seq-length", req.maxSeqLength());
        addOpt(args, "--method", req.abliterationMethod(), 64);
        addOpt(args, "--layer-selection", req.layerSelection(), 64);
        addIntOpt(args, "--top-k", req.topK());
        addDoubleOpt(args, "--strength", req.ablationStrength());
        if (req.winsorize() != null) {
            args.add("--winsorize");
            args.add(String.valueOf(req.winsorize()));
        }
        addOpt(args, "--harmful", req.harmfulPromptsFile(), 1024);
        addOpt(args, "--harmless", req.harmlessPromptsFile(), 1024);
        addIntOpt(args, "--max-prompts", req.maxPrompts());
        addOpt(args, "--algorithm", req.alignmentAlgorithm(), 64);
        addDoubleOpt(args, "--beta", req.alignmentBeta());
        addDoubleOpt(args, "--temperature", req.distillationTemperature());
        addOpt(args, "--profile", req.optimizationProfile(), 64);
        addOpt(args, "--dtype", req.optimizationDtype(), 32);
        addOpt(args, "--benchmark", req.evalBenchmark(), 64);
        addIntOpt(args, "--limit", req.evalLimit());
        addOpt(args, "--save-format", req.saveFormat(), 16);
        if (Boolean.FALSE.equals(req.saveToCatalog())) {
            args.add("--no-save-to-catalog");
        }
        if (Boolean.TRUE.equals(req.viaStaging())) {
            args.add("--via-staging");
        }
        if (Boolean.TRUE.equals(req.dryRun())) {
            args.add("--dry-run");
        }
        if (req.tags() != null) {
            for (String tag : req.tags()) {
                if (tag != null && !tag.isBlank()) {
                    addOpt(args, "--tag", tag, 64);
                }
            }
        }
        if (req.postTrainOptions() != null && !req.postTrainOptions().isEmpty()) {
            args.add("--post-train-json");
            args.add(MAPPER.writeValueAsString(req.postTrainOptions()));
        }
        args.add("--json");
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode listDatasets() throws IOException {
        return runJson(List.of("local-models", "datasets", "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode inspectDataset(InspectDatasetRequest req) throws IOException {
        if (req == null || req.datasetPath() == null || req.datasetPath().isBlank()) {
            throw new IllegalArgumentException("datasetPath is required");
        }
        List<String> args = new ArrayList<>(List.of("local-models", "inspect-dataset", requireValue(req.datasetPath(), "datasetPath", 1024)));
        addOpt(args, "--chat-template", req.chatTemplate(), 32);
        addIntOpt(args, "--limit", req.limit());
        args.add("--json");
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode curateDataset(CurateDatasetRequest req) throws IOException {
        if (req == null || req.name() == null || req.name().isBlank()) {
            throw new IllegalArgumentException("Dataset name is required");
        }
        List<String> args = new ArrayList<>(List.of(
                "local-models", "curate-dataset", "--post-train-json", MAPPER.writeValueAsString(req), "--json"));
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode startPipeline(com.fasterxml.jackson.databind.JsonNode pipelineSpec) throws IOException {
        if (pipelineSpec == null || !pipelineSpec.isObject()) {
            throw new IllegalArgumentException("Pipeline spec is required");
        }
        List<String> args = new ArrayList<>(List.of(
                "local-models", "pipeline", "--post-train-json", MAPPER.writeValueAsString(pipelineSpec), "--json"));
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode compareJobs(List<String> jobIds) throws IOException {
        if (jobIds == null || jobIds.isEmpty()) {
            throw new IllegalArgumentException("At least one jobId is required");
        }
        List<String> safe = new ArrayList<>();
        for (String id : jobIds) {
            if (id != null && !id.isBlank()) safe.add(validateSafeId(id, "jobId"));
        }
        if (safe.isEmpty()) throw new IllegalArgumentException("At least one valid jobId is required");
        return runJson(List.of("local-models", "compare-jobs", String.join(",", safe), "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode listEnvironments() throws IOException {
        return runJson(List.of("local-models", "environments", "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode saveEnvironment(com.fasterxml.jackson.databind.JsonNode spec) throws IOException {
        if (spec == null || !spec.isObject()) {
            throw new IllegalArgumentException("Environment spec is required");
        }
        return runJson(List.of("local-models", "save-environment",
                "--post-train-json", MAPPER.writeValueAsString(spec), "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode deleteEnvironment(String envId) throws IOException {
        String validId = validateSafeId(envId, "envId");
        return runJson(List.of("local-models", "delete-environment", validId, "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode testEnvironment(com.fasterxml.jackson.databind.JsonNode req) throws IOException {
        if (req == null || !req.isObject()) {
            throw new IllegalArgumentException("Test environment request is required");
        }
        return runJson(List.of("local-models", "test-environment",
                "--post-train-json", MAPPER.writeValueAsString(req), "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode getJobTrajectories(String jobId) throws IOException {
        String validId = validateSafeId(jobId, "jobId");
        return runJson(List.of("local-models", "trajectories", validId, "--json"), DEFAULT_TIMEOUT_SECONDS);
    }

    public ObjectNode registerModel(RegisterModelRequest req) throws IOException {
        if (req == null) {
            throw new IllegalArgumentException("Request body is required");
        }
        String modelId = validateSafeId(req.modelId(), "modelId");
        String sourcePath = requireValue(req.sourcePath(), "sourcePath", 1024);
        List<String> args = new ArrayList<>(List.of("local-models", "register", sourcePath, "--as", modelId));
        addOpt(args, "--base-model", req.baseModelId(), 256);
        addOpt(args, "--workflow", req.workflowType(), 64);
        if (Boolean.TRUE.equals(req.adapterOnly())) {
            args.add("--adapter-only");
        }
        if (req.tags() != null) {
            for (String tag : req.tags()) {
                if (tag != null && !tag.isBlank()) {
                    addOpt(args, "--tag", tag, 64);
                }
            }
        }
        args.add("--json");
        return runJson(args, DEFAULT_TIMEOUT_SECONDS);
    }

    /**
     * Streams live job status snapshots via SSE until the job reaches a terminal state
     * ({@code COMPLETED}, {@code FAILED}, {@code CANCELLED}), the max stream duration elapses,
     * or the client disconnects. Periodic heartbeats ensure silently dropped sockets fail fast
     * and never leak poller threads.
     */
    public SseEmitter streamJob(String jobId) {
        return streamJob(jobId, STREAM_POLL_INTERVAL_MS, STREAM_HEARTBEAT_INTERVAL_MS, STREAM_MAX_DURATION_MS);
    }

    SseEmitter streamJob(String jobId, long pollIntervalMs, long heartbeatIntervalMs, long maxDurationMs) {
        String validId = validateSafeId(jobId, "jobId");
        long effectivePollMs = Math.max(10L, pollIntervalMs);
        long effectiveHeartbeatMs = Math.max(effectivePollMs, heartbeatIntervalMs);
        long effectiveMaxDurationMs = Math.max(effectivePollMs, maxDurationMs);
        SseEmitter emitter = new SseEmitter(effectiveMaxDurationMs);
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread poller = new Thread(() -> {
            String lastSignature = "";
            long startedAtMs = System.currentTimeMillis();
            long lastEmitAtMs = startedAtMs;
            try {
                while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                    long now = System.currentTimeMillis();
                    if (now - startedAtMs >= effectiveMaxDurationMs) {
                        return;
                    }
                    ObjectNode snapshot = getJob(validId, 120);
                    String serialized = MAPPER.writeValueAsString(snapshot);
                    now = System.currentTimeMillis();
                    if (!serialized.equals(lastSignature)) {
                        emitter.send(SseEmitter.event().name("job").data(snapshot));
                        lastSignature = serialized;
                        lastEmitAtMs = now;
                    } else if (now - lastEmitAtMs >= effectiveHeartbeatMs) {
                        emitter.send(SseEmitter.event().name("heartbeat")
                                .data(MAPPER.createObjectNode().put("jobId", validId)));
                        lastEmitAtMs = now;
                    }
                    String status = snapshot.path("status").asText("").toUpperCase(Locale.ROOT);
                    if ("COMPLETED".equals(status) || "FAILED".equals(status) || "CANCELLED".equals(status)) {
                        emitter.send(SseEmitter.event().name("complete").data(snapshot));
                        return;
                    }
                    Thread.sleep(effectivePollMs);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (IOException | IllegalStateException disconnected) {
                // Client disconnected or emitter already completed.
            } catch (Exception e) {
                if (!closed.get()) {
                    try {
                        emitter.send(SseEmitter.event().name("error")
                                .data(MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage())));
                    } catch (Exception ignored) {
                        // Client disconnected.
                    }
                }
            } finally {
                closed.set(true);
                try {
                    emitter.complete();
                } catch (RuntimeException ignored) {
                    // Already completed.
                }
            }
        }, "kompile-web-model-wf-sse-" + validId);
        poller.setDaemon(true);
        emitter.onCompletion(() -> {
            closed.set(true);
            poller.interrupt();
        });
        emitter.onTimeout(() -> {
            closed.set(true);
            poller.interrupt();
        });
        emitter.onError(ex -> {
            closed.set(true);
            poller.interrupt();
        });
        poller.start();
        return emitter;
    }

    // ==================== Helpers ====================

    private ObjectNode runJson(List<String> args, int timeoutSeconds) throws IOException {
        CommandOutcome outcome = runner.run(args, timeoutSeconds);
        ObjectNode parsed = extractJsonObject(outcome.stdout());
        if (parsed != null) {
            if (!parsed.has("ok")) {
                parsed.put("ok", outcome.exitCode() == 0);
            }
            if (outcome.exitCode() != 0 && !parsed.path("ok").asBoolean(false)) {
                String msg = parsed.path("error").asText("");
                if (!msg.isEmpty()) {
                    throw new IllegalArgumentException(msg);
                }
            }
            return parsed;
        }
        String detail = !outcome.stderr().isBlank() ? outcome.stderr().trim() : outcome.stdout().trim();
        throw new IOException("Model workflow command failed (exit " + outcome.exitCode() + ")"
                + (detail.isEmpty() ? "" : ": " + detail));
    }

    private static String normalizeWorkflow(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("workflowType is required");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        if ("fine-tune".equals(norm) || "sft".equals(norm)) norm = "finetune";
        if ("abliteration".equals(norm)) norm = "abliterate";
        if ("alignment".equals(norm)) norm = "align";
        if ("distillation".equals(norm)) norm = "distill";
        if ("last-kv".equals(norm)) norm = "lastkv";
        if ("nullspace-merge".equals(norm) || "model-merge".equals(norm)) norm = "lastkv-merge";
        if ("vlm".equals(norm) || "vlm-sft".equals(norm)) norm = "vlm-finetune";
        if ("asr".equals(norm) || "asr-sft".equals(norm)) norm = "asr-finetune";
        if ("tts-sft".equals(norm)) norm = "tts-finetune";
        if ("quantize".equals(norm)) norm = "optimize";
        if ("continued-pretraining".equals(norm)) norm = "pretrain";
        if ("eval".equals(norm)) norm = "evaluate";
        if (!VALID_WORKFLOWS.contains(norm)) {
            throw new IllegalArgumentException("Unsupported workflowType: " + raw);
        }
        return norm;
    }

    private static String validateSafeId(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        String clean = value.trim();
        if (!SAFE_ID.matcher(clean).matches() || clean.contains("..")) {
            throw new IllegalArgumentException("Invalid " + field + ": " + value);
        }
        return clean;
    }

    private static String requireValue(String value, String field, int maxLen) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        String clean = value.trim();
        if (clean.length() > maxLen || clean.indexOf('\0') >= 0 || clean.indexOf('\n') >= 0 || clean.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return clean;
    }

    private static void addOpt(List<String> args, String flag, String value, int maxLen) {
        if (value == null || value.isBlank()) return;
        String clean = value.trim();
        if (clean.length() > maxLen || clean.indexOf('\0') >= 0 || clean.indexOf('\n') >= 0 || clean.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Invalid value for " + flag);
        }
        args.add(flag);
        args.add(clean);
    }

    private static void addIntOpt(List<String> args, String flag, Integer value) {
        if (value != null) {
            args.add(flag);
            args.add(String.valueOf(value));
        }
    }

    private static void addDoubleOpt(List<String> args, String flag, Double value) {
        if (value != null && Double.isFinite(value)) {
            args.add(flag);
            args.add(String.valueOf(value));
        }
    }

    private static ObjectNode extractJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        try {
            JsonNode tree = MAPPER.readTree(trimmed);
            if (tree instanceof ObjectNode obj) return obj;
        } catch (IOException ignored) {
            int start = trimmed.indexOf('{');
            int end = trimmed.lastIndexOf('}');
            if (start >= 0 && end > start) {
                try {
                    JsonNode tree = MAPPER.readTree(trimmed.substring(start, end + 1));
                    if (tree instanceof ObjectNode obj) return obj;
                } catch (IOException ignoredInner) {}
            }
        }
        return null;
    }

    private static CommandOutcome executeLauncher(List<String> cliArgs, int timeoutSeconds) throws IOException {
        List<String> command = new ArrayList<>(KompileCliHarnessClient.resolveLauncher());
        command.addAll(cliArgs);
        Process process = new ProcessBuilder(command).start();
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Thread outThread = drain(process.getInputStream(), stdout, "harness-model-wf-out");
        Thread errThread = drain(process.getErrorStream(), stderr, "harness-model-wf-err");
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("Kompile CLI model workflow command timed out after " + timeoutSeconds + "s");
            }
            outThread.join(2_000L);
            errThread.join(2_000L);
            return new CommandOutcome(process.exitValue(), stdout.toString(), stderr.toString());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Interrupted waiting for Kompile CLI model workflow command", ie);
        }
    }

    private static Thread drain(InputStream in, StringBuilder dest, String name) {
        Thread t = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                char[] buf = new char[4096];
                int n;
                while ((n = br.read(buf)) >= 0) {
                    if (dest.length() < MAX_OUTPUT_CHARS) {
                        dest.append(buf, 0, Math.min(n, MAX_OUTPUT_CHARS - dest.length()));
                    }
                }
            } catch (IOException ignored) {
                // Stream closed.
            }
        }, name);
        t.setDaemon(true);
        t.start();
        return t;
    }
}
