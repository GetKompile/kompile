/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.staging.training;

import ai.kompile.staging.config.StagingPropertyKeys;
import ai.kompile.staging.web.dto.*;
import ai.kompile.core.staging.TrainingJobStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.nd4j.autodiff.samediff.RLAlignmentTrainer;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.config.DPOConfig;
import org.nd4j.autodiff.samediff.config.GRPOConfig;
import org.nd4j.autodiff.samediff.config.KTOConfig;
import org.nd4j.autodiff.samediff.config.ORPOConfig;
import org.nd4j.autodiff.samediff.config.SimPOConfig;
import org.nd4j.autodiff.samediff.rl.DPOTrainer;
import org.nd4j.autodiff.samediff.rl.GRPOTrainer;
import org.nd4j.autodiff.samediff.rl.KTOTrainer;
import org.nd4j.autodiff.samediff.rl.ORPOTrainer;
import org.nd4j.autodiff.samediff.rl.RuleBasedRewardFunction;
import org.nd4j.autodiff.samediff.rl.SameDiffRewardFunction;
import org.nd4j.autodiff.samediff.rl.SimPOTrainer;
import org.nd4j.autodiff.samediff.rl.TopKSamplingStrategy;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.factory.Nd4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Service for alignment training jobs (RLHF, DPO, KTO, ORPO, PPO, GRPO).
 * Missing model artifacts are treated as hard failures.
 */
@Service
public class AlignmentService {
    private static final Logger log = LoggerFactory.getLogger(AlignmentService.class);
    private static final int MIN_TRAINING_BATCH_SIZE = 1;
    private static final int MAX_TRAINING_STEP_RETRIES = 3;
    private static final long INITIAL_RETRY_BACKOFF_MS = 250L;

    @Value(StagingPropertyKeys.MODELS_DIR_VALUE)
    private String modelsDir;

    private final Map<String, TrainingJobStatus> activeJobs = new ConcurrentHashMap<>();
    private final Map<String, List<SseEmitter>> jobEmitters = new ConcurrentHashMap<>();
    private final Map<String, List<TrainingLogEntry>> jobLogs = new ConcurrentHashMap<>();
    private final Map<String, Thread> jobThreads = new ConcurrentHashMap<>();
    private final ExecutorService alignmentExecutor = Executors.newFixedThreadPool(1);
    private final AtomicLong jobCounter = new AtomicLong(0);

    private final ObjectMapper objectMapper;
    private final PeftService peftService;

    public AlignmentService(ObjectMapper objectMapper, PeftService peftService) {
        this.objectMapper = objectMapper;
        this.peftService = peftService;
    }

    /**
     * Start an alignment training job.
     *
     * @param request alignment configuration
     * @return initial TrainingJobStatus with job ID
     */
    public TrainingJobStatus startAlignment(AlignmentConfigRequest request) {
        String jobId = "align-" + jobCounter.incrementAndGet();

        int epochs = request.getTrainingConfig() != null ? request.getTrainingConfig().getEpochs() : 3;

        TrainingJobStatus status = TrainingJobStatus.builder()
                .jobId(jobId)
                .status("QUEUED")
                .modelId(request.getBaseModelId())
                .datasetId(request.getDatasetId())
                .currentEpoch(0)
                .totalEpochs(epochs)
                .currentStep(0)
                .totalSteps(0)
                .loss(0.0)
                .learningRate(0.0)
                .epochProgress(0.0)
                .overallProgress(0.0)
                .metrics(new LinkedHashMap<>())
                .startedAt(Instant.now().toString())
                .build();

        activeJobs.put(jobId, status);
        jobLogs.put(jobId, new CopyOnWriteArrayList<>());

        alignmentExecutor.submit(() -> {
            Thread currentThread = Thread.currentThread();
            jobThreads.put(jobId, currentThread);
            try {
                executeAlignment(jobId, request);
            } finally {
                jobThreads.remove(jobId);
            }
        });

        log.info("Alignment job queued: jobId={}, algorithm={}, model={}", jobId, request.getAlgorithm(), request.getBaseModelId());
        return status;
    }

