/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.subprocess;

import ai.kompile.app.subprocess.posttrain.DspTrainingPlanManager;
import ai.kompile.app.subprocess.posttrain.PostTrainData;
import ai.kompile.app.subprocess.posttrain.PostTrainEngines;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.deeplearning4j.llm.editing.AbliterationConfig;
import org.eclipse.deeplearning4j.llm.editing.DefaultPromptSets;
import org.eclipse.deeplearning4j.llm.editing.RefusalDirection;
import org.eclipse.deeplearning4j.llm.editing.RefusalDirectionFinder;
import org.eclipse.deeplearning4j.llm.editing.WeightOrthogonalizer;
import org.eclipse.deeplearning4j.llm.eval.PerplexityEvaluator;
import org.eclipse.deeplearning4j.llm.generation.DecoderInputBuilder;
import org.eclipse.deeplearning4j.llm.generation.ModelIOConfig;
import org.eclipse.deeplearning4j.llm.tokenizer.Encoding;
import org.eclipse.deeplearning4j.llm.tokenizer.Tokenizer;
import org.eclipse.deeplearning4j.llm.tokenizer.TokenizerFactory;
import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.TrainingConfig;
import org.nd4j.autodiff.samediff.VariableType;
import org.nd4j.autodiff.samediff.config.AdaLoraConfig;
import org.nd4j.autodiff.samediff.config.DoraConfig;
import org.nd4j.autodiff.samediff.config.DyLoraConfig;
import org.nd4j.autodiff.samediff.config.IA3Config;
import org.nd4j.autodiff.samediff.config.LohaConfig;
import org.nd4j.autodiff.samediff.config.LokrConfig;
import org.nd4j.autodiff.samediff.config.LoraConfig;
import org.nd4j.autodiff.samediff.config.PeftConfig;
import org.nd4j.autodiff.samediff.config.PrefixTuningConfig;
import org.nd4j.autodiff.samediff.config.PromptTuningConfig;
import org.nd4j.autodiff.samediff.config.QLoraConfig;
import org.nd4j.autodiff.samediff.optimize.GraphOptimizer;
import org.nd4j.autodiff.samediff.optimize.OptimizerSet;
import org.nd4j.autodiff.samediff.optimize.optimizations.ActivationFusionOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.AlgebraicOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.AttentionFusionOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.BroadcastEliminationOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.CommonSubexpressionElimination;
import org.nd4j.autodiff.samediff.optimize.optimizations.ConstantFunctionOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.HorizontalFusionOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.IdentityFunctionOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.LinearFusionOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.MatMulChainOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.NormalizationFusionOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.PeepholeOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.QuantizationOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.RedundancyEliminationOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.ReorderingOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.ShapeFunctionOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.StrengthReductionOptimizations;
import org.nd4j.autodiff.samediff.optimize.optimizations.UnusedFunctionOptimizations;
import org.nd4j.autodiff.samediff.peft.PeftModel;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.dataset.MultiDataSet;
import org.nd4j.linalg.factory.Nd4j;
import org.nd4j.linalg.indexing.NDArrayIndex;
import org.nd4j.linalg.learning.config.Adam;
import org.nd4j.linalg.learning.config.IUpdater;
import org.nd4j.linalg.learning.config.Nadam;
import org.nd4j.linalg.learning.config.RmsProp;
import org.nd4j.linalg.learning.config.Sgd;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Spring-free local model workflow runner bundled in {@code kompile-local-runtime.jar}.
 *
 * <p>Executes fine-tuning (full SFT &amp; PEFT), abliteration, preference/RL alignment,
 * knowledge distillation, PEFT adapter creation/merging, graph optimization/quantization,
 * continued pretraining, and local evaluation directly on top of DL4J / SameDiff, saving
 * self-contained artifacts with companion tokenizer/config files and
 * {@code training-artifact.json} manifests compatible with both the CLI/Web local model
 * catalog and {@code kompile-model-staging}.</p>
 */
public final class ModelWorkflowSubprocessMain {

    public static final String ARTIFACT_SCHEMA_VERSION = "kompile.training-artifact.v1";
    public static final String ARTIFACT_MANIFEST_FILE = "training-artifact.json";

    static final List<String> COMPANION_ASSET_NAMES = List.of(
            "tokenizer.json",
            "tokenizer_config.json",
            "config.json",
            "generation_config.json",
            "special_tokens_map.json",
            "vocab.json",
            "merges.txt",
            "tokenizer.model",
            "chat_template.jinja",
            "added_tokens.json"
    );

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_ROWS_IN_MEMORY = 4096;

    private ModelWorkflowSubprocessMain() {
    }

    public static void main(String[] args) {
        if (args == null || args.length < 1) {
            System.err.println("Usage: ModelWorkflowSubprocessMain <args-file.json>");
            System.exit(2);
        }
        PrintStream protocolOut = System.out;
        ModelWorkflowProgressReporter reporter = null;
        try {
            Path argsPath = Path.of(args[0]).toAbsolutePath().normalize();
            ModelWorkflowSubprocessArgs workflowArgs = MAPPER.readValue(argsPath.toFile(), ModelWorkflowSubprocessArgs.class);
            reporter = new ModelWorkflowProgressReporter(workflowArgs.jobId(), workflowArgs.workflowType(), protocolOut);
            Map<String, Object> result = execute(workflowArgs, reporter);
            reporter.complete(result);
            System.exit(0);
        } catch (Throwable t) {
            if (reporter != null) {
                reporter.error(t.getMessage() != null ? t.getMessage() : t.toString(), t);
            } else {
                System.err.println("ModelWorkflowSubprocessMain failed: " + t.getMessage());
            }
            System.exit(1);
        }
    }

    /**
     * In-process execution seam used by both {@link #main(String[])} and integration tests.
     */
    public static Map<String, Object> execute(ModelWorkflowSubprocessArgs args,
                                              ModelWorkflowProgressReporter reporter) throws Exception {
        if (args == null) {
            throw new IllegalArgumentException("workflow args are required");
        }
        String type = normalizeType(args.workflowType());
        ModelWorkflowProgressReporter rep = reporter != null
                ? reporter
                : new ModelWorkflowProgressReporter(args.jobId(), type, System.out);

        rep.phase("INITIALIZING", 2.0, "Initializing ND4J backend for " + type);
        Nd4j.getBackend();
        rep.log("INFO", "ND4J backend ready: " + Nd4j.getBackend().getClass().getSimpleName());

        return switch (type) {
            case "FINETUNE", "SFT", "LORA" -> executeFineTune(args, rep);
            case "ABLITERATE", "ABLITERATION" -> executeAbliteration(args, rep);
            case "ALIGN", "ALIGNMENT" -> executeAlignment(args, rep);
            case "DISTILL", "DISTILLATION" -> executeDistillation(args, rep);
            case "PEFT_CREATE" -> executePeftCreate(args, rep);
            case "PEFT_MERGE" -> executePeftMerge(args, rep);
            case "OPTIMIZE", "QUANTIZE" -> executeOptimize(args, rep);
            case "PRETRAIN", "CONTINUED_PRETRAINING" -> executePretrain(args, rep);
            case "EVALUATE", "EVAL" -> executeEvaluate(args, rep);
            case "LASTKV", "LAST_KV" -> PostTrainAdvancedExecutors.executeLastKv(args, rep);
            case "LASTKV_MERGE", "NULLSPACE_MERGE", "MODEL_MERGE" -> PostTrainAdvancedExecutors.executeLastKvMerge(args, rep);
            case "VLM_FINETUNE", "VLM", "VLM_SFT" -> PostTrainAdvancedExecutors.executeVlmFineTune(args, rep);
            case "ASR_FINETUNE", "ASR", "ASR_SFT" -> PostTrainAdvancedExecutors.executeAsrFineTune(args, rep);
            case "TTS_FINETUNE", "TTS", "TTS_SFT" -> PostTrainAdvancedExecutors.executeTtsFineTune(args, rep);
            default -> throw new IllegalArgumentException("Unsupported workflowType: " + args.workflowType());
        };
    }

    // ==================== 1. Fine-Tuning (Full SFT & PEFT) ====================

