/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.project;

import ai.kompile.app.subprocess.SubprocessPlacement;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.ReusableResourcePool;
import ai.kompile.pipeline.serving.definition.PipelineDefinitionIdentity;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import ai.kompile.pipeline.serving.launcher.PipelineRuntimeSession;
import ai.kompile.pipeline.serving.launcher.PipelineSubprocessLauncher;
import ai.kompile.pipeline.serving.protocol.AudioStreamChunk;
import ai.kompile.pipeline.serving.protocol.PipelineRuntimeProtocol;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Long-lived stdio-MCP owner for reusable, isolated pipeline runtime processes.
 * Callers hold leases; they never resolve executables or own child processes directly.
 */
public final class PipelineRuntimeSupervisor {
    static final String IDLE_MILLIS_PROPERTY = "kompile.pipeline.runtime.pool.idleMs";
    static final String MAX_RUNTIMES_PROPERTY = "kompile.pipeline.runtime.pool.maxRuntimes";
    static final String PLACEMENT_PROPERTY = "kompile.pipeline.runtime.placement";
    private static final long DEFAULT_IDLE_MILLIS = 120_000L;
    private static final int DEFAULT_MAX_RUNTIMES = 2;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    record RuntimeKey(String definitionDigest,
                      String resolvedModels,
                      String runtimeRequirements,
                      String servingConfig) {
    }

    @FunctionalInterface
    interface RuntimeStarter {
        ManagedRuntime start(UnifiedPipelineDefinition definition) throws Exception;
    }

    interface ManagedRuntime extends AutoCloseable {
        RunningExecution start(Map<String, Object> input) throws Exception;
        default RunningExecution start(Map<String, Object> input,
                                       Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            return start(input);
        }
        default RunningExecution startStreaming(Map<String, Object> input,
                                                Consumer<PipelineRuntimeProtocol.Message> chunkListener,
                                                Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            return start(input, progress);
        }
        default RunningExecution startAudioStream(Map<String, Object> input,
                                                  Consumer<AudioStreamChunk> chunkConsumer,
                                                  Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            Consumer<PipelineRuntimeProtocol.Message> rawListener = chunkConsumer == null ? null : msg -> {
                if (AudioStreamChunk.isAudioChunk(msg)) {
                    chunkConsumer.accept(AudioStreamChunk.fromMessage(msg));
                }
            };
            return startStreaming(input, rawListener, progress);
        }
        default RunningExecution startBatch(java.util.List<Map<String, Object>> items,
                                            boolean continueOnError,
                                            Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            throw new UnsupportedOperationException("Batch execution is not supported by this runtime");
        }
        boolean isAlive();
        long pid();
        @Override void close();
    }

    /** A model execution controlled by the same stdio session that produced it. */
    public interface RunningExecution {
        Map<String, Object> await(Duration timeout) throws Exception;
        boolean cancel(Duration timeout);
        default boolean cancelCooperative(Duration timeout) {
            return cancel(timeout);
        }
    }

    private static final class SessionRuntime implements ManagedRuntime {
        private final PipelineRuntimeSession session;
        private volatile String watchdogId;

        private SessionRuntime(PipelineRuntimeSession session) {
            this.session = session;
        }

        @Override
        public RunningExecution start(Map<String, Object> input) throws Exception {
            return start(input, null);
        }

        @Override
        public RunningExecution start(Map<String, Object> input,
                                      Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            return wrap(session.start(input, progress));
        }

        @Override
        public RunningExecution startStreaming(Map<String, Object> input,
                                               Consumer<PipelineRuntimeProtocol.Message> chunkListener,
                                               Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            return wrap(session.startStreaming(input, chunkListener, progress));
        }

        @Override
        public RunningExecution startAudioStream(Map<String, Object> input,
                                                 Consumer<AudioStreamChunk> chunkConsumer,
                                                 Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            return wrap(session.startAudioStream(input, chunkConsumer, progress));
        }

        @Override
        public RunningExecution startBatch(java.util.List<Map<String, Object>> items,
                                           boolean continueOnError,
                                           Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            return wrap(session.startBatch(items, continueOnError, progress));
        }

        private RunningExecution wrap(PipelineRuntimeSession.Execution execution) {
            return new RunningExecution() {
                @Override
                public Map<String, Object> await(Duration timeout) throws Exception {
                    return execution.await(timeout);
                }

                @Override
                public boolean cancel(Duration timeout) {
                    return execution.cancel(timeout);
                }

                @Override
                public boolean cancelCooperative(Duration timeout) {
                    return execution.cancelCooperative(timeout);
                }
            };
        }

        @Override
        public boolean isAlive() {
            return session.isAlive();
        }