    /**
     * Execute the alignment training process. Loads SameDiff model directly
     * and trains with algorithm-specific loss.
     */
    private void executeAlignment(String jobId, AlignmentConfigRequest request) {
        long startMs = System.currentTimeMillis();
        try {
            String algorithm = request.getAlgorithm() != null ? request.getAlgorithm().toUpperCase() : "DPO";

            emitLog(jobId, "INFO", "Starting alignment training: " + algorithm);
            emitLog(jobId, "INFO", "Base model: " + request.getBaseModelId());
            emitLog(jobId, "INFO", "Dataset: " + request.getDatasetId());
            emitLog(jobId, "INFO", "Beta: " + request.getBeta() + ", Label smoothness: " + request.getLabelSmoothness());

            if (request.getRewardModelId() != null && !request.getRewardModelId().isEmpty()) {
                emitLog(jobId, "INFO", "Reward model: " + request.getRewardModelId());
            }

            updateJobStatus(jobId, "TRAINING", 0, 0.0, "Loading models...");

            // Apply PEFT if configured
            if (request.getPeftConfig() != null) {
                emitLog(jobId, "INFO", "Applying PEFT to base model: " + request.getPeftConfig().getPeftType());
                try {
                    peftService.createPeftModel(request.getBaseModelId(), request.getPeftConfig());
                    emitLog(jobId, "INFO", "PEFT applied successfully");
                } catch (Exception e) {
                    emitLog(jobId, "WARN", "PEFT setup warning: " + e.getMessage());
                }
            }

            TrainingConfigRequest trainingConfig = request.getTrainingConfig();
            int epochs = trainingConfig != null ? trainingConfig.getEpochs() : 3;
            int loggingSteps = trainingConfig != null && trainingConfig.getLoggingSteps() > 0
                    ? trainingConfig.getLoggingSteps() : 10;
            double learningRate = (trainingConfig != null && trainingConfig.getUpdaterConfig() != null
                    && trainingConfig.getUpdaterConfig().getLearningRate() > 0)
                    ? trainingConfig.getUpdaterConfig().getLearningRate() : 1e-5;

            // Try to load actual model
            File modelFile = resolveModelFile(request.getBaseModelId());

            if (modelFile == null || !modelFile.exists()) {
                throw new IllegalStateException("Base model file not found for " + request.getBaseModelId());
            }
            executeRealAlignment(jobId, request, modelFile, algorithm, epochs, loggingSteps, learningRate, startMs);

        } catch (Exception e) {
            log.error("Alignment job {} failed", jobId, e);
            long elapsedMs = System.currentTimeMillis() - startMs;

            TrainingJobStatus failedStatus = TrainingJobStatus.builder()
                    .jobId(jobId)
                    .status("FAILED")
                    .modelId(request.getBaseModelId())
                    .datasetId(request.getDatasetId())
                    .startedAt(activeJobs.containsKey(jobId) ? activeJobs.get(jobId).getStartedAt() : Instant.now().toString())
                    .completedAt(Instant.now().toString())
                    .elapsedMs(elapsedMs)
                    .error(e.getMessage())
                    .build();

            activeJobs.put(jobId, failedStatus);
            emitLog(jobId, "ERROR", "Alignment training failed: " + e.getMessage());
            completeEmitters(jobId);
        }
    }

