/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.utils.GgufMetadataReader;
import ai.kompile.utils.HashUtils;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.logs.AgentLogRecord;
import ai.kompile.cli.common.logs.SubprocessLogWriter;
import ai.kompile.cli.common.util.JavaRuntimeLocator;
import ai.kompile.cli.main.CliProcessLauncher;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.KompileLocalModels;
import ai.kompile.cli.main.install.registry.ComponentRegistry;
import ai.kompile.cli.main.models.LocalModelBootstrapService;
import ai.kompile.cli.main.models.LocalModelCatalog;
import ai.kompile.cli.main.models.LocalModelDiagnosticsConfig;
import ai.kompile.cli.main.models.LocalModelMetadataResolver;
import ai.kompile.cli.main.project.LocalProjectModelBootstrap;
import ai.kompile.cli.main.project.LocalSubprocessWatchdog;
import ai.kompile.cli.main.util.OSResolver;
import ai.kompile.modelmanager.KompileModelManager;
import ai.kompile.modelmanager.vlm.VisionLanguagePackageLayout;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Starts Kompile's first-party, low-overhead LLM serving subprocess for
 * Standard Chat when no Kompile application instance is selected.
 *
 * <p>The child is the same {@code ServingSubprocessMain} used by the higher
 * level application. It owns the ND4J backend and exposes only the bounded
 * loopback LLM API; it is not a full Kompile instance and is stopped with the
 * CLI chat session.</p>
 */
public final class KompileLocalServingBootstrap {

    /** Optional {@code Consumer<StartupProgress>} runtime option for live loading progress. */
    public static final String PROGRESS_LISTENER_OPTION = "progressListener";
    static final String SERVING_EXECUTABLE_PROPERTY = "kompile.model.serving.executable";
    static final String SERVING_EXECUTABLE_ENV = "KOMPILE_MODEL_SERVING_EXECUTABLE";
    static final String SERVING_JAR_PROPERTY = "kompile.model.serving.jar";
    static final String SERVING_JAR_ENV = "KOMPILE_MODEL_SERVING_JAR";
    static final String SERVING_CLASSPATH_PROPERTY = "kompile.model.serving.classpath";
    static final String SERVING_PLACEMENT_PROPERTY = "kompile.model.serving.placement";
    static final String IDLE_SHUTDOWN_MS_PROPERTY = "kompile.serving.subprocess.idle-shutdown-ms";
    static final String JAVA_EXECUTABLE_PROPERTY = "kompile.model.serving.java";
    static final String HEAP_PROPERTY = "kompile.model.serving.heap";
    static final String PORT_PROPERTY = "kompile.chat.serving.port";
    static final String MODEL_ENV = "KOMPILE_CHAT_MODEL_PATH";
    static final String TOKENIZER_ENV = "KOMPILE_CHAT_TOKENIZER_PATH";
    static final String MODEL_STAGE_DIR_ENV = "KOMPILE_MODEL_STAGE_DIR";
    static final String SERVING_MAIN_CLASS = "ai.kompile.app.subprocess.ServingSubprocessMain";
    static final String STAGED_CONVERT_MAIN_CLASS = "ai.kompile.app.subprocess.StagedConvertMain";
    private static final String BACKEND_SERVICE_RESOURCE =
            "META-INF/services/org.nd4j.linalg.factory.Nd4jBackend";
    private static final String[] FORWARDED_PROPERTY_PREFIXES = {
            "org.nd4j.", "nd4j.", "org.bytedeco.", "cuda.", "cudnn.",
            "openblas.", "mkl.", "vulkan.", "zluda."
    };
    private static final Set<String> BLOCKED_VENDOR_SELECTION_VARS = Set.of(
            "CUDA_VISIBLE_DEVICES", "CUDA_DEVICE_ORDER");

    private static final String HOST = "127.0.0.1";
    private static final int OUTPUT_TAIL_LIMIT = 80;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private KompileLocalServingBootstrap() {
    }

    public record ResolvedModel(String modelId, Path modelPath, Path tokenizerPath) {
    }

    /**
     * Structured progress update emitted while a local model is bootstrapped, downloaded,
     * staged/converted, started, and loaded from disk into RAM/GPU.
     */
    public record StartupProgress(
            String phase,
            String message,
            String modelId,
            String detail,
            long elapsedMs,
            long bytesDownloaded,
            long totalBytes,
            int fileIndex,
            int totalFiles) {
        public StartupProgress(
                String phase,
                String message,
                String modelId,
                String detail,
                long elapsedMs) {
            this(phase, message, modelId, detail, elapsedMs, -1L, -1L, 0, 0);
        }
    }

    @SuppressWarnings("unchecked")
    private static Consumer<StartupProgress> progressListener(Map<String, Object> options) {
        if (options == null) return null;
        Object raw = options.get(PROGRESS_LISTENER_OPTION);
        return raw instanceof Consumer<?> consumer ? (Consumer<StartupProgress>) consumer : null;
    }

    static void emitProgress(
            Consumer<StartupProgress> listener,
            String phase,
            String message,
            String modelId,
            String detail,
            long elapsedMs) {
        emitProgress(listener, phase, message, modelId, detail, elapsedMs, -1L, -1L, 0, 0);
    }

    static void emitProgress(
            Consumer<StartupProgress> listener,
            String phase,
            String message,
            String modelId,
            String detail,
            long elapsedMs,
            long bytesDownloaded,
            long totalBytes,
            int fileIndex,
            int totalFiles) {
        if (listener == null) return;
        try {
            listener.accept(new StartupProgress(
                    phase == null ? "" : phase,
                    message == null ? "" : message,
                    modelId,
                    detail == null || detail.isBlank() ? null : detail.trim(),
                    Math.max(0L, elapsedMs),
                    bytesDownloaded,
                    totalBytes,
                    Math.max(0, fileIndex),
                    Math.max(0, totalFiles)));
        } catch (RuntimeException ignored) {
            // Never let a UI/event listener abort local model startup.
        }
    }

    public record LauncherArtifact(
            Path path,
            boolean nativeExecutable,
            boolean classpathMode,
            String classpath) {
        public LauncherArtifact {
            path = path.toAbsolutePath().normalize();
        }

        public LauncherArtifact(Path path, boolean nativeExecutable) {
            this(path, nativeExecutable, false, null);
        }

        static LauncherArtifact forClasspath(Path anchorJar, String classpath) {
            return new LauncherArtifact(anchorJar, false, true, classpath);
        }
    }

