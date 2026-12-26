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

import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.VariableType;
import org.nd4j.autodiff.samediff.api.OutAndGrad;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.api.ops.impl.loss.SparseSoftmaxCrossEntropyLossWithLogits;
import org.nd4j.linalg.factory.Nd4j;
import org.nd4j.linalg.learning.GradientUpdater;
import org.nd4j.linalg.learning.config.Adam;
import org.nd4j.linalg.learning.config.IUpdater;
import org.nd4j.linalg.learning.config.Nadam;
import org.nd4j.linalg.learning.config.RmsProp;
import org.nd4j.linalg.learning.config.Sgd;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Shared SameDiff post-training optimizer &amp; in-graph masked log-prob engine.
 *
 * <p>Provides real training mechanics missing from plain {@code sd.fit}:
 * <ul>
 *   <li>Cosine / linear / constant LR schedules with warmup</li>
 *   <li>Multi-step gradient accumulation</li>
 *   <li>Global L2 gradient norm tracking &amp; clipping</li>
 *   <li>Decoupled AdamW weight decay</li>
 *   <li>Respect for frozen PEFT base weights (only updates trainable variables)</li>
 *   <li>Memory-efficient {@code O(B*T)} masked per-sequence log-probabilities via
 *       {@link SparseSoftmaxCrossEntropyLossWithLogits} (no giant {@code [B, T, V]} one-hot tensor)</li>
 * </ul>
 */
public final class PostTrainOptimizerLoop implements AutoCloseable {

    public record OptimizerOptions(
            String optimizerName,
            double baseLearningRate,
            String lrSchedule,
            double warmupRatio,
            double minLrRatio,
            int gradientAccumulationSteps,
            double maxGradNorm,
            double weightDecay,
            long totalOptimizerSteps
    ) {
        public static OptimizerOptions defaults(double lr, long totalSteps) {
            return new OptimizerOptions("adamw", lr, "cosine", 0.05, 0.1, 1, 1.0, 0.01, Math.max(1L, totalSteps));
        }
    }

    public record StepStats(
            double loss,
            double gradNorm,
            double learningRate,
            boolean optimizerStepped,
            Map<String, Double> extraOutputs
    ) {
    }

    private final SameDiff graph;
    private final String lossVarName;
    private final OptimizerOptions options;
    private final DspTrainingPlanManager planManager;
    private final List<String> trainableParams;
    private final Map<String, GradientUpdater> updaters = new LinkedHashMap<>();
    private final Map<String, INDArray> updaterStates = new LinkedHashMap<>();
    private final Map<String, INDArray> gradAccumulators = new LinkedHashMap<>();
    private int microStepCount = 0;
    private int optimizerStepCount = 0;

    public PostTrainOptimizerLoop(SameDiff graph,
                                  String lossVarName,
                                  OptimizerOptions options,
                                  Set<String> allowedTrainableParams) {
        this(graph, lossVarName, options, allowedTrainableParams, DspTrainingPlanManager.defaults());
    }

    public PostTrainOptimizerLoop(SameDiff graph,
                                  String lossVarName,
                                  OptimizerOptions options,
                                  Set<String> allowedTrainableParams,
                                  DspTrainingPlanManager planManager) {
        this.graph = graph;
        this.lossVarName = lossVarName;
        this.options = options;
        this.planManager = planManager != null ? planManager : DspTrainingPlanManager.defaults();
        this.graph.setLossVariables(lossVarName);
        this.trainableParams = resolveTrainableParams(graph, allowedTrainableParams);
        if (this.trainableParams.isEmpty()) {
            throw new IllegalStateException("No trainable parameters found in SameDiff graph");
        }
        // Configure DSP execution mode and mark all trainable parameters mutable BEFORE the first
        // forward/backward pass so DSP never constant-folds weight-derived subgraphs across steps
        // or validation/reference forward passes.
        this.planManager.configureGraph(this.graph);
        this.planManager.markTrainableMutable(this.graph, this.trainableParams);
        IUpdater baseUpdater = createUpdater(options.optimizerName(), 1.0); // scaled dynamically per step via LR schedule
        for (String paramName : trainableParams) {
            INDArray arr = graph.getArrForVarName(paramName);
            if (arr == null) continue;
            long stateSize = baseUpdater.stateSize(arr.length());
            INDArray state = stateSize > 0
                    ? Nd4j.zeros(DataType.FLOAT, 1, stateSize)
                    : Nd4j.empty(DataType.FLOAT);
            updaterStates.put(paramName, state);
            updaters.put(paramName, baseUpdater.instantiate(state, true));
        }
    }