    /**
     * Real alignment training using DL4J's {@link RLAlignmentTrainer} implementations
     * (DPO / ORPO / SimPO / KTO / GRPO) over actual preference/prompt dataset rows.
     */
    private void executeRealAlignment(String jobId, AlignmentConfigRequest request,
                                       File modelFile, String algorithm,
                                       int epochs, int loggingSteps, double learningRate,
                                       long startMs) {
        SameDiff sd = null;
        SameDiff refModel = null;
        SameDiff rewardModel = null;
        try {
            Path datasetFile = resolveAlignmentDatasetFile(request.getDatasetId());
            List<com.fasterxml.jackson.databind.JsonNode> rows = readJsonlRows(datasetFile);
            if (rows.isEmpty()) {
                throw new IllegalArgumentException("Alignment dataset contains 0 rows: " + datasetFile);
            }

            emitLog(jobId, "INFO", "Loading model from: " + modelFile.getAbsolutePath());
            sd = SameDiff.load(modelFile, true);
            List<String> modelInputs = sd.inputs();
            List<String> modelOutputs = sd.outputs();
            if (modelInputs.isEmpty() || modelOutputs.isEmpty()) {
                throw new IllegalStateException("Alignment model must expose at least one input and one logit output");
            }
            String inputVar = modelInputs.get(0);
            String logitVar = modelOutputs.get(0);

            boolean needsRef = "DPO".equals(algorithm) || "KTO".equals(algorithm)
                    || "GRPO".equals(algorithm) || "PPO".equals(algorithm);
            if (needsRef) {
                refModel = SameDiff.load(modelFile, false);
            }

            if (("PPO".equals(algorithm) || "GRPO".equals(algorithm)) && request.getRewardModelId() != null) {
                File rewardFile = resolveModelFile(request.getRewardModelId());
                if (rewardFile != null && rewardFile.exists()) {
                    rewardModel = SameDiff.load(rewardFile, false);
                    emitLog(jobId, "INFO", "Reward model loaded");
                }
            }

            double beta = request.getBeta() > 0 ? request.getBeta() : 0.1;
            RLAlignmentTrainer<?> trainer;
            switch (algorithm) {
                case "ORPO" -> {
                    ORPOConfig cfg = ORPOConfig.standard(logitVar, "chosen", "rejected");
                    cfg.setInputVariable(inputVar);
                    cfg.setLearningRate(learningRate);
                    trainer = new ORPOTrainer(sd, cfg);
                }
                case "SIMPO" -> {
                    SimPOConfig cfg = SimPOConfig.standard(logitVar, "chosen", "rejected");
                    cfg.setInputVariable(inputVar);
                    cfg.setBeta(beta);
                    cfg.setLearningRate(learningRate);
                    trainer = new SimPOTrainer(sd, cfg);
                }
                case "KTO" -> {
                    KTOConfig cfg = KTOConfig.standard(logitVar, "desirability");
                    cfg.setInputVariable(inputVar);
                    cfg.setBetaDesirable(beta);
                    cfg.setBetaUndesirable(beta);
                    cfg.setLearningRate(learningRate);
                    trainer = new KTOTrainer(sd, refModel, cfg);
                }
                case "GRPO", "DRGRPO", "DAPO", "PPO" -> {
                    GRPOConfig cfg = GRPOConfig.standard(logitVar, 4);
                    cfg.setInputVariable(inputVar);
                    cfg.setKlPenalty(beta);
                    cfg.setLearningRate(learningRate);
                    var rewardFn = rewardModel != null
                            ? new SameDiffRewardFunction(rewardModel,
                            rewardModel.inputs().get(0), rewardModel.outputs().get(0))
                            : RuleBasedRewardFunction.builder().targetLength(64).lengthPenaltyWeight(0.1).build();
                    trainer = new GRPOTrainer(sd, refModel, cfg,
                            TopKSamplingStrategy.builder().topK(40).temperature(0.8).topP(0.95).seed(42L).build(), rewardFn);
                }
                default -> {
                    DPOConfig cfg = DPOConfig.standard(logitVar, "chosen", "rejected");
                    cfg.setInputVariable(inputVar);
                    cfg.setBeta(beta);
                    cfg.setLabelSmoothing(request.getLabelSmoothness());
                    cfg.setLearningRate(learningRate);
                    trainer = new DPOTrainer(sd, refModel, cfg);
                }
            }

            int batchSize = (request.getTrainingConfig() != null && request.getTrainingConfig().getBatchSize() > 0)
                    ? request.getTrainingConfig().getBatchSize() : 4;
            int batchesPerEpoch = Math.max(1, (rows.size() + batchSize - 1) / batchSize);
            long totalSteps = (long) batchesPerEpoch * Math.max(1, epochs);
            long globalStep = 0;
            double lastLoss = Double.NaN;
            DataType inType = sd.getVariable(inputVar).dataType() != null
                    ? sd.getVariable(inputVar).dataType() : DataType.INT32;

            emitLog(jobId, "INFO", String.format("Starting real %s training via %s: %d epochs, lr=%.2e, batchSize=%d, rows=%d",
                    algorithm, trainer.getClass().getSimpleName(), epochs, learningRate, batchSize, rows.size()));

            for (int epoch = 0; epoch < Math.max(1, epochs); epoch++) {
                if (Thread.currentThread().isInterrupted()) {
                    handleCancellation(jobId, startMs);
                    return;
                }
                emitLog(jobId, "INFO", String.format("Epoch %d/%d starting", epoch + 1, epochs));
                for (int start = 0; start < rows.size(); start += batchSize) {
                    if (Thread.currentThread().isInterrupted()) {
                        handleCancellation(jobId, startMs);
                        return;
                    }
                    int end = Math.min(rows.size(), start + batchSize);
                    List<com.fasterxml.jackson.databind.JsonNode> slice = rows.subList(start, end);
                    globalStep++;

                    Map<String, INDArray> rawInputs = buildBatchInputs(algorithm, inputVar, inType, slice);
                    double loss;
                    try {
                        loss = trainer.trainStep(rawInputs);
                    } finally {
                        for (INDArray arr : rawInputs.values()) closeArray(arr);
                    }
                    validateFiniteLoss(algorithm + " loss", loss);
                    lastLoss = loss;

                    if (globalStep % loggingSteps == 0 || globalStep == 1) {
                        emitLog(jobId, "INFO", String.format("Step %d/%d | %s Loss: %.6f | Batch: %d",
                                globalStep, totalSteps, algorithm, loss, slice.size()));
                    }
                    double overallProgress = (double) globalStep / Math.max(1L, totalSteps);
                    updateJobStatus(jobId, "TRAINING", epoch + 1, overallProgress,
                            String.format("Epoch %d/%d, Step %d/%d", epoch + 1, epochs, globalStep, totalSteps));
                }
                emitLog(jobId, "INFO", String.format("Epoch %d/%d completed", epoch + 1, epochs));
            }

            validateFiniteLoss("final " + algorithm + " loss", lastLoss);
            String outputDir = modelsDir + "/" + request.getBaseModelId() + "-" + algorithm.toLowerCase();
            new File(outputDir).mkdirs();
            File outputFile = new File(outputDir, request.getBaseModelId() + "-" + algorithm.toLowerCase() + ".fb");
            sd.save(outputFile, true);
            emitLog(jobId, "INFO", "Aligned model saved to: " + outputFile.getAbsolutePath());

            completeAlignment(jobId, request, algorithm, epochs, globalStep, totalSteps, lastLoss, startMs);

        } catch (Exception e) {
            throw new RuntimeException("Real alignment training failed: " + e.getMessage(), e);
        } finally {
            if (sd != null) try { sd.close(); } catch (Exception e) { log.warn("Failed to close base SameDiff model after alignment", e); }
            if (refModel != null) try { refModel.close(); } catch (Exception e) { log.warn("Failed to close reference model after alignment", e); }
            if (rewardModel != null) try { rewardModel.close(); } catch (Exception e) { log.warn("Failed to close reward model after alignment", e); }
        }
    }