        @Override
        public long pid() {
            long pid = session.pid();
            registerWatchdog(pid);
            return pid;
        }

        /** Lazy: the pid is only knowable once the child has actually spawned. */
        private void registerWatchdog(long pid) {
            if (watchdogId == null && pid > 0) {
                synchronized (this) {
                    if (watchdogId == null) {
                        watchdogId = LocalSubprocessWatchdog.get().register(
                                "pipeline-runtime-" + pid, pid, "pipeline-runtime",
                                "pooled unified pipeline runtime child");
                    }
                }
            }
        }

        @Override
        public void close() {
            if (watchdogId != null) {
                LocalSubprocessWatchdog.get().deregister(watchdogId);
            }
            session.close();
        }
    }

    public static final class Lease implements AutoCloseable {
        private final ReusableResourcePool.Lease<ManagedRuntime> delegate;

        private Lease(ReusableResourcePool.Lease<ManagedRuntime> delegate) {
            this.delegate = delegate;
        }

        public Map<String, Object> execute(Map<String, Object> input, Duration timeout)
                throws Exception {
            return execute(input, timeout, null);
        }

        public Map<String, Object> execute(Map<String, Object> input, Duration timeout,
                                           Consumer<PipelineRuntimeProtocol.Message> progress)
                throws Exception {
            RunningExecution execution = start(input, progress);
            try {
                return execution.await(timeout);
            } catch (InterruptedException interrupted) {
                execution.cancel(Duration.ofSeconds(2));
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        }

        public RunningExecution start(Map<String, Object> input) throws Exception {
            return delegate.resource().start(input);
        }

        public RunningExecution start(Map<String, Object> input,
                                      Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            return delegate.resource().start(input, progress);
        }

        public RunningExecution startStreaming(Map<String, Object> input,
                                               Consumer<PipelineRuntimeProtocol.Message> chunkListener,
                                               Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            return delegate.resource().startStreaming(input, chunkListener, progress);
        }

        public RunningExecution startAudioStream(Map<String, Object> input,
                                                 Consumer<AudioStreamChunk> chunkConsumer,
                                                 Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            return delegate.resource().startAudioStream(input, chunkConsumer, progress);
        }

        public Map<String, Object> streamAudio(Map<String, Object> input,
                                               Duration timeout,
                                               Consumer<AudioStreamChunk> chunkConsumer,
                                               Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            RunningExecution execution = startAudioStream(input, chunkConsumer, progress);
            try {
                return execution.await(timeout);
            } catch (InterruptedException interrupted) {
                execution.cancelCooperative(Duration.ofSeconds(2));
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        }

        public Map<String, Object> executeBatch(java.util.List<Map<String, Object>> items,
                                                boolean continueOnError,
                                                Duration timeout) throws Exception {
            return executeBatch(items, continueOnError, timeout, null);
        }

        public Map<String, Object> executeBatch(java.util.List<Map<String, Object>> items,
                                                boolean continueOnError,
                                                Duration timeout,
                                                Consumer<PipelineRuntimeProtocol.Message> progress) throws Exception {
            RunningExecution execution = delegate.resource().startBatch(items, continueOnError, progress);
            try {
                return execution.await(timeout);
            } catch (InterruptedException interrupted) {
                execution.cancel(Duration.ofSeconds(2));
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        }

        public boolean isHealthy() {
            return delegate.isHealthy();
        }

        public long pid() {
            return delegate.resource().pid();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    private static final RuntimeStarter DEFAULT_STARTER = definition -> {
        PipelineSubprocessLauncher launcher = new PipelineSubprocessLauncher();
        SubprocessPlacement placement = resolvePlacement(definition);
        if (placement != null) {
            launcher.applyPlacement(placement);
        }
        return new SessionRuntime(launcher.launch(definition));
    };

    static SubprocessPlacement resolvePlacement(UnifiedPipelineDefinition definition) {
        String raw = null;
        if (definition != null && definition.getRuntimeRequirements() != null) {
            UnifiedPipelineDefinition.RuntimeRequirements req = definition.getRuntimeRequirements();
            Map<String, Object> opts = req.getOptions();
            if (opts != null) {
                Object explicit = opts.get("pipelinePlacement");
                if (explicit == null) {
                    explicit = opts.get("placement");
                }
                if (explicit != null) {
                    raw = String.valueOf(explicit).trim();
                }
            }
            if ((raw == null || raw.isEmpty()) && req.getBackend() != null && !req.getBackend().isBlank()) {
                String backend = req.getBackend().trim().toLowerCase(Locale.ROOT);
                String device = req.getDevice() == null ? "" : req.getDevice().trim();
                if ("cpu".equals(backend)) {
                    raw = "cpu";
                } else if ("gpu".equals(backend)) {
                    raw = device.isEmpty() ? "gpu" : "gpu:" + device;
                }
            }
        }
        if (raw == null || raw.isEmpty()) {
            raw = System.getProperty(PLACEMENT_PROPERTY, "inherit").trim();
        }
        String normalized = raw.toLowerCase(Locale.ROOT);
        if (normalized.isEmpty() || "inherit".equals(normalized) || "auto".equals(normalized)) {
            return null;
        }
        if ("cpu".equals(normalized)) {
            return SubprocessPlacement.cpu();
        }
        if ("gpu".equals(normalized)) {
            return SubprocessPlacement.gpu(0, 0L);
        }
        if (normalized.startsWith("gpu:")) {
            String[] parts = normalized.split(":");
            try {
                int device = Integer.parseInt(parts[1].trim());
                long maxBytes = parts.length >= 3 && !parts[2].trim().isEmpty()
                        ? Long.parseLong(parts[2].trim()) : 0L;
                return SubprocessPlacement.gpu(device, maxBytes);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
    private static volatile RuntimeStarter starter = DEFAULT_STARTER;

    private static final ReusableResourcePool<RuntimeKey, ManagedRuntime> POOL =
            new ReusableResourcePool<>(
                    "pipeline-runtime-pool",
                    PipelineRuntimeSupervisor::idleMillis,
                    PipelineRuntimeSupervisor::maxRuntimes,
                    runtime -> runtime != null && runtime.isAlive(),
                    ManagedRuntime::close);

    static {
        ai.kompile.cli.main.chat.SessionRestartLauncher.registerRestartCleanup(POOL::close);
        Runtime.getRuntime().addShutdownHook(new Thread(
                POOL::clear, "pipeline-runtime-pool-shutdown"));
    }

    private PipelineRuntimeSupervisor() {
    }

    public static Lease acquire(UnifiedPipelineDefinition definition, Duration timeout)
            throws Exception {
        Objects.requireNonNull(definition, "definition");
        RuntimeKey key = key(definition);
        long waitMillis = Math.max(1L, timeout.toMillis());
        return new Lease(POOL.acquire(key, () -> starter.start(definition), waitMillis));
    }

    public static Map<String, Object> execute(UnifiedPipelineDefinition definition,
                                              Map<String, Object> input,
                                              Duration timeout) throws Exception {
        return execute(definition, input, timeout, null);
    }

    public static Map<String, Object> execute(UnifiedPipelineDefinition definition,
                                              Map<String, Object> input,
                                              Duration timeout,
                                              Consumer<PipelineRuntimeProtocol.Message> progress)
            throws Exception {
        try (Lease runtime = acquire(definition, timeout)) {
            return runtime.execute(input, timeout, progress);
        }
    }

    /** Preserve subprocess diagnostics while providing the same shape for parent-side failures. */
    public static Map<String, Object> diagnostic(Throwable failure, String fallbackStage) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 16; depth++) {
            if (current instanceof PipelineRuntimeSession.RuntimeFailure runtimeFailure) {
                return runtimeFailure.diagnostic();
            }
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
        }
        return PipelineRuntimeProtocol.diagnostic(fallbackStage, failure);
    }

    static RuntimeKey key(UnifiedPipelineDefinition definition) {
        String digest = definition.getContentDigest();
        if (digest == null || digest.isBlank()) {
            digest = PipelineDefinitionIdentity.contentDigest(MAPPER, definition);
            definition.setContentDigest(digest);
        }
        return new RuntimeKey(
                digest,
                canonical(definition.getResolvedModels()),
                canonical(definition.getRuntimeRequirements()),
                canonical(definition.getServing()));
    }

    private static String canonical(Object value) {
        try {
            return MAPPER.writer()
                    .with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception e) {
            throw new IllegalArgumentException("Unable to identify pipeline runtime configuration", e);
        }
    }

    private static long idleMillis() {
        return longProperty(IDLE_MILLIS_PROPERTY, DEFAULT_IDLE_MILLIS);
    }

    private static int maxRuntimes() {
        return (int) Math.max(1L, longProperty(MAX_RUNTIMES_PROPERTY, DEFAULT_MAX_RUNTIMES));
    }

    private static long longProperty(String key, long fallback) {
        try {
            return Long.parseLong(System.getProperty(key, Long.toString(fallback)));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    static void setStarterForTests(RuntimeStarter replacement) {
        starter = replacement == null ? DEFAULT_STARTER : replacement;
        POOL.clear();
    }

    static void clearForTests() {
        POOL.clear();
        starter = DEFAULT_STARTER;
    }
}