    public DspTrainingPlanManager planManager() {
        return planManager;
    }

    public List<String> trainableParams() {
        return Collections.unmodifiableList(trainableParams);
    }

    public int optimizerStepCount() {
        return optimizerStepCount;
    }

    /**
     * Runs one micro-batch forward+backward pass, accumulates gradients, and applies an
     * optimizer update when {@code gradientAccumulationSteps} micro-batches have completed
     * (or when {@code forceStep} is true at epoch/run end).
     */
    public StepStats microStep(Map<String, INDArray> placeholders,
                               List<String> extraOutputVars,
                               int epoch,
                               boolean forceStep) {
        List<String> requestedOutputs = new ArrayList<>();
        requestedOutputs.add(lossVarName);
        if (extraOutputVars != null) {
            for (String v : extraOutputVars) {
                if (v != null && !requestedOutputs.contains(v) && graph.hasVariable(v)) {
                    requestedOutputs.add(v);
                }
            }
        }

        planManager.prepareForStep(graph, placeholders);
        OutAndGrad oag = graph.calculateGradientsAndOutputs(placeholders, requestedOutputs, trainableParams);
        planManager.recordStepAfter(graph);
        INDArray lossArr = oag.getOutputs().get(lossVarName);
        double lossVal = lossArr != null ? lossArr.meanNumber().doubleValue() : Double.NaN;

        Map<String, Double> extras = new LinkedHashMap<>();
        if (extraOutputVars != null) {
            for (String v : extraOutputVars) {
                INDArray out = oag.getOutputs().get(v);
                if (out != null) {
                    extras.put(v, out.meanNumber().doubleValue());
                }
            }
        }

        for (String paramName : trainableParams) {
            INDArray grad = oag.getGradients().get(paramName);
            if (grad == null) continue;
            INDArray gradFp32 = grad.dataType() == DataType.FLOAT ? grad.dup() : grad.castTo(DataType.FLOAT);
            INDArray acc = gradAccumulators.get(paramName);
            if (acc == null) {
                gradAccumulators.put(paramName, gradFp32);
            } else {
                acc.addi(gradFp32);
                gradFp32.close();
            }
        }
        microStepCount++;

        int accumTarget = Math.max(1, options.gradientAccumulationSteps());
        boolean shouldStep = forceStep || (microStepCount >= accumTarget);
        double currentLr = computeScheduledLr(optimizerStepCount, options);
        double gradNorm = 0.0;

        if (shouldStep && !gradAccumulators.isEmpty()) {
            double invAccum = 1.0 / microStepCount;
            double sumSq = 0.0;
            for (INDArray acc : gradAccumulators.values()) {
                if (microStepCount > 1) {
                    acc.muli(invAccum);
                }
                double n = acc.norm2Number().doubleValue();
                if (Double.isFinite(n)) {
                    sumSq += n * n;
                }
            }
            gradNorm = Math.sqrt(sumSq);
            double clipScale = (options.maxGradNorm() > 0 && gradNorm > options.maxGradNorm())
                    ? (options.maxGradNorm() / (gradNorm + 1e-12))
                    : 1.0;

            boolean decoupledWd = options.weightDecay() > 0
                    && ("adamw".equalsIgnoreCase(options.optimizerName()) || "adam".equalsIgnoreCase(options.optimizerName()));

            for (String paramName : trainableParams) {
                INDArray acc = gradAccumulators.remove(paramName);
                if (acc == null) continue;
                try {
                    if (clipScale < 1.0) {
                        acc.muli(clipScale);
                    }
                    GradientUpdater gu = updaters.get(paramName);
                    INDArray param = graph.getArrForVarName(paramName);
                    if (gu == null || param == null) continue;

                    // Flatten gradient view for updater, apply lr=1.0 step direction, then scale by scheduled LR
                    INDArray flatGrad = acc.reshape(1, acc.length());
                    gu.applyUpdater(flatGrad, optimizerStepCount, Math.max(0, epoch - 1));
                    INDArray update = flatGrad.reshape(param.shape());
                    update.muli(currentLr);

                    if (decoupledWd) {
                        double decayFactor = Math.max(0.0, 1.0 - currentLr * options.weightDecay());
                        param.muli(decayFactor);
                    }
                    if (param.dataType() == update.dataType()) {
                        param.subi(update);
                    } else {
                        INDArray castUpdate = update.castTo(param.dataType());
                        try {
                            param.subi(castUpdate);
                        } finally {
                            castUpdate.close();
                        }
                    }
                    DspTrainingPlanManager.syncUpdatedParameter(param);
                } finally {
                    acc.close();
                }
            }
            microStepCount = 0;
            optimizerStepCount++;
        }

        return new StepStats(lossVal, gradNorm, currentLr, shouldStep, extras);
    }