    private Path resolveAlignmentDatasetFile(String datasetId) throws IOException {
        if (datasetId == null || datasetId.isBlank()) {
            throw new IllegalArgumentException("Alignment requires a datasetId or path to a preference/prompt JSONL file");
        }
        Path direct = Path.of(datasetId.trim());
        if (Files.isRegularFile(direct)) return direct;
        Path dsDir = Path.of(System.getProperty("user.home"), ".kompile", "datasets", datasetId.trim());
        if (Files.isDirectory(dsDir)) {
            for (String candidate : List.of("train.jsonl", "data.jsonl", "dataset.jsonl")) {
                Path p = dsDir.resolve(candidate);
                if (Files.isRegularFile(p)) return p;
            }
            try (var stream = Files.list(dsDir)) {
                Optional<Path> anyJsonl = stream.filter(p -> p.toString().endsWith(".jsonl")).findFirst();
                if (anyJsonl.isPresent()) return anyJsonl.get();
            }
        }
        throw new IOException("Alignment dataset file not found for datasetId: " + datasetId);
    }

    private List<com.fasterxml.jackson.databind.JsonNode> readJsonlRows(Path file) throws IOException {
        List<com.fasterxml.jackson.databind.JsonNode> rows = new ArrayList<>();
        try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                rows.add(objectMapper.readTree(trimmed));
            }
        }
        return rows;
    }

    private Map<String, INDArray> buildBatchInputs(String algorithm, String inputVar, DataType inType,
                                                   List<com.fasterxml.jackson.databind.JsonNode> rows) {
        Map<String, INDArray> inputs = new LinkedHashMap<>();
        int bSize = rows.size();
        int seqLen = 32;
        if ("KTO".equals(algorithm)) {
            long[][] ids = new long[bSize][seqLen];
            float[] des = new float[bSize];
            for (int i = 0; i < bSize; i++) {
                var r = rows.get(i);
                String text = r.path("chosen").asText(r.path("completion").asText(r.path("response").asText(r.path("text").asText(""))));
                encodeBytes(ids[i], text);
                des[i] = r.path("desirable").asBoolean(r.path("label").asDouble(1.0) > 0.5) ? 1.0f : 0.0f;
            }
            inputs.put(inputVar, Nd4j.createFromArray(ids).castTo(inType));
            inputs.put("desirability", Nd4j.createFromArray(des).castTo(DataType.FLOAT));
        } else if ("GRPO".equals(algorithm) || "DRGRPO".equals(algorithm) || "DAPO".equals(algorithm) || "PPO".equals(algorithm)) {
            long[][] prompts = new long[bSize][seqLen];
            for (int i = 0; i < bSize; i++) {
                var r = rows.get(i);
                encodeBytes(prompts[i], r.path("prompt").asText(r.path("input").asText(r.path("text").asText(""))));
            }
            inputs.put("prompts", Nd4j.createFromArray(prompts).castTo(DataType.INT64));
        } else {
            long[][] chosen = new long[bSize][seqLen];
            long[][] rejected = new long[bSize][seqLen];
            for (int i = 0; i < bSize; i++) {
                var r = rows.get(i);
                String prompt = r.path("prompt").asText("");
                String c = r.path("chosen").asText("");
                String rej = r.path("rejected").asText("");
                if (c.isBlank() || rej.isBlank()) {
                    throw new IllegalArgumentException(algorithm + " requires non-empty 'chosen' and 'rejected' fields");
                }
                encodeBytes(chosen[i], prompt.isBlank() ? c : prompt + "\n" + c);
                encodeBytes(rejected[i], prompt.isBlank() ? rej : prompt + "\n" + rej);
            }
            inputs.put("chosen", Nd4j.createFromArray(chosen).castTo(inType));
            inputs.put("rejected", Nd4j.createFromArray(rejected).castTo(inType));
        }
        return inputs;
    }

    private static void encodeBytes(long[] dest, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int len = Math.min(dest.length, bytes.length);
        for (int i = 0; i < len; i++) dest[i] = (bytes[i] & 0xFF) + 1;
    }

    private void validateFiniteLoss(String label, double loss) {
        if (!Double.isFinite(loss)) {
            throw new IllegalStateException(label + " is non-finite: " + loss);
        }
    }

    private long retryBackoffMs(int attempt) {
        int shift = Math.min(Math.max(0, attempt - 1), 4);
        return INITIAL_RETRY_BACKOFF_MS * (1L << shift);
    }

    private void closeArray(INDArray array) {
        if (array != null && !array.wasClosed()) {
            array.close();
        }
    }

    private void completeAlignment(String jobId, AlignmentConfigRequest request,
                                    String algorithm, int epochs, long globalStep, long totalSteps,
                                    double finalLoss, long startMs) {
        long elapsedMs = System.currentTimeMillis() - startMs;
        Map<String, Double> finalMetrics = new LinkedHashMap<>();
        finalMetrics.put("loss", finalLoss);
        finalMetrics.put("total_steps", (double) globalStep);

        TrainingJobStatus completedStatus = TrainingJobStatus.builder()
                .jobId(jobId)
                .status("COMPLETED")
                .modelId(request.getBaseModelId())
                .datasetId(request.getDatasetId())
                .currentEpoch(epochs)
                .totalEpochs(epochs)
                .currentStep(globalStep)
                .totalSteps(totalSteps)
                .loss(finalLoss)
                .overallProgress(1.0)
                .epochProgress(1.0)
                .metrics(finalMetrics)
                .startedAt(activeJobs.get(jobId).getStartedAt())
                .completedAt(Instant.now().toString())
                .elapsedMs(elapsedMs)
                .build();

        activeJobs.put(jobId, completedStatus);
        emitLog(jobId, "INFO", String.format("Alignment training (%s) completed in %ds", algorithm, elapsedMs / 1000));
        completeEmitters(jobId);

        log.info("Alignment job completed: jobId={}, algorithm={}, elapsed={}ms", jobId, algorithm, elapsedMs);
    }

    /**
     * Get the status of a specific alignment job.
     *
     * @param jobId the job identifier
     * @return TrainingJobStatus or null if not found
     */
    public TrainingJobStatus getJob(String jobId) {
        return activeJobs.get(jobId);
    }

    /**
     * Cancel a running alignment job by interrupting its thread.
     *
     * @param jobId the job identifier
     * @return true if the job was found and cancellation was requested
     */
    public boolean cancelJob(String jobId) {
        Thread thread = jobThreads.get(jobId);
        if (thread != null) {
            thread.interrupt();
            log.info("Cancellation requested for alignment job: {}", jobId);
            return true;
        }

        TrainingJobStatus job = activeJobs.get(jobId);
        if (job != null && "QUEUED".equals(job.getStatus())) {
            TrainingJobStatus cancelled = TrainingJobStatus.builder()
                    .jobId(jobId)
                    .status("CANCELLED")
                    .modelId(job.getModelId())
                    .datasetId(job.getDatasetId())
                    .startedAt(job.getStartedAt())
                    .completedAt(Instant.now().toString())
                    .build();
            activeJobs.put(jobId, cancelled);
            emitLog(jobId, "WARN", "Alignment job cancelled while queued");
            completeEmitters(jobId);
            return true;
        }

        return false;
    }

    /**
     * Subscribe to live log updates for an alignment job via SSE.
     *
     * @param jobId the job identifier
     * @return SseEmitter for streaming log events
     */
    public SseEmitter subscribeToJobLogs(String jobId) {
        SseEmitter emitter = new SseEmitter(300000L); // 5 min timeout
        jobEmitters.computeIfAbsent(jobId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        emitter.onCompletion(() -> {
            List<SseEmitter> emitters = jobEmitters.get(jobId);
            if (emitters != null) emitters.remove(emitter);
        });
        emitter.onTimeout(() -> {
            List<SseEmitter> emitters = jobEmitters.get(jobId);
            if (emitters != null) emitters.remove(emitter);
        });
        emitter.onError(e -> {
            List<SseEmitter> emitters = jobEmitters.get(jobId);
            if (emitters != null) emitters.remove(emitter);
        });

        // Send existing logs
        List<TrainingLogEntry> existing = jobLogs.get(jobId);
        if (existing != null) {
            for (TrainingLogEntry entry : existing) {
                try {
                    emitter.send(SseEmitter.event().name("log").data(entry));
                } catch (IOException e) {
                    break;
                }
            }
        }

        return emitter;
    }

    /**
     * Get all available alignment algorithms with descriptions.
     *
     * @return list of maps with id, name, and description for each algorithm
     */
    public List<Map<String, String>> getAvailableAlgorithms() {
        List<Map<String, String>> algorithms = new ArrayList<>();

        algorithms.add(algorithmEntry("DPO", "Direct Preference Optimization",
                "Directly optimizes the policy using paired preference data without an explicit reward model. Simpler and more stable than PPO-based RLHF."));
        algorithms.add(algorithmEntry("KTO", "Kahneman-Tversky Optimization",
                "Uses prospect theory-inspired loss that works with unpaired binary feedback (thumbs up/down) rather than requiring preference pairs."));
        algorithms.add(algorithmEntry("ORPO", "Odds Ratio Preference Optimization",
                "Combines SFT and preference alignment in a single training stage by using odds ratio to distinguish chosen from rejected responses."));
        algorithms.add(algorithmEntry("PPO", "Proximal Policy Optimization",
                "Classic RLHF approach using a reward model and PPO to optimize the policy. Requires a trained reward model and is more complex to tune."));
        algorithms.add(algorithmEntry("GRPO", "Group Relative Policy Optimization",
                "Estimates baseline from group scores rather than a critic model, reducing memory requirements while maintaining alignment quality."));

        return algorithms;
    }

    // ==================== SSE Helper Methods ====================

    private void emitLog(String jobId, String level, String message) {
        TrainingLogEntry entry = TrainingLogEntry.builder()
                .timestamp(Instant.now().toString())
                .level(level)
                .message(message)
                .step(0)
                .loss(0.0)
                .learningRate(0.0)
                .build();

        List<TrainingLogEntry> logs = jobLogs.computeIfAbsent(jobId, k -> new CopyOnWriteArrayList<>());
        logs.add(entry);

        List<SseEmitter> emitters = jobEmitters.get(jobId);
        if (emitters != null) {
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().name("log").data(entry));
                } catch (Exception e) {
                    emitters.remove(emitter);
                }
            }
        }
    }

    private void updateJobStatus(String jobId, String status, int currentEpoch,
                                 double overallProgress, String message) {
        TrainingJobStatus current = activeJobs.get(jobId);
        if (current == null) return;

        TrainingJobStatus updated = TrainingJobStatus.builder()
                .jobId(jobId)
                .status(status)
                .modelId(current.getModelId())
                .datasetId(current.getDatasetId())
                .currentEpoch(currentEpoch)
                .totalEpochs(current.getTotalEpochs())
                .overallProgress(overallProgress)
                .metrics(current.getMetrics())
                .startedAt(current.getStartedAt())
                .elapsedMs(System.currentTimeMillis() - Instant.parse(current.getStartedAt()).toEpochMilli())
                .build();

        activeJobs.put(jobId, updated);

        List<SseEmitter> emitters = jobEmitters.get(jobId);
        if (emitters != null) {
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().name("status").data(updated));
                } catch (Exception e) {
                    emitters.remove(emitter);
                }
            }
        }
    }

    private void completeEmitters(String jobId) {
        List<SseEmitter> emitters = jobEmitters.get(jobId);
        if (emitters != null) {
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.complete();
                } catch (Exception e) {
                    log.warn("Failed to complete SSE emitter for job '{}'", jobId, e);
                }
            }
            emitters.clear();
        }
    }

    private void handleCancellation(String jobId, long startMs) {
        long elapsedMs = System.currentTimeMillis() - startMs;
        TrainingJobStatus current = activeJobs.get(jobId);
        TrainingJobStatus cancelled = TrainingJobStatus.builder()
                .jobId(jobId)
                .status("CANCELLED")
                .modelId(current != null ? current.getModelId() : "")
                .datasetId(current != null ? current.getDatasetId() : "")
                .startedAt(current != null ? current.getStartedAt() : Instant.now().toString())
                .completedAt(Instant.now().toString())
                .elapsedMs(elapsedMs)
                .build();
        activeJobs.put(jobId, cancelled);
        emitLog(jobId, "WARN", "Alignment training cancelled by user after " + (elapsedMs / 1000) + "s");
        completeEmitters(jobId);
        log.info("Alignment job cancelled: jobId={}, elapsed={}ms", jobId, elapsedMs);
    }

    // ==================== Internal Helpers ====================

    private File resolveModelFile(String modelId) {
        if (modelId == null || modelId.isEmpty()) return null;

        File direct = new File(modelId);
        if (direct.exists() && direct.isFile()) return direct;

        File modelDir = new File(modelsDir, modelId);
        if (modelDir.isDirectory()) {
            File fb = new File(modelDir, modelId + ".fb");
            if (fb.exists()) return fb;
            File[] fbFiles = modelDir.listFiles((dir, name) -> name.endsWith(".fb"));
            if (fbFiles != null && fbFiles.length > 0) return fbFiles[0];
        }

        File directFb = new File(modelsDir, modelId + ".fb");
        if (directFb.exists()) return directFb;

        return null;
    }

    private Map<String, String> algorithmEntry(String id, String name, String description) {
        Map<String, String> entry = new LinkedHashMap<>();
        entry.put("id", id);
        entry.put("name", name);
        entry.put("description", description);
        return entry;
    }

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        alignmentExecutor.shutdown();
        try {
            if (!alignmentExecutor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)) {
                alignmentExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            alignmentExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
