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

package ai.kompile.app.subprocess;

import ai.kompile.app.config.NativeLibraryResolver;
import ai.kompile.app.config.Nd4jEnvironmentConfig;
import ai.kompile.app.llm.pipeline.LlmGenerateController;
import ai.kompile.app.llm.pipeline.LlmModelController;
import ai.kompile.app.llm.pipeline.LoadRequest;
import ai.kompile.app.llm.pipeline.SameDiffLanguageModelImpl;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.pipelines.framework.core.context.NoOpMetrics;
import ai.kompile.pipelines.framework.core.context.NoOpProfiler;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.nd4j.common.config.ND4JSystemProperties;
import org.nd4j.imports.converters.DifferentialFunctionClassHolder;
import org.nd4j.linalg.factory.Nd4j;
import org.nd4j.linalg.factory.Environment;
import org.nd4j.nativeblas.NativeOps;
import org.nd4j.nativeblas.NativeOpsHolder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Subprocess entry point for modular LLM serving.
 *
 * <p>Starts a bounded JDK HTTP server backed by an explicitly constructed,
 * reflection-free serving graph with LLM load/unload/generate endpoints. Runs as an
 * independent process with its own ND4J backend (CPU or CUDA). Can be deployed
 * separately from the main kompile-app for modular model serving.</p>
 *
 * <h3>Usage:</h3>
 * <pre>
 *   # Standalone executable JAR:
 *   java -jar kompile-app-subprocess-serving-exec.jar args-file.json
 *
 *   # Standalone native binary:
 *   kompile-model-serving args-file.json
 *
 * </pre>
 *
 * <h3>Endpoints exposed:</h3>
 * <ul>
 *   <li>{@code POST /api/llm/load} — Load a model from staging registry or local path</li>
 *   <li>{@code POST /api/llm/unload} — Unload the current model</li>
 *   <li>{@code GET  /api/llm/status} — Current model status</li>
 *   <li>{@code POST /api/llm/generate} — Text generation (via {@link SameDiffLanguageModelImpl})</li>
 *   <li>{@code POST /api/llm/chat} — Structured chat generation</li>
 *   <li>{@code GET  /health} — Liveness probe</li>
 * </ul>
 */
public class ServingSubprocessMain {

    /**
     * Optional idle auto-shutdown window in milliseconds (0 = disabled). Used by detached
     * auto-managed local chat serving processes so warm models stay resident across turns
     * and release GPU/RAM cleanly after inactivity.
     */
    static final String IDLE_SHUTDOWN_MS_PROPERTY = "kompile.serving.subprocess.idle-shutdown-ms";

    static {
        // Dedicated Logback config for standalone serving subprocesses. Using a distinct resource
        // name prevents a duplicate root logback.xml when this module is shaded into companion
        // overlays (e.g. kompile-local-runtime.jar) or loaded by host apps (app-admin).
        if (System.getProperty("logback.configurationFile") == null
                && ServingSubprocessMain.class.getClassLoader().getResource("logback.xml") == null) {
            System.setProperty("logback.configurationFile", "kompile-serving-logback.xml");
        }
    }

    private static final Logger logger = LoggerFactory.getLogger(ServingSubprocessMain.class);
    private static final ObjectMapper OBJECT_MAPPER = JsonUtils.standardMapper();
    private static final ObjectReader ND4J_CONFIG_READER = JsonUtils.newStandardMapper()
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .readerFor(Nd4jEnvironmentConfig.class);

    /**
     * In-JVM heap/GPU/off-heap watchdog. Started from args thresholds before any model
     * allocation so even the load phase is covered; null when the kill threshold is 0.
     */
    private static volatile SubprocessMemoryWatchdog memoryWatchdog;

