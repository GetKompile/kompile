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

package ai.kompile.pipeline.serving.subprocess;

import ai.kompile.app.config.NativeLibraryResolver;
import ai.kompile.app.subprocess.SubprocessProtocolChannel;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import ai.kompile.pipeline.serving.protocol.PipelineRuntimeProtocol;
import ai.kompile.pipeline.serving.protocol.PipelineRuntimeProtocol.Message;
import ai.kompile.pipelines.framework.api.Pipeline;
import ai.kompile.pipelines.framework.api.PipelineExecutor;
import ai.kompile.pipelines.framework.api.context.Context;
import ai.kompile.pipelines.framework.api.context.PipelineCancellationToken;
import ai.kompile.pipelines.framework.api.context.PipelineProgressListener;
import ai.kompile.pipelines.framework.api.context.PipelineStreamListener;
import ai.kompile.pipelines.framework.api.data.Data;
import ai.kompile.pipelines.framework.core.context.DefaultContext;
import ai.kompile.pipelines.framework.core.data.serde.ObjectMappers;
import ai.kompile.utils.NativeImageInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.nd4j.common.config.ND4JSystemProperties;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Entry point for the pipeline serving subprocess.
 *
 * <p>This class follows the established subprocess pattern from IngestSubprocessMain
 * and TrainingSubprocessMain:</p>
 * <ol>
 *   <li>Write protocol lines to the channel the launcher set up and redirect System.out to
 *       System.err, so nothing else reaches the protocol stream</li>
 *   <li>Read PipelineServingSubprocessArgs from args[0] JSON file</li>
 *   <li>Deserialize and validate the pipeline</li>
 *   <li>Create its executor</li>
 *   <li>Serve reusable execution requests through the versioned stdio protocol</li>
 * </ol>
 */
public class PipelineServingSubprocessMain {

    private static final Logger log = LoggerFactory.getLogger(PipelineServingSubprocessMain.class);

    /*
     * JNI_OnLoad in the side-loaded JavaCPP bridge resolves this class through
     * FindClass. Keep an explicit class-literal edge so GraalVM retains it even
     * when a particular pipeline definition has no statically visible model step.
     */
    private static final Class<?> JAVACPP_LOADER_CLASS = org.bytedeco.javacpp.Loader.class;
    private static final String IMPORTER_CLASS_GRAPH_SCAN_RESOURCE = "sdx-classgraph-scan.json";

    // Protocol messages go to the channel the launcher set up, which native output written to
    // fd 1 can't reach, or to the original stdout when there is none. Opened BEFORE redirecting.
    private static final PrintStream ORIGINAL_STDOUT = SubprocessProtocolChannel.open(System.out);

    static {
        // Redirect System.out -> System.err so that all normal logging/prints go to stderr,
        // leaving the protocol stream exclusively for PIPELINE_RUNTIME: protocol lines.
        System.setOut(System.err);
    }

