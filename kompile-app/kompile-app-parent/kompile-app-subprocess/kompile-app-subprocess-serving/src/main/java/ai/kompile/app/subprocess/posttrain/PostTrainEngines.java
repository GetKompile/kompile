/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.subprocess.posttrain;

import ai.kompile.app.subprocess.ModelWorkflowProgressReporter;
import ai.kompile.app.subprocess.ModelWorkflowSubprocessArgs;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.deeplearning4j.llm.eval.EvalConfig;
import org.eclipse.deeplearning4j.llm.eval.EvalResult;
import org.eclipse.deeplearning4j.llm.eval.EvalRunner;
import org.eclipse.deeplearning4j.llm.eval.PerplexityEvaluator;
import org.eclipse.deeplearning4j.llm.eval.SampleResult;
import org.eclipse.deeplearning4j.llm.eval.benchmark.ArcBenchmark;
import org.eclipse.deeplearning4j.llm.eval.benchmark.BenchmarkTask;
import org.eclipse.deeplearning4j.llm.eval.benchmark.Gsm8kBenchmark;
import org.eclipse.deeplearning4j.llm.eval.benchmark.HellaSwagBenchmark;
import org.eclipse.deeplearning4j.llm.eval.benchmark.MMLUBenchmark;
import org.eclipse.deeplearning4j.llm.eval.benchmark.TruthfulQABenchmark;
import org.eclipse.deeplearning4j.llm.generation.DecoderInputBuilder;
import org.eclipse.deeplearning4j.llm.generation.sampling.SamplingConfig;
import org.eclipse.deeplearning4j.llm.generation.TextGenerator;
import org.eclipse.deeplearning4j.llm.tokenizer.Tokenizer;
import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.factory.Nd4j;
import org.nd4j.linalg.indexing.NDArrayIndex;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Production post-training engines wired into {@code ModelWorkflowSubprocessMain}:
 * <ul>
 *   <li>Masked Causal-LM SFT &amp; Continued Pretraining (chat templates, assistant-only loss mask,
 *       padded batching, gradient accumulation, cosine warmup, grad clipping, AdamW, val split, checkpoints)</li>
 *   <li>Real Preference &amp; Online RLVR Alignment: DPO (Standard/IPO/rDPO), SimPO, ORPO, KTO,
 *       GRPO, DrGRPO, DAPO, and PPO with autoregressive rollouts + verifiable rewards</li>
 *   <li>Token-Level Masked KL + CE Knowledge Distillation</li>
 *   <li>Real Benchmark &amp; Verifiable Prompt Evaluation (with optional Base vs. Candidate diff)</li>
 * </ul>
 */
public final class PostTrainEngines {

    private static final String PT_TARGETS = "_pt_target_ids";
    private static final String PT_LOSS_MASK = "_pt_loss_mask";
    private static final String PT_SFT_LOSS = "_pt_sft_loss";

    private PostTrainEngines() {
    }

    @FunctionalInterface
    public interface CheckpointSaver {
        void saveClean(SameDiff graph, Path destination) throws Exception;
    }

    public record EngineOutcome(
            double initialLoss,
            double finalLoss,
            long stepsCompleted,
            Map<String, Object> extraMetrics
    ) {
    }

    // ==================== 1. Masked Causal-LM SFT / Pretraining ====================