    public static void main(String[] args) {
        NativeLibraryResolver.bootstrapModelExecutionOrThrow();
        final ServingSubprocessArgs servingArgs;
        try {
            servingArgs = requireArgs(args);
            applyServingLogLevel(servingArgs.nd4jConfigJson());
            logger.info("Loaded serving args from: {}", args[0]);
        } catch (Exception e) {
            logger.error("Serving subprocess requires exactly one valid args JSON file", e);
            System.exit(1);
            return;
        }

        try {
            // Initialize ND4J backend
            logger.info("Initializing ND4J backend...");
            Nd4jEnvironmentConfig nd4jConfig = initializeNd4j(servingArgs);

            // Heap/GPU/off-heap pressure protection must cover the model-load phase too,
            // so start the watchdog immediately after backend init — before pre-load.
            startMemoryWatchdog(servingArgs);
            if (servingArgs.modelId() != null) {
                if (memoryWatchdog != null) {
                    memoryWatchdog.setModelId(servingArgs.modelId());
                }
            }

            // Set proactive soft limit on CudaMemoryPool only on multi-GPU hosts.
            // On a single-GPU / APU host (e.g. DGX Spark), there is no peer GPU to route
            // overflow to; enabling a proactive soft limit diverts allocations off GPU into
            // pinned host memory (hitting the 8 GB pinned cap) instead of using local memory.
            int softLimitPercent = servingArgs.gpuSoftLimitPercent();
            if (softLimitPercent > 0) {
                try {
                    NativeOps nativeOps = NativeOpsHolder.getInstance().getDeviceNativeOps();
                    int deviceCount = Nd4j.getAffinityManager().getNumberOfDevices();
                    applyProactiveMemoryPoolSoftLimit(nativeOps, softLimitPercent, deviceCount);
                } catch (Exception e) {
                    logger.debug("Could not set memory pool soft limit (CPU backend or method not available): {}", e.getMessage());
                }
            }

            // Start the native-safe serving context and bounded JDK HTTP server.
            int port = servingArgs.port() > 0 ? servingArgs.port() : 8091;
            String host = servingArgs.host() != null && !servingArgs.host().isBlank()
                    ? servingArgs.host() : "127.0.0.1";
            String stagingUrl = servingArgs.stagingUrl();

            logger.info("Starting LLM serving subprocess on {}:{}", host, port);

            if (stagingUrl != null && !stagingUrl.isBlank()) {
                System.setProperty("kompile.staging.url", stagingUrl);
            }
            if (System.getProperty("kompile.llm.cache.dir") == null) {
                System.setProperty("kompile.llm.cache.dir",
                        KompileHome.llmCacheDirectory().getAbsolutePath());
            }
            // This is a fixed request-scoped worker graph. Construct it explicitly instead
            // of asking a native image to reflectively bootstrap Spring's annotation context.
            ServingComponents components = createServingComponents(
                    stagingUrl, System.getProperty("kompile.llm.cache.dir"));

            AtomicReference<ServingSubprocessHttpServer> httpServerRef = new AtomicReference<>();
            AtomicReference<IdleActivityTracker> idleTrackerRef = new AtomicReference<>();
            AtomicBoolean shutdownExecuted = new AtomicBoolean(false);
            CountDownLatch shutdownLatch = new CountDownLatch(1);
            Runnable shutdownOnce = () -> {
                if (!shutdownExecuted.compareAndSet(false, true)) {
                    return;
                }
                logger.info("Shutting down LLM serving subprocess...");
                IdleActivityTracker tracker = idleTrackerRef.getAndSet(null);
                if (tracker != null) {
                    tracker.close();
                }
                closeWatchdog();
                ServingSubprocessHttpServer server = httpServerRef.getAndSet(null);
                if (server != null) {
                    server.close();
                }
                components.close();
                shutdownLatch.countDown();
            };
            Runtime.getRuntime().addShutdownHook(new Thread(
                    shutdownOnce, "serving-subprocess-shutdown"));

            long idleShutdownMs = configuredIdleShutdownMs();
            IdleActivityTracker idleTracker = idleShutdownMs > 0
                    ? new IdleActivityTracker(idleShutdownMs, shutdownOnce)
                    : null;
            if (idleTracker != null) {
                idleTrackerRef.set(idleTracker);
            }

            boolean shouldPreload = servingArgs.modelId() != null && servingArgs.modelPath() != null;
            PreloadTracker preloadTracker = shouldPreload
                    ? new PreloadTracker(servingArgs.modelId())
                    : null;

            // Start the HTTP server before preloading so callers polling /api/llm/status observe
            // live loading phases and elapsed time while weights load from disk. Load/unload/chat
            // calls remain gated by preloadTracker until preload completes.
            ServingSubprocessHttpServer httpServer = ServingSubprocessHttpServer.start(
                    host,
                    port,
                    components.objectMapper(),
                    servingApiWithWatchdog(components, idleTracker, preloadTracker),
                    // Keep the transport defaults identical to the controller-based overload.
                    defaultPositive("kompile.serving.subprocess.max-request-bytes",
                            ServingSubprocessHttpServer.DEFAULT_MAX_REQUEST_BYTES),
                    defaultPositive("kompile.serving.subprocess.max-response-bytes",
                            ServingSubprocessHttpServer.DEFAULT_MAX_RESPONSE_BYTES),
                    defaultPositive("kompile.serving.subprocess.http-threads",
                            ServingSubprocessHttpServer.DEFAULT_HTTP_THREADS),
                    defaultPositive("kompile.serving.subprocess.http-queue-capacity",
                            ServingSubprocessHttpServer.DEFAULT_HTTP_QUEUE_CAPACITY));
            httpServerRef.set(httpServer);

            logger.info("LLM serving subprocess listening on port {}", port);

            if (shouldPreload) {
                if (idleTracker != null) idleTracker.onRequestStart();
                try {
                    preloadModel(components.languageModel(), servingArgs, nd4jConfig);
                    preloadTracker.setPhase("Finalizing GPU memory pools");
                    trimGpuMemoryPools("post-model-preload");
                    preloadTracker.markComplete();
                } catch (Exception failure) {
                    preloadTracker.markFailed(failure);
                    shutdownOnce.run();
                    throw failure;
                } finally {
                    if (idleTracker != null) idleTracker.onRequestEnd();
                }
            }

            if (idleTracker != null) {
                long checkIntervalMs = Math.max(1_000L, Math.min(idleShutdownMs / 4L, 15_000L));
                idleTracker.start(checkIntervalMs);
                logger.info("Idle auto-shutdown enabled: {}ms (poll interval {}ms)",
                        idleShutdownMs, checkIntervalMs);
            }

            logger.info("LLM serving subprocess started on port {}", port);

            // Block until shutdown
            logger.info("Serving subprocess ready. Waiting for requests...");
            shutdownLatch.await();

        } catch (Exception e) {
            logger.error("Serving subprocess failed to start", e);
            System.exit(1);
        }
    }