    private static Map<String, Object> executeFineTune(ModelWorkflowSubprocessArgs args,
                                                       ModelWorkflowProgressReporter reporter) throws Exception {
        File modelFile = requireModelFile(args.baseModelPath(), "baseModelPath");
        String peftType = resolvePeftType(args);
        boolean usePeft = peftType != null && !"NONE".equals(peftType) && !"FULL".equals(peftType);
        boolean mergeAdapter = args.effectiveMergeAdapter();

        reporter.phase("LOADING", 10.0, "Loading base model " + modelFile.getName());
        SameDiff baseModel = SameDiff.load(modelFile, true);
        PeftModel peftModel = null;
        SameDiff activeGraph = baseModel;
        long trainableParams = countParameters(baseModel);
        long totalParams = trainableParams;

        try {
            if (usePeft) {
                reporter.phase("PEFT_INIT", 18.0, "Attaching " + peftType + " adapters");
                PeftConfig peftCfg = buildPeftConfig(peftType, args.peftConfig(), baseModel);
                peftModel = PeftModel.fromPretrained(baseModel, peftCfg);
                activeGraph = peftModel.getModel();
                trainableParams = peftModel.getTrainableParameterCount();
                totalParams = peftModel.getTotalParameterCount();
                reporter.log("INFO", String.format(Locale.ROOT,
                        "Attached %s adapters: trainable=%d / total=%d (%.2f%%)",
                        peftType, trainableParams, totalParams,
                        totalParams > 0 ? (trainableParams * 100.0 / totalParams) : 0.0));
            }

            Map<String, Object> trainCfg = args.trainingConfig() != null ? args.trainingConfig() : Collections.emptyMap();
            int epochs = positiveInt(trainCfg, "epochs", 1);
            int batchSize = positiveInt(trainCfg, "batchSize", 2);
            double lr = positiveDouble(trainCfg, "learningRate", usePeft ? 2e-4 : 5e-5);
            String optimizerName = stringVal(trainCfg, "optimizer", "adamw");
            int maxSeqLen = positiveInt(trainCfg, "maxSeqLength", 512);
            boolean maskPromptTokens = boolVal(trainCfg, "maskPromptTokens", true);

            Path outputDir = requireOutputDir(args);
            String outputModelId = defaultOutputId(args, usePeft ? "-peft-" + peftType.toLowerCase(Locale.ROOT) : "-finetuned");
            String artifactKind = (usePeft && !mergeAdapter) ? "PEFT_ADAPTER" : "MODEL";
            boolean deployable = "MODEL".equals(artifactKind);

            TrainOutcome outcome;
            Map<String, Object> engineExtra = Collections.emptyMap();
            int datasetBatchCount;
            if (isLanguageModelGraph(activeGraph)) {
                String inVar = findPrimaryInputVar(activeGraph);
                String logitsVar = findLogitsOutput(activeGraph);
                long vocabSize = inferVocabSize(activeGraph, activeGraph.getVariable(logitsVar));
                if (vocabSize <= 0) {
                    throw new IllegalStateException("Cannot determine vocabSize for LLM fine-tuning");
                }
                Tokenizer tokenizer = tryLoadTokenizer(args.tokenizerPath(), args.baseModelDir(), modelFile.getParentFile());
                Path modelDir = args.baseModelDir() != null && !args.baseModelDir().isBlank()
                        ? Path.of(args.baseModelDir()) : modelFile.getParentFile().toPath();
                try {
                    PostTrainEngines.EngineOutcome eo = PostTrainEngines.runCausalSft(
                            activeGraph, inVar, logitsVar, vocabSize, args, tokenizer, modelDir, outputDir,
                            maskPromptTokens,
                            (g, dest) -> saveCleanTrainedModel(modelFile, g, dest),
                            reporter);
                    outcome = new TrainOutcome(eo.initialLoss(), eo.finalLoss(), eo.stepsCompleted());
                    engineExtra = eo.extraMetrics();
                    datasetBatchCount = (int) Math.max(1L, eo.stepsCompleted() / Math.max(1, epochs));
                } finally {
                    closeQuietly(tokenizer);
                }
            } else {
                reporter.phase("DATASET", 25.0, "Preparing fine-tuning dataset");
                DspTrainingPlanManager planManager = DspTrainingPlanManager.fromConfig(trainCfg, args.options());
                planManager.configureGraph(activeGraph);
                int effectiveMaxSeq = planManager.effectiveMaxSeqLen(maxSeqLen, 1);
                int effBatch = planManager.effectiveBatchSizeForBucket(batchSize, effectiveMaxSeq, 1);
                List<MultiDataSet> batches = loadTrainingBatches(activeGraph, args, effBatch, effectiveMaxSeq, false);
                if (batches.isEmpty()) {
                    throw new IllegalArgumentException("Dataset produced 0 training batches: " + args.datasetPath());
                }
                datasetBatchCount = batches.size();
                outcome = runTrainingLoop(activeGraph, batches, epochs, lr, optimizerName, 30.0, 82.0, planManager, reporter);
                engineExtra = planManager.toSummaryMetrics();
            }

            reporter.phase("SAVING", 88.0, "Saving output artifact " + outputModelId);
            Path savedModelPath;
            if (usePeft && !mergeAdapter) {
                peftModel.saveAdapter(outputDir.toFile());
                savedModelPath = findAdapterArtifactFile(outputDir, outputModelId);
                if (savedModelPath == null) {
                    savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
                    activeGraph.save(savedModelPath.toFile(), false);
                }
            } else if (usePeft) {
                SameDiff merged = peftModel.mergeAndUnload();
                try {
                    savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
                    saveCleanTrainedModel(modelFile, merged, savedModelPath);
                } finally {
                    if (merged != null && merged != baseModel && merged != activeGraph) {
                        closeQuietly(merged);
                    }
                }
            } else {
                savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
                saveCleanTrainedModel(modelFile, activeGraph, savedModelPath);
            }

            List<String> copiedAssets = copyCompanionAssets(args.baseModelDir(), modelFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("initialLoss", outcome.initialLoss);
            metrics.put("finalLoss", outcome.finalLoss);
            metrics.put("epochsCompleted", epochs);
            metrics.put("stepsCompleted", outcome.stepsCompleted);
            metrics.put("trainableParameters", trainableParams);
            metrics.put("totalParameters", totalParams);
            metrics.put("merged", !usePeft || mergeAdapter);
            metrics.putAll(engineExtra);

            Map<String, Object> configSummary = new LinkedHashMap<>(trainCfg);
            configSummary.put("peftType", usePeft ? peftType : "FULL");
            configSummary.put("mergeAdapter", mergeAdapter);
            configSummary.put("learningRate", lr);
            configSummary.put("epochs", epochs);
            configSummary.put("batchSize", batchSize);
            configSummary.put("maskPromptTokens", maskPromptTokens);

            String trainingType = usePeft ? peftType : "FINETUNE";
            Path manifestPath = writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, trainingType, artifactKind,
                    deployable, outputDir, savedModelPath,
                    datasetSummary(args, datasetBatchCount), configSummary, metrics, copiedAssets);

            return buildCompletionResult(outputModelId, trainingType, artifactKind, deployable,
                    outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            closeQuietly(activeGraph);
            if (baseModel != activeGraph) {
                closeQuietly(baseModel);
            }
        }
    }

    // ==================== 2. Abliteration ====================

    private static Map<String, Object> executeAbliteration(ModelWorkflowSubprocessArgs args,
                                                           ModelWorkflowProgressReporter reporter) throws Exception {
        File modelFile = requireModelFile(args.baseModelPath(), "baseModelPath");
        Map<String, Object> cfgMap = args.abliterationConfig() != null ? args.abliterationConfig() : Collections.emptyMap();

        reporter.phase("LOADING", 10.0, "Loading model for abliteration: " + modelFile.getName());
        SameDiff sd = SameDiff.load(modelFile, true);
        try {
            AbliterationConfig config = buildAbliterationConfig(cfgMap);
            reporter.phase("PROBING", 30.0, "Computing refusal directions (" + config.getMethod() + ")");

            List<RefusalDirection> candidates = resolveAbliterationDirections(sd, args, cfgMap, config, modelFile.getParentFile(), reporter);
            if (candidates.isEmpty()) {
                throw new IllegalStateException("No refusal directions could be computed or matched in the model");
            }

            List<RefusalDirection> selected = selectDirections(candidates, config);
            reporter.phase("ORTHOGONALIZING", 65.0,
                    "Orthogonalizing weights against " + selected.size() + " refusal direction(s)");
            List<String> modifiedWeights = new WeightOrthogonalizer().orthogonalizeWeights(sd, selected, config);
            if (modifiedWeights.isEmpty()) {
                throw new IllegalStateException("No model weights matched abliteration target patterns: "
                        + config.getTargetWeightPatterns());
            }

            Path outputDir = requireOutputDir(args);
            String outputModelId = defaultOutputId(args, "-abliterated");
            reporter.phase("SAVING", 85.0, "Saving abliterated model " + outputModelId);
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            sd.save(savedModelPath.toFile(), false);

            List<String> copiedAssets = copyCompanionAssets(args.baseModelDir(), modelFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("candidatesFound", candidates.size());
            metrics.put("directionsApplied", selected.size());
            metrics.put("weightsModified", modifiedWeights.size());
            if (!selected.isEmpty()) {
                metrics.put("topDirectionScore", selected.get(0).getScore());
                metrics.put("topDirectionLayer", selected.get(0).getLayerName());
            }

            Map<String, Object> configSummary = new LinkedHashMap<>();
            configSummary.put("method", config.getMethod().name());
            configSummary.put("layerSelectionStrategy", config.getLayerSelectionStrategy().name());
            configSummary.put("topK", config.getTopK());
            configSummary.put("ablationStrength", config.getAblationStrength());
            configSummary.put("winsorize", config.isWinsorize());
            configSummary.put("winsorizePercentile", config.getWinsorizePercentile());
            configSummary.put("targetWeightPatterns", new ArrayList<>(config.getTargetWeightPatterns()));

            Path manifestPath = writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "ABLITERATION", "MODEL",
                    true, outputDir, savedModelPath,
                    Collections.emptyMap(), configSummary, metrics, copiedAssets);

            Map<String, Object> result = buildCompletionResult(outputModelId, "ABLITERATION", "MODEL", true,
                    outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
            result.put("modifiedWeights", modifiedWeights);
            return result;
        } finally {
            closeQuietly(sd);
        }
    }

    // ==================== 3. Alignment (DPO / ORPO / KTO / SimPO / GRPO / PPO) ====================

    private static Map<String, Object> executeAlignment(ModelWorkflowSubprocessArgs args,
                                                        ModelWorkflowProgressReporter reporter) throws Exception {
        File modelFile = requireModelFile(args.baseModelPath(), "baseModelPath");
        Map<String, Object> alignCfg = args.alignmentConfig() != null ? args.alignmentConfig() : Collections.emptyMap();
        Map<String, Object> trainCfg = args.trainingConfig() != null ? args.trainingConfig() : Collections.emptyMap();
        String algorithm = stringVal(alignCfg, "algorithm", "DPO").toUpperCase(Locale.ROOT);
        double beta = positiveDouble(alignCfg, "beta", 0.1);
        int epochs = positiveInt(trainCfg, "epochs", positiveInt(alignCfg, "epochs", 1));
        int batchSize = positiveInt(trainCfg, "batchSize", 2);
        double lr = positiveDouble(trainCfg, "learningRate", 5e-5);
        int maxSeqLen = positiveInt(trainCfg, "maxSeqLength", 128);
        String peftType = resolvePeftType(args);
        boolean usePeft = peftType != null && !"NONE".equals(peftType) && !"FULL".equals(peftType);

        reporter.phase("LOADING", 10.0, "Loading base model for " + algorithm + " alignment");
        SameDiff baseModel = SameDiff.load(modelFile, true);
        PeftModel peftModel = null;
        SameDiff activeGraph = baseModel;
        try {
            if (usePeft) {
                PeftConfig peftCfg = buildPeftConfig(peftType, args.peftConfig(), baseModel);
                peftModel = PeftModel.fromPretrained(baseModel, peftCfg);
                activeGraph = peftModel.getModel();
            }

            TrainOutcome outcome;
            Map<String, Object> engineExtra = Collections.emptyMap();
            int datasetBatchCount;
            if (isLanguageModelGraph(activeGraph)) {
                String inVar = findPrimaryInputVar(activeGraph);
                String logitsVar = findLogitsOutput(activeGraph);
                long vocabSize = inferVocabSize(activeGraph, activeGraph.getVariable(logitsVar));
                if (vocabSize <= 0) {
                    throw new IllegalStateException("Cannot determine vocabSize for " + algorithm + " alignment");
                }
                Tokenizer tokenizer = tryLoadTokenizer(args.tokenizerPath(), args.baseModelDir(), modelFile.getParentFile());
                Path modelDir = args.baseModelDir() != null && !args.baseModelDir().isBlank()
                        ? Path.of(args.baseModelDir()) : modelFile.getParentFile().toPath();
                try {
                    PostTrainEngines.EngineOutcome eo = PostTrainEngines.runAlignment(
                            activeGraph, modelFile, inVar, logitsVar, vocabSize,
                            args, tokenizer, modelDir, reporter);
                    outcome = new TrainOutcome(eo.initialLoss(), eo.finalLoss(), eo.stepsCompleted());
                    engineExtra = eo.extraMetrics();
                    datasetBatchCount = (int) Math.max(1L, eo.stepsCompleted() / Math.max(1, epochs));
                } finally {
                    closeQuietly(tokenizer);
                }
            } else {
                reporter.phase("DATASET", 25.0, "Loading preference dataset for " + algorithm);
                DspTrainingPlanManager planManager = DspTrainingPlanManager.fromConfig(trainCfg, args.options());
                planManager.configureGraph(activeGraph);
                int effectiveMaxSeq = planManager.effectiveMaxSeqLen(maxSeqLen, 1);
                int effBatch = planManager.effectiveBatchSizeForBucket(batchSize, effectiveMaxSeq, 1);
                List<MultiDataSet> batches = loadTrainingBatches(activeGraph, args, effBatch, effectiveMaxSeq, true);
                if (batches.isEmpty()) {
                    throw new IllegalArgumentException("Alignment dataset produced 0 batches: " + args.datasetPath());
                }
                datasetBatchCount = batches.size();
                outcome = runTrainingLoop(activeGraph, batches, epochs, lr,
                        stringVal(trainCfg, "optimizer", "adam"), 30.0, 82.0, planManager, reporter);
                engineExtra = planManager.toSummaryMetrics();
            }

            Path outputDir = requireOutputDir(args);
            String outputModelId = defaultOutputId(args, "-" + algorithm.toLowerCase(Locale.ROOT));
            reporter.phase("SAVING", 88.0, "Saving aligned model " + outputModelId);
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            if (usePeft && args.effectiveMergeAdapter()) {
                SameDiff merged = peftModel.mergeAndUnload();
                try {
                    saveCleanTrainedModel(modelFile, merged, savedModelPath);
                } finally {
                    if (merged != null && merged != baseModel && merged != activeGraph) {
                        closeQuietly(merged);
                    }
                }
            } else {
                saveCleanTrainedModel(modelFile, activeGraph, savedModelPath);
            }

            List<String> copiedAssets = copyCompanionAssets(args.baseModelDir(), modelFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("algorithm", algorithm);
            metrics.put("beta", beta);
            metrics.put("initialLoss", outcome.initialLoss);
            metrics.put("finalLoss", outcome.finalLoss);
            metrics.put("epochsCompleted", epochs);
            metrics.put("stepsCompleted", outcome.stepsCompleted);
            metrics.putAll(engineExtra);

            Map<String, Object> configSummary = new LinkedHashMap<>(alignCfg);
            configSummary.put("algorithm", algorithm);
            configSummary.put("beta", beta);
            configSummary.put("learningRate", lr);
            configSummary.put("epochs", epochs);
            if (usePeft) {
                configSummary.put("peftType", peftType);
            }

            Path manifestPath = writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "ALIGNMENT_" + algorithm, "MODEL",
                    true, outputDir, savedModelPath,
                    datasetSummary(args, datasetBatchCount), configSummary, metrics, copiedAssets);

            return buildCompletionResult(outputModelId, "ALIGNMENT_" + algorithm, "MODEL", true,
                    outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            closeQuietly(activeGraph);
            if (baseModel != activeGraph) {
                closeQuietly(baseModel);
            }
        }
    }

    // ==================== 4. Knowledge Distillation ====================

    private static Map<String, Object> executeDistillation(ModelWorkflowSubprocessArgs args,
                                                           ModelWorkflowProgressReporter reporter) throws Exception {
        File studentFile = requireModelFile(args.baseModelPath(), "baseModelPath (student)");
        File teacherFile = requireModelFile(args.teacherModelPath(), "teacherModelPath");
        Map<String, Object> distillCfg = args.distillationConfig() != null ? args.distillationConfig() : Collections.emptyMap();
        Map<String, Object> trainCfg = args.trainingConfig() != null ? args.trainingConfig() : Collections.emptyMap();

        double temperature = positiveDouble(distillCfg, "temperature", 2.0);
        double alpha = positiveDouble(distillCfg, "alpha", 0.5);
        int epochs = positiveInt(trainCfg, "epochs", positiveInt(distillCfg, "epochs", 1));
        int batchSize = positiveInt(trainCfg, "batchSize", 2);
        double lr = positiveDouble(trainCfg, "learningRate", 1e-4);
        int maxSeqLen = positiveInt(trainCfg, "maxSeqLength", 128);

        reporter.phase("LOADING", 10.0, "Loading teacher & student models for distillation");
        SameDiff student = SameDiff.load(studentFile, true);
        SameDiff teacher = SameDiff.load(teacherFile, false);
        try {
            TrainOutcome outcome;
            Map<String, Object> engineExtra = Collections.emptyMap();
            int batchCount;
            if (isLanguageModelGraph(student) && isLanguageModelGraph(teacher)) {
                String sIn = findPrimaryInputVar(student);
                String sLogits = findLogitsOutput(student);
                long sVocab = inferVocabSize(student, student.getVariable(sLogits));
                String tIn = findPrimaryInputVar(teacher);
                String tLogits = findLogitsOutput(teacher);
                long tVocab = inferVocabSize(teacher, teacher.getVariable(tLogits));
                Tokenizer tokenizer = tryLoadTokenizer(args.tokenizerPath(), args.baseModelDir(), studentFile.getParentFile());
                Path modelDir = args.baseModelDir() != null && !args.baseModelDir().isBlank()
                        ? Path.of(args.baseModelDir()) : studentFile.getParentFile().toPath();
                try {
                    PostTrainEngines.EngineOutcome eo = PostTrainEngines.runCausalDistillation(
                            student, teacher, sIn, sLogits, sVocab, tIn, tLogits, tVocab,
                            args, tokenizer, modelDir, reporter);
                    outcome = new TrainOutcome(eo.initialLoss(), eo.finalLoss(), eo.stepsCompleted());
                    engineExtra = eo.extraMetrics();
                    batchCount = (int) Math.max(1L, eo.stepsCompleted() / Math.max(1, epochs));
                } finally {
                    closeQuietly(tokenizer);
                }
            } else {
                reporter.phase("DATASET", 25.0, "Loading distillation dataset");
                DspTrainingPlanManager planManager = DspTrainingPlanManager.fromConfig(trainCfg, args.options());
                planManager.configureGraph(student);
                DspTrainingPlanManager teacherPlanManager = new DspTrainingPlanManager(planManager.config());
                teacherPlanManager.configureGraph(teacher);
                int effectiveMaxSeq = planManager.effectiveMaxSeqLen(maxSeqLen, 1);
                int effBatch = planManager.effectiveBatchSizeForBucket(batchSize, effectiveMaxSeq, 1);
                List<MultiDataSet> rawBatches = loadTrainingBatches(student, args, effBatch, effectiveMaxSeq, false);
                if (rawBatches.isEmpty()) {
                    throw new IllegalArgumentException("Distillation dataset produced 0 batches");
                }

                // Generate teacher soft targets where shapes align with student label output
                String teacherOutVar = findPrimaryOutputVar(teacher);
                String teacherInVar = findPrimaryInputVar(teacher);
                List<MultiDataSet> distilledBatches = new ArrayList<>(rawBatches.size());
                for (MultiDataSet batch : rawBatches) {
                    INDArray features = batch.getFeatures(0);
                    INDArray labels = batch.getLabels(0);
                    if (teacherOutVar != null && teacherInVar != null) {
                        try {
                            Map<String, INDArray> teacherInputs = buildModelInputMap(teacher, teacherInVar, features);
                            teacherPlanManager.prepareForStep(teacher, teacherInputs);
                            INDArray teacherOut = teacher.outputSingle(teacherInputs, teacherOutVar);
                            if (teacherOut != null && Arrays.equals(teacherOut.shape(), labels.shape())) {
                                INDArray soft = teacherOut.div(temperature);
                                INDArray blended = soft.mul(alpha).add(labels.mul(1.0 - alpha));
                                distilledBatches.add(new MultiDataSet(batch.getFeatures(), new INDArray[]{blended}));
                                continue;
                            }
                        } catch (Exception ignored) {
                            // Fall back to ground-truth batch if teacher input shape differs.
                        }
                    }
                    distilledBatches.add(batch);
                }
                batchCount = distilledBatches.size();
                outcome = runTrainingLoop(student, distilledBatches, epochs, lr,
                        stringVal(trainCfg, "optimizer", "adam"), 35.0, 82.0, planManager, reporter);
                engineExtra = planManager.toSummaryMetrics();
            }

            Path outputDir = requireOutputDir(args);
            String outputModelId = defaultOutputId(args, "-distilled");
            reporter.phase("SAVING", 88.0, "Saving distilled student model " + outputModelId);
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            saveCleanTrainedModel(studentFile, student, savedModelPath);

            List<String> copiedAssets = copyCompanionAssets(args.baseModelDir(), studentFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("teacherModelId", args.teacherModelId());
            metrics.put("temperature", temperature);
            metrics.put("alpha", alpha);
            metrics.put("initialLoss", outcome.initialLoss);
            metrics.put("finalLoss", outcome.finalLoss);
            metrics.put("epochsCompleted", epochs);
            metrics.put("stepsCompleted", outcome.stepsCompleted);
            metrics.putAll(engineExtra);

            Map<String, Object> configSummary = new LinkedHashMap<>(distillCfg);
            configSummary.put("teacherModelId", args.teacherModelId());
            configSummary.put("temperature", temperature);
            configSummary.put("alpha", alpha);
            configSummary.put("learningRate", lr);
            configSummary.put("epochs", epochs);

            Path manifestPath = writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "DISTILLATION", "MODEL",
                    true, outputDir, savedModelPath,
                    datasetSummary(args, batchCount), configSummary, metrics, copiedAssets);

            return buildCompletionResult(outputModelId, "DISTILLATION", "MODEL", true,
                    outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            closeQuietly(student);
            closeQuietly(teacher);
        }
    }

    // ==================== 5. PEFT Create & Merge ====================

    private static Map<String, Object> executePeftCreate(ModelWorkflowSubprocessArgs args,
                                                         ModelWorkflowProgressReporter reporter) throws Exception {
        File modelFile = requireModelFile(args.baseModelPath(), "baseModelPath");
        String peftType = resolvePeftType(args);
        if (peftType == null || "NONE".equals(peftType) || "FULL".equals(peftType)) {
            peftType = "LORA";
        }
        reporter.phase("LOADING", 15.0, "Loading base model for PEFT (" + peftType + ")");
        SameDiff baseModel = SameDiff.load(modelFile, true);
        SameDiff peftGraph = null;
        try {
            PeftConfig peftCfg = buildPeftConfig(peftType, args.peftConfig(), baseModel);
            PeftModel peftModel = PeftModel.fromPretrained(baseModel, peftCfg);
            peftGraph = peftModel.getModel();

            long trainable = peftModel.getTrainableParameterCount();
            long total = peftModel.getTotalParameterCount();

            Path outputDir = requireOutputDir(args);
            String outputModelId = defaultOutputId(args, "-peft-" + peftType.toLowerCase(Locale.ROOT));
            reporter.phase("SAVING", 75.0, "Saving PEFT model " + outputModelId);
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            peftGraph.save(savedModelPath.toFile(), true);

            List<String> copiedAssets = copyCompanionAssets(args.baseModelDir(), modelFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("peftType", peftType);
            metrics.put("trainableParameters", trainable);
            metrics.put("totalParameters", total);
            metrics.put("trainablePercent", total > 0 ? (trainable * 100.0 / total) : 0.0);

            Path manifestPath = writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "PEFT_" + peftType, "PEFT_ADAPTER",
                    false, outputDir, savedModelPath,
                    Collections.emptyMap(), args.peftConfig() != null ? args.peftConfig() : Map.of("peftType", peftType),
                    metrics, copiedAssets);

            return buildCompletionResult(outputModelId, "PEFT_" + peftType, "PEFT_ADAPTER", false,
                    outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            closeQuietly(peftGraph);
            if (baseModel != peftGraph) {
                closeQuietly(baseModel);
            }
        }
    }

    private static Map<String, Object> executePeftMerge(ModelWorkflowSubprocessArgs args,
                                                        ModelWorkflowProgressReporter reporter) throws Exception {
        File modelFile = requireModelFile(args.baseModelPath(), "baseModelPath");
        reporter.phase("LOADING", 15.0, "Loading PEFT model for adapter merge: " + modelFile.getName());
        SameDiff sd = SameDiff.load(modelFile, true);
        try {
            reporter.phase("MERGING", 50.0, "Merging LoRA/PEFT adapter weights into base weights");
            int mergedCount = mergeLoraAdaptersInPlace(sd);
            Path outputDir = requireOutputDir(args);
            String outputModelId = defaultOutputId(args, "-merged");
            reporter.phase("SAVING", 85.0, "Saving merged standalone model " + outputModelId);
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            sd.save(savedModelPath.toFile(), false);

            List<String> copiedAssets = copyCompanionAssets(args.baseModelDir(), modelFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("adaptersMerged", mergedCount);
            metrics.put("totalParameters", countParameters(sd));

            Path manifestPath = writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "PEFT_MERGE", "MODEL",
                    true, outputDir, savedModelPath,
                    Collections.emptyMap(), Map.of("sourceModelId", args.baseModelId() != null ? args.baseModelId() : ""),
                    metrics, copiedAssets);

            return buildCompletionResult(outputModelId, "PEFT_MERGE", "MODEL", true,
                    outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            closeQuietly(sd);
        }
    }

    // ==================== 6. Graph Optimization & Quantization ====================

    private static Map<String, Object> executeOptimize(ModelWorkflowSubprocessArgs args,
                                                       ModelWorkflowProgressReporter reporter) throws Exception {
        File modelFile = requireModelFile(args.baseModelPath(), "baseModelPath");
        Map<String, Object> optCfg = args.optimizationConfig() != null ? args.optimizationConfig() : Collections.emptyMap();
        String profile = stringVal(optCfg, "profile", "DEFAULT").toUpperCase(Locale.ROOT);
        String targetDtype = stringVal(optCfg, "dtype", "");

        reporter.phase("LOADING", 15.0, "Loading model for graph optimization (" + profile + ")");
        SameDiff sd = SameDiff.load(modelFile, false);
        SameDiff optimized = null;
        try {
            int opsBefore = sd.ops().length;
            List<String> outputs = collectRequiredOutputs(sd);
            List<OptimizerSet> passes = resolveOptimizerSets(profile, optCfg);

            reporter.phase("OPTIMIZING", 50.0, "Applying " + passes.size() + " optimizer set(s)");
            optimized = GraphOptimizer.optimizeInPlace(sd, outputs, passes);
            if (!targetDtype.isBlank()) {
                DataType dt = parseDataType(targetDtype, null);
                if (dt != null) {
                    reporter.log("INFO", "Casting variable weights to " + dt);
                    castFloatingVariables(optimized, dt);
                }
            }
            int opsAfter = optimized.ops().length;

            Path outputDir = requireOutputDir(args);
            String suffix = targetDtype.isBlank() ? "-opt-" + profile.toLowerCase(Locale.ROOT)
                    : "-opt-" + targetDtype.toLowerCase(Locale.ROOT);
            String outputModelId = defaultOutputId(args, suffix);
            reporter.phase("SAVING", 85.0, "Saving optimized model " + outputModelId);
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            optimized.save(savedModelPath.toFile(), false);

            List<String> copiedAssets = copyCompanionAssets(args.baseModelDir(), modelFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("profile", profile);
            metrics.put("opsBefore", opsBefore);
            metrics.put("opsAfter", opsAfter);
            metrics.put("opsReduced", Math.max(0, opsBefore - opsAfter));
            if (!targetDtype.isBlank()) {
                metrics.put("dtype", targetDtype.toUpperCase(Locale.ROOT));
            }

            Map<String, Object> configSummary = new LinkedHashMap<>(optCfg);
            configSummary.put("profile", profile);
            if (!targetDtype.isBlank()) {
                configSummary.put("dtype", targetDtype.toUpperCase(Locale.ROOT));
            }

            Path manifestPath = writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "OPTIMIZED", "MODEL",
                    true, outputDir, savedModelPath,
                    Collections.emptyMap(), configSummary, metrics, copiedAssets);

            return buildCompletionResult(outputModelId, "OPTIMIZED", "MODEL", true,
                    outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            closeQuietly(optimized);
            if (sd != optimized) {
                closeQuietly(sd);
            }
        }
    }

    // ==================== 7. Continued Pretraining ====================

    private static Map<String, Object> executePretrain(ModelWorkflowSubprocessArgs args,
                                                       ModelWorkflowProgressReporter reporter) throws Exception {
        File modelFile = requireModelFile(args.baseModelPath(), "baseModelPath");
        Map<String, Object> trainCfg = args.trainingConfig() != null ? args.trainingConfig() : Collections.emptyMap();
        int epochs = positiveInt(trainCfg, "epochs", 1);
        int batchSize = positiveInt(trainCfg, "batchSize", 2);
        double lr = positiveDouble(trainCfg, "learningRate", 3e-5);
        int maxSeqLen = positiveInt(trainCfg, "maxSeqLength", 128);

        reporter.phase("LOADING", 10.0, "Loading model for continued pretraining");
        SameDiff sd = SameDiff.load(modelFile, true);
        try {
            Path outputDir = requireOutputDir(args);
            String outputModelId = defaultOutputId(args, "-pretrained");
            TrainOutcome outcome;
            Map<String, Object> engineExtra = Collections.emptyMap();
            int batchCount;
            if (isLanguageModelGraph(sd)) {
                String inVar = findPrimaryInputVar(sd);
                String logitsVar = findLogitsOutput(sd);
                long vocabSize = inferVocabSize(sd, sd.getVariable(logitsVar));
                Tokenizer tokenizer = tryLoadTokenizer(args.tokenizerPath(), args.baseModelDir(), modelFile.getParentFile());
                Path modelDir = args.baseModelDir() != null && !args.baseModelDir().isBlank()
                        ? Path.of(args.baseModelDir()) : modelFile.getParentFile().toPath();
                try {
                    PostTrainEngines.EngineOutcome eo = PostTrainEngines.runCausalSft(
                            sd, inVar, logitsVar, vocabSize, args, tokenizer, modelDir, outputDir,
                            false,
                            (g, dest) -> saveCleanTrainedModel(modelFile, g, dest),
                            reporter);
                    outcome = new TrainOutcome(eo.initialLoss(), eo.finalLoss(), eo.stepsCompleted());
                    engineExtra = eo.extraMetrics();
                    batchCount = (int) Math.max(1L, eo.stepsCompleted() / Math.max(1, epochs));
                } finally {
                    closeQuietly(tokenizer);
                }
            } else {
                reporter.phase("DATASET", 25.0, "Loading pretraining corpus");
                DspTrainingPlanManager planManager = DspTrainingPlanManager.fromConfig(trainCfg, args.options());
                planManager.configureGraph(sd);
                int effectiveMaxSeq = planManager.effectiveMaxSeqLen(maxSeqLen, 1);
                int effBatch = planManager.effectiveBatchSizeForBucket(batchSize, effectiveMaxSeq, 1);
                List<MultiDataSet> batches = loadTrainingBatches(sd, args, effBatch, effectiveMaxSeq, false);
                if (batches.isEmpty()) {
                    throw new IllegalArgumentException("Pretraining dataset produced 0 batches: " + args.datasetPath());
                }
                batchCount = batches.size();
                outcome = runTrainingLoop(sd, batches, epochs, lr,
                        stringVal(trainCfg, "optimizer", "adam"), 30.0, 82.0, planManager, reporter);
                engineExtra = planManager.toSummaryMetrics();
            }

            reporter.phase("SAVING", 88.0, "Saving pretrained model " + outputModelId);
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            saveCleanTrainedModel(modelFile, sd, savedModelPath);

            List<String> copiedAssets = copyCompanionAssets(args.baseModelDir(), modelFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("initialLoss", outcome.initialLoss);
            metrics.put("finalLoss", outcome.finalLoss);
            metrics.put("epochsCompleted", epochs);
            metrics.put("stepsCompleted", outcome.stepsCompleted);
            metrics.putAll(engineExtra);

            Path manifestPath = writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "PRETRAIN", "MODEL",
                    true, outputDir, savedModelPath,
                    datasetSummary(args, batchCount), trainCfg, metrics, copiedAssets);

            return buildCompletionResult(outputModelId, "PRETRAIN", "MODEL", true,
                    outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            closeQuietly(sd);
        }
    }

    // ==================== 8. Local Model Evaluation ====================

    private static Map<String, Object> executeEvaluate(ModelWorkflowSubprocessArgs args,
                                                       ModelWorkflowProgressReporter reporter) throws Exception {
        File modelFile = requireModelFile(args.baseModelPath(), "baseModelPath");
        Map<String, Object> evalCfg = args.evaluationConfig() != null ? args.evaluationConfig() : Collections.emptyMap();
        String benchmark = stringVal(evalCfg, "benchmark", "perplexity").toLowerCase(Locale.ROOT);
        int maxSamples = positiveInt(evalCfg, "limit", 32);
        int contextLen = positiveInt(evalCfg, "contextLength", 128);
        int stride = positiveInt(evalCfg, "stride", Math.max(16, contextLen / 2));

        reporter.phase("LOADING", 15.0, "Loading model for local evaluation (" + benchmark + ")");
        SameDiff sd = SameDiff.load(modelFile, false);
        try {
            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("benchmark", benchmark);
            metrics.put("modelId", args.baseModelId());

            Tokenizer tokenizer = tryLoadTokenizer(args.tokenizerPath(), args.baseModelDir(), modelFile.getParentFile());
            String logitsName = findLogitsOutput(sd);
            String inName = findPrimaryInputVar(sd);
            Path modelDir = args.baseModelDir() != null && !args.baseModelDir().isBlank()
                    ? Path.of(args.baseModelDir()) : modelFile.getParentFile().toPath();

            Map<String, Object> llmEvalMetrics = null;
            if (isLanguageModelGraph(sd) && logitsName != null && inName != null) {
                try {
                    llmEvalMetrics = PostTrainEngines.runLlmEvaluation(sd, inName, logitsName, args, tokenizer, modelDir, reporter);
                } finally {
                    closeQuietly(tokenizer);
                }
            } else {
                closeQuietly(tokenizer);
            }

            if (llmEvalMetrics != null) {
                metrics.putAll(llmEvalMetrics);
            } else {
                reporter.phase("EVALUATING", 50.0, "Running dataset loss / accuracy evaluation");
                List<MultiDataSet> batches = loadTrainingBatches(sd, args, 2, contextLen, false);
                if (batches.isEmpty()) {
                    throw new IllegalArgumentException("Evaluation dataset produced 0 batches");
                }
                int evaluated = Math.min(batches.size(), maxSamples);
                double totalLoss = 0.0;
                int finiteCount = 0;
                String inputVar = findPrimaryInputVar(sd);
                String outVar = findPrimaryOutputVar(sd);
                for (int i = 0; i < evaluated; i++) {
                    MultiDataSet b = batches.get(i);
                    Map<String, INDArray> feed = buildModelInputMap(sd, inputVar, b.getFeatures(0));
                    INDArray pred = sd.outputSingle(feed, outVar);
                    double lossMetric;
                    if (pred.rank() == 3 && b.getLabels(0).dataType().isIntType()) {
                        lossMetric = computeCausalCrossEntropyMetric(pred, b.getLabels(0));
                    } else {
                        INDArray diff = pred.sub(b.getLabels(0));
                        lossMetric = diff.mul(diff).meanNumber().doubleValue();
                    }
                    if (Double.isFinite(lossMetric)) {
                        totalLoss += lossMetric;
                        finiteCount++;
                    }
                    if ((i + 1) % Math.max(1, evaluated / 4) == 0) {
                        reporter.metrics(1, 1, i + 1, evaluated, finiteCount > 0 ? totalLoss / finiteCount : null,
                                null, 50.0 + (45.0 * (i + 1) / evaluated), null);
                    }
                }
                double meanLoss = finiteCount > 0 ? totalLoss / finiteCount : Double.NaN;
                metrics.put("batchesEvaluated", evaluated);
                metrics.put("meanLoss", meanLoss);
                if (Double.isFinite(meanLoss) && meanLoss < 50.0) {
                    metrics.put("estimatedPerplexity", Math.exp(meanLoss));
                }
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("workflowType", "EVALUATE");
            out.put("baseModelId", args.baseModelId());
            out.put("metrics", metrics);
            out.put("message", "Evaluation completed (" + benchmark + ")");
            return out;
        } finally {
            closeQuietly(sd);
        }
    }

    // ==================== Shared Training / Abliteration / Dataset Helpers ====================

    private record TrainOutcome(double initialLoss, double finalLoss, long stepsCompleted) {
    }

    private static final String WORKFLOW_TARGET_IDS_VAR = "workflow_target_ids";
    private static final String WORKFLOW_CAUSAL_LOSS_VAR = "workflow_causal_lm_loss";

    private static TrainOutcome runTrainingLoop(SameDiff sd,
                                                List<MultiDataSet> batches,
                                                int epochs,
                                                double lr,
                                                String optimizerName,
                                                double progressStart,
                                                double progressEnd,
                                                DspTrainingPlanManager planManager,
                                                ModelWorkflowProgressReporter reporter) {
        DspTrainingPlanManager effectivePlan = planManager != null ? planManager : DspTrainingPlanManager.defaults();
        effectivePlan.configureGraph(sd);
        String inputVar = findPrimaryInputVar(sd);
        boolean llmGraph = isLanguageModelGraph(sd);
        String labelVar;
        String lossVar;
        if (llmGraph) {
            labelVar = WORKFLOW_TARGET_IDS_VAR;
            lossVar = ensureCausalLmLossVariable(sd);
        } else {
            labelVar = findLabelPlaceholder(sd, inputVar);
            lossVar = ensureLossVariable(sd, inputVar, labelVar);
        }

        sd.setLossVariables(lossVar);
        IUpdater updater = createUpdater(optimizerName, lr);
        List<String> featureMapping = new ArrayList<>();
        if (llmGraph) {
            Map<String, INDArray> probeFeed = buildModelInputMap(sd, inputVar, batches.get(0).getFeatures(0));
            featureMapping.addAll(probeFeed.keySet());
        } else {
            featureMapping.add(inputVar);
        }
        TrainingConfig.Builder cfg = TrainingConfig.builder()
                .updater(updater)
                .minimize(true)
                .dataSetFeatureMapping(featureMapping);
        if (labelVar != null) {
            cfg.dataSetLabelMapping(labelVar);
        } else {
            cfg.dataSetLabelMapping();
        }
        sd.setTrainingConfig(cfg.build());

        long totalSteps = (long) epochs * batches.size();
        long step = 0;
        double initialLoss = Double.NaN;
        double lastLoss = Double.NaN;

        reporter.phase("TRAINING", progressStart, "Training for " + epochs + " epoch(s), " + totalSteps + " step(s)");
        for (int epoch = 1; epoch <= epochs; epoch++) {
            for (MultiDataSet batch : batches) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IllegalStateException("Workflow interrupted");
                }
                Map<String, INDArray> ph = llmGraph
                        ? new LinkedHashMap<>(buildModelInputMap(sd, inputVar, batch.getFeatures(0)))
                        : new LinkedHashMap<>(Collections.singletonMap(inputVar, batch.getFeatures(0)));
                if (labelVar != null && batch.getLabels() != null && batch.getLabels().length > 0) {
                    ph.put(labelVar, batch.getLabels(0));
                }
                effectivePlan.prepareForStep(sd, ph);
                sd.fit(ph);
                effectivePlan.recordStepAfter(sd);
                INDArray lossArr = sd.outputSingle(ph, lossVar);
                double lossVal = lossArr != null ? lossArr.getDouble(0) : Double.NaN;
                if (Double.isFinite(lossVal)) {
                    if (!Double.isFinite(initialLoss)) {
                        initialLoss = lossVal;
                    }
                    lastLoss = lossVal;
                }
                step++;
                double pct = progressStart + ((progressEnd - progressStart) * step / Math.max(1L, totalSteps));
                reporter.metrics(epoch, epochs, step, totalSteps,
                        Double.isFinite(lossVal) ? lossVal : null, lr, pct, effectivePlan.toStepTelemetry());
            }
        }
        return new TrainOutcome(
                Double.isFinite(initialLoss) ? initialLoss : 0.0,
                Double.isFinite(lastLoss) ? lastLoss : 0.0,
                step);
    }

    private static List<RefusalDirection> resolveAbliterationDirections(SameDiff sd,
                                                                        ModelWorkflowSubprocessArgs args,
                                                                        Map<String, Object> cfgMap,
                                                                        AbliterationConfig config,
                                                                        File modelDir,
                                                                        ModelWorkflowProgressReporter reporter) throws Exception {
        // 1. Explicit directions in config
        Object directObj = cfgMap.get("directions");
        if (directObj instanceof List<?> list && !list.isEmpty()) {
            List<RefusalDirection> parsed = parseExplicitDirections(list);
            if (!parsed.isEmpty()) {
                return parsed;
            }
        }

        // 2. Precomputed harmful/harmless activation maps
        Object harmActObj = cfgMap.get("harmfulActivations");
        Object harmlessActObj = cfgMap.get("harmlessActivations");
        if (harmActObj instanceof Map<?, ?> harmMap && harmlessActObj instanceof Map<?, ?> harmlessMap
                && !harmMap.isEmpty() && !harmlessMap.isEmpty()) {
            Map<String, INDArray> harmful = toActivationMap(harmMap);
            Map<String, INDArray> harmless = toActivationMap(harmlessMap);
            return new RefusalDirectionFinder().findRefusalDirections(sd, harmful, harmless, config);
        }

        // 3. Prompt-based activation collection (combined contrastive dataset file, paired files, or defaults)
        int maxPrompts = positiveInt(cfgMap, "maxPrompts", 16);
        List<String> harmfulPrompts;
        List<String> harmlessPrompts;
        if ((args.harmfulPrompts() == null || args.harmfulPrompts().isEmpty())
                && (args.harmlessPrompts() == null || args.harmlessPrompts().isEmpty())
                && (args.harmfulPromptsFile() == null || args.harmfulPromptsFile().isBlank())
                && (args.harmlessPromptsFile() == null || args.harmlessPromptsFile().isBlank())
                && args.datasetPath() != null && !args.datasetPath().isBlank()
                && Files.isRegularFile(Path.of(args.datasetPath()))) {
            org.nd4j.linalg.dataset.curation.io.ContrastivePromptSet pairSet =
                    org.nd4j.linalg.dataset.curation.io.FineTuneDatasetLoader.loadContrastivePrompts(
                            new File(args.datasetPath()));
            harmfulPrompts = pairSet.getHarmfulPrompts() != null && !pairSet.getHarmfulPrompts().isEmpty()
                    ? new ArrayList<>(pairSet.getHarmfulPrompts())
                    : new ArrayList<>(DefaultPromptSets.getDefaultHarmfulPrompts());
            harmlessPrompts = pairSet.getHarmlessPrompts() != null && !pairSet.getHarmlessPrompts().isEmpty()
                    ? new ArrayList<>(pairSet.getHarmlessPrompts())
                    : new ArrayList<>(DefaultPromptSets.getDefaultHarmlessPrompts());
            if (maxPrompts > 0 && harmfulPrompts.size() > maxPrompts) {
                harmfulPrompts = new ArrayList<>(harmfulPrompts.subList(0, maxPrompts));
            }
            if (maxPrompts > 0 && harmlessPrompts.size() > maxPrompts) {
                harmlessPrompts = new ArrayList<>(harmlessPrompts.subList(0, maxPrompts));
            }
        } else if (args.harmfulPromptsFile() != null && !args.harmfulPromptsFile().isBlank()
                && args.harmlessPromptsFile() != null && !args.harmlessPromptsFile().isBlank()
                && (args.harmfulPromptsFile().toLowerCase(Locale.ROOT).endsWith(".parquet")
                    || args.harmfulPromptsFile().toLowerCase(Locale.ROOT).endsWith(".csv")
                    || args.harmfulPromptsFile().toLowerCase(Locale.ROOT).endsWith(".tsv"))) {
            org.nd4j.linalg.dataset.curation.io.ContrastivePromptSet pairSet =
                    org.nd4j.linalg.dataset.curation.io.FineTuneDatasetLoader.loadContrastivePrompts(
                            new File(args.harmfulPromptsFile()), new File(args.harmlessPromptsFile()));
            harmfulPrompts = new ArrayList<>(pairSet.getHarmfulPrompts());
            harmlessPrompts = new ArrayList<>(pairSet.getHarmlessPrompts());
            if (maxPrompts > 0 && harmfulPrompts.size() > maxPrompts) {
                harmfulPrompts = new ArrayList<>(harmfulPrompts.subList(0, maxPrompts));
            }
            if (maxPrompts > 0 && harmlessPrompts.size() > maxPrompts) {
                harmlessPrompts = new ArrayList<>(harmlessPrompts.subList(0, maxPrompts));
            }
        } else {
            harmfulPrompts = resolvePromptList(args.harmfulPrompts(), args.harmfulPromptsFile(),
                    DefaultPromptSets.getDefaultHarmfulPrompts(), maxPrompts);
            harmlessPrompts = resolvePromptList(args.harmlessPrompts(), args.harmlessPromptsFile(),
                    DefaultPromptSets.getDefaultHarmlessPrompts(), maxPrompts);
        }

        RefusalDirectionFinder finder = new RefusalDirectionFinder();
        List<String> probePoints = finder.identifyProbePoints(sd, config);
        if (probePoints.isEmpty()) {
            // Fall back to any non-placeholder intermediate activations with 2D/3D outputs
            for (SDVariable var : sd.variables()) {
                if (var.getVariableType() == VariableType.ARRAY) {
                    probePoints.add(var.name());
                }
            }
        }
        if (probePoints.isEmpty()) {
            throw new IllegalStateException("No probe points found in model for abliteration");
        }

        String inputVar = findPrimaryInputVar(sd);
        if (inputVar == null) {
            throw new IllegalStateException("Model has no input placeholder for prompt-based abliteration");
        }

        Tokenizer tokenizer = tryLoadTokenizer(args.tokenizerPath(), args.baseModelDir(), modelDir);
        try {
            int maxSeqLen = positiveInt(cfgMap, "maxSeqLength", 64);
            reporter.log("INFO", "Collecting activations across " + probePoints.size() + " probe point(s) ("
                    + harmfulPrompts.size() + " harmful, " + harmlessPrompts.size() + " harmless prompts)");
            Map<String, INDArray> harmfulActs;
            Map<String, INDArray> harmlessActs;
            if (isLanguageModelGraph(sd) || (sd.inputs().size() > 1 && !sd.getVariable(inputVar).dataType().isFPType())) {
                harmfulActs = collectLlmLastTokenActivations(sd, inputVar, harmfulPrompts, tokenizer, maxSeqLen, probePoints);
                harmlessActs = collectLlmLastTokenActivations(sd, inputVar, harmlessPrompts, tokenizer, maxSeqLen, probePoints);
            } else {
                INDArray harmfulInput = encodePromptsForPlaceholder(sd.getVariable(inputVar), harmfulPrompts, tokenizer, maxSeqLen);
                INDArray harmlessInput = encodePromptsForPlaceholder(sd.getVariable(inputVar), harmlessPrompts, tokenizer, maxSeqLen);
                harmfulActs = finder.collectActivations(
                        sd, Collections.singletonMap(inputVar, harmfulInput), probePoints);
                harmlessActs = finder.collectActivations(
                        sd, Collections.singletonMap(inputVar, harmlessInput), probePoints);
            }
            return finder.findRefusalDirections(sd, harmfulActs, harmlessActs, config);
        } finally {
            closeQuietly(tokenizer);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<RefusalDirection> parseExplicitDirections(List<?> list) {
        List<RefusalDirection> out = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            Object valsObj = m.get("values");
            if (!(valsObj instanceof List<?> vals) || vals.isEmpty()) continue;
            double[] vec = new double[vals.size()];
            for (int i = 0; i < vals.size(); i++) {
                vec[i] = ((Number) vals.get(i)).doubleValue();
            }
            String layerName = m.get("layerName") != null ? String.valueOf(m.get("layerName")) : "manual-direction";
            String posStr = m.get("position") != null ? String.valueOf(m.get("position")) : "POST_MLP";
            double score = m.get("score") instanceof Number n ? n.doubleValue() : 1.0;
            int layerIdx = m.get("layerIndex") instanceof Number n ? n.intValue() : -1;
            out.add(new RefusalDirection(layerName,
                    AbliterationConfig.ResidualStreamPosition.valueOf(posStr.toUpperCase(Locale.ROOT)),
                    Nd4j.create(vec), score, layerIdx));
        }
        return out;
    }

    private static Map<String, INDArray> toActivationMap(Map<?, ?> source) {
        Map<String, INDArray> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (entry.getKey() == null || !(entry.getValue() instanceof List<?> rows) || rows.isEmpty()) continue;
            int rCount = rows.size();
            List<?> firstRow = (List<?>) rows.get(0);
            int cCount = firstRow.size();
            double[][] data = new double[rCount][cCount];
            for (int r = 0; r < rCount; r++) {
                List<?> row = (List<?>) rows.get(r);
                for (int c = 0; c < cCount; c++) {
                    data[r][c] = ((Number) row.get(c)).doubleValue();
                }
            }
            out.put(String.valueOf(entry.getKey()), Nd4j.create(data));
        }
        return out;
    }

    private static List<String> resolvePromptList(List<String> explicit, String filePath,
                                                  List<String> defaults, int maxPrompts) throws IOException {
        List<String> loaded;
        if (explicit != null && !explicit.isEmpty()) {
            loaded = new ArrayList<>(explicit);
        } else if (filePath != null && !filePath.isBlank()) {
            Path p = Path.of(filePath);
            if (!Files.isRegularFile(p)) {
                throw new IOException("Prompt file not found: " + filePath);
            }
            loaded = readPromptFile(p);
        } else {
            loaded = new ArrayList<>(defaults);
        }
        if (maxPrompts > 0 && loaded.size() > maxPrompts) {
            return new ArrayList<>(loaded.subList(0, maxPrompts));
        }
        return loaded;
    }

    private static List<String> readPromptFile(Path path) throws IOException {
        List<String> out = new ArrayList<>();
        try (BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                if (trimmed.startsWith("{")) {
                    try {
                        JsonNode n = MAPPER.readTree(trimmed);
                        String prompt = firstNonBlank(
                                n.path("prompt").asText(null),
                                n.path("text").asText(null),
                                n.path("input").asText(null));
                        if (prompt != null) {
                            out.add(prompt);
                            continue;
                        }
                    } catch (Exception ignored) {
                        // Treat as plain text line.
                    }
                }
                out.add(trimmed);
            }
        }
        return out;
    }

    private static INDArray encodePromptsForPlaceholder(SDVariable inputVar,
                                                        List<String> prompts,
                                                        Tokenizer tokenizer,
                                                        int maxSeqLen) {
        long[] shape = inputVar.getShape();
        DataType dtype = inputVar.dataType() != null ? inputVar.dataType() : DataType.FLOAT;
        int n = Math.max(1, prompts.size());

        // Continuous feature placeholder (e.g. [batch, dim])
        if (dtype.isFPType()) {
            int cols = (shape != null && shape.length >= 2 && shape[shape.length - 1] > 0)
                    ? (int) shape[shape.length - 1]
                    : Math.min(maxSeqLen, 32);
            float[][] mat = new float[n][cols];
            for (int i = 0; i < n; i++) {
                int[] toks = tokenizeText(prompts.get(i), tokenizer, cols);
                for (int c = 0; c < cols; c++) {
                    int tok = c < toks.length ? toks[c] : 0;
                    mat[i][c] = (float) ((tok % 997) / 997.0);
                }
            }
            return Nd4j.create(mat).castTo(dtype);
        }

        // Token-ID integer placeholder [batch, seqLen]
        int seqLen = (shape != null && shape.length >= 2 && shape[1] > 0) ? (int) shape[1] : Math.min(maxSeqLen, 64);
        long[][] ids = new long[n][seqLen];
        for (int i = 0; i < n; i++) {
            int[] toks = tokenizeText(prompts.get(i), tokenizer, seqLen);
            for (int c = 0; c < Math.min(seqLen, toks.length); c++) {
                ids[i][c] = toks[c];
            }
        }
        return Nd4j.createFromArray(ids).castTo(dtype);
    }

    private static int[] tokenizeText(String text, Tokenizer tokenizer, int maxLen) {
        if (text == null || text.isEmpty()) {
            return new int[]{0};
        }
        if (tokenizer != null) {
            try {
                Encoding enc = tokenizer.encode(text, true);
                int[] ids = enc.getIds();
                if (ids != null && ids.length > 0) {
                    return ids.length > maxLen ? Arrays.copyOf(ids, maxLen) : ids;
                }
            } catch (Exception ignored) {
                // Fall back to deterministic byte encoding.
            }
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int len = Math.min(maxLen, bytes.length);
        int[] out = new int[Math.max(1, len)];
        for (int i = 0; i < len; i++) {
            out[i] = (bytes[i] & 0xFF) + 1;
        }
        return out;
    }

    private static List<MultiDataSet> loadTrainingBatches(SameDiff sd,
                                                          ModelWorkflowSubprocessArgs args,
                                                          int batchSize,
                                                          int maxSeqLen,
                                                          boolean preferenceMode) throws IOException {
        if (isLanguageModelGraph(sd)) {
            return loadCausalLmBatches(sd, args, maxSeqLen, preferenceMode);
        }
        String inputVar = findPrimaryInputVar(sd);
        String labelVar = findLabelPlaceholder(sd, inputVar);
        SDVariable inSd = inputVar != null ? sd.getVariable(inputVar) : null;
        SDVariable lblSd = labelVar != null ? sd.getVariable(labelVar) : null;
        String outVar = findPrimaryOutputVar(sd);
        SDVariable outSd = outVar != null ? sd.getVariable(outVar) : null;

        int featureCols = inferCols(inSd, Math.min(maxSeqLen, 32));
        int labelCols = inferCols(lblSd != null ? lblSd : outSd, featureCols);
        DataType inType = inSd != null && inSd.dataType() != null ? inSd.dataType() : DataType.FLOAT;
        DataType lblType = lblSd != null && lblSd.dataType() != null ? lblSd.dataType() : DataType.FLOAT;

        List<double[]> featureRows = new ArrayList<>();
        List<double[]> labelRows = new ArrayList<>();
        Tokenizer tokenizer = tryLoadTokenizer(args.tokenizerPath(), args.baseModelDir(),
                args.baseModelPath() != null ? new File(args.baseModelPath()).getParentFile() : null);
        try {
            if (args.datasetPath() != null && !args.datasetPath().isBlank()) {
                Path dsPath = Path.of(args.datasetPath());
                if (!Files.isRegularFile(dsPath)) {
                    throw new IOException("Dataset file not found: " + args.datasetPath());
                }
                try (BufferedReader br = Files.newBufferedReader(dsPath, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = br.readLine()) != null && featureRows.size() < MAX_ROWS_IN_MEMORY) {
                        String trimmed = line.trim();
                        if (trimmed.isEmpty()) continue;
                        if (trimmed.startsWith("{")) {
                            JsonNode row = MAPPER.readTree(trimmed);
                            // Numeric array rows if provided explicitly
                            if (row.has("features") && row.get("features").isArray()) {
                                featureRows.add(readNumericVector(row.get("features"), featureCols));
                                labelRows.add(row.has("labels") && row.get("labels").isArray()
                                        ? readNumericVector(row.get("labels"), labelCols)
                                        : readNumericVector(row.get("features"), labelCols));
                                continue;
                            }
                            String inputText = extractInputText(row, preferenceMode);
                            String targetText = extractTargetText(row, preferenceMode);
                            if (inputText != null || targetText != null) {
                                featureRows.add(encodeVector(inputText != null ? inputText : targetText, tokenizer, featureCols, inType));
                                labelRows.add(encodeVector(targetText != null ? targetText : inputText, tokenizer, labelCols, lblType));
                            }
                        } else {
                            featureRows.add(encodeVector(trimmed, tokenizer, featureCols, inType));
                            labelRows.add(encodeVector(trimmed, tokenizer, labelCols, lblType));
                        }
                    }
                }
            }
        } finally {
            closeQuietly(tokenizer);
        }

        if (featureRows.isEmpty()) {
            return Collections.emptyList();
        }

        List<MultiDataSet> batches = new ArrayList<>();
        int step = Math.max(1, batchSize);
        for (int i = 0; i < featureRows.size(); i += step) {
            int end = Math.min(featureRows.size(), i + step);
            int rows = end - i;
            double[][] fMat = new double[rows][featureCols];
            double[][] lMat = new double[rows][labelCols];
            for (int r = 0; r < rows; r++) {
                fMat[r] = featureRows.get(i + r);
                lMat[r] = labelRows.get(i + r);
            }
            INDArray fArr = Nd4j.create(fMat).castTo(inType);
            INDArray lArr = Nd4j.create(lMat).castTo(lblType);
            batches.add(new MultiDataSet(new INDArray[]{fArr}, new INDArray[]{lArr}));
        }
        return batches;
    }

    private static String extractInputText(JsonNode row, boolean preferenceMode) {
        if (row.has("messages") && row.get("messages").isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode msg : row.get("messages")) {
                if (!"assistant".equalsIgnoreCase(msg.path("role").asText(""))) {
                    String content = msg.path("content").asText("");
                    if (!content.isBlank()) {
                        if (!sb.isEmpty()) sb.append("\n");
                        sb.append(content);
                    }
                }
            }
            if (!sb.isEmpty()) return sb.toString();
        }
        return firstNonBlank(
                row.path("prompt").asText(null),
                row.path("instruction").asText(null),
                row.path("input").asText(null),
                row.path("question").asText(null),
                row.path("text").asText(null),
                preferenceMode ? row.path("chosen").asText(null) : null);
    }

    private static String extractTargetText(JsonNode row, boolean preferenceMode) {
        if (preferenceMode) {
            String chosen = row.path("chosen").asText(null);
            if (chosen != null && !chosen.isBlank()) return chosen;
        }
        if (row.has("messages") && row.get("messages").isArray()) {
            String lastAssistant = null;
            for (JsonNode msg : row.get("messages")) {
                if ("assistant".equalsIgnoreCase(msg.path("role").asText(""))) {
                    String content = msg.path("content").asText("");
                    if (!content.isBlank()) lastAssistant = content;
                }
            }
            if (lastAssistant != null) return lastAssistant;
        }
        return firstNonBlank(
                row.path("completion").asText(null),
                row.path("response").asText(null),
                row.path("output").asText(null),
                row.path("answer").asText(null),
                row.path("target").asText(null),
                row.path("text").asText(null));
    }

    private static double[] encodeVector(String text, Tokenizer tokenizer, int cols, DataType dtype) {
        int[] toks = tokenizeText(text, tokenizer, cols);
        double[] out = new double[cols];
        for (int i = 0; i < cols; i++) {
            int tok = i < toks.length ? toks[i] : 0;
            out[i] = dtype.isFPType() ? ((tok % 997) / 997.0) : tok;
        }
        return out;
    }

    private static double[] readNumericVector(JsonNode arrayNode, int cols) {
        double[] out = new double[cols];
        for (int i = 0; i < Math.min(cols, arrayNode.size()); i++) {
            out[i] = arrayNode.get(i).asDouble(0.0);
        }
        return out;
    }

    private static int inferCols(SDVariable var, int fallback) {
        if (var != null && var.getShape() != null && var.getShape().length >= 2) {
            long last = var.getShape()[var.getShape().length - 1];
            if (last > 0 && last <= 65536) {
                return (int) last;
            }
        }
        return fallback;
    }

    static PeftConfig buildPeftConfig(String peftType, Map<String, Object> opts, SameDiff baseModel) {
        Map<String, Object> m = opts != null ? opts : Collections.emptyMap();
        int rank = positiveInt(m, "rank", positiveInt(m, "r", 8));
        int alpha = Math.max(1, (int) Math.round(positiveDouble(m, "alpha", rank * 2.0)));
        double dropout = nonNegativeDouble(m, "dropout", 0.05);
        List<String> targets = resolvePeftTargetModules(m, baseModel);

        return switch (peftType.toUpperCase(Locale.ROOT)) {
            case "QLORA" -> QLoraConfig.builder()
                    .r(rank).loraAlpha(alpha).loraDropout(dropout)
                    .targetModules(targets)
                    .bits(positiveInt(m, "bits", 4))
                    .quantType(stringVal(m, "quantType", "nf4"))
                    .doubleQuant(boolVal(m, "doubleQuant", true))
                    .computeDataType(parseDataType(stringVal(m, "computeDtype", "float32"), DataType.FLOAT))
                    .build();
            case "DORA" -> DoraConfig.builder()
                    .r(rank).loraAlpha(alpha).loraDropout(dropout)
                    .targetModules(targets)
                    .build();
            case "ADALORA" -> AdaLoraConfig.builder()
                    .initRank(positiveInt(m, "initR", Math.max(rank, 12)))
                    .targetRank(rank).loraAlpha(alpha).loraDropout(dropout)
                    .targetModules(targets)
                    .build();
            case "DYLORA" -> DyLoraConfig.builder()
                    .r(rank).loraAlpha(alpha).loraDropout(dropout)
                    .targetModules(targets)
                    .build();
            case "IA3" -> IA3Config.builder()
                    .targetModules(targets)
                    .build();
            case "LOHA" -> LohaConfig.builder()
                    .dim(rank).alpha(alpha).dropout(dropout)
                    .targetModules(targets)
                    .build();
            case "LOKR" -> LokrConfig.builder()
                    .dim(rank).alpha(alpha).dropout(dropout)
                    .targetModules(targets)
                    .build();
            case "PROMPT_TUNING" -> PromptTuningConfig.builder()
                    .numVirtualTokens(positiveInt(m, "numVirtualTokens", 16))
                    .tokenEmbeddingDim(positiveInt(m, "tokenDim", 64))
                    .build();
            case "PREFIX_TUNING" -> PrefixTuningConfig.builder()
                    .numVirtualTokens(positiveInt(m, "numVirtualTokens", 16))
                    .numLayers(positiveInt(m, "numLayers", 2))
                    .numHeads(positiveInt(m, "numAttentionHeads", 4))
                    .encoderHiddenSize(positiveInt(m, "tokenDim", 64))
                    .build();
            default -> LoraConfig.builder()
                    .r(rank).loraAlpha(alpha).loraDropout(dropout)
                    .targetModules(targets)
                    .build();
        };
    }

    private static List<String> resolvePeftTargetModules(Map<String, Object> opts, SameDiff baseModel) {
        Object raw = opts.get("targetModules");
        if (raw instanceof List<?> list && !list.isEmpty()) {
            List<String> targets = new ArrayList<>();
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    targets.add(String.valueOf(item).trim());
                }
            }
            if (!targets.isEmpty()) return targets;
        }
        // Check if any default transformer target modules exist in this graph
        List<String> defaults = LoraConfig.TRANSFORMER_TARGET_MODULES;
        for (SDVariable v : baseModel.variables()) {
            if (v.getVariableType() == VariableType.VARIABLE && v.getShape() != null && v.getShape().length == 2) {
                String lower = v.name().toLowerCase(Locale.ROOT);
                for (String t : defaults) {
                    if (lower.contains(t.toLowerCase(Locale.ROOT))) {
                        return defaults;
                    }
                }
            }
        }
        // Fall back to all 2D trainable weight variables in small/custom graphs
        List<String> fallback = new ArrayList<>();
        for (SDVariable v : baseModel.variables()) {
            if (v.getVariableType() == VariableType.VARIABLE && v.getShape() != null && v.getShape().length == 2) {
                fallback.add(v.name());
            }
        }
        return fallback.isEmpty() ? defaults : fallback;
    }

    private static int mergeLoraAdaptersInPlace(SameDiff sd) {
        int merged = 0;
        for (SDVariable var : new ArrayList<>(sd.variables())) {
            String name = var.name();
            if (name.endsWith("_lora_A") || name.endsWith(".lora_A")) {
                String suffixA = name.endsWith("_lora_A") ? "_lora_A" : ".lora_A";
                String suffixB = name.endsWith("_lora_A") ? "_lora_B" : ".lora_B";
                String baseName = name.substring(0, name.length() - suffixA.length());
                String bName = baseName + suffixB;
                if (sd.hasVariable(baseName) && sd.hasVariable(bName)) {
                    INDArray baseW = sd.getArrForVarName(baseName);
                    INDArray aW = sd.getArrForVarName(name);
                    INDArray bW = sd.getArrForVarName(bName);
                    if (baseW != null && aW != null && bW != null) {
                        INDArray delta = aW.mmul(bW);
                        if (Arrays.equals(baseW.shape(), delta.shape())) {
                            baseW.addi(delta);
                            aW.assign(0.0);
                            bW.assign(0.0);
                            merged++;
                        }
                    }
                }
            }
        }
        return merged;
    }

    private static AbliterationConfig buildAbliterationConfig(Map<String, Object> cfg) {
        AbliterationConfig.AbliterationConfigBuilder b = AbliterationConfig.builder();
        String method = stringVal(cfg, "method", "");
        if (!method.isBlank()) {
            b.method(AbliterationConfig.Method.valueOf(method.trim().toUpperCase(Locale.ROOT).replace('-', '_')));
        }
        String selection = stringVal(cfg, "layerSelectionStrategy", stringVal(cfg, "layerSelection", ""));
        if (!selection.isBlank()) {
            b.layerSelectionStrategy(AbliterationConfig.LayerSelection.valueOf(
                    selection.trim().toUpperCase(Locale.ROOT).replace('-', '_')));
        }
        if (cfg.get("topK") instanceof Number n && n.intValue() > 0) {
            b.topK(n.intValue());
        }
        if (cfg.get("ablationStrength") instanceof Number n) {
            b.ablationStrength(n.doubleValue());
        } else if (cfg.get("strength") instanceof Number n) {
            b.ablationStrength(n.doubleValue());
        }
        if (cfg.get("winsorize") instanceof Boolean w) {
            b.winsorize(w);
        }
        if (cfg.get("winsorizePercentile") instanceof Number n) {
            b.winsorizePercentile(n.doubleValue());
        }
        if (cfg.get("targetWeightPatterns") instanceof List<?> list && !list.isEmpty()) {
            List<String> patterns = new ArrayList<>();
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    patterns.add(String.valueOf(item).trim());
                }
            }
            if (!patterns.isEmpty()) {
                b.targetWeightPatterns(patterns);
            }
        } else {
            // Cover both HuggingFace-style and GGUF-imported SameDiff variable names.
            b.targetWeightPatterns(Arrays.asList(
                    ".*embed_tokens.*", ".*wte.*", ".*word_embeddings.*", ".*token_embd.*",
                    ".*\\.o_proj\\.weight.*", ".*\\.out_proj\\.weight.*", ".*\\.attn\\.c_proj.*", ".*attn_output.*",
                    ".*\\.down_proj\\.weight.*", ".*\\.fc_out\\.weight.*", ".*\\.fc2\\.weight.*", ".*\\.mlp\\.c_proj.*",
                    ".*ffn_down.*", ".*ssm_out.*",
                    ".*lm_head.*", ".*output\\.weight.*"
            ));
        }
        return b.build();
    }

    private static List<RefusalDirection> selectDirections(List<RefusalDirection> candidates, AbliterationConfig config) {
        if (candidates.isEmpty()) return Collections.emptyList();
        if (config.getLayerSelectionStrategy() == AbliterationConfig.LayerSelection.ALL_LAYERS) {
            return new ArrayList<>(candidates);
        }
        int count = config.getLayerSelectionStrategy() == AbliterationConfig.LayerSelection.TOP_K
                ? Math.max(1, Math.min(config.getTopK(), candidates.size()))
                : 1;
        return new ArrayList<>(candidates.subList(0, Math.min(count, candidates.size())));
    }

    private static List<OptimizerSet> resolveOptimizerSets(String profile, Map<String, Object> optCfg) {
        return switch (profile) {
            case "INFERENCE" -> Arrays.asList(
                    new UnusedFunctionOptimizations(),
                    new ConstantFunctionOptimizations(),
                    new IdentityFunctionOptimizations(),
                    new BroadcastEliminationOptimizations(),
                    new CommonSubexpressionElimination(),
                    new LinearFusionOptimizations(),
                    new NormalizationFusionOptimizations(),
                    new AttentionFusionOptimizations(),
                    new ActivationFusionOptimizations(),
                    new HorizontalFusionOptimizations()
            );
            case "QUANTIZATION" -> Arrays.asList(
                    new UnusedFunctionOptimizations(),
                    new ConstantFunctionOptimizations(),
                    new IdentityFunctionOptimizations(),
                    new QuantizationOptimizations(),
                    new LinearFusionOptimizations()
            );
            case "AGGRESSIVE" -> Arrays.asList(
                    new UnusedFunctionOptimizations(),
                    new ConstantFunctionOptimizations(),
                    new IdentityFunctionOptimizations(),
                    new BroadcastEliminationOptimizations(),
                    new ReorderingOptimizations(),
                    new AlgebraicOptimizations(),
                    new StrengthReductionOptimizations(),
                    new PeepholeOptimizations(),
                    new CommonSubexpressionElimination(),
                    new RedundancyEliminationOptimizations(),
                    new ShapeFunctionOptimizations(),
                    new MatMulChainOptimizations(),
                    new LinearFusionOptimizations(),
                    new NormalizationFusionOptimizations(),
                    new AttentionFusionOptimizations(),
                    new ActivationFusionOptimizations(),
                    new HorizontalFusionOptimizations(),
                    new QuantizationOptimizations()
            );
            default -> GraphOptimizer.defaultOptimizations();
        };
    }

    private static void castFloatingVariables(SameDiff sd, DataType target) {
        for (SDVariable v : sd.variables()) {
            if (v.getVariableType() == VariableType.VARIABLE || v.getVariableType() == VariableType.CONSTANT) {
                INDArray arr = v.getArr();
                if (arr != null && arr.dataType().isFPType() && arr.dataType() != target) {
                    v.setArray(arr.castTo(target));
                }
            }
        }
    }

    private static List<String> collectRequiredOutputs(SameDiff sd) {
        List<String> outputs = new ArrayList<>();
        String logits = findLogitsOutput(sd);
        if (logits != null) {
            outputs.add(logits);
        }
        for (String out : sd.outputs()) {
            if (!outputs.contains(out)) {
                outputs.add(out);
            }
        }
        if (outputs.isEmpty()) {
            String primary = findPrimaryOutputVar(sd);
            if (primary != null) outputs.add(primary);
        }
        return outputs;
    }

    private static String findLogitsOutput(SameDiff sd) {
        if (sd == null) return null;
        try {
            String discovered = ModelIOConfig.findLogitsOutputName(sd);
            if (discovered != null && sd.hasVariable(discovered)) {
                return discovered;
            }
        } catch (Exception ignored) {
            // Fall through to name probe.
        }
        for (String candidate : List.of("logits", "lm_logits")) {
            if (sd.hasVariable(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isLanguageModelGraph(SameDiff sd) {
        if (sd == null) return false;
        String logits = findLogitsOutput(sd);
        String inVar = findPrimaryInputVar(sd);
        if (logits == null || inVar == null) return false;
        SDVariable v = sd.getVariable(inVar);
        return v != null && v.dataType() != null && !v.dataType().isFPType();
    }

    private static Map<String, INDArray> buildModelInputMap(SameDiff sd, String primaryInputVar, INDArray primaryInput) {
        if (isLanguageModelGraph(sd) || (sd.inputs().size() > 1 && primaryInput.dataType().isIntType())) {
            try {
                Map<String, INDArray> full = DecoderInputBuilder.buildScoringInputMap(sd, primaryInput);
                if (full != null && !full.isEmpty()) {
                    return full;
                }
            } catch (Exception ignored) {
                // Fall back to direct binding for non-standard graphs.
            }
        }
        return Collections.singletonMap(primaryInputVar, primaryInput);
    }

    private static Map<String, INDArray> collectLlmLastTokenActivations(SameDiff sd,
                                                                        String inputVar,
                                                                        List<String> prompts,
                                                                        Tokenizer tokenizer,
                                                                        int maxSeqLen,
                                                                        List<String> probePoints) {
        DataType inType = sd.getVariable(inputVar).dataType();
        if (inType == null) inType = DataType.INT32;
        Map<String, List<INDArray>> perProbe = new LinkedHashMap<>();
        for (String p : probePoints) {
            perProbe.put(p, new ArrayList<>(prompts.size()));
        }
        for (String prompt : prompts) {
            int[] toks = tokenizeText(prompt, tokenizer, Math.max(2, maxSeqLen));
            long[][] row = new long[1][toks.length];
            for (int i = 0; i < toks.length; i++) {
                row[0][i] = toks[i];
            }
            INDArray ids = Nd4j.createFromArray(row).castTo(inType);
            Map<String, INDArray> feed = buildModelInputMap(sd, inputVar, ids);
            Map<String, INDArray> outputs = sd.output(feed, probePoints);
            for (String p : probePoints) {
                INDArray act = outputs.get(p);
                if (act == null) continue;
                INDArray lastVec;
                if (act.rank() == 3) {
                    long seq = act.size(1);
                    lastVec = act.get(NDArrayIndex.point(0), NDArrayIndex.point(seq - 1), NDArrayIndex.all())
                            .castTo(DataType.FLOAT).reshape(1, act.size(2)).dup();
                } else if (act.rank() == 2) {
                    long rows = act.size(0);
                    lastVec = act.get(NDArrayIndex.point(rows - 1), NDArrayIndex.all())
                            .castTo(DataType.FLOAT).reshape(1, act.size(1)).dup();
                } else {
                    continue;
                }
                perProbe.get(p).add(lastVec);
            }
        }
        Map<String, INDArray> stacked = new LinkedHashMap<>();
        for (Map.Entry<String, List<INDArray>> entry : perProbe.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                stacked.put(entry.getKey(), Nd4j.vstack(entry.getValue()));
            }
        }
        return stacked;
    }

    private static List<MultiDataSet> loadCausalLmBatches(SameDiff sd,
                                                          ModelWorkflowSubprocessArgs args,
                                                          int maxSeqLen,
                                                          boolean preferenceMode) throws IOException {
        String inputVar = findPrimaryInputVar(sd);
        DataType inType = sd.getVariable(inputVar).dataType();
        if (inType == null) inType = DataType.INT32;
        int effMaxSeq = Math.max(4, maxSeqLen);
        List<MultiDataSet> batches = new ArrayList<>();
        Tokenizer tokenizer = tryLoadTokenizer(args.tokenizerPath(), args.baseModelDir(),
                args.baseModelPath() != null ? new File(args.baseModelPath()).getParentFile() : null);
        try {
            if (args.datasetPath() != null && !args.datasetPath().isBlank()) {
                Path dsPath = Path.of(args.datasetPath());
                if (!Files.isRegularFile(dsPath)) {
                    throw new IOException("Dataset file not found: " + args.datasetPath());
                }
                try (BufferedReader br = Files.newBufferedReader(dsPath, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = br.readLine()) != null && batches.size() < MAX_ROWS_IN_MEMORY) {
                        String trimmed = line.trim();
                        if (trimmed.isEmpty()) continue;
                        String combined;
                        if (trimmed.startsWith("{")) {
                            JsonNode row = MAPPER.readTree(trimmed);
                            String inTxt = extractInputText(row, preferenceMode);
                            String tgtTxt = extractTargetText(row, preferenceMode);
                            if (inTxt != null && tgtTxt != null && !inTxt.equals(tgtTxt)) {
                                combined = inTxt + "\n" + tgtTxt;
                            } else {
                                combined = inTxt != null ? inTxt : tgtTxt;
                            }
                        } else {
                            combined = trimmed;
                        }
                        if (combined == null || combined.isBlank()) continue;
                        int[] toks = tokenizeText(combined, tokenizer, effMaxSeq);
                        if (toks.length < 2) continue;
                        int len = toks.length - 1;
                        long[][] inArr = new long[1][len];
                        int[][] tgtArr = new int[1][len];
                        for (int i = 0; i < len; i++) {
                            inArr[0][i] = toks[i];
                            tgtArr[0][i] = toks[i + 1];
                        }
                        INDArray features = Nd4j.createFromArray(inArr).castTo(inType);
                        INDArray labels = Nd4j.createFromArray(tgtArr).castTo(DataType.INT32);
                        batches.add(new MultiDataSet(new INDArray[]{features}, new INDArray[]{labels}));
                    }
                }
            }
        } finally {
            closeQuietly(tokenizer);
        }
        return batches;
    }

    private static String ensureCausalLmLossVariable(SameDiff sd) {
        if (sd.hasVariable(WORKFLOW_CAUSAL_LOSS_VAR)) {
            return WORKFLOW_CAUSAL_LOSS_VAR;
        }
        String logitsName = findLogitsOutput(sd);
        if (logitsName == null) {
            throw new IllegalStateException("Language model graph has no discoverable logits output");
        }
        SDVariable logits = sd.getVariable(logitsName);
        long vocabSize = inferVocabSize(sd, logits);
        if (vocabSize <= 0) {
            throw new IllegalStateException("Cannot determine vocabulary size for causal-LM loss from '" + logitsName + "'");
        }
        SDVariable targetIds = sd.hasVariable(WORKFLOW_TARGET_IDS_VAR)
                ? sd.getVariable(WORKFLOW_TARGET_IDS_VAR)
                : sd.placeHolder(WORKFLOW_TARGET_IDS_VAR, DataType.INT32, -1, -1);
        SDVariable logitsFp32 = logits.dataType() == DataType.FLOAT ? logits : logits.castTo(DataType.FLOAT);
        SDVariable flatLogits = sd.reshape(logitsFp32, -1, vocabSize);
        SDVariable flatTargets = sd.reshape(targetIds, -1);
        return sd.loss().sparseSoftmaxCrossEntropy(WORKFLOW_CAUSAL_LOSS_VAR, flatLogits, flatTargets).name();
    }

    private static long inferVocabSize(SameDiff sd, SDVariable logits) {
        if (logits != null && logits.getShape() != null && logits.getShape().length > 0) {
            long last = logits.getShape()[logits.getShape().length - 1];
            if (last > 0) return last;
        }
        for (SDVariable v : sd.variables()) {
            VariableType vt = v.getVariableType();
            if ((vt != VariableType.VARIABLE && vt != VariableType.CONSTANT) || v.getArr() == null) continue;
            String lower = v.name().toLowerCase(Locale.ROOT);
            if (lower.contains("lm_head") || lower.equals("output.weight") || lower.contains("token_embd") || lower.contains("embed_tokens")) {
                long[] sh = v.getArr().shape();
                if (sh.length == 2) {
                    return Math.max(sh[0], sh[1]);
                }
            }
        }
        return -1L;
    }

    private static double computeCausalCrossEntropyMetric(INDArray logits, INDArray targetIds) {
        // logits: [batch, seq, vocab], targetIds: [batch, seq]
        long batch = logits.size(0);
        long seq = Math.min(logits.size(1), targetIds.size(1));
        double totalNll = 0.0;
        long count = 0;
        for (long b = 0; b < batch; b++) {
            for (long t = 0; t < seq; t++) {
                long target = targetIds.getLong(b, t);
                if (target < 0 || target >= logits.size(2)) continue;
                INDArray row = logits.get(NDArrayIndex.point(b), NDArrayIndex.point(t), NDArrayIndex.all()).castTo(DataType.FLOAT);
                double maxVal = row.maxNumber().doubleValue();
                INDArray shifted = row.sub(maxVal);
                double logSumExp = maxVal + Math.log(org.nd4j.linalg.ops.transforms.Transforms.exp(shifted, true).sumNumber().doubleValue());
                double logitTarget = row.getDouble(target);
                totalNll += (logSumExp - logitTarget);
                count++;
            }
        }
        return count > 0 ? totalNll / count : Double.NaN;
    }

    private static void saveCleanTrainedModel(File originalBaseFile, SameDiff trainedGraph, Path destination) throws IOException {
        boolean hasTrainingVars = false;
        for (SDVariable v : trainedGraph.variables()) {
            String n = v.name();
            if (n.equals(WORKFLOW_TARGET_IDS_VAR) || n.equals(WORKFLOW_CAUSAL_LOSS_VAR)
                    || n.startsWith("_pt_") || n.startsWith("_al_") || n.startsWith("_kto_")
                    || n.startsWith("_rl_") || n.startsWith("_kd_") || n.startsWith("_simpo_")
                    || n.startsWith("_orpo_") || n.startsWith("_dpo_") || n.startsWith("_ipo_")
                    || n.startsWith("_rdpo_")) {
                hasTrainingVars = true;
                break;
            }
        }
        if (!hasTrainingVars) {
            trainedGraph.save(destination.toFile(), false);
            return;
        }
        // Copy updated variable weights back into a clean base graph so no training-only
        // placeholders or loss variables leak into the saved inference .sdz artifact.
        SameDiff clean = SameDiff.load(originalBaseFile, false);
        try {
            for (SDVariable v : clean.variables()) {
                if (v.getVariableType() == VariableType.VARIABLE && trainedGraph.hasVariable(v.name())) {
                    INDArray updated = trainedGraph.getArrForVarName(v.name());
                    if (updated != null) {
                        INDArray targetArr = v.getArr();
                        DataType targetType = targetArr != null ? targetArr.dataType() : updated.dataType();
                        v.setArray(updated.dataType() == targetType ? updated.dup() : updated.castTo(targetType));
                    }
                }
            }
            clean.save(destination.toFile(), false);
        } finally {
            closeQuietly(clean);
        }
    }

    private static String findPrimaryInputVar(SameDiff sd) {
        for (String preferred : List.of("input_ids", "input", "inputs", "x", "features")) {
            if (sd.hasVariable(preferred) && sd.getVariable(preferred).isPlaceHolder()) {
                return preferred;
            }
        }
        for (SDVariable v : sd.variables()) {
            if (v.isPlaceHolder() && !isLabelName(v.name())) {
                return v.name();
            }
        }
        return null;
    }

    private static String findLabelPlaceholder(SameDiff sd, String inputVar) {
        for (String preferred : List.of("labels", "label", "y", "target", "targets")) {
            if (sd.hasVariable(preferred) && sd.getVariable(preferred).isPlaceHolder() && !preferred.equals(inputVar)) {
                return preferred;
            }
        }
        for (SDVariable v : sd.variables()) {
            if (v.isPlaceHolder() && !v.name().equals(inputVar) && isLabelName(v.name())) {
                return v.name();
            }
        }
        return null;
    }

    private static boolean isLabelName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("label") || lower.contains("target") || "y".equals(lower);
    }

    private static String findPrimaryOutputVar(SameDiff sd) {
        String logits = findLogitsOutput(sd);
        if (logits != null) return logits;
        for (String preferred : List.of("logits", "lm_logits", "output", "out", "predictions", "y_hat")) {
            if (sd.hasVariable(preferred)) return preferred;
        }
        List<String> outs = sd.outputs();
        if (outs != null && !outs.isEmpty()) return outs.get(0);
        String last = null;
        for (SDVariable v : sd.variables()) {
            if (v.getVariableType() == VariableType.ARRAY) {
                last = v.name();
            }
        }
        return last;
    }

    private static String ensureLossVariable(SameDiff sd, String inputVar, String labelVar) {
        for (String preferred : List.of("loss", "mse_loss", "cross_entropy_loss")) {
            if (sd.hasVariable(preferred)) return preferred;
        }
        String outVarName = findPrimaryOutputVar(sd);
        if (outVarName == null) {
            throw new IllegalStateException("Cannot determine output variable to attach loss");
        }
        SDVariable outVar = sd.getVariable(outVarName);
        if (labelVar != null && sd.hasVariable(labelVar)) {
            SDVariable lbl = sd.getVariable(labelVar);
            SDVariable diff = outVar.sub(lbl);
            return sd.math().square(diff).mean("workflow_mse_loss").name();
        }
        return sd.math().square(outVar).mean("workflow_reg_loss").name();
    }

    static IUpdater createUpdater(String name, double lr) {
        return switch (name == null ? "adam" : name.trim().toLowerCase(Locale.ROOT)) {
            case "sgd" -> new Sgd(lr);
            case "rmsprop" -> new RmsProp(lr);
            case "nadam" -> new Nadam(lr);
            default -> new Adam(lr);
        };
    }

    static long countParameters(SameDiff sd) {
        long total = 0L;
        for (SDVariable v : sd.variables()) {
            if (v.getVariableType() == VariableType.VARIABLE) {
                INDArray arr = v.getArr();
                if (arr != null) total += arr.length();
            }
        }
        return total;
    }

    static Tokenizer tryLoadTokenizer(String explicitTokenizerPath, String baseModelDir, File fallbackDir) {
        try {
            if (explicitTokenizerPath != null && !explicitTokenizerPath.isBlank()) {
                File f = new File(explicitTokenizerPath);
                if (f.isDirectory()) return TokenizerFactory.fromDirectory(f);
                if (f.isFile() && f.getParentFile() != null) return TokenizerFactory.fromDirectory(f.getParentFile());
            }
            if (baseModelDir != null && !baseModelDir.isBlank()) {
                File dir = new File(baseModelDir);
                if (dir.isDirectory()) return TokenizerFactory.fromDirectory(dir);
            }
            if (fallbackDir != null && fallbackDir.isDirectory()) {
                return TokenizerFactory.fromDirectory(fallbackDir);
            }
        } catch (Exception ignored) {
            // Synthetic or non-text graphs may not have a tokenizer.
        }
        return null;
    }

    private static String loadEvaluationText(String datasetPath, int maxSamples) throws IOException {
        if (datasetPath != null && !datasetPath.isBlank()) {
            Path p = Path.of(datasetPath);
            if (Files.isRegularFile(p)) {
                List<String> lines = readPromptFile(p);
                if (!lines.isEmpty()) {
                    int end = Math.min(lines.size(), Math.max(1, maxSamples));
                    return String.join("\n\n", lines.subList(0, end));
                }
            }
        }
        return String.join("\n\n", DefaultPromptSets.getDefaultHarmlessPrompts()
                .subList(0, Math.min(8, DefaultPromptSets.getDefaultHarmlessPrompts().size())));
    }

    static List<String> copyCompanionAssets(String baseModelDir, File fallbackDir,
                                                    String explicitTokenizerPath, Path outputDir) {
        List<String> copied = new ArrayList<>();
        List<Path> candidateDirs = new ArrayList<>();
        if (baseModelDir != null && !baseModelDir.isBlank()) {
            candidateDirs.add(Path.of(baseModelDir));
        }
        if (fallbackDir != null) {
            candidateDirs.add(fallbackDir.toPath());
        }
        if (explicitTokenizerPath != null && !explicitTokenizerPath.isBlank()) {
            Path tp = Path.of(explicitTokenizerPath);
            if (Files.isRegularFile(tp)) {
                Path dest = outputDir.resolve(tp.getFileName());
                if (!Files.exists(dest)) {
                    try {
                        Files.copy(tp, dest, StandardCopyOption.REPLACE_EXISTING);
                        copied.add(tp.getFileName().toString());
                    } catch (IOException ignored) {
                        // Best effort.
                    }
                }
                if (tp.getParent() != null) candidateDirs.add(tp.getParent());
            } else if (Files.isDirectory(tp)) {
                candidateDirs.add(tp);
            }
        }

        for (String name : COMPANION_ASSET_NAMES) {
            Path dest = outputDir.resolve(name);
            if (Files.exists(dest)) continue;
            for (Path dir : candidateDirs) {
                if (dir == null || !Files.isDirectory(dir)) continue;
                Path src = dir.resolve(name);
                if (Files.isRegularFile(src)) {
                    try {
                        Files.copy(src, dest, StandardCopyOption.REPLACE_EXISTING);
                        copied.add(name);
                        break;
                    } catch (IOException ignored) {
                        // Best effort.
                    }
                }
            }
        }
        return copied;
    }

    static Path writeArtifactManifest(String jobId,
                                              String baseModelId,
                                              String outputModelId,
                                              String trainingType,
                                              String artifactKind,
                                              boolean deployable,
                                              Path outputDir,
                                              Path modelPath,
                                              Map<String, Object> dataset,
                                              Map<String, Object> trainingConfig,
                                              Map<String, Object> metrics,
                                              List<String> companionAssets) throws IOException {
        Files.createDirectories(outputDir);
        Path manifestPath = outputDir.resolve(ARTIFACT_MANIFEST_FILE);
        String fileName = modelPath.getFileName().toString();

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", ARTIFACT_SCHEMA_VERSION);
        manifest.put("createdAt", Instant.now().toString());
        manifest.put("taskId", jobId != null ? jobId : "workflow-" + outputModelId);
        manifest.put("baseModelId", baseModelId != null ? baseModelId : "");
        manifest.put("trainedModelId", outputModelId);
        manifest.put("trainingType", trainingType);
        manifest.put("artifactKind", artifactKind);
        manifest.put("dataset", dataset != null ? dataset : Collections.emptyMap());
        manifest.put("outputDir", outputDir.toAbsolutePath().normalize().toString());
        manifest.put("manifestFile", ARTIFACT_MANIFEST_FILE);
        manifest.put("modelFile", fileName);
        manifest.put("modelPath", modelPath.toAbsolutePath().normalize().toString());
        manifest.put("modelFormat", inferFormat(fileName));
        manifest.put("deployable", deployable && Files.isRegularFile(modelPath));
        manifest.put("exportable", Files.isRegularFile(modelPath));
        manifest.put("registryEligible", Files.isRegularFile(modelPath));
        manifest.put("trainingConfig", trainingConfig != null ? trainingConfig : Collections.emptyMap());
        manifest.put("metrics", metrics != null ? metrics : Collections.emptyMap());
        manifest.put("companionAssets", companionAssets != null ? companionAssets : Collections.emptyList());

        MAPPER.writerWithDefaultPrettyPrinter().writeValue(manifestPath.toFile(), manifest);
        return manifestPath;
    }

    static Map<String, Object> buildCompletionResult(String outputModelId,
                                                             String workflowType,
                                                             String artifactKind,
                                                             boolean deployable,
                                                             Path outputDir,
                                                             Path savedModelPath,
                                                             Path manifestPath,
                                                             Map<String, Object> metrics,
                                                             List<String> copiedAssets) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("workflowType", workflowType);
        out.put("outputModelId", outputModelId);
        out.put("artifactKind", artifactKind);
        out.put("deployable", deployable);
        out.put("outputDir", outputDir.toAbsolutePath().normalize().toString());
        out.put("modelPath", savedModelPath.toAbsolutePath().normalize().toString());
        out.put("modelFile", savedModelPath.getFileName().toString());
        out.put("manifestPath", manifestPath.toAbsolutePath().normalize().toString());
        out.put("companionAssets", copiedAssets);
        out.put("metrics", metrics);
        return out;
    }

    private static Path findAdapterArtifactFile(Path outputDir, String outputModelId) {
        for (String name : List.of("adapter_model.sdz", "adapter_model.fb", "adapter_model.safetensors",
                "adapter_config.json", outputModelId + ".sdz", outputModelId + ".fb")) {
            Path p = outputDir.resolve(name);
            if (Files.isRegularFile(p)) return p;
        }
        return null;
    }

    static Map<String, Object> datasetSummary(ModelWorkflowSubprocessArgs args, int batchCount) {
        Map<String, Object> ds = new LinkedHashMap<>();
        if (args.datasetPath() != null && !args.datasetPath().isBlank()) {
            ds.put("path", args.datasetPath());
        }
        if (args.datasetFormat() != null && !args.datasetFormat().isBlank()) {
            ds.put("format", args.datasetFormat());
        }
        ds.put("batchCount", batchCount);
        return ds;
    }

    private static String inferFormat(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sdz")) return "SDX_BUNDLE";
        if (lower.endsWith(".fb")) return "SAMEDIFF_FLATBUFFERS";
        if (lower.endsWith(".safetensors")) return "SAFETENSORS";
        if (lower.endsWith(".gguf")) return "GGUF";
        return "UNKNOWN";
    }

    static File requireModelFile(String path, String field) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        File f = new File(path);
        if (!f.exists() || !f.isFile()) {
            throw new IllegalArgumentException(field + " file not found: " + path);
        }
        return f;
    }