    /**
     * Computes scheduled learning rate with linear warmup followed by cosine, linear, or constant decay.
     */
    public static double computeScheduledLr(long step, OptimizerOptions opts) {
        double base = opts.baseLearningRate();
        long total = Math.max(1L, opts.totalOptimizerSteps());
        long warmupSteps = Math.max(0L, Math.round(total * Math.max(0.0, Math.min(0.5, opts.warmupRatio()))));
        if (warmupSteps > 0 && step < warmupSteps) {
            return base * ((double) (step + 1) / warmupSteps);
        }
        String sched = opts.lrSchedule() != null ? opts.lrSchedule().trim().toLowerCase(Locale.ROOT) : "cosine";
        if ("constant".equals(sched) || total <= warmupSteps + 1) {
            return base;
        }
        double progress = Math.min(1.0, Math.max(0.0, (double) (step - warmupSteps) / Math.max(1L, total - warmupSteps)));
        double minLr = base * Math.max(0.0, Math.min(1.0, opts.minLrRatio()));
        if ("linear".equals(sched)) {
            return minLr + (base - minLr) * (1.0 - progress);
        }
        // Default: cosine decay
        double cosine = 0.5 * (1.0 + Math.cos(Math.PI * progress));
        return minLr + (base - minLr) * cosine;
    }

    /**
     * Builds memory-efficient in-graph per-sequence masked log-probabilities {@code [batch]}
     * directly from 3D {@code [batch, seq, vocab]} logits, {@code [batch, seq]} INT32 targets,
     * and {@code [batch, seq]} FLOAT response mask ({@code 1 = response token, 0 = prompt/pad}).
     *
     * <p>Uses {@link SparseSoftmaxCrossEntropyLossWithLogits} so peak memory is {@code O(B * T)}
     * rather than allocating a {@code [B, T, V]} one-hot tensor.</p>
     */
    public static SDVariable buildMaskedSequenceLogProbs(SameDiff sd,
                                                         String prefix,
                                                         SDVariable logits,
                                                         SDVariable targetIds,
                                                         SDVariable lossMask,
                                                         long vocabSize,
                                                         boolean lengthNormalize) {
        SDVariable logitsFp32 = logits.dataType() == DataType.FLOAT
                ? logits
                : logits.castTo(prefix + "_logits_fp32", DataType.FLOAT);
        SDVariable flatLogits = sd.reshape(prefix + "_flat_logits", logitsFp32, -1, vocabSize);
        SDVariable flatTargets = sd.reshape(prefix + "_flat_targets", targetIds, -1);
        SDVariable perTokenNllFlat = new SparseSoftmaxCrossEntropyLossWithLogits(sd, flatLogits, flatTargets)
                .outputVariable()
                .rename(prefix + "_tok_nll_flat");
        SDVariable perTokenNll = sd.reshape(prefix + "_tok_nll", perTokenNllFlat, sd.shape(targetIds));
        SDVariable maskedLogProb = perTokenNll.neg(prefix + "_tok_lp").mul(prefix + "_masked_lp", lossMask);
        SDVariable seqSum = maskedLogProb.sum(prefix + "_seq_lp", false, 1);
        if (!lengthNormalize) {
            return seqSum;
        }
        SDVariable denom = lossMask.sum(prefix + "_mask_len", false, 1).add(prefix + "_len_eps", 1e-8);
        return seqSum.div(prefix + "_avg_lp", denom);
    }

