/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.pipeline.serving.batch;

import ai.kompile.pipeline.serving.launcher.PipelineRuntimeSession;
import ai.kompile.pipelines.framework.api.PipelineExecutor;
import ai.kompile.pipelines.framework.api.data.Data;
import ai.kompile.pipelines.framework.core.context.DefaultContext;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Durable offline batch processor for Kompile pipelines.
 *
 * <p>Reuses a single initialized {@link PipelineExecutor} or persistent
 * {@link PipelineRuntimeSession} across all records, checkpoints results to
 * {@code results.jsonl} / {@code errors.jsonl} after every chunk, supports
 * resuming interrupted runs by skipping already-succeeded {@code customId}s,
 * and honors cancellation and retry policies.</p>
 */
public final class BatchPipelineRunner {

    @FunctionalInterface
    public interface ItemExecutor {
        Map<String, Object> execute(BatchInputItem item) throws Exception;
    }

    public record Options(
            String batchId,
            String pipelineId,
            long definitionVersion,
            String inputPath,
            int chunkSize,
            boolean continueOnError,
            int maxRetries,
            boolean resume
    ) {
        public Options {
            batchId = (batchId == null || batchId.isBlank()) ? "batch-" + UUID.randomUUID() : batchId;
            pipelineId = (pipelineId == null || pipelineId.isBlank()) ? "unnamed-pipeline" : pipelineId;
            chunkSize = chunkSize <= 0 ? 16 : chunkSize;
            maxRetries = Math.max(0, maxRetries);
        }
    }

    private final BatchJobStore store;

    public BatchPipelineRunner(BatchJobStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    public static ItemExecutor fromPipelineExecutor(PipelineExecutor executor) {
        Objects.requireNonNull(executor, "executor");
        return item -> {
            Data input = Data.fromMap(item.input());
            Data output = executor.exec(input, new DefaultContext(input, item.customId()));
            return output != null ? output.toMap() : Map.of();
        };
    }

    public static ItemExecutor fromRuntimeSession(PipelineRuntimeSession session, Duration perItemTimeout) {
        Objects.requireNonNull(session, "session");
        Duration timeout = perItemTimeout != null ? perItemTimeout : Duration.ofMinutes(10);
        return item -> session.execute(item.input(), timeout);
    }

    /**
     * Run a batch offline job against a reusable {@link PipelineRuntimeSession} using
     * the subprocess {@code EXECUTE_BATCH} protocol in chunks with durable checkpointing.
     */
    public BatchJobManifest runWithSession(List<BatchInputItem> items,
                                           Options options,
                                           PipelineRuntimeSession session,
                                           Duration chunkTimeout,
                                           AtomicBoolean cancelFlag,
                                           Consumer<BatchJobManifest> progressListener) throws Exception {
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(session, "session");
        Duration timeout = chunkTimeout != null ? chunkTimeout : Duration.ofMinutes(30);

        Set<String> alreadyDone = options.resume() ? store.loadCompletedIds(options.batchId()) : Set.of();
        String now = Instant.now().toString();
        BatchJobManifest manifest = BatchJobManifest.builder()
                .batchId(options.batchId())
                .pipelineId(options.pipelineId())
                .definitionVersion(options.definitionVersion())
                .status(BatchJobManifest.Status.RUNNING)
                .inputPath(options.inputPath())
                .outputPath(store.resultsFile(options.batchId()).toString())
                .errorPath(store.errorsFile(options.batchId()).toString())
                .totalItems(items.size())
                .completedItems(alreadyDone.size())
                .failedItems(0)
                .skippedItems(alreadyDone.size())
                .chunkSize(options.chunkSize())
                .continueOnError(options.continueOnError())
                .maxRetries(options.maxRetries())
                .createdAt(now)
                .startedAt(now)
                .updatedAt(now)
                .build();
        store.saveManifest(manifest);
        notifyProgress(progressListener, manifest);

        List<BatchInputItem> pending = new ArrayList<>();
        for (BatchInputItem item : items) {
            if (!alreadyDone.contains(item.customId())) {
                pending.add(item);
            }
        }

        boolean aborted = false;
        for (int start = 0; start < pending.size(); start += options.chunkSize()) {
            if (isCancelled(cancelFlag)) {
                manifest.setStatus(BatchJobManifest.Status.CANCELLED);
                manifest.setUpdatedAt(Instant.now().toString());
                manifest.setCompletedAt(manifest.getUpdatedAt());
                store.saveManifest(manifest);
                notifyProgress(progressListener, manifest);
                return manifest;
            }
            int end = Math.min(pending.size(), start + options.chunkSize());
            List<BatchInputItem> chunk = pending.subList(start, end);
            List<Map<String, Object>> wireItems = new ArrayList<>(chunk.size());
            for (BatchInputItem item : chunk) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("customId", item.customId());
                entry.put("input", item.input());
                wireItems.add(entry);
            }

            Map<String, Object> chunkResponse = session.executeBatch(wireItems, options.continueOnError(), timeout);
            Object rawResults = chunkResponse.get("items");
            List<BatchItemResult> chunkResults = new ArrayList<>();
            if (rawResults instanceof List<?> list) {
                for (Object raw : list) {
                    if (raw instanceof Map<?, ?> map) {
                        String cid = String.valueOf(map.get("customId"));
                        String st = String.valueOf(map.get("status"));
                        @SuppressWarnings("unchecked")
                        Map<String, Object> out = map.get("output") instanceof Map<?, ?> m
                                ? (Map<String, Object>) m : null;
                        String err = map.get("error") != null ? String.valueOf(map.get("error")) : null;
                        long elapsed = map.get("elapsedMs") instanceof Number n ? n.longValue() : 0L;
                        BatchItemResult res = new BatchItemResult(
                                cid, st, out, err, elapsed, 1, Instant.now().toString());
                        chunkResults.add(res);
                        if (res.succeeded()) {
                            manifest.setCompletedItems(manifest.getCompletedItems() + 1);
                        } else {
                            manifest.setFailedItems(manifest.getFailedItems() + 1);
                            manifest.setLastError(err);
                            if (!options.continueOnError()) {
                                aborted = true;
                            }
                        }
                    }
                }
            }
            store.appendResults(options.batchId(), chunkResults);
            manifest.setUpdatedAt(Instant.now().toString());
            store.saveManifest(manifest);
            notifyProgress(progressListener, manifest);
            if (aborted) {
                break;
            }
        }

        finalizeManifest(manifest, cancelFlag);
        store.saveManifest(manifest);
        notifyProgress(progressListener, manifest);
        return manifest;
    }