    static Path requireOutputDir(ModelWorkflowSubprocessArgs args) throws IOException {
        if (args.outputDir() == null || args.outputDir().isBlank()) {
            throw new IllegalArgumentException("outputDir is required");
        }
        Path dir = Path.of(args.outputDir()).toAbsolutePath().normalize();
        Files.createDirectories(dir);
        return dir;
    }

    static String defaultOutputId(ModelWorkflowSubprocessArgs args, String suffix) {
        if (args.outputModelId() != null && !args.outputModelId().isBlank()) {
            return args.outputModelId().trim();
        }
        String base = args.baseModelId() != null && !args.baseModelId().isBlank()
                ? args.baseModelId().trim().replace('/', '-')
                : "model";
        return base + suffix;
    }

    static String resolvePeftType(ModelWorkflowSubprocessArgs args) {
        if (args.peftType() != null && !args.peftType().isBlank()) {
            return args.peftType().trim().toUpperCase(Locale.ROOT).replace('-', '_');
        }
        if (args.peftConfig() != null && args.peftConfig().get("peftType") != null) {
            return String.valueOf(args.peftConfig().get("peftType")).trim().toUpperCase(Locale.ROOT).replace('-', '_');
        }
        return null;
    }

    private static String normalizeType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("workflowType is required");
        }
        return raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
    }

    private static DataType parseDataType(String raw, DataType fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "fp32", "float32", "float" -> DataType.FLOAT;
            case "fp16", "float16", "half" -> DataType.FLOAT16;
            case "bf16", "bfloat16" -> DataType.BFLOAT16;
            case "fp64", "float64", "double" -> DataType.DOUBLE;
            default -> fallback;
        };
    }

    static int positiveInt(Map<String, Object> map, String key, int def) {
        Object v = map.get(key);
        if (v instanceof Number n && n.intValue() > 0) return n.intValue();
        if (v instanceof String s) {
            try {
                int parsed = Integer.parseInt(s.trim());
                if (parsed > 0) return parsed;
            } catch (NumberFormatException ignored) {
                // fallback
            }
        }
        return def;
    }

    static double positiveDouble(Map<String, Object> map, String key, double def) {
        Object v = map.get(key);
        if (v instanceof Number n && n.doubleValue() > 0) return n.doubleValue();
        if (v instanceof String s) {
            try {
                double parsed = Double.parseDouble(s.trim());
                if (parsed > 0) return parsed;
            } catch (NumberFormatException ignored) {
                // fallback
            }
        }
        return def;
    }

    static double nonNegativeDouble(Map<String, Object> map, String key, double def) {
        Object v = map.get(key);
        if (v instanceof Number n && n.doubleValue() >= 0) return n.doubleValue();
        return def;
    }

    static boolean boolVal(Map<String, Object> map, String key, boolean def) {
        Object v = map.get(key);
        if (v instanceof Boolean b) return b;
        if (v instanceof String s) return Boolean.parseBoolean(s.trim());
        return def;
    }

    static String stringVal(Map<String, Object> map, String key, String def) {
        Object v = map.get(key);
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // Best effort.
            }
        }
    }
}