    /**
     * Builds in-graph per-token log-probabilities {@code [batch, seq]} for each target token
     * (memory-efficient {@code O(B * T)} via {@link SparseSoftmaxCrossEntropyLossWithLogits}).
     * Masked positions are zeroed out by multiplying with {@code lossMask}.
     */
    public static SDVariable buildMaskedTokenLogProbs(SameDiff sd,
                                                      String prefix,
                                                      SDVariable logits,
                                                      SDVariable targetIds,
                                                      SDVariable lossMask,
                                                      long vocabSize) {
        SDVariable logitsFp32 = logits.dataType() == DataType.FLOAT
                ? logits
                : logits.castTo(prefix + "_logits_fp32", DataType.FLOAT);
        SDVariable flatLogits = sd.reshape(prefix + "_flat_logits", logitsFp32, -1, vocabSize);
        SDVariable flatTargets = sd.reshape(prefix + "_flat_targets", targetIds, -1);
        SDVariable perTokenNllFlat = new SparseSoftmaxCrossEntropyLossWithLogits(sd, flatLogits, flatTargets)
                .outputVariable()
                .rename(prefix + "_tok_nll_flat");
        SDVariable perTokenNll = sd.reshape(prefix + "_tok_nll", perTokenNllFlat, sd.shape(targetIds));
        return perTokenNll.neg(prefix + "_tok_lp").mul(prefix + "_masked_tok_lp", lossMask);
    }

    /**
     * Builds in-graph masked causal-LM cross-entropy loss (scalar) normalized by the number of
     * active (unmasked assistant) tokens.
     */
    public static SDVariable buildMaskedCausalLmLoss(SameDiff sd,
                                                     String prefix,
                                                     SDVariable logits,
                                                     SDVariable targetIds,
                                                     SDVariable lossMask,
                                                     long vocabSize) {
        SDVariable logitsFp32 = logits.dataType() == DataType.FLOAT
                ? logits
                : logits.castTo(prefix + "_logits_fp32", DataType.FLOAT);
        SDVariable flatLogits = sd.reshape(prefix + "_flat_logits", logitsFp32, -1, vocabSize);
        SDVariable flatTargets = sd.reshape(prefix + "_flat_targets", targetIds, -1);
        SDVariable perTokenNllFlat = new SparseSoftmaxCrossEntropyLossWithLogits(sd, flatLogits, flatTargets)
                .outputVariable()
                .rename(prefix + "_tok_nll_flat");
        SDVariable flatMask = sd.reshape(prefix + "_flat_mask", lossMask, -1);
        SDVariable maskedSum = perTokenNllFlat.mul(prefix + "_masked_nll", flatMask).sum(prefix + "_nll_sum");
        SDVariable activeCount = flatMask.sum(prefix + "_active_toks").add(prefix + "_eps", 1e-8);
        return maskedSum.div(prefix + "_loss", activeCount);
    }

    /**
     * Computes external (no-grad) per-sequence masked log-probabilities {@code [batch]}
     * from a logits array {@code [batch, seq, vocab]}, target token IDs {@code [batch, seq]},
     * and response mask {@code [batch, seq]}.
     */
    public static INDArray computeExternalMaskedLogProbs(INDArray logits,
                                                         INDArray targetIds,
                                                         INDArray lossMask,
                                                         boolean lengthNormalize) {
        long batch = logits.size(0);
        long seq = Math.min(logits.size(1), targetIds.size(1));
        long vocab = logits.size(2);
        float[] seqLp = new float[(int) batch];

        INDArray logitsFp32 = (logits.dataType() == DataType.FLOAT && !logits.isView() && logits.ordering() == 'c')
                ? logits
                : logits.dup('c').castTo(DataType.FLOAT);
        try {
            float[] logitData = logitsFp32.data().asFloat();
            for (int b = 0; b < batch; b++) {
                double sumLp = 0.0;
                double active = 0.0;
                for (int t = 0; t < seq; t++) {
                    float m = lossMask.getFloat(b, t);
                    if (m <= 0.0f) continue;
                    int target = targetIds.getInt(b, t);
                    if (target < 0 || target >= vocab) continue;
                    int rowOffset = (int) (((long) b * logits.size(1) + t) * vocab);
                    float maxVal = Float.NEGATIVE_INFINITY;
                    for (int v = 0; v < vocab; v++) {
                        float val = logitData[rowOffset + v];
                        if (val > maxVal) maxVal = val;
                    }
                    double sumExp = 0.0;
                    for (int v = 0; v < vocab; v++) {
                        sumExp += Math.exp(logitData[rowOffset + v] - maxVal);
                    }
                    double logProb = (logitData[rowOffset + target] - maxVal) - Math.log(Math.max(1e-30, sumExp));
                    sumLp += m * logProb;
                    active += m;
                }
                seqLp[b] = (float) (lengthNormalize && active > 0.0 ? (sumLp / active) : sumLp);
            }
        } finally {
            if (logitsFp32 != logits) {
                logitsFp32.close();
            }
        }
        return Nd4j.createFromArray(seqLp).castTo(DataType.FLOAT);
    }