    public static void main(String[] args) {
        String failureStage = "BOOTSTRAP_NATIVE_RUNTIME";
        String pipelineId = null;
        try {
            if (JAVACPP_LOADER_CLASS == null) {
                throw new IllegalStateException("JavaCPP Loader is unavailable");
            }
            configureImporterClassGraphScan();
            NativeLibraryResolver.bootstrapModelExecutionOrThrow();
            if (args.length < 1) {
                throw new IllegalArgumentException(
                        "Usage: PipelineServingSubprocessMain <args-json-file>");
            }

            failureStage = "READ_DEFINITION";
            PipelineServingSubprocessArgs subprocessArgs =
                    PipelineServingSubprocessArgs.fromFile(Path.of(args[0]));

            ObjectMapper mapper = ObjectMappers.getJsonMapper();
            UnifiedPipelineDefinition definition = mapper.readValue(
                    subprocessArgs.pipelineDefinitionJson(),
                    UnifiedPipelineDefinition.class
            );
            pipelineId = definition.getPipelineId();

            failureStage = "INITIALIZE_PIPELINE";
            Pipeline pipeline = mapper.convertValue(definition.getPipelineSpec(), Pipeline.class);
            pipeline.validate();
            PipelineExecutor executor = pipeline.createExecutor();

            failureStage = "SERVE_RUNTIME";
            // The only execution contract is the persistent stdio runtime. It owns the executor.
            serveStdio(executor, mapper, definition);
            System.exit(0);

        } catch (Throwable t) {
            log.error("Pipeline subprocess fatal error during {}: {}", failureStage, t.getMessage(), t);
            try {
                PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                        PipelineRuntimeProtocol.error(null, pipelineId, failureStage, t));
            } catch (Exception ignored) {
                // The process exit remains the final failure signal if stdout is unavailable.
            }
            System.exit(1);
        }
    }

    private static void configureImporterClassGraphScan() {
        if (System.getProperty(ND4JSystemProperties.CLASS_GRAPH_SCAN_RESOURCES) != null) {
            return;
        }
        if (PipelineServingSubprocessMain.class.getResource(
                "/" + IMPORTER_CLASS_GRAPH_SCAN_RESOURCE) == null) {
            if (NativeImageInfo.isRunningInNativeImage()) {
                throw new IllegalStateException("Native pipeline runtime is missing "
                        + IMPORTER_CLASS_GRAPH_SCAN_RESOURCE);
            }
            return;
        }
        System.setProperty(ND4JSystemProperties.CLASS_GRAPH_SCAN_RESOURCES,
                IMPORTER_CLASS_GRAPH_SCAN_RESOURCE);
    }

    /** Persistent, reusable runtime controlled by the parent exclusively over stdio. */
    private static void serveStdio(PipelineExecutor initialExecutor,
                                   ObjectMapper mapper,
                                   UnifiedPipelineDefinition initialDefinition) throws Exception {
        AtomicReference<PipelineExecutor> executorRef = new AtomicReference<>(initialExecutor);
        AtomicReference<UnifiedPipelineDefinition> definitionRef =
                new AtomicReference<>(initialDefinition);
        ConcurrentHashMap<String, Future<?>> executions = new ConcurrentHashMap<>();
        ConcurrentHashMap<String, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();
        ExecutorService executionThread = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "pipeline-runtime-execution");
            thread.setDaemon(true);
            return thread;
        });

        PipelineRuntimeProtocol.write(ORIGINAL_STDOUT, PipelineRuntimeProtocol.message(
                PipelineRuntimeProtocol.READY, null, initialDefinition.getPipelineId(), Map.of(
                        "pid", ProcessHandle.current().pid(),
                        "protocolVersion", PipelineRuntimeProtocol.VERSION,
                        "definitionVersion", initialDefinition.getDefinitionVersion(),
                        "contentDigest", String.valueOf(initialDefinition.getContentDigest()))));

        try (BufferedReader input = new BufferedReader(new InputStreamReader(
                System.in, StandardCharsets.UTF_8))) {
            String line;
            boolean running = true;
            while (running && (line = input.readLine()) != null) {
                if (!line.startsWith(PipelineRuntimeProtocol.PREFIX)) continue;
                Message message;
                try {
                    message = PipelineRuntimeProtocol.decode(line);
                } catch (Exception invalid) {
                    PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                            PipelineRuntimeProtocol.error(null,
                                    definitionRef.get().getPipelineId(), invalid));
                    continue;
                }

                switch (message.type()) {
                    case PipelineRuntimeProtocol.EXECUTE -> {
                        String requestId = message.requestId();
                        if (requestId == null || requestId.isBlank()) {
                            PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                    PipelineRuntimeProtocol.error(null,
                                            definitionRef.get().getPipelineId(),
                                            new IllegalArgumentException("EXECUTE requires requestId")));
                            continue;
                        }
                        AtomicBoolean cancelFlag = new AtomicBoolean(false);
                        FutureTask<Void> future = new FutureTask<>(() -> {
                            long start = System.currentTimeMillis();
                            try {
                                PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                        PipelineRuntimeProtocol.message(PipelineRuntimeProtocol.PROGRESS,
                                                requestId, definitionRef.get().getPipelineId(),
                                                Map.of("phase", "EXECUTING", "percent", 0)));
                                Object rawInput = message.payload().get("input");
                                @SuppressWarnings("unchecked")
                                Map<String, Object> request = rawInput instanceof Map<?, ?> values
                                        ? (Map<String, Object>) values : Map.of();
                                Data data = Data.fromMap(withDefinitionContext(
                                        request, definitionRef.get()));
                                Context executionContext = new DefaultContext(data, requestId);
                                executionContext.put(PipelineCancellationToken.CONTEXT_KEY,
                                        (PipelineCancellationToken) () ->
                                                cancelFlag.get() || Thread.currentThread().isInterrupted());
                                executionContext.put(PipelineStreamListener.CONTEXT_KEY,
                                        (PipelineStreamListener) chunk -> {
                                            try {
                                                PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                                        PipelineRuntimeProtocol.message(
                                                                PipelineRuntimeProtocol.STREAM_CHUNK,
                                                                requestId,
                                                                definitionRef.get().getPipelineId(),
                                                                chunk.toMap()));
                                            } catch (Exception streamFailure) {
                                                log.warn("Unable to publish pipeline stream chunk for {}: {}",
                                                        requestId, streamFailure.getMessage());
                                            }
                                        });
                                executionContext.put(PipelineProgressListener.CONTEXT_KEY,
                                        (PipelineProgressListener) progress -> {
                                            try {
                                                PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                                        PipelineRuntimeProtocol.message(
                                                                PipelineRuntimeProtocol.PROGRESS,
                                                                requestId,
                                                                definitionRef.get().getPipelineId(),
                                                                progress.toMap()));
                                            } catch (Exception progressFailure) {
                                                log.warn("Unable to publish pipeline progress for {}: {}",
                                                        requestId, progressFailure.getMessage());
                                            }
                                        });
                                Data output = executorRef.get().exec(data, executionContext);
                                PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                        PipelineRuntimeProtocol.message(PipelineRuntimeProtocol.RESULT,
                                                requestId, definitionRef.get().getPipelineId(), Map.of(
                                                        "durationMs", System.currentTimeMillis() - start,
                                                        "output", output.toMap())));
                            } catch (Throwable failure) {
                                try {
                                    PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                            PipelineRuntimeProtocol.error(requestId,
                                                    definitionRef.get().getPipelineId(),
                                                    "EXECUTE_PIPELINE", failure));
                                } catch (Exception ignored) {
                                }
                            }
                            return null;
                        }) {
                            @Override
                            protected void done() {
                                executions.remove(requestId, this);
                                cancelFlags.remove(requestId, cancelFlag);
                            }
                        };
                        Future<?> previous = executions.putIfAbsent(requestId, future);
                        if (previous != null) {
                            PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                    PipelineRuntimeProtocol.error(requestId,
                                            definitionRef.get().getPipelineId(),
                                            new IllegalArgumentException(
                                                    "Duplicate execution requestId " + requestId)));
                        } else {
                            cancelFlags.put(requestId, cancelFlag);
                            executionThread.execute(future);
                        }
                    }
                    case PipelineRuntimeProtocol.EXECUTE_BATCH -> {
                        String requestId = message.requestId();
                        if (requestId == null || requestId.isBlank()) {
                            PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                    PipelineRuntimeProtocol.error(null,
                                            definitionRef.get().getPipelineId(),
                                            new IllegalArgumentException("EXECUTE_BATCH requires requestId")));
                            continue;
                        }
                        FutureTask<Void> future = new FutureTask<>(() -> {
                            long batchStart = System.currentTimeMillis();
                            try {
                                Object rawItems = message.payload().get("items");
                                if (!(rawItems instanceof java.util.List<?> itemList)) {
                                    throw new IllegalArgumentException("EXECUTE_BATCH requires 'items' list");
                                }
                                boolean continueOnError = !Boolean.FALSE.equals(message.payload().get("continueOnError"));
                                int total = itemList.size();
                                int completed = 0;
                                int failed = 0;
                                java.util.List<Map<String, Object>> results = new java.util.ArrayList<>(total);

                                for (int idx = 0; idx < total; idx++) {
                                    if (Thread.currentThread().isInterrupted()) {
                                        throw new InterruptedException("Batch execution cancelled at item " + idx);
                                    }
                                    Object rawEntry = itemList.get(idx);
                                    String customId = "item-" + (idx + 1);
                                    Map<String, Object> itemInput = Map.of();
                                    if (rawEntry instanceof Map<?, ?> entryMap) {
                                        if (entryMap.get("customId") != null) {
                                            customId = String.valueOf(entryMap.get("customId"));
                                        } else if (entryMap.get("id") != null) {
                                            customId = String.valueOf(entryMap.get("id"));
                                        }
                                        Object inner = entryMap.get("input");
                                        if (inner instanceof Map<?, ?> innerMap) {
                                            @SuppressWarnings("unchecked")
                                            Map<String, Object> typed = (Map<String, Object>) innerMap;
                                            itemInput = typed;
                                        } else {
                                            @SuppressWarnings("unchecked")
                                            Map<String, Object> typed = (Map<String, Object>) entryMap;
                                            itemInput = typed;
                                        }
                                    }
                                    long itemStart = System.currentTimeMillis();
                                    Map<String, Object> itemResult = new LinkedHashMap<>();
                                    itemResult.put("customId", customId);
                                    try {
                                        Data data = Data.fromMap(withDefinitionContext(itemInput, definitionRef.get()));
                                        Context executionContext = new DefaultContext(data, requestId + ":" + customId);
                                        Data output = executorRef.get().exec(data, executionContext);
                                        itemResult.put("status", "SUCCEEDED");
                                        itemResult.put("output", output.toMap());
                                        itemResult.put("elapsedMs", System.currentTimeMillis() - itemStart);
                                        completed++;
                                    } catch (Throwable itemFailure) {
                                        failed++;
                                        itemResult.put("status", "FAILED");
                                        itemResult.put("error", itemFailure.getMessage() != null
                                                ? itemFailure.getMessage()
                                                : itemFailure.getClass().getSimpleName());
                                        itemResult.put("elapsedMs", System.currentTimeMillis() - itemStart);
                                        results.add(itemResult);
                                        PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                                PipelineRuntimeProtocol.message(PipelineRuntimeProtocol.PROGRESS,
                                                        requestId, definitionRef.get().getPipelineId(), Map.of(
                                                                "phase", "BATCH_ITEM",
                                                                "itemIndex", idx,
                                                                "totalItems", total,
                                                                "customId", customId,
                                                                "status", "FAILED",
                                                                "percent", total == 0 ? 100 : ((idx + 1) * 100 / total))));
                                        if (!continueOnError) {
                                            break;
                                        }
                                        continue;
                                    }
                                    results.add(itemResult);
                                    PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                            PipelineRuntimeProtocol.message(PipelineRuntimeProtocol.PROGRESS,
                                                    requestId, definitionRef.get().getPipelineId(), Map.of(
                                                            "phase", "BATCH_ITEM",
                                                            "itemIndex", idx,
                                                            "totalItems", total,
                                                            "customId", customId,
                                                            "status", "SUCCEEDED",
                                                            "percent", total == 0 ? 100 : ((idx + 1) * 100 / total))));
                                }

                                Map<String, Object> batchOutput = new LinkedHashMap<>();
                                batchOutput.put("total", total);
                                batchOutput.put("completed", completed);
                                batchOutput.put("failed", failed);
                                batchOutput.put("items", results);
                                PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                        PipelineRuntimeProtocol.message(PipelineRuntimeProtocol.RESULT,
                                                requestId, definitionRef.get().getPipelineId(), Map.of(
                                                        "durationMs", System.currentTimeMillis() - batchStart,
                                                        "output", batchOutput)));
                            } catch (Throwable failure) {
                                try {
                                    PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                            PipelineRuntimeProtocol.error(requestId,
                                                    definitionRef.get().getPipelineId(),
                                                    "EXECUTE_BATCH", failure));
                                } catch (Exception ignored) {
                                }
                            }
                            return null;
                        }) {
                            @Override
                            protected void done() {
                                executions.remove(requestId, this);
                            }
                        };
                        Future<?> previous = executions.putIfAbsent(requestId, future);
                        if (previous != null) {
                            PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                    PipelineRuntimeProtocol.error(requestId,
                                            definitionRef.get().getPipelineId(),
                                            new IllegalArgumentException(
                                                    "Duplicate execution requestId " + requestId)));
                        } else {
                            executionThread.execute(future);
                        }
                    }
                    case PipelineRuntimeProtocol.CANCEL -> {
                        String target = String.valueOf(message.payload().get("targetRequestId"));
                        boolean cooperative = Boolean.TRUE.equals(message.payload().get("cooperative"));
                        AtomicBoolean flag = cancelFlags.get(target);
                        if (flag != null) {
                            flag.set(true);
                        }
                        boolean cancelled;
                        if (cooperative) {
                            cancelled = flag != null || executions.containsKey(target);
                        } else {
                            Future<?> future = executions.remove(target);
                            cancelFlags.remove(target);
                            cancelled = (future != null && future.cancel(true)) || flag != null;
                        }
                        PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                PipelineRuntimeProtocol.message(PipelineRuntimeProtocol.CANCELLED,
                                        message.requestId(), definitionRef.get().getPipelineId(),
                                        Map.of("targetRequestId", target,
                                                "cancelled", cancelled,
                                                "cooperative", cooperative)));
                    }
                    case PipelineRuntimeProtocol.HEALTH ->
                            PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                    PipelineRuntimeProtocol.message(PipelineRuntimeProtocol.HEALTHY,
                                            message.requestId(), definitionRef.get().getPipelineId(), Map.of(
                                                    "pid", ProcessHandle.current().pid(),
                                                    "activeExecutions", executions.size())));
                    case PipelineRuntimeProtocol.RESET -> {
                        cancelAll(executions, cancelFlags);
                        install(executorRef, pipeline(definitionRef.get(), mapper).createExecutor());
                        PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                PipelineRuntimeProtocol.message(PipelineRuntimeProtocol.RESET_DONE,
                                        message.requestId(), definitionRef.get().getPipelineId(), Map.of()));
                    }
                    case PipelineRuntimeProtocol.LOAD_PIPELINE -> {
                        if (!executions.isEmpty()) {
                            PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                    PipelineRuntimeProtocol.error(message.requestId(),
                                            definitionRef.get().getPipelineId(),
                                            new IllegalStateException(
                                                    "Cannot load a pipeline while executions are active")));
                            continue;
                        }
                        Object value = message.payload().get("definition");
                        UnifiedPipelineDefinition loaded = mapper.convertValue(
                                value, UnifiedPipelineDefinition.class);
                        install(executorRef, pipeline(loaded, mapper).createExecutor());
                        definitionRef.set(loaded);
                        PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                PipelineRuntimeProtocol.message(PipelineRuntimeProtocol.LOADED,
                                        message.requestId(), loaded.getPipelineId(), Map.of(
                                                "definitionVersion", loaded.getDefinitionVersion(),
                                                "contentDigest", String.valueOf(loaded.getContentDigest()))));
                    }
                    case PipelineRuntimeProtocol.UNLOAD -> {
                        cancelAll(executions, cancelFlags);
                        PipelineExecutor current = executorRef.getAndSet(null);
                        if (current != null) current.close();
                        PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                PipelineRuntimeProtocol.message(PipelineRuntimeProtocol.UNLOADED,
                                        message.requestId(), definitionRef.get().getPipelineId(), Map.of()));
                    }
                    case PipelineRuntimeProtocol.SHUTDOWN -> {
                        PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                                PipelineRuntimeProtocol.message(PipelineRuntimeProtocol.SHUTDOWN_COMPLETE,
                                        message.requestId(), definitionRef.get().getPipelineId(), Map.of()));
                        running = false;
                    }
                    default -> PipelineRuntimeProtocol.write(ORIGINAL_STDOUT,
                            PipelineRuntimeProtocol.error(message.requestId(),
                                    definitionRef.get().getPipelineId(),
                                    new IllegalArgumentException(
                                            "Unsupported runtime message type " + message.type())));
                }
            }
        } finally {
            cancelAll(executions, cancelFlags);
            executionThread.shutdownNow();
            PipelineExecutor current = executorRef.getAndSet(null);
            if (current != null) current.close();
        }
    }

    private static Pipeline pipeline(UnifiedPipelineDefinition definition, ObjectMapper mapper) {
        Pipeline pipeline = mapper.convertValue(definition.getPipelineSpec(), Pipeline.class);
        pipeline.validate();
        return pipeline;
    }

    private static void cancelAll(ConcurrentHashMap<String, Future<?>> executions,
                                  ConcurrentHashMap<String, AtomicBoolean> cancelFlags) {
        cancelFlags.values().forEach(flag -> flag.set(true));
        cancelFlags.clear();
        executions.values().forEach(future -> future.cancel(true));
        executions.clear();
    }

    /** Makes {@code replacement} current and closes the one it replaces, if any: UNLOAD leaves none. */
    static <T extends AutoCloseable> void install(AtomicReference<T> current, T replacement) throws Exception {
        T previous = current.getAndSet(replacement);
        if (previous != null) previous.close();
    }

    static Map<String, Object> withDefinitionContext(
            Map<String, Object> request,
            UnifiedPipelineDefinition definition) {
        Map<String, Object> input = new LinkedHashMap<>();
        if (request != null) {
            input.putAll(request);
        }
        if (definition == null) {
            return input;
        }
        if (definition.getModelSetId() != null && !definition.getModelSetId().isBlank()) {
            input.put("modelSetId", definition.getModelSetId());
        }
        if (definition.getModelBindings() != null && !definition.getModelBindings().isEmpty()) {
            input.put("modelBindings", definition.getModelBindings());
        }
        if (definition.getResolvedModels() != null && !definition.getResolvedModels().isEmpty()) {
            input.put("resolvedModels", definition.getResolvedModels());
        }
        return input;
    }
}