    public static EngineOutcome runCausalSft(SameDiff sd,
                                             String inputVar,
                                             String logitsVar,
                                             long vocabSize,
                                             ModelWorkflowSubprocessArgs args,
                                             Tokenizer tokenizer,
                                             Path modelDir,
                                             Path outputDir,
                                             boolean maskPromptTokens,
                                             CheckpointSaver checkpointSaver,
                                             ModelWorkflowProgressReporter reporter) throws Exception {
        Map<String, Object> trainCfg = safeMap(args.trainingConfig());
        int epochs = posInt(trainCfg, "epochs", 1);
        int batchSize = posInt(trainCfg, "batchSize", 2);
        double lr = posDouble(trainCfg, "learningRate", 5e-5);
        String optimizer = strVal(trainCfg, "optimizer", "adamw");
        String lrSchedule = strVal(trainCfg, "lrSchedule", "cosine");
        double warmupRatio = nonNegDouble(trainCfg, "warmupRatio", 0.05);
        int gradAccum = posInt(trainCfg, "gradientAccumulationSteps", 1);
        double maxGradNorm = nonNegDouble(trainCfg, "maxGradNorm", 1.0);
        double weightDecay = nonNegDouble(trainCfg, "weightDecay", 0.01);
        int maxSeqLen = posInt(trainCfg, "maxSeqLength", 512);
        DspTrainingPlanManager planManager = DspTrainingPlanManager.fromConfig(trainCfg, args.options());
        planManager.configureGraph(sd);
        int effectiveMaxSeqLen = planManager.effectiveMaxSeqLen(maxSeqLen, 1);
        double valSplit = nonNegDouble(trainCfg, "valSplitRatio", 0.1);
        int evalEvery = posInt(trainCfg, "evalEverySteps", 0);
        int saveEvery = posInt(trainCfg, "saveEverySteps", 0);
        int maxSamples = posInt(trainCfg, "maxSamples", PostTrainData.DEFAULT_MAX_SAMPLES);
        boolean deduplicate = boolVal(trainCfg, "deduplicate", true);
        long seed = posInt(trainCfg, "seed", 42);
        PostTrainData.TemplateStyle templateStyle = PostTrainData.resolveTemplateStyle(
                strVal(trainCfg, "chatTemplate", "AUTO"), modelDir);

        reporter.phase("DATASET", 22.0,
                "Preparing " + (maskPromptTokens ? "assistant-masked SFT" : "pretraining")
                        + " dataset (template=" + templateStyle
                        + ", dsp=" + planManager.config().dspEnabled()
                        + ", bucket=" + planManager.config().bucketStrategy()
                        + ", maxTokens=" + planManager.config().maxTokensPerBatch() + ")");

        String memmapWidth = strVal(trainCfg, "memmapTokenWidth",
                args.options() != null && args.options().get("memmapTokenWidth") != null
                        ? String.valueOf(args.options().get("memmapTokenWidth")) : null);
        PostTrainData.SplitResult<PostTrainData.TokenizedSample> split = PostTrainData.prepareSftDataset(
                Path.of(args.datasetPath()), tokenizer, templateStyle, effectiveMaxSeqLen,
                maskPromptTokens, deduplicate, valSplit, maxSamples, seed, memmapWidth);
        if (split.train().isEmpty()) {
            throw new IllegalArgumentException("Dataset produced 0 trainable samples after formatting/masking: " + args.datasetPath());
        }

        DataType inDtype = resolveInputDtype(sd, inputVar);
        List<PostTrainData.SftBatch> trainBatches = PostTrainData.collateSftBatches(
                split.train(), batchSize, inDtype, 0, effectiveMaxSeqLen, planManager);
        List<PostTrainData.SftBatch> valBatches = PostTrainData.collateSftBatches(
                split.val(), batchSize, inDtype, 0, effectiveMaxSeqLen, planManager);
        if (trainBatches.isEmpty()) {
            throw new IllegalArgumentException("Dataset produced 0 SFT mini-batches");
        }

        long totalPromptTokens = split.train().stream().mapToLong(PostTrainData.TokenizedSample::promptTokens).sum();
        long totalResponseTokens = split.train().stream().mapToLong(PostTrainData.TokenizedSample::responseTokens).sum();
        reporter.log("INFO", String.format(Locale.ROOT,
                "Dataset ready: train=%d val=%d (dedupDropped=%d, filtered=%d), batches=%d, batchSize=%d, "
                        + "maxSeqLen=%d, maxTokensPerBatch=%d, bucket=%s/%d, dsp=%s(%s), "
                        + "promptTokensMasked=%d, assistantTokensTrained=%d, template=%s",
                split.train().size(), split.val().size(), split.deduplicatedDropped(), split.filteredDropped(),
                trainBatches.size(), batchSize, effectiveMaxSeqLen, planManager.config().maxTokensPerBatch(),
                planManager.config().bucketStrategy(), planManager.config().seqBucketSize(),
                planManager.config().dspEnabled(), planManager.config().executionMode(),
                totalPromptTokens, totalResponseTokens, templateStyle));

        SDVariable logits = sd.getVariable(logitsVar);
        SDVariable targetIds = getOrCreatePlaceholder(sd, PT_TARGETS, DataType.INT32, -1, -1);
        SDVariable lossMask = getOrCreatePlaceholder(sd, PT_LOSS_MASK, DataType.FLOAT, -1, -1);
        SDVariable lossVar = sd.hasVariable(PT_SFT_LOSS)
                ? sd.getVariable(PT_SFT_LOSS)
                : PostTrainOptimizerLoop.buildMaskedCausalLmLoss(sd, "_pt_sft", logits, targetIds, lossMask, vocabSize)
                .rename(PT_SFT_LOSS);

        long totalMicroSteps = (long) epochs * trainBatches.size();
        long totalOptSteps = Math.max(1L, (totalMicroSteps + gradAccum - 1L) / gradAccum);
        PostTrainOptimizerLoop.OptimizerOptions optOpts = new PostTrainOptimizerLoop.OptimizerOptions(
                optimizer, lr, lrSchedule, warmupRatio, 0.1, gradAccum, maxGradNorm, weightDecay, totalOptSteps);

        double initialLoss = Double.NaN;
        double lastLoss = Double.NaN;
        double lastValLoss = Double.NaN;
        double bestValLoss = Double.POSITIVE_INFINITY;
        double lastGradNorm = 0.0;
        long step = 0;
        long tokensProcessed = 0;
        long startNs = System.nanoTime();
        int checkpointsSaved = 0;

        try (PostTrainOptimizerLoop opt = new PostTrainOptimizerLoop(sd, lossVar.name(), optOpts, null, planManager)) {
            reporter.phase("TRAINING", 30.0,
                    "Training " + epochs + " epoch(s), " + totalMicroSteps + " step(s), gradAccum=" + gradAccum
                            + ", schedule=" + lrSchedule);
            for (int epoch = 1; epoch <= epochs; epoch++) {
                for (int bIdx = 0; bIdx < trainBatches.size(); bIdx++) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IllegalStateException("Workflow interrupted");
                    }
                    PostTrainData.SftBatch batch = trainBatches.get(bIdx);
                    boolean isLastInEpoch = (bIdx == trainBatches.size() - 1);
                    Map<String, INDArray> feed = buildLlmFeedMap(sd, inputVar, batch.inputIds(), batch.attentionMask());
                    feed.put(PT_TARGETS, batch.targetIds());
                    feed.put(PT_LOSS_MASK, batch.lossMask());

                    PostTrainOptimizerLoop.StepStats st = opt.microStep(feed, Collections.emptyList(), epoch, isLastInEpoch);
                    step++;
                    tokensProcessed += batch.activeTokens();
                    if (Double.isFinite(st.loss())) {
                        if (!Double.isFinite(initialLoss)) initialLoss = st.loss();
                        lastLoss = st.loss();
                    }
                    if (st.optimizerStepped()) {
                        lastGradNorm = st.gradNorm();
                    }

                    Double valLossNow = null;
                    if (!valBatches.isEmpty() && ((evalEvery > 0 && step % evalEvery == 0) || isLastInEpoch)) {
                        valLossNow = evaluateSftValidationLoss(sd, inputVar, lossVar.name(), valBatches);
                        if (Double.isFinite(valLossNow)) {
                            lastValLoss = valLossNow;
                            if (valLossNow < bestValLoss) {
                                bestValLoss = valLossNow;
                            }
                        }
                    }

                    if (saveEvery > 0 && step % saveEvery == 0 && checkpointSaver != null && outputDir != null) {
                        Path cp = outputDir.resolve("checkpoints").resolve("step-" + step + "." + args.effectiveSaveFormat());
                        Files.createDirectories(cp.getParent());
                        checkpointSaver.saveClean(sd, cp);
                        checkpointsSaved++;
                        reporter.log("INFO", "Saved checkpoint: " + cp.getFileName());
                    }

                    double elapsedSec = Math.max(1e-3, (System.nanoTime() - startNs) / 1e9);
                    Map<String, Object> extra = new LinkedHashMap<>();
                    extra.put("gradNorm", lastGradNorm);
                    extra.put("tokensPerSec", tokensProcessed / elapsedSec);
                    extra.put("activeTokens", batch.activeTokens());
                    extra.put("batchTokens", batch.totalTokens());
                    extra.putAll(planManager.toStepTelemetry());
                    if (valLossNow != null && Double.isFinite(valLossNow)) {
                        extra.put("valLoss", valLossNow);
                        if (valLossNow < 50.0) extra.put("valPerplexity", Math.exp(valLossNow));
                    }
                    double pct = 30.0 + (52.0 * step / Math.max(1L, totalMicroSteps));
                    reporter.metrics(epoch, epochs, step, totalMicroSteps,
                            Double.isFinite(st.loss()) ? st.loss() : null, st.learningRate(), pct, extra);
                }
            }
        } finally {
            closeAll(trainBatches);
            closeAll(valBatches);
        }

        Map<String, Object> extraMetrics = new LinkedHashMap<>();
        extraMetrics.put("chatTemplate", templateStyle.name());
        extraMetrics.put("maskPromptTokens", maskPromptTokens);
        extraMetrics.put("lrSchedule", lrSchedule);
        extraMetrics.put("gradientAccumulationSteps", gradAccum);
        extraMetrics.put("maxGradNorm", maxGradNorm);
        extraMetrics.put("weightDecay", weightDecay);
        extraMetrics.put("trainSamples", split.train().size());
        extraMetrics.put("valSamples", split.val().size());
        extraMetrics.put("deduplicatedDropped", split.deduplicatedDropped());
        extraMetrics.put("promptTokensMasked", totalPromptTokens);
        extraMetrics.put("assistantTokensTrained", totalResponseTokens);
        extraMetrics.put("finalGradNorm", lastGradNorm);
        extraMetrics.put("checkpointsSaved", checkpointsSaved);
        extraMetrics.putAll(planManager.toSummaryMetrics());
        if (Double.isFinite(lastValLoss)) {
            extraMetrics.put("valLoss", lastValLoss);
            extraMetrics.put("bestValLoss", bestValLoss);
            if (lastValLoss < 50.0) extraMetrics.put("valPerplexity", Math.exp(lastValLoss));
        }

        return new EngineOutcome(
                Double.isFinite(initialLoss) ? initialLoss : 0.0,
                Double.isFinite(lastLoss) ? lastLoss : 0.0,
                step,
                extraMetrics);
    }

    private static double evaluateSftValidationLoss(SameDiff sd,
                                                    String inputVar,
                                                    String lossVarName,
                                                    List<PostTrainData.SftBatch> valBatches) {
        double sum = 0.0;
        int count = 0;
        for (PostTrainData.SftBatch batch : valBatches) {
            Map<String, INDArray> feed = buildLlmFeedMap(sd, inputVar, batch.inputIds(), batch.attentionMask());
            feed.put(PT_TARGETS, batch.targetIds());
            feed.put(PT_LOSS_MASK, batch.lossMask());
            INDArray out = sd.outputSingle(feed, lossVarName);
            if (out != null) {
                double v = out.meanNumber().doubleValue();
                if (Double.isFinite(v)) {
                    sum += v;
                    count++;
                }
            }
        }
        return count > 0 ? sum / count : Double.NaN;
    }

    // ==================== 2. Real Alignment (DPO / SimPO / ORPO / KTO / GRPO / DrGRPO / DAPO / PPO) ====================

    public static EngineOutcome runAlignment(SameDiff policyGraph,
                                             File baseModelFile,
                                             String inputVar,
                                             String logitsVar,
                                             long vocabSize,
                                             ModelWorkflowSubprocessArgs args,
                                             Tokenizer tokenizer,
                                             Path modelDir,
                                             ModelWorkflowProgressReporter reporter) throws Exception {
        Map<String, Object> alignCfg = safeMap(args.alignmentConfig());
        String algorithm = strVal(alignCfg, "algorithm", "DPO").toUpperCase(Locale.ROOT).replace('-', '_');

        return switch (algorithm) {
            case "SIMPO" -> runOfflinePreferenceAlignment(policyGraph, baseModelFile, inputVar, logitsVar, vocabSize,
                    "SIMPO", args, tokenizer, modelDir, reporter);
            case "ORPO" -> runOfflinePreferenceAlignment(policyGraph, baseModelFile, inputVar, logitsVar, vocabSize,
                    "ORPO", args, tokenizer, modelDir, reporter);
            case "KTO" -> runKtoAlignment(policyGraph, baseModelFile, inputVar, logitsVar, vocabSize,
                    args, tokenizer, modelDir, reporter);
            case "GRPO", "DRGRPO", "DAPO", "GSPO", "PPO" -> runOnlineRlvrAlignment(
                    policyGraph, baseModelFile, inputVar, logitsVar, vocabSize,
                    algorithm, args, tokenizer, modelDir, reporter);
            default -> runOfflinePreferenceAlignment(policyGraph, baseModelFile, inputVar, logitsVar, vocabSize,
                    "DPO", args, tokenizer, modelDir, reporter);
        };
    }

    /**
     * Real DPO (Standard / IPO / rDPO), SimPO, and ORPO preference optimization over
     * {@code (prompt, chosen, rejected)} pairs with response-only token masking.
     */
    private static EngineOutcome runOfflinePreferenceAlignment(SameDiff policyGraph,
                                                               File baseModelFile,
                                                               String inputVar,
                                                               String logitsVar,
                                                               long vocabSize,
                                                               String algorithm,
                                                               ModelWorkflowSubprocessArgs args,
                                                               Tokenizer tokenizer,
                                                               Path modelDir,
                                                               ModelWorkflowProgressReporter reporter) throws Exception {
        Map<String, Object> alignCfg = safeMap(args.alignmentConfig());
        Map<String, Object> trainCfg = safeMap(args.trainingConfig());
        double beta = posDouble(alignCfg, "beta", "SIMPO".equals(algorithm) ? 2.0 : 0.1);
        double simpoGamma = nonNegDouble(alignCfg, "simpoGamma", 0.5);
        double orpoLambda = posDouble(alignCfg, "orpoLambda", 0.1);
        String variant = strVal(alignCfg, "variant", "STANDARD").toUpperCase(Locale.ROOT);
        double labelSmoothing = nonNegDouble(alignCfg, "labelSmoothing", 0.0);
        int epochs = posInt(trainCfg, "epochs", posInt(alignCfg, "epochs", 1));
        int batchSize = posInt(trainCfg, "batchSize", 2);
        double lr = posDouble(trainCfg, "learningRate", 5e-5);
        String optimizer = strVal(trainCfg, "optimizer", "adamw");
        String lrSchedule = strVal(trainCfg, "lrSchedule", "cosine");
        double warmupRatio = nonNegDouble(trainCfg, "warmupRatio", 0.1);
        int gradAccum = posInt(trainCfg, "gradientAccumulationSteps", 1);
        double maxGradNorm = nonNegDouble(trainCfg, "maxGradNorm", 1.0);
        double weightDecay = nonNegDouble(trainCfg, "weightDecay", 0.01);
        int maxSeqLen = posInt(trainCfg, "maxSeqLength", 512);
        DspTrainingPlanManager planManager = DspTrainingPlanManager.fromConfig(trainCfg, args.options());
        planManager.configureGraph(policyGraph);
        int effectiveMaxSeqLen = planManager.effectiveMaxSeqLen(maxSeqLen, 2);
        double valSplit = nonNegDouble(trainCfg, "valSplitRatio", 0.1);
        int maxSamples = posInt(trainCfg, "maxSamples", PostTrainData.DEFAULT_MAX_SAMPLES);
        boolean deduplicate = boolVal(trainCfg, "deduplicate", true);
        PostTrainData.TemplateStyle templateStyle = PostTrainData.resolveTemplateStyle(
                strVal(trainCfg, "chatTemplate", "AUTO"), modelDir);

        reporter.phase("DATASET", 20.0, "Loading preference pairs (prompt/chosen/rejected) for " + algorithm);
        PostTrainData.SplitResult<PostTrainData.PreferenceExample> split = PostTrainData.preparePreferenceDataset(
                Path.of(args.datasetPath()), tokenizer, templateStyle, effectiveMaxSeqLen, deduplicate, valSplit, maxSamples, 42L);
        if (split.train().isEmpty()) {
            throw new IllegalArgumentException(algorithm + " requires preference pairs with non-empty distinct 'chosen' and 'rejected' fields: " + args.datasetPath());
        }

        DataType inDtype = resolveInputDtype(policyGraph, inputVar);
        List<PostTrainData.PreferenceBatch> trainBatches = PostTrainData.collatePreferenceBatches(
                split.train(), batchSize, inDtype, 0, effectiveMaxSeqLen, planManager);
        List<PostTrainData.PreferenceBatch> valBatches = PostTrainData.collatePreferenceBatches(
                split.val(), batchSize, inDtype, 0, effectiveMaxSeqLen, planManager);

        boolean needsRefModel = "DPO".equals(algorithm);
        List<INDArray> refChosenLps = new ArrayList<>();
        List<INDArray> refRejectedLps = new ArrayList<>();

        if (needsRefModel) {
            reporter.phase("REF_LOGPROBS", 28.0, "Precomputing frozen reference log-probabilities (then freeing reference model)");
            SameDiff refModel = SameDiff.load(baseModelFile, false);
            DspTrainingPlanManager refPlanManager = new DspTrainingPlanManager(planManager.config());
            refPlanManager.configureGraph(refModel);
            try {
                for (PostTrainData.PreferenceBatch batch : trainBatches) {
                    Map<String, INDArray> cFeed = buildLlmFeedMap(refModel, inputVar, batch.chosenInputIds(), batch.chosenAttentionMask());
                    refPlanManager.prepareForStep(refModel, cFeed);
                    INDArray cLogits = refModel.outputSingle(cFeed, logitsVar);
                    refChosenLps.add(PostTrainOptimizerLoop.computeExternalMaskedLogProbs(
                            cLogits, batch.chosenTargetIds(), batch.chosenLossMask(), false));

                    Map<String, INDArray> rFeed = buildLlmFeedMap(refModel, inputVar, batch.rejectedInputIds(), batch.rejectedAttentionMask());
                    refPlanManager.prepareForStep(refModel, rFeed);
                    INDArray rLogits = refModel.outputSingle(rFeed, logitsVar);
                    refRejectedLps.add(PostTrainOptimizerLoop.computeExternalMaskedLogProbs(
                            rLogits, batch.rejectedTargetIds(), batch.rejectedLossMask(), false));
                }
            } finally {
                closeQuietly(refModel);
            }
        }

        // Build real in-graph preference loss on the policy model.
        // Chosen and rejected sequences are concatenated along batch dim [0..B-1] = chosen, [B..2B-1] = rejected
        // (padded to max(Tc, Tr) per step so both run in a single batched forward pass!).
        SDVariable logits = policyGraph.getVariable(logitsVar);
        SDVariable chosenIdx = policyGraph.placeHolder("_al_chosen_idx", DataType.INT64, -1);
        SDVariable rejectedIdx = policyGraph.placeHolder("_al_rejected_idx", DataType.INT64, -1);
        SDVariable chosenTargets = policyGraph.placeHolder("_al_chosen_targets", DataType.INT32, -1, -1);
        SDVariable rejectedTargets = policyGraph.placeHolder("_al_rejected_targets", DataType.INT32, -1, -1);
        SDVariable chosenMask = policyGraph.placeHolder("_al_chosen_mask", DataType.FLOAT, -1, -1);
        SDVariable rejectedMask = policyGraph.placeHolder("_al_rejected_mask", DataType.FLOAT, -1, -1);

        SDVariable chosenLogits = policyGraph.gather("_al_chosen_logits", logits, chosenIdx, 0);
        SDVariable rejectedLogits = policyGraph.gather("_al_rejected_logits", logits, rejectedIdx, 0);

        boolean lengthNorm = "SIMPO".equals(algorithm) || "ORPO".equals(algorithm);
        SDVariable chosenLp = PostTrainOptimizerLoop.buildMaskedSequenceLogProbs(
                policyGraph, "_al_c", chosenLogits, chosenTargets, chosenMask, vocabSize, lengthNorm);
        SDVariable rejectedLp = PostTrainOptimizerLoop.buildMaskedSequenceLogProbs(
                policyGraph, "_al_r", rejectedLogits, rejectedTargets, rejectedMask, vocabSize, lengthNorm);

        SDVariable lossVar;
        SDVariable rewardMarginVar;
        SDVariable chosenRewardVar;
        SDVariable rejectedRewardVar;
        String extraMetric1Name = "_al_reward_margin";
        String extraMetric2Name = "_al_chosen_reward";
        String extraMetric3Name = "_al_rejected_reward";

        if ("SIMPO".equals(algorithm)) {
            chosenRewardVar = chosenLp.mul(extraMetric2Name, beta);
            rejectedRewardVar = rejectedLp.mul(extraMetric3Name, beta);
            SDVariable lpDiff = chosenLp.sub("_simpo_diff", rejectedLp);
            rewardMarginVar = lpDiff.mul(extraMetric1Name, beta);
            SDVariable scaled = lpDiff.sub("_simpo_gamma", simpoGamma).mul("_simpo_scaled", beta);
            lossVar = stableNegLogSigmoid(policyGraph, "_simpo", scaled).mean("_al_loss");
        } else if ("ORPO".equals(algorithm)) {
            // SFT NLL on chosen: -mean(avg_chosen_lp)
            SDVariable sftLoss = chosenLp.neg("_orpo_neg_c").mean("_orpo_sft");
            // Log odds ratio: log(p / (1 - p)) = lp - log(1 - exp(lp))
            SDVariable cProb = policyGraph.math().clipByValue("_orpo_cp_clamp",
                    policyGraph.math().exp("_orpo_cp", chosenLp), 1e-7, 0.999999);
            SDVariable rProb = policyGraph.math().clipByValue("_orpo_rp_clamp",
                    policyGraph.math().exp("_orpo_rp", rejectedLp), 1e-7, 0.999999);
            SDVariable cLogOdds = chosenLp.sub("_orpo_clo", policyGraph.math().log("_orpo_lc",
                    policyGraph.constant("_orpo_1c", 1.0f).sub(cProb).add(1e-7)));
            SDVariable rLogOdds = rejectedLp.sub("_orpo_rlo", policyGraph.math().log("_orpo_lr",
                    policyGraph.constant("_orpo_1r", 1.0f).sub(rProb).add(1e-7)));
            SDVariable logOddsRatio = cLogOdds.sub(extraMetric1Name, rLogOdds);
            rewardMarginVar = logOddsRatio;
            chosenRewardVar = cLogOdds.rename(extraMetric2Name);
            rejectedRewardVar = rLogOdds.rename(extraMetric3Name);
            SDVariable oddsLoss = stableNegLogSigmoid(policyGraph, "_orpo", logOddsRatio).mean("_orpo_odds");
            lossVar = sftLoss.add("_al_loss", oddsLoss.mul("_orpo_weighted", orpoLambda));
        } else {
            // DPO (STANDARD / IPO / RDPO)
            SDVariable refChosen = policyGraph.placeHolder("_al_ref_chosen_lp", DataType.FLOAT, -1);
            SDVariable refRejected = policyGraph.placeHolder("_al_ref_rejected_lp", DataType.FLOAT, -1);
            chosenRewardVar = chosenLp.sub("_dpo_cr_diff", refChosen).mul(extraMetric2Name, beta);
            rejectedRewardVar = rejectedLp.sub("_dpo_rr_diff", refRejected).mul(extraMetric3Name, beta);
            rewardMarginVar = chosenRewardVar.sub(extraMetric1Name, rejectedRewardVar);

            if ("IPO".equals(variant)) {
                SDVariable rawDiff = chosenLp.sub("_ipo_pi", rejectedLp).sub("_ipo_ref", refChosen.sub(refRejected));
                SDVariable target = policyGraph.constant("_ipo_target", 1.0 / (2.0 * beta));
                SDVariable err = rawDiff.sub("_ipo_err", target);
                lossVar = err.mul("_ipo_sq", err).mean("_al_loss");
            } else if ("RDPO".equals(variant) && labelSmoothing > 0.0) {
                SDVariable posTerm = stableNegLogSigmoid(policyGraph, "_rdpo_pos", rewardMarginVar)
                        .mul("_rdpo_w1", 1.0 - labelSmoothing);
                SDVariable negTerm = stableNegLogSigmoid(policyGraph, "_rdpo_neg", rewardMarginVar.neg("_rdpo_nm"))
                        .mul("_rdpo_w2", labelSmoothing);
                lossVar = posTerm.add("_rdpo_sum", negTerm).mean("_al_loss");
            } else {
                lossVar = stableNegLogSigmoid(policyGraph, "_dpo", rewardMarginVar).mean("_al_loss");
            }
        }
        // Keep references alive
        String lossName = lossVar.name();
        String marginName = rewardMarginVar.name();
        String cRewName = chosenRewardVar.name();
        String rRewName = rejectedRewardVar.name();

        long totalMicroSteps = (long) epochs * trainBatches.size();
        long totalOptSteps = Math.max(1L, (totalMicroSteps + gradAccum - 1L) / gradAccum);
        PostTrainOptimizerLoop.OptimizerOptions optOpts = new PostTrainOptimizerLoop.OptimizerOptions(
                optimizer, lr, lrSchedule, warmupRatio, 0.1, gradAccum, maxGradNorm, weightDecay, totalOptSteps);

        double initialLoss = Double.NaN;
        double lastLoss = Double.NaN;
        double lastMargin = 0.0;
        double lastChosenRew = 0.0;
        double lastRejectedRew = 0.0;
        double totalAccHits = 0.0;
        long totalAccCount = 0;
        double lastGradNorm = 0.0;
        long step = 0;

        try (PostTrainOptimizerLoop opt = new PostTrainOptimizerLoop(policyGraph, lossName, optOpts, null, planManager)) {
            reporter.phase("TRAINING", 35.0,
                    "Running " + algorithm + " alignment (" + epochs + " epoch(s), " + totalMicroSteps
                            + " step(s), beta=" + beta + ", refModel=" + needsRefModel + ")");

            for (int epoch = 1; epoch <= epochs; epoch++) {
                for (int bIdx = 0; bIdx < trainBatches.size(); bIdx++) {
                    if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Workflow interrupted");
                    PostTrainData.PreferenceBatch batch = trainBatches.get(bIdx);
                    boolean isLastInEpoch = (bIdx == trainBatches.size() - 1);

                    // Pad chosen & rejected to shared sequence length so they concat cleanly along axis 0
                    long cSeq = batch.chosenInputIds().size(1);
                    long rSeq = batch.rejectedInputIds().size(1);
                    long maxSeq = Math.max(cSeq, rSeq);
                    int bSize = (int) batch.chosenInputIds().size(0);

                    INDArray cIn = pad2D(batch.chosenInputIds(), maxSeq, 0);
                    INDArray rIn = pad2D(batch.rejectedInputIds(), maxSeq, 0);
                    INDArray cTgt = pad2D(batch.chosenTargetIds(), maxSeq, 0);
                    INDArray rTgt = pad2D(batch.rejectedTargetIds(), maxSeq, 0);
                    INDArray cMask = pad2D(batch.chosenLossMask(), maxSeq, 0);
                    INDArray rMask = pad2D(batch.rejectedLossMask(), maxSeq, 0);
                    INDArray cAttn = pad2D(batch.chosenAttentionMask(), maxSeq, 0);
                    INDArray rAttn = pad2D(batch.rejectedAttentionMask(), maxSeq, 0);

                    INDArray batchedIn = Nd4j.concat(0, cIn, rIn);
                    INDArray batchedAttn = Nd4j.concat(0, cAttn, rAttn);
                    INDArray cIdxArr = Nd4j.arange(0, bSize).castTo(DataType.INT64);
                    INDArray rIdxArr = Nd4j.arange(bSize, 2L * bSize).castTo(DataType.INT64);

                    try {
                        Map<String, INDArray> feed = buildLlmFeedMap(policyGraph, inputVar, batchedIn, batchedAttn);
                        feed.put("_al_chosen_idx", cIdxArr);
                        feed.put("_al_rejected_idx", rIdxArr);
                        feed.put("_al_chosen_targets", cTgt);
                        feed.put("_al_rejected_targets", rTgt);
                        feed.put("_al_chosen_mask", cMask);
                        feed.put("_al_rejected_mask", rMask);
                        if (needsRefModel) {
                            feed.put("_al_ref_chosen_lp", refChosenLps.get(bIdx));
                            feed.put("_al_ref_rejected_lp", refRejectedLps.get(bIdx));
                        }

                        PostTrainOptimizerLoop.StepStats st = opt.microStep(
                                feed, List.of(marginName, cRewName, rRewName), epoch, isLastInEpoch);
                        step++;
                        if (Double.isFinite(st.loss())) {
                            if (!Double.isFinite(initialLoss)) initialLoss = st.loss();
                            lastLoss = st.loss();
                        }
                        if (st.optimizerStepped()) lastGradNorm = st.gradNorm();
                        lastMargin = st.extraOutputs().getOrDefault(marginName, 0.0);
                        lastChosenRew = st.extraOutputs().getOrDefault(cRewName, 0.0);
                        lastRejectedRew = st.extraOutputs().getOrDefault(rRewName, 0.0);
                        if (lastMargin > 0.0) totalAccHits += 1.0;
                        totalAccCount++;

                        Map<String, Object> extra = new LinkedHashMap<>();
                        extra.put("algorithm", algorithm);
                        extra.put("rewardMargin", lastMargin);
                        extra.put("chosenReward", lastChosenRew);
                        extra.put("rejectedReward", lastRejectedRew);
                        extra.put("rewardAccuracy", totalAccHits / Math.max(1L, totalAccCount));
                        extra.put("gradNorm", lastGradNorm);
                        extra.putAll(planManager.toStepTelemetry());

                        double pct = 35.0 + (47.0 * step / Math.max(1L, totalMicroSteps));
                        reporter.metrics(epoch, epochs, step, totalMicroSteps,
                                Double.isFinite(st.loss()) ? st.loss() : null, st.learningRate(), pct, extra);
                    } finally {
                        closeIfDifferent(cIn, batch.chosenInputIds());
                        closeIfDifferent(rIn, batch.rejectedInputIds());
                        closeIfDifferent(cTgt, batch.chosenTargetIds());
                        closeIfDifferent(rTgt, batch.rejectedTargetIds());
                        closeIfDifferent(cMask, batch.chosenLossMask());
                        closeIfDifferent(rMask, batch.rejectedLossMask());
                        closeIfDifferent(cAttn, batch.chosenAttentionMask());
                        closeIfDifferent(rAttn, batch.rejectedAttentionMask());
                        closeQuietly(batchedIn);
                        closeQuietly(batchedAttn);
                        closeQuietly(cIdxArr);
                        closeQuietly(rIdxArr);
                    }
                }
            }
        } finally {
            closeAll(trainBatches);
            closeAll(valBatches);
            for (INDArray a : refChosenLps) closeQuietly(a);
            for (INDArray a : refRejectedLps) closeQuietly(a);
        }

        Map<String, Object> extraMetrics = new LinkedHashMap<>();
        extraMetrics.put("algorithm", algorithm);
        extraMetrics.put("variant", variant);
        extraMetrics.put("beta", beta);
        extraMetrics.put("referenceFree", !needsRefModel);
        extraMetrics.put("trainPairs", split.train().size());
        extraMetrics.put("valPairs", split.val().size());
        extraMetrics.put("finalRewardMargin", lastMargin);
        extraMetrics.put("finalChosenReward", lastChosenRew);
        extraMetrics.put("finalRejectedReward", lastRejectedRew);
        extraMetrics.put("rewardAccuracy", totalAccCount > 0 ? totalAccHits / totalAccCount : 0.0);
        extraMetrics.put("finalGradNorm", lastGradNorm);
        extraMetrics.putAll(planManager.toSummaryMetrics());
        return new EngineOutcome(
                Double.isFinite(initialLoss) ? initialLoss : 0.0,
                Double.isFinite(lastLoss) ? lastLoss : 0.0,
                step,
                extraMetrics);
    }

    /**
     * Real KTO (Kahneman-Tversky Optimization) over unpaired binary desirable/undesirable samples.
     */
    private static EngineOutcome runKtoAlignment(SameDiff policyGraph,
                                                 File baseModelFile,
                                                 String inputVar,
                                                 String logitsVar,
                                                 long vocabSize,
                                                 ModelWorkflowSubprocessArgs args,
                                                 Tokenizer tokenizer,
                                                 Path modelDir,
                                                 ModelWorkflowProgressReporter reporter) throws Exception {
        Map<String, Object> alignCfg = safeMap(args.alignmentConfig());
        Map<String, Object> trainCfg = safeMap(args.trainingConfig());
        double beta = posDouble(alignCfg, "beta", 0.1);
        double lossAversion = posDouble(alignCfg, "lossAversion", 1.33);
        int epochs = posInt(trainCfg, "epochs", 1);
        int batchSize = posInt(trainCfg, "batchSize", 2);
        double lr = posDouble(trainCfg, "learningRate", 5e-5);
        int maxSeqLen = posInt(trainCfg, "maxSeqLength", 512);
        DspTrainingPlanManager planManager = DspTrainingPlanManager.fromConfig(trainCfg, args.options());
        planManager.configureGraph(policyGraph);
        int effectiveMaxSeqLen = planManager.effectiveMaxSeqLen(maxSeqLen, 1);
        PostTrainData.TemplateStyle templateStyle = PostTrainData.resolveTemplateStyle(
                strVal(trainCfg, "chatTemplate", "AUTO"), modelDir);

        reporter.phase("DATASET", 20.0, "Loading binary feedback dataset for KTO");
        PostTrainData.SplitResult<PostTrainData.KtoExample> split = PostTrainData.prepareKtoDataset(
                Path.of(args.datasetPath()), tokenizer, templateStyle, effectiveMaxSeqLen, true, 0.0, PostTrainData.DEFAULT_MAX_SAMPLES, 42L);
        if (split.train().isEmpty()) {
            throw new IllegalArgumentException("KTO dataset produced 0 samples: " + args.datasetPath());
        }

        DataType inDtype = resolveInputDtype(policyGraph, inputVar);
        List<PostTrainData.KtoBatch> batches = PostTrainData.collateKtoBatches(
                split.train(), batchSize, inDtype, 0, effectiveMaxSeqLen, planManager);

        reporter.phase("REF_LOGPROBS", 28.0, "Precomputing reference log-probabilities for KTO");
        List<INDArray> refLps = new ArrayList<>(batches.size());
        SameDiff refModel = SameDiff.load(baseModelFile, false);
        DspTrainingPlanManager refPlanManager = new DspTrainingPlanManager(planManager.config());
        refPlanManager.configureGraph(refModel);
        try {
            for (PostTrainData.KtoBatch b : batches) {
                Map<String, INDArray> feed = buildLlmFeedMap(refModel, inputVar, b.inputIds(), b.attentionMask());
                refPlanManager.prepareForStep(refModel, feed);
                INDArray refLogits = refModel.outputSingle(feed, logitsVar);
                refLps.add(PostTrainOptimizerLoop.computeExternalMaskedLogProbs(
                        refLogits, b.targetIds(), b.lossMask(), false));
            }
        } finally {
            closeQuietly(refModel);
        }

        SDVariable logits = policyGraph.getVariable(logitsVar);
        SDVariable targetIds = policyGraph.placeHolder("_kto_targets", DataType.INT32, -1, -1);
        SDVariable lossMask = policyGraph.placeHolder("_kto_mask", DataType.FLOAT, -1, -1);
        SDVariable desirability = policyGraph.placeHolder("_kto_desirable", DataType.FLOAT, -1);
        SDVariable refLp = policyGraph.placeHolder("_kto_ref_lp", DataType.FLOAT, -1);
        SDVariable klRef = policyGraph.placeHolder("_kto_kl_ref", DataType.FLOAT, -1);

        SDVariable piLp = PostTrainOptimizerLoop.buildMaskedSequenceLogProbs(
                policyGraph, "_kto_pi", logits, targetIds, lossMask, vocabSize, false);
        SDVariable logRatio = piLp.sub("_kto_lr", refLp);
        SDVariable dLoss = policyGraph.constant("_kto_1d", 1.0f)
                .sub(policyGraph.nn().sigmoid("_kto_sig_d", logRatio.sub(klRef).mul(beta)))
                .mul("_kto_ld", lossAversion);
        SDVariable uLoss = policyGraph.constant("_kto_1u", 1.0f)
                .sub(policyGraph.nn().sigmoid("_kto_sig_u", klRef.sub(logRatio).mul(beta)));
        SDVariable invDes = policyGraph.constant("_kto_1i", 1.0f).sub(desirability);
        SDVariable lossVar = desirability.mul(dLoss).add(invDes.mul(uLoss)).mean("_kto_loss");

        long totalSteps = (long) epochs * batches.size();
        PostTrainOptimizerLoop.OptimizerOptions optOpts = new PostTrainOptimizerLoop.OptimizerOptions(
                strVal(trainCfg, "optimizer", "adamw"), lr, strVal(trainCfg, "lrSchedule", "cosine"),
                nonNegDouble(trainCfg, "warmupRatio", 0.1), 0.1,
                posInt(trainCfg, "gradientAccumulationSteps", 1),
                nonNegDouble(trainCfg, "maxGradNorm", 1.0),
                nonNegDouble(trainCfg, "weightDecay", 0.01),
                totalSteps);

        double initialLoss = Double.NaN;
        double lastLoss = Double.NaN;
        double lastKl = 0.0;
        long step = 0;

        try (PostTrainOptimizerLoop opt = new PostTrainOptimizerLoop(policyGraph, lossVar.name(), optOpts, null, planManager)) {
            reporter.phase("TRAINING", 35.0, "Running KTO alignment (" + totalSteps + " step(s))");
            for (int epoch = 1; epoch <= epochs; epoch++) {
                for (int bIdx = 0; bIdx < batches.size(); bIdx++) {
                    PostTrainData.KtoBatch b = batches.get(bIdx);
                    Map<String, INDArray> baseFeed = buildLlmFeedMap(policyGraph, inputVar, b.inputIds(), b.attentionMask());
                    INDArray curLogits = policyGraph.outputSingle(baseFeed, logitsVar);
                    INDArray curLp = PostTrainOptimizerLoop.computeExternalMaskedLogProbs(curLogits, b.targetIds(), b.lossMask(), false);
                    double klMean = Math.max(0.0, curLp.sub(refLps.get(bIdx)).meanNumber().doubleValue());
                    lastKl = klMean;
                    INDArray klArr = Nd4j.valueArrayOf(new long[]{b.inputIds().size(0)}, klMean, DataType.FLOAT);
                    try {
                        Map<String, INDArray> feed = buildLlmFeedMap(policyGraph, inputVar, b.inputIds(), b.attentionMask());
                        feed.put("_kto_targets", b.targetIds());
                        feed.put("_kto_mask", b.lossMask());
                        feed.put("_kto_desirable", b.desirability());
                        feed.put("_kto_ref_lp", refLps.get(bIdx));
                        feed.put("_kto_kl_ref", klArr);

                        PostTrainOptimizerLoop.StepStats st = opt.microStep(feed, Collections.emptyList(), epoch, bIdx == batches.size() - 1);
                        step++;
                        if (Double.isFinite(st.loss())) {
                            if (!Double.isFinite(initialLoss)) initialLoss = st.loss();
                            lastLoss = st.loss();
                        }
                        double pct = 35.0 + (47.0 * step / Math.max(1L, totalSteps));
                        Map<String, Object> ktoExtra = new LinkedHashMap<>();
                        ktoExtra.put("algorithm", "KTO");
                        ktoExtra.put("kl", klMean);
                        ktoExtra.put("gradNorm", st.gradNorm());
                        ktoExtra.putAll(planManager.toStepTelemetry());
                        reporter.metrics(epoch, epochs, step, totalSteps,
                                Double.isFinite(st.loss()) ? st.loss() : null, st.learningRate(), pct, ktoExtra);
                    } finally {
                        closeQuietly(curLp);
                        closeQuietly(klArr);
                    }
                }
            }
        } finally {
            closeAll(batches);
            for (INDArray a : refLps) closeQuietly(a);
        }

        Map<String, Object> ktoSummary = new LinkedHashMap<>();
        ktoSummary.put("algorithm", "KTO");
        ktoSummary.put("beta", beta);
        ktoSummary.put("lossAversion", lossAversion);
        ktoSummary.put("finalKl", lastKl);
        ktoSummary.put("trainSamples", split.train().size());
        ktoSummary.putAll(planManager.toSummaryMetrics());
        return new EngineOutcome(
                Double.isFinite(initialLoss) ? initialLoss : 0.0,
                Double.isFinite(lastLoss) ? lastLoss : 0.0,
                step,
                ktoSummary);
    }

    private static final ObjectMapper JSON_MAPPER = JsonUtils.standardMapper();

    /**
     * Real Online RLVR & Multi-Turn RL Environment (RLE) trainer supporting
     * GRPO / DrGRPO / DAPO / GSPO / PPO:
     * <ul>
     *   <li>Stateful multi-turn environment episodes ({@code VERIFIER}, {@code SANDBOX_SHELL}, {@code HTTP}, {@code MCP})
     *       with exact token-ID retention and observation masking ({@code loss_mask=1} only on policy tokens)</li>
     *   <li>Composite multi-criterion rubrics, step-level discounted returns ({@code gamma}), and LLM-as-a-Judge</li>
     *   <li>Token-level clipped surrogate + Schulman k3 KL ({@code GRPO}/{@code DrGRPO}/{@code DAPO}/{@code PPO})
     *       and sequence-level ratio ({@code GSPO}), with multi-epoch inner updates ({@code rlEpochs})</li>
     *   <li>DAPO dynamic zero-variance group filtering, truncation masking, parallel env worker pool,
     *       off-policy replay buffer, pass-rate curriculum sampling, and persisted trajectory logs</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    private static EngineOutcome runOnlineRlvrAlignment(SameDiff policyGraph,
                                                        File baseModelFile,
                                                        String inputVar,
                                                        String logitsVar,
                                                        long vocabSize,
                                                        String algorithm,
                                                        ModelWorkflowSubprocessArgs args,
                                                        Tokenizer tokenizer,
                                                        Path modelDir,
                                                        ModelWorkflowProgressReporter reporter) throws Exception {
        Map<String, Object> alignCfg = safeMap(args.alignmentConfig());
        Map<String, Object> trainCfg = safeMap(args.trainingConfig());
        Map<String, Object> envCfg = alignCfg.get("environment") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();

        int epochs = posInt(trainCfg, "epochs", 1);
        int groupSize = Math.max(2, posInt(alignCfg, "groupSize", "PPO".equals(algorithm) ? 2 : 4));
        int maxNewTokens = Math.max(4, posInt(alignCfg, "maxNewTokens", 32));
        int maxSeqLen = Math.max(32, posInt(trainCfg, "maxSeqLength", 256));
        DspTrainingPlanManager planManager = DspTrainingPlanManager.fromConfig(trainCfg, args.options());
        planManager.configureGraph(policyGraph);
        maxSeqLen = Math.max(32, planManager.effectiveMaxSeqLen(maxSeqLen, groupSize));
        int maxPromptLen = Math.max(8, maxSeqLen - maxNewTokens);
        double temperature = posDouble(alignCfg, "temperature", 0.8);
        double klPenalty = nonNegDouble(alignCfg, "klPenalty", posDouble(alignCfg, "beta", 0.04));
        double clipEpsLow = posDouble(alignCfg, "clipEpsilon", 0.2);
        double clipEpsHigh = "DAPO".equals(algorithm)
                ? posDouble(alignCfg, "clipEpsilonHigh", 0.28)
                : clipEpsLow;
        double lr = posDouble(trainCfg, "learningRate", 1e-5);
        String verifierType = strVal(alignCfg, "verifierType", "AUTO");
        String verifierPattern = strVal(alignCfg, "verifierPattern", null);
        String verifierCommand = strVal(alignCfg, "verifierCommand", null);

        // RLE configuration knobs
        Object rawRubric = envCfg.containsKey("rubric") ? envCfg.get("rubric") : alignCfg.get("rubric");
        List<RlRubrics.Criterion> rubricCriteria = RlRubrics.parseCriteria(rawRubric);
        RlEnvironment.EnvAdapter envAdapter = RlEnvironment.create(alignCfg, rubricCriteria);
        int maxTurns = envAdapter.maxTurns();
        double gamma = Math.max(0.0, Math.min(1.0,
                nonNegDouble(alignCfg, "gamma", nonNegDouble(envCfg, "gamma", 0.99))));
        int rlEpochs = Math.max(1, Math.min(8, posInt(alignCfg, "rlEpochs",
                ("PPO".equals(algorithm) || maxTurns > 1) ? 2 : 1)));
        boolean dynamicSampling = boolVal(alignCfg, "dynamicSampling", "DAPO".equals(algorithm));
        int maxResampleAttempts = Math.max(1, Math.min(4, posInt(alignCfg, "maxResampleAttempts", 2)));
        boolean maskTruncated = boolVal(alignCfg, "maskTruncatedCompletions", false);
        double overlongPenalty = nonNegDouble(alignCfg, "overlongPenalty", 0.0);
        int parallelRollouts = Math.max(1, Math.min(groupSize,
                posInt(alignCfg, "parallelRollouts", "VERIFIER".equals(envAdapter.type()) ? 1 : Math.min(4, groupSize))));
        int replayBufferCap = Math.max(0, Math.min(64, posInt(alignCfg, "replayBufferSize", 0)));
        boolean curriculumEnabled = boolVal(alignCfg, "curriculumEnabled", false);
        boolean tokenLevelRatio = !"GSPO".equals(algorithm);

        PostTrainData.TemplateStyle templateStyle = PostTrainData.resolveTemplateStyle(
                strVal(trainCfg, "chatTemplate", "AUTO"), modelDir);

        reporter.phase("DATASET", 20.0, "Loading verifiable prompts for online " + algorithm
                + " [" + envAdapter.type() + ", turns<=" + maxTurns + ", G=" + groupSize + ", mu=" + rlEpochs + "]");
        List<PostTrainData.RlvrExample> prompts = PostTrainData.prepareRlvrDataset(
                Path.of(args.datasetPath()), tokenizer, templateStyle, maxPromptLen,
                verifierType, verifierPattern, verifierCommand, posInt(trainCfg, "maxSamples", 2048));
        if (prompts.isEmpty()) {
            envAdapter.close();
            throw new IllegalArgumentException(algorithm + " dataset produced 0 prompts: " + args.datasetPath());
        }

        // Load frozen reference model for KL penalty (and optional SameDiff reward model)
        SameDiff refModel = SameDiff.load(baseModelFile, false);
        DspTrainingPlanManager refPlanManager = new DspTrainingPlanManager(planManager.config());
        refPlanManager.configureGraph(refModel);
        SameDiff rewardModel = null;
        if (args.rewardModelPath() != null && !args.rewardModelPath().isBlank()) {
            File rf = new File(args.rewardModelPath());
            if (rf.isFile()) {
                rewardModel = SameDiff.load(rf, false);
                planManager.configureGraph(rewardModel);
                reporter.log("INFO", "Loaded SameDiff reward model: " + rf.getName());
            }
        }

        // Build in-graph GRPO/DrGRPO/DAPO/GSPO/PPO clipped surrogate + Schulman k3 KL loss
        SDVariable logits = policyGraph.getVariable(logitsVar);
        SDVariable targetIds = policyGraph.placeHolder("_rl_targets", DataType.INT32, -1, -1);
        SDVariable lossMask = policyGraph.placeHolder("_rl_mask", DataType.FLOAT, -1, -1);
        SDVariable oldLp;
        SDVariable refLp;
        SDVariable advantages;
        SDVariable totalLoss;
        SDVariable klMean;

        if (tokenLevelRatio) {
            // Token-level clipped importance ratio & token-level Schulman k3 KL (masked to policy tokens)
            oldLp = policyGraph.placeHolder("_rl_old_lp", DataType.FLOAT, -1, -1);
            refLp = policyGraph.placeHolder("_rl_ref_lp", DataType.FLOAT, -1, -1);
            advantages = policyGraph.placeHolder("_rl_advantages", DataType.FLOAT, -1, -1);

            SDVariable curTokLp = PostTrainOptimizerLoop.buildMaskedTokenLogProbs(
                    policyGraph, "_rl_pi", logits, targetIds, lossMask, vocabSize);
            SDVariable logRatio = curTokLp.sub("_rl_log_ratio", oldLp);
            SDVariable clampedLogRatio = policyGraph.math().clipByValue("_rl_lr_clip", logRatio, -10.0, 10.0);
            SDVariable ratio = policyGraph.math().exp("_rl_ratio", clampedLogRatio);
            SDVariable clippedRatio = policyGraph.math().clipByValue("_rl_clipped_ratio", ratio, 1.0 - clipEpsLow, 1.0 + clipEpsHigh);

            SDVariable surr1 = ratio.mul("_rl_surr1", advantages);
            SDVariable surr2 = clippedRatio.mul("_rl_surr2", advantages);
            SDVariable maskedSurr = policyGraph.math().min("_rl_min_surr", surr1, surr2).mul("_rl_masked_surr", lossMask);
            SDVariable activeTokens = lossMask.sum("_rl_active_toks").add("_rl_tok_eps", 1e-8);
            SDVariable policyLoss = maskedSurr.sum("_rl_surr_sum").neg("_rl_neg_surr").div("_rl_policy_loss", activeTokens);

            SDVariable refDiff = policyGraph.math().clipByValue("_rl_ref_diff", refLp.sub(curTokLp), -10.0, 10.0);
            SDVariable klTok = policyGraph.math().exp("_rl_kl_exp", refDiff)
                    .sub("_rl_kl_sub", refDiff)
                    .sub("_rl_kl_one", 1.0f)
                    .mul("_rl_kl_masked", lossMask);
            klMean = klTok.sum("_rl_kl_sum").div("_rl_kl_mean", activeTokens);
            totalLoss = policyLoss.add("_rl_loss", klMean.mul("_rl_kl_weighted", klPenalty));
        } else {
            // GSPO sequence-level length-normalized importance ratio
            oldLp = policyGraph.placeHolder("_rl_old_lp", DataType.FLOAT, -1);
            refLp = policyGraph.placeHolder("_rl_ref_lp", DataType.FLOAT, -1);
            advantages = policyGraph.placeHolder("_rl_advantages", DataType.FLOAT, -1);

            SDVariable curLp = PostTrainOptimizerLoop.buildMaskedSequenceLogProbs(
                    policyGraph, "_rl_pi", logits, targetIds, lossMask, vocabSize, true);
            SDVariable logRatio = curLp.sub("_rl_log_ratio", oldLp);
            SDVariable clampedLogRatio = policyGraph.math().clipByValue("_rl_lr_clip", logRatio, -10.0, 10.0);
            SDVariable ratio = policyGraph.math().exp("_rl_ratio", clampedLogRatio);
            SDVariable clippedRatio = policyGraph.math().clipByValue("_rl_clipped_ratio", ratio, 1.0 - clipEpsLow, 1.0 + clipEpsHigh);

            SDVariable surr1 = ratio.mul("_rl_surr1", advantages);
            SDVariable surr2 = clippedRatio.mul("_rl_surr2", advantages);
            SDVariable policyLoss = policyGraph.math().min("_rl_min_surr", surr1, surr2).neg("_rl_neg_surr").mean("_rl_policy_loss");

            SDVariable refDiff = policyGraph.math().clipByValue("_rl_ref_diff", refLp.sub(curLp), -10.0, 10.0);
            SDVariable klPerSeq = policyGraph.math().exp("_rl_kl_exp", refDiff)
                    .sub("_rl_kl_sub", refDiff)
                    .sub("_rl_kl_one", 1.0f);
            klMean = klPerSeq.mean("_rl_kl_mean");
            totalLoss = policyLoss.add("_rl_loss", klMean.mul("_rl_kl_weighted", klPenalty));
        }

        long totalSteps = (long) epochs * prompts.size() * rlEpochs;
        PostTrainOptimizerLoop.OptimizerOptions optOpts = new PostTrainOptimizerLoop.OptimizerOptions(
                strVal(trainCfg, "optimizer", "adamw"), lr, strVal(trainCfg, "lrSchedule", "cosine"),
                nonNegDouble(trainCfg, "warmupRatio", 0.05), 0.1,
                posInt(trainCfg, "gradientAccumulationSteps", 1),
                nonNegDouble(trainCfg, "maxGradNorm", 1.0),
                nonNegDouble(trainCfg, "weightDecay", 0.01),
                totalSteps);

        DataType inDtype = resolveInputDtype(policyGraph, inputVar);
        Random rng = new Random(posInt(trainCfg, "seed", 42));
        ExecutorService envPool = parallelRollouts > 1
                ? Executors.newFixedThreadPool(parallelRollouts)
                : null;
        final Object policyLock = new Object();

        // Curriculum per-prompt tracking + trajectory ring buffer + off-policy replay buffer
        int[] promptAttempts = new int[prompts.size()];
        int[] promptPasses = new int[prompts.size()];
        List<RlEnvironment.TrajectoryRecord> recentTrajectories = new ArrayList<>();
        List<ReplayGroupEntry> replayBuffer = new ArrayList<>();
        Map<String, double[]> criterionAccum = new LinkedHashMap<>();

        double initialLoss = Double.NaN;
        double lastLoss = Double.NaN;
        double totalRewardSum = 0.0;
        long totalRollouts = 0;
        long totalPassed = 0;
        long totalTruncated = 0;
        long totalTurns = 0;
        long skippedZeroVarGroups = 0;
        long replayUpdates = 0;
        double totalRespLen = 0.0;
        double lastKl = 0.0;
        double lastMeanReward = 0.0;
        double lastPassRate = 0.0;
        long step = 0;

        try (PostTrainOptimizerLoop opt = new PostTrainOptimizerLoop(policyGraph, totalLoss.name(), optOpts, null, planManager)) {
            reporter.phase("TRAINING", 30.0,
                    "Running online " + algorithm + " RLE (" + prompts.size() + " prompts x G=" + groupSize
                            + ", env=" + envAdapter.type() + ", maxTurns=" + maxTurns
                            + ", mu=" + rlEpochs + ", tokenLevel=" + tokenLevelRatio + ")");

            for (int epoch = 1; epoch <= epochs; epoch++) {
                for (int iter = 0; iter < prompts.size(); iter++) {
                    if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("Workflow interrupted");
                    int pIdx = curriculumEnabled
                            ? selectCurriculumPrompt(promptAttempts, promptPasses, iter, rng)
                            : iter;
                    PostTrainData.RlvrExample ex = prompts.get(pIdx);

                    // 1. Collect G multi-turn rollouts (with optional DAPO dynamic resampling on zero variance)
                    List<EpisodeRollout> collected = null;
                    double meanR = 0.0;
                    double stdR = 0.0;
                    int attempts = dynamicSampling ? maxResampleAttempts : 1;

                    for (int attempt = 0; attempt < attempts; attempt++) {
                        collected = collectRolloutGroup(
                                envAdapter, ex, pIdx, groupSize, maxTurns, maxNewTokens, maxSeqLen,
                                temperature, gamma, overlongPenalty, maskTruncated,
                                policyGraph, rewardModel, inputVar, logitsVar, tokenizer, inDtype,
                                rng, envPool, policyLock);
                        double sumR = 0.0;
                        for (EpisodeRollout er : collected) sumR += er.totalReward;
                        meanR = sumR / groupSize;
                        double varR = 0.0;
                        for (EpisodeRollout er : collected) {
                            double d = er.totalReward - meanR;
                            varR += d * d;
                        }
                        stdR = Math.sqrt(varR / groupSize);
                        if (!dynamicSampling || stdR >= 1e-6) {
                            break;
                        }
                    }

                    // 2. Update curriculum, trajectory logs, and group stats
                    int groupPassed = 0;
                    double groupLenSum = 0.0;
                    for (EpisodeRollout er : collected) {
                        promptAttempts[pIdx]++;
                        if (er.passed) {
                            groupPassed++;
                            promptPasses[pIdx]++;
                        }
                        if (er.truncated) totalTruncated++;
                        totalTurns += er.turns.size();
                        groupLenSum += er.policyTokens;
                        for (Map.Entry<String, Double> ce : er.criterionScores.entrySet()) {
                            double[] acc = criterionAccum.computeIfAbsent(ce.getKey(), k -> new double[2]);
                            acc[0] += ce.getValue();
                            acc[1] += 1.0;
                        }
                    }
                    totalRewardSum += meanR * groupSize;
                    totalRollouts += groupSize;
                    totalPassed += groupPassed;
                    totalRespLen += groupLenSum;
                    lastMeanReward = meanR;
                    lastPassRate = (double) groupPassed / groupSize;

                    // Compute advantages (sequence + per-token turn-attributed)
                    float[] seqAdv = new float[groupSize];
                    for (int g = 0; g < groupSize; g++) {
                        EpisodeRollout er = collected.get(g);
                        if ("DRGRPO".equals(algorithm) || "PPO".equals(algorithm)) {
                            seqAdv[g] = (float) (er.discountedReturn - meanR);
                        } else {
                            seqAdv[g] = stdR < 1e-6 ? 0.0f : (float) ((er.discountedReturn - meanR) / (stdR + 1e-6));
                        }
                        if (recentTrajectories.size() >= 32) {
                            recentTrajectories.remove(0);
                        }
                        recentTrajectories.add(new RlEnvironment.TrajectoryRecord(
                                "task-" + pIdx + "-e" + epoch + "-g" + g,
                                envAdapter.type(),
                                truncatePreview(ex.promptText(), 180),
                                er.turns,
                                er.totalReward,
                                er.discountedReturn,
                                seqAdv[g],
                                er.passed,
                                er.truncated,
                                er.policyTokens,
                                er.envTokens,
                                er.criterionScores,
                                er.detail));
                    }

                    // DAPO dynamic zero-variance skip (optionally fall back to replay buffer)
                    boolean zeroVar = stdR < 1e-6;
                    List<PostTrainData.TokenizedSample> samplesForUpdate = null;
                    float[][] tokenAdvMatrix = null;
                    float[] seqAdvForUpdate = seqAdv;

                    if (zeroVar && dynamicSampling) {
                        skippedZeroVarGroups++;
                        if (!replayBuffer.isEmpty()) {
                            ReplayGroupEntry rep = replayBuffer.get(rng.nextInt(replayBuffer.size()));
                            samplesForUpdate = rep.samples;
                            tokenAdvMatrix = rep.tokenAdvMatrix;
                            seqAdvForUpdate = rep.seqAdv;
                            replayUpdates++;
                        } else {
                            step += rlEpochs;
                            continue;
                        }
                    } else {
                        samplesForUpdate = new ArrayList<>(groupSize);
                        int maxLen = 0;
                        for (EpisodeRollout er : collected) {
                            samplesForUpdate.add(er.sample);
                            if (er.sample.inputIds().length > maxLen) maxLen = er.sample.inputIds().length;
                        }
                        tokenAdvMatrix = buildTokenAdvantageMatrix(collected, seqAdv, meanR, stdR, algorithm, maxLen);
                        if (replayBufferCap > 0 && !zeroVar) {
                            if (replayBuffer.size() >= replayBufferCap) {
                                replayBuffer.remove(0);
                            }
                            replayBuffer.add(new ReplayGroupEntry(samplesForUpdate, tokenAdvMatrix, seqAdv));
                        }
                    }

                    // 3. Collate group rollouts to a DSP-bucketed sequence length & precompute old/ref log-probs
                    int rawGroupMax = 1;
                    for (PostTrainData.TokenizedSample s : samplesForUpdate) {
                        if (s != null && s.inputIds().length > rawGroupMax) rawGroupMax = s.inputIds().length;
                    }
                    int bucketGroupLen = planManager.resolveBucketLength(rawGroupMax, maxSeqLen);
                    PostTrainData.SftBatch groupBatch = PostTrainData.collateSingleSftBatchPaddedTo(
                            samplesForUpdate, inDtype, 0, bucketGroupLen);
                    if (groupBatch == null) {
                        continue;
                    }
                    INDArray oldLpArr = null;
                    INDArray refLpArr = null;
                    INDArray advInd = tokenLevelRatio
                            ? Nd4j.createFromArray(padAdvantageMatrix(tokenAdvMatrix, (int) groupBatch.targetIds().size(1))).castTo(DataType.FLOAT)
                            : Nd4j.createFromArray(seqAdvForUpdate).castTo(DataType.FLOAT);
                    try {
                        Map<String, INDArray> polFeed = buildLlmFeedMap(policyGraph, inputVar, groupBatch.inputIds(), groupBatch.attentionMask());
                        INDArray oldLogits = policyGraph.outputSingle(polFeed, logitsVar);
                        oldLpArr = tokenLevelRatio
                                ? PostTrainOptimizerLoop.computeExternalMaskedTokenLogProbs(oldLogits, groupBatch.targetIds(), groupBatch.lossMask())
                                : PostTrainOptimizerLoop.computeExternalMaskedLogProbs(oldLogits, groupBatch.targetIds(), groupBatch.lossMask(), true);

                        Map<String, INDArray> refFeed = buildLlmFeedMap(refModel, inputVar, groupBatch.inputIds(), groupBatch.attentionMask());
                        refPlanManager.prepareForStep(refModel, refFeed);
                        INDArray refLogits = refModel.outputSingle(refFeed, logitsVar);
                        refLpArr = tokenLevelRatio
                                ? PostTrainOptimizerLoop.computeExternalMaskedTokenLogProbs(refLogits, groupBatch.targetIds(), groupBatch.lossMask())
                                : PostTrainOptimizerLoop.computeExternalMaskedLogProbs(refLogits, groupBatch.targetIds(), groupBatch.lossMask(), true);

                        // 4. Multi-epoch inner PPO/GRPO/DAPO policy gradient updates (mu >= 1)
                        for (int inner = 0; inner < rlEpochs; inner++) {
                            Map<String, INDArray> stepFeed = buildLlmFeedMap(policyGraph, inputVar, groupBatch.inputIds(), groupBatch.attentionMask());
                            stepFeed.put("_rl_targets", groupBatch.targetIds());
                            stepFeed.put("_rl_mask", groupBatch.lossMask());
                            stepFeed.put("_rl_old_lp", oldLpArr);
                            stepFeed.put("_rl_ref_lp", refLpArr);
                            stepFeed.put("_rl_advantages", advInd);

                            boolean isLastStep = (iter == prompts.size() - 1) && (inner == rlEpochs - 1);
                            PostTrainOptimizerLoop.StepStats st = opt.microStep(
                                    stepFeed, List.of("_rl_kl_mean"), epoch, isLastStep);
                            step++;
                            lastKl = st.extraOutputs().getOrDefault("_rl_kl_mean", 0.0);
                            if (Double.isFinite(st.loss())) {
                                if (!Double.isFinite(initialLoss)) initialLoss = st.loss();
                                lastLoss = st.loss();
                            }

                            if (inner == rlEpochs - 1) {
                                Map<String, Object> extra = new LinkedHashMap<>();
                                extra.put("algorithm", algorithm);
                                extra.put("envType", envAdapter.type());
                                extra.put("meanReward", meanR);
                                extra.put("passRate", lastPassRate);
                                extra.put("cumulativePassRate", (double) totalPassed / Math.max(1L, totalRollouts));
                                extra.put("meanResponseLen", groupLenSum / groupSize);
                                extra.put("meanTurns", (double) totalTurns / Math.max(1L, totalRollouts));
                                extra.put("truncationRate", (double) totalTruncated / Math.max(1L, totalRollouts));
                                extra.put("skippedZeroVarGroups", skippedZeroVarGroups);
                                extra.put("kl", lastKl);
                                extra.putAll(planManager.toStepTelemetry());
                                extra.put("gradNorm", st.gradNorm());

                                double pct = 30.0 + (52.0 * step / Math.max(1L, totalSteps));
                                reporter.metrics(epoch, epochs, step, totalSteps,
                                        Double.isFinite(st.loss()) ? st.loss() : null, st.learningRate(), pct, extra);
                            }
                        }
                    } finally {
                        groupBatch.close();
                        closeQuietly(oldLpArr);
                        closeQuietly(refLpArr);
                        closeQuietly(advInd);
                    }
                }
            }
        } finally {
            if (envPool != null) envPool.shutdownNow();
            envAdapter.close();
            closeQuietly(refModel);
            closeQuietly(rewardModel);
        }

        // Persist captured trajectories for the Model Studio Trajectory Inspector
        List<Map<String, Object>> trajMaps = new ArrayList<>(recentTrajectories.size());
        for (RlEnvironment.TrajectoryRecord tr : recentTrajectories) {
            trajMaps.add(tr.toMap());
        }
        String trajPath = persistTrajectories(args, alignCfg, trajMaps, reporter);

        Map<String, Double> criterionAverages = new LinkedHashMap<>();
        for (Map.Entry<String, double[]> ce : criterionAccum.entrySet()) {
            if (ce.getValue()[1] > 0) {
                criterionAverages.put(ce.getKey(), ce.getValue()[0] / ce.getValue()[1]);
            }
        }

        Map<String, Object> extraMetrics = new LinkedHashMap<>();
        extraMetrics.put("algorithm", algorithm);
        extraMetrics.put("envType", envAdapter.type());
        extraMetrics.put("maxTurns", maxTurns);
        extraMetrics.put("rlEpochs", rlEpochs);
        extraMetrics.put("tokenLevelRatio", tokenLevelRatio);
        extraMetrics.put("dynamicSampling", dynamicSampling);
        extraMetrics.put("maskTruncatedCompletions", maskTruncated);
        extraMetrics.put("curriculumEnabled", curriculumEnabled);
        extraMetrics.put("gamma", gamma);
        extraMetrics.put("groupSize", groupSize);
        extraMetrics.put("maxNewTokens", maxNewTokens);
        extraMetrics.put("verifierType", verifierType);
        extraMetrics.put("klPenalty", klPenalty);
        extraMetrics.put("clipEpsilonLow", clipEpsLow);
        extraMetrics.put("clipEpsilonHigh", clipEpsHigh);
        extraMetrics.put("totalRollouts", totalRollouts);
        extraMetrics.put("skippedZeroVarGroups", skippedZeroVarGroups);
        extraMetrics.put("replayUpdates", replayUpdates);
        extraMetrics.put("meanReward", totalRollouts > 0 ? totalRewardSum / totalRollouts : lastMeanReward);
        extraMetrics.put("passRate", totalRollouts > 0 ? (double) totalPassed / totalRollouts : lastPassRate);
        extraMetrics.put("meanResponseLen", totalRollouts > 0 ? totalRespLen / totalRollouts : 0.0);
        extraMetrics.put("meanTurns", totalRollouts > 0 ? (double) totalTurns / totalRollouts : 1.0);
        extraMetrics.put("truncationRate", totalRollouts > 0 ? (double) totalTruncated / totalRollouts : 0.0);
        extraMetrics.put("finalKl", lastKl);
        extraMetrics.put("criterionAverages", criterionAverages);
        if (trajPath != null) extraMetrics.put("trajectoriesPath", trajPath);
        int inlineLimit = Math.min(12, trajMaps.size());
        extraMetrics.put("recentTrajectories", trajMaps.subList(Math.max(0, trajMaps.size() - inlineLimit), trajMaps.size()));
        extraMetrics.putAll(planManager.toSummaryMetrics());

        return new EngineOutcome(
                Double.isFinite(initialLoss) ? initialLoss : 0.0,
                Double.isFinite(lastLoss) ? lastLoss : 0.0,
                step,
                extraMetrics);
    }

    private record EpisodeRollout(
            PostTrainData.TokenizedSample sample,
            List<RlEnvironment.TurnRecord> turns,
            int[] policyTurnEndOffsets,
            double[] turnDiscountedReturns,
            double totalReward,
            double discountedReturn,
            boolean passed,
            boolean truncated,
            int policyTokens,
            int envTokens,
            Map<String, Double> criterionScores,
            String detail) {
    }

    private record ReplayGroupEntry(
            List<PostTrainData.TokenizedSample> samples,
            float[][] tokenAdvMatrix,
            float[] seqAdv) {
    }

    private static List<EpisodeRollout> collectRolloutGroup(RlEnvironment.EnvAdapter envAdapter,
                                                            PostTrainData.RlvrExample ex,
                                                            int promptIdx,
                                                            int groupSize,
                                                            int maxTurns,
                                                            int maxNewTokens,
                                                            int maxSeqLen,
                                                            double temperature,
                                                            double gamma,
                                                            double overlongPenalty,
                                                            boolean maskTruncated,
                                                            SameDiff policyGraph,
                                                            SameDiff rewardModel,
                                                            String inputVar,
                                                            String logitsVar,
                                                            Tokenizer tokenizer,
                                                            DataType inDtype,
                                                            Random rng,
                                                            ExecutorService envPool,
                                                            Object policyLock) throws Exception {
        if (envPool != null && groupSize > 1) {
            List<Callable<EpisodeRollout>> tasks = new ArrayList<>(groupSize);
            for (int g = 0; g < groupSize; g++) {
                final int rolloutIdx = g;
                final long seed = rng.nextLong();
                tasks.add(() -> executeMultiTurnEpisode(
                        envAdapter, ex, rolloutIdx, maxTurns, maxNewTokens, maxSeqLen,
                        temperature, gamma, overlongPenalty, maskTruncated,
                        policyGraph, rewardModel, inputVar, logitsVar, tokenizer, inDtype,
                        new Random(seed), policyLock));
            }
            List<Future<EpisodeRollout>> futures = envPool.invokeAll(tasks);
            List<EpisodeRollout> results = new ArrayList<>(groupSize);
            for (Future<EpisodeRollout> f : futures) {
                results.add(f.get());
            }
            return results;
        }
        List<EpisodeRollout> results = new ArrayList<>(groupSize);
        for (int g = 0; g < groupSize; g++) {
            results.add(executeMultiTurnEpisode(
                    envAdapter, ex, g, maxTurns, maxNewTokens, maxSeqLen,
                    temperature, gamma, overlongPenalty, maskTruncated,
                    policyGraph, rewardModel, inputVar, logitsVar, tokenizer, inDtype,
                    rng, policyLock));
        }
        return results;
    }

    /**
     * Executes one stateful multi-turn RL episode with exact token-ID retention and
     * observation masking ({@code loss_mask=1} ONLY on policy-generated tokens,
     * {@code loss_mask=0} on prompt and environment observation tokens).
     */
    private static EpisodeRollout executeMultiTurnEpisode(RlEnvironment.EnvAdapter envAdapter,
                                                          PostTrainData.RlvrExample ex,
                                                          int rolloutIdx,
                                                          int maxTurns,
                                                          int maxNewTokens,
                                                          int maxSeqLen,
                                                          double temperature,
                                                          double gamma,
                                                          double overlongPenalty,
                                                          boolean maskTruncated,
                                                          SameDiff policyGraph,
                                                          SameDiff rewardModel,
                                                          String inputVar,
                                                          String logitsVar,
                                                          Tokenizer tokenizer,
                                                          DataType inDtype,
                                                          Random rng,
                                                          Object policyLock) throws Exception {
        List<Integer> fullIds = new ArrayList<>();
        List<Float> fullMask = new ArrayList<>();
        List<RlEnvironment.TurnRecord> turns = new ArrayList<>();
        List<Double> policyTurnRewards = new ArrayList<>();
        List<Integer> policyTurnEndOffsets = new ArrayList<>();
        StringBuilder transcript = new StringBuilder();
        int policyTokens = 0;
        int envTokens = 0;

        for (int id : ex.promptTokenIds()) {
            fullIds.add(id);
            fullMask.add(0.0f);
        }
        envTokens += ex.promptTokenIds().length;

        String finalCompletion = "";
        boolean doneNaturally = false;
        boolean hitTokenCap = false;
        double lastEnvReward = 0.0;
        boolean lastEnvPassed = false;
        Map<String, Double> criterionScores = new LinkedHashMap<>();
        String detail = "";

        try (RlEnvironment.Episode ep = envAdapter.reset(ex, rolloutIdx)) {
            String initObs = ep.initialObservation();
            if (initObs != null && !initObs.isBlank()) {
                int[] obsIds = PostTrainData.encode(initObs + "\n", tokenizer, Math.max(8, maxSeqLen - maxNewTokens));
                for (int id : obsIds) {
                    if (fullIds.size() >= Math.max(8, maxSeqLen - maxNewTokens)) break;
                    fullIds.add(id);
                    fullMask.add(0.0f);
                    envTokens++;
                }
                turns.add(new RlEnvironment.TurnRecord(0, "environment", truncatePreview(initObs, 400), false, obsIds.length, 0.0));
            }

            for (int turn = 1; turn <= maxTurns; turn++) {
                int remainingBudget = Math.max(4, maxSeqLen - fullIds.size());
                int genBudget = Math.min(maxNewTokens, remainingBudget);
                if (genBudget < 2) {
                    hitTokenCap = true;
                    break;
                }
                int[] contextIds = toIntArray(fullIds);
                int[] genTokens;
                synchronized (policyLock) {
                    genTokens = sampleAutoregressive(
                            policyGraph, inputVar, logitsVar, contextIds,
                            genBudget, temperature, 40, rng, inDtype);
                }
                if (genTokens.length >= genBudget && genTokens[genTokens.length - 1] != 0) {
                    hitTokenCap = true;
                }
                for (int tok : genTokens) {
                    fullIds.add(tok);
                    fullMask.add(1.0f);
                }
                policyTokens += genTokens.length;
                String actionText = PostTrainData.decode(genTokens, tokenizer);
                finalCompletion = actionText;
                if (transcript.length() > 0) transcript.append('\n');
                transcript.append("ASSISTANT: ").append(actionText);

                RlEnvironment.StepResult stepRes = ep.step(actionText);
                double stepR = stepRes.stepReward();
                policyTurnRewards.add(stepR);
                policyTurnEndOffsets.add(fullIds.size());
                turns.add(new RlEnvironment.TurnRecord(turn, "assistant", truncatePreview(actionText, 600), true, genTokens.length, stepR));

                if (stepRes.criterionScores() != null && !stepRes.criterionScores().isEmpty()) {
                    criterionScores.putAll(stepRes.criterionScores());
                }
                lastEnvReward = stepR;
                lastEnvPassed = stepRes.passed();

                if (stepRes.done()) {
                    doneNaturally = true;
                    if (stepRes.observation() != null && !stepRes.observation().isBlank()) {
                        turns.add(new RlEnvironment.TurnRecord(turn, "tool", truncatePreview(stepRes.observation(), 600), false, 0, 0.0));
                    }
                    break;
                }

                // Append environment observation tokens with loss_mask = 0.0f
                if (stepRes.observation() != null && !stepRes.observation().isBlank()) {
                    String formattedObs = "\n<tool_response>\n" + stepRes.observation() + "\n</tool_response>\n";
                    int[] obsIds = PostTrainData.encode(formattedObs, tokenizer, Math.max(8, maxSeqLen));
                    int obsLimit = Math.max(0, maxSeqLen - fullIds.size() - 4);
                    int addedObs = Math.min(obsIds.length, obsLimit);
                    for (int i = 0; i < addedObs; i++) {
                        fullIds.add(obsIds[i]);
                        fullMask.add(0.0f);
                    }
                    envTokens += addedObs;
                    transcript.append("\nTOOL: ").append(stepRes.observation());
                    turns.add(new RlEnvironment.TurnRecord(turn, "tool", truncatePreview(stepRes.observation(), 600), false, addedObs, 0.0));
                    if (addedObs < obsIds.length) {
                        hitTokenCap = true;
                        break;
                    }
                }
            }

            // Terminal scoring via SameDiff reward model or episode rubric
            double terminalReward;
            boolean passed;
            if (rewardModel != null) {
                int[] genOnly = extractPolicyTokens(fullIds, fullMask);
                terminalReward = scoreWithRewardModel(rewardModel, ex.promptTokenIds(), genOnly);
                passed = terminalReward >= 0.5;
                criterionScores.put("reward_model", terminalReward);
                detail = "reward_model";
            } else {
                RlRubrics.RubricResult finalRubric = ep.scoreFinal(finalCompletion, transcript.toString(), policyTokens);
                if (finalRubric != null) {
                    terminalReward = finalRubric.totalScore();
                    passed = finalRubric.passed();
                    criterionScores.putAll(finalRubric.criterionScores());
                    detail = finalRubric.detail();
                } else {
                    terminalReward = lastEnvReward;
                    passed = lastEnvPassed;
                    detail = envAdapter.type();
                }
            }

            boolean truncated = (hitTokenCap || (!doneNaturally && maxTurns > 1));
            if (truncated && overlongPenalty > 0.0) {
                terminalReward = Math.max(0.0, terminalReward - overlongPenalty);
                criterionScores.put("overlong_penalty", -overlongPenalty);
            }

            // Fold terminal reward into the final policy turn and compute discounted returns
            double[] turnRewardsArr = new double[Math.max(1, policyTurnRewards.size())];
            for (int i = 0; i < policyTurnRewards.size(); i++) {
                turnRewardsArr[i] = policyTurnRewards.get(i);
            }
            if (policyTurnRewards.size() > 1) {
                turnRewardsArr[turnRewardsArr.length - 1] += terminalReward;
            } else {
                turnRewardsArr[0] = terminalReward;
            }
            double[] discounted = RlRubrics.computeDiscountedReturns(turnRewardsArr, gamma);
            double epReturn = discounted[0];

            // Build causal-shifted TokenizedSample (exact token-ID fidelity, observation tokens masked = 0)
            PostTrainData.TokenizedSample sample = buildMultiTurnRolloutSample(
                    fullIds, fullMask, maskTruncated && truncated);

            int[] endOffsets = new int[policyTurnEndOffsets.size()];
            for (int i = 0; i < policyTurnEndOffsets.size(); i++) endOffsets[i] = policyTurnEndOffsets.get(i);

            return new EpisodeRollout(
                    sample,
                    turns,
                    endOffsets,
                    discounted,
                    terminalReward,
                    epReturn,
                    passed,
                    truncated,
                    policyTokens,
                    envTokens,
                    criterionScores,
                    detail);
        }
    }

    private static PostTrainData.TokenizedSample buildMultiTurnRolloutSample(List<Integer> fullIds,
                                                                             List<Float> fullMask,
                                                                             boolean zeroAllLossMask) {
        int n = fullIds.size();
        if (n < 2) {
            return new PostTrainData.TokenizedSample(new int[]{1}, new int[]{1}, new float[]{0.0f}, 1, 0, "");
        }
        int len = n - 1;
        int[] inIds = new int[len];
        int[] tgtIds = new int[len];
        float[] mask = new float[len];
        int active = 0;
        for (int i = 0; i < len; i++) {
            inIds[i] = fullIds.get(i);
            tgtIds[i] = fullIds.get(i + 1);
            float m = zeroAllLossMask ? 0.0f : fullMask.get(i + 1);
            mask[i] = m;
            if (m > 0.0f) active++;
        }
        return new PostTrainData.TokenizedSample(inIds, tgtIds, mask, len - active, active, "");
    }

    private static float[][] buildTokenAdvantageMatrix(List<EpisodeRollout> rollouts,
                                                       float[] seqAdv,
                                                       double meanR,
                                                       double stdR,
                                                       String algorithm,
                                                       int maxSeqLen) {
        int b = rollouts.size();
        float[][] mat = new float[b][maxSeqLen];
        for (int g = 0; g < b; g++) {
            EpisodeRollout er = rollouts.get(g);
            float[] m = er.sample.lossMask();
            int len = Math.min(maxSeqLen, m.length);
            boolean hasMultiTurnReturns = er.turnDiscountedReturns != null && er.turnDiscountedReturns.length > 1
                    && er.policyTurnEndOffsets != null && er.policyTurnEndOffsets.length == er.turnDiscountedReturns.length;
            int turnCursor = 0;
            for (int t = 0; t < len; t++) {
                if (m[t] <= 0.0f) {
                    mat[g][t] = 0.0f;
                    continue;
                }
                if (hasMultiTurnReturns) {
                    while (turnCursor < er.policyTurnEndOffsets.length - 1 && (t + 1) >= er.policyTurnEndOffsets[turnCursor]) {
                        turnCursor++;
                    }
                    double ret = er.turnDiscountedReturns[turnCursor];
                    mat[g][t] = ("DRGRPO".equals(algorithm) || "PPO".equals(algorithm))
                            ? (float) (ret - meanR)
                            : (stdR < 1e-6 ? 0.0f : (float) ((ret - meanR) / (stdR + 1e-6)));
                } else {
                    mat[g][t] = seqAdv[g];
                }
            }
        }
        return mat;
    }

    private static float[][] padAdvantageMatrix(float[][] src, int targetSeqLen) {
        int b = src.length;
        float[][] out = new float[b][targetSeqLen];
        for (int i = 0; i < b; i++) {
            int copy = Math.min(src[i].length, targetSeqLen);
            System.arraycopy(src[i], 0, out[i], 0, copy);
        }
        return out;
    }

    private static int selectCurriculumPrompt(int[] attempts, int[] passes, int fallbackIdx, Random rng) {
        int n = attempts.length;
        double[] weights = new double[n];
        double total = 0.0;
        for (int i = 0; i < n; i++) {
            if (attempts[i] == 0) {
                weights[i] = 1.0; // Unseen tasks get high exploration priority
            } else {
                double p = (double) passes[i] / attempts[i];
                // Peak weight at p=0.5 (highest learning signal), floor at 0.10
                weights[i] = 0.10 + 4.0 * p * (1.0 - p);
            }
            total += weights[i];
        }
        if (total <= 1e-9) return fallbackIdx;
        double r = rng.nextDouble() * total;
        double acc = 0.0;
        for (int i = 0; i < n; i++) {
            acc += weights[i];
            if (r <= acc) return i;
        }
        return fallbackIdx;
    }

    private static String persistTrajectories(ModelWorkflowSubprocessArgs args,
                                              Map<String, Object> alignCfg,
                                              List<Map<String, Object>> trajMaps,
                                              ModelWorkflowProgressReporter reporter) {
        if (trajMaps.isEmpty()) return null;
        try {
            String customPath = strVal(alignCfg, "trajectoriesOutputPath", null);
            Path outPath;
            if (customPath != null && !customPath.isBlank()) {
                outPath = Path.of(customPath);
            } else if (args.outputDir() != null && !args.outputDir().isBlank()) {
                outPath = Path.of(args.outputDir()).resolve("trajectories.json");
            } else {
                return null;
            }
            if (outPath.getParent() != null) Files.createDirectories(outPath.getParent());
            JSON_MAPPER.writerWithDefaultPrettyPrinter().writeValue(outPath.toFile(), trajMaps);
            return outPath.toAbsolutePath().toString();
        } catch (Exception e) {
            reporter.log("WARN", "Could not persist trajectories.json: " + e.getMessage());
            return null;
        }
    }

    private static int[] toIntArray(List<Integer> list) {
        int[] arr = new int[list.size()];
        for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
        return arr;
    }

    private static int[] extractPolicyTokens(List<Integer> ids, List<Float> mask) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < ids.size() && i < mask.size(); i++) {
            if (mask.get(i) > 0.0f) out.add(ids.get(i));
        }
        return toIntArray(out);
    }

    private static String truncatePreview(String s, int maxChars) {
        if (s == null) return "";
        String trimmed = s.trim();
        return trimmed.length() <= maxChars ? trimmed : trimmed.substring(0, maxChars) + "...";
    }

    // ==================== 3. Masked Token-Level KL + CE Distillation ====================

    public static EngineOutcome runCausalDistillation(SameDiff student,
                                                      SameDiff teacher,
                                                      String studentInVar,
                                                      String studentLogitsVar,
                                                      long studentVocab,
                                                      String teacherInVar,
                                                      String teacherLogitsVar,
                                                      long teacherVocab,
                                                      ModelWorkflowSubprocessArgs args,
                                                      Tokenizer tokenizer,
                                                      Path modelDir,
                                                      ModelWorkflowProgressReporter reporter) throws Exception {
        if (studentVocab != teacherVocab) {
            throw new IllegalArgumentException("Logit distillation requires matching vocabulary sizes: student="
                    + studentVocab + ", teacher=" + teacherVocab
                    + ". For cross-vocab models, generate offline teacher completions and run SFT.");
        }
        Map<String, Object> distillCfg = safeMap(args.distillationConfig());
        Map<String, Object> trainCfg = safeMap(args.trainingConfig());
        double temperature = posDouble(distillCfg, "temperature", 2.0);
        boolean tempAnnealing = boolVal(distillCfg, "temperatureAnnealing", false);
        double initialTemp = posDouble(distillCfg, "initialTemperature", temperature);
        double finalTemp = posDouble(distillCfg, "finalTemperature", 1.0);
        double alpha = Math.max(0.0, Math.min(1.0, nonNegDouble(distillCfg, "alpha", 0.5)));
        int epochs = posInt(trainCfg, "epochs", posInt(distillCfg, "epochs", 1));
        int batchSize = posInt(trainCfg, "batchSize", 2);
        double lr = posDouble(trainCfg, "learningRate", 1e-4);
        int maxSeqLen = posInt(trainCfg, "maxSeqLength", 256);
        DspTrainingPlanManager planManager = DspTrainingPlanManager.fromConfig(trainCfg, args.options());
        planManager.configureGraph(student);
        DspTrainingPlanManager teacherPlanManager = new DspTrainingPlanManager(planManager.config());
        teacherPlanManager.configureGraph(teacher);
        int effectiveMaxSeqLen = planManager.effectiveMaxSeqLen(maxSeqLen, 1);
        PostTrainData.TemplateStyle templateStyle = PostTrainData.resolveTemplateStyle(
                strVal(trainCfg, "chatTemplate", "AUTO"), modelDir);

        reporter.phase("DATASET", 22.0, "Preparing dataset for logit KL distillation (T=" + temperature + ", alpha=" + alpha + ")");
        PostTrainData.SplitResult<PostTrainData.TokenizedSample> split = PostTrainData.prepareSftDataset(
                Path.of(args.datasetPath()), tokenizer, templateStyle, effectiveMaxSeqLen,
                true, true, nonNegDouble(trainCfg, "valSplitRatio", 0.0),
                posInt(trainCfg, "maxSamples", PostTrainData.DEFAULT_MAX_SAMPLES), 42L);
        if (split.train().isEmpty()) {
            throw new IllegalArgumentException("Distillation dataset produced 0 samples");
        }

        DataType inDtype = resolveInputDtype(student, studentInVar);
        List<PostTrainData.SftBatch> batches = PostTrainData.collateSftBatches(
                split.train(), batchSize, inDtype, 0, effectiveMaxSeqLen, planManager);

        // Build in-graph masked KL + masked CE loss using a scalar temperature placeholder so
        // dynamic temperature annealing never invalidates or recompiles the native DSP plan.
        SDVariable sLogits = student.getVariable(studentLogitsVar);
        SDVariable sLogitsFp32 = sLogits.dataType() == DataType.FLOAT ? sLogits : sLogits.castTo("_kd_s_fp32", DataType.FLOAT);
        SDVariable tLogitsPh = student.placeHolder("_kd_teacher_logits", DataType.FLOAT, -1, -1, studentVocab);
        SDVariable targetsPh = student.placeHolder("_kd_targets", DataType.INT32, -1, -1);
        SDVariable maskPh = student.placeHolder("_kd_mask", DataType.FLOAT, -1, -1);
        SDVariable tempPh = student.placeHolder("_kd_temperature", DataType.FLOAT, 1);

        // Softened log-probs / probs at temperature T: KL(p_T || q_T) = sum_v p_T * (log p_T - log q_T)
        SDVariable sLogP = student.nn().logSoftmax("_kd_s_logp", sLogitsFp32.div("_kd_s_temp", tempPh), -1);
        SDVariable tLogP = student.nn().logSoftmax("_kd_t_logp", tLogitsPh.div("_kd_t_temp", tempPh), -1);
        SDVariable tProb = student.math().exp("_kd_t_prob", tLogP);
        SDVariable tokKl = tProb.mul("_kd_kl_term", tLogP.sub("_kd_lp_diff", sLogP)).sum("_kd_tok_kl", false, -1);
        SDVariable activeCount = maskPh.sum("_kd_active").add("_kd_eps", 1e-8);
        SDVariable tempSq = tempPh.mul("_kd_temp_sq", tempPh);
        SDVariable klLoss = tokKl.mul("_kd_masked_kl", maskPh).sum("_kd_kl_sum")
                .div("_kd_kl_mean", activeCount)
                .mul("_kd_kl_scaled", tempSq);

        SDVariable ceLoss = PostTrainOptimizerLoop.buildMaskedCausalLmLoss(
                student, "_kd_ce", sLogitsFp32, targetsPh, maskPh, studentVocab);
        SDVariable totalLoss = klLoss.mul("_kd_a", alpha).add("_kd_total_loss", ceLoss.mul("_kd_1a", 1.0 - alpha));

        long totalSteps = (long) epochs * batches.size();
        PostTrainOptimizerLoop.OptimizerOptions optOpts = new PostTrainOptimizerLoop.OptimizerOptions(
                strVal(trainCfg, "optimizer", "adamw"), lr, strVal(trainCfg, "lrSchedule", "cosine"),
                nonNegDouble(trainCfg, "warmupRatio", 0.05), 0.1,
                posInt(trainCfg, "gradientAccumulationSteps", 1),
                nonNegDouble(trainCfg, "maxGradNorm", 1.0),
                nonNegDouble(trainCfg, "weightDecay", 0.01),
                totalSteps);

        double initialLoss = Double.NaN;
        double lastLoss = Double.NaN;
        double lastKl = 0.0;
        double lastCe = 0.0;
        long step = 0;

        try (PostTrainOptimizerLoop opt = new PostTrainOptimizerLoop(student, totalLoss.name(), optOpts, null, planManager)) {
            reporter.phase("TRAINING", 32.0, "Running masked KL+CE distillation (" + totalSteps + " step(s))");
            for (int epoch = 1; epoch <= epochs; epoch++) {
                for (int bIdx = 0; bIdx < batches.size(); bIdx++) {
                    PostTrainData.SftBatch batch = batches.get(bIdx);
                    double progress = totalSteps > 1 ? (double) step / (totalSteps - 1) : 1.0;
                    double effectiveTemp = tempAnnealing
                            ? Math.max(1e-3, initialTemp + (finalTemp - initialTemp) * progress)
                            : temperature;
                    Map<String, INDArray> tFeed = buildLlmFeedMap(teacher, teacherInVar, batch.inputIds(), batch.attentionMask());
                    teacherPlanManager.prepareForStep(teacher, tFeed);
                    INDArray tLogits = teacher.outputSingle(tFeed, teacherLogitsVar);
                    INDArray tLogitsFp32 = tLogits.dataType() == DataType.FLOAT ? tLogits.dup() : tLogits.castTo(DataType.FLOAT);
                    INDArray tempArr = Nd4j.create(new float[]{(float) effectiveTemp}, new long[]{1});
                    try {
                        Map<String, INDArray> sFeed = buildLlmFeedMap(student, studentInVar, batch.inputIds(), batch.attentionMask());
                        sFeed.put("_kd_teacher_logits", tLogitsFp32);
                        sFeed.put("_kd_targets", batch.targetIds());
                        sFeed.put("_kd_mask", batch.lossMask());
                        sFeed.put("_kd_temperature", tempArr);

                        PostTrainOptimizerLoop.StepStats st = opt.microStep(
                                sFeed, List.of(klLoss.name(), ceLoss.name()), epoch, bIdx == batches.size() - 1);
                        step++;
                        if (Double.isFinite(st.loss())) {
                            if (!Double.isFinite(initialLoss)) initialLoss = st.loss();
                            lastLoss = st.loss();
                        }
                        lastKl = st.extraOutputs().getOrDefault(klLoss.name(), 0.0);
                        lastCe = st.extraOutputs().getOrDefault(ceLoss.name(), 0.0);
                        double pct = 32.0 + (50.0 * step / Math.max(1L, totalSteps));
                        Map<String, Object> kdExtra = new LinkedHashMap<>();
                        kdExtra.put("klLoss", lastKl);
                        kdExtra.put("ceLoss", lastCe);
                        kdExtra.put("temperature", effectiveTemp);
                        kdExtra.put("gradNorm", st.gradNorm());
                        kdExtra.putAll(planManager.toStepTelemetry());
                        reporter.metrics(epoch, epochs, step, totalSteps,
                                Double.isFinite(st.loss()) ? st.loss() : null, st.learningRate(), pct, kdExtra);
                    } finally {
                        closeQuietly(tLogitsFp32);
                        closeQuietly(tempArr);
                    }
                }
            }
        } finally {
            closeAll(batches);
        }

        Map<String, Object> kdSummary = new LinkedHashMap<>();
        kdSummary.put("temperature", temperature);
        kdSummary.put("temperatureAnnealing", tempAnnealing);
        kdSummary.put("alpha", alpha);
        kdSummary.put("finalKlLoss", lastKl);
        kdSummary.put("finalCeLoss", lastCe);
        kdSummary.put("vocabSize", studentVocab);
        kdSummary.put("trainSamples", split.train().size());
        kdSummary.putAll(planManager.toSummaryMetrics());
        return new EngineOutcome(
                Double.isFinite(initialLoss) ? initialLoss : 0.0,
                Double.isFinite(lastLoss) ? lastLoss : 0.0,
                step,
                kdSummary);
    }

    // ==================== 4. Real Benchmark, Verifiable & Base-Comparison Evaluation ====================

    public static Map<String, Object> runLlmEvaluation(SameDiff sd,
                                                       String inputVar,
                                                       String logitsVar,
                                                       ModelWorkflowSubprocessArgs args,
                                                       Tokenizer tokenizer,
                                                       Path modelDir,
                                                       ModelWorkflowProgressReporter reporter) throws Exception {
        Map<String, Object> evalCfg = safeMap(args.evaluationConfig());
        DspTrainingPlanManager planManager = DspTrainingPlanManager.fromConfig(safeMap(args.trainingConfig()), args.options());
        planManager.configureGraph(sd);
        String benchmark = strVal(evalCfg, "benchmark", "perplexity").toLowerCase(Locale.ROOT).replace('-', '_');
        int maxSamples = posInt(evalCfg, "limit", 32);
        int contextLen = posInt(evalCfg, "contextLength", 256);
        int stride = posInt(evalCfg, "stride", Math.max(16, contextLen / 2));
        int maxNewTokens = posInt(evalCfg, "maxNewTokens", 64);
        String verifierType = strVal(evalCfg, "verifierType", "AUTO");
        String verifierPattern = strVal(evalCfg, "verifierPattern", null);
        String verifierCommand = strVal(evalCfg, "verifierCommand", null);
        PostTrainData.TemplateStyle templateStyle = PostTrainData.resolveTemplateStyle(
                strVal(evalCfg, "chatTemplate", "AUTO"), modelDir);

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("benchmark", benchmark);
        metrics.put("modelId", args.baseModelId());

        // A. Standard samediff-llm benchmarks (MMLU, GSM8K, ARC, HellaSwag, TruthfulQA)
        BenchmarkTask stdTask = resolveStandardBenchmark(benchmark);
        if (stdTask != null && tokenizer != null) {
            reporter.phase("EVALUATING", 45.0, "Running " + stdTask.name() + " benchmark via EvalRunner (limit=" + maxSamples + ")");
            TextGenerator gen = new TextGenerator(
                    sd, tokenizer, SamplingConfig.greedy(),
                    inputVar, logitsVar, null, null, null, Collections.emptyList());
            EvalConfig cfg = EvalConfig.builder()
                    .batchSize(1)
                    .numFewShot(stdTask.defaultFewShot())
                    .maxNewTokens(Math.min(maxNewTokens, stdTask.defaultMaxNewTokens()))
                    .maxSamples(maxSamples)
                    .logSamples(true)
                    .build();
            EvalResult res = new EvalRunner().evaluate(gen, stdTask, cfg);
            metrics.put("benchmarkName", stdTask.name());
            metrics.put("samplesEvaluated", res.getTotalSamples());
            metrics.put("correctSamples", res.getCorrectSamples());
            metrics.put("accuracy", res.getTotalSamples() > 0 ? (double) res.getCorrectSamples() / res.getTotalSamples() : 0.0);
            if (res.getMetricScores() != null) metrics.put("metricScores", res.getMetricScores());
            if (res.getCategoryScores() != null && !res.getCategoryScores().isEmpty()) {
                metrics.put("categoryScores", res.getCategoryScores());
            }
            if (res.getSampleResults() != null) {
                List<Map<String, Object>> preview = new ArrayList<>();
                for (SampleResult sr : res.getSampleResults().subList(0, Math.min(20, res.getSampleResults().size()))) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("sampleId", sr.getSampleId());
                    row.put("prediction", sr.getPrediction());
                    row.put("references", sr.getReferences());
                    row.put("score", sr.getScore());
                    row.put("correct", sr.isCorrect());
                    preview.add(row);
                }
                metrics.put("samples", preview);
            }
            return metrics;
        }

        // B. Verifiable / Custom Prompt Suite (real autoregressive generation + verifier scoring + optional base comparison)
        if (("verifiable".equals(benchmark) || "custom".equals(benchmark) || "generation".equals(benchmark))
                && args.datasetPath() != null && !args.datasetPath().isBlank()) {
            reporter.phase("EVALUATING", 40.0, "Running verifiable generation suite on " + Path.of(args.datasetPath()).getFileName());
            List<PostTrainData.RlvrExample> examples = PostTrainData.prepareRlvrDataset(
                    Path.of(args.datasetPath()), tokenizer, templateStyle,
                    Math.max(16, contextLen), verifierType, verifierPattern, verifierCommand, maxSamples);
            if (examples.isEmpty()) {
                throw new IllegalArgumentException("Evaluation dataset produced 0 prompts: " + args.datasetPath());
            }

            DataType inDtype = resolveInputDtype(sd, inputVar);
            Random rng = new Random(42L);
            List<Map<String, Object>> sampleRows = new ArrayList<>();
            int passedCount = 0;
            double scoreSum = 0.0;

            // Optional side-by-side comparison against a base model
            SameDiff compareBase = null;
            String compareBasePath = strVal(evalCfg, "compareBaseModelPath", null);
            int basePassedCount = 0;
            double baseScoreSum = 0.0;
            if (compareBasePath != null && Files.isRegularFile(Path.of(compareBasePath))) {
                compareBase = SameDiff.load(new File(compareBasePath), false);
            }

            try {
                for (int i = 0; i < examples.size(); i++) {
                    PostTrainData.RlvrExample ex = examples.get(i);
                    int[] genToks = sampleAutoregressive(sd, inputVar, logitsVar, ex.promptTokenIds(),
                            maxNewTokens, 0.0, 1, rng, inDtype);
                    String generated = PostTrainData.decode(genToks, tokenizer);
                    PostTrainVerifiers.VerificationResult vr = PostTrainVerifiers.verify(ex, generated);
                    if (vr.passed()) passedCount++;
                    scoreSum += vr.score();

                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("prompt", ex.promptText());
                    row.put("expected", ex.expected());
                    row.put("generated", generated);
                    row.put("passed", vr.passed());
                    row.put("score", vr.score());
                    row.put("verifier", vr.verifierUsed());
                    row.put("detail", vr.detail());

                    if (compareBase != null) {
                        int[] baseToks = sampleAutoregressive(compareBase, inputVar, logitsVar, ex.promptTokenIds(),
                                maxNewTokens, 0.0, 1, rng, resolveInputDtype(compareBase, inputVar));
                        String baseGen = PostTrainData.decode(baseToks, tokenizer);
                        PostTrainVerifiers.VerificationResult bvr = PostTrainVerifiers.verify(ex, baseGen);
                        if (bvr.passed()) basePassedCount++;
                        baseScoreSum += bvr.score();
                        row.put("baseGenerated", baseGen);
                        row.put("basePassed", bvr.passed());
                        row.put("baseScore", bvr.score());
                    }
                    sampleRows.add(row);

                    double pct = 40.0 + (55.0 * (i + 1) / examples.size());
                    reporter.metrics(1, 1, i + 1, examples.size(), null, null, pct,
                            Map.of("passRate", (double) passedCount / (i + 1), "meanScore", scoreSum / (i + 1)));
                }
            } finally {
                closeQuietly(compareBase);
            }

            double passRate = (double) passedCount / examples.size();
            double meanScore = scoreSum / examples.size();
            metrics.put("samplesEvaluated", examples.size());
            metrics.put("passedCount", passedCount);
            metrics.put("passRate", passRate);
            metrics.put("meanScore", meanScore);
            metrics.put("verifierType", verifierType);
            if (compareBasePath != null && Files.isRegularFile(Path.of(compareBasePath))) {
                double basePassRate = (double) basePassedCount / examples.size();
                double baseMeanScore = baseScoreSum / examples.size();
                metrics.put("compareBaseModelId", strVal(evalCfg, "compareBaseModelId", compareBasePath));
                metrics.put("basePassRate", basePassRate);
                metrics.put("passRateDelta", passRate - basePassRate);
                metrics.put("baseMeanScore", baseMeanScore);
                metrics.put("scoreDelta", meanScore - baseMeanScore);
            }
            metrics.put("samples", sampleRows.subList(0, Math.min(25, sampleRows.size())));
            return metrics;
        }

        // C. Sliding-window Perplexity (default)
        if (tokenizer != null) {
            reporter.phase("EVALUATING", 50.0, "Running sliding-window perplexity evaluation (" + logitsVar + ")");
            String evalText = loadEvalText(args.datasetPath(), maxSamples);
            PerplexityEvaluator.PerplexityResult ppl = PerplexityEvaluator.evaluate(
                    sd, tokenizer, evalText, contextLen, stride, inputVar, logitsVar);
            metrics.put("perplexity", ppl.getPerplexity());
            metrics.put("bitsPerByte", ppl.getBitsPerByte());
            metrics.put("avgNegLogLikelihood", ppl.getAvgNegLogLikelihood());
            metrics.put("numTokens", ppl.getNumTokens());
            metrics.put("evaluationTimeMs", ppl.getEvaluationTimeMs());
            return metrics;
        }

        return null; // Caller falls back to generic masked causal-LM cross-entropy / MSE evaluation
    }

    private static BenchmarkTask resolveStandardBenchmark(String name) {
        return switch (name) {
            case "arc", "arc_easy" -> new ArcBenchmark(ArcBenchmark.Subset.EASY);
            case "arc_challenge" -> new ArcBenchmark(ArcBenchmark.Subset.CHALLENGE);
            case "mmlu" -> new MMLUBenchmark();
            case "gsm8k" -> new Gsm8kBenchmark();
            case "hellaswag" -> new HellaSwagBenchmark();
            case "truthfulqa" -> new TruthfulQABenchmark();
            default -> null;
        };
    }

    // ==================== Sampling & Graph Helpers ====================

    private static int[] sampleAutoregressive(SameDiff sd,
                                              String inputVar,
                                              String logitsVar,
                                              int[] promptIds,
                                              int maxNewTokens,
                                              double temperature,
                                              int topK,
                                              Random rng,
                                              DataType inDtype) {
        int[] seq = Arrays.copyOf(promptIds, promptIds.length + maxNewTokens);
        int curLen = promptIds.length;
        int generated = 0;

        for (int step = 0; step < maxNewTokens; step++) {
            long[][] row = new long[1][curLen];
            for (int i = 0; i < curLen; i++) row[0][i] = seq[i];
            INDArray ids = Nd4j.createFromArray(row).castTo(inDtype);
            INDArray attn = Nd4j.ones(DataType.INT64, 1, curLen);
            try {
                Map<String, INDArray> feed = buildLlmFeedMap(sd, inputVar, ids, attn);
                INDArray logits = sd.outputSingle(feed, logitsVar);
                if (logits == null || logits.rank() < 2) break;
                INDArray lastLogits = logits.rank() == 3
                        ? logits.get(NDArrayIndex.point(0), NDArrayIndex.point(logits.size(1) - 1), NDArrayIndex.all())
                        : logits.get(NDArrayIndex.point(0), NDArrayIndex.all());
                // Always dup() a view before reading data().asFloat() so buffer length == vocabSize
                INDArray contiguous = lastLogits.dup('c');
                INDArray fp32 = contiguous.dataType() == DataType.FLOAT ? contiguous : contiguous.castTo(DataType.FLOAT);
                int nextTok;
                try {
                    nextTok = sampleNextToken(fp32.data().asFloat(), temperature, topK, rng);
                } finally {
                    if (fp32 != contiguous) fp32.close();
                    contiguous.close();
                }
                seq[curLen++] = nextTok;
                generated++;
                if (nextTok == 0) break; // pad/EOS guard
            } finally {
                closeQuietly(ids);
                closeQuietly(attn);
            }
        }
        return Arrays.copyOfRange(seq, promptIds.length, promptIds.length + generated);
    }

    private static int sampleNextToken(float[] logits, double temperature, int topK, Random rng) {
        int vocab = logits.length;
        if (vocab == 0) return 0;
        if (temperature <= 1e-5 || topK <= 1) {
            int best = 0;
            float bestVal = logits[0];
            for (int i = 1; i < vocab; i++) {
                if (logits[i] > bestVal) {
                    bestVal = logits[i];
                    best = i;
                }
            }
            return best;
        }
        int k = Math.min(vocab, Math.max(2, topK));
        // Partial top-k selection
        int[] topIdx = new int[k];
        float[] topVal = new float[k];
        Arrays.fill(topVal, Float.NEGATIVE_INFINITY);
        for (int i = 0; i < vocab; i++) {
            float v = logits[i];
            if (v > topVal[k - 1]) {
                int pos = k - 1;
                while (pos > 0 && v > topVal[pos - 1]) {
                    topVal[pos] = topVal[pos - 1];
                    topIdx[pos] = topIdx[pos - 1];
                    pos--;
                }
                topVal[pos] = v;
                topIdx[pos] = i;
            }
        }
        float maxV = topVal[0];
        double[] probs = new double[k];
        double sum = 0.0;
        for (int i = 0; i < k; i++) {
            probs[i] = Math.exp((topVal[i] - maxV) / temperature);
            sum += probs[i];
        }
        double r = rng.nextDouble() * sum;
        double acc = 0.0;
        for (int i = 0; i < k; i++) {
            acc += probs[i];
            if (r <= acc) return topIdx[i];
        }
        return topIdx[0];
    }

    private static PostTrainData.TokenizedSample buildRolloutSample(int[] promptIds, int[] genIds) {
        int total = promptIds.length + genIds.length;
        int seqLen = Math.max(1, total - 1);
        int[] full = new int[total];
        System.arraycopy(promptIds, 0, full, 0, promptIds.length);
        System.arraycopy(genIds, 0, full, promptIds.length, genIds.length);
        int[] inIds = Arrays.copyOfRange(full, 0, seqLen);
        int[] tgtIds = Arrays.copyOfRange(full, 1, Math.min(full.length, seqLen + 1));
        float[] mask = new float[seqLen];
        int respStart = Math.max(0, promptIds.length - 1);
        int respCount = 0;
        for (int t = respStart; t < seqLen; t++) {
            mask[t] = 1.0f;
            respCount++;
        }
        if (respCount == 0 && seqLen > 0) {
            mask[seqLen - 1] = 1.0f;
            respCount = 1;
        }
        return new PostTrainData.TokenizedSample(inIds, tgtIds, mask, seqLen - respCount, respCount, "");
    }

    private static double scoreWithRewardModel(SameDiff rewardModel, int[] promptIds, int[] genIds) {
        try {
            String inVar = rewardModel.inputs().isEmpty() ? "input_ids" : rewardModel.inputs().get(0);
            String outVar = rewardModel.outputs().isEmpty() ? null : rewardModel.outputs().get(0);
            if (outVar == null) return 0.0;
            int total = promptIds.length + genIds.length;
            long[][] row = new long[1][total];
            for (int i = 0; i < promptIds.length; i++) row[0][i] = promptIds[i];
            for (int i = 0; i < genIds.length; i++) row[0][promptIds.length + i] = genIds[i];
            INDArray ids = Nd4j.createFromArray(row).castTo(resolveInputDtype(rewardModel, inVar));
            INDArray attn = Nd4j.ones(DataType.INT64, 1, total);
            try {
                Map<String, INDArray> feed = buildLlmFeedMap(rewardModel, inVar, ids, attn);
                INDArray out = rewardModel.outputSingle(feed, outVar);
                double raw = out != null ? out.meanNumber().doubleValue() : 0.0;
                return 1.0 / (1.0 + Math.exp(-Math.max(-20.0, Math.min(20.0, raw))));
            } finally {
                closeQuietly(ids);
                closeQuietly(attn);
            }
        } catch (Exception e) {
            return 0.0;
        }
    }

    /**
     * Numerically stable {@code -log(sigmoid(x)) = log(1 + exp(-x)) = softplus(-x)}.
     */
    private static SDVariable stableNegLogSigmoid(SameDiff sd, String prefix, SDVariable x) {
        SDVariable clipped = sd.math().clipByValue(prefix + "_clip", x, -30.0, 30.0);
        SDVariable sig = sd.nn().sigmoid(prefix + "_sig", clipped);
        return sd.math().log(prefix + "_logsig", sig.add(prefix + "_eps", 1e-7)).neg(prefix + "_neg");
    }

    public static Map<String, INDArray> buildLlmFeedMap(SameDiff sd,
                                                        String primaryInputVar,
                                                        INDArray inputIds,
                                                        INDArray attentionMask) {
        Map<String, INDArray> map = new LinkedHashMap<>();
        try {
            Map<String, INDArray> full = DecoderInputBuilder.buildScoringInputMap(sd, inputIds);
            if (full != null && !full.isEmpty()) {
                map.putAll(full);
            }
        } catch (Exception ignored) {
            // Fall back to direct binding
        }
        map.putIfAbsent(primaryInputVar, inputIds);
        if (attentionMask != null && sd.hasVariable("attention_mask")) {
            DataType maskType = sd.getVariable("attention_mask").dataType();
            map.put("attention_mask", maskType != null && maskType != attentionMask.dataType()
                    ? attentionMask.castTo(maskType) : attentionMask);
        }
        return map;
    }

    private static INDArray pad2D(INDArray arr, long targetCols, double padValue) {
        if (arr.size(1) == targetCols) return arr;
        long rows = arr.size(0);
        long cols = arr.size(1);
        INDArray padded = Nd4j.valueArrayOf(new long[]{rows, targetCols}, padValue, arr.dataType());
        padded.get(NDArrayIndex.all(), NDArrayIndex.interval(0, cols)).assign(arr);
        return padded;
    }

    private static SDVariable getOrCreatePlaceholder(SameDiff sd, String name, DataType dt, long... shape) {
        return sd.hasVariable(name) ? sd.getVariable(name) : sd.placeHolder(name, dt, shape);
    }

    private static DataType resolveInputDtype(SameDiff sd, String inputVar) {
        SDVariable v = inputVar != null ? sd.getVariable(inputVar) : null;
        return (v != null && v.dataType() != null) ? v.dataType() : DataType.INT32;
    }

    private static String loadEvalText(String datasetPath, int maxSamples) throws Exception {
        if (datasetPath != null && !datasetPath.isBlank() && Files.isRegularFile(Path.of(datasetPath))) {
            List<com.fasterxml.jackson.databind.JsonNode> rows = PostTrainData.readRows(Path.of(datasetPath), maxSamples);
            List<String> parts = new ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode r : rows) {
                List<PostTrainData.ChatMessage> msgs = PostTrainData.extractMessages(r);
                if (!msgs.isEmpty()) {
                    parts.add(PostTrainData.renderMessages(msgs, PostTrainData.TemplateStyle.RAW, false));
                }
            }
            if (!parts.isEmpty()) return String.join("\n\n", parts);
        }
        return "The quick brown fox jumps over the lazy dog.\n\nLanguage models predict the next token given context.";
    }

    private static Map<String, Object> safeMap(Map<String, Object> m) {
        return m != null ? m : Collections.emptyMap();
    }

    private static int posInt(Map<String, Object> m, String key, int def) {
        Object v = m.get(key);
        if (v instanceof Number n && n.intValue() > 0) return n.intValue();
        if (v instanceof String s) {
            try { int p = Integer.parseInt(s.trim()); if (p > 0) return p; } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static double posDouble(Map<String, Object> m, String key, double def) {
        Object v = m.get(key);
        if (v instanceof Number n && n.doubleValue() > 0) return n.doubleValue();
        if (v instanceof String s) {
            try { double p = Double.parseDouble(s.trim()); if (p > 0) return p; } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static double nonNegDouble(Map<String, Object> m, String key, double def) {
        Object v = m.get(key);
        if (v instanceof Number n && n.doubleValue() >= 0) return n.doubleValue();
        if (v instanceof String s) {
            try { double p = Double.parseDouble(s.trim()); if (p >= 0) return p; } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static boolean boolVal(Map<String, Object> m, String key, boolean def) {
        Object v = m.get(key);
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return Boolean.parseBoolean(s.trim());
        return def;
    }

    private static String strVal(Map<String, Object> m, String key, String def) {
        Object v = m.get(key);
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private static void closeAll(List<? extends AutoCloseable> list) {
        if (list == null) return;
        for (AutoCloseable c : list) {
            if (c != null) try { c.close(); } catch (Exception ignored) {}
        }
    }

    private static void closeIfDifferent(INDArray arr, INDArray orig) {
        if (arr != null && arr != orig) closeQuietly(arr);
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) try { c.close(); } catch (Exception ignored) {}
    }
}
