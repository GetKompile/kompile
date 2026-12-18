/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.cli.main.pipeline;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.project.ChatModelPipelineRunner;
import ai.kompile.cli.main.project.PipelineRuntimeSupervisor;
import ai.kompile.pipeline.serving.batch.BatchInputItem;
import ai.kompile.pipeline.serving.batch.BatchJobManifest;
import ai.kompile.pipeline.serving.batch.BatchJobStore;
import ai.kompile.pipeline.serving.batch.BatchPipelineRunner;
import ai.kompile.pipeline.serving.definition.PipelineDefinitionValidator;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import ai.kompile.pipeline.serving.registry.PipelineDefinitionStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Offline batch execution command ({@code kompile pipeline batch}) with durable
 * JSONL checkpointing and resume support.
 */
@CommandLine.Command(
        name = "batch",
        mixinStandardHelpOptions = true,
        description = "Run a pipeline in durable offline batch mode over a JSONL or JSON array input file.")
public class PipelineBatch implements Callable<Integer> {

    @CommandLine.Option(names = {"-p", "--pipeline"}, required = true,
            description = "Managed pipeline ID or path to a UnifiedPipelineDefinition JSON file.")
    private String pipelineRef;

    @CommandLine.Option(names = {"-i", "--input"}, required = true,
            description = "Path to input JSONL or JSON array file.")
    private Path inputFile;

    @CommandLine.Option(names = {"--batch-id"},
            description = "Optional batch job ID (supply the same ID with --resume to continue an interrupted run).")
    private String batchId;

    @CommandLine.Option(names = {"-o", "--output-dir"},
            description = "Directory for batch manifests and JSONL results (default: <project>/data/pipelines/batches).")
    private Path outputDir;

    @CommandLine.Option(names = {"--chunk-size"}, defaultValue = "16",
            description = "Items per checkpoint chunk (default: ${DEFAULT-VALUE}).")
    private int chunkSize;

    @CommandLine.Option(names = {"--resume"}, defaultValue = "false",
            description = "Skip customIds already marked SUCCEEDED in results.jsonl.")
    private boolean resume;

    @CommandLine.Option(names = {"--fail-fast"}, defaultValue = "false",
            description = "Abort the batch on the first item error instead of continuing.")
    private boolean failFast;

    @CommandLine.Option(names = {"--max-retries"}, defaultValue = "0",
            description = "Maximum retries per failed item (default: ${DEFAULT-VALUE}).")
    private int maxRetries;

    @CommandLine.Option(names = {"--timeout-minutes"}, defaultValue = "60",
            description = "Per-chunk/item execution timeout in minutes (default: ${DEFAULT-VALUE}).")
    private int timeoutMinutes;

    @Override
    public Integer call() throws Exception {
        try {
            return Executor.run(
                    pipelineRef, inputFile, batchId, outputDir,
                    chunkSize, resume, failFast, maxRetries, timeoutMinutes);
        } catch (NoClassDefFoundError missing) {
            System.err.println("Offline pipeline batch execution requires the pipeline-serving extension "
                    + "(install with: kompile install pipeline-serving). Missing class: " + missing.getMessage());
            return 1;
        }
    }

    /**
     * Kept in a separate nested class so {@link PipelineBatch} itself has no method signatures or
     * synthetic lambda methods referencing optional {@code kompile-pipeline-serving} types —
     * Picocli reflects {@code getDeclaredMethods()} on every registered subcommand during
     * {@code kompile --version} startup in the slim {@code cli-harness} distribution.
     */
    private static final class Executor {
        private static int run(String pipelineRef,
                               Path inputFile,
                               String batchId,
                               Path outputDir,
                               int chunkSize,
                               boolean resume,
                               boolean failFast,
                               int maxRetries,
                               int timeoutMinutes) throws Exception {
            ObjectMapper mapper = JsonUtils.standardMapper();
            Path projectRoot = KompileHome.resolvedProjectDirectory().toPath().toAbsolutePath().normalize();
            UnifiedPipelineDefinition definition = resolveDefinition(pipelineRef, projectRoot, mapper);
            List<BatchInputItem> items = BatchJobStore.loadInputItems(inputFile);

            BatchJobStore store = outputDir != null
                    ? new BatchJobStore(outputDir)
                    : BatchJobStore.forProject(projectRoot);
            BatchPipelineRunner runner = new BatchPipelineRunner(store);
            BatchPipelineRunner.Options options = new BatchPipelineRunner.Options(
                    batchId,
                    definition.getPipelineId(),
                    definition.getDefinitionVersion(),
                    inputFile.toAbsolutePath().normalize().toString(),
                    chunkSize,
                    !failFast,
                    maxRetries,
                    resume);

            Duration timeout = Duration.ofMinutes(Math.max(1, timeoutMinutes));
            AtomicBoolean cancelFlag = new AtomicBoolean(false);
            BatchJobManifest manifest;

            if (PipelineDefinitionValidator.isChatModel(definition)) {
                manifest = runner.run(items, options, item -> {
                    String text = ChatModelPipelineRunner.executeDefinition(
                            projectRoot, definition, item.input(), null, null);
                    return Map.of("text", text != null ? text : "", "execution", "CHAT_MODEL");
                }, cancelFlag, progress -> System.err.printf(
                        "Batch %s: %d/%d completed (%d failed)%n",
                        progress.getBatchId(), progress.getCompletedItems(),
                        progress.getTotalItems(), progress.getFailedItems()));
            } else {
                try (PipelineRuntimeSupervisor.Lease lease = PipelineRuntimeSupervisor.acquire(definition, timeout)) {
                    manifest = runner.run(items, options,
                            item -> lease.execute(item.input(), timeout),
                            cancelFlag,
                            progress -> System.err.printf(
                                    "Batch %s: %d/%d completed (%d failed)%n",
                                    progress.getBatchId(), progress.getCompletedItems(),
                                    progress.getTotalItems(), progress.getFailedItems()));
                }
            }

            System.out.println(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(manifest));
            return manifest.getStatus() == BatchJobManifest.Status.COMPLETED ? 0 : 1;
        }

        private static UnifiedPipelineDefinition resolveDefinition(
                String pipelineRef, Path projectRoot, ObjectMapper mapper) throws Exception {
            Path maybeFile = Path.of(pipelineRef);
            if (Files.isRegularFile(maybeFile)) {
                return mapper.readValue(maybeFile.toFile(), UnifiedPipelineDefinition.class);
            }
            PipelineDefinitionStore store = new PipelineDefinitionStore(
                    projectRoot.resolve("data/pipelines"), mapper);
            return store.active(pipelineRef).orElseThrow(() ->
                    new IllegalArgumentException("Unknown pipeline ID or file: " + pipelineRef));
        }
    }
}
