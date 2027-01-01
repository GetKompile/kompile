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

import ai.kompile.app.subprocess.posttrain.PostTrainData;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.deeplearning4j.audio.training.AsrDatasetLoader;
import org.eclipse.deeplearning4j.audio.training.AsrTrainingConfig;
import org.eclipse.deeplearning4j.audio.training.AsrTrainingExample;
import org.eclipse.deeplearning4j.audio.training.AsrTrainingPipeline;
import org.eclipse.deeplearning4j.audio.training.TtsDatasetLoader;
import org.eclipse.deeplearning4j.audio.training.TtsTrainingExample;
import org.eclipse.deeplearning4j.audio.training.TtsTrainingPipeline;
import org.eclipse.deeplearning4j.llm.tokenizer.Tokenizer;
import org.eclipse.deeplearning4j.vlm.training.VlmDatasetLoader;
import org.eclipse.deeplearning4j.vlm.training.VlmTrainingExample;
import org.eclipse.deeplearning4j.vlm.training.VlmTrainingPipeline;
import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.VariableType;
import org.nd4j.autodiff.samediff.config.LoraConfig;
import org.nd4j.autodiff.samediff.config.PeftConfig;
import org.nd4j.autodiff.samediff.config.TtsFineTuneConfig;
import org.nd4j.autodiff.samediff.config.TtsTrainingConfig;
import org.nd4j.autodiff.samediff.config.VlmFineTuneConfig;
import org.nd4j.autodiff.samediff.config.VlmTrainingConfig;
import org.nd4j.autodiff.samediff.lastkv.DeepChunkKLDistillLoss;
import org.nd4j.autodiff.samediff.lastkv.LastKVConfig;
import org.nd4j.autodiff.samediff.lastkv.LastKVModelMerger;
import org.nd4j.autodiff.samediff.lastkv.LastKVOpdRlLoss;
import org.nd4j.autodiff.samediff.lastkv.LastKVPostTrainingPipeline;
import org.nd4j.autodiff.samediff.lastkv.LastKVRetrofittedModel;
import org.nd4j.autodiff.samediff.lastkv.ProgressiveGateScheduler;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.dataset.curation.format.ChatTemplate;
import org.nd4j.linalg.factory.Nd4j;
import org.nd4j.linalg.indexing.NDArrayIndex;
import org.nd4j.linalg.learning.config.IUpdater;
import org.nd4j.linalg.ops.transforms.Transforms;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Advanced DL4J post-training workflow executors wired into {@link ModelWorkflowSubprocessMain}:
 * <ul>
 *   <li>{@code LASTKV} — LastKV N-&gt;1L KV-cache compression retrofit, Deep-Chunk KL self-distillation,
 *       and same-weight Full-KV -&gt; 1-KV OPD-RL post-training</li>
 *   <li>{@code LASTKV_MERGE} — Randomized-SVD nullspace orthogonal grafting + Polyak bus-EMA specialist merge</li>
 *   <li>{@code VLM_FINETUNE} — Vision-Language Model fine-tuning via {@link VlmTrainingPipeline} &amp; {@link VlmDatasetLoader}</li>
 *   <li>{@code ASR_FINETUNE} — Speech-to-Text fine-tuning (SEQ2SEQ / CTC) via {@link AsrTrainingPipeline} &amp; {@link AsrDatasetLoader}</li>
 *   <li>{@code TTS_FINETUNE} — Text-to-Speech fine-tuning via {@link TtsTrainingPipeline} &amp; {@link TtsDatasetLoader}</li>
 * </ul>
 */
final class PostTrainAdvancedExecutors {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private PostTrainAdvancedExecutors() {
    }

    // ==================== LastKV Post-Training (Retrofit + Distill + OPD-RL) ====================