    /**
     * Computes external (no-grad) per-token masked log-probabilities {@code [batch, seq]}
     * from a logits array {@code [batch, seq, vocab]}, target token IDs {@code [batch, seq]},
     * and policy-token mask {@code [batch, seq]}.
     */
    public static INDArray computeExternalMaskedTokenLogProbs(INDArray logits,
                                                              INDArray targetIds,
                                                              INDArray lossMask) {
        int batch = (int) logits.size(0);
        int seq = (int) Math.min(logits.size(1), targetIds.size(1));
        int vocab = (int) logits.size(2);
        float[][] tokLp = new float[batch][seq];

        INDArray logitsFp32 = (logits.dataType() == DataType.FLOAT && !logits.isView() && logits.ordering() == 'c')
                ? logits
                : logits.dup('c').castTo(DataType.FLOAT);
        try {
            float[] logitData = logitsFp32.data().asFloat();
            for (int b = 0; b < batch; b++) {
                for (int t = 0; t < seq; t++) {
                    float m = lossMask.getFloat(b, t);
                    if (m <= 0.0f) {
                        tokLp[b][t] = 0.0f;
                        continue;
                    }
                    int target = targetIds.getInt(b, t);
                    if (target < 0 || target >= vocab) {
                        tokLp[b][t] = 0.0f;
                        continue;
                    }
                    int rowOffset = (int) (((long) b * logits.size(1) + t) * vocab);
                    float maxVal = Float.NEGATIVE_INFINITY;
                    for (int v = 0; v < vocab; v++) {
                        float val = logitData[rowOffset + v];
                        if (val > maxVal) maxVal = val;
                    }
                    double sumExp = 0.0;
                    for (int v = 0; v < vocab; v++) {
                        sumExp += Math.exp(logitData[rowOffset + v] - maxVal);
                    }
                    double logProb = (logitData[rowOffset + target] - maxVal) - Math.log(Math.max(1e-30, sumExp));
                    tokLp[b][t] = (float) (m * logProb);
                }
            }
        } finally {
            if (logitsFp32 != logits) {
                logitsFp32.close();
            }
        }
        return Nd4j.createFromArray(tokLp).castTo(DataType.FLOAT);
    }

    private static List<String> resolveTrainableParams(SameDiff graph, Set<String> allowed) {
        List<String> out = new ArrayList<>();
        for (SDVariable v : graph.variables()) {
            if (v.getVariableType() != VariableType.VARIABLE) continue;
            if (v.getArr() == null || !v.getArr().dataType().isFPType()) continue;
            if (allowed != null && !allowed.isEmpty() && !allowed.contains(v.name())) continue;
            out.add(v.name());
        }
        return out;
    }

    private static IUpdater createUpdater(String name, double lr) {
        return switch (name == null ? "adamw" : name.trim().toLowerCase(Locale.ROOT)) {
            case "sgd" -> new Sgd(lr);
            case "rmsprop" -> new RmsProp(lr);
            case "nadam" -> new Nadam(lr);
            default -> new Adam(lr);
        };
    }

    @Override
    public void close() {
        for (INDArray acc : gradAccumulators.values()) {
            if (acc != null) try { acc.close(); } catch (Exception ignored) {}
        }
        gradAccumulators.clear();
        for (INDArray st : updaterStates.values()) {
            if (st != null) try { st.close(); } catch (Exception ignored) {}
        }
        updaterStates.clear();
    }
}