    static long configuredIdleShutdownMs() {
        try {
            String value = System.getProperty(IDLE_SHUTDOWN_MS_PROPERTY);
            if (value == null || value.isBlank()) {
                return 0L;
            }
            long parsed = Long.parseLong(value.trim());
            return parsed > 0 ? parsed : 0L;
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * Tracks active serving requests and triggers a clean shutdown after a configured
     * idle window with zero in-flight load/generate/chat/unload calls.
     *
     * <p>Liveness/status probes deliberately do not touch this tracker so periodic health
     * checks never keep an unused model pinned in GPU memory.</p>
     */
    static final class IdleActivityTracker implements AutoCloseable {
        private final long idleTimeoutMs;
        private final long idleTimeoutNanos;
        private final LongSupplier clock;
        private final Runnable onIdleShutdown;
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicLong lastActivityNanos;
        private final AtomicBoolean triggered = new AtomicBoolean();
        private volatile ScheduledExecutorService scheduler;

        IdleActivityTracker(long idleTimeoutMs, Runnable onIdleShutdown) {
            this(idleTimeoutMs, System::nanoTime, onIdleShutdown);
        }

        IdleActivityTracker(long idleTimeoutMs, LongSupplier clock, Runnable onIdleShutdown) {
            if (idleTimeoutMs <= 0) {
                throw new IllegalArgumentException("idleTimeoutMs must be positive: " + idleTimeoutMs);
            }
            this.idleTimeoutMs = idleTimeoutMs;
            this.idleTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(idleTimeoutMs);
            this.clock = clock;
            this.onIdleShutdown = onIdleShutdown;
            this.lastActivityNanos = new AtomicLong(clock.getAsLong());
        }

        long idleTimeoutMs() {
            return idleTimeoutMs;
        }

        int inFlightCount() {
            return Math.max(0, inFlight.get());
        }

        long idleRemainingMs() {
            if (inFlight.get() > 0) {
                return idleTimeoutMs;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, clock.getAsLong() - lastActivityNanos.get()));
            return Math.max(0L, idleTimeoutMs - elapsedMs);
        }

        void onRequestStart() {
            inFlight.incrementAndGet();
            lastActivityNanos.set(clock.getAsLong());
        }

        void onRequestEnd() {
            lastActivityNanos.set(clock.getAsLong());
            inFlight.decrementAndGet();
        }

        boolean checkOnce() {
            if (inFlight.get() > 0) {
                return false;
            }
            long elapsedNanos = clock.getAsLong() - lastActivityNanos.get();
            if (elapsedNanos < idleTimeoutNanos) {
                return false;
            }
            if (triggered.compareAndSet(false, true)) {
                logger.info("Serving subprocess idle for {}ms (threshold {}ms) with no in-flight requests — shutting down",
                        TimeUnit.NANOSECONDS.toMillis(elapsedNanos), idleTimeoutMs);
                onIdleShutdown.run();
                return true;
            }
            return false;
        }

        void start(long checkIntervalMs) {
            long interval = Math.max(10L, checkIntervalMs);
            ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "serving-subprocess-idle-monitor");
                t.setDaemon(true);
                return t;
            });
            this.scheduler = exec;
            exec.scheduleAtFixedRate(() -> {
                try {
                    checkOnce();
                } catch (Throwable t) {
                    logger.warn("Idle monitor check failed: {}", t.getMessage());
                }
            }, interval, interval, TimeUnit.MILLISECONDS);
        }

        @Override
        public void close() {
            ScheduledExecutorService exec = this.scheduler;
            this.scheduler = null;
            if (exec != null) {
                exec.shutdownNow();
            }
        }
    }

    /**
     * Start the in-JVM {@link SubprocessMemoryWatchdog} from the args thresholds.
     * A kill threshold of 0 disables the watchdog entirely (documented opt-out);
     * otherwise the child self-protects exactly like the ingest/graph children do.
     */
    private static void startMemoryWatchdog(ServingSubprocessArgs args) {
        try {
            if (args.memoryKillThresholdPercent() <= 0) {
                logger.info("Memory watchdog disabled (memoryKillThresholdPercent=0)");
                return;
            }
            memoryWatchdog = new SubprocessMemoryWatchdog(
                    args.memoryThresholdPercent(),
                    args.memoryCriticalPercent(),
                    args.memoryKillThresholdPercent(),
                    args.memoryCheckIntervalMs(),
                    args.gpuMemoryThresholdPercent(),
                    args.gpuMemoryCriticalPercent(),
                    args.gpuMemoryKillThresholdPercent(),
                    args.offHeapThresholdPercent(),
                    args.offHeapCriticalPercent(),
                    args.offHeapKillThresholdPercent());
            memoryWatchdog.start();
            logger.info("Serving memory watchdog active: heap stop={}%/crit={}%/kill={}%; "
                            + "interval={}ms",
                    args.memoryThresholdPercent(), args.memoryCriticalPercent(),
                    args.memoryKillThresholdPercent(), args.memoryCheckIntervalMs());
        } catch (Throwable t) {
            // Watchdog failure must never prevent serving from starting.
            memoryWatchdog = null;
            logger.warn("Could not start serving memory watchdog (non-fatal): {}", t.getMessage());
        }
    }

    /** Latest in-JVM watchdog snapshot for the status endpoint, or null when disabled. */
    static Map<String, Object> watchdogStatus() {
        SubprocessMemoryWatchdog watchdog = memoryWatchdog;
        if (watchdog == null) {
            return null;
        }
        Map<String, Object> status = new HashMap<>();
        SubprocessMemoryWatchdog.MemorySnapshot snapshot = watchdog.getLastSnapshot();
        if (snapshot != null) {
            status.put("heapUsedMB", snapshot.usedMB());
            status.put("heapMaxMB", snapshot.maxMB());
            status.put("heapUsagePercent", round1(snapshot.usagePercent()));
            status.put("gpuUsedMB", snapshot.gpuUsedMB());
            status.put("gpuTotalMB", snapshot.gpuTotalMB());
            status.put("gpuUsagePercent", round1(snapshot.gpuUsagePercent()));
            status.put("javacppMB", snapshot.javacppMB());
            status.put("directBufferMB", snapshot.directBufferMB());
            status.put("offHeapMaxMB", snapshot.offHeapMaxMB());
            status.put("offHeapUsagePercent", round1(snapshot.offHeapUsagePercent()));
            status.put("timestampMs", snapshot.timestampMs());
        }
        status.put("running", snapshot != null);
        status.put("shouldStop", watchdog.shouldStop());
        status.put("shouldKill", watchdog.shouldKill());
        status.put("criticalMemory", watchdog.isCriticalMemory());
        status.put("rapidMemoryGrowth", watchdog.isRapidMemoryGrowth());
        return status;
    }

    private static double round1(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    /** Same package-private overload so the main class can decorate the API surface. */
    private static long defaultPositive(String property, long fallback) {
        try {
            String value = System.getProperty(property);
            long parsed = value == null || value.isBlank() ? 0L : Long.parseLong(value.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int defaultPositive(String property, int fallback) {
        try {
            String value = System.getProperty(property);
            int parsed = value == null || value.isBlank() ? 0 : Integer.parseInt(value.trim());
            return parsed > 0 ? parsed : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * Tracks startup model preload progress so {@code GET /api/llm/status} can report
     * live loading phases while weights load from disk, and mutating endpoints wait for
     * startup preload to settle instead of racing it.
     */
    static final class PreloadTracker {
        static final String DEFAULT_PRELOAD_PHASE = "Loading model weights from disk";

        private final String modelId;
        private final long startedAtMs;
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicReference<String> error = new AtomicReference<>();
        private final AtomicReference<String> phase = new AtomicReference<>(DEFAULT_PRELOAD_PHASE);

        PreloadTracker(String modelId) {
            this.modelId = modelId;
            this.startedAtMs = System.currentTimeMillis();
        }

        boolean isActive() {
            return active.get();
        }

        String modelId() {
            return modelId;
        }

        String phase() {
            String current = phase.get();
            return (current == null || current.isBlank()) ? DEFAULT_PRELOAD_PHASE : current;
        }

        void setPhase(String nextPhase) {
            if (nextPhase != null && !nextPhase.isBlank()) {
                phase.set(nextPhase.trim());
            }
        }

        long elapsedMs() {
            return Math.max(0L, System.currentTimeMillis() - startedAtMs);
        }

        String error() {
            return error.get();
        }

        void markComplete() {
            active.set(false);
            done.countDown();
        }

        void markFailed(Throwable failure) {
            String message = failure == null || failure.getMessage() == null || failure.getMessage().isBlank()
                    ? (failure == null ? "Model preload failed" : failure.getClass().getSimpleName())
                    : failure.getMessage();
            error.compareAndSet(null, message);
            active.set(false);
            done.countDown();
        }

        void awaitDone() {
            if (!active.get()) {
                return;
            }
            try {
                done.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static ServingSubprocessHttpServer.Api servingApiWithWatchdog(ServingComponents components) {
        return servingApiWithWatchdog(components, null, null);
    }

    static ServingSubprocessHttpServer.Api servingApiWithWatchdog(
            ServingComponents components, IdleActivityTracker idleTracker) {
        return servingApiWithWatchdog(components, idleTracker, null);
    }

    /**
     * Wrap the serving API so {@code GET /api/llm/status} also reports the in-JVM
     * watchdog state and active work resets the optional idle auto-shutdown timer.
     *
     * <p>Generate and chat are synchronized like load/unload: generation mutates the
     * process-global NativePlanCache (per-thread SameDiff session reset/teardown clears
     * plans other calls may still be using). Concurrent generations caused glibc
     * "double free or corruption" aborts in the native plan teardown (observed on every
     * parallel crawl with graphExtractionParallelism &gt; 1; serial crawls are clean).
     * Serializing them here is throughput-neutral because GPU decode is effectively
     * single-tenant already. Opt-out via -Dkompile.serving.subprocess.generate-serialization=false
     * for controlled concurrency testing.</p>
     */
    static ServingSubprocessHttpServer.Api servingApiWithWatchdog(
            ServingComponents components,
            IdleActivityTracker idleTracker,
            PreloadTracker preloadTracker) {
        boolean serializeGenerations = defaultPositive(
                "kompile.serving.subprocess.generate-serialization", 1) == 1;
        // Strict FIFO fair lock for the single-stream fallback path so concurrent chat requests
        // rotate cleanly in arrival order rather than starving under an unfair monitor.
        ReentrantLock generationFairLock = new ReentrantLock(true);
        AtomicInteger activeGenerationRequests = new AtomicInteger();
        AtomicInteger queuedGenerationRequests = new AtomicInteger();
        return new ServingSubprocessHttpServer.Api() {
            @Override
            public synchronized ResponseEntity<Map<String, Object>> load(LoadRequest request) {
                if (preloadTracker != null) preloadTracker.awaitDone();
                if (idleTracker != null) idleTracker.onRequestStart();
                try {
                    return components.modelController().load(request);
                } finally {
                    if (idleTracker != null) idleTracker.onRequestEnd();
                }
            }

            @Override
            public ResponseEntity<Map<String, Object>> status() {
                ResponseEntity<Map<String, Object>> response =
                        components.modelController().status();
                Map<String, Object> body = response.getBody();
                if (body != null) {
                    if (preloadTracker != null && preloadTracker.isActive()
                            && !Boolean.TRUE.equals(body.get("loaded"))) {
                        body.put("loading", true);
                        Object existingLoadingId = body.get("loadingModelId");
                        if (existingLoadingId == null || String.valueOf(existingLoadingId).isBlank()) {
                            body.put("loadingModelId", preloadTracker.modelId());
                        }
                        Object existingPhase = body.get("loadingPhase");
                        if (existingPhase == null || String.valueOf(existingPhase).isBlank()) {
                            body.put("loadingPhase", preloadTracker.phase());
                        }
                        Object existingElapsed = body.get("loadElapsedMs");
                        if (!(existingElapsed instanceof Number n) || n.longValue() < 0) {
                            body.put("loadElapsedMs", preloadTracker.elapsedMs());
                        }
                    } else if (preloadTracker != null && preloadTracker.error() != null
                            && !Boolean.TRUE.equals(body.get("loaded"))) {
                        body.put("preloadError", preloadTracker.error());
                    }
                    Map<String, Object> watchdog = watchdogStatus();
                    if (watchdog != null) body.put("memoryWatchdog", watchdog);
                    body.put("deviceMemory", SubprocessMemoryWatchdog.deviceMemoryStatus());
                    boolean continuousBatching = components.languageModel().isContinuousBatchingEnabled();
                    body.put("continuousBatching", continuousBatching);
                    body.put("inFlightRequests", activeGenerationRequests.get());
                    body.put("queuedRequests", queuedGenerationRequests.get());
                    if (idleTracker != null) {
                        body.put("idleShutdownMs", idleTracker.idleTimeoutMs());
                        body.put("idleRemainingMs", idleTracker.idleRemainingMs());
                    }
                }
                return response;
            }

            @Override
            public ResponseEntity<Map<String, Object>> generate(
                    Map<String, Object> request) {
                if (preloadTracker != null && preloadTracker.isActive()) {
                    return ResponseEntity.ok(Map.of(
                            "generatedText", "",
                            "finishReason", "error: model '" + preloadTracker.modelId() + "' is still loading"));
                }
                if (idleTracker != null) idleTracker.onRequestStart();
                activeGenerationRequests.incrementAndGet();
                try {
                    if (serializeGenerations && !components.languageModel().isContinuousBatchingEnabled()) {
                        return runWithFairLock(generationFairLock, queuedGenerationRequests,
                                () -> components.generateController().generate(request));
                    }
                    return components.generateController().generate(request);
                } finally {
                    activeGenerationRequests.decrementAndGet();
                    if (idleTracker != null) idleTracker.onRequestEnd();
                }
            }

            @Override
            public ResponseEntity<Map<String, Object>> chat(
                    Map<String, Object> request) {
                if (preloadTracker != null && preloadTracker.isActive()) {
                    return ResponseEntity.ok(Map.of(
                            "rawText", "",
                            "content", "",
                            "reasoningContent", "",
                            "outputBlocks", List.of(),
                            "toolCalls", List.of(),
                            "parseErrors", List.of(),
                            "finishReason", "error: model '" + preloadTracker.modelId() + "' is still loading"));
                }
                if (idleTracker != null) idleTracker.onRequestStart();
                activeGenerationRequests.incrementAndGet();
                try {
                    if (serializeGenerations && !components.languageModel().isContinuousBatchingEnabled()) {
                        return runWithFairLock(generationFairLock, queuedGenerationRequests,
                                () -> components.generateController().chat(request));
                    }
                    return components.generateController().chat(request);
                } finally {
                    activeGenerationRequests.decrementAndGet();
                    if (idleTracker != null) idleTracker.onRequestEnd();
                }
            }

            @Override
            public ResponseEntity<Map<String, Object>> chatStream(
                    Map<String, Object> request,
                    Consumer<String> deltaCallback) {
                if (preloadTracker != null && preloadTracker.isActive()) {
                    return ResponseEntity.ok(Map.of(
                            "rawText", "",
                            "content", "",
                            "reasoningContent", "",
                            "outputBlocks", List.of(),
                            "toolCalls", List.of(),
                            "parseErrors", List.of(),
                            "finishReason", "error: model '" + preloadTracker.modelId() + "' is still loading"));
                }
                if (idleTracker != null) idleTracker.onRequestStart();
                activeGenerationRequests.incrementAndGet();
                try {
                    if (serializeGenerations && !components.languageModel().isContinuousBatchingEnabled()) {
                        return runWithFairLock(generationFairLock, queuedGenerationRequests,
                                () -> components.generateController().chatStream(request, deltaCallback));
                    }
                    return components.generateController().chatStream(request, deltaCallback);
                } finally {
                    activeGenerationRequests.decrementAndGet();
                    if (idleTracker != null) idleTracker.onRequestEnd();
                }
            }

            @Override
            public ResponseEntity<Map<String, Object>> cancel() {
                // Intentionally bypasses serializeGenerations so cancellation reaches the running
                // generation lane immediately while it is decoding.
                return components.generateController().cancel();
            }

            @Override
            public ResponseEntity<Map<String, Object>> cancel(String requestId) {
                return components.generateController().cancel(requestId);
            }

            @Override
            public synchronized ResponseEntity<Map<String, Object>> unload() {
                if (preloadTracker != null) preloadTracker.awaitDone();
                if (idleTracker != null) idleTracker.onRequestStart();
                try {
                    try {
                        components.generateController().cancel();
                    } catch (RuntimeException ignored) {
                        // Best-effort cancel so in-flight streams abort promptly before unload.
                    }
                    return components.modelController().unload();
                } finally {
                    if (idleTracker != null) idleTracker.onRequestEnd();
                }
            }

            @Override
            public String metrics() {
                return components.languageModel().getPrometheusMetrics();
            }
        };
    }

    private static <T> T runWithFairLock(
            ReentrantLock lock,
            AtomicInteger queuedCounter,
            Supplier<T> action) {
        if (lock.tryLock()) {
            try {
                return action.get();
            } finally {
                lock.unlock();
            }
        }
        queuedCounter.incrementAndGet();
        boolean acquired = false;
        try {
            lock.lock();
            acquired = true;
            queuedCounter.decrementAndGet();
            return action.get();
        } finally {
            if (acquired) {
                lock.unlock();
            } else {
                queuedCounter.decrementAndGet();
            }
        }
    }

    private static void closeWatchdog() {
        SubprocessMemoryWatchdog watchdog = memoryWatchdog;
        memoryWatchdog = null;
        if (watchdog != null) {
            try {
                watchdog.close();
            } catch (Exception ignored) {
                // Shutdown is best-effort; the JVM is exiting anyway.
            }
        }
    }

    static ServingComponents createServingComponents(String stagingUrl, String cacheDir) {
        ObjectMapper objectMapper = JsonUtils.newStandardMapper();
        SameDiffLanguageModelImpl languageModel = new SameDiffLanguageModelImpl(
                Optional.of(NoOpMetrics.INSTANCE),
                Optional.of(NoOpProfiler.INSTANCE));
        LlmModelController modelController = new LlmModelController(
                languageModel,
                new RestTemplateBuilder(),
                objectMapper,
                stagingUrl,
                cacheDir);
        LlmGenerateController generateController = new LlmGenerateController(languageModel);
        return new ServingComponents(
                objectMapper, languageModel, modelController, generateController);
    }

    record ServingComponents(
            ObjectMapper objectMapper,
            SameDiffLanguageModelImpl languageModel,
            LlmModelController modelController,
            LlmGenerateController generateController) implements AutoCloseable {
        @Override
        public void close() {
            languageModel.unloadModel();
        }
    }

    static ServingSubprocessArgs requireArgs(String[] args) throws IOException {
        if (args == null || args.length != 1 || args[0] == null || args[0].isBlank()) {
            throw new IllegalArgumentException("expected exactly one args JSON file");
        }
        Path argsPath = Paths.get(args[0]);
        if (!Files.isRegularFile(argsPath)) {
            throw new IllegalArgumentException("args JSON file does not exist: " + argsPath);
        }
        return ServingSubprocessArgs.fromFile(argsPath);
    }

    static void preloadModel(SameDiffLanguageModelImpl llm,
                             ServingSubprocessArgs args,
                             Nd4jEnvironmentConfig config) throws Exception {
        Path modelPath = Paths.get(args.modelPath());
        // A model directory (a vision-language package) carries its own tokenizer.json.
        Path tokenizerPath = args.tokenizerPath() != null
                ? Paths.get(args.tokenizerPath())
                : Files.isDirectory(modelPath)
                        ? modelPath.resolve("tokenizer.json")
                        : modelPath.getParent().resolve("tokenizer.json");

        Map<String, Object> opts = new HashMap<>();
        opts.put("maxNewTokens", args.maxNewTokens() > 0 ? args.maxNewTokens() : 256);
        if (args.temperature() != null) {
            opts.put("temperature", args.temperature());
        }
        if (args.topK() != null) {
            opts.put("topK", args.topK());
        }
        if (args.dspEnabled() != null) {
            opts.put("dspEnabled", args.dspEnabled());
            // Recovery mode is a complete Kompile-side Java decode loop. Merely disabling
            // SameDiff DSP still leaves GGUF GenerationPipeline dependent on the native
            // autoregressive_decode plan, so select the existing lifecycle-managed runner.
            opts.put("legacyGeneration", !args.dspEnabled());
        }
        Boolean optimizerEnabled = effectiveOptimizerEnabled(args, config);
        if (optimizerEnabled != null) {
            opts.put("graphOptimizerEnabled", optimizerEnabled);
        }
        // Optional model/runtime knobs — present in the args JSON only when the caller
        // set them; null/0 values fall through to model-owned defaults in loadModel.
        if (args.chatTemplate() != null) {
            opts.put("chatTemplate", args.chatTemplate());
        }
        if (args.kvCacheType() != null) {
            opts.put("kvCacheType", args.kvCacheType());
        }
        if (args.maxKvCacheLength() != null) {
            opts.put("maxKvCacheLength", args.maxKvCacheLength());
        }
        if (args.maxPrefillLength() != null) {
            opts.put("maxPrefillLength", args.maxPrefillLength());
        }
        if (args.prefillChunkSize() != null) {
            opts.put("prefillChunkSize", args.prefillChunkSize());
        }
        if (args.autoSizeRuntimeEnvelope() != null) {
            opts.put("autoSizeRuntimeEnvelope", args.autoSizeRuntimeEnvelope());
        }
        if (args.continuationEnabled() != null) {
            opts.put("continuationEnabled", args.continuationEnabled());
        }
        if (args.continuationChunkTokens() != null) {
            opts.put("continuationChunkTokens", args.continuationChunkTokens());
        }
        if (args.prefixCacheEnabled() != null) {
            opts.put("prefixCacheEnabled", args.prefixCacheEnabled());
        }
        if (args.prefixCacheMaxBytes() != null) {
            opts.put("prefixCacheMaxBytes", args.prefixCacheMaxBytes());
        }
        if (args.prefixCacheBlockSize() != null) {
            opts.put("prefixCacheBlockSize", args.prefixCacheBlockSize());
        }
        if (args.maxStreams() != null) {
            opts.put("maxStreams", args.maxStreams());
        }
        if (args.pagedKvBlockSize() != null) {
            opts.put("pagedKvBlockSize", args.pagedKvBlockSize());
        }
        if (args.failClosedMemoryAdmission() != null) {
            opts.put("failClosedMemoryAdmission", args.failClosedMemoryAdmission());
        }
        if (args.decodePipelineDepth() != null) {
            opts.put("decodePipelineDepth", args.decodePipelineDepth());
        }
        if (args.pagedKvAttention() != null) {
            opts.put("pagedKvAttention", args.pagedKvAttention());
        }
        if (args.maxQueueDepth() != null) {
            opts.put("maxQueueDepth", args.maxQueueDepth());
        }
        if (args.enableNgramSpeculation() != null) {
            opts.put("enableNgramSpeculation", args.enableNgramSpeculation());
        }
        if (args.enableKvPreemption() != null) {
            opts.put("enableKvPreemption", args.enableKvPreemption());
        }
        if (args.enableKvHostSwap() != null) {
            opts.put("enableKvHostSwap", args.enableKvHostSwap());
        }
        if (args.enablePersistentPrefixCache() != null) {
            opts.put("enablePersistentPrefixCache", args.enablePersistentPrefixCache());
        }
        if (args.kvCacheQuantFormat() != null && !args.kvCacheQuantFormat().isBlank()) {
            opts.put("kvCacheQuantFormat", args.kvCacheQuantFormat());
        }
        if (args.activeKvQuantFormat() != null && !args.activeKvQuantFormat().isBlank()) {
            opts.put("activeKvQuantFormat", args.activeKvQuantFormat());
        }
        if (args.enableAsyncDetokenization() != null) {
            opts.put("enableAsyncDetokenization", args.enableAsyncDetokenization());
        }
        if (args.enableRuntimeLoraHooks() != null) {
            opts.put("enableRuntimeLoraHooks", args.enableRuntimeLoraHooks());
        }
        if (args.speculativeDrafter() != null && !args.speculativeDrafter().isBlank()) {
            opts.put("speculativeDrafter", args.speculativeDrafter());
        }
        if (args.maxSpeculativeTokens() != null) {
            opts.put("maxSpeculativeTokens", args.maxSpeculativeTokens());
        }
        if (args.draftModelPath() != null && !args.draftModelPath().isBlank()) {
            opts.put("draftModelPath", args.draftModelPath());
        }
        if (args.mtpHeadPath() != null && !args.mtpHeadPath().isBlank()) {
            opts.put("mtpHeadPath", args.mtpHeadPath());
        }
        if (args.decodeStrategy() != null && !args.decodeStrategy().isBlank()) {
            opts.put("decodeStrategy", args.decodeStrategy());
        }

        logger.info("Pre-loading model: {} from {}", args.modelId(), modelPath);
        try {
            llm.loadModel(args.modelId(), modelPath, tokenizerPath, opts);
        } catch (Exception failure) {
            logger.error("Failed to pre-load model {} from {}",
                    args.modelId(), modelPath, failure);
            throw failure;
        }
        logger.info("Model {} pre-loaded successfully", args.modelId());
    }

    /**
     * Trim CUDA memory pools on all devices to release reserved-but-unused GPU memory.
     */
    private static void trimGpuMemoryPools(String reason) {
        try {
            var nativeOps = Nd4j.getNativeOps();
            int numDevices = Nd4j.getAffinityManager().getNumberOfDevices();
            for (int d = 0; d < numDevices; d++) {
                nativeOps.trimMemoryPool(d);
            }
            logger.info("Trimmed GPU memory pools on {} device(s) (reason: {})", numDevices, reason);
        } catch (Exception e) {
            logger.debug("Could not trim GPU memory pools (CPU backend?): {}", e.getMessage());
        }
    }

    static Nd4jEnvironmentConfig readNd4jEnvironmentConfig(String json) throws IOException {
        if (json == null) {
            return Nd4jEnvironmentConfig.defaults();
        }
        Nd4jEnvironmentConfig config = ND4J_CONFIG_READER.readValue(json);
        if (config == null) {
            throw new IOException("nd4jConfigJson must contain a JSON object");
        }
        if ((config.maxPrimaryMemory() != null && config.maxPrimaryMemory() < 0)
                || (config.maxSpecialMemory() != null && config.maxSpecialMemory() < 0)
                || (config.maxDeviceMemory() != null && config.maxDeviceMemory() < 0)) {
            throw new IOException("ND4J memory limits must be nonnegative byte counts (0 = unlimited)");
        }
        return config;
    }

    private static Boolean effectiveOptimizerEnabled(ServingSubprocessArgs args,
                                                     Nd4jEnvironmentConfig config) {
        return args.optimizerEnabled() != null ? args.optimizerEnabled()
                : args.nd4jConfigJson() != null ? config.optimizerEnabled() : null;
    }

    static void applyOptimizerProperties(ServingSubprocessArgs args, Nd4jEnvironmentConfig config) {
        Boolean optimizerEnabled = effectiveOptimizerEnabled(args, config);
        Boolean optimizerFp16 = args.optimizerFp16() != null ? args.optimizerFp16()
                : args.nd4jConfigJson() != null ? config.optimizerFp16() : null;
        if (optimizerEnabled != null) {
            System.setProperty(ND4JSystemProperties.OPTIMIZER_ENABLED, optimizerEnabled.toString());
        }
        if (optimizerFp16 != null) {
            System.setProperty(ND4JSystemProperties.OPTIMIZER_FP16, optimizerFp16.toString());
        }
    }

    private static Nd4jEnvironmentConfig initializeNd4j(ServingSubprocessArgs servingArgs) throws Exception {
        // Explicit malformed configuration is fatal; never replace requested limits with defaults.
        Nd4jEnvironmentConfig config = readNd4jEnvironmentConfig(servingArgs.nd4jConfigJson());

        // Apply pre-init diagnostics properties (DSP diagnostics, op timing, JavaCPP logger debug)
        // BEFORE Nd4j/libnd4j initializes so native DSP/JavaCPP logging actually activates.
        applyPreInitDiagnosticsProperties(servingArgs.nd4jConfigJson(), config);

        // Complete Nd4j/backend/native initialization before scanning and constructing
        // DifferentialFunction implementations. Op constructors access Nd4j; initializing
        // the registry first causes re-entrant, partial Nd4j initialization.
        Nd4j.scalar(0.0f);
        logger.info("Loaded ND4J backend: {}", Nd4j.getBackend().getClass().getSimpleName());

        // Apply full ND4J environment config (threads, memory, debug flags, etc.)
        applyNd4jEnvironmentConfig(Nd4j.getEnvironment(), config);

        // Safe only after Nd4j and NativeOps have completed initialization.
        DifferentialFunctionClassHolder.initInstance();

        // Apply Triton / LLM optimizations if available
        if (NativeOpsHolder.getInstance().getDeviceNativeOps().isTritonAvailable()) {
            logger.info("Triton available — applying optimal LLM config");
            Nd4j.getEnvironment().applyOptimalLLMConfig();
            setPropertyIfAbsent(ND4JSystemProperties.DSP_GRAPH_EXECUTION_MODE, "TRITON");
        } else {
            logger.info("Triton not available — applying basic LLM config");
            Nd4j.getEnvironment().applyBasicLLMConfig();
        }

        // Re-apply explicit troubleshooting toggles AFTER backend LLM presets so user-enabled
        // verbose/debug/tritonVerbose/DSP diagnostics are never silently cleared by presets.
        applyPostInitDiagnosticsOverrides(Nd4j.getEnvironment(), config);

        // Apply DSP / optimizer flags from args
        if (servingArgs.dspEnabled() != null && !servingArgs.dspEnabled()) {
            System.setProperty(ND4JSystemProperties.DSP_NO_FREEZE, "true");
        }
        // Multi-GPU is a supported serving topology: the native DSP migrator owns
        // cross-segment movement (peer copy, H2D staging, capacity-shift segment
        // rebind, host-staged non-peer failover) and the DeviceMemoryManager owns
        // cap enforcement with automatic admission. Multi-backend routing stays ON
        // by default; explicit args/system properties may still opt out.
        // Explicit args override JSON config; absent settings retain runtime defaults.
        applyOptimizerProperties(servingArgs, config);

        // Apply after backend presets, but before model loading. Explicit cap failures
        // must propagate and abort startup.
        applyDeviceMemoryLimits(Nd4j.getEnvironment(),
                Nd4j.getAffinityManager().getNumberOfDevices(), servingArgs.deviceMemoryLimitsBytes());
        logger.info("ND4J initialized: backend={}", Nd4j.getBackend().getClass().getSimpleName());
        return config;
    }

    static void applyDeviceMemoryLimits(Environment environment, int deviceCount, List<Long> requested) {
        if (requested == null) return;
        if (requested.isEmpty() || requested.size() != deviceCount) {
            throw new IllegalArgumentException("deviceMemoryLimitsBytes requires one limit for each of "
                    + deviceCount + " visible logical devices");
        }
        long[] effective = new long[deviceCount];
        // Validate every device before changing any limit. Never relax an existing ceiling.
        for (int device = 0; device < deviceCount; device++) {
            Long limit = requested.get(device);
            if (limit == null || limit <= 0) {
                throw new IllegalArgumentException("deviceMemoryLimitsBytes[" + device + "] must be positive");
            }
            long existing = environment.getDeviceLimit(device);
            effective[device] = existing > 0 ? Math.min(existing, limit) : limit;
            long allocated = environment.getDeviceCounter(device);
            if (allocated > effective[device]) {
                throw new IllegalStateException("Device " + device + " already has " + allocated
                        + " bytes allocated, exceeding requested ceiling " + effective[device]);
            }
        }
        for (int device = 0; device < deviceCount; device++) {
            environment.setDeviceLimit(device, effective[device]);
            // Some backends expose no-op limit setters: fail startup rather than serving uncapped.
            if (environment.getDeviceLimit(device) != effective[device]) {
                throw new IllegalStateException("Backend did not enforce memory ceiling for device " + device);
            }
            logger.info("Serving logical device {} memory ceiling: {} bytes", device, effective[device]);
        }
    }

    static void applyPreInitDiagnosticsProperties(String rawNd4jConfigJson, Nd4jEnvironmentConfig config) {
        String dspDiag = config != null && config.dspDiagnostics() != null
                ? config.dspDiagnostics().trim() : "";
        if (!dspDiag.isEmpty()) {
            setPropertyIfAbsent(ND4JSystemProperties.DSP_DIAGNOSTICS, dspDiag);
            String dspLevel = extractDspDiagnosticsLevel(rawNd4jConfigJson);
            setPropertyIfAbsent(ND4JSystemProperties.DSP_DIAGNOSTICS_LEVEL, dspLevel);
        }
        if (config != null && Boolean.TRUE.equals(config.opTiming())) {
            setPropertyIfAbsent(ND4JSystemProperties.OP_TIMING, "true");
        }
        if (config != null && Boolean.TRUE.equals(config.javacppLoggerDebug())) {
            setPropertyIfAbsent("org.bytedeco.javacpp.logger.debug", "true");
        }
    }

    private static String extractDspDiagnosticsLevel(String rawNd4jConfigJson) {
        if (rawNd4jConfigJson == null || rawNd4jConfigJson.isBlank()) {
            return "full";
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(rawNd4jConfigJson);
            if (root != null && root.has("dspDiagnosticsLevel") && !root.get("dspDiagnosticsLevel").isNull()) {
                String raw = root.get("dspDiagnosticsLevel").asText("").trim().toLowerCase();
                if ("summary".equals(raw) || "detailed".equals(raw) || "full".equals(raw)) {
                    return raw;
                }
            }
        } catch (IOException ignored) {
            // Fall back to full level so enabled DSP diagnostics emit to logs.
        }
        return "full";
    }

    static void applyServingLogLevel(String rawNd4jConfigJson) {
        String levelName = extractServingLogLevel(rawNd4jConfigJson);
        if (levelName == null || levelName.isBlank()) {
            levelName = System.getProperty("kompile.serving.logLevel", "").trim();
        }
        if (levelName.isBlank()) {
            return;
        }
        String upper = levelName.toUpperCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("ERROR", "WARN", "INFO", "DEBUG").contains(upper)) {
            return;
        }
        System.setProperty("kompile.serving.logLevel", upper);
        org.slf4j.ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        if (factory instanceof ch.qos.logback.classic.LoggerContext ctx) {
            ch.qos.logback.classic.Level target = ch.qos.logback.classic.Level.toLevel(upper, ch.qos.logback.classic.Level.WARN);
            for (String loggerName : List.of(
                    "org.eclipse.deeplearning4j",
                    "ai.kompile.app.llm",
                    "ai.kompile.app.subprocess",
                    "ai.kompile.modelmanager")) {
                ctx.getLogger(loggerName).setLevel(target);
            }
        }
    }

    private static String extractServingLogLevel(String rawNd4jConfigJson) {
        if (rawNd4jConfigJson == null || rawNd4jConfigJson.isBlank()) {
            return null;
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(rawNd4jConfigJson);
            if (root != null && root.has("servingLogLevel") && !root.get("servingLogLevel").isNull()) {
                String raw = root.get("servingLogLevel").asText("").trim();
                return raw.isEmpty() ? null : raw;
            }
        } catch (IOException ignored) {
            // Invalid config JSON will fail cleanly during ND4J init.
        }
        return null;
    }

    static void applyPostInitDiagnosticsOverrides(Environment environment, Nd4jEnvironmentConfig config) {
        if (environment == null || config == null) {
            return;
        }
        if (config.debug() != null) environment.setDebug(config.debug());
        if (config.verbose() != null) environment.setVerbose(config.verbose());
        if (config.tritonVerbose() != null) environment.setTritonVerbose(config.tritonVerbose());
        if (config.logNDArrayEvents() != null) environment.setLogNDArrayEvents(config.logNDArrayEvents());
        if (config.dspDiagnostics() != null && !config.dspDiagnostics().isBlank()) {
            try {
                Nd4j.framework.execution().environment().get().setDspDiagnostics(config.dspDiagnostics().trim());
                String dspLevel = System.getProperty(ND4JSystemProperties.DSP_DIAGNOSTICS_LEVEL, "full");
                Nd4j.framework.execution().environment().get().setDspDiagnosticsLevel(dspLevel);
                org.nd4j.autodiff.samediff.diagnostics.DspDiagnostics.initialize();
            } catch (Exception e) {
                logger.warn("Could not initialize native DSP diagnostics bridge: {}", e.getMessage());
            }
        }
        if (Boolean.TRUE.equals(config.opTiming())) {
            try {
                Nd4j.framework.profiling().enableOpTiming(false);
            } catch (Exception e) {
                logger.debug("Could not enable op timing via framework API: {}", e.getMessage());
            }
        }
    }

    static boolean applyProactiveMemoryPoolSoftLimit(NativeOps nativeOps, int softLimitPercent, int deviceCount) {
        if (nativeOps == null || softLimitPercent <= 0) {
            return false;
        }
        if (deviceCount <= 1) {
            logger.info("Skipping CudaMemoryPool proactive soft limit ({}%) on single-device host (devices={})",
                    softLimitPercent, deviceCount);
            return false;
        }
        nativeOps.setMemoryPoolSoftLimitPercent(softLimitPercent);
        logger.info("CudaMemoryPool soft limit set to {}% across {} devices", softLimitPercent, deviceCount);
        return true;
    }

    static void applyNd4jEnvironmentConfig(Environment environment, Nd4jEnvironmentConfig config) {
        if (config == null) return;
        // Configuration errors, especially rejected memory ceilings, must abort startup.
        if (config.enableBlas() != null) environment.setEnableBlas(config.enableBlas());
        if (config.helpersAllowed() != null) environment.allowHelpers(config.helpersAllowed());
        if (config.maxThreads() != null) environment.setMaxThreads(config.maxThreads());
        if (config.maxMasterThreads() != null) environment.setMaxMasterThreads(config.maxMasterThreads());
        if (config.debug() != null) environment.setDebug(config.debug());
        if (config.verbose() != null) environment.setVerbose(config.verbose());
        if (config.tritonVerbose() != null) environment.setTritonVerbose(config.tritonVerbose());
        if (config.logNDArrayEvents() != null) environment.setLogNDArrayEvents(config.logNDArrayEvents());
        if (config.maxPrimaryMemory() != null && config.maxPrimaryMemory() > 0)
            environment.setMaxPrimaryMemory(config.maxPrimaryMemory());
        if (config.maxSpecialMemory() != null && config.maxSpecialMemory() > 0)
            environment.setMaxSpecialMemory(config.maxSpecialMemory());
        if (config.maxDeviceMemory() != null && config.maxDeviceMemory() > 0)
            environment.setMaxDeviceMemory(config.maxDeviceMemory());
    }

    private static void setPropertyIfAbsent(String key, String value) {
        if (System.getProperty(key) == null) {
            System.setProperty(key, value);
        }
    }
}
