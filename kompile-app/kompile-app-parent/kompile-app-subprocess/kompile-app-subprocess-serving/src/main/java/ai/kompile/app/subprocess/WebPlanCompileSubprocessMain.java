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
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.Pointer;
import org.nd4j.autodiff.samediff.SDVariable;
import org.nd4j.autodiff.samediff.SameDiff;
import org.nd4j.linalg.api.buffer.DataType;

import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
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
 * <p>Uses {@code org.nd4j.dsp.runtime.SdxRuntime} dynamically when available on the Vulkan
 * subprocess classpath so the slim harness remains ML-free and non-Vulkan builds fail with
 * a clear, actionable diagnostic.</p>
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

    public record CompileOptions(
            Path sourceSdz,
            Path outputSdz,
            String readyModelId,
            boolean allowF16,
            boolean allowSubgroups,
            int seqLen) {
    }

    @FunctionalInterface
    public interface EventSink {
        void accept(ObjectNode event);
    }

    private record InputSpec(String name, DataType dataType, long[] shape) {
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
        return new CompileOptions(source, output, readyModelId, allowF16, allowSubgroups, seqLen);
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
        GraphMetadata meta = inspectSameDiffMetadata(opts.sourceSdz());
        emitProgress(sink, "initializing_vulkan", 35,
                "Initializing Vulkan + MLIR WebGPU compiler (" + meta.inputs().size() + " inputs)…");

        Path tempRoot = Files.createTempDirectory("kompile-web-compile-");
        Path exportDir = tempRoot.resolve("export");
        Files.createDirectories(exportDir);
        Path stagedSdz = tempRoot.resolve("staged-web.sdz");
        try {
            exportWithSdxRuntime(opts, meta, exportDir, sink);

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

    private static GraphMetadata inspectSameDiffMetadata(Path sourceSdz) {
        Map<String, InputSpec> inputs = new LinkedHashMap<>();
        List<String> outputs = new ArrayList<>();
        SameDiff sd = SameDiff.load(sourceSdz.toFile(), false);
        try {
            for (String inName : sd.inputs()) {
                SDVariable v = sd.getVariable(inName);
                DataType dt = v != null && v.dataType() != null ? v.dataType() : DataType.FLOAT;
                long[] shape = v != null && v.getShape() != null ? v.getShape() : new long[]{1L};
                inputs.put(inName, new InputSpec(inName, dt, shape));
            }
            List<String> graphOutputs = sd.outputs();
            if (graphOutputs != null) {
                for (String outName : graphOutputs) {
                    if (outName != null && !outName.isBlank()) {
                        outputs.add(outName);
                    }
                }
            }
        } finally {
            sd.close();
        }
        return new GraphMetadata(inputs, outputs);
    }

    private static void exportWithSdxRuntime(
            CompileOptions opts,
            GraphMetadata meta,
            Path exportDir,
            EventSink sink) throws Exception {
        Class<?> sdxRuntimeClass;
        try {
            sdxRuntimeClass = Class.forName("org.nd4j.dsp.runtime.SdxRuntime");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(
                    "WebGPU/WASM compilation requires the Vulkan + SDX runtime (org.nd4j.dsp.runtime.SdxRuntime "
                            + "and nd4j-vulkan). Install the Vulkan backend overlay (e.g. ./redeploy.sh vulkan or "
                            + "place nd4j-vulkan + nd4j-sdx in lib/backends/vulkan).", e);
        }

        Class<?> modelOptionsClass = Class.forName("org.nd4j.dsp.runtime.SdxRuntime$ModelOptions");
        Class<?> runOptionsClass = Class.forName("org.nd4j.dsp.runtime.SdxRuntime$RunOptions");
        Class<?> tensorViewClass = Class.forName("org.nd4j.dsp.runtime.SdxRuntime$TensorView");

        int sdxBackendVulkan = sdxRuntimeClass.getField("SDX_BACKEND_VULKAN").getInt(null);
        int sdxGpuTargetVulkan = sdxRuntimeClass.getField("SDX_GPU_TARGET_VULKAN").getInt(null);

        Object modelOptions = modelOptionsClass.getDeclaredConstructor().newInstance();
        modelOptionsClass.getMethod("backend", int.class).invoke(modelOptions, sdxBackendVulkan);
        modelOptionsClass.getMethod("gpuTarget", int.class).invoke(modelOptions, sdxGpuTargetVulkan);
        modelOptionsClass.getMethod("strictBackend", boolean.class).invoke(modelOptions, true);
        modelOptionsClass.getMethod("allowRuntimeJit", boolean.class).invoke(modelOptions, true);

        Object runOptions = runOptionsClass.getMethod("mobileVulkan").invoke(null);

        AutoCloseable runtime = (AutoCloseable) sdxRuntimeClass.getMethod("create").invoke(null);
        List<BytePointer> ownedBuffers = new ArrayList<>();
        try (runtime) {
            Method loadModel = sdxRuntimeClass.getMethod("loadModel", String.class, modelOptionsClass);
            AutoCloseable model = (AutoCloseable) loadModel.invoke(runtime, opts.sourceSdz().toString(), modelOptions);
            try (model) {
                String[] reqOutputs = meta.outputs().isEmpty()
                        ? new String[0]
                        : meta.outputs().toArray(new String[0]);
                Method createCtx = model.getClass().getMethod("createInferenceContext", String[].class);
                AutoCloseable ctx = (AutoCloseable) createCtx.invoke(model, (Object) reqOutputs);
                try (ctx) {
                    emitProgress(sink, "shaping_warmup", 52,
                            "Running Vulkan DSP warmup pass to freeze shapes & plan buffers…");
                    String[] ctxInputs = (String[]) ctx.getClass().getMethod("inputNames").invoke(ctx);
                    Object tensorArray = Array.newInstance(tensorViewClass, ctxInputs.length);
                    Method hostTensor = tensorViewClass.getMethod(
                            "hostTensor", Pointer.class, long[].class, int.class, long.class);

                    for (int i = 0; i < ctxInputs.length; i++) {
                        String inName = ctxInputs[i];
                        InputSpec spec = meta.inputs().get(inName);
                        DataType dt = spec != null ? spec.dataType() : inferFallbackDtype(inName);
                        long[] concreteShape = concretizeShape(inName, spec != null ? spec.shape() : null, opts.seqLen());
                        BytePointer dataPtr = allocateWarmupBuffer(inName, dt, concreteShape);
                        ownedBuffers.add(dataPtr);
                        long byteLen = dataPtr.capacity();
                        Object view = hostTensor.invoke(null, dataPtr, concreteShape, toSdxDtype(dt), byteLen);
                        Array.set(tensorArray, i, view);
                    }

                    Method runAllocating = ctx.getClass().getMethod(
                            "runAllocating", tensorArray.getClass(), runOptionsClass);
                    runAllocating.invoke(ctx, tensorArray, runOptions);

                    emitProgress(sink, "lowering_spirv", 70,
                            "Lowering MLIR KernelSpec stages to WebGPU SPIR-V & SDWP plan.bin…");
                    Method exportWebPlan = ctx.getClass().getMethod(
                            "exportWebPlan", String.class, boolean.class, boolean.class);
                    exportWebPlan.invoke(ctx, exportDir.toString(), opts.allowF16(), opts.allowSubgroups());
                }
            }
        } finally {
            for (BytePointer bp : ownedBuffers) {
                try {
                    bp.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static DataType inferFallbackDtype(String inputName) {
        String lower = inputName == null ? "" : inputName.toLowerCase(Locale.ROOT);
        if (lower.contains("input_id") || lower.contains("token")
                || lower.contains("position") || lower.contains("mask")) {
            return DataType.INT64;
        }
        return DataType.FLOAT;
    }

    private static long[] concretizeShape(String inputName, long[] rawShape, int seqLen) {
        if (rawShape == null || rawShape.length == 0) {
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

    private static BytePointer allocateWarmupBuffer(String inputName, DataType dt, long[] shape) {
        long elems = 1L;
        for (long d : shape) {
            elems = Math.multiplyExact(elems, Math.max(1L, d));
        }
        int elemBytes = Math.max(1, dt.width());
        long byteLen = Math.multiplyExact(elems, elemBytes);
        byte[] host = new byte[(int) Math.min(byteLen, Integer.MAX_VALUE)];
        String lower = inputName == null ? "" : inputName.toLowerCase(Locale.ROOT);
        if (lower.contains("mask") || lower.contains("input_id") || lower.contains("token")) {
            ByteBuffer bb = ByteBuffer.wrap(host).order(ByteOrder.LITTLE_ENDIAN);
            if (dt == DataType.INT64) {
                for (long i = 0; i < elems && bb.remaining() >= 8; i++) {
                    bb.putLong(1L);
                }
            } else if (dt == DataType.INT32) {
                for (long i = 0; i < elems && bb.remaining() >= 4; i++) {
                    bb.putInt(1);
                }
            } else if (dt == DataType.FLOAT) {
                for (long i = 0; i < elems && bb.remaining() >= 4; i++) {
                    bb.putFloat(1.0f);
                }
            }
        }
        BytePointer ptr = new BytePointer(host.length);
        ptr.put(host);
        return ptr;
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