    static Map<String, Object> executeLastKv(ModelWorkflowSubprocessArgs args,
                                             ModelWorkflowProgressReporter reporter) throws Exception {
        File modelFile = ModelWorkflowSubprocessMain.requireModelFile(args.baseModelPath(), "baseModelPath");
        Map<String, Object> opts = safeMap(args.options());
        Map<String, Object> lastkvCfg = mergeConfigMap(opts, "lastkvConfig", args.distillationConfig());
        Map<String, Object> trainCfg = safeMap(args.trainingConfig());

        String stage = ModelWorkflowSubprocessMain.stringVal(lastkvCfg, "stage", "DISTILL")
                .toUpperCase(Locale.ROOT).replace('-', '_');
        int epochs = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "epochs",
                ModelWorkflowSubprocessMain.positiveInt(lastkvCfg, "epochs", 1));
        int batchSize = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "batchSize", 2);
        double lr = ModelWorkflowSubprocessMain.positiveDouble(trainCfg, "learningRate", 2e-3);
        String optimizerName = ModelWorkflowSubprocessMain.stringVal(trainCfg, "optimizer", "adam");
        double maxGradNorm = ModelWorkflowSubprocessMain.nonNegativeDouble(trainCfg, "maxGradNorm", 1.0);
        int maxSeqLen = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "maxSeqLength", 128);
        int maxSamples = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "maxSamples", PostTrainData.DEFAULT_MAX_SAMPLES);

        reporter.phase("LOADING", 10.0, "Loading base model for LastKV retrofit: " + modelFile.getName());
        SameDiff baseModel = SameDiff.load(modelFile, true);
        Tokenizer tokenizer = ModelWorkflowSubprocessMain.tryLoadTokenizer(
                args.tokenizerPath(), args.baseModelDir(), modelFile.getParentFile());
        try {
            Path modelDir = args.baseModelDir() != null && !args.baseModelDir().isBlank()
                    ? Path.of(args.baseModelDir())
                    : modelFile.getParentFile().toPath();

            LastKVRetrofittedModel.CausalLMSpec spec = resolveCausalLmSpec(baseModel, modelDir, lastkvCfg);
            LastKVConfig kvConfig = buildLastKvConfig(spec, lastkvCfg);
            kvConfig.validate();

            int reportSeqLen = Math.max(kvConfig.getChunkSize() * 4, Math.max(maxSeqLen, 4096));
            LastKVConfig.CacheMemoryReport memReport = kvConfig.computeCacheMemoryReport(
                    1, reportSeqLen, spec.getNumKvHeads(), spec.resolvedHeadDim(), 2);

            reporter.phase("RETROFITTING", 20.0, String.format(Locale.ROOT,
                    "Retrofitting %d-layer model to LastKV (%s / %s, donors=%s, KV compression=%.2fx)",
                    spec.getNumLayers(), kvConfig.getMode().wireName(), kvConfig.getAdapterMode().wireName(),
                    kvConfig.getDonorLayerIds(), memReport.getCompressionRatio()));

            LastKVRetrofittedModel retrofitted = LastKVRetrofittedModel.fromSameDiff(baseModel, spec, kvConfig);

            int warmupSteps = ModelWorkflowSubprocessMain.positiveInt(lastkvCfg, "gateWarmupSteps", 0);
            ProgressiveGateScheduler gateScheduler = warmupSteps > 0
                    ? ProgressiveGateScheduler.builder()
                        .warmupSteps(warmupSteps)
                        .startAlpha(ModelWorkflowSubprocessMain.nonNegativeDouble(lastkvCfg, "gateStartAlpha", 0.0))
                        .endAlpha(ModelWorkflowSubprocessMain.positiveDouble(lastkvCfg, "gateEndAlpha", 1.0))
                        .releaseAfterWarmup(ModelWorkflowSubprocessMain.boolVal(lastkvCfg, "releaseGateAfterWarmup", true))
                        .build()
                    : null;

            IUpdater updater = ModelWorkflowSubprocessMain.createUpdater(optimizerName, lr);
            LastKVPostTrainingPipeline pipeline = new LastKVPostTrainingPipeline(
                    retrofitted, updater, maxGradNorm, gateScheduler);

            List<INDArray> batches = loadLastKvTokenBatches(args, tokenizer, modelDir, maxSeqLen, batchSize, maxSamples, spec.getVocabSize());
            int totalSteps = 0;
            double initialLoss = Double.NaN;
            double finalLoss = Double.NaN;
            double lastKlLoss = Double.NaN;
            double lastCeLoss = Double.NaN;
            double lastOpdLoss = Double.NaN;
            double lastAdapterGradNorm = Double.NaN;

            boolean runDistill = !"OPD_RL".equals(stage) && !"RETROFIT_ONLY".equals(stage);
            boolean runOpd = "OPD_RL".equals(stage) || "DISTILL_AND_OPD_RL".equals(stage);

            if (runDistill && !batches.isEmpty()) {
                DeepChunkKLDistillLoss distillLoss = DeepChunkKLDistillLoss.builder()
                        .temperature(ModelWorkflowSubprocessMain.positiveDouble(lastkvCfg, "temperature", 1.0))
                        .klWeight(ModelWorkflowSubprocessMain.positiveDouble(lastkvCfg, "klWeight", 1.0))
                        .ceWeight(ModelWorkflowSubprocessMain.nonNegativeDouble(lastkvCfg, "ceWeight", 0.0))
                        .chunkSize(ModelWorkflowSubprocessMain.positiveInt(lastkvCfg, "distillChunkSize", kvConfig.getChunkSize()))
                        .deepChunkWeight(ModelWorkflowSubprocessMain.positiveDouble(lastkvCfg, "deepChunkWeight", 4.0))
                        .build();

                reporter.phase("DISTILLING", 32.0, "Running LastKV same-weight Full-KV -> 1-KV Deep-Chunk KL distillation");
                int planned = Math.max(1, epochs * batches.size());
                int cur = 0;
                for (int ep = 0; ep < epochs; ep++) {
                    for (INDArray batch : batches) {
                        LastKVPostTrainingPipeline.DistillStepMetrics m = pipeline.distillStep(batch, distillLoss);
                        cur++;
                        totalSteps++;
                        if (Double.isNaN(initialLoss)) initialLoss = m.getLoss();
                        finalLoss = m.getLoss();
                        lastKlLoss = m.getKlLoss();
                        lastCeLoss = m.getCeLoss();
                        lastAdapterGradNorm = m.getAdapterGradNorm();
                        double pct = 32.0 + ((runOpd ? 28.0 : 50.0) * cur / planned);
                        Map<String, Object> extra = new LinkedHashMap<>();
                        extra.put("klLoss", m.getKlLoss());
                        extra.put("ceLoss", m.getCeLoss());
                        extra.put("adapterGradNorm", m.getAdapterGradNorm());
                        extra.put("kvCompressionRatio", memReport.getCompressionRatio());
                        reporter.metrics(ep + 1, epochs, totalSteps, planned, m.getLoss(), lr, pct, extra);
                    }
                }
            }

            if (runOpd && !batches.isEmpty()) {
                LastKVOpdRlLoss opdLoss = LastKVOpdRlLoss.builder()
                        .topK(Math.min(spec.getVocabSize(), ModelWorkflowSubprocessMain.positiveInt(lastkvCfg, "topK", 32)))
                        .betaOpd(ModelWorkflowSubprocessMain.nonNegativeDouble(lastkvCfg, "betaOpd", 0.25))
                        .betaKlRef(ModelWorkflowSubprocessMain.nonNegativeDouble(lastkvCfg, "betaKlRef", 0.0))
                        .chunkTokens(ModelWorkflowSubprocessMain.positiveInt(lastkvCfg, "opdChunkTokens", kvConfig.getCeChunkTokens()))
                        .build();

                reporter.phase("OPD_RL", runDistill ? 62.0 : 32.0, "Running LastKV same-weight Full-KV -> 1-KV OPD-RL");
                int planned = Math.max(1, epochs * batches.size());
                int cur = 0;
                for (int ep = 0; ep < epochs; ep++) {
                    for (INDArray batch : batches) {
                        long bs = batch.size(0);
                        long shiftLen = batch.size(1) - 1;
                        INDArray oldLogProbs = computeStudentTargetLogProbs(retrofitted, batch);
                        INDArray advantages = Nd4j.ones(DataType.FLOAT, bs, shiftLen);
                        try {
                            LastKVPostTrainingPipeline.OpdStepMetrics m = pipeline.opdRlStep(batch, oldLogProbs, advantages, opdLoss);
                            cur++;
                            totalSteps++;
                            if (Double.isNaN(initialLoss)) initialLoss = m.getLoss();
                            finalLoss = m.getLoss();
                            lastOpdLoss = m.getOpdLoss();
                            lastAdapterGradNorm = m.getAdapterGradNorm();
                            double basePct = runDistill ? 62.0 : 32.0;
                            double spanPct = runDistill ? 22.0 : 50.0;
                            Map<String, Object> extra = new LinkedHashMap<>();
                            extra.put("pgLoss", m.getPgLoss());
                            extra.put("opdLoss", m.getOpdLoss());
                            extra.put("klK3", m.getKlK3());
                            extra.put("meanRatio", m.getMeanRatio());
                            extra.put("adapterGradNorm", m.getAdapterGradNorm());
                            extra.put("kvCompressionRatio", memReport.getCompressionRatio());
                            reporter.metrics(ep + 1, epochs, totalSteps, planned, m.getLoss(), lr, basePct + spanPct * cur / planned, extra);
                        } finally {
                            ModelWorkflowSubprocessMain.closeQuietly(oldLogProbs);
                            ModelWorkflowSubprocessMain.closeQuietly(advantages);
                        }
                    }
                }
            }

            for (INDArray b : batches) {
                ModelWorkflowSubprocessMain.closeQuietly(b);
            }

            Path outputDir = ModelWorkflowSubprocessMain.requireOutputDir(args);
            String outputModelId = ModelWorkflowSubprocessMain.defaultOutputId(args, "-lastkv");
            reporter.phase("SAVING", 88.0, "Exporting LastKV checkpoint & catalog artifact " + outputModelId);

            // 1. Export native LastKV checkpoint (lastkv_config.json + lastkv_alphas.bin + backbone_weights.bin)
            pipeline.exportCheckpoint(outputDir);

            // 2. Sync updated backbone tensors back into base SameDiff graph so catalog serving/merging sees them
            syncBackboneIntoSameDiff(baseModel, retrofitted.getBackboneParams());
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            baseModel.save(savedModelPath.toFile(), false);

            List<String> copiedAssets = new ArrayList<>(ModelWorkflowSubprocessMain.copyCompanionAssets(
                    args.baseModelDir(), modelFile.getParentFile(), args.tokenizerPath(), outputDir));
            copiedAssets.add("lastkv_config.json");
            copiedAssets.add("lastkv_alphas.bin");
            copiedAssets.add("backbone_weights.bin");

            Map<String, Object> metrics = new LinkedHashMap<>();
            if (Double.isFinite(initialLoss)) metrics.put("initialLoss", initialLoss);
            if (Double.isFinite(finalLoss)) metrics.put("finalLoss", finalLoss);
            if (Double.isFinite(lastKlLoss)) metrics.put("klLoss", lastKlLoss);
            if (Double.isFinite(lastCeLoss)) metrics.put("ceLoss", lastCeLoss);
            if (Double.isFinite(lastOpdLoss)) metrics.put("opdLoss", lastOpdLoss);
            if (Double.isFinite(lastAdapterGradNorm)) metrics.put("adapterGradNorm", lastAdapterGradNorm);
            metrics.put("stepsCompleted", totalSteps);
            metrics.put("epochsCompleted", epochs);
            metrics.put("kvCompressionRatio", memReport.getCompressionRatio());
            metrics.put("fullKvBytes", memReport.getFullKvBytes());
            metrics.put("lastKvBytes", memReport.getLastKvBytes());
            metrics.put("numLayers", memReport.getNumLayers());
            metrics.put("numDonorLayers", memReport.getNumDonorLayers());
            metrics.put("donorLayers", memReport.getDonorLayers());

            Map<String, Object> configSummary = new LinkedHashMap<>(kvConfig.toMap());
            configSummary.put("stage", stage);
            configSummary.put("learningRate", lr);
            configSummary.put("epochs", epochs);
            configSummary.put("batchSize", batchSize);

            Path manifestPath = ModelWorkflowSubprocessMain.writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "LASTKV", "MODEL", true,
                    outputDir, savedModelPath, ModelWorkflowSubprocessMain.datasetSummary(args, batches.size()),
                    configSummary, metrics, copiedAssets);

            return ModelWorkflowSubprocessMain.buildCompletionResult(
                    outputModelId, "LASTKV", "MODEL", true, outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            ModelWorkflowSubprocessMain.closeQuietly(tokenizer);
            ModelWorkflowSubprocessMain.closeQuietly(baseModel);
        }
    }

    // ==================== LastKV Nullspace Model Merge ====================

    static Map<String, Object> executeLastKvMerge(ModelWorkflowSubprocessArgs args,
                                                  ModelWorkflowProgressReporter reporter) throws Exception {
        File baseFile = ModelWorkflowSubprocessMain.requireModelFile(args.baseModelPath(), "baseModelPath");
        Map<String, Object> opts = safeMap(args.options());
        Map<String, Object> mergeCfg = mergeConfigMap(opts, "lastkvConfig", null);

        String primaryPath = ModelWorkflowSubprocessMain.firstNonBlank(
                args.teacherModelPath(),
                ModelWorkflowSubprocessMain.stringVal(mergeCfg, "primaryModelPath", null),
                ModelWorkflowSubprocessMain.stringVal(opts, "primaryModelPath", null));
        String secondaryPath = ModelWorkflowSubprocessMain.firstNonBlank(
                args.rewardModelPath(),
                ModelWorkflowSubprocessMain.stringVal(mergeCfg, "secondaryModelPath", null),
                ModelWorkflowSubprocessMain.stringVal(opts, "secondaryModelPath", null));

        File primaryFile = ModelWorkflowSubprocessMain.requireModelFile(primaryPath, "primaryModelPath (teacherModelId)");
        File secondaryFile = ModelWorkflowSubprocessMain.requireModelFile(secondaryPath, "secondaryModelPath (rewardModelId)");

        int rankK = ModelWorkflowSubprocessMain.positiveInt(mergeCfg, "rankK",
                ModelWorkflowSubprocessMain.positiveInt(opts, "rankK", 16));
        double primaryScale = ModelWorkflowSubprocessMain.positiveDouble(mergeCfg, "primaryScale",
                ModelWorkflowSubprocessMain.positiveDouble(opts, "primaryScale", 1.0));
        double secondaryScale = ModelWorkflowSubprocessMain.positiveDouble(mergeCfg, "secondaryScale",
                ModelWorkflowSubprocessMain.positiveDouble(opts, "secondaryScale", 1.0));
        double busEmaWeight = ModelWorkflowSubprocessMain.nonNegativeDouble(mergeCfg, "busEmaWeight",
                ModelWorkflowSubprocessMain.nonNegativeDouble(opts, "busEmaWeight", 0.75));

        reporter.phase("LOADING", 15.0, "Loading base, primary, and secondary specialist models for LastKV nullspace merge");
        SameDiff baseModel = SameDiff.load(baseFile, true);
        SameDiff primaryModel = SameDiff.load(primaryFile, true);
        SameDiff secondaryModel = SameDiff.load(secondaryFile, true);
        try {
            reporter.phase("MERGING", 50.0, String.format(Locale.ROOT,
                    "Merging specialists via randomized-SVD nullspace grafting (rankK=%d, primaryScale=%.2f, secondaryScale=%.2f, busEma=%.2f)",
                    rankK, primaryScale, secondaryScale, busEmaWeight));
            int updatedCount = LastKVModelMerger.mergeSameDiffModels(
                    baseModel, primaryModel, secondaryModel, baseModel,
                    rankK, primaryScale, secondaryScale, busEmaWeight);

            Path outputDir = ModelWorkflowSubprocessMain.requireOutputDir(args);
            String outputModelId = ModelWorkflowSubprocessMain.defaultOutputId(args, "-lastkv-merged");
            reporter.phase("SAVING", 85.0, "Saving nullspace-merged model " + outputModelId);
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            baseModel.save(savedModelPath.toFile(), false);

            List<String> copiedAssets = ModelWorkflowSubprocessMain.copyCompanionAssets(
                    args.baseModelDir(), baseFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("mergedVariables", updatedCount);
            metrics.put("totalParameters", ModelWorkflowSubprocessMain.countParameters(baseModel));
            metrics.put("rankK", rankK);
            metrics.put("primaryScale", primaryScale);
            metrics.put("secondaryScale", secondaryScale);
            metrics.put("busEmaWeight", busEmaWeight);

            Map<String, Object> configSummary = new LinkedHashMap<>();
            configSummary.put("baseModelId", args.baseModelId());
            configSummary.put("primaryModelId", args.teacherModelId());
            configSummary.put("secondaryModelId", args.rewardModelId());
            configSummary.put("rankK", rankK);
            configSummary.put("primaryScale", primaryScale);
            configSummary.put("secondaryScale", secondaryScale);
            configSummary.put("busEmaWeight", busEmaWeight);

            Path manifestPath = ModelWorkflowSubprocessMain.writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "LASTKV_MERGE", "MODEL", true,
                    outputDir, savedModelPath, Collections.emptyMap(), configSummary, metrics, copiedAssets);

            return ModelWorkflowSubprocessMain.buildCompletionResult(
                    outputModelId, "LASTKV_MERGE", "MODEL", true, outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            ModelWorkflowSubprocessMain.closeQuietly(secondaryModel);
            ModelWorkflowSubprocessMain.closeQuietly(primaryModel);
            ModelWorkflowSubprocessMain.closeQuietly(baseModel);
        }
    }

    // ==================== VLM Fine-Tuning ====================

    static Map<String, Object> executeVlmFineTune(ModelWorkflowSubprocessArgs args,
                                                  ModelWorkflowProgressReporter reporter) throws Exception {
        File decoderFile = ModelWorkflowSubprocessMain.requireModelFile(args.baseModelPath(), "baseModelPath");
        if (args.datasetPath() == null || args.datasetPath().isBlank()) {
            throw new IllegalArgumentException("datasetPath is required for VLM_FINETUNE");
        }
        Map<String, Object> opts = safeMap(args.options());
        Map<String, Object> vlmCfg = mergeConfigMap(opts, "vlmConfig", null);
        Map<String, Object> trainCfg = safeMap(args.trainingConfig());

        boolean freezeVision = ModelWorkflowSubprocessMain.boolVal(vlmCfg, "freezeVisionEncoder", true);
        boolean trainProjector = ModelWorkflowSubprocessMain.boolVal(vlmCfg, "trainProjector", true);
        int imageSize = ModelWorkflowSubprocessMain.positiveInt(vlmCfg, "imageSize", 224);
        int patchSize = ModelWorkflowSubprocessMain.positiveInt(vlmCfg, "patchSize", 14);
        int epochs = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "epochs", 1);
        double lr = ModelWorkflowSubprocessMain.positiveDouble(trainCfg, "learningRate", 2e-5);
        int gradAccum = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "gradientAccumulationSteps", 1);
        double weightDecay = ModelWorkflowSubprocessMain.nonNegativeDouble(trainCfg, "weightDecay", 0.01);
        double maxGradNorm = ModelWorkflowSubprocessMain.nonNegativeDouble(trainCfg, "maxGradNorm", 1.0);
        int maxSeqLen = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "maxSeqLength", 512);
        String peftType = ModelWorkflowSubprocessMain.resolvePeftType(args);
        boolean useLora = peftType != null && !"NONE".equals(peftType) && !"FULL".equals(peftType);

        reporter.phase("LOADING", 12.0, "Loading VLM decoder (and optional vision encoder): " + decoderFile.getName());
        SameDiff decoder = SameDiff.load(decoderFile, true);
        SameDiff visionEncoder = loadOptionalVisionEncoder(vlmCfg, opts, decoderFile.getParentFile());
        Tokenizer tokenizer = ModelWorkflowSubprocessMain.tryLoadTokenizer(
                args.tokenizerPath(), args.baseModelDir(), decoderFile.getParentFile());
        try {
            LoraConfig llmLora = null;
            if (useLora) {
                PeftConfig pc = ModelWorkflowSubprocessMain.buildPeftConfig("LORA", args.peftConfig(), decoder);
                if (pc instanceof LoraConfig lc) {
                    llmLora = lc;
                }
            }
            int effImageRes = Math.max(patchSize, (imageSize / patchSize) * patchSize);
            int maxImageTokens = (effImageRes / patchSize) * (effImageRes / patchSize);

            VlmFineTuneConfig fineTuneConfig = VlmFineTuneConfig.builder()
                    .freezeVisionEncoder(freezeVision)
                    .trainProjector(trainProjector)
                    .llmLoraConfig(llmLora)
                    .imageResolution(effImageRes)
                    .patchSize(patchSize)
                    .maxImageTokens(maxImageTokens)
                    .build();

            ChatTemplate chatTemplate = parseChatTemplate(ModelWorkflowSubprocessMain.stringVal(trainCfg, "chatTemplate", "CHATML"));
            VlmTrainingConfig trainingConfig = VlmTrainingConfig.builder()
                    .learningRate(lr)
                    .numEpochs(epochs)
                    .gradientAccumulationSteps(gradAccum)
                    .weightDecay(weightDecay)
                    .maxGradNorm(maxGradNorm)
                    .maxSeqLength(maxSeqLen)
                    .imageSize(effImageRes)
                    .patchSize(patchSize)
                    .computeDataType(DataType.FLOAT)
                    .chatTemplate(chatTemplate)
                    .build();

            File datasetFile = new File(args.datasetPath());
            String mediaRoot = ModelWorkflowSubprocessMain.firstNonBlank(
                    ModelWorkflowSubprocessMain.stringVal(vlmCfg, "mediaRootDir", null),
                    ModelWorkflowSubprocessMain.stringVal(opts, "mediaRootDir", null));
            File mediaRootDir = mediaRoot != null ? new File(mediaRoot) : datasetFile.getParentFile();

            reporter.phase("DATASET", 28.0, "Loading VLM multimodal dataset via DL4J VlmDatasetLoader");
            List<VlmTrainingExample> examples = VlmDatasetLoader.load(datasetFile, mediaRootDir, null, effImageRes);
            if (examples.isEmpty()) {
                throw new IllegalArgumentException("VLM dataset produced 0 training examples: " + args.datasetPath());
            }

            reporter.phase("TRAINING", 42.0, String.format(Locale.ROOT,
                    "Training VLM pipeline on %d example(s) (epochs=%d, imageSize=%d, freezeVision=%s, lora=%s)",
                    examples.size(), epochs, effImageRes, freezeVision, useLora));

            VlmTrainingPipeline pipeline = VlmTrainingPipeline.create(visionEncoder, decoder, fineTuneConfig, trainingConfig);
            if (tokenizer != null) {
                pipeline.withTokenizer(tokenizer);
            }
            pipeline.train(examples);

            Path outputDir = ModelWorkflowSubprocessMain.requireOutputDir(args);
            String outputModelId = ModelWorkflowSubprocessMain.defaultOutputId(args, "-vlm-finetuned");
            reporter.phase("SAVING", 85.0, "Merging and saving VLM model " + outputModelId);
            SameDiff exported = args.effectiveMergeAdapter() ? pipeline.mergeAndExport() : pipeline.getTrainedDecoder();
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            exported.save(savedModelPath.toFile(), false);

            List<String> copiedAssets = ModelWorkflowSubprocessMain.copyCompanionAssets(
                    args.baseModelDir(), decoderFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("examplesTrained", examples.size());
            metrics.put("epochsCompleted", epochs);
            metrics.put("imageSize", effImageRes);
            metrics.put("visionEncoderAttached", visionEncoder != null);
            metrics.put("totalParameters", ModelWorkflowSubprocessMain.countParameters(exported));

            Map<String, Object> configSummary = new LinkedHashMap<>(trainCfg);
            configSummary.put("freezeVisionEncoder", freezeVision);
            configSummary.put("trainProjector", trainProjector);
            configSummary.put("imageSize", effImageRes);
            configSummary.put("patchSize", patchSize);
            configSummary.put("peftType", useLora ? "LORA" : "FULL");

            Path manifestPath = ModelWorkflowSubprocessMain.writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "VLM_FINETUNE", "MODEL", true,
                    outputDir, savedModelPath, ModelWorkflowSubprocessMain.datasetSummary(args, examples.size()),
                    configSummary, metrics, copiedAssets);

            return ModelWorkflowSubprocessMain.buildCompletionResult(
                    outputModelId, "VLM_FINETUNE", "MODEL", true, outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            ModelWorkflowSubprocessMain.closeQuietly(tokenizer);
            ModelWorkflowSubprocessMain.closeQuietly(visionEncoder);
            ModelWorkflowSubprocessMain.closeQuietly(decoder);
        }
    }

    // ==================== ASR Fine-Tuning (SEQ2SEQ / CTC) ====================

    static Map<String, Object> executeAsrFineTune(ModelWorkflowSubprocessArgs args,
                                                  ModelWorkflowProgressReporter reporter) throws Exception {
        File modelFile = ModelWorkflowSubprocessMain.requireModelFile(args.baseModelPath(), "baseModelPath");
        if (args.datasetPath() == null || args.datasetPath().isBlank()) {
            throw new IllegalArgumentException("datasetPath is required for ASR_FINETUNE");
        }
        Map<String, Object> opts = safeMap(args.options());
        Map<String, Object> asrCfg = mergeConfigMap(opts, "asrConfig", null);
        Map<String, Object> trainCfg = safeMap(args.trainingConfig());

        String objRaw = ModelWorkflowSubprocessMain.stringVal(asrCfg, "objective", "SEQ2SEQ").toUpperCase(Locale.ROOT);
        AsrTrainingConfig.Objective objective = "CTC".equals(objRaw)
                ? AsrTrainingConfig.Objective.CTC
                : AsrTrainingConfig.Objective.SEQ2SEQ;
        int sampleRate = ModelWorkflowSubprocessMain.positiveInt(asrCfg, "sampleRate", 16000);
        int numMelBins = ModelWorkflowSubprocessMain.positiveInt(asrCfg, "numMelBins", 80);
        boolean freezeEncoder = ModelWorkflowSubprocessMain.boolVal(asrCfg, "freezeAudioEncoder", false);
        int epochs = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "epochs", 1);
        int batchSize = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "batchSize", 2);
        double lr = ModelWorkflowSubprocessMain.positiveDouble(trainCfg, "learningRate", 1e-4);
        int maxLabelLen = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "maxSeqLength", 256);
        String peftType = ModelWorkflowSubprocessMain.resolvePeftType(args);
        boolean usePeft = peftType != null && !"NONE".equals(peftType) && !"FULL".equals(peftType);

        reporter.phase("LOADING", 12.0, "Loading ASR model: " + modelFile.getName());
        SameDiff sd = SameDiff.load(modelFile, true);
        Tokenizer tokenizer = ModelWorkflowSubprocessMain.tryLoadTokenizer(
                args.tokenizerPath(), args.baseModelDir(), modelFile.getParentFile());
        try {
            PeftConfig peftConfig = usePeft ? ModelWorkflowSubprocessMain.buildPeftConfig(peftType, args.peftConfig(), sd) : null;
            AsrTrainingConfig config = AsrTrainingConfig.builder()
                    .objective(objective)
                    .sampleRate(sampleRate)
                    .numMelBins(numMelBins)
                    .freezeAudioEncoder(freezeEncoder)
                    .learningRate(lr)
                    .numEpochs(epochs)
                    .batchSize(batchSize)
                    .maxLabelLength(Math.max(4, maxLabelLen))
                    .computeDataType(DataType.FLOAT)
                    .peftConfig(peftConfig)
                    .build();

            File datasetSource = new File(args.datasetPath());
            String audioRoot = ModelWorkflowSubprocessMain.firstNonBlank(
                    ModelWorkflowSubprocessMain.stringVal(asrCfg, "audioRootDir", null),
                    ModelWorkflowSubprocessMain.stringVal(opts, "audioRootDir", null));
            File audioRootDir = audioRoot != null ? new File(audioRoot)
                    : (datasetSource.isDirectory() ? datasetSource : datasetSource.getParentFile());

            reporter.phase("DATASET", 28.0, "Loading ASR audio dataset via DL4J AsrDatasetLoader");
            List<AsrTrainingExample> examples = AsrDatasetLoader.load(datasetSource, audioRootDir, sampleRate);
            if (examples.isEmpty()) {
                throw new IllegalArgumentException("ASR dataset produced 0 training examples: " + args.datasetPath());
            }

            reporter.phase("TRAINING", 42.0, String.format(Locale.ROOT,
                    "Training ASR pipeline (%s) on %d audio example(s) (sr=%d, mels=%d, epochs=%d)",
                    objective, examples.size(), sampleRate, numMelBins, epochs));

            AsrTrainingPipeline pipeline = AsrTrainingPipeline.create(sd, config);
            if (tokenizer != null) {
                pipeline.withTokenizer(tokenizer);
            }
            pipeline.train(examples);

            Path outputDir = ModelWorkflowSubprocessMain.requireOutputDir(args);
            String outputModelId = ModelWorkflowSubprocessMain.defaultOutputId(args, "-asr-finetuned");
            reporter.phase("SAVING", 85.0, "Saving fine-tuned ASR model " + outputModelId);
            SameDiff exported = args.effectiveMergeAdapter() ? pipeline.mergeAndExport() : pipeline.getModel();
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            exported.save(savedModelPath.toFile(), false);

            List<String> copiedAssets = ModelWorkflowSubprocessMain.copyCompanionAssets(
                    args.baseModelDir(), modelFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("examplesTrained", examples.size());
            metrics.put("epochsCompleted", epochs);
            metrics.put("objective", objective.name());
            metrics.put("sampleRate", sampleRate);
            metrics.put("numMelBins", numMelBins);
            metrics.put("totalParameters", ModelWorkflowSubprocessMain.countParameters(exported));

            Map<String, Object> configSummary = new LinkedHashMap<>(trainCfg);
            configSummary.put("objective", objective.name());
            configSummary.put("sampleRate", sampleRate);
            configSummary.put("numMelBins", numMelBins);
            configSummary.put("freezeAudioEncoder", freezeEncoder);
            configSummary.put("peftType", usePeft ? peftType : "FULL");

            Path manifestPath = ModelWorkflowSubprocessMain.writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "ASR_FINETUNE", "MODEL", true,
                    outputDir, savedModelPath, ModelWorkflowSubprocessMain.datasetSummary(args, examples.size()),
                    configSummary, metrics, copiedAssets);

            return ModelWorkflowSubprocessMain.buildCompletionResult(
                    outputModelId, "ASR_FINETUNE", "MODEL", true, outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            ModelWorkflowSubprocessMain.closeQuietly(tokenizer);
            ModelWorkflowSubprocessMain.closeQuietly(sd);
        }
    }

    // ==================== TTS Fine-Tuning ====================

    static Map<String, Object> executeTtsFineTune(ModelWorkflowSubprocessArgs args,
                                                  ModelWorkflowProgressReporter reporter) throws Exception {
        File modelFile = ModelWorkflowSubprocessMain.requireModelFile(args.baseModelPath(), "baseModelPath");
        if (args.datasetPath() == null || args.datasetPath().isBlank()) {
            throw new IllegalArgumentException("datasetPath is required for TTS_FINETUNE");
        }
        Map<String, Object> opts = safeMap(args.options());
        Map<String, Object> ttsCfg = mergeConfigMap(opts, "ttsConfig", null);
        Map<String, Object> trainCfg = safeMap(args.trainingConfig());

        int sampleRate = ModelWorkflowSubprocessMain.positiveInt(ttsCfg, "sampleRate", 22050);
        int numMelBins = ModelWorkflowSubprocessMain.positiveInt(ttsCfg, "numMelBins", 80);
        int fftSize = ModelWorkflowSubprocessMain.positiveInt(ttsCfg, "fftSize", 1024);
        int hopLength = ModelWorkflowSubprocessMain.positiveInt(ttsCfg, "hopLength", 256);
        int epochs = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "epochs", 1);
        int batchSize = ModelWorkflowSubprocessMain.positiveInt(trainCfg, "batchSize", 2);
        double lr = ModelWorkflowSubprocessMain.positiveDouble(trainCfg, "learningRate", 1e-4);
        String peftType = ModelWorkflowSubprocessMain.resolvePeftType(args);
        boolean usePeft = peftType != null && !"NONE".equals(peftType) && !"FULL".equals(peftType);

        reporter.phase("LOADING", 12.0, "Loading TTS model: " + modelFile.getName());
        SameDiff sd = SameDiff.load(modelFile, true);
        Tokenizer tokenizer = ModelWorkflowSubprocessMain.tryLoadTokenizer(
                args.tokenizerPath(), args.baseModelDir(), modelFile.getParentFile());
        try {
            PeftConfig peftConfig = usePeft ? ModelWorkflowSubprocessMain.buildPeftConfig(peftType, args.peftConfig(), sd) : null;
            TtsFineTuneConfig fineTuneConfig = TtsFineTuneConfig.builder()
                    .sampleRate(sampleRate)
                    .numMelBins(numMelBins)
                    .fftSize(fftSize)
                    .hopLength(hopLength)
                    .winLength(fftSize)
                    .fMax(Math.min(8000.0, sampleRate / 2.0))
                    .build();

            TtsTrainingConfig trainingConfig = TtsTrainingConfig.builder()
                    .learningRate(lr)
                    .numEpochs(epochs)
                    .batchSize(batchSize)
                    .warmupSteps(Math.max(1, ModelWorkflowSubprocessMain.positiveInt(trainCfg, "warmupSteps", 5)))
                    .computeDataType(DataType.FLOAT)
                    .peftConfig(peftConfig)
                    .build();

            File datasetSource = new File(args.datasetPath());
            reporter.phase("DATASET", 28.0, "Loading TTS dataset via DL4J TtsDatasetLoader");
            List<TtsTrainingExample> examples = TtsDatasetLoader.load(datasetSource, sampleRate);
            if (examples.isEmpty()) {
                throw new IllegalArgumentException("TTS dataset produced 0 training examples: " + args.datasetPath());
            }

            reporter.phase("TRAINING", 42.0, String.format(Locale.ROOT,
                    "Training TTS pipeline on %d utterance(s) (sr=%d, mels=%d, epochs=%d)",
                    examples.size(), sampleRate, numMelBins, epochs));

            TtsTrainingPipeline pipeline = TtsTrainingPipeline.create(sd, fineTuneConfig, trainingConfig);
            if (tokenizer != null) {
                pipeline.withTokenizer(tokenizer);
            }
            pipeline.train(examples);

            Path outputDir = ModelWorkflowSubprocessMain.requireOutputDir(args);
            String outputModelId = ModelWorkflowSubprocessMain.defaultOutputId(args, "-tts-finetuned");
            reporter.phase("SAVING", 85.0, "Saving fine-tuned TTS model " + outputModelId);
            SameDiff exported = args.effectiveMergeAdapter() ? pipeline.mergeAndExport() : sd;
            Path savedModelPath = outputDir.resolve(outputModelId + "." + args.effectiveSaveFormat());
            exported.save(savedModelPath.toFile(), false);

            List<String> copiedAssets = ModelWorkflowSubprocessMain.copyCompanionAssets(
                    args.baseModelDir(), modelFile.getParentFile(), args.tokenizerPath(), outputDir);

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("examplesTrained", examples.size());
            metrics.put("epochsCompleted", epochs);
            metrics.put("sampleRate", sampleRate);
            metrics.put("numMelBins", numMelBins);
            metrics.put("totalParameters", ModelWorkflowSubprocessMain.countParameters(exported));

            Map<String, Object> configSummary = new LinkedHashMap<>(trainCfg);
            configSummary.put("sampleRate", sampleRate);
            configSummary.put("numMelBins", numMelBins);
            configSummary.put("fftSize", fftSize);
            configSummary.put("hopLength", hopLength);
            configSummary.put("peftType", usePeft ? peftType : "FULL");

            Path manifestPath = ModelWorkflowSubprocessMain.writeArtifactManifest(
                    args.jobId(), args.baseModelId(), outputModelId, "TTS_FINETUNE", "MODEL", true,
                    outputDir, savedModelPath, ModelWorkflowSubprocessMain.datasetSummary(args, examples.size()),
                    configSummary, metrics, copiedAssets);

            return ModelWorkflowSubprocessMain.buildCompletionResult(
                    outputModelId, "TTS_FINETUNE", "MODEL", true, outputDir, savedModelPath, manifestPath, metrics, copiedAssets);
        } finally {
            ModelWorkflowSubprocessMain.closeQuietly(tokenizer);
            ModelWorkflowSubprocessMain.closeQuietly(sd);
        }
    }

    // ==================== Helpers ====================

    private static LastKVRetrofittedModel.CausalLMSpec resolveCausalLmSpec(SameDiff sd,
                                                                            Path modelDir,
                                                                            Map<String, Object> cfg) {
        int vocabSize = ModelWorkflowSubprocessMain.positiveInt(cfg, "vocabSize", 0);
        int hiddenSize = ModelWorkflowSubprocessMain.positiveInt(cfg, "hiddenSize", 0);
        int intermediateSize = ModelWorkflowSubprocessMain.positiveInt(cfg, "intermediateSize", 0);
        int numLayers = ModelWorkflowSubprocessMain.positiveInt(cfg, "numLayers", 0);
        int numQHeads = ModelWorkflowSubprocessMain.positiveInt(cfg, "numQHeads", 0);
        int numKvHeads = ModelWorkflowSubprocessMain.positiveInt(cfg, "numKvHeads", 0);
        int headDim = ModelWorkflowSubprocessMain.positiveInt(cfg, "headDim", 0);
        double ropeTheta = ModelWorkflowSubprocessMain.positiveDouble(cfg, "ropeTheta", 10000.0);
        double rmsNormEps = ModelWorkflowSubprocessMain.positiveDouble(cfg, "rmsNormEps", 1e-6);

        if (modelDir != null && Files.isRegularFile(modelDir.resolve("config.json"))) {
            try {
                JsonNode hf = MAPPER.readTree(modelDir.resolve("config.json").toFile());
                if (vocabSize <= 0) vocabSize = hf.path("vocab_size").asInt(0);
                if (hiddenSize <= 0) hiddenSize = hf.path("hidden_size").asInt(0);
                if (intermediateSize <= 0) intermediateSize = hf.path("intermediate_size").asInt(0);
                if (numLayers <= 0) numLayers = hf.path("num_hidden_layers").asInt(0);
                if (numQHeads <= 0) numQHeads = hf.path("num_attention_heads").asInt(0);
                if (numKvHeads <= 0) numKvHeads = hf.path("num_key_value_heads").asInt(0);
                if (headDim <= 0) headDim = hf.path("head_dim").asInt(0);
                if (hf.has("rope_theta") && hf.get("rope_theta").isNumber()) {
                    ropeTheta = hf.get("rope_theta").asDouble(ropeTheta);
                }
                if (hf.has("rms_norm_eps") && hf.get("rms_norm_eps").isNumber()) {
                    rmsNormEps = hf.get("rms_norm_eps").asDouble(rmsNormEps);
                }
            } catch (Exception ignored) {
                // Fall back to weight inspection below.
            }
        }

        // Infer missing architecture dimensions from SameDiff weights
        int maxLayerIdx = -1;
        for (SDVariable v : sd.variables()) {
            String name = v.name();
            long[] shape = v.getArr() != null ? v.getArr().shape() : v.getShape();
            if (shape == null) continue;
            if ((name.contains("embed_tokens") || name.equals("lm_head.weight")) && shape.length == 2) {
                if (vocabSize <= 0) vocabSize = (int) shape[0];
                if (hiddenSize <= 0) hiddenSize = (int) shape[1];
            }
            if (name.contains("layers.")) {
                int idxStart = name.indexOf("layers.") + 7;
                int idxEnd = name.indexOf('.', idxStart);
                if (idxEnd > idxStart) {
                    try {
                        maxLayerIdx = Math.max(maxLayerIdx, Integer.parseInt(name.substring(idxStart, idxEnd)));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            if (intermediateSize <= 0 && (name.contains("gate_proj.weight") || name.contains("up_proj.weight")) && shape.length == 2) {
                intermediateSize = (int) shape[0];
            }
        }
        if (numLayers <= 0) numLayers = maxLayerIdx >= 0 ? (maxLayerIdx + 1) : 2;
        if (vocabSize <= 0) vocabSize = 256;
        if (hiddenSize <= 0) hiddenSize = 64;
        if (intermediateSize <= 0) intermediateSize = hiddenSize * 2;
        if (numQHeads <= 0) numQHeads = Math.max(1, hiddenSize >= 64 ? 4 : 2);
        if (numKvHeads <= 0) numKvHeads = Math.max(1, Math.min(numQHeads, 2));
        if (headDim <= 0) headDim = Math.max(1, hiddenSize / numQHeads);

        return LastKVRetrofittedModel.CausalLMSpec.builder()
                .vocabSize(vocabSize)
                .hiddenSize(hiddenSize)
                .intermediateSize(intermediateSize)
                .numLayers(numLayers)
                .numQHeads(numQHeads)
                .numKvHeads(numKvHeads)
                .headDim(headDim)
                .ropeTheta(ropeTheta)
                .rmsNormEps(rmsNormEps)
                .build();
    }

    private static LastKVConfig buildLastKvConfig(LastKVRetrofittedModel.CausalLMSpec spec, Map<String, Object> cfg) {
        String modeStr = ModelWorkflowSubprocessMain.stringVal(cfg, "mode", "SLIDING_1C");
        String adapterStr = ModelWorkflowSubprocessMain.stringVal(cfg, "adapterMode", "MKMV");
        String execStr = ModelWorkflowSubprocessMain.stringVal(cfg, "executionMode", "AUTO");
        int numLayers = spec.getNumLayers();
        List<Integer> donors = parseDonorLayers(cfg.get("donorLayerIds"), numLayers);

        LastKVConfig.LastKVConfigBuilder b = LastKVConfig.builder()
                .mode(LastKVConfig.Mode.fromWireName(modeStr))
                .numLayers(numLayers)
                .donorLayerIds(donors)
                .chunkSize(ModelWorkflowSubprocessMain.positiveInt(cfg, "chunkSize", 64))
                .sinkTokens((int) Math.max(0, Math.round(ModelWorkflowSubprocessMain.nonNegativeDouble(cfg, "sinkTokens", 0))))
                .adapterMode(LastKVConfig.AdapterMode.fromWireName(adapterStr))
                .dynRank((int) Math.max(0, Math.round(ModelWorkflowSubprocessMain.nonNegativeDouble(cfg, "dynRank", 0))))
                .gatedDyn(ModelWorkflowSubprocessMain.boolVal(cfg, "gatedDyn", false))
                .viRmsNorm(ModelWorkflowSubprocessMain.boolVal(cfg, "viRmsNorm", true))
                .executionMode(LastKVConfig.ExecutionMode.fromWireName(execStr))
                .freezeBackboneMlp(ModelWorkflowSubprocessMain.boolVal(cfg, "freezeBackboneMlp", false))
                .ceChunkTokens(ModelWorkflowSubprocessMain.positiveInt(cfg, "ceChunkTokens", 2048));

        if (cfg.get("blendRatio") instanceof Number n) {
            b.blendRatio(n.doubleValue());
        } else if (cfg.get("blendRatio") instanceof String s && !s.isBlank()) {
            try {
                b.blendRatio(Double.parseDouble(s.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return b.build();
    }

    private static List<Integer> parseDonorLayers(Object raw, int numLayers) {
        List<Integer> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Number n) {
                    int idx = n.intValue();
                    if (idx >= 0 && idx < numLayers) out.add(idx);
                } else if (o != null) {
                    try {
                        int idx = Integer.parseInt(String.valueOf(o).trim());
                        if (idx >= 0 && idx < numLayers) out.add(idx);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split(",")) {
                try {
                    int idx = Integer.parseInt(part.trim());
                    if (idx >= 0 && idx < numLayers) out.add(idx);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (out.isEmpty()) {
            out.add(Math.max(0, numLayers - 1));
        }
        return out;
    }

    private static List<INDArray> loadLastKvTokenBatches(ModelWorkflowSubprocessArgs args,
                                                         Tokenizer tokenizer,
                                                         Path modelDir,
                                                         int maxSeqLen,
                                                         int batchSize,
                                                         int maxSamples,
                                                         int vocabSize) throws IOException {
        if (args.datasetPath() == null || args.datasetPath().isBlank()) {
            return Collections.emptyList();
        }
        PostTrainData.TemplateStyle style = PostTrainData.resolveTemplateStyle(
                ModelWorkflowSubprocessMain.stringVal(safeMap(args.trainingConfig()), "chatTemplate", "AUTO"),
                modelDir);
        PostTrainData.SplitResult<PostTrainData.TokenizedSample> split = PostTrainData.prepareSftDataset(
                Path.of(args.datasetPath()), tokenizer, style, Math.max(8, maxSeqLen),
                false, true, 0.0, maxSamples, 42L);
        List<PostTrainData.TokenizedSample> samples = split.train();
        if (samples.isEmpty()) {
            return Collections.emptyList();
        }
        int step = Math.max(1, batchSize);
        int modVocab = Math.max(2, vocabSize);
        List<INDArray> out = new ArrayList<>();
        for (int i = 0; i < samples.size(); i += step) {
            int end = Math.min(samples.size(), i + step);
            int rows = end - i;
            int seqLen = 2;
            for (int r = i; r < end; r++) {
                seqLen = Math.max(seqLen, samples.get(r).inputIds().length + 1);
            }
            seqLen = Math.min(seqLen, Math.max(4, maxSeqLen));
            int[][] mat = new int[rows][seqLen];
            for (int r = 0; r < rows; r++) {
                PostTrainData.TokenizedSample s = samples.get(i + r);
                int[] in = s.inputIds();
                int[] tgt = s.targetIds();
                for (int t = 0; t < Math.min(in.length, seqLen); t++) {
                    mat[r][t] = Math.floorMod(in[t], modVocab);
                }
                if (in.length < seqLen && tgt.length > 0) {
                    mat[r][in.length] = Math.floorMod(tgt[tgt.length - 1], modVocab);
                }
            }
            out.add(Nd4j.createFromArray(mat).castTo(DataType.INT32));
        }
        return out;
    }

    private static INDArray computeStudentTargetLogProbs(LastKVRetrofittedModel model, INDArray inputIds) {
        long bs = inputIds.size(0);
        long seqLen = inputIds.size(1);
        long shiftLen = seqLen - 1;
        INDArray logits = model.forwardLogits(inputIds, false);
        try {
            INDArray shiftLogits = logits.get(NDArrayIndex.all(), NDArrayIndex.interval(0, shiftLen), NDArrayIndex.all()).castTo(DataType.FLOAT);
            INDArray logProbs = Nd4j.nn().logSoftmax(shiftLogits, -1);
            float[][] out = new float[(int) bs][(int) shiftLen];
            for (int b = 0; b < bs; b++) {
                for (int t = 0; t < shiftLen; t++) {
                    int tgt = inputIds.getInt(b, t + 1);
                    int v = Math.max(0, Math.min((int) logProbs.size(2) - 1, tgt));
                    out[b][t] = logProbs.getFloat(b, t, v);
                }
            }
            return Nd4j.create(out).castTo(DataType.FLOAT);
        } finally {
            ModelWorkflowSubprocessMain.closeQuietly(logits);
        }
    }

    private static void syncBackboneIntoSameDiff(SameDiff target, Map<String, INDArray> backboneParams) {
        if (target == null || backboneParams == null) return;
        for (Map.Entry<String, INDArray> e : backboneParams.entrySet()) {
            SDVariable v = target.getVariable(e.getKey());
            if (v != null && v.getVariableType() == VariableType.VARIABLE && v.getArr() != null && e.getValue() != null) {
                INDArray dst = v.getArr();
                INDArray src = e.getValue();
                if (java.util.Arrays.equals(dst.shape(), src.shape())) {
                    dst.assign(src.dataType() == dst.dataType() ? src : src.castTo(dst.dataType()));
                }
            }
        }
    }

    private static SameDiff loadOptionalVisionEncoder(Map<String, Object> vlmCfg,
                                                      Map<String, Object> opts,
                                                      File baseDir) throws IOException {
        String explicit = ModelWorkflowSubprocessMain.firstNonBlank(
                ModelWorkflowSubprocessMain.stringVal(vlmCfg, "visionEncoderPath", null),
                ModelWorkflowSubprocessMain.stringVal(opts, "visionEncoderPath", null));
        if (explicit != null) {
            File f = new File(explicit);
            if (f.isFile()) {
                return SameDiff.load(f, true);
            }
        }
        if (baseDir != null && baseDir.isDirectory()) {
            for (String candidate : List.of("vision_encoder.sdz", "vision_encoder.fb", "vision.sdz")) {
                File f = new File(baseDir, candidate);
                if (f.isFile()) {
                    return SameDiff.load(f, true);
                }
            }
        }
        return null;
    }

    private static ChatTemplate parseChatTemplate(String raw) {
        if (raw == null || raw.isBlank() || "AUTO".equalsIgnoreCase(raw.trim())) {
            return ChatTemplate.CHATML;
        }
        try {
            return ChatTemplate.valueOf(raw.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException ignored) {
            return ChatTemplate.CHATML;
        }
    }

    private static Map<String, Object> safeMap(Map<String, Object> m) {
        return m != null ? m : Collections.emptyMap();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mergeConfigMap(Map<String, Object> opts,
                                                      String nestedKey,
                                                      Map<String, Object> fallback) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (fallback != null) merged.putAll(fallback);
        if (opts != null) {
            merged.putAll(opts);
            Object nested = opts.get(nestedKey);
            if (nested instanceof Map<?, ?> m) {
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (e.getKey() != null) merged.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
        }
        return merged;
    }
}