    public BatchJobManifest run(List<BatchInputItem> items,
                                Options options,
                                ItemExecutor executor,
                                AtomicBoolean cancelFlag,
                                Consumer<BatchJobManifest> progressListener) throws Exception {
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(executor, "executor");

        Set<String> alreadyDone = options.resume() ? store.loadCompletedIds(options.batchId()) : Set.of();
        String now = Instant.now().toString();
        BatchJobManifest manifest = BatchJobManifest.builder()
                .batchId(options.batchId())
                .pipelineId(options.pipelineId())
                .definitionVersion(options.definitionVersion())
                .status(BatchJobManifest.Status.RUNNING)
                .inputPath(options.inputPath())
                .outputPath(store.resultsFile(options.batchId()).toString())
                .errorPath(store.errorsFile(options.batchId()).toString())
                .totalItems(items.size())
                .completedItems(alreadyDone.size())
                .failedItems(0)
                .skippedItems(alreadyDone.size())
                .chunkSize(options.chunkSize())
                .continueOnError(options.continueOnError())
                .maxRetries(options.maxRetries())
                .createdAt(now)
                .startedAt(now)
                .updatedAt(now)
                .build();
        store.saveManifest(manifest);
        notifyProgress(progressListener, manifest);

        List<BatchItemResult> chunkBuffer = new ArrayList<>(options.chunkSize());
        boolean stopEarly = false;

        for (BatchInputItem item : items) {
            if (alreadyDone.contains(item.customId())) {
                continue;
            }
            if (isCancelled(cancelFlag)) {
                break;
            }
            BatchItemResult result = executeWithRetry(item, executor, options.maxRetries());
            chunkBuffer.add(result);
            if (result.succeeded()) {
                manifest.setCompletedItems(manifest.getCompletedItems() + 1);
            } else {
                manifest.setFailedItems(manifest.getFailedItems() + 1);
                manifest.setLastError(result.error());
                if (!options.continueOnError()) {
                    stopEarly = true;
                }
            }
            if (chunkBuffer.size() >= options.chunkSize() || stopEarly) {
                store.appendResults(options.batchId(), chunkBuffer);
                chunkBuffer.clear();
                manifest.setUpdatedAt(Instant.now().toString());
                store.saveManifest(manifest);
                notifyProgress(progressListener, manifest);
            }
            if (stopEarly) {
                break;
            }
        }

        if (!chunkBuffer.isEmpty()) {
            store.appendResults(options.batchId(), chunkBuffer);
            chunkBuffer.clear();
        }
        finalizeManifest(manifest, cancelFlag);
        store.saveManifest(manifest);
        notifyProgress(progressListener, manifest);
        return manifest;
    }

    private BatchItemResult executeWithRetry(BatchInputItem item, ItemExecutor executor, int maxRetries) {
        long start = System.currentTimeMillis();
        int attempts = 0;
        Throwable lastFailure = null;
        while (attempts <= maxRetries) {
            attempts++;
            try {
                Map<String, Object> output = executor.execute(item);
                return new BatchItemResult(
                        item.customId(),
                        BatchItemResult.SUCCEEDED,
                        output != null ? output : Map.of(),
                        null,
                        System.currentTimeMillis() - start,
                        attempts,
                        Instant.now().toString());
            } catch (Throwable failure) {
                lastFailure = failure;
            }
        }
        String errMsg = lastFailure != null && lastFailure.getMessage() != null
                ? lastFailure.getMessage()
                : (lastFailure != null ? lastFailure.getClass().getSimpleName() : "Unknown batch item failure");
        return new BatchItemResult(
                item.customId(),
                BatchItemResult.FAILED,
                null,
                errMsg,
                System.currentTimeMillis() - start,
                attempts,
                Instant.now().toString());
    }

    private static void finalizeManifest(BatchJobManifest manifest, AtomicBoolean cancelFlag) {
        String doneAt = Instant.now().toString();
        manifest.setUpdatedAt(doneAt);
        manifest.setCompletedAt(doneAt);
        if (isCancelled(cancelFlag)) {
            manifest.setStatus(BatchJobManifest.Status.CANCELLED);
        } else if (manifest.getFailedItems() == 0) {
            manifest.setStatus(BatchJobManifest.Status.COMPLETED);
        } else if (manifest.getCompletedItems() > 0) {
            manifest.setStatus(BatchJobManifest.Status.PARTIAL_FAILURE);
        } else {
            manifest.setStatus(BatchJobManifest.Status.FAILED);
        }
    }

    private static boolean isCancelled(AtomicBoolean cancelFlag) {
        return (cancelFlag != null && cancelFlag.get()) || Thread.currentThread().isInterrupted();
    }

    private static void notifyProgress(Consumer<BatchJobManifest> listener, BatchJobManifest manifest) {
        if (listener != null) {
            listener.accept(manifest);
        }
    }
}
