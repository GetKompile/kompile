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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.web.SdxWebModelRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.StringArray;
import com.sun.jna.Structure;
import com.sun.jna.ptr.PointerByReference;
import org.bytedeco.javacpp.Loader;
import org.eclipse.deeplearning4j.llm.generation.DecoderInputBuilder;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipeline;
import org.eclipse.deeplearning4j.llm.generation.ModelIOConfig;
import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.linalg.api.buffer.DataType;
import org.nd4j.linalg.api.concurrency.AffinityManager;
import org.nd4j.linalg.api.ndarray.INDArray;
import org.nd4j.linalg.factory.Nd4j;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Subprocess entrypoint that compiles a local {@code .sdz} model into a WebGPU + WebAssembly
 * ready {@code .sdz} archive ({@code plan.bin} + {@code artifacts/webgpu/*.spv} + zero-copy
 * {@code .sdnb} weight shards + companion tokenizer assets), streaming structured NDJSON
 * progress frames to stdout for the Kompile CLI and Web Harness SSE pipeline.
 *
 * <p>Binds directly to {@code libnd4jvulkan} via JNA after JavaCPP loads {@code Nd4jVulkan}
 * so compilation works directly on any host with {@code nd4j-vulkan} available, without
 * requiring a separately packaged {@code jnisdx} JNI classifier jar.</p>
 */
public final class WebPlanCompileSubprocessMain {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Set<String> COMPANION_FILES = Set.of(
            "tokenizer.json",
            "tokenizer_config.json",
            "config.json",
            "generation_config.json",
            "special_tokens_map.json",
            "chat_template.jinja"
    );

    private static final int SDX_STATUS_OK = 0;
    private static final int SDX_BACKEND_VULKAN = 11;
    private static final int SDX_GPU_TARGET_VULKAN = 3;
    private static final int SDX_DEVICE_HOST = 0;

    // Matches sd::DataType / SDX C ABI dtype enum values in dsp_runtime_c.h
    private static final int SDX_DTYPE_BOOL = 1;
    private static final int SDX_DTYPE_HALF = 3;
    private static final int SDX_DTYPE_FLOAT = 5;
    private static final int SDX_DTYPE_DOUBLE = 6;
    private static final int SDX_DTYPE_INT8 = 7;
    private static final int SDX_DTYPE_INT16 = 8;
    private static final int SDX_DTYPE_INT32 = 9;
    private static final int SDX_DTYPE_INT64 = 10;
    private static final int SDX_DTYPE_UINT8 = 11;
    private static final int SDX_DTYPE_UINT16 = 12;
    private static final int SDX_DTYPE_UINT32 = 13;
    private static final int SDX_DTYPE_UINT64 = 14;
    private static final int SDX_DTYPE_BFLOAT16 = 17;

    private WebPlanCompileSubprocessMain() {
    }

    public interface SdxWebCApi extends Library {
        int sdxCreateRuntime(RuntimeOptions options, PointerByReference outRuntime);

        void sdxDestroyRuntime(Pointer runtime);

        int sdxLoadBundle(Pointer runtime, String bundlePath, ModelOptions options, PointerByReference outModel);

        void sdxUnloadModel(Pointer model);

        int sdxCreateContextWithOptions(
                Pointer model,
                StringArray requestedOutputs,
                int numRequestedOutputs,
                ContextOptions options,
                PointerByReference outContext);

        void sdxDestroyContext(Pointer context);

        int sdxGetNumInputs(Pointer context);

        Pointer sdxGetInputName(Pointer context, int inputIndex);

        int sdxRunAllocating(Pointer context, TensorView[] inputs, int numInputs, RunOptions options);

        int sdxExportWebPlan(Pointer context, String outputDir, int allowF16, int allowSubgroups);

        Pointer sdxGetLastError(Pointer runtime);
    }

    public static class RuntimeOptions extends Structure {
        public int struct_size;

        public RuntimeOptions() {
            struct_size = size();
        }

        @Override
        protected List<String> getFieldOrder() {
            return Collections.singletonList("struct_size");
        }
    }

    public static class ModelOptions extends Structure {
        public int struct_size;
        public int backend;
        public int strict_backend;
        public int allow_runtime_jit;
        public int gpu_target;

        public ModelOptions() {
            struct_size = size();
        }

        @Override
        protected List<String> getFieldOrder() {
            return Arrays.asList("struct_size", "backend", "strict_backend", "allow_runtime_jit", "gpu_target");
        }
    }

    public static class ContextOptions extends Structure {
        public int struct_size;
        public int bind_model_parameters;

        public ContextOptions() {
            struct_size = size();
        }

        @Override
        protected List<String> getFieldOrder() {
            return Arrays.asList("struct_size", "bind_model_parameters");
        }
    }

    public static class RunOptions extends Structure {
        public int struct_size;
        public int backend;
        public int strict_signature;
        public int gpu_target;

        public RunOptions() {
            struct_size = size();
            strict_signature = 1;
        }

        @Override
        protected List<String> getFieldOrder() {
            return Arrays.asList("struct_size", "backend", "strict_signature", "gpu_target");
        }
    }

    public static class TensorView extends Structure {
        public Pointer data;
        public Pointer shape;
        public int rank;
        public int dtype;
        public long bytes;
        public int device_type;
        public int device_id;

        @Override
        protected List<String> getFieldOrder() {
            return Arrays.asList("data", "shape", "rank", "dtype", "bytes", "device_type", "device_id");
        }
    }

    public static void main(String[] args) {
        PrintStream protocolOut = System.out;
        // Redirect any ND4J / Vulkan native stdout banners to stderr so NDJSON lines stay clean.
        System.setOut(System.err);
        try {
            CompileOptions opts = parseArgs(args);
            ObjectNode result = compile(opts, event -> emitJson(protocolOut, event));
            emitJson(protocolOut, result);
            System.exit(0);
        } catch (Throwable t) {
            Throwable root = unwrap(t);
            String msg = root.getMessage() != null && !root.getMessage().isBlank()
                    ? root.getMessage()
                    : root.getClass().getSimpleName();
            ObjectNode err = MAPPER.createObjectNode();
            err.put("type", "error");
            err.put("ok", false);
            err.put("stage", "failed");
            err.put("error", msg);
            err.put("message", msg);
            emitJson(protocolOut, err);
            System.err.println("WebPlanCompileSubprocessMain failed: " + msg);
            System.exit(1);
        }
    }

    private static final int DEFAULT_MAX_KV_LEN = 512;

    public record CompileOptions(
            Path sourceSdz,
            Path outputSdz,
            String readyModelId,
            boolean allowF16,
            boolean allowSubgroups,
            int seqLen,
            int maxKvLen) {
    }

    @FunctionalInterface
    public interface EventSink {
        void accept(ObjectNode event);
    }

    private record InputSpec(String name, DataType dataType, long[] shape, byte[] hostBytes) {
    }

    private record GraphMetadata(Map<String, InputSpec> inputs, List<String> outputs) {
    }

    static CompileOptions parseArgs(String[] args) {
        Path source = null;
        Path output = null;
        String readyModelId = "";
        boolean allowF16 = false;
        boolean allowSubgroups = false;
        int seqLen = 1;
        int maxKvLen = DEFAULT_MAX_KV_LEN;
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                switch (arg) {
                    case "--source" -> {
                        if (i + 1 < args.length) {
                            source = Path.of(args[++i]).toAbsolutePath().normalize();
                        }
                    }
                    case "--output" -> {
                        if (i + 1 < args.length) {
                            output = Path.of(args[++i]).toAbsolutePath().normalize();
                        }
                    }
                    case "--ready-model-id" -> {
                        if (i + 1 < args.length) {
                            readyModelId = args[++i].trim();
                        }
                    }
                    case "--allow-f16" -> allowF16 = true;
                    case "--allow-subgroups" -> allowSubgroups = true;
                    case "--seq-len" -> {
                        if (i + 1 < args.length) {
                            seqLen = Math.max(1, Integer.parseInt(args[++i].trim()));
                        }
                    }
                    case "--max-kv-len" -> {
                        if (i + 1 < args.length) {
                            maxKvLen = Math.max(0, Integer.parseInt(args[++i].trim()));
                        }
                    }
                    default -> {
                        if (!arg.startsWith("-") && source == null) {
                            source = Path.of(arg).toAbsolutePath().normalize();
                        } else if (!arg.startsWith("-") && output == null) {
                            output = Path.of(arg).toAbsolutePath().normalize();
                        }
                    }
                }
            }
        }
        if (source == null || !Files.isRegularFile(source)) {
            throw new IllegalArgumentException("Valid --source <.sdz> file is required");
        }
        if (output == null) {
            String base = source.getFileName().toString();
            String stem = base.toLowerCase(Locale.ROOT).endsWith(".sdz")
                    ? base.substring(0, base.length() - 4)
                    : base;
            output = source.getParent() != null
                    ? source.getParent().resolve(stem + "-web.sdz")
                    : Path.of(stem + "-web.sdz").toAbsolutePath().normalize();
        }
        return new CompileOptions(source, output, readyModelId, allowF16, allowSubgroups, seqLen, maxKvLen);
    }

    public static ObjectNode compile(CompileOptions opts, EventSink sink) throws Exception {
        emitProgress(sink, "inspecting", 8, "Inspecting source archive " + opts.sourceSdz().getFileName() + "…");
        SdxWebModelRunner.SdzInspection sourceInfo = SdxWebModelRunner.inspectSdz(opts.sourceSdz());
        if (!sourceInfo.validZip()) {
            throw new IOException("Source model is not a valid .sdz archive: " + opts.sourceSdz());
        }
        if (sourceInfo.hasWebPlan()) {
            if (!opts.sourceSdz().equals(opts.outputSdz())) {
                if (opts.outputSdz().getParent() != null) {
                    Files.createDirectories(opts.outputSdz().getParent());
                }
                Files.copy(opts.sourceSdz(), opts.outputSdz(), StandardCopyOption.REPLACE_EXISTING);
                copyCompanionFiles(opts.sourceSdz().getParent(), opts.outputSdz().getParent());
            }
            return buildDoneEvent(opts, sourceInfo, true);
        }

        emitProgress(sink, "loading_graph", 20, "Reading SameDiff graph metadata & input signatures…");
        GraphMetadata meta = inspectSameDiffMetadata(opts.sourceSdz(), opts.seqLen(), opts.maxKvLen());
        emitProgress(sink, "initializing_vulkan", 35,
                "Initializing Vulkan + MLIR WebGPU compiler (" + meta.inputs().size() + " inputs)…");

        Path tempRoot = Files.createTempDirectory("kompile-web-compile-");
        Path exportDir = tempRoot.resolve("export");
        Files.createDirectories(exportDir);
        Path stagedSdz = tempRoot.resolve("staged-web.sdz");
        try {
            exportWithVulkanJna(opts, meta, exportDir, sink);

            emitProgress(sink, "packaging_sdz", 86,
                    "Packaging WebGPU plan.bin + SPIR-V shaders with zero-copy .sdnb weights…");
            copyCompanionFiles(opts.sourceSdz().getParent(), exportDir);
            SdxWebModelRunner.packageWebSdz(exportDir, opts.sourceSdz(), stagedSdz);

            emitProgress(sink, "copying_companions", 95, "Finalizing web-ready .sdz and tokenizer companions…");
            if (opts.outputSdz().getParent() != null) {
                Files.createDirectories(opts.outputSdz().getParent());
            }
            Files.move(stagedSdz, opts.outputSdz(), StandardCopyOption.REPLACE_EXISTING);
            copyCompanionFiles(opts.sourceSdz().getParent(), opts.outputSdz().getParent());

            SdxWebModelRunner.SdzInspection outInfo = SdxWebModelRunner.inspectSdz(opts.outputSdz());
            if (!outInfo.hasWebPlan()) {
                throw new IOException("Compiled archive is missing plan.bin: " + opts.outputSdz());
            }
            return buildDoneEvent(opts, outInfo, false);
        } finally {
            deleteQuietly(tempRoot);
        }
    }

    private static GraphMetadata inspectSameDiffMetadata(Path sourceSdz, int seqLen, int maxKvLen) {
        Map<String, InputSpec> inputs = new LinkedHashMap<>();
        List<String> outputs = new ArrayList<>();
        int effectiveSeqLen = Math.max(1, seqLen);
        SameDiff sd = SameDiff.load(sourceSdz.toFile(), false);
        try {
            // For decoder / hybrid LLM graphs (KV cache, causal_conv1d, GDN, scalar controls
            // like actual_sequence_length / cache_position / recurrent_state_commit), derive the
            // exact input ranks, shapes, dtypes, and warmup values via DecoderInputBuilder so
            // static KV caches, rank-0 scalars, and recurrent state shapes match the op contracts verbatim.
            populateDecoderScoringInputs(sd, effectiveSeqLen, maxKvLen, inputs);

            for (String inName : sd.inputs()) {
                if (inputs.containsKey(inName)) {
                    continue;
                }
                SDVariable v = sd.getVariable(inName);
                DataType dt = v != null && v.dataType() != null ? v.dataType() : inferFallbackDtype(inName);
                long[] shape = v != null ? v.getShape() : null;
                if (hasDynamicDimension(shape)) {
                    try {
                        long[] derived = GenerationPipeline.deriveRecurrentStateShape(sd, inName);
                        if (derived != null && derived.length > 0) {
                            shape = derived;
                        }
                    } catch (Exception ignored) {
                    }
                }
                inputs.put(inName, new InputSpec(inName, dt, shape, null));
            }
            boolean hasInPlaceKvCache = inputs.containsKey("cache_position")
                    && inputs.keySet().stream().anyMatch(k -> k.startsWith("past_key_values."));
            outputs.addAll(selectCompileOutputs(sd.outputs(), hasInPlaceKvCache));
        } finally {
            sd.close();
        }
        return new GraphMetadata(inputs, outputs);
    }

    /**
     * Select the minimal required output set for WebGPU plan export:
     * <ul>
     *   <li>When {@code lm_logits_last} (or {@code logits_last}) is exposed, drop the redundant
     *       full-sequence {@code lm_logits} (or {@code logits}) output so the 512 MiB LM head
     *       projection is not compiled and executed twice per decode token.</li>
     *   <li>When in-place static KV cache inputs ({@code past_key_values.*} + {@code cache_position})
     *       are active, drop unused per-step {@code k_rope_*} / {@code v_heads_*} diagnostic
     *       outputs while retaining recurrent state outputs ({@code conv_state_out_*},
     *       {@code gdn_state_out_*}, {@code present*}) and logits.</li>
     * </ul>
     */
    static List<String> selectCompileOutputs(List<String> graphOutputs, boolean hasInPlaceKvCache) {
        if (graphOutputs == null || graphOutputs.isEmpty()) {
            return List.of();
        }
        List<String> raw = new ArrayList<>();
        for (String outName : graphOutputs) {
            if (outName != null && !outName.isBlank() && !raw.contains(outName)) {
                raw.add(outName);
            }
        }
        if (raw.isEmpty()) {
            return List.of();
        }
        boolean hasLastLmLogits = raw.contains("lm_logits_last");
        boolean hasLastLogits = raw.contains("logits_last");

        List<String> filtered = new ArrayList<>(raw.size());
        for (String outName : raw) {
            if (hasLastLmLogits && "lm_logits".equals(outName)) {
                continue;
            }
            if (hasLastLogits && "logits".equals(outName)) {
                continue;
            }
            if (hasInPlaceKvCache && (outName.startsWith("k_rope_") || outName.startsWith("v_heads_"))) {
                continue;
            }
            filtered.add(outName);
        }
        return filtered.isEmpty() ? raw : filtered;
    }

    private static void populateDecoderScoringInputs(
            SameDiff sd, int seqLen, int maxKvLen, Map<String, InputSpec> out) {
        ModelIOConfig ioConfig;
        try {
            ioConfig = ModelIOConfig.discover(sd);
        } catch (Exception ignored) {
            return;
        }
        String inputIdsName = ioConfig != null ? ioConfig.getInputIdsName() : null;
        if (inputIdsName == null || !sd.hasVariable(inputIdsName)) {
            return;
        }
        SDVariable idsVar = sd.getVariable(inputIdsName);
        DataType idsType = idsVar != null && idsVar.dataType() != null && idsVar.dataType().isIntType()
                ? idsVar.dataType()
                : DataType.INT64;
        INDArray inputIds = null;
        Map<String, INDArray> staticKvBuffers = new LinkedHashMap<>();
        Map<String, INDArray> scoring = null;
        try {
            inputIds = Nd4j.ones(idsType, 1, seqLen);
            ModelIOConfig.KVCacheNames kvInputs = ModelIOConfig.findKVCacheInputNames(sd);
            boolean hasInPlaceKvCache = maxKvLen > 0
                    && kvInputs != null
                    && !kvInputs.keyNames.isEmpty()
                    && ioConfig.getCachePositionName() != null
                    && sd.hasVariable(ioConfig.getCachePositionName());
            if (hasInPlaceKvCache) {
                for (int i = 0; i < kvInputs.keyNames.size(); i++) {
                    String keyName = kvInputs.keyNames.get(i);
                    String valName = kvInputs.valueNames.get(i);
                    INDArray keyBuf = allocateStaticKvBuffer(sd, keyName, maxKvLen);
                    INDArray valBuf = allocateStaticKvBuffer(sd, valName, maxKvLen);
                    if (keyBuf != null && valBuf != null) {
                        staticKvBuffers.put(keyName, keyBuf);
                        staticKvBuffers.put(valName, valBuf);
                    } else {
                        if (keyBuf != null) keyBuf.close();
                        if (valBuf != null) valBuf.close();
                        staticKvBuffers.values().forEach(INDArray::close);
                        staticKvBuffers.clear();
                        break;
                    }
                }
            }

            if (!staticKvBuffers.isEmpty()) {
                scoring = DecoderInputBuilder.buildDecoderInputMap(
                        ioConfig,
                        sd.inputs(),
                        sd,
                        null,
                        inputIds,
                        0L,
                        seqLen,
                        staticKvBuffers,
                        maxKvLen,
                        0L,
                        true,
                        0L,
                        null,
                        true);
                // GGUF in-graph dot_product_attention_v2 updates the [B, maxKvLen, H, D] KV cache
                // in-place at cache_position, so the attention score width is maxKvLen (not maxKvLen + seqLen).
                String causalMaskName = ioConfig.getCausalMaskName();
                if (causalMaskName != null
                        && scoring.containsKey(causalMaskName)
                        && !ModelIOConfig.isOnnxMhaInPlaceKvCache(sd)) {
                    INDArray oldMask = scoring.get(causalMaskName);
                    if (oldMask != null && oldMask.rank() == 4 && oldMask.size(3) != maxKvLen) {
                        INDArray fixedMask = Nd4j.valueArrayOf(
                                new long[]{1, 1, seqLen, maxKvLen},
                                (double) ModelIOConfig.MASK_FILL,
                                DataType.FLOAT);
                        for (int q = 0; q < seqLen; q++) {
                            for (int k = 0; k <= q && k < maxKvLen; k++) {
                                fixedMask.putScalar(new long[]{0, 0, q, k}, 0.0f);
                            }
                        }
                        scoring.put(causalMaskName, fixedMask);
                        try {
                            oldMask.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
                // Populate any recurrent state inputs (past_conv_state.*, past_gdn_state.*) alongside static KV.
                for (String inName : sd.inputs()) {
                    if (scoring.containsKey(inName)) {
                        continue;
                    }
                    long[] derived = GenerationPipeline.deriveRecurrentStateShape(sd, inName);
                    if (derived != null && derived.length > 0) {
                        SDVariable v = sd.getVariable(inName);
                        DataType dt = v != null && v.dataType() != null ? v.dataType() : DataType.FLOAT;
                        scoring.put(inName, Nd4j.zeros(dt, derived));
                    }
                }
            } else {
                scoring = DecoderInputBuilder.buildScoringInputMap(sd, inputIds);
            }
            if (scoring == null || scoring.isEmpty()) {
                return;
            }
            for (Map.Entry<String, INDArray> entry : scoring.entrySet()) {
                String name = entry.getKey();
                INDArray arr = entry.getValue();
                if (name == null || arr == null) {
                    continue;
                }
                DataType dt = arr.dataType();
                long[] shape = arr.rank() == 0 ? new long[0] : Arrays.copyOf(arr.shape(), arr.rank());
                byte[] hostBytes = extractContiguousHostBytes(arr);
                out.put(name, new InputSpec(name, dt, shape, hostBytes));
            }
        } catch (Exception e) {
            System.err.println("WebPlanCompileSubprocessMain: DecoderInputBuilder fallback (" + e.getMessage() + ")");
        } finally {
            if (scoring != null) {
                for (INDArray arr : scoring.values()) {
                    if (arr != null && arr != inputIds && !staticKvBuffers.containsValue(arr)) {
                        try {
                            arr.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
            for (INDArray kv : staticKvBuffers.values()) {
                if (kv != null) {
                    try {
                        kv.close();
                    } catch (Exception ignored) {
                    }
                }
            }
            if (inputIds != null) {
                try {
                    inputIds.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static INDArray allocateStaticKvBuffer(SameDiff sd, String inputName, int maxKvLen) {
        SDVariable var = sd.getVariable(inputName);
        if (var == null) {
            return null;
        }
        DataType dt = var.dataType() != null ? var.dataType() : DataType.HALF;
        long[] shape = var.getShape();
        if (shape == null || shape.length != 4) {
            return null;
        }
        long batch = shape[0] > 0 ? shape[0] : 1L;
        if (shape[2] > 0 && shape[3] > 0 && shape[1] <= 0) {
            // BSHD: [batch, maxKvLen, kvHeads, headDim] (GGUF in-graph KV cache layout)
            return Nd4j.zeros(dt, batch, maxKvLen, shape[2], shape[3]);
        }
        if (shape[1] > 0 && shape[3] > 0 && shape[2] <= 0) {
            // BHSD: [batch, kvHeads, maxKvLen, headDim] (ONNX MHA layout)
            return Nd4j.zeros(dt, batch, shape[1], maxKvLen, shape[3]);
        }
        if (shape[1] > 0 && shape[2] > 0 && shape[3] > 0) {
            return Nd4j.zeros(dt, batch, shape[1], shape[2], shape[3]);
        }
        return null;
    }

    private static byte[] extractContiguousHostBytes(INDArray arr) {
        if (arr.length() == 0) {
            return new byte[0];
        }
        INDArray src = arr;
        boolean closeCopy = false;
        if (arr.isView() || (arr.rank() > 1 && arr.ordering() != 'c')) {
            src = arr.dup('c');
            closeCopy = true;
        }
        try {
            // Ensure GPU-resident arrays (e.g. Nd4j.ones/zeros/scalar on nd4j-vulkan) are
            // synchronized back to host memory, then copy raw native-endian bytes via asNio()
            // (DataBuffer.asBytes() uses big-endian DataOutputStream, which byte-swaps scalars/indices!).
            Nd4j.getExecutioner().commit();
            Nd4j.getAffinityManager().ensureLocation(src, AffinityManager.Location.HOST);
            int expectedBytes = Math.toIntExact(Math.multiplyExact(Math.max(0L, src.length()), Math.max(1L, src.dataType().width())));
            ByteBuffer nio = src.data().asNio().duplicate();
            nio.clear();
            int toCopy = Math.min(expectedBytes, nio.remaining());
            byte[] raw = new byte[expectedBytes];
            nio.get(raw, 0, toCopy);
            return raw;
        } finally {
            if (closeCopy) {
                try {
                    src.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static boolean hasDynamicDimension(long[] shape) {
        if (shape == null) {
            return false;
        }
        for (long d : shape) {
            if (d <= 0) {
                return true;
            }
        }
        return false;
    }

    private static SdxWebCApi loadVulkanSdxApi() throws Exception {
        try {
            Class<?> vulkanBindings = Class.forName("org.nd4j.linalg.vulkan.bindings.Nd4jVulkan");
            Loader.load(vulkanBindings);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(
                    "WebGPU/WASM compilation requires the Vulkan backend (nd4j-vulkan). "
                            + "Install the Vulkan backend overlay (e.g. place nd4j-vulkan jars in lib/backends/vulkan).", e);
        }

        String libPath = resolveVulkanNativeLibrary();
        if (libPath == null) {
            throw new IllegalStateException(
                    "Could not locate libnd4jvulkan shared library in JavaCPP cache. "
                            + "Ensure nd4j-vulkan-<platform>.jar is on the compiler classpath.");
        }
        return Native.load(libPath, SdxWebCApi.class);
    }

    private static String resolveVulkanNativeLibrary() {
        List<String> names = List.of("libnd4jvulkan.so", "libnd4jvulkan.dylib", "nd4jvulkan.dll");
        try {
            File cacheDir = Loader.getCacheDir();
            if (cacheDir != null && cacheDir.isDirectory()) {
                try (Stream<Path> walk = Files.walk(cacheDir.toPath())) {
                    Path hit = walk.filter(Files::isRegularFile)
                            .filter(p -> names.contains(p.getFileName().toString()))
                            .max(Comparator.comparingLong(p -> {
                                try {
                                    return Files.getLastModifiedTime(p).toMillis();
                                } catch (IOException e) {
                                    return 0L;
                                }
                            }))
                            .orElse(null);
                    if (hit != null) {
                        return hit.toAbsolutePath().toString();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static void exportWithVulkanJna(
            CompileOptions opts,
            GraphMetadata meta,
            Path exportDir,
            EventSink sink) throws Exception {
        SdxWebCApi api = loadVulkanSdxApi();

        PointerByReference rtRef = new PointerByReference();
        int rtStatus = api.sdxCreateRuntime(new RuntimeOptions(), rtRef);
        if (rtStatus != SDX_STATUS_OK || rtRef.getValue() == null) {
            throw new IllegalStateException("sdxCreateRuntime failed with status " + rtStatus);
        }
        Pointer runtime = rtRef.getValue();
        Pointer model = null;
        Pointer ctx = null;
        List<Memory> ownedMemory = new ArrayList<>();
        try {
            ModelOptions mOpts = new ModelOptions();
            mOpts.backend = SDX_BACKEND_VULKAN;
            mOpts.strict_backend = 1;
            mOpts.allow_runtime_jit = 1;
            mOpts.gpu_target = SDX_GPU_TARGET_VULKAN;

            PointerByReference modelRef = new PointerByReference();
            int loadStatus = api.sdxLoadBundle(runtime, opts.sourceSdz().toString(), mOpts, modelRef);
            if (loadStatus != SDX_STATUS_OK || modelRef.getValue() == null) {
                throw new IllegalStateException("sdxLoadBundle failed: " + lastError(api, runtime, loadStatus));
            }
            model = modelRef.getValue();

            ContextOptions cOpts = new ContextOptions();
            cOpts.bind_model_parameters = 1;
            String[] reqOutputs = meta.outputs().isEmpty()
                    ? null
                    : meta.outputs().toArray(new String[0]);
            StringArray reqOutputsArr = reqOutputs != null ? new StringArray(reqOutputs) : null;
            int numOutputs = reqOutputs != null ? reqOutputs.length : 0;

            PointerByReference ctxRef = new PointerByReference();
            int ctxStatus = api.sdxCreateContextWithOptions(model, reqOutputsArr, numOutputs, cOpts, ctxRef);
            if (ctxStatus != SDX_STATUS_OK || ctxRef.getValue() == null) {
                throw new IllegalStateException("sdxCreateContextWithOptions failed: "
                        + lastError(api, runtime, ctxStatus));
            }
            ctx = ctxRef.getValue();

            emitProgress(sink, "shaping_warmup", 52,
                    "Running Vulkan DSP warmup pass to freeze shapes & plan buffers…");
            int numInputs = Math.max(0, api.sdxGetNumInputs(ctx));
            TensorView[] inputs = numInputs > 0
                    ? (TensorView[]) new TensorView().toArray(numInputs)
                    : new TensorView[0];
            for (int i = 0; i < numInputs; i++) {
                Pointer namePtr = api.sdxGetInputName(ctx, i);
                String inName = namePtr != null ? namePtr.getString(0) : ("input_" + i);
                InputSpec spec = meta.inputs().get(inName);
                DataType dt = spec != null ? spec.dataType() : inferFallbackDtype(inName);
                boolean hasPrebuilt = spec != null && spec.hostBytes() != null;
                long[] concreteShape = hasPrebuilt
                        ? spec.shape()
                        : concretizeShape(inName, spec != null ? spec.shape() : null, opts.seqLen());
                byte[] hostBytes = hasPrebuilt
                        ? spec.hostBytes()
                        : buildWarmupHostBytes(inName, dt, concreteShape, opts.seqLen());

                Memory dataMem = new Memory(Math.max(1L, hostBytes.length));
                if (hostBytes.length > 0) {
                    dataMem.write(0, hostBytes, 0, hostBytes.length);
                }
                ownedMemory.add(dataMem);

                Pointer shapePtr = null;
                if (concreteShape.length > 0) {
                    Memory shapeMem = new Memory(concreteShape.length * 8L);
                    for (int d = 0; d < concreteShape.length; d++) {
                        shapeMem.setLong(d * 8L, concreteShape[d]);
                    }
                    ownedMemory.add(shapeMem);
                    shapePtr = shapeMem;
                }

                inputs[i].data = dataMem;
                inputs[i].shape = shapePtr;
                inputs[i].rank = concreteShape.length;
                inputs[i].dtype = toSdxDtype(dt);
                inputs[i].bytes = hostBytes.length;
                inputs[i].device_type = SDX_DEVICE_HOST;
                inputs[i].device_id = 0;
            }

            RunOptions rOpts = new RunOptions();
            rOpts.backend = SDX_BACKEND_VULKAN;
            rOpts.gpu_target = SDX_GPU_TARGET_VULKAN;
            rOpts.strict_signature = 1;

            int runStatus = api.sdxRunAllocating(ctx, inputs, numInputs, rOpts);
            if (runStatus != SDX_STATUS_OK) {
                throw new IllegalStateException("sdxRunAllocating warmup failed: "
                        + lastError(api, runtime, runStatus));
            }

            emitProgress(sink, "lowering_spirv", 70,
                    "Lowering MLIR KernelSpec stages to WebGPU SPIR-V & SDWP plan.bin…");
            int expStatus = api.sdxExportWebPlan(
                    ctx,
                    exportDir.toString(),
                    opts.allowF16() ? 1 : 0,
                    opts.allowSubgroups() ? 1 : 0);
            if (expStatus != SDX_STATUS_OK) {
                throw new IllegalStateException("sdxExportWebPlan failed: " + lastError(api, runtime, expStatus));
            }
        } finally {
            if (ctx != null) {
                api.sdxDestroyContext(ctx);
            }
            if (model != null) {
                api.sdxUnloadModel(model);
            }
            api.sdxDestroyRuntime(runtime);
            ownedMemory.clear();
        }
    }

    private static String lastError(SdxWebCApi api, Pointer runtime, int status) {
        try {
            Pointer p = api.sdxGetLastError(runtime);
            String msg = p != null ? p.getString(0) : "";
            if (msg != null && !msg.isBlank()) {
                return msg;
            }
        } catch (Exception ignored) {
        }
        return "status=" + status;
    }

    private static DataType inferFallbackDtype(String inputName) {
        String lower = inputName == null ? "" : inputName.toLowerCase(Locale.ROOT);
        if (lower.contains("recurrent_state_commit")) {
            return DataType.INT32;
        }
        if (lower.contains("input_id") || lower.contains("token")
                || lower.contains("position") || lower.contains("mask")
                || lower.contains("actual_sequence_length") || lower.contains("actual_seq_len")) {
            return DataType.INT64;
        }
        return DataType.FLOAT;
    }

    private static boolean isScalarControlInput(String inputName) {
        String lower = inputName == null ? "" : inputName.toLowerCase(Locale.ROOT);
        return lower.contains("actual_sequence_length")
                || lower.contains("actual_seq_len")
                || lower.equals("cache_position")
                || lower.equals("position_offset")
                || lower.equals("recurrent_state_commit");
    }

    static long[] concretizeShape(String inputName, long[] rawShape, int seqLen) {
        if (rawShape != null && rawShape.length == 0) {
            return new long[0];
        }
        if (rawShape == null) {
            if (isScalarControlInput(inputName)) {
                return new long[0];
            }
            return new long[]{1L, Math.max(1, seqLen)};
        }
        long[] out = new long[rawShape.length];
        String lower = inputName == null ? "" : inputName.toLowerCase(Locale.ROOT);
        boolean isTokenOrPos = lower.contains("input_id") || lower.contains("token")
                || lower.contains("position") || lower.contains("mask");
        for (int i = 0; i < rawShape.length; i++) {
            long d = rawShape[i];
            if (d > 0) {
                out[i] = d;
            } else if (isTokenOrPos && i == rawShape.length - 1) {
                out[i] = Math.max(1, seqLen);
            } else {
                out[i] = 1L;
            }
        }
        return out;
    }

    private static byte[] buildWarmupHostBytes(String inputName, DataType dt, long[] shape, int seqLen) {
        long elems = 1L;
        for (long d : shape) {
            elems = Math.multiplyExact(elems, Math.max(1L, d));
        }
        int elemBytes = Math.max(1, dt.width());
        long byteLen = Math.multiplyExact(elems, elemBytes);
        byte[] host = new byte[(int) Math.min(byteLen, Integer.MAX_VALUE)];
        String lower = inputName == null ? "" : inputName.toLowerCase(Locale.ROOT);
        if (lower.contains("actual_sequence_length") || lower.contains("actual_seq_len")) {
            long val = Math.max(1, seqLen);
            ByteBuffer bb = ByteBuffer.wrap(host).order(ByteOrder.LITTLE_ENDIAN);
            if (dt == DataType.LONG && bb.remaining() >= 8) {
                bb.putLong(val);
            } else if (dt == DataType.INT && bb.remaining() >= 4) {
                bb.putInt((int) val);
            }
            return host;
        }
        if (lower.contains("mask") || lower.contains("input_id") || lower.contains("token")) {
            ByteBuffer bb = ByteBuffer.wrap(host).order(ByteOrder.LITTLE_ENDIAN);
            if (dt == DataType.LONG) {
                for (long i = 0; i < elems && bb.remaining() >= 8; i++) {
                    bb.putLong(1L);
                }
            } else if (dt == DataType.INT) {
                for (long i = 0; i < elems && bb.remaining() >= 4; i++) {
                    bb.putInt(1);
                }
            } else if (dt == DataType.FLOAT) {
                for (long i = 0; i < elems && bb.remaining() >= 4; i++) {
                    bb.putFloat(1.0f);
                }
            }
        }
        return host;
    }

    private static int toSdxDtype(DataType dt) {
        if (dt == null) {
            return SDX_DTYPE_FLOAT;
        }
        return switch (dt) {
            case BOOL -> SDX_DTYPE_BOOL;
            case HALF -> SDX_DTYPE_HALF;
            case BFLOAT16 -> SDX_DTYPE_BFLOAT16;
            case FLOAT -> SDX_DTYPE_FLOAT;
            case DOUBLE -> SDX_DTYPE_DOUBLE;
            case BYTE -> SDX_DTYPE_INT8;
            case SHORT -> SDX_DTYPE_INT16;
            case INT -> SDX_DTYPE_INT32;
            case LONG -> SDX_DTYPE_INT64;
            case UBYTE -> SDX_DTYPE_UINT8;
            case UINT16 -> SDX_DTYPE_UINT16;
            case UINT32 -> SDX_DTYPE_UINT32;
            case UINT64 -> SDX_DTYPE_UINT64;
            default -> SDX_DTYPE_FLOAT;
        };
    }

    private static void copyCompanionFiles(Path srcDir, Path dstDir) throws IOException {
        if (srcDir == null || dstDir == null || !Files.isDirectory(srcDir)) {
            return;
        }
        Files.createDirectories(dstDir);
        for (String name : COMPANION_FILES) {
            Path src = srcDir.resolve(name);
            Path dst = dstDir.resolve(name);
            if (Files.isRegularFile(src) && !src.toAbsolutePath().normalize().equals(dst.toAbsolutePath().normalize())) {
                Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static ObjectNode buildDoneEvent(
            CompileOptions opts,
            SdxWebModelRunner.SdzInspection info,
            boolean alreadyReady) {
        ObjectNode done = MAPPER.createObjectNode();
        done.put("type", "done");
        done.put("ok", true);
        done.put("stage", "ready");
        done.put("progress", 100);
        done.put("alreadyReady", alreadyReady);
        done.put("outputPath", opts.outputSdz().toAbsolutePath().normalize().toString());
        if (!opts.readyModelId().isBlank()) {
            done.put("readyModelId", opts.readyModelId());
        }
        done.put("hasWebPlan", info.hasWebPlan());
        done.put("shaderFormat", info.shaderFormat());
        done.put("spirvShaderCount", info.spirvShaderCount());
        done.put("wgslShaderCount", info.wgslShaderCount());
        done.put("sdnbShardCount", info.sdnbShardCount());
        done.put("archiveBytes", info.archiveBytes());
        done.put("message", alreadyReady
                ? "WebGPU plan already compiled"
                : "Compiled WebGPU/WASM plan (" + info.spirvShaderCount() + " SPIR-V shaders)");
        return done;
    }

    private static void emitProgress(EventSink sink, String stage, int progress, String message) {
        if (sink == null) {
            return;
        }
        ObjectNode node = MAPPER.createObjectNode();
        node.put("type", "progress");
        node.put("ok", true);
        node.put("stage", stage);
        node.put("progress", progress);
        node.put("message", message);
        sink.accept(node);
    }

    private static void emitJson(PrintStream out, ObjectNode node) {
        try {
            out.println(MAPPER.writeValueAsString(node));
            out.flush();
        } catch (IOException ignored) {
        }
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur instanceof InvocationTargetException ite && ite.getCause() != null) {
            cur = ite.getCause();
        }
        return cur;
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