    /**
     * Transient runtime values for one CLI chat session. Closing the result
     * stops only the child started by this bootstrap.
     */
    public record StartupResult(
            String modelId,
            Path modelPath,
            Path tokenizerPath,
            URI baseUrl,
            LauncherArtifact launcher,
            Process process,
            Path argsFile,
            Thread outputReader,
            String subprocessRunId,
            Path logFile,
            Path metaFile,
            SubprocessLogWriter logWriter,
            String watchdogId) implements AutoCloseable {

        public StartupResult(
                String modelId,
                Path modelPath,
                Path tokenizerPath,
                URI baseUrl,
                LauncherArtifact launcher,
                Process process,
                Path argsFile,
                Thread outputReader) {
            this(modelId, modelPath, tokenizerPath, baseUrl, launcher, process, argsFile,
                    outputReader, null, null, null, null, null);
        }

        void applyTo(ChatConfig config) {
            config.setModel(modelId);
            config.setBaseUrl(baseUrl.toString());
        }

        @Override
        public void close() {
            if (watchdogId != null) {
                LocalSubprocessWatchdog.get().deregister(watchdogId);
            }
            stopProcess(process);
            if (outputReader != null) {
                try {
                    outputReader.join(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (logWriter != null) {
                try {
                    Integer exitCode = process != null && !process.isAlive()
                            ? process.exitValue() : null;
                    logWriter.writeEnd(new SubprocessLogWriter.SubprocessRunResult(
                            "TERMINATED", exitCode, null, false, false));
                } catch (Exception ignored) {
                    // The process is already stopped; retain every line written so far.
                } finally {
                    logWriter.close();
                }
            }
            if (argsFile != null) {
                try {
                    Files.deleteIfExists(argsFile);
                } catch (IOException ignored) {
                    // The OS will remove its temporary directory eventually.
                }
            }
        }
    }

    public static StartupResult ensureReady(ChatConfig config, int timeoutSeconds)
            throws BootstrapException {
        return ensureReady(config, timeoutSeconds, Map.of());
    }

    public static StartupResult ensureReady(
            ChatConfig config, int timeoutSeconds, Map<String, Object> runtimeOptions)
            throws BootstrapException {
        requireLocalProvider(config);
        Map<String, Object> options = runtimeOptions == null ? Map.of() : runtimeOptions;
        Path componentDirectory = componentDirectory();
        Path installHome = resolveInstallHome(componentDirectory);
        Consumer<StartupProgress> progress = progressListener(options);
        String requested = firstNonBlank(config.getModel(), "(configured local model)");
        emitProgress(progress, "resolving",
                "Bootstrapping local model " + requested + "...", requested,
                "Checking local model cache and preparing runtime", 0L);
        try {
            ResolvedModel model = resolveModel(
                    config.getModel(), installHome, KompileHome.homeDirectory().toPath(),
                    System.getenv(), progress);
            return startResolved(
                    model, timeoutSeconds, componentDirectory,
                    runtimeProperties(options), System.getenv(), childEnvironment(options), options);
        } catch (IOException e) {
            throw new BootstrapException(e.getMessage(), e);
        }
    }

    /**
     * Start the standalone serving component with a model already resolved by a
     * folder-local project bootstrap.
     */
    public static StartupResult ensureReady(
            ChatConfig config,
            int timeoutSeconds,
            String modelId,
            Path modelPath,
            Path tokenizerPath,
            Map<String, Object> runtimeOptions) throws BootstrapException {
        requireLocalProvider(config);
        Map<String, Object> options = runtimeOptions == null ? Map.of() : runtimeOptions;
        try {
            return startResolved(
                    resolveProjectModel(modelId, modelPath, tokenizerPath),
                    timeoutSeconds,
                    componentDirectory(),
                    runtimeProperties(options),
                    System.getenv(),
                    childEnvironment(options),
                    options);
        } catch (IOException e) {
            throw new BootstrapException(e.getMessage(), e);
        }
    }

    static ResolvedModel resolveProjectModel(
            String modelId, Path modelPath, Path tokenizerPath) throws IOException {
        if (modelPath == null || !Files.exists(modelPath)) {
            throw new IOException("Resolved project model does not exist: " + modelPath);
        }
        Optional<Path> visionPackage = VisionLanguagePackageLayout.packageDirectory(modelPath);
        if (visionPackage.isPresent()) {
            // The package's own tokenizer.json is the one its loader reads.
            return resolveVisionLanguagePackage(visionPackage.get(), modelId);
        }
        ResolvedModel resolved = Files.isDirectory(modelPath)
                ? resolveLocalModel(modelPath, modelId)
                : new ResolvedModel(
                        firstNonBlank(modelId, modelPath.getFileName().toString()),
                        modelPath.toAbsolutePath().normalize(), null);
        return tokenizerPath == null ? resolved : new ResolvedModel(
                resolved.modelId(), resolved.modelPath(), tokenizerPath.toAbsolutePath().normalize());
    }

    /**
     * Start the standalone serving component for a user-supplied model file or
     * directory. Directories are resolved with the same GGUF/SDZ and tokenizer
     * rules used by local chat, so CLI entry points share one launcher contract.
     */
    public static StartupResult ensureReady(
            String modelId,
            Path modelCandidate,
            int timeoutSeconds,
            Map<String, Object> runtimeOptions) throws BootstrapException {
        if (modelCandidate == null) {
            throw new BootstrapException("Local model path is required");
        }
        Map<String, Object> options = runtimeOptions == null ? Map.of() : runtimeOptions;
        try {
            ResolvedModel resolved = resolveLocalModel(modelCandidate, modelId);
            return startResolved(
                    resolved,
                    timeoutSeconds,
                    componentDirectory(),
                    runtimeProperties(options),
                    System.getenv(),
                    childEnvironment(options),
                    options);
        } catch (IOException e) {
            throw new BootstrapException(e.getMessage(), e);
        }
    }

    private static Properties runtimeProperties(Map<String, Object> options) {
        Properties properties = new Properties();
        properties.putAll(System.getProperties());
        copyOption(properties, SERVING_EXECUTABLE_PROPERTY, options, "servingExecutable");
        copyOption(properties, SERVING_JAR_PROPERTY, options, "servingJar");
        copyOption(properties, JAVA_EXECUTABLE_PROPERTY, options, "javaExecutable");
        copyOption(properties, HEAP_PROPERTY, options, "heapSize");
        return properties;
    }

    /**
     * Cache marker naming the staged artifact of a GGUF source under the configured
     * weight dtype. The SDZ records its graph as-converted, so a dtype change must
     * produce a different file (and the GGUF mtime participates in the key).
     */
    static Path stagedSdzPath(Path source, String weightDtype,
                              Map<String, String> environment) throws IOException {
        String base = source.getFileName().toString().replaceFirst(
                "(?i)\\.(gguf|ggml|safetensors|onnx|pb|h5|keras)$", "");
        String dtype = weightDtype == null || weightDtype.isBlank()
                ? "auto" : weightDtype.trim().toLowerCase(Locale.ROOT);
        long stamp = Files.getLastModifiedTime(source).toMillis();
        String configured = environment == null ? null : environment.get(MODEL_STAGE_DIR_ENV);
        configured = configured == null || configured.isBlank() ? null : configured.trim();
        if (configured == null) {
            return source.resolveSibling(String.format("%s-%s-%d.sdz", base, dtype, stamp));
        }
        Path directory = Path.of(configured);
        if (!directory.isAbsolute()) {
            throw new IOException(MODEL_STAGE_DIR_ENV + " must be an absolute path: " + configured);
        }
        directory = directory.normalize();
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory)) {
            throw new IOException(MODEL_STAGE_DIR_ENV + " is not a directory: " + directory);
        }
        String sourceKey = HashUtils.sha256Hex(source.toAbsolutePath().normalize().toString())
                .substring(0, 12);
        return directory.resolve(String.format(
                "%s-%s-%s-%d.sdz", base, sourceKey, dtype, stamp));
    }

    /**
     * Ensure the model is a canonical SameDiff artifact before serving. A raw
     * {@code .gguf} is converted ONCE by a short-lived child process which exits
     * before serving launches — conversion heap/native memory is fully reclaimed
     * and the serving child never runs the GGUF import + optimizer dup() pipeline.
     * The staged SDZ is cached beside the GGUF by default, or under
     * {@link #MODEL_STAGE_DIR_ENV} when a caller must keep the source immutable.
     * The cache key includes source identity, mtime, and dtype; repeat launches
     * skip conversion entirely.
     */
    static ResolvedModel ensureStagedModel(
            ResolvedModel model,
            Path installHome,
            Properties properties,
            Map<String, String> environment,
            Map<String, Object> runtimeOptions) throws BootstrapException {
        return ensureStagedModel(model, installHome, null, properties, environment, runtimeOptions);
    }

    static ResolvedModel ensureStagedModel(
            ResolvedModel model,
            Path installHome,
            Path componentDirectory,
            Properties properties,
            Map<String, String> environment,
            Map<String, Object> runtimeOptions) throws BootstrapException {
        Path modelPath = model.modelPath();
        // A vision-language package is served whole. Converting one of its parts (the decoder
        // ONNX, say) would serve a text-only fragment of it instead.
        if (VisionLanguagePackageLayout.packageDirectory(modelPath).isPresent()) {
            return model;
        }
        String name = modelPath.getFileName().toString().toLowerCase(Locale.ROOT);
        Consumer<StartupProgress> progress = progressListener(runtimeOptions);
        if (name.endsWith(".sdz") && Files.isRegularFile(modelPath)) {
            long stagedBytes = 0L;
            try {
                stagedBytes = Files.size(modelPath);
            } catch (IOException ignored) {
            }
            System.err.println("  Staged model (cached SDZ): " + modelPath.getFileName());
            emitProgress(progress, "resolving",
                    "Using cached SameDiff (.sdz) archive for " + model.modelId(),
                    model.modelId(),
                    "SDZ cache hit: " + modelPath.getFileName()
                            + (stagedBytes > 0 ? " (" + formatByteCount(stagedBytes) + ")" : "")
                            + " — skipping conversion",
                    0L);
            return model;
        }
        // Any convertible SOURCE format (gguf/ggml, safetensors, onnx, tensorflow/keras)
        // gets staged to canonical SDZ. Already-canonical artifacts pass through.
        boolean convertible = name.endsWith(".gguf") || name.endsWith(".ggml")
                || name.endsWith(".safetensors") || name.endsWith(".onnx")
                || name.endsWith(".pb") || name.endsWith(".h5") || name.endsWith(".keras");
        if (!convertible || !Files.isRegularFile(modelPath)) {
            return model;
        }
        String weightDtype = stringOption(runtimeOptions, "weightDtype", null);
        Path staged;
        try {
            staged = stagedSdzPath(modelPath, weightDtype, environment);
            if (isStagedArtifactValid(staged, modelPath)) {
                long stagedBytes = Files.size(staged);
                System.err.println("  Staged model (cached, validated): " + staged.getFileName());
                emitProgress(progress, "resolving",
                        "Using cached SameDiff (.sdz) archive for " + model.modelId(),
                        model.modelId(),
                        "SDZ cache hit: " + staged.getFileName()
                                + (stagedBytes > 0 ? " (" + formatByteCount(stagedBytes) + ")" : "")
                                + " — skipping conversion",
                        0L);
                return new ResolvedModel(model.modelId(), staged, model.tokenizerPath());
            }
            if (Files.exists(staged)) {
                // Stale (converter-version change, truncated write, missing report).
                // Delete so the fresh conversion below republishes atomically.
                System.err.println("  Staged artifact stale or invalid — restaging");
                emitProgress(progress, "resolving",
                        "Cached SameDiff archive is stale — restaging " + model.modelId() + "...",
                        model.modelId(),
                        "Removing outdated " + staged.getFileName(),
                        0L);
                Files.deleteIfExists(staged);
                Files.deleteIfExists(staged.resolveSibling(staged.getFileName() + ".stage.json"));
            }
        } catch (IOException e) {
            throw new BootstrapException("Failed to resolve staged artifact path: " + e.getMessage(), e);
        }

        String ggufSummary = describeGgufArtifact(modelPath);
        if (ggufSummary != null) {
            System.err.println("  Detected GGUF: " + ggufSummary);
        }
        System.err.println("  Converting to staged SameDiff archive (once, backend="
                + stringOption(runtimeOptions, "conversionBackend", "cpu") + "): "
                + staged.getFileName());
        long start = System.currentTimeMillis();
        String convertDetail = ggufSummary != null
                ? ggufSummary + " -> " + staged.getFileName()
                : "Cached on disk after first load (" + modelPath.getFileName() + ")";
        emitProgress(progress, "converting",
                "Converting " + model.modelId() + " to SameDiff (.sdz) format (one-time)...",
                model.modelId(),
                convertDetail,
                0L);
        runOnceConversion(model.modelId(), modelPath, staged, weightDtype, installHome, componentDirectory,
                properties, environment, runtimeOptions, progress, start);
        System.err.printf("  Conversion completed in %ds; converter process exited%n",
                (System.currentTimeMillis() - start) / 1000);
        return new ResolvedModel(model.modelId(), staged, model.tokenizerPath());
    }

    static String describeGgufArtifact(Path path) {
        if (path == null) {
            return null;
        }
        try {
            Path target = path;
            if (Files.isDirectory(path)) {
                try (var stream = Files.list(path)) {
                    target = stream.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gguf"))
                            .sorted()
                            .filter(p -> {
                                String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
                                return !lower.contains("mmproj") && !lower.startsWith("mtp-") && !lower.startsWith("mtp_");
                            })
                            .findFirst()
                            .orElse(null);
                }
            } else if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".gguf")) {
                return null;
            }
            if (target == null) {
                return null;
            }
            return GgufMetadataReader.inspect(target)
                    .map(GgufMetadataReader.GgufTypeInfo::summary)
                    .orElse(null);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Run the one-shot GGUF→SDZ converter ({@code StagedConvertMain}) as a foreground child that
     * terminates when done — no Spring/staging/web infrastructure, and the JVM exit reclaims all
     * conversion memory. Resolves the harness's {@code kompile-local-runtime} classpath or
     * configured serving JAR so conversion uses the same runtime contract as serving.
     */
    private static void runOnceConversion(
            String modelId,
            Path gguf,
            Path outputSdz,
            String weightDtype,
            Path installHome,
            Path componentDirectory,
            Properties properties,
            Map<String, String> environment,
            Map<String, Object> runtimeOptions,
            Consumer<StartupProgress> progress,
            long conversionStartMs) throws BootstrapException {
        String conversionClasspath = resolveConversionClasspath(
                installHome, componentDirectory, properties, environment);
        List<String> command = new ArrayList<>();
        command.add(javaExecutable(properties).toString());
        command.add("-Xmx" + firstNonBlank(property(properties, HEAP_PROPERTY), "8g"));
        command.add("-Dfile.encoding=UTF-8");
        command.add(SessionTmpPaths.jvmTmpDirPropertyArg());
        command.add("-Dorg.bytedeco.javacpp.pathsFirst=true");
        command.add("-Dorg.bytedeco.javacpp.nopointergc=true");
        String conversionBackend = stringOption(runtimeOptions, "conversionBackend", "cpu");
        if ("cpu".equalsIgnoreCase(conversionBackend)) {
            command.add("-Dnd4j.multibackend.disabled=true");
        }
        appendForwardedNd4jProperties(command, runtimeOptions);
        command.add("-cp");
        command.add(conversionClasspath);
        command.add(STAGED_CONVERT_MAIN_CLASS);
        command.add("--input=" + gguf.toAbsolutePath().normalize());
        command.add("--output=" + outputSdz.toAbsolutePath().normalize());
        if (weightDtype != null && !weightDtype.isBlank()) {
            command.add("--weight-dtype=" + weightDtype.trim());
        }
        // Conversion backend: cpu by default (conversion is I/O + dequantize work; GPU
        // context init adds startup cost and nondeterminism under host memory pressure).
        // MCP override via runtimeOptions.conversionBackend = cpu | gpu | auto.
        command.add("--backend=" + conversionBackend);

        Process process = null;
        String convertRunId = UUID.randomUUID().toString();
        String watchdogId = null;
        SubprocessLogWriter logWriter = null;
        Path convertLogPath = null;
        String finalState = "FAILED";
        String finalError = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            SessionTmpPaths.applyTmpEnvironment(builder.environment(), null);
            propagateBackendEnvironment(builder.environment(), runtimeOptions);
            if (environment != null) {
                builder.environment().putAll(environment);
            }
            process = builder.start();
            watchdogId = "model-convert-" + convertRunId;
            LocalSubprocessWatchdog.get().register(
                    watchdogId, process, "model-convert",
                    "one-shot model staging for " + gguf.getFileName());
            try {
                logWriter = new SubprocessLogWriter("model-convert", convertRunId);
                logWriter.putMetadata("processType", "model-convert");
                logWriter.putMetadata("modelId", modelId);
                logWriter.putMetadata("sourceFile", gguf.toAbsolutePath().normalize().toString());
                logWriter.putMetadata("outputFile", outputSdz.toAbsolutePath().normalize().toString());
                logWriter.putMetadata("conversionBackend", conversionBackend);
                logWriter.putMetadata("streamMode", "COMBINED");
                logWriter.writeStart(new SubprocessLogWriter.SubprocessRunContext(
                        modelId, command, stringOption(runtimeOptions, "projectRoot", null),
                        process.pid(), firstNonBlank(property(properties, HEAP_PROPERTY), "8g")));
                convertLogPath = logWriter.getLogFile().toPath();
                System.err.println("  Conversion log: " + convertLogPath);
            } catch (IOException ignored) {
                // Best-effort logging: never fail conversion if the log file cannot be opened.
                logWriter = null;
            }
            List<String> tail = new ArrayList<>();
            Path pendingSdz = outputSdz.resolveSibling("." + outputSdz.getFileName() + ".pending");
            AtomicReference<String> currentStep = new AtomicReference<>("importing");
            AtomicReference<String> currentDetail = new AtomicReference<>(
                    "Cached on disk after first load (" + gguf.getFileName() + ")");
            ScheduledExecutorService heartbeat = null;
            if (progress != null) {
                heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "kompile-sdz-convert-progress");
                    t.setDaemon(true);
                    return t;
                });
                heartbeat.scheduleAtFixedRate(() -> {
                    String step = currentStep.get();
                    String detail = currentDetail.get();
                    long bytesWritten = -1L;
                    if ("saving".equals(step)) {
                        try {
                            if (Files.isRegularFile(pendingSdz)) {
                                long sz = Files.size(pendingSdz);
                                if (sz > 0L) {
                                    bytesWritten = sz;
                                    detail = detail + " (" + formatByteCount(sz) + " written)";
                                }
                            }
                        } catch (IOException ignored) {
                            // Best-effort live disk write observation.
                        }
                    }
                    emitProgress(progress, "converting",
                            conversionStepHeadline(modelId, step),
                            modelId,
                            detail,
                            System.currentTimeMillis() - conversionStartMs,
                            bytesWritten,
                            -1L,
                            0,
                            0);
                }, 1_500L, 1_500L, TimeUnit.MILLISECONDS);
            }
            long lastEmitMs = conversionStartMs;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (logWriter != null) {
                        try {
                            logWriter.writeLine(AgentLogRecord.Stream.STDOUT, line);
                        } catch (IOException ignored) {
                            // Continue draining so a logging failure cannot block the converter.
                        }
                    }
                    tail.add(line);
                    if (tail.size() > 40) tail.remove(0);
                    StageStep parsed = parseStageStepLine(line);
                    if (parsed != null) {
                        currentStep.set(parsed.step());
                        currentDetail.set(parsed.detail());
                        long now = System.currentTimeMillis();
                        lastEmitMs = now;
                        emitProgress(progress, "converting",
                                conversionStepHeadline(modelId, parsed.step()),
                                modelId,
                                parsed.detail(),
                                now - conversionStartMs);
                        continue;
                    }
                    long now = System.currentTimeMillis();
                    if (progress != null && now - lastEmitMs >= 2_000L) {
                        lastEmitMs = now;
                        String trimmed = line.trim();
                        if (!trimmed.isBlank()) {
                            String detail = trimmed.length() > 140 ? trimmed.substring(0, 140) + "…" : trimmed;
                            currentDetail.set(detail);
                            emitProgress(progress, "converting",
                                    conversionStepHeadline(modelId, currentStep.get()),
                                    modelId,
                                    detail,
                                    now - conversionStartMs);
                        }
                    }
                }
            } finally {
                if (heartbeat != null) {
                    heartbeat.shutdownNow();
                }
            }
            String logHint = convertLogPath == null ? "" : " (log: " + convertLogPath + ")";
            if (!process.waitFor(120, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                finalState = "TIMED_OUT";
                finalError = "GGUF staging conversion timed out" + logHint;
                throw new BootstrapException(finalError, null);
            }
            if (process.exitValue() != 0 || !Files.isRegularFile(outputSdz)) {
                finalState = "FAILED";
                finalError = "GGUF staging conversion failed (exit " + process.exitValue()
                        + ")" + logHint + ": " + String.join("\n", tail);
                throw new BootstrapException(finalError, null);
            }
            finalState = "COMPLETED";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finalState = "INTERRUPTED";
            finalError = "GGUF staging conversion interrupted"
                    + (convertLogPath == null ? "" : " (log: " + convertLogPath + ")");
            throw new BootstrapException(finalError, e);
        } catch (IOException e) {
            finalState = "FAILED";
            finalError = "GGUF staging conversion failed"
                    + (convertLogPath == null ? "" : " (log: " + convertLogPath + ")")
                    + ": " + e.getMessage();
            throw new BootstrapException(finalError, e);
        } finally {
            if (watchdogId != null) {
                LocalSubprocessWatchdog.get().deregister(watchdogId);
            }
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            endLog(logWriter, process, finalState, finalError);
        }
    }

    record StageStep(String step, String detail) { }

    static StageStep parseStageStepLine(String line) {
        if (line == null) {
            return null;
        }
        String trimmed = line.trim();
        String prefix = "[stage] step=";
        if (!trimmed.startsWith(prefix)) {
            return null;
        }
        String rest = trimmed.substring(prefix.length());
        int sep = rest.indexOf('|');
        String step = (sep >= 0 ? rest.substring(0, sep) : rest).trim().toLowerCase(Locale.ROOT);
        String detail = (sep >= 0 ? rest.substring(sep + 1) : "").trim();
        if (step.isEmpty()) {
            return null;
        }
        return new StageStep(step, detail.isEmpty() ? step : detail);
    }

    static String conversionStepHeadline(String modelId, String step) {
        String id = (modelId == null || modelId.isBlank()) ? "model" : modelId;
        if (step == null) {
            return "Converting " + id + " to SameDiff (.sdz) format (one-time)...";
        }
        return switch (step.trim().toLowerCase(Locale.ROOT)) {
            case "importing" -> "Converting " + id + " to SameDiff (.sdz): importing weights...";
            case "optimizing" -> "Converting " + id + " to SameDiff (.sdz): optimizing graph...";
            case "saving" -> "Converting " + id + " to SameDiff (.sdz): saving archive to disk...";
            case "validating" -> "Converting " + id + " to SameDiff (.sdz): validating archive...";
            case "finalizing" -> "Converting " + id + " to SameDiff (.sdz): finalizing metadata...";
            default -> "Converting " + id + " to SameDiff (.sdz) format (one-time)...";
        };
    }

    static String resolveConversionClasspath(
            Path installHome,
            Path componentDirectory,
            Properties properties,
            Map<String, String> environment) throws BootstrapException {
        String explicitJar = firstNonBlank(
                property(properties, SERVING_JAR_PROPERTY),
                environment == null ? null : environment.get(SERVING_JAR_ENV));
        if (explicitJar != null) {
            Path path = expandPath(explicitJar);
            if (Files.isRegularFile(path)) {
                return path.toAbsolutePath().normalize().toString();
            }
            throw new BootstrapException(
                    "Configured " + SERVING_JAR_ENV + " is not a readable JAR: " + path, null);
        }

        String childClasspath = currentChildClasspath(properties);
        if (findLocalRuntimeJarOnClasspath(childClasspath) != null
                && isClassAvailableOnClasspath(STAGED_CONVERT_MAIN_CLASS)) {
            return childClasspath;
        }

        Path installedLocalRuntime = findInstalledLocalRuntimeJar(installHome);
        if (installedLocalRuntime != null) {
            return buildInstalledLocalRuntimeClasspath(installHome, installedLocalRuntime);
        }

        try {
            Path componentJar = findServingJar(componentDirectory);
            if (componentJar != null) {
                return componentJar.toString();
            }
        } catch (IOException ignored) {
            // Continue searching install and development locations.
        }

        if (installHome != null) {
            for (String directory : List.of("lib", "bin")) {
                for (String name : List.of(
                        "kompile-model-serving.jar",
                        "kompile-app-subprocess-serving-exec.jar")) {
                    Path candidate = installHome.resolve(directory).resolve(name);
                    if (Files.isRegularFile(candidate)) {
                        return candidate.toAbsolutePath().normalize().toString();
                    }
                }
            }
        }

        Path developmentJar = findDevelopmentExecJar();
        if (developmentJar != null) {
            return developmentJar.toString();
        }

        if (childClasspath != null && !childClasspath.isBlank()
                && isClassAvailableOnClasspath(STAGED_CONVERT_MAIN_CLASS)
                && hasNd4jBackendOnClasspath()) {
            return childClasspath;
        }

        throw new BootstrapException(
                "No model-serving JAR or local-runtime classpath with " + STAGED_CONVERT_MAIN_CLASS
                        + " found under " + installHome + " — required to stage source models", null);
    }

    /**
     * Cheap validation of a cached staged artifact before trusting it: non-empty SDZ
     * plus a stage report whose converter version matches this deployment. The report
     * is written by StagedConvertMain on every successful (atomic, post-validated)
     * conversion, so its presence proves the artifact completed the full
     * convert → optimize → save → reload-validate pipeline. A missing or
     * version-mismatched report means the artifact predates a converter change and
     * must be restaged — this is what keeps DL4J-side staging improvements from being
     * shadowed by stale caches.
     */
    public static boolean isStagedArtifactValid(Path staged) {
        return isStagedArtifactValid(staged, null);
    }

    public static boolean isStagedArtifactValid(Path staged, Path source) {
        try {
            if (!Files.isRegularFile(staged) || Files.size(staged) == 0) {
                return false;
            }
            Path report = staged.resolveSibling(staged.getFileName() + ".stage.json");
            if (!Files.isRegularFile(report)) {
                return false;
            }
            String json = Files.readString(report);
            if (!json.contains("\"stageFormatVersion\": \""
                    + STAGE_FORMAT_VERSION + "\"")) {
                return false;
            }
            if (source != null) {
                String expectedSidecars = computeSidecarFingerprint(source);
                if (!expectedSidecars.isEmpty()
                        && !json.contains("\"sidecarFingerprint\": \"" + expectedSidecars + "\"")) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    static String computeSidecarFingerprint(Path source) {
        if (source == null || !source.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".safetensors")) {
            return "";
        }
        Path parent = source.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return "";
        }
        String primaryName = source.getFileName().toString();
        List<String> entries = new ArrayList<>();
        try (var stream = Files.list(parent)) {
            stream.filter(Files::isRegularFile).forEach(p -> {
                String name = p.getFileName().toString();
                String lower = name.toLowerCase(Locale.ROOT);
                if (name.equals(primaryName)) {
                    return;
                }
                if (lower.endsWith(".safetensors") || lower.equals("model.safetensors.index.json")) {
                    try {
                        entries.add(name + ":" + Files.size(p) + ":" + Files.getLastModifiedTime(p).toMillis());
                    } catch (IOException ignored) {
                        // ignore unreadable transient entry
                    }
                }
            });
        } catch (IOException ignored) {
            return "";
        }
        entries.sort(String::compareTo);
        return String.join(";", entries);
    }

    /** Must match StagedConvertMain.STAGE_FORMAT_VERSION. */
    private static final String STAGE_FORMAT_VERSION = "8";

    private static Path javaExecutable(Properties properties) {
        String configured = property(properties, JAVA_EXECUTABLE_PROPERTY);
        return configured == null || configured.isBlank()
                ? Path.of(JavaRuntimeLocator.javaExecutable())
                : Path.of(configured);
    }

    private static Map<String, String> childEnvironment(Map<String, Object> options) {
        Map<String, String> childEnvironment = new java.util.LinkedHashMap<>();
        Object environment = options.get("environment");
        if (environment instanceof Map<?, ?> values) {
            for (Map.Entry<?, ?> entry : values.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    childEnvironment.put(
                            String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                }
            }
        }
        return childEnvironment;
    }

    private static StartupResult startResolved(
            ResolvedModel model,
            int timeoutSeconds,
            Path componentDirectory,
            Properties properties,
            Map<String, String> environment,
            Map<String, String> childEnvironment,
            Map<String, Object> runtimeOptions) throws BootstrapException {
        Path installHome = resolveInstallHome(componentDirectory);
        Process process = null;
        Path argsFile = null;
        Thread outputReader = null;
        SubprocessLogWriter logWriter = null;
        String subprocessRunId = UUID.randomUUID().toString();
        List<String> outputTail = new ArrayList<>();

        try {
            // Stage-once GGUF→SDZ: a raw .gguf model artifact is converted to a canonical
            // SameDiff archive in a short-lived child process that EXITS before serving
            // starts (conversion memory is fully reclaimed). The serving child then takes
            // the native SameDiff.load fast path — never the per-launch GGUF import +
            // optimizer dup() round-trip. The staged artifact is cached next to the GGUF
            // unless the caller supplies an isolated model-stage directory.
            ResolvedModel servingModel = ensureStagedModel(
                    model, installHome, componentDirectory, properties, environment, runtimeOptions);
            LauncherArtifact launcher = resolveLauncher(
                    installHome, componentDirectory, properties, environment);
            int port = resolvePort(properties, runtimeOptions);
            String host = stringOption(runtimeOptions, "host", HOST);
            URI baseUrl = URI.create("http://" + host + ":" + port);
            // A staged (already-optimized) SDZ must skip the load-time optimizer:
            // re-optimizing it only triggers the dup() round-trip for zero benefit.
            if ((!servingModel.modelPath().equals(model.modelPath())
                    || isStagedArtifactValid(servingModel.modelPath()))
                    && !runtimeOptions.containsKey("optimizerEnabled")) {
                runtimeOptions = new java.util.LinkedHashMap<>(runtimeOptions);
                runtimeOptions.put("optimizerEnabled", Boolean.FALSE);
            }
            argsFile = writeServingArgs(servingModel, port, runtimeOptions);

            boolean detached = Boolean.TRUE.equals(runtimeOptions.get("detached"));
            List<String> command = buildCommand(launcher, argsFile, properties, runtimeOptions);
            ProcessBuilder processBuilder = new ProcessBuilder(command);
            processBuilder.redirectErrorStream(true);
            SessionTmpPaths.applyTmpEnvironment(processBuilder.environment(), null);
            propagateBackendEnvironment(processBuilder.environment(), runtimeOptions);
            processBuilder.environment().putAll(childEnvironment);
            Path detachedLogFile = null;
            if (detached) {
                Path logDir = KompileHome.homeDirectory().toPath().resolve("logs").resolve("subprocesses");
                Files.createDirectories(logDir);
                detachedLogFile = logDir.resolve("model-serving-" + subprocessRunId + ".log");
                processBuilder.redirectInput(ProcessBuilder.Redirect.from(nullDevice()));
                processBuilder.redirectOutput(ProcessBuilder.Redirect.appendTo(detachedLogFile.toFile()));
            }
            String detectedGguf = describeGgufArtifact(servingModel.modelPath());
            if (detectedGguf == null && !servingModel.modelPath().equals(model.modelPath())) {
                detectedGguf = describeGgufArtifact(model.modelPath());
            }
            LocalModelMetadataResolver.SafetensorsQuantInfo detectedStQuant = detectedGguf == null
                    ? LocalModelMetadataResolver.inspectLocalSafetensorsQuantization(servingModel.modelPath())
                    : null;
            if (detectedStQuant != null && !detectedStQuant.supportedDirectly()) {
                System.err.println("  Warning: " + detectedStQuant.summary());
            }
            String detectedSummary = detectedGguf != null
                    ? detectedGguf
                    : (detectedStQuant != null ? detectedStQuant.summary() : null);
            Consumer<StartupProgress> progress = progressListener(runtimeOptions);
            String startDetail = detectedSummary != null
                    ? detectedSummary + " (" + servingModel.modelPath().getFileName() + ")"
                    : servingModel.modelPath().getFileName().toString();
            emitProgress(progress, "starting_server",
                    "Starting local model server for " + servingModel.modelId() + "...",
                    servingModel.modelId(),
                    startDetail,
                    0L);
            process = processBuilder.start();
            String projectRoot = stringOption(runtimeOptions, "projectRoot", null);
            if (!detached) {
                // A pooled model runtime can serve several projects. Keep the process log global and
                // link each project/job through request-level trace events.
                logWriter = new SubprocessLogWriter("model-serving", subprocessRunId);
                logWriter.putMetadata("processType", "model-serving");
                logWriter.putMetadata("modelId", model.modelId());
                logWriter.putMetadata("modelPath", servingModel.modelPath().toString());
                if (detectedSummary != null) {
                    logWriter.putMetadata("detectedModelType", detectedSummary);
                }
                logWriter.putMetadata("launcher", launcher.path().toString());
                logWriter.putMetadata("streamMode", "COMBINED");
                logWriter.putMetadata("initialProjectRoot", projectRoot);
                logWriter.writeStart(new SubprocessLogWriter.SubprocessRunContext(
                        model.modelId(), command, projectRoot, process.pid(),
                        property(properties, HEAP_PROPERTY)));
                outputReader = drainOutput(process, outputTail, logWriter);
            }

            waitForReady(
                    process, baseUrl, servingModel.modelId(), Math.max(1, timeoutSeconds), outputTail, progress);

            System.err.println("Using Kompile's standalone model-serving subprocess:");
            System.err.println("  Runtime: " + launcher.path());
            System.err.println("  Model: " + servingModel.modelPath());
            if (detectedSummary != null) {
                System.err.println("  Format: " + detectedSummary);
            }
            System.err.println("  Endpoint: " + baseUrl);
            if (model.tokenizerPath() != null) {
                System.err.println("  Tokenizer: " + model.tokenizerPath());
            } else {
                System.err.println("  Tokenizer: model-owned / GGUF embedded");
            }

            String watchdogId = null;
            if (!detached) {
                watchdogId = "serving-" + subprocessRunId;
                LocalSubprocessWatchdog.get().register(
                        watchdogId, process.pid(), "model-serving",
                        "serving child for model " + servingModel.modelId());
            }

            return new StartupResult(
                    servingModel.modelId(), servingModel.modelPath(), servingModel.tokenizerPath(), baseUrl,
                    launcher, process, argsFile, outputReader,
                    subprocessRunId,
                    detached ? detachedLogFile : logWriter.getLogFile().toPath(),
                    detached ? null : logWriter.getMetaFile().toPath(),
                    logWriter,
                    watchdogId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopProcess(process);
            endLog(logWriter, process, "INTERRUPTED", e.getMessage());
            deleteQuietly(argsFile);
            throw new BootstrapException(
                    "Interrupted while starting the Kompile serving subprocess", e);
        } catch (IOException | RuntimeException e) {
            stopProcess(process);
            endLog(logWriter, process, "FAILED", e.getMessage());
            deleteQuietly(argsFile);
            throw new BootstrapException(e.getMessage(), e);
        }
    }

    private static void requireLocalProvider(ChatConfig config) throws BootstrapException {
        if (config == null || !config.isKompileLocalServing()) {
            throw new BootstrapException(
                    "Kompile local serving requires provider 'kompile-local'.");
        }
    }

    private static Path componentDirectory() {
        return new ComponentRegistry()
                .getInstallDirectory(ComponentRegistry.KOMPILE_MODEL_SERVING)
                .toPath().toAbsolutePath().normalize();
    }

    private static void copyOption(
            Properties properties,
            String property,
            Map<String, Object> options,
            String key) {
        Object value = options.get(key);
        if (value != null && !String.valueOf(value).isBlank()) {
            properties.setProperty(property, String.valueOf(value).trim());
        }
    }

    static Path resolveInstallHome(Path componentDirectory) {
        Path cursor = componentDirectory;
        for (int i = 0; i < 3 && cursor != null; i++) {
            cursor = cursor.getParent();
        }
        return cursor == null
                ? KompileHome.homeDirectory().toPath().toAbsolutePath().normalize()
                : cursor.toAbsolutePath().normalize();
    }

    static LauncherArtifact resolveLauncher(
            Path installHome,
            Path componentDirectory,
            Properties properties,
            Map<String, String> environment) throws IOException {
        return resolveLauncher(installHome, componentDirectory, properties, environment,
                CliProcessLauncher.requiresNativeChildren());
    }

    static LauncherArtifact resolveLauncher(
            Path installHome,
            Path componentDirectory,
            Properties properties,
            Map<String, String> environment,
            boolean nativeParent) throws IOException {
        String explicitExecutable = firstNonBlank(
                property(properties, SERVING_EXECUTABLE_PROPERTY),
                environment == null ? null : environment.get(SERVING_EXECUTABLE_ENV));
        if (explicitExecutable != null) {
            Path path = expandPath(explicitExecutable);
            if (!isRunnable(path)) {
                throw new IOException("Configured " + SERVING_EXECUTABLE_ENV
                        + " is not an executable file: " + path);
            }
            return new LauncherArtifact(path, true);
        }

        String explicitJar = firstNonBlank(
                property(properties, SERVING_JAR_PROPERTY),
                environment == null ? null : environment.get(SERVING_JAR_ENV));
        if (explicitJar != null) {
            Path path = expandPath(explicitJar);
            if (!Files.isRegularFile(path)) {
                throw new IOException("Configured " + SERVING_JAR_ENV
                        + " is not a readable JAR: " + path);
            }
            if (nativeParent) {
                throw new IOException("Native Kompile execution requires a native "
                        + "kompile-model-serving child executable, but "
                        + SERVING_JAR_ENV + " points to an executable JAR: " + path + ".");
            }
            return new LauncherArtifact(path, false);
        }

        if (installHome != null) {
            String suffix = OSResolver.isWindows() ? ".exe" : "";
            Path bin = installHome.toAbsolutePath().normalize().resolve("bin");
            for (String name : List.of(
                    "kompile-model-serving" + suffix,
                    "kompile-serving" + suffix)) {
                Path candidate = bin.resolve(name);
                if (isRunnable(candidate)) {
                    return new LauncherArtifact(candidate, true);
                }
            }
        }

        if (nativeParent) {
            throw new IOException(
                    "The native Kompile distribution does not contain bin/kompile-model-serving. "
                            + "Refusing to fall back to an executable JAR from a native chat or "
                            + "MCP process. Install the matching native local-model runtime or set "
                            + SERVING_EXECUTABLE_ENV + ".");
        }

        // When launched from the slim CLI harness + kompile-local-runtime.jar companion, prefer
        // re-using the harness's own classpath so the serving child runs on the exact same loaded
        // ND4J/DL4J backend as the parent instead of a separate shaded JAR that can drift.
        String childClasspath = currentChildClasspath(properties);
        Path harnessRuntimeJar = findLocalRuntimeJarOnClasspath(childClasspath);
        if (harnessRuntimeJar != null && isClassAvailableOnClasspath(SERVING_MAIN_CLASS)) {
            return LauncherArtifact.forClasspath(harnessRuntimeJar, childClasspath);
        }

        // Prefer the install root's single authoritative lib/kompile-local-runtime.jar over
        // standalone duplicate exec JARs so serving never drifts from local-runtime.
        Path installedLocalRuntime = findInstalledLocalRuntimeJar(installHome);
        if (installedLocalRuntime != null) {
            return LauncherArtifact.forClasspath(
                    installedLocalRuntime,
                    buildInstalledLocalRuntimeClasspath(installHome, installedLocalRuntime));
        }

        Path componentJar = findServingJar(componentDirectory);
        if (componentJar != null) {
            return new LauncherArtifact(componentJar, false);
        }

        if (installHome != null) {
            for (String directory : List.of("lib", "bin")) {
                for (String name : List.of(
                        "kompile-model-serving.jar",
                        "kompile-app-subprocess-serving-exec.jar")) {
                    Path candidate = installHome.resolve(directory).resolve(name);
                    if (Files.isRegularFile(candidate)) {
                        return new LauncherArtifact(candidate, false);
                    }
                }
            }
        }

        Path developmentJar = findDevelopmentExecJar();
        if (developmentJar != null) {
            return new LauncherArtifact(developmentJar, false);
        }

        if (childClasspath != null && !childClasspath.isBlank()
                && isClassAvailableOnClasspath(SERVING_MAIN_CLASS)
                && hasNd4jBackendOnClasspath()) {
            return LauncherArtifact.forClasspath(Path.of(".").toAbsolutePath().normalize(), childClasspath);
        }

        throw new IOException(
                "The installed Kompile distribution does not contain its model-serving runtime. "
                        + "Expected bin/kompile-model-serving or lib/kompile-model-serving.jar. "
                        + "Install the local-runtime overlay (`kompile install local-runtime --from-source <source>`), "
                        + "pull `runtime` / `serving` from a paired peer (`kompile peer sync <peer> --artifacts runtime --artifacts-only --direction pull --apply --yes`), "
                        + "or set " + SERVING_EXECUTABLE_ENV + " / " + SERVING_JAR_ENV + ".");
    }

    static List<String> buildCommand(
            LauncherArtifact launcher, Path argsFile, Properties properties) throws IOException {
        return buildCommand(launcher, argsFile, properties, Map.of());
    }

    static List<String> buildCommand(
            LauncherArtifact launcher,
            Path argsFile,
            Properties properties,
            Map<String, Object> runtimeOptions) throws IOException {
        CliProcessLauncher.requireCompatibleChild(
                "kompile-model-serving", launcher.nativeExecutable(), launcher.path());
        List<String> command = new ArrayList<>();
        if (launcher.nativeExecutable()) {
            command.add(launcher.path().toString());
            command.add(SessionTmpPaths.jvmTmpDirPropertyArg());
            appendManagedDiagnosticsJvmFlags(command, runtimeOptions);
            appendPlacementJvmFlags(command, properties, runtimeOptions);
            appendIdleShutdownFlag(command, runtimeOptions);
        } else {
            String configuredJava = property(properties, JAVA_EXECUTABLE_PROPERTY);
            if (configuredJava != null && !configuredJava.isBlank()) {
                Path java = expandPath(configuredJava);
                if (!isRunnable(java)) {
                    throw new IOException(
                            "Configured " + JAVA_EXECUTABLE_PROPERTY
                                    + " is not an executable file: " + java);
                }
                command.add(java.toString());
            } else {
                // Shared distribution-aware lookup: bundled jlink runtime first,
                // then JAVA_HOME/current JVM/PATH. This also works from native CLI.
                command.add(JavaRuntimeLocator.javaExecutable());
            }
        }

        if (!launcher.nativeExecutable()) {
            command.add("-Xmx" + firstNonBlank(
                    property(properties, HEAP_PROPERTY), "8g"));
            command.add("-Dfile.encoding=UTF-8");
            command.add(SessionTmpPaths.jvmTmpDirPropertyArg());
            command.add("-Dorg.bytedeco.javacpp.pathsFirst=true");
            command.add("-Dorg.bytedeco.javacpp.nopointergc=true");
            appendManagedDiagnosticsJvmFlags(command, runtimeOptions);
            appendForwardedNd4jProperties(command, runtimeOptions);
            appendPlacementJvmFlags(command, properties, runtimeOptions);
            appendIdleShutdownFlag(command, runtimeOptions);
            if (launcher.classpathMode()) {
                command.add("-cp");
                command.add(launcher.classpath());
                command.add(SERVING_MAIN_CLASS);
            } else {
                command.add("-jar");
                command.add(launcher.path().toString());
            }
        }
        command.add(argsFile.toAbsolutePath().normalize().toString());
        return command;
    }

    private static void appendIdleShutdownFlag(
            List<String> command,
            Map<String, Object> runtimeOptions) {
        if (runtimeOptions == null) {
            return;
        }
        long idleMs = longOption(runtimeOptions, "idleShutdownMs", 0L);
        if (idleMs > 0) {
            command.add("-D" + IDLE_SHUTDOWN_MS_PROPERTY + "=" + idleMs);
        }
    }

    private static File nullDevice() {
        return new File(OSResolver.isWindows() ? "NUL" : "/dev/null");
    }

    private static final java.util.Set<String> MANAGED_DIAGNOSTIC_PROPERTIES = java.util.Set.of(
            LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_PROP,
            LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_LEVEL_PROP,
            LocalModelDiagnosticsConfig.OP_TIMING_PROP,
            LocalModelDiagnosticsConfig.JAVACPP_DEBUG_PROP,
            LocalModelDiagnosticsConfig.SERVING_LOG_LEVEL_PROP);

    static void appendForwardedNd4jProperties(
            List<String> command,
            Map<String, Object> runtimeOptions) {
        String configJson = managedNd4jConfigJson(runtimeOptions);
        boolean managedDiagnosticsPresent = configJson != null && !configJson.isBlank();
        Properties sysProps = System.getProperties();
        for (String prefix : FORWARDED_PROPERTY_PREFIXES) {
            for (String key : sysProps.stringPropertyNames()) {
                if (!key.startsWith(prefix)) continue;
                if ("org.bytedeco.javacpp.pathsFirst".equals(key)
                        || "org.bytedeco.javacpp.nopointergc".equals(key)) {
                    continue;
                }
                // Managed diagnostics config is authoritative for diagnostic flags: when present,
                // do not leak stale parent-JVM diagnostic system properties into the serving child.
                if (managedDiagnosticsPresent && MANAGED_DIAGNOSTIC_PROPERTIES.contains(key)) {
                    continue;
                }
                String value = sysProps.getProperty(key);
                if (value != null && !value.isBlank()) {
                    command.add("-D" + key + "=" + value);
                }
            }
        }
    }

    static void appendManagedDiagnosticsJvmFlags(
            List<String> command,
            Map<String, Object> runtimeOptions) {
        String configJson = managedNd4jConfigJson(runtimeOptions);
        if (configJson == null || configJson.isBlank()) {
            return;
        }
        try {
            JsonNode parsed = MAPPER.readTree(configJson);
            LocalModelDiagnosticsConfig diag = LocalModelDiagnosticsConfig.fromJsonNode(parsed);
            for (Map.Entry<String, String> entry : diag.toJvmProperties().entrySet()) {
                command.add("-D" + entry.getKey() + "=" + entry.getValue());
            }
        } catch (IOException | RuntimeException ignored) {
            // Invalid config JSON will be reported cleanly by ServingSubprocessMain.
        }
    }

    private static void appendPlacementJvmFlags(
            List<String> command,
            Properties properties,
            Map<String, Object> runtimeOptions) {
        String placement = resolvePlacementSpec(properties, runtimeOptions);
        if (placement == null || placement.isBlank()
                || "inherit".equals(placement) || "auto".equals(placement)) {
            return;
        }
        if ("cpu".equals(placement)) {
            command.add("-Dorg.nd4j.cpu.priority=1000");
            command.add("-Dorg.nd4j.gpu.priority=0");
            command.add("-Dnd4j.multibackend.disabled=true");
            command.add("-Dorg.bytedeco.javacpp.platform.extra.excludes=nd4j-zluda*");
            return;
        }
        if ("gpu".equals(placement)) {
            command.add("-Dorg.nd4j.gpu.priority=1000");
            command.add("-Dorg.nd4j.cpu.priority=0");
            command.add("-Dnd4j.placement.defaultDevice=0");
            return;
        }
        if (placement.startsWith("gpu:")) {
            String[] parts = placement.split(":");
            try {
                int device = Integer.parseInt(parts[1].trim());
                command.add("-Dorg.nd4j.gpu.priority=1000");
                command.add("-Dorg.nd4j.cpu.priority=0");
                command.add("-Dnd4j.placement.defaultDevice=" + device);
                if (parts.length >= 3 && !parts[2].trim().isEmpty()) {
                    long maxBytes = Long.parseLong(parts[2].trim());
                    if (maxBytes > 0) {
                        command.add("-Dnd4j.environment.maxDeviceMemory=" + maxBytes);
                    }
                }
            } catch (NumberFormatException ignored) {
                // Ignore malformed placement strings and let ND4J inherit defaults.
            }
        }
    }

    public static void applyManagedDiagnosticsEnvironment(
            Map<String, String> env,
            Map<String, Object> runtimeOptions) {
        String configJson = managedNd4jConfigJson(runtimeOptions);
        if (configJson == null || configJson.isBlank()) {
            return;
        }
        try {
            JsonNode parsed = MAPPER.readTree(configJson);
            LocalModelDiagnosticsConfig diag = LocalModelDiagnosticsConfig.fromJsonNode(parsed);
            // When managed config explicitly turns diagnostics OFF (e.g. dspDiagnostics: null/""
            // or opTiming: false), strip inherited parent-shell env vars so libnd4j does not keep
            // emitting [DSP_DIAG]. When enabled, respect explicit non-blank caller overrides.
            if (diag.dspDiagnostics().isEmpty()) {
                if (parsed.has("dspDiagnostics")) {
                    env.remove(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_ENV);
                    env.remove(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_LEVEL_ENV);
                }
            } else {
                String existingDsp = env.get(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_ENV);
                if (existingDsp == null || existingDsp.isBlank()) {
                    env.put(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_ENV, diag.dspDiagnostics());
                }
                String existingLevel = env.get(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_LEVEL_ENV);
                if (existingLevel == null || existingLevel.isBlank()) {
                    env.put(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_LEVEL_ENV, diag.dspDiagnosticsLevel());
                }
            }
            if (!diag.opTiming()) {
                if (parsed.has("opTiming")) {
                    env.remove(LocalModelDiagnosticsConfig.OP_TIMING_ENV);
                }
            } else {
                String existingTiming = env.get(LocalModelDiagnosticsConfig.OP_TIMING_ENV);
                if (existingTiming == null || existingTiming.isBlank()) {
                    env.put(LocalModelDiagnosticsConfig.OP_TIMING_ENV, "true");
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Invalid config JSON will be reported cleanly by ServingSubprocessMain.
        }
    }

    private static void propagateBackendEnvironment(
            Map<String, String> env,
            Map<String, Object> runtimeOptions) {
        for (String blocked : BLOCKED_VENDOR_SELECTION_VARS) {
            env.remove(blocked);
        }
        applyManagedDiagnosticsEnvironment(env, runtimeOptions);
        String placement = resolvePlacementSpec(System.getProperties(), runtimeOptions);
        if (placement != null && placement.startsWith("gpu:")) {
            String[] parts = placement.split(":");
            if (parts.length >= 3 && !parts[2].trim().isEmpty()) {
                try {
                    long maxBytes = Long.parseLong(parts[2].trim());
                    if (maxBytes > 0) {
                        env.put("SD_MAX_DEVICE_BYTES", Long.toString(maxBytes));
                    }
                } catch (NumberFormatException ignored) {
                    // Ignore malformed byte cap.
                }
            }
        }
    }

    private static String resolvePlacementSpec(
            Properties properties,
            Map<String, Object> runtimeOptions) {
        String raw = firstNonBlank(
                stringOption(runtimeOptions, "servingPlacement", null),
                stringOption(runtimeOptions, "placement", null),
                property(properties, SERVING_PLACEMENT_PROPERTY));
        return raw == null ? null : raw.trim().toLowerCase(Locale.ROOT);
    }

    static String currentChildClasspath(Properties properties) {
        return firstNonBlank(
                property(properties, SERVING_CLASSPATH_PROPERTY),
                System.getProperty("surefire.test.class.path"),
                System.getProperty("java.class.path", ""));
    }

    static Path findLocalRuntimeJarOnClasspath(String childClasspath) {
        if (childClasspath == null || childClasspath.isBlank()) {
            return null;
        }
        for (String entry : childClasspath.split(Pattern.quote(File.pathSeparator))) {
            if (entry == null || entry.isBlank()) continue;
            Path path = Path.of(entry.trim());
            Path fileName = path.getFileName();
            if (fileName == null) continue;
            String lower = fileName.toString().toLowerCase(Locale.ROOT);
            if (lower.startsWith("kompile-local-runtime") && lower.endsWith(".jar")
                    && Files.isRegularFile(path)) {
                return path.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    static Path findInstalledLocalRuntimeJar(Path installHome) {
        if (installHome == null) {
            return null;
        }
        Path candidate = installHome.toAbsolutePath().normalize()
                .resolve("lib").resolve("kompile-local-runtime.jar");
        return Files.isRegularFile(candidate) ? candidate : null;
    }

    static String buildInstalledLocalRuntimeClasspath(Path installHome, Path localRuntimeJar) {
        Path normalizedRuntime = localRuntimeJar.toAbsolutePath().normalize();
        if (installHome != null) {
            Path cliJar = installHome.toAbsolutePath().normalize()
                    .resolve("lib").resolve("kompile-cli.jar");
            if (Files.isRegularFile(cliJar)) {
                return cliJar + File.pathSeparator + normalizedRuntime;
            }
        }
        return normalizedRuntime.toString();
    }

    private static boolean isClassAvailableOnClasspath(String className) {
        ClassLoader cl = KompileLocalServingBootstrap.class.getClassLoader();
        if (cl == null) return false;
        return cl.getResource(className.replace('.', '/') + ".class") != null;
    }

    private static boolean hasNd4jBackendOnClasspath() {
        ClassLoader cl = KompileLocalServingBootstrap.class.getClassLoader();
        return cl != null && cl.getResource(BACKEND_SERVICE_RESOURCE) != null;
    }

    static Path writeServingArgs(ResolvedModel model, int port) throws IOException {
        return writeServingArgs(model, port, Map.of());
    }

    static Path writeServingArgs(
            ResolvedModel model,
            int port,
            Map<String, Object> runtimeOptions) throws IOException {
        Map<String, Object> options = runtimeOptions == null ? Map.of() : runtimeOptions;
        ObjectNode root = MAPPER.createObjectNode();
        root.put("port", port);
        root.put("host", stringOption(options, "host", HOST));
        root.putNull("stagingUrl");
        root.put("modelId", model.modelId());
        root.put("modelPath", model.modelPath().toAbsolutePath().normalize().toString());
        if (model.tokenizerPath() == null) {
            root.putNull("tokenizerPath");
        } else {
            root.put("tokenizerPath",
                    model.tokenizerPath().toAbsolutePath().normalize().toString());
        }
        root.putNull("nd4jConfigJson");
        root.put("memoryThresholdPercent",
                integerOption(options, "memoryThresholdPercent", 85));
        root.put("memoryCriticalPercent",
                integerOption(options, "memoryCriticalPercent", 90));
        root.put("memoryKillThresholdPercent",
                integerOption(options, "memoryKillThresholdPercent", 95));
        root.put("memoryCheckIntervalMs",
                longOption(options, "memoryCheckIntervalMs", 5000L));
        root.put("gpuMemoryThresholdPercent",
                integerOption(options, "gpuMemoryThresholdPercent", 85));
        root.put("gpuMemoryCriticalPercent",
                integerOption(options, "gpuMemoryCriticalPercent", 90));
        root.put("gpuMemoryKillThresholdPercent",
                integerOption(options, "gpuMemoryKillThresholdPercent", 95));
        root.put("gpuSoftLimitPercent",
                integerOption(options, "gpuSoftLimitPercent", 80));
        root.put("offHeapThresholdPercent",
                integerOption(options, "offHeapThresholdPercent", 85));
        root.put("offHeapCriticalPercent",
                integerOption(options, "offHeapCriticalPercent", 90));
        root.put("offHeapKillThresholdPercent",
                integerOption(options, "offHeapKillThresholdPercent", 95));
        root.put("maxNewTokens", integerOption(options, "maxNewTokens", 8192));
        putOptionalDouble(root, options, "temperature");
        putOptionalInteger(root, options, "topK");
        putOptionalBoolean(root, options, "dspEnabled");
        putOptionalBoolean(root, options, "optimizerEnabled");
        putOptionalBoolean(root, options, "optimizerFp16");
        // Model/runtime knobs the serving child supports but never exposed on the local
        // path (the staging execution service has always had these). Null = model-owned
        // defaults; an explicit value overrides.
        putOptionalString(root, options, "chatTemplate");
        putOptionalString(root, options, "kvCacheType");
        putOptionalInteger(root, options, "maxKvCacheLength");
        putOptionalInteger(root, options, "maxPrefillLength");
        putOptionalInteger(root, options, "prefillChunkSize");
        putOptionalBoolean(root, options, "autoSizeRuntimeEnvelope");
        putOptionalBoolean(root, options, "continuationEnabled");
        putOptionalInteger(root, options, "continuationChunkTokens");
        putOptionalBoolean(root, options, "prefixCacheEnabled");
        putOptionalLong(root, options, "prefixCacheMaxBytes");
        putOptionalInteger(root, options, "prefixCacheBlockSize");
        putOptionalInteger(root, options, "maxStreams");
        putOptionalInteger(root, options, "pagedKvBlockSize");
        putOptionalBoolean(root, options, "failClosedMemoryAdmission");
        putOptionalInteger(root, options, "decodePipelineDepth");
        putOptionalBoolean(root, options, "pagedKvAttention");
        putOptionalInteger(root, options, "maxQueueDepth");
        putOptionalBoolean(root, options, "enableNgramSpeculation");
        putOptionalBoolean(root, options, "enableKvPreemption");
        putOptionalBoolean(root, options, "enableKvHostSwap");
        putOptionalBoolean(root, options, "enablePersistentPrefixCache");
        putOptionalString(root, options, "kvCacheQuantFormat");
        putOptionalString(root, options, "activeKvQuantFormat");
        putOptionalBoolean(root, options, "enableAsyncDetokenization");
        putOptionalBoolean(root, options, "enableRuntimeLoraHooks");
        putOptionalString(root, options, "speculativeDrafter");
        putOptionalInteger(root, options, "maxSpeculativeTokens");
        putOptionalString(root, options, "draftModelPath");
        putOptionalString(root, options, "mtpHeadPath");
        putOptionalString(root, options, "decodeStrategy");
        JsonNode deviceLimits = MAPPER.valueToTree(options.get("deviceMemoryLimitsBytes"));
        if (!deviceLimits.isNull()) {
            if (!deviceLimits.isArray() || deviceLimits.isEmpty()) {
                throw new IllegalArgumentException("deviceMemoryLimitsBytes must be a nonempty array");
            }
            for (JsonNode limit : deviceLimits) {
                if (!limit.isIntegralNumber() || !limit.canConvertToLong() || limit.longValue() <= 0) {
                    throw new IllegalArgumentException("deviceMemoryLimitsBytes must contain positive 64-bit integers");
                }
            }
        }
        root.set("deviceMemoryLimitsBytes", deviceLimits);
        // Managed ND4J environment config (thread counts, DSP capture-OOM retries,
        // memory ceilings) — previously hardcoded null on this path, so the managed
        // config file never reached the serving child.
        root.put("nd4jConfigJson", managedNd4jConfigJson(options));

        Path argsFile = SessionTmpPaths.createTempFile("kompile-chat-serving-", ".json");
        MAPPER.writeValue(argsFile.toFile(), root);
        return argsFile;
    }

    /**
     * Load the managed {@code nd4j-environment-config.json} (merging global/dist config with
     * project-level {@code config/nd4j-environment-config.json} where project keys win per-key)
     * and return it as a JSON string for the serving child.
     * An explicit {@code nd4jConfigJson} runtime option wins. Returns null when no
     * config file exists — the child then uses its own defaults.
     */
    static String managedNd4jConfigJson(Map<String, Object> options) {
        String explicit = stringOption(options, "nd4jConfigJson", null);
        if (explicit != null) {
            return explicit;
        }
        String configJson = System.getProperty("kompile.nd4j.config.json");
        if (configJson != null && !configJson.isBlank()) {
            return configJson;
        }
        List<Path> orderedLowestToHighest = new ArrayList<>();
        Path userGlobal = Path.of(System.getProperty("user.home"), ".kompile",
                "config", "nd4j-environment-config.json").toAbsolutePath().normalize();
        orderedLowestToHighest.add(userGlobal);
        Path distConfig = kompileHomeConfig().resolve("nd4j-environment-config.json")
                .toAbsolutePath().normalize();
        if (!distConfig.equals(userGlobal)) {
            orderedLowestToHighest.add(distConfig);
        }
        Path projectDir = resolveProjectConfigDirectory(options);
        if (projectDir != null) {
            Path projectConfig = projectDir.resolve("nd4j-environment-config.json")
                    .toAbsolutePath().normalize();
            if (!orderedLowestToHighest.contains(projectConfig)) {
                orderedLowestToHighest.add(projectConfig);
            }
        }

        ObjectNode merged = null;
        String rawFallback = null;
        for (Path candidate : orderedLowestToHighest) {
            try {
                if (!Files.isRegularFile(candidate) || Files.size(candidate) <= 0) {
                    continue;
                }
                String raw = Files.readString(candidate);
                JsonNode parsed = MAPPER.readTree(raw);
                if (parsed != null && parsed.isObject()) {
                    if (merged == null) {
                        merged = MAPPER.createObjectNode();
                    }
                    ObjectNode target = merged;
                    parsed.fields().forEachRemaining(entry -> target.set(entry.getKey(), entry.getValue()));
                } else {
                    rawFallback = raw;
                }
            } catch (IOException ignored) {
                // Invalid or unreadable candidate; fall through to other layers.
            }
        }
        if (merged != null) {
            try {
                return MAPPER.writeValueAsString(merged);
            } catch (IOException ignored) {
                // Fall through to rawFallback.
            }
        }
        return rawFallback;
    }

    private static Path resolveProjectConfigDirectory(Map<String, Object> options) {
        String explicitProjectRoot = stringOption(options, "projectRoot", null);
        if (explicitProjectRoot != null && !explicitProjectRoot.isBlank()) {
            return Path.of(explicitProjectRoot).resolve("config");
        }
        try {
            File projectDir = KompileHome.resolvedProjectDirectory();
            if (projectDir != null) {
                return projectDir.toPath().resolve("config");
            }
        } catch (RuntimeException ignored) {
            // No active project directory.
        }
        return null;
    }

    private static Path kompileHomeConfig() {
        String distHome = System.getProperty("kompile.dist.home");
        Path root = distHome != null && !distHome.isBlank()
                ? Path.of(distHome) : Path.of(System.getProperty("user.home"), ".kompile");
        return root.resolve("config");
    }

    private static void putOptionalString(
            ObjectNode root, Map<String, Object> options, String key) {
        String value = stringOption(options, key, null);
        if (value == null) {
            root.putNull(key);
        } else {
            root.put(key, value);
        }
    }

    private static int integerOption(
            Map<String, Object> options, String key, int defaultValue) {
        Number value = numericOption(options, key);
        return value == null ? defaultValue : value.intValue();
    }

    private static long longOption(
            Map<String, Object> options, String key, long defaultValue) {
        Number value = numericOption(options, key);
        return value == null ? defaultValue : value.longValue();
    }

    private static Number numericOption(Map<String, Object> options, String key) {
        Object value = options.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number;
        }
        throw new IllegalArgumentException(
                "Local serving runtime option '" + key + "' must be numeric");
    }

    private static String stringOption(
            Map<String, Object> options, String key, String defaultValue) {
        Object value = options.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            return defaultValue;
        }
        return String.valueOf(value).trim();
    }

    private static void putOptionalDouble(
            ObjectNode root, Map<String, Object> options, String key) {
        Number value = numericOption(options, key);
        if (value == null) {
            root.putNull(key);
        } else {
            root.put(key, value.doubleValue());
        }
    }

    private static void putOptionalInteger(
            ObjectNode root, Map<String, Object> options, String key) {
        Number value = numericOption(options, key);
        if (value == null) {
            root.putNull(key);
        } else {
            root.put(key, value.intValue());
        }
    }

    private static void putOptionalLong(
            ObjectNode root, Map<String, Object> options, String key) {
        Number value = numericOption(options, key);
        if (value == null) {
            root.putNull(key);
        } else {
            root.put(key, value.longValue());
        }
    }

    private static void putOptionalBoolean(
            ObjectNode root, Map<String, Object> options, String key) {
        Object value = options.get(key);
        if (value == null) {
            root.putNull(key);
        } else if (value instanceof Boolean bool) {
            root.put(key, bool);
        } else {
            throw new IllegalArgumentException(
                    "Local serving runtime option '" + key + "' must be boolean");
        }
    }

    static void waitForReady(
            Process process,
            URI baseUrl,
            String requestedModelId,
            int timeoutSeconds,
            List<String> outputTail) throws IOException, InterruptedException {
        waitForReady(process, baseUrl, requestedModelId, timeoutSeconds, outputTail, null);
    }

    static void waitForReady(
            Process process,
            URI baseUrl,
            String requestedModelId,
            int timeoutSeconds,
            List<String> outputTail,
            Consumer<StartupProgress> progress) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        long waitStartedMs = System.currentTimeMillis();
        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(Math.max(1, timeoutSeconds));
        IOException lastError = null;
        String lastReportedDetail = "Initializing local inference runtime...";
        long lastEmitMs = waitStartedMs;
        emitProgress(progress, "loading_model",
                "Loading " + requestedModelId + " from disk...",
                requestedModelId,
                lastReportedDetail,
                0L);

        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new IOException(
                        "Kompile serving subprocess exited with " + process.exitValue()
                                + formatOutputTail(outputTail));
            }
            long elapsedMs = System.currentTimeMillis() - waitStartedMs;
            try {
                HttpRequest request = HttpRequest.newBuilder(
                                baseUrl.resolve("/api/llm/status"))
                        .timeout(Duration.ofSeconds(2))
                        .GET()
                        .build();
                HttpResponse<String> response =
                        client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    JsonNode status = MAPPER.readTree(response.body());
                    boolean loaded = status.path("loaded").asBoolean(false);
                    String modelId = status.path("modelId").asText(null);
                    if (loaded && requestedModelId.equals(modelId)) {
                        emitProgress(progress, "ready",
                                "Model " + requestedModelId + " loaded",
                                requestedModelId,
                                null,
                                elapsedMs);
                        return;
                    }
                    if (loaded) {
                        throw new IOException(
                                "Kompile serving subprocess loaded '" + modelId
                                        + "' instead of '" + requestedModelId + "'");
                    }
                    String preloadError = status.path("preloadError").asText("");
                    if (!preloadError.isBlank()) {
                        throw new IOException(
                                "Kompile serving subprocess failed to load '" + requestedModelId
                                        + "': " + preloadError);
                    }
                    String detail = formatLoadingDetail(status);
                    String dspPhase = status.path("dspPlanPhase").asText("").trim();
                    boolean compiling = "SHAPES_FROZEN".equalsIgnoreCase(dspPhase)
                            || "SLOT_BY_SLOT".equalsIgnoreCase(dspPhase);
                    String phase = compiling ? "compiling" : "loading_model";
                    String headline = compiling
                            ? "Compiling inference plan for " + requestedModelId + "..."
                            : "Loading " + requestedModelId + " from disk...";
                    long serverElapsed = status.path("loadElapsedMs").asLong(-1L);
                    long displayElapsed = serverElapsed >= 0 ? serverElapsed : elapsedMs;
                    long now = System.currentTimeMillis();
                    if (!detail.equals(lastReportedDetail) || now - lastEmitMs >= 1_500L) {
                        lastReportedDetail = detail;
                        lastEmitMs = now;
                        emitProgress(progress, phase,
                                headline,
                                requestedModelId,
                                detail,
                                displayElapsed);
                    }
                }
            } catch (IOException e) {
                lastError = e;
                long now = System.currentTimeMillis();
                if (now - lastEmitMs >= 1_500L) {
                    lastEmitMs = now;
                    emitProgress(progress, "loading_model",
                            "Loading " + requestedModelId + " from disk...",
                            requestedModelId,
                            lastReportedDetail,
                            elapsedMs);
                }
            }
            Thread.sleep(250);
        }

        String detail = lastError == null ? "" : ": " + lastError.getMessage();
        throw new IOException(
                "Timed out after " + timeoutSeconds
                        + "s waiting for Kompile's serving subprocess" + detail
                        + formatOutputTail(outputTail));
    }

    static String formatLoadingDetail(JsonNode status) {
        if (status == null || !status.isObject()) {
            return "Loading model weights from disk";
        }
        String loadingPhase = status.path("loadingPhase").asText("").trim();
        String dspPhase = status.path("dspPlanPhase").asText("").trim();
        if (!loadingPhase.isBlank() && !dspPhase.isBlank()) {
            return loadingPhase + " (DSP: " + dspPhase + ")";
        }
        if (!loadingPhase.isBlank()) {
            return loadingPhase;
        }
        if (!dspPhase.isBlank()) {
            return "Compiling inference plan (DSP: " + dspPhase + ")";
        }
        return "Loading model weights from disk";
    }

    private static Thread drainOutput(
            Process process,
            List<String> outputTail,
            SubprocessLogWriter logWriter) {
        Thread reader = new Thread(() -> {
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) {
                    synchronized (outputTail) {
                        outputTail.add(line);
                        if (outputTail.size() > OUTPUT_TAIL_LIMIT) {
                            outputTail.remove(0);
                        }
                    }
                    if (logWriter != null) {
                        try {
                            logWriter.writeLine(AgentLogRecord.Stream.STDOUT, line);
                        } catch (IOException ignored) {
                            // Continue draining so a logging failure cannot block the child.
                        }
                    }
                }
            } catch (IOException ignored) {
                // Closing the child closes its output stream.
            }
        }, "kompile-chat-serving-output");
        reader.setDaemon(true);
        reader.start();
        return reader;
    }

    private static void endLog(
            SubprocessLogWriter writer,
            Process process,
            String state,
            String error) {
        if (writer == null) return;
        try {
            Integer exitCode = process != null && !process.isAlive()
                    ? process.exitValue() : null;
            writer.writeEnd(new SubprocessLogWriter.SubprocessRunResult(
                    state, exitCode, error, false, false));
        } catch (Exception ignored) {
            // Preserve every line that was written successfully.
        } finally {
            writer.close();
        }
    }

    private static String formatOutputTail(List<String> outputTail) {
        synchronized (outputTail) {
            if (outputTail.isEmpty()) return "";
            return "\nServing subprocess output:\n" + String.join("\n", outputTail);
        }
    }

    private static void stopProcess(Process process) {
        if (process == null || !process.isAlive()) return;
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Best effort cleanup for a failed startup.
        }
    }

    private static int resolvePort(
            Properties properties, Map<String, Object> runtimeOptions) throws IOException {
        Number requested = numericOption(
                runtimeOptions == null ? Map.of() : runtimeOptions, "port");
        if (requested != null) {
            int port = requested.intValue();
            if (port < 1 || port > 65535) {
                throw new IOException("Local serving runtime option 'port' must be from 1 to 65535");
            }
            return port;
        }

        String configured = property(properties, PORT_PROPERTY);
        if (configured != null && !configured.isBlank()) {
            try {
                int port = Integer.parseInt(configured.trim());
                if (port < 1 || port > 65535) throw new NumberFormatException();
                return port;
            } catch (NumberFormatException e) {
                throw new IOException(PORT_PROPERTY + " must be a port from 1 to 65535");
            }
        }
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    private static Path findServingJar(Path directory) throws IOException {
        if (directory == null || !Files.isDirectory(directory)) return null;
        try (var files = Files.list(directory)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
                        return (name.startsWith("kompile-app-subprocess-serving-")
                                || name.startsWith("kompile-model-serving-"))
                                && name.endsWith(".jar");
                    })
                    .sorted(Comparator.comparingLong(KompileLocalServingBootstrap::sizeOrZero)
                            .reversed())
                    .map(path -> path.toAbsolutePath().normalize())
                    .findFirst().orElse(null);
        }
    }

    private static long sizeOrZero(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0L;
        }
    }

    private static Path findDevelopmentExecJar() {
        Path cursor = Path.of(System.getProperty("user.dir", "."))
                .toAbsolutePath().normalize();
        for (int i = 0; i < 7 && cursor != null; i++, cursor = cursor.getParent()) {
            Path target = cursor.resolve("kompile-app")
                    .resolve("kompile-app-parent")
                    .resolve("kompile-app-subprocess")
                    .resolve("kompile-app-subprocess-serving")
                    .resolve("target");
            if (!Files.isDirectory(target)) continue;
            try (var files = Files.list(target)) {
                Path match = files.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().endsWith("-exec.jar"))
                        .sorted(Comparator.comparingLong(KompileLocalServingBootstrap::sizeOrZero)
                                .reversed())
                        .findFirst().orElse(null);
                if (match != null) return match.toAbsolutePath().normalize();
            } catch (IOException ignored) {
                // Continue walking toward the workspace root.
            }
        }
        return null;
    }

    public static ResolvedModel resolveModel(String selection,
                                      Path installHome,
                                      Path kompileHome,
                                      Map<String, String> environment)
            throws IOException {
        return resolveModel(selection, installHome, kompileHome, environment, null);
    }

    static ResolvedModel resolveModel(String selection,
                                      Path installHome,
                                      Path kompileHome,
                                      Map<String, String> environment,
                                      Consumer<StartupProgress> progress)
            throws IOException {
        boolean explicitSelection = selection != null && !selection.isBlank();
        String requested = explicitSelection ? selection.trim() : null;
        if (requested == null) {
            Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
            requested = new LocalModelBootstrapService(
                    kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath(),
                    installHome != null ? installHome : KompileHome.installDirectory().toPath())
                    .resolveActiveSlot(cwd, "chatLlm", "llm")
                    .map(LocalModelBootstrapService.ResolvedSlot::selectedRef)
                    .orElse(null);
        }
        boolean spinIsolated = environment != null
                && "true".equalsIgnoreCase(environment.get("KOMPILE_SPIN_ISOLATED"));
        if (requested != null) {
            Path requestedPath = expandPath(requested);
            // HuggingFace repo ids (owner/model) contain a separator but are never
            // filesystem paths; they download into the shared cache on first use.
            // An existing local path always wins, so a repo named like a relative
            // directory still resolves from disk.
            if (!spinIsolated && looksLikePath(requested) && !Files.exists(requestedPath)
                    && KompileLocalModels.isHuggingFaceRepoId(requested)) {
                return resolveHuggingFaceModel(
                        requested, installHome, kompileHome, environment, progress);
            }
            if (looksLikePath(requested)) {
                if (!Files.exists(requestedPath)) {
                    throw new IOException("Configured Kompile local model does not exist: "
                            + requestedPath);
                }
                return resolveLocalModel(
                        requestedPath, requested, installHome, kompileHome, environment);
            }
        }

        // When a model id is explicitly selected, a project-registered model wins over the
        // default MODEL_ENV override so curated project inventories remain authoritative.
        if (explicitSelection && requested != null) {
            Path projectArtifact = LocalProjectModelBootstrap.projectModelArtifact(requested);
            if (projectArtifact != null) {
                return resolveLocalModel(
                        projectArtifact, requested, installHome, kompileHome, environment);
            }
        }

        String environmentModel = environment == null ? null : environment.get(MODEL_ENV);
        if (environmentModel != null && !environmentModel.isBlank()) {
            Path path = expandPath(environmentModel);
            if (!Files.exists(path)) {
                throw new IOException(MODEL_ENV + " does not exist: " + path);
            }
            String envId = requested != null ? requested : modelUnitId(path);
            return resolveLocalModel(
                    path, envId, installHome, kompileHome, environment);
        }

        // A configured project-registered chat model wins over the loose filesystem
        // scan: the project registry is the deliberate selection, and its staged
        // artifact and tokenizer were validated by model_runtime acquisition.
        if (!explicitSelection && requested != null) {
            Path projectArtifact = LocalProjectModelBootstrap.projectModelArtifact(requested);
            if (projectArtifact != null) {
                return resolveLocalModel(
                        projectArtifact, requested, installHome, kompileHome, environment);
            }
        }

        // HuggingFace repo ids (owner/model) are downloaded once into the shared
        // pipeline cache and then resolved from it. Project artifacts and local
        // paths above always win, keeping a deliberate on-disk selection sticky.
        if (!spinIsolated && requested != null && KompileLocalModels.isHuggingFaceRepoId(requested)) {
            return resolveHuggingFaceModel(
                    requested, installHome, kompileHome, environment, progress);
        }

        Set<Path> roots = spinIsolated
                ? spinIsolatedModelRoots(installHome)
                : installedModelRoots(installHome, kompileHome);
        if (!spinIsolated) {
            roots.add(Path.of(System.getProperty("user.home", "."))
                    .resolve(".cache").resolve("kompile").resolve("models").resolve("pipelines"));
        }

        String normalizedRequest = requested == null ? "" : normalizeName(requested);
        List<Path> matches = new ArrayList<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) continue;
            try (var files = Files.walk(root, 3)) {
                files.filter(path -> Files.isRegularFile(path)
                                ? isSupportedModelFile(path)
                                : isModelDirectory(path))
                        .filter(path -> normalizedRequest.isEmpty() || matchesModel(
                                normalizeName(path.getFileName().toString()),
                                normalizedRequest))
                        .forEach(matches::add);
            }
        }
        // The id the picker listed names its model exactly; the fuzzy match only
        // decides between models nobody named outright.
        matches.sort(Comparator.comparing((Path path) ->
                        !normalizedRequest.isEmpty()
                                && !normalizeName(modelUnitId(path)).equals(normalizedRequest))
                .thenComparingInt(KompileLocalServingBootstrap::modelPriority)
                .thenComparing(path -> path.getFileName().toString()));

        if (matches.isEmpty()) {
            String message = requested == null
                    ? "No local Kompile chat model is selected or installed. Download one with "
                      + "'kompile local-models download <owner/model>', select a chatLlm slot, "
                      + "put a .gguf or .sdz model under ~/.kompile/models, or set " + MODEL_ENV + "."
                    : "No installed Kompile chat model matches '" + requested
                      + "'. Put a .gguf or .sdz model (or a vision-language package directory) "
                      + "under ~/.kompile/models, register one "
                      + "in the current project (model_runtime), set " + MODEL_ENV + ", "
                      + "or pass a HuggingFace owner/model id.";
            throw new IOException(message);
        }
        Path chosen = matches.get(0);
        return resolveLocalModel(
                chosen, requested != null ? requested : modelUnitId(chosen),
                installHome, kompileHome, environment);
    }

    /** Spin-isolated roots stay inside the bundled runtime and never scan host-global caches. */
    static Set<Path> spinIsolatedModelRoots(Path installHome) {
        Set<Path> roots = new LinkedHashSet<>();
        if (installHome != null) {
            roots.add(installHome.resolve("models").resolve("chat"));
            roots.add(installHome.resolve("sdx-sdk").resolve("models"));
        }
        return roots;
    }

    /** Installed-model directories {@link #resolveModel} scans, in search order. */
    static Set<Path> installedModelRoots(Path installHome, Path kompileHome) {
        Set<Path> roots = new LinkedHashSet<>();
        if (installHome != null) {
            roots.add(installHome.resolve("models").resolve("chat"));
            roots.add(installHome.resolve("sdx-sdk").resolve("models"));
        }
        if (kompileHome != null) {
            roots.add(kompileHome.resolve("models").resolve("chat"));
        }
        roots.add((kompileHome != null ? kompileHome
                : Path.of(System.getProperty("user.home", ".")).resolve(".kompile"))
                .resolve("models"));
        roots.add(Path.of(System.getProperty("user.home", "."))
                .resolve(".cache").resolve("dl4j-llm-models"));
        return roots;
    }

    /**
     * Every installed model {@link #resolveModel} serves, as the id that selects it, for the
     * same install and user homes {@link #ensureReady} resolves against. {@code excluded} (the
     * HuggingFace cache, which pickers list by repo id) is skipped.
     */
    public static List<String> installedModelIds(Path excluded) {
        return installedModelIds(resolveInstallHome(componentDirectory()),
                KompileHome.homeDirectory().toPath(), excluded, System.getenv());
    }

    /**
     * A vision-language package or a directory carrying its own tokenizer is one model named by
     * its directory — its component, alternate-precision and scratch files are not models of
     * their own. A loose {@code .gguf}/{@code .sdz} is a model named by its file stem, listed
     * only when a tokenizer resolves for it, because serving refuses it otherwise. Hidden
     * directories (staging, caches) never hold a selectable model.
     */
    static List<String> installedModelIds(
            Path installHome, Path kompileHome, Path excluded, Map<String, String> environment) {
        return List.copyOf(installedModels(installHome, kompileHome, excluded, environment).keySet());
    }

    /**
     * The installed model directory or file the pickers list as {@code modelId} (an id from
     * {@link #installedModelIds(Path)}), or {@code null}. A pure filesystem lookup: it never
     * downloads, stages or starts anything.
     */
    public static Path installedModelPath(String modelId) {
        if (modelId == null || modelId.isBlank()) return null;
        return installedModels(resolveInstallHome(componentDirectory()),
                KompileHome.homeDirectory().toPath(), null, System.getenv()).get(modelId.trim());
    }

    /** {@link #installedModelIds} with each id's directory or model file, in listing order. */
    static Map<String, Path> installedModels(
            Path installHome, Path kompileHome, Path excluded, Map<String, String> environment) {
        Path skip = excluded == null ? null : excluded.toAbsolutePath().normalize();
        Map<String, Path> ids = new LinkedHashMap<>();
        for (Path root : installedModelRoots(installHome, kompileHome)) {
            if (!Files.isDirectory(root)) continue;
            List<Path> paths;
            try (var walk = Files.walk(root, 3)) {
                paths = walk.filter(path -> !path.equals(root))
                        .filter(path -> skip == null
                                || !path.toAbsolutePath().normalize().startsWith(skip))
                        .filter(path -> !isHiddenBelow(root, path))
                        .sorted()
                        .toList();
            } catch (IOException unreadable) {
                continue;
            }
            List<Path> modelDirectories = new ArrayList<>();
            for (Path path : paths) {
                if (modelDirectories.stream().anyMatch(path::startsWith)) continue;
                if (Files.isDirectory(path)) {
                    if (isModelDirectory(path)) {
                        modelDirectories.add(path);
                        ids.putIfAbsent(modelUnitId(path), path);
                    }
                } else if (isSupportedModelFile(path)
                        && hasTokenizer(path, installHome, kompileHome, environment)) {
                    ids.putIfAbsent(modelUnitId(path), path);
                }
            }
        }
        return ids;
    }

    /** A vision-language package, or a directory holding a runnable model and its tokenizer. */
    static boolean isModelDirectory(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) return false;
        if (LocalModelCatalog.isAdapterOnlyDirectory(directory)) return false;
        if (VisionLanguagePackageLayout.isPackageDirectory(directory)) return true;
        if (!Files.isRegularFile(directory.resolve(VisionLanguagePackageLayout.TOKENIZER))) {
            return false;
        }
        try (var files = Files.list(directory)) {
            return files.anyMatch(path -> Files.isRegularFile(path) && isSupportedModelFile(path));
        } catch (IOException unreadable) {
            return false;
        }
    }

    /** The id selecting a model unit: a directory's name, or a model file's stem. */
    private static String modelUnitId(Path path) {
        String name = path.getFileName().toString();
        if (Files.isDirectory(path)) return name;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String extension : List.of(".gguf", ".sdz", ".fb")) {
            if (lower.endsWith(extension)) {
                return name.substring(0, name.length() - extension.length());
            }
        }
        return name;
    }

    private static boolean isHiddenBelow(Path root, Path path) {
        for (Path segment : root.relativize(path)) {
            if (segment.toString().startsWith(".")) return true;
        }
        return false;
    }

    private static boolean hasTokenizer(Path model, Path installHome, Path kompileHome,
                                        Map<String, String> environment) {
        try {
            return resolveTokenizer(model, modelUnitId(model),
                    installHome, kompileHome, environment) != null;
        } catch (IOException misconfigured) {
            return false;
        }
    }

    /**
     * Resolve a HuggingFace {@code owner/model} selection through the shared
     * pipeline cache, downloading the repository on first use. The preferred
     * model file inside the downloaded directory follows the same GGUF/SDZ
     * priority rules as installed models.
     */
    private static ResolvedModel resolveHuggingFaceModel(
            String repository,
            Path installHome,
            Path kompileHome,
            Map<String, String> environment,
            Consumer<StartupProgress> progress) throws IOException {
        return resolveHuggingFaceModel(
                repository, installHome, kompileHome, environment, modelManagerSupplier.get(), progress);
    }

    /** Overload injecting the model manager so tests can pin a temp cache root. */
    static ResolvedModel resolveHuggingFaceModel(
            String repository,
            Path installHome,
            Path kompileHome,
            Map<String, String> environment,
            KompileModelManager manager) throws IOException {
        return resolveHuggingFaceModel(repository, installHome, kompileHome, environment, manager, null);
    }

    static ResolvedModel resolveHuggingFaceModel(
            String repository,
            Path installHome,
            Path kompileHome,
            Map<String, String> environment,
            KompileModelManager manager,
            Consumer<StartupProgress> progress) throws IOException {
        String effectiveToken = KompileLocalModels.resolveHuggingFaceToken(null, environment);
        if (!manager.isPipelineModelCached(repository)) {
            long downloadStart = System.currentTimeMillis();
            System.err.println("  Downloading " + repository + " from HuggingFace…");
            emitProgress(progress, "downloading",
                    "Downloading " + repository + " from HuggingFace...",
                    repository, "Inspecting repository files...", 0L, 0L, -1L, 0, 0);
            try {
                manager.downloadPipelineModel(repository, null, effectiveToken,
                        message -> System.err.println("  " + message),
                        dl -> {
                            if (dl == null) return;
                            long elapsed = Math.max(0L, System.currentTimeMillis() - downloadStart);
                            String headline = formatDownloadHeadline(repository, dl);
                            String detail = formatDownloadDetail(dl);
                            long reportedDownloaded = dl.bytesDownloaded();
                            long reportedTotal = dl.totalBytes();
                            if ((reportedTotal <= 0L || reportedDownloaded > reportedTotal)
                                    && dl.totalFiles() <= 1
                                    && dl.fileTotalBytes() > 0L
                                    && dl.fileBytesDownloaded() >= 0L
                                    && dl.fileBytesDownloaded() <= dl.fileTotalBytes()) {
                                reportedDownloaded = dl.fileBytesDownloaded();
                                reportedTotal = dl.fileTotalBytes();
                            }
                            emitProgress(progress, "downloading", headline, repository, detail, elapsed,
                                    reportedDownloaded, reportedTotal, dl.fileIndex(), dl.totalFiles());
                        });
            } catch (NoSuchMethodError | NoClassDefFoundError legacyRuntime) {
                // Installed local-runtime extension predates the 5-arg DownloadProgress overload.
                manager.downloadPipelineModel(repository, null, effectiveToken, message -> {
                    System.err.println("  " + message);
                    long elapsed = Math.max(0L, System.currentTimeMillis() - downloadStart);
                    emitProgress(progress, "downloading",
                            "Downloading " + repository + " from HuggingFace...",
                            repository, message, elapsed, 0L, -1L, 0, 0);
                });
            }
        }
        Path directory = manager.getPipelineModelDirectory(repository);
        ResolvedModel resolved = resolveLocalModel(
                directory, repository, installHome, kompileHome, environment);
        System.err.println("  Using HuggingFace model: " + resolved.modelPath());
        return resolved;
    }

    private static String formatDownloadHeadline(String repository, KompileModelManager.DownloadProgress dl) {
        long downloaded = dl.bytesDownloaded();
        long total = dl.totalBytes();
        String shardSuffix = (dl.totalFiles() > 1 && dl.fileIndex() > 0)
                ? " · file " + dl.fileIndex() + "/" + dl.totalFiles()
                : "";
        if (total > 0L && downloaded >= 0L && downloaded <= total) {
            int maxPct = (dl.totalFiles() > 1 && dl.fileIndex() > 0 && dl.fileIndex() < dl.totalFiles()) ? 99 : 100;
            int pct = (int) Math.min(maxPct, Math.round(100.0 * downloaded / total));
            return "Downloading " + repository + " (" + pct + "% — "
                    + formatByteCount(downloaded) + " / " + formatByteCount(total) + shardSuffix + ")";
        }
        if (dl.totalFiles() <= 1 && dl.fileTotalBytes() > 0L
                && dl.fileBytesDownloaded() >= 0L && dl.fileBytesDownloaded() <= dl.fileTotalBytes()) {
            int pct = (int) Math.min(100, Math.round(100.0 * dl.fileBytesDownloaded() / dl.fileTotalBytes()));
            return "Downloading " + repository + " (" + pct + "% — "
                    + formatByteCount(dl.fileBytesDownloaded()) + " / " + formatByteCount(dl.fileTotalBytes()) + ")";
        }
        if (downloaded > 0L) {
            return "Downloading " + repository + " (" + formatByteCount(downloaded) + " downloaded" + shardSuffix + ")";
        }
        return "Downloading " + repository + " from HuggingFace...";
    }

    private static String formatDownloadDetail(KompileModelManager.DownloadProgress dl) {
        String file = dl.fileName();
        if (file == null || file.isBlank()) {
            return dl.message();
        }
        StringBuilder sb = new StringBuilder();
        if (dl.totalFiles() > 1 && dl.fileIndex() > 0) {
            sb.append("File ").append(dl.fileIndex()).append('/').append(dl.totalFiles()).append(": ");
        }
        sb.append(file);
        if (dl.fileTotalBytes() > 0L && dl.fileBytesDownloaded() >= 0L) {
            sb.append(" (").append(formatByteCount(dl.fileBytesDownloaded()))
                    .append(" / ").append(formatByteCount(dl.fileTotalBytes())).append(')');
        } else if (dl.fileBytesDownloaded() > 0L) {
            sb.append(" (").append(formatByteCount(dl.fileBytesDownloaded())).append(')');
        }
        return sb.toString();
    }

    private static String formatByteCount(long bytes) {
        if (bytes < 0L) return "0 B";
        if (bytes < 1024L) return bytes + " B";
        double value = bytes;
        String[] units = {"KB", "MB", "GB", "TB"};
        int idx = -1;
        while (value >= 1024.0 && idx < units.length - 1) {
            value /= 1024.0;
            idx++;
        }
        return String.format(Locale.ROOT, value >= 100.0 ? "%.0f %s" : "%.1f %s", value, units[idx]);
    }

    /**
     * Model-manager source for the automatic HuggingFace path. Tests swap this
     * to pin a temporary cache root; production always constructs a manager on
     * the real cache directory.
     */
    static volatile java.util.function.Supplier<KompileModelManager> modelManagerSupplier =
            KompileModelManager::new;

    static ResolvedModel resolveLocalModel(Path candidate, String modelId)
            throws IOException {
        return resolveLocalModel(candidate, modelId, null, null, System.getenv());
    }

    private static ResolvedModel resolveLocalModel(
            Path candidate,
            String modelId,
            Path installHome,
            Path kompileHome,
            Map<String, String> environment) throws IOException {
        Path normalized = candidate.toAbsolutePath().normalize();
        Optional<Path> visionPackage = VisionLanguagePackageLayout.packageDirectory(normalized);
        if (visionPackage.isPresent()) {
            return resolveVisionLanguagePackage(visionPackage.get(), modelId);
        }
        Path model = normalized;
        if (Files.isDirectory(normalized)) {
            try (var files = Files.list(normalized)) {
                model = files.filter(Files::isRegularFile)
                        .filter(KompileLocalServingBootstrap::isConvertibleSourceFile)
                        .filter(p -> !isAuxiliaryGgufSidecar(p))
                        .sorted(Comparator
                                .comparingInt(KompileLocalServingBootstrap::modelPriority)
                                .thenComparing(path -> path.getFileName().toString()))
                        .findFirst()
                        .orElseThrow(() -> new IOException(
                                "No runnable (.gguf/.sdz) or convertible (.safetensors/.onnx/…) "
                                        + "model found in " + normalized));
            }
        } else if (!isConvertibleSourceFile(normalized)) {
            throw new IOException(
                    "Kompile's serving subprocess requires a .gguf, .sdz, or convertible "
                            + "source (.safetensors/.onnx/.pb/.h5/.keras): " + normalized);
        }

        String identity = modelId == null || modelId.isBlank()
                ? model.getFileName().toString() : modelId;
        Path tokenizer = resolveTokenizer(
                model, identity, installHome, kompileHome, environment);
        if (tokenizer == null) {
            throw new IOException("No tokenizer.json found for Kompile chat model '"
                    + identity + "'. Expected a sidecar next to " + model
                    + ", a matching packaged tokenizer under ~/.kompile/models/tokenizers, "
                    + "or " + TOKENIZER_ENV + ".");
        }
        return new ResolvedModel(identity, model, tokenizer);
    }

    /**
     * A vision-language package is served as its directory: the serving child loads the vision
     * encoder, decoder and the package's own {@code tokenizer.json} together as one image+text
     * chat model. The loader reads that tokenizer from the directory, so neither
     * {@link #TOKENIZER_ENV} nor a packaged tokenizer stands in for a missing one.
     */
    private static ResolvedModel resolveVisionLanguagePackage(Path directory, String modelId)
            throws IOException {
        Path tokenizer = directory.resolve(VisionLanguagePackageLayout.TOKENIZER);
        if (!Files.isRegularFile(tokenizer)) {
            throw new IOException("Vision-language package " + directory + " has no "
                    + VisionLanguagePackageLayout.TOKENIZER);
        }
        String identity = modelId == null || modelId.isBlank()
                ? directory.getFileName().toString() : modelId;
        return new ResolvedModel(identity, directory, tokenizer);
    }

    private static Path resolveTokenizer(
            Path model,
            String modelId,
            Path installHome,
            Path kompileHome,
            Map<String, String> environment) throws IOException {
        String configured = environment == null ? null : environment.get(TOKENIZER_ENV);
        if (configured != null && !configured.isBlank()) {
            Path tokenizer = expandPath(configured);
            if (!Files.isRegularFile(tokenizer)) {
                throw new IOException(TOKENIZER_ENV + " does not exist: " + tokenizer);
            }
            return tokenizer.toAbsolutePath().normalize();
        }

        Path parent = model.getParent();
        if (parent != null) {
            Path sidecar = parent.resolve("tokenizer.json");
            if (Files.isRegularFile(sidecar)) return sidecar.toAbsolutePath().normalize();
        }

        Set<Path> roots = new LinkedHashSet<>();
        if (installHome != null) {
            roots.add(installHome.resolve("models").resolve("tokenizers"));
        }
        if (kompileHome != null) {
            roots.add(kompileHome.resolve("models").resolve("tokenizers"));
        }
        roots.add(Path.of(System.getProperty("user.home", "."))
                .resolve(".kompile").resolve("models").resolve("tokenizers"));

        String normalizedId = normalizeName(modelId);
        String normalizedFile = normalizeName(model.getFileName().toString());
        for (Path root : roots) {
            if (!Files.isDirectory(root)) continue;
            List<Path> matches = new ArrayList<>();
            try (var files = Files.walk(root, 3)) {
                files.filter(Files::isRegularFile)
                        .filter(path -> "tokenizer.json".equals(
                                path.getFileName().toString()))
                        .filter(path -> {
                            Path directory = path.getParent();
                            String normalizedDirectory = directory == null
                                    ? "" : normalizeName(directory.getFileName().toString());
                            return !normalizedDirectory.isBlank()
                                    && (normalizedId.contains(normalizedDirectory)
                                    || normalizedFile.contains(normalizedDirectory));
                        })
                        .forEach(matches::add);
            }
            matches.sort(Comparator
                    .comparingInt(KompileLocalServingBootstrap::tokenizerSpecificity)
                    .reversed()
                    .thenComparing(Path::toString));
            if (!matches.isEmpty()) {
                return matches.get(0).toAbsolutePath().normalize();
            }
        }
        return null;
    }

    private static int tokenizerSpecificity(Path tokenizer) {
        Path directory = tokenizer.getParent();
        return directory == null ? 0
                : normalizeName(directory.getFileName().toString()).length();
    }

    private static boolean matchesModel(String fileName, String requested) {
        if (requested == null || requested.isBlank()) return true;
        if (fileName.contains(requested)) return true;
        if (requested.contains("qwen2505binstruct")) {
            return fileName.contains("qwen2505binstruct");
        }
        if (requested.contains("qwen2515binstruct")) {
            return fileName.contains("qwen2515binstruct");
        }
        return requested.contains(fileName.replace("q4km", "")
                .replace("fp16", "").replace("gguf", "").replace("sdz", ""));
    }

    private static int modelPriority(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".gguf") && name.contains("q4_k_m")) return 0;
        if (name.endsWith(".gguf") && name.contains("q4")) return 1;
        if (name.endsWith(".gguf") && name.contains("fp16")) return 2;
        if (name.endsWith(".gguf")) return 3;
        // Cached staged archives written beside a source model (identifiable by their
        // .stage.json sidecar) must sort behind the source model so stageIfNeeded()
        // always validates STAGE_FORMAT_VERSION and restages stale caches automatically.
        if (name.endsWith(".sdz")
                && Files.isRegularFile(path.resolveSibling(path.getFileName() + ".stage.json"))) {
            return 5;
        }
        return 4;
    }

    private static boolean isAuxiliaryGgufSidecar(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".safetensors")) {
            return name.equals("model_mtp.safetensors")
                    || name.startsWith("mtp-")
                    || name.startsWith("mtp_")
                    || name.endsWith("_mtp.safetensors");
        }
        if (!name.endsWith(".gguf")) return false;
        return name.contains("mmproj") || name.startsWith("mtp-") || name.startsWith("mtp_");
    }

    private static boolean isSupportedModelFile(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".gguf") || name.endsWith(".sdz") || name.endsWith(".fb");
    }

    /**
     * Runnable archives plus every source format the one-shot stager converts
     * (see StagedConvertMain): GGUF/GGML, safetensors, ONNX, TensorFlow/Keras.
     * Directory scans prefer runnable files first via {@link #modelPriority}.
     */
    static boolean isConvertibleSourceFile(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".gguf") || name.endsWith(".ggml")
                || name.endsWith(".sdz") || name.endsWith(".fb") || name.endsWith(".safetensors")
                || name.endsWith(".onnx") || name.endsWith(".pb")
                || name.endsWith(".h5") || name.endsWith(".keras");
    }

    /**
     * Resolves a model id or file path and converts non-SameDiff artifacts (.gguf/.safetensors/.onnx)
     * into a cached canonical {@code .sdz} ready for {@code ModelWorkflowSubprocessMain}.
     */
    public static Path resolveAndStageSameDiffArtifact(Path kompileHome,
                                                       Path installHome,
                                                       Path modelFilePath,
                                                       String modelId,
                                                       Path tokenizerPath) throws IOException {
        if (modelFilePath == null || !Files.isRegularFile(modelFilePath)) {
            throw new IOException("Model artifact not found: " + modelFilePath);
        }
        String lower = modelFilePath.getFileName().toString().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sdz") || lower.endsWith(".fb")) {
            return modelFilePath;
        }
        try {
            ResolvedModel resolved = new ResolvedModel(modelId != null ? modelId : modelUnitId(modelFilePath),
                    modelFilePath, tokenizerPath);
            ResolvedModel staged = ensureStagedModel(
                    resolved,
                    installHome != null ? installHome : resolveInstallHome(componentDirectory()),
                    componentDirectory(),
                    System.getProperties(),
                    System.getenv(),
                    Map.of());
            return staged.modelPath();
        } catch (BootstrapException e) {
            throw new IOException("Failed to stage model '" + modelId + "' to SameDiff format: " + e.getMessage(), e);
        }
    }

    /**
     * Builds a JVM command line for a request-scoped local-runtime ML worker subprocess
     * (such as {@code ModelWorkflowSubprocessMain}) using the same heap, JavaCPP, tmpdir,
     * managed ND4J diagnostics, placement, and classpath resolution rules as serving.
     */
    public static List<String> buildLocalRuntimeWorkerCommand(Path kompileHome,
                                                              Path installHome,
                                                              String mainClass,
                                                              Path argsFile,
                                                              String heapSize,
                                                              String javaExecutableOverride,
                                                              String placement) throws IOException {
        Properties properties = new Properties();
        properties.putAll(System.getProperties());
        Map<String, Object> runtimeOptions = new LinkedHashMap<>();
        if (heapSize != null && !heapSize.isBlank()) {
            properties.setProperty(HEAP_PROPERTY, heapSize.trim());
            runtimeOptions.put("heapSize", heapSize.trim());
        }
        if (javaExecutableOverride != null && !javaExecutableOverride.isBlank()) {
            properties.setProperty(JAVA_EXECUTABLE_PROPERTY, javaExecutableOverride.trim());
        }
        if (placement != null && !placement.isBlank()) {
            runtimeOptions.put("placement", placement.trim());
        }

        String javaBin;
        String configuredJava = property(properties, JAVA_EXECUTABLE_PROPERTY);
        if (configuredJava != null && !configuredJava.isBlank()) {
            Path javaPath = expandPath(configuredJava);
            if (!isRunnable(javaPath)) {
                throw new IOException("Configured javaExecutable is not executable: " + javaPath);
            }
            javaBin = javaPath.toString();
        } else {
            javaBin = JavaRuntimeLocator.javaExecutable();
        }
        if (javaBin == null || javaBin.isBlank()) {
            throw new IOException("Could not locate a Java runtime to spawn " + mainClass);
        }

        String cp = resolveLocalRuntimeWorkerClasspath(kompileHome, installHome, mainClass, properties);

        List<String> command = new ArrayList<>();
        command.add(javaBin);
        command.add("-Xmx" + firstNonBlank(property(properties, HEAP_PROPERTY), "8g"));
        command.add("-Dfile.encoding=UTF-8");
        command.add(SessionTmpPaths.jvmTmpDirPropertyArg());
        command.add("-Dorg.bytedeco.javacpp.pathsFirst=true");
        command.add("-Dorg.bytedeco.javacpp.nopointergc=true");
        appendManagedDiagnosticsJvmFlags(command, runtimeOptions);
        appendForwardedNd4jProperties(command, runtimeOptions);
        appendPlacementJvmFlags(command, properties, runtimeOptions);
        command.add("-cp");
        command.add(cp);
        command.add(mainClass);
        command.add(argsFile.toAbsolutePath().normalize().toString());
        return command;
    }

    private static String resolveLocalRuntimeWorkerClasspath(Path kompileHome,
                                                             Path installHome,
                                                             String mainClass,
                                                             Properties properties) throws IOException {
        String childClasspath = currentChildClasspath(properties);
        Path harnessRuntimeJar = findLocalRuntimeJarOnClasspath(childClasspath);
        if (harnessRuntimeJar != null && isClassAvailableOnClasspath(mainClass)) {
            return childClasspath;
        }
        for (Path root : List.of(
                installHome != null ? installHome : resolveInstallHome(componentDirectory()),
                kompileHome != null ? kompileHome : Path.of(System.getProperty("user.home", "."), ".kompile"))) {
            Path runtimeJar = findInstalledLocalRuntimeJar(root);
            if (runtimeJar != null) {
                return buildInstalledLocalRuntimeClasspath(root, runtimeJar);
            }
        }
        if (childClasspath != null && !childClasspath.isBlank()
                && (isClassAvailableOnClasspath(mainClass) || hasNd4jBackendOnClasspath())) {
            return childClasspath;
        }
        throw new IOException(
                "kompile-local-runtime.jar is not installed. Install it with 'kompile install local-runtime' "
                        + "(or pass --via-staging to run on kompile-model-staging).");
    }

    private static boolean isRunnable(Path path) {
        return path != null && Files.isRegularFile(path)
                && (OSResolver.isWindows() || Files.isExecutable(path));
    }

    private static String normalizeName(String value) {
        return value == null ? ""
                : value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    private static boolean looksLikePath(String value) {
        return value != null && (value.startsWith(".")
                || value.startsWith("~")
                || value.contains("/")
                || value.contains("\\"));
    }

    private static Path expandPath(String value) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim();
        if ("~".equals(normalized) || normalized.startsWith("~/")
                || normalized.startsWith("~" + java.io.File.separator)) {
            normalized = System.getProperty("user.home", ".") + normalized.substring(1);
        }
        return Path.of(normalized).toAbsolutePath().normalize();
    }

    private static String property(Properties properties, String name) {
        return properties == null ? null : properties.getProperty(name);
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.trim();
        }
        return null;
    }

    public static final class BootstrapException extends Exception {
        public BootstrapException(String message) {
            super(message);
        }

        public BootstrapException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
