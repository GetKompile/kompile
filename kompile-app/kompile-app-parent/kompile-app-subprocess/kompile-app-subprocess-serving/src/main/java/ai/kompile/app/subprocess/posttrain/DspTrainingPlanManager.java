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

import org.bytedeco.javacpp.Pointer;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.autodiff.samediff.execution.DspHandle;
import org.nd4j.autodiff.samediff.execution.DynamicShapePlanExecutor;
import org.nd4j.autodiff.samediff.execution.GraphExecutionMode;
import org.nd4j.autodiff.samediff.internal.InferenceSession;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.factory.Nd4j;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Coordinates DL4J DynamicShapePlan (DSP) training configuration, sequence-length bucketing,
 * token-budget batch sizing ({@code maxTokensPerBatch}), and cross-batch native plan lifecycle
 * management across all Kompile post-training workflows (SFT, PEFT, Pretraining, DPO/ORPO/SimPO/KTO,
 * GRPO/DrGRPO/DAPO/GSPO/PPO, and Distillation).
 *
 * <p>Key invariants enforced for DL4J DSP training parity:
 * <ul>
 *   <li>Configures {@link InferenceSession#setDynamicShapePlanEnabled(boolean)} and
 *       {@link SameDiff#setGraphExecutionMode(GraphExecutionMode)} before compilation.</li>
 *   <li>Quantizes sequence lengths into bounded buckets (or fixed {@code maxSeqLength}) and groups
 *       batches by shape so consecutive training steps reuse warm native DSP plans instead of
 *       recompiling on every mini-batch.</li>
 *   <li>Enforces {@code maxTokensPerBatch} token budgets per batch to bound activation/gradient VRAM.</li>
 *   <li>Detects shape transitions across batches and resets native plans cleanly according to
 *       {@code dspPlanManagement} ({@code BUCKET_GROUPED}, {@code STRICT_SINGLE_PLAN}, or {@code AUTO})
 *       and {@code maxCachedPlans}.</li>
 *   <li>Tracks real native DSP plan compilations, handle reuses, execute counts, and shape switches
 *       for live Model Lab / CLI telemetry.</li>
 * </ul>
 */
public final class DspTrainingPlanManager {

    public static final String BUCKET_BUCKETED = "BUCKETED";
    public static final String BUCKET_FIXED = "FIXED";
    public static final String BUCKET_DYNAMIC = "DYNAMIC";

    public static final String PLAN_BUCKET_GROUPED = "BUCKET_GROUPED";
    public static final String PLAN_STRICT_SINGLE = "STRICT_SINGLE_PLAN";
    public static final String PLAN_AUTO = "AUTO";

    public static final int DEFAULT_SEQ_BUCKET_SIZE = 64;
    public static final int DEFAULT_MAX_CACHED_PLANS = 3;

    public static final List<String> SUPPORTED_EXECUTION_MODES = List.of(
            "AUTO", "SLOT_BY_SLOT", "CUDA_GRAPHS", "TRITON", "VULKAN", "METAL", "ONEDNN", "PORTABLE_REPLAY");
    public static final List<String> SUPPORTED_BUCKET_STRATEGIES = List.of(
            BUCKET_BUCKETED, BUCKET_FIXED, BUCKET_DYNAMIC);
    public static final List<String> SUPPORTED_PLAN_POLICIES = List.of(
            PLAN_BUCKET_GROUPED, PLAN_STRICT_SINGLE, PLAN_AUTO);

    public record Config(
            boolean dspEnabled,
            GraphExecutionMode executionMode,
            int maxTokensPerBatch,
            String bucketStrategy,
            int seqBucketSize,
            String planManagement,
            int maxCachedPlans
    ) {
        public static Config defaults() {
            return new Config(
                    true,
                    GraphExecutionMode.AUTO,
                    0,
                    BUCKET_BUCKETED,
                    DEFAULT_SEQ_BUCKET_SIZE,
                    PLAN_BUCKET_GROUPED,
                    DEFAULT_MAX_CACHED_PLANS);
        }

        public boolean shouldGroupBatchesByShape() {
            return !BUCKET_DYNAMIC.equals(bucketStrategy) || PLAN_BUCKET_GROUPED.equals(planManagement);
        }
    }

    private final Config config;
    private String previousShapeSignature;
    private final Set<String> distinctShapes = new LinkedHashSet<>();
    private final Set<String> shapesSinceReset = new LinkedHashSet<>();
    private final Set<Long> seenPlanHandles = new LinkedHashSet<>();
    private long lastPlanHandleAddr = 0L;
    private int planCompilations = 0;
    private int planReuses = 0;
    private int shapeSwitches = 0;
    private int planResets = 0;
    private int maxObservedExecCount = 0;
    private boolean dspActive = false;

    public DspTrainingPlanManager(Config config) {
        this.config = config != null ? config : Config.defaults();
    }

    public static DspTrainingPlanManager defaults() {
        return new DspTrainingPlanManager(Config.defaults());
    }

    public static DspTrainingPlanManager fromConfig(Map<String, Object> primary, Map<String, Object> fallback) {
        boolean dspEnabled = readBool(primary, fallback, "dspEnabled", true);
        String rawMode = readString(primary, fallback, "dspExecutionMode",
                readString(primary, fallback, "executionMode", "AUTO"));
        GraphExecutionMode mode = parseExecutionMode(rawMode);

        int maxTokens = readNonNegInt(primary, fallback, "maxTokensPerBatch",
                readNonNegInt(primary, fallback, "maxTokens", 0));

        String bucketStrategy = normalizeBucketStrategy(
                readString(primary, fallback, "bucketStrategy",
                        readString(primary, fallback, "lengthBucketing", BUCKET_BUCKETED)));

        int seqBucketSize = Math.max(8, readPosInt(primary, fallback, "seqBucketSize",
                readPosInt(primary, fallback, "bucketStride", DEFAULT_SEQ_BUCKET_SIZE)));

        String planManagement = normalizePlanManagement(
                readString(primary, fallback, "dspPlanManagement",
                        readString(primary, fallback, "planManagement", PLAN_BUCKET_GROUPED)));

        int maxCachedPlans = Math.max(1, readPosInt(primary, fallback, "maxCachedPlans", DEFAULT_MAX_CACHED_PLANS));

        return new DspTrainingPlanManager(new Config(
                dspEnabled, mode, maxTokens, bucketStrategy, seqBucketSize, planManagement, maxCachedPlans));
    }

    public Config config() {
        return config;
    }

    /**
     * Applies global DSP enablement and per-graph {@link GraphExecutionMode} to the supplied
     * {@link SameDiff} graph (and its {@code grad} sub-function if already materialized).
     */
    public void configureGraph(SameDiff graph) {
        InferenceSession.setDynamicShapePlanEnabled(config.dspEnabled());
        if (graph == null) return;
        graph.setGraphExecutionMode(config.executionMode());
        SameDiff gradFn = graph.getFunction("grad");
        if (gradFn != null && gradFn != graph) {
            gradFn.setGraphExecutionMode(config.executionMode());
        }
    }

    /**
     * Marks trainable variables mutable on {@code graph} (and recursively on its {@code grad}
     * function) so DSP plans never constant-fold weight-derived subgraphs across steps or
     * validation forward passes.
     */
    public void markTrainableMutable(SameDiff graph, Collection<String> trainableParams) {
        if (graph == null || trainableParams == null || trainableParams.isEmpty()) return;
        graph.markDynamicShapePlanInputsMutable(trainableParams);
    }

    /**
     * Effective sequence-length upper bound honoring both {@code maxSeqLen} and
     * {@code maxTokensPerBatch} (for a single sequence, or {@code sequencesPerItem} paired
     * sequences such as chosen+rejected in DPO).
     */
    public int effectiveMaxSeqLen(int maxSeqLen, int sequencesPerItem) {
        int base = Math.max(2, maxSeqLen);
        if (config.maxTokensPerBatch() <= 0) {
            return base;
        }
        int perItemCap = Math.max(2, config.maxTokensPerBatch() / Math.max(1, sequencesPerItem));
        return Math.min(base, perItemCap);
    }

    /**
     * Quantizes a raw sequence length into a DSP-friendly bucket length.
     */
    public int resolveBucketLength(int rawLen, int maxSeqLen) {
        return resolveBucketLength(rawLen, maxSeqLen, config.bucketStrategy(), config.seqBucketSize());
    }

    public static int resolveBucketLength(int rawLen, int maxSeqLen, String bucketStrategy, int seqBucketSize) {
        int cap = Math.max(1, maxSeqLen);
        int clamped = Math.max(1, Math.min(rawLen, cap));
        String strategy = normalizeBucketStrategy(bucketStrategy);
        if (BUCKET_FIXED.equals(strategy)) {
            return cap;
        }
        if (BUCKET_DYNAMIC.equals(strategy)) {
            return clamped;
        }
        int stride = Math.max(1, Math.min(Math.max(8, seqBucketSize), cap));
        int rounded = ((clamped + stride - 1) / stride) * stride;
        return Math.min(cap, Math.max(stride, rounded));
    }

    /**
     * Computes the maximum number of items in a mini-batch for a given bucket length while
     * honoring both {@code configuredBatchSize} and {@code maxTokensPerBatch}.
     */
    public int effectiveBatchSizeForBucket(int configuredBatchSize, int bucketSeqLen, int sequencesPerItem) {
        int base = Math.max(1, configuredBatchSize);
        if (config.maxTokensPerBatch() <= 0) {
            return base;
        }
        int tokensPerItem = Math.max(1, bucketSeqLen * Math.max(1, sequencesPerItem));
        int cap = Math.max(1, config.maxTokensPerBatch() / tokensPerItem);
        return Math.max(1, Math.min(base, cap));
    }

    /**
     * Inspects placeholder shapes before a forward or forward+backward training step and resets
     * native DSP plans when required by the active plan management policy and cached-plan ceiling.
     */
    public void prepareForStep(SameDiff graph, Map<String, INDArray> placeholders) {
        if (graph == null || !config.dspEnabled()) return;

        // Keep graph & gradFn execution mode aligned even after lazy gradFn creation.
        graph.setGraphExecutionMode(config.executionMode());
        SameDiff gradFn = graph.getFunction("grad");
        if (gradFn != null && gradFn != graph) {
            gradFn.setGraphExecutionMode(config.executionMode());
        }

        String sig = shapeSignature(placeholders);
        if (sig.isEmpty()) return;

        if (previousShapeSignature != null && !previousShapeSignature.equals(sig)) {
            shapeSwitches++;
            boolean mustReset = false;
            if (PLAN_STRICT_SINGLE.equals(config.planManagement())) {
                mustReset = true;
            } else if (PLAN_BUCKET_GROUPED.equals(config.planManagement())
                    && !shapesSinceReset.contains(sig)
                    && shapesSinceReset.size() >= config.maxCachedPlans()) {
                mustReset = true;
            }
            if (mustReset) {
                resetGraphExecutors(graph);
                shapesSinceReset.clear();
                planResets++;
            }
        }

        previousShapeSignature = sig;
        distinctShapes.add(sig);
        shapesSinceReset.add(sig);
    }

    /**
     * Records DSP plan execution/reuse counters after a training step completes.
     */
    public void recordStepAfter(SameDiff graph) {
        if (graph == null || !config.dspEnabled()) return;
        try {
            Pointer handle = null;
            int execCount = 0;

            SameDiff gradFn = graph.getFunction("grad");
            if (gradFn != null) {
                DspHandle gradDsp = gradFn.dsp();
                handle = gradDsp.getNativePlanHandle();
                if (handle != null && !handle.isNull()) {
                    execCount = gradDsp.executeCount();
                }
            }
            if ((handle == null || handle.isNull()) && graph.getLastTrainingSession() != null) {
                DynamicShapePlanExecutor exec = graph.getLastTrainingSession().getDynamicShapePlanExecutor();
                if (exec != null) {
                    handle = exec.getNativePlanHandle();
                    if (handle != null && !handle.isNull()) {
                        execCount = Nd4j.getNativeOps().getPlanExecuteCount(handle);
                    }
                }
            }
            if (handle == null || handle.isNull()) {
                DspHandle fwdDsp = graph.dsp();
                handle = fwdDsp.getNativePlanHandle();
                if (handle != null && !handle.isNull()) {
                    execCount = fwdDsp.executeCount();
                }
            }

            if (handle != null && !handle.isNull()) {
                dspActive = true;
                long addr = handle.address();
                if (seenPlanHandles.add(addr)) {
                    planCompilations++;
                }
                if (addr == lastPlanHandleAddr && addr != 0L) {
                    planReuses++;
                }
                lastPlanHandleAddr = addr;
                if (execCount > maxObservedExecCount) {
                    maxObservedExecCount = execCount;
                }
            }
        } catch (Throwable ignored) {
            // Best-effort telemetry; never abort training.
        }
    }

    /**
     * Forces host-to-device synchronization after in-place Java-side parameter updates so GPU/CUDA
     * DSP replay always reads the updated weights.
     */
    public static void syncUpdatedParameter(INDArray param) {
        if (param == null || param.wasClosed()) return;
        try {
            param.syncToDevice();
        } catch (Throwable ignored) {
            // CPU backend or mock arrays may treat syncToDevice as a no-op.
        }
    }

    /**
     * Resets plan tracking at phase boundaries (e.g., transitioning from reference log-prob
     * precomputation to policy training, or releasing stale shapes after validation).
     */
    public void resetForPhaseBoundary(SameDiff graph) {
        if (graph != null && config.dspEnabled() && PLAN_STRICT_SINGLE.equals(config.planManagement())) {
            resetGraphExecutors(graph);
            planResets++;
        }
        previousShapeSignature = null;
        shapesSinceReset.clear();
    }

    /**
     * Resets the active native plan executor on {@code graph}, its {@code grad} sub-function,
     * and any retained {@code lastTrainingSession} so the next batch shape compiles cleanly
     * without retaining stale intermediates.
     */
    public static void resetGraphExecutors(SameDiff graph) {
        if (graph == null) return;
        try {
            InferenceSession lastTs = graph.getLastTrainingSession();
            if (lastTs != null && lastTs.getDynamicShapePlanExecutor() != null) {
                lastTs.getDynamicShapePlanExecutor().resetForNextPage();
            }
        } catch (Throwable ignored) {
            // Best effort
        }
        try {
            SameDiff gradFn = graph.getFunction("grad");
            if (gradFn != null) {
                resetSingleGraphSessions(gradFn);
            }
        } catch (Throwable ignored) {
            // Best effort
        }
        try {
            resetSingleGraphSessions(graph);
        } catch (Throwable ignored) {
            // Best effort
        }
    }

    private static void resetSingleGraphSessions(SameDiff sd) {
        Map<Long, InferenceSession> sessions = sd.getSessions();
        if (sessions == null || sessions.isEmpty()) return;
        for (InferenceSession session : sessions.values()) {
            if (session == null) continue;
            DynamicShapePlanExecutor exec = session.getDynamicShapePlanExecutor();
            if (exec != null) {
                exec.resetForNextPage();
            }
        }
    }

    public Map<String, Object> toStepTelemetry() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dspEnabled", config.dspEnabled());
        out.put("dspActive", dspActive);
        out.put("dspPlanReuses", planReuses);
        out.put("dspPlanCompilations", planCompilations);
        out.put("dspShapeSwitches", shapeSwitches);
        return out;
    }

    public Map<String, Object> toSummaryMetrics() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dspEnabled", config.dspEnabled());
        out.put("dspExecutionMode", config.executionMode().name());
        out.put("dspActive", dspActive);
        out.put("dspPlanCompilations", planCompilations);
        out.put("dspPlanReuses", planReuses);
        out.put("dspPlanExecutions", maxObservedExecCount);
        out.put("dspShapeSwitches", shapeSwitches);
        out.put("dspPlanResets", planResets);
        out.put("dspDistinctShapes", distinctShapes.size());
        out.put("maxTokensPerBatch", config.maxTokensPerBatch());
        out.put("bucketStrategy", config.bucketStrategy());
        out.put("seqBucketSize", config.seqBucketSize());
        out.put("dspPlanManagement", config.planManagement());
        out.put("maxCachedPlans", config.maxCachedPlans());
        return out;
    }

    public int planCompilations() { return planCompilations; }
    public int planReuses() { return planReuses; }
    public int shapeSwitches() { return shapeSwitches; }
    public int planResets() { return planResets; }
    public int distinctShapesCount() { return distinctShapes.size(); }
    public boolean isDspActive() { return dspActive; }

    public static String shapeSignature(Map<String, INDArray> placeholders) {
        if (placeholders == null || placeholders.isEmpty()) return "";
        TreeMap<String, long[]> sorted = new TreeMap<>();
        for (Map.Entry<String, INDArray> e : placeholders.entrySet()) {
            if (e.getKey() != null && e.getValue() != null) {
                sorted.put(e.getKey(), e.getValue().shape());
            }
        }
        if (sorted.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, long[]> e : sorted.entrySet()) {
            if (sb.length() > 0) sb.append(';');
            sb.append(e.getKey()).append('=').append(Arrays.toString(e.getValue()));
        }
        return sb.toString();
    }

    public static GraphExecutionMode parseExecutionMode(String raw) {
        if (raw == null || raw.isBlank()) return GraphExecutionMode.AUTO;
        String norm = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        if ("NATIVE".equals(norm) || "NATIVE_OPS".equals(norm) || "LEGACY".equals(norm)) {
            return GraphExecutionMode.SLOT_BY_SLOT;
        }
        try {
            return GraphExecutionMode.valueOf(norm);
        } catch (IllegalArgumentException e) {
            return GraphExecutionMode.AUTO;
        }
    }

    public static String normalizeBucketStrategy(String raw) {
        if (raw == null || raw.isBlank()) return BUCKET_BUCKETED;
        String norm = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        return switch (norm) {
            case "FIXED", "FIXED_MAX_LENGTH", "PAD_TO_MAX" -> BUCKET_FIXED;
            case "DYNAMIC", "NONE", "EXACT" -> BUCKET_DYNAMIC;
            default -> BUCKET_BUCKETED;
        };
    }

    public static String normalizePlanManagement(String raw) {
        if (raw == null || raw.isBlank()) return PLAN_BUCKET_GROUPED;
        String norm = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        return switch (norm) {
            case "STRICT_SINGLE_PLAN", "RESET_ON_SHAPE_CHANGE", "SINGLE_PLAN" -> PLAN_STRICT_SINGLE;
            case "AUTO" -> PLAN_AUTO;
            default -> PLAN_BUCKET_GROUPED;
        };
    }

    private static Object lookup(Map<String, Object> primary, Map<String, Object> fallback, String key) {
        if (primary != null && primary.containsKey(key) && primary.get(key) != null) {
            return primary.get(key);
        }
        if (fallback != null && fallback.containsKey(key) && fallback.get(key) != null) {
            return fallback.get(key);
        }
        return null;
    }

    private static String readString(Map<String, Object> primary, Map<String, Object> fallback, String key, String def) {
        Object v = lookup(primary, fallback, key);
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private static boolean readBool(Map<String, Object> primary, Map<String, Object> fallback, String key, boolean def) {
        Object v = lookup(primary, fallback, key);
        if (v instanceof Boolean b) return b;
        if (v != null) {
            String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
            if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) return true;
            if ("false".equals(s) || "0".equals(s) || "no".equals(s)) return false;
        }
        return def;
    }

    private static int readPosInt(Map<String, Object> primary, Map<String, Object> fallback, String key, int def) {
        Object v = lookup(primary, fallback, key);
        if (v instanceof Number n && n.intValue() > 0) return n.intValue();
        if (v != null) {
            try {
                int parsed = Integer.parseInt(String.valueOf(v).trim());
                if (parsed > 0) return parsed;
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return def;
    }

    private static int readNonNegInt(Map<String, Object> primary, Map<String, Object> fallback, String key, int def) {
        Object v = lookup(primary, fallback, key);
        if (v instanceof Number n && n.intValue() >= 0) return n.intValue();
        if (v != null) {
            try {
                int parsed = Integer.parseInt(String.valueOf(v).trim());
                if (parsed >= 0) return parsed;
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return def;
    }
}
