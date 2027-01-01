/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.web.SdxWebModelRunner;
import ai.kompile.cli.main.sync.PeerModelClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * Manage local models (HuggingFace search/download, cached inventory, persistent
 * local model server start/stop, and peer-hosted model discovery) from both minimal
 * {@code cli-harness} and full installations.
 */
@CommandLine.Command(
        name = "local-models",
        aliases = {"local-model"},
        mixinStandardHelpOptions = true,
        description = "Manage local models, catalog artifacts, HuggingFace downloads, serving, and model workflows (finetune, abliterate, align, distill, peft, optimize, evaluate).")
public final class LocalModelsCommand implements Callable<Integer> {

    @CommandLine.Parameters(index = "0", arity = "0..1", defaultValue = "status",
            description = "Action: status | list | search | inspect | download | bootstrap | presets | select | register | workflows | finetune | abliterate | align | distill | peft-create | peft-merge | optimize | pretrain | evaluate | jobs | job | cancel-job | start | stop | restart | remove | config | diagnostics | adapters | peers")
    private String action;

    @CommandLine.Parameters(index = "1", arity = "0..1",
            description = "Query (for search), HuggingFace repo id (for inspect/download), slot name (for select), model id (for start/stop/remove/config), or peer name (for peers).")
    private String target;

    @CommandLine.Parameters(index = "2", arity = "0..1",
            description = "For select: model reference (owner/model, local path, active-provider, or none).")
    private String secondTarget;

    @CommandLine.Option(names = "--gguf-only", negatable = true, defaultValue = "true",
            description = "For search: filter HuggingFace results to GGUF-ready repos (default: true; pass --no-gguf-only for all).")
    private boolean ggufOnly = true;

    @CommandLine.Option(names = "--limit", defaultValue = "20",
            description = "For search: maximum results (1-50). Default: ${DEFAULT-VALUE}")
    private int limit = 20;

    @CommandLine.Option(names = "--revision",
            description = "For inspect/download: optional HuggingFace branch, tag, or commit.")
    private String revision;

    @CommandLine.Option(names = {"--quant", "--quantization"},
            description = "For download: explicit quantization or file path to download (e.g. UD-Q2_K_XL, Q4_K_M, UD-IQ1_S).")
    private String quant;

    @CommandLine.Option(names = "--host", defaultValue = "127.0.0.1",
            description = "For start: bind host (default: 127.0.0.1).")
    private String host = "127.0.0.1";

    @CommandLine.Option(names = "--port",
            description = "For start: optional port (default: ephemeral free port, or 8091 with --via-staging).")
    private Integer port;

    @CommandLine.Option(names = "--via-staging",
            description = "For start: delegate serving to kompile-model-staging on :8090 instead of standalone ServingSubprocessMain.")
    private boolean viaStaging;

    @CommandLine.Option(names = "--export-dir",
            description = "For web-package / web-serve: raw sdxExportWebPlan output directory containing plan.bin.")
    private String webExportDir;

    @CommandLine.Option(names = "--source-sdz",
            description = "For web-package / web-serve: optional source .sdz archive carrying .sdnb weight shards.")
    private String webSourceSdz;

    @CommandLine.Option(names = "--open",
            description = "For web-serve: open the self-contained browser WebGPU runner URL automatically.")
    private boolean openBrowser;

    @CommandLine.Option(names = "--allow-f16",
            description = "For web-compile: allow WebGPU shader-f16 extension in exported SPIR-V kernels.")
    private boolean webAllowF16;

    @CommandLine.Option(names = "--allow-subgroups",
            description = "For web-compile: allow WebGPU subgroups extension in exported SPIR-V kernels.")
    private boolean webAllowSubgroups;

    @CommandLine.Option(names = "--max-prefill",
            description = "For start/config: maxPrefillLength token limit (e.g. 16384, 16k, 0, or 'auto').")
    private String maxPrefill;

    @CommandLine.Option(names = "--max-kv-cache",
            description = "For start/config: maxKvCacheLength token limit (e.g. 32768, 32k, 0, or 'auto').")
    private String maxKvCache;

    @CommandLine.Option(names = "--prefill-chunk",
            description = "For start/config: prefillChunkSize token limit (e.g. 2048, 1024, 0 for monolithic, or 'auto').")
    private String prefillChunk;

    @CommandLine.Option(names = "--max-streams",
            description = "For config: maxStreams concurrent continuous-batching slots (e.g. 4, 8, or 'auto').")
    private String maxStreams;

    @CommandLine.Option(names = "--paged-kv-block-size",
            description = "For config: tokens per physical paged KV block (e.g. 64, 32, or 'auto').")
    private String pagedKvBlockSize;

    @CommandLine.Option(names = "--fail-closed-admission",
            description = "For config: enforce fail-closed pre-allocation memory admission (on | off | auto).")
    private String failClosedAdmission;

    @CommandLine.Option(names = "--decode-pipeline-depth",
            description = "For config: pipelined decode feedback depth (e.g. 1, 2, or 'auto').")
    private String decodePipelineDepth;

    @CommandLine.Option(names = "--paged-kv-attention",
            description = "For config: enable paged KV attention graphs for GGUF imports (on | off | auto).")
    private String pagedKvAttention;

    @CommandLine.Option(names = "--max-queue-depth",
            description = "For config: max queued requests before HTTP 429 backpressure (e.g. 16, 0 for unbounded, or 'auto').")
    private String maxQueueDepth;

    @CommandLine.Option(names = "--ngram-speculation",
            description = "For config: enable zero-VRAM N-gram speculative drafting (on | off | auto).")
    private String ngramSpeculation;

    @CommandLine.Option(names = "--kv-preemption",
            description = "For config: enable KV-pressure preemption for active streams (on | off | auto).")
    private String kvPreemption;

    @CommandLine.Option(names = "--kv-host-swap",
            description = "For config: swap preempted KV blocks to pinned host RAM instead of recomputing (on | off | auto).")
    private String kvHostSwap;

    @CommandLine.Option(names = "--persistent-prefix-cache",
            description = "For config: keep idle prefix blocks in persistent LRU pool across turns (on | off | auto).")
    private String persistentPrefixCache;

    @CommandLine.Option(names = "--kv-cache-quant",
            description = "For config: cold persistent KV prefix quantization format (INT8 | FP8 | INT4 | off | auto).")
    private String kvCacheQuantFormat;

    @CommandLine.Option(names = "--active-kv-quant",
            description = "For config: active paged KV pool quantization format (INT8 | FP8 | INT4 | off | auto).")
    private String activeKvQuantFormat;

    @CommandLine.Option(names = "--async-detok",
            description = "For config: decouple UTF-8 detokenization onto a background thread (on | off | auto).")
    private String asyncDetokenization;

    @CommandLine.Option(names = "--runtime-lora-hooks",
            description = "For config: emit in-graph per-layer Q/K/V runtime LoRA hooks in paged decode graph (on | off | auto).")
    private String runtimeLoraHooks;

    @CommandLine.Option(names = "--idle-unload-minutes",
            description = "For config: minutes of inactivity before auto-unloading a local model (0 = never, e.g. 10, or 'auto').")
    private String idleUnloadMinutes;

    @CommandLine.Option(names = "--max-resident-servers",
            description = "For config: maximum local models kept loaded concurrently before auto-evicting the oldest (default: 1, or 'auto').")
    private String maxResidentServers;

    @CommandLine.Option(names = {"--max-output-tokens", "--max-new-tokens"},
            description = "For config: default max output tokens per turn (e.g. 8192, 16k, or 'auto').")
    private String maxNewTokens;

    @CommandLine.Option(names = "--speculative-drafter",
            description = "For config: speculative decoding drafter (AUTO | MTP_AUTO | MTP | NGRAM | DRAFT | NONE | default).")
    private String speculativeDrafter;

    @CommandLine.Option(names = "--max-speculative-tokens",
            description = "For config: speculative draft window width K (0..16, or 'auto'/'default').")
    private String maxSpeculativeTokens;

    @CommandLine.Option(names = "--draft-model",
            description = "For config: local model ID or path to draft decoder for DRAFT/AUTO speculation (or 'none').")
    private String draftModelPath;

    @CommandLine.Option(names = "--mtp-head",
            description = "For config: local model ID or path to external sidecar MTP / EAGLE-1/2 / EAGLE-3 predictor head (SafeTensors dir/file or .gguf, or 'none').")
    private String mtpHeadPath;

    @CommandLine.Option(names = "--decode-strategy",
            description = "For config: decode strategy override (AUTO | GREEDY | SAMPLE | SPECULATIVE | default).")
    private String decodeStrategy;

    @CommandLine.Option(names = "--adapter-id",
            description = "For adapters: runtime LoRA adapter identifier to hot-load.")
    private String adapterId;

    @CommandLine.Option(names = "--adapter-path",
            description = "For adapters: path to PEFT SafeTensors LoRA adapter directory.")
    private String adapterPath;

    @CommandLine.Option(names = "--unload-adapter",
            description = "For adapters: runtime LoRA adapter identifier to hot-unload.")
    private String unloadAdapterId;

    @CommandLine.Option(names = "--reset",
            description = "For config/diagnostics: reset overrides back to defaults.")
    private boolean resetConfig;

    @CommandLine.Option(names = "--dsp-diagnostics",
            description = "For diagnostics: ND4J DSP diagnostic categories (e.g. ALL, GRAPH_REPLAY,SEGMENT, EXECUTE,TIMING, or empty/'off').")
    private String dspDiagnostics;

    @CommandLine.Option(names = "--dsp-level",
            description = "For diagnostics: DSP diagnostic verbosity level (summary | detailed | full).")
    private String dspLevel;

    @CommandLine.Option(names = "--op-timing",
            description = "For diagnostics: enable/disable ND4J op timing (true/false).")
    private Boolean opTiming;

    @CommandLine.Option(names = "--triton-verbose",
            description = "For diagnostics: enable/disable Triton verbose compiler/execution logs (true/false).")
    private Boolean tritonVerbose;

    @CommandLine.Option(names = "--debug",
            description = "For diagnostics: enable/disable ND4J debug mode (true/false).")
    private Boolean nd4jDebug;

    @CommandLine.Option(names = "--verbose",
            description = "For diagnostics: enable/disable ND4J verbose mode (true/false).")
    private Boolean nd4jVerbose;

    @CommandLine.Option(names = "--javacpp-debug",
            description = "For diagnostics: enable/disable JavaCPP native loader debug logging (true/false).")
    private Boolean javacppDebug;

    @CommandLine.Option(names = "--log-level",
            description = "For diagnostics: serving subprocess Java/SLF4J log level (WARN | INFO | DEBUG | ERROR).")
    private String servingLogLevel;

    @CommandLine.Option(names = "--timeout", defaultValue = "180",
            description = "For start: startup readiness timeout in seconds. Default: ${DEFAULT-VALUE}")
    private int timeoutSeconds = 180;

    @CommandLine.Option(names = "--yes",
            description = "Confirm destructive actions such as remove.")
    private boolean yes;

    @CommandLine.Option(names = "--workspace",
            description = "For status/presets/bootstrap/select: workspace directory containing config/model-presets.json (default: current directory).")
    private Path workspace;

    @CommandLine.Option(names = "--preset",
            description = "For status/presets/bootstrap/select: explicit path to a model-presets.json file.")
    private Path presetFile;

    @CommandLine.Option(names = "--scope", defaultValue = "shared",
            description = "For bootstrap: storage scope (shared | workspace). Default: ${DEFAULT-VALUE}")
    private String scope = "shared";

    @CommandLine.Option(names = "--slot",
            description = "For bootstrap: specific slot name(s) to bootstrap (repeatable).")
    private java.util.List<String> slots = new java.util.ArrayList<>();

    @CommandLine.Option(names = "--all",
            description = "For bootstrap: include optional slots in addition to bootstrapByDefault slots.")
    private boolean includeAll;

    @CommandLine.Option(names = "--dry-run",
            description = "For bootstrap: inspect remote metadata and plan downloads without writing files.")
    private boolean dryRun;

    @CommandLine.Option(names = "--force",
            description = "For bootstrap: re-acquire even if a slot already appears ready on disk.")
    private boolean force;

    @CommandLine.Option(names = "--convert", negatable = true, defaultValue = "true",
            description = "For bootstrap: auto-convert ONNX/SafeTensors to SameDiff when local-runtime is installed (use --no-convert to skip).")
    private boolean autoConvert = true;

    @CommandLine.Option(names = "--json",
            description = "Emit machine-readable JSON output.")
    private boolean json;

    @CommandLine.Option(names = "--progress-jsonl",
            description = "For download/workflows: stream newline-delimited JSON progress events to stdout followed by a final complete/error event.")
    private boolean progressJsonl;

    // ── Workflow & Local Model Catalog Options ────────────────────────────────

    @CommandLine.Option(names = {"-o", "--output", "--as"},
            description = "For workflows/register: output model id in the local model catalog.")
    private String outputModelId;

    @CommandLine.Option(names = "--base-model",
            description = "For register: optional base model id to inherit companion tokenizer/config files from.")
    private String baseModelId;

    @CommandLine.Option(names = "--workflow",
            description = "For register: workflow lineage tag (e.g. FINETUNE, ABLITERATION, LORA, ALIGNMENT, IMPORTED).")
    private String workflowTag;

    @CommandLine.Option(names = "--dataset",
            description = "For finetune/align/distill/pretrain/evaluate: path to JSONL/CSV/text dataset.")
    private String datasetPath;

    @CommandLine.Option(names = "--from-sessions",
            description = "For finetune: export Kompile chat sessions ('all' or a session id) as the training dataset.")
    private String fromSessions;

    @CommandLine.Option(names = "--peft",
            description = "For finetune/align/peft-create: FULL | LORA | QLORA | DORA | ADALORA | DYLORA | IA3 | PROMPT_TUNING | PREFIX_TUNING.")
    private String peftType;

    @CommandLine.Option(names = "--rank",
            description = "For LoRA/PEFT workflows: adapter rank r (default: 8).")
    private Integer loraRank;

    @CommandLine.Option(names = "--alpha",
            description = "For LoRA/PEFT or distillation: LoRA alpha or distillation loss alpha.")
    private Double alphaParam;

    @CommandLine.Option(names = "--merge", negatable = true, defaultValue = "true",
            description = "For PEFT fine-tuning: merge adapter into a standalone catalog model (use --no-merge for adapter-only).")
    private boolean mergeAdapter = true;

    @CommandLine.Option(names = "--adapter-only",
            description = "For register/finetune: mark output as a non-standalone PEFT adapter.")
    private boolean adapterOnly;

    @CommandLine.Option(names = "--epochs",
            description = "For training/alignment/distillation/pretrain: number of epochs.")
    private Integer epochs;

    @CommandLine.Option(names = "--batch-size",
            description = "For training/alignment/distillation/pretrain: mini-batch size.")
    private Integer batchSize;

    @CommandLine.Option(names = "--lr",
            description = "For training/alignment/distillation/pretrain: learning rate.")
    private Double learningRate;

    @CommandLine.Option(names = "--optimizer",
            description = "For training: optimizer (adam | sgd | rmsprop | nadam).")
    private String optimizer;

    @CommandLine.Option(names = "--max-seq-length",
            description = "For training/abliteration: max sequence length.")
    private Integer maxSeqLength;

    @CommandLine.Option(names = {"--max-tokens", "--max-tokens-per-batch"},
            description = "For training/alignment/distillation/pretrain: token budget cap per batch (0 = auto batchSize * maxSeqLength).")
    private Integer maxTokensPerBatch;

    @CommandLine.Option(names = "--dsp", negatable = true,
            description = "For training/alignment/distillation/pretrain: enable or disable DynamicShapePlan (DSP) training execution (default: true).")
    private Boolean dspEnabled;

    @CommandLine.Option(names = "--dsp-mode",
            description = "For training: DSP GraphExecutionMode (AUTO | SLOT_BY_SLOT | CUDA_GRAPHS | TRITON | VULKAN | METAL | ONEDNN | PORTABLE_REPLAY).")
    private String dspExecutionMode;

    @CommandLine.Option(names = "--bucket-strategy",
            description = "For training: sequence length bucketing across batches (BUCKETED | FIXED | DYNAMIC).")
    private String bucketStrategy;

    @CommandLine.Option(names = "--seq-bucket-size",
            description = "For training: sequence length bucket stride in tokens when --bucket-strategy=BUCKETED (default: 64).")
    private Integer seqBucketSize;

    @CommandLine.Option(names = "--plan-management",
            description = "For training: DSP plan management policy across batch shapes (BUCKET_GROUPED | STRICT_SINGLE_PLAN | AUTO).")
    private String dspPlanManagement;

    @CommandLine.Option(names = "--max-cached-plans",
            description = "For training: max resident DSP shape plans before resetting on shape transitions (default: 3).")
    private Integer maxCachedPlans;

    @CommandLine.Option(names = "--method",
            description = "For abliterate: PROJECTED | DIFF_IN_MEANS | PCA.")
    private String abliterationMethod;

    @CommandLine.Option(names = "--layer-selection",
            description = "For abliterate: BEST_SINGLE | TOP_K | ALL_LAYERS.")
    private String layerSelection;

    @CommandLine.Option(names = "--top-k",
            description = "For abliterate: number of top directions when --layer-selection=TOP_K.")
    private Integer topK;

    @CommandLine.Option(names = "--strength",
            description = "For abliterate: ablation strength multiplier (0.0-2.0, default 1.0).")
    private Double ablationStrength;

    @CommandLine.Option(names = "--winsorize",
            description = "For abliterate: winsorize outlier activations before direction computation.")
    private Boolean winsorize;

    @CommandLine.Option(names = "--harmful",
            description = "For abliterate: optional text/JSONL file of harmful prompts (defaults to built-in set).")
    private String harmfulPromptsFile;

    @CommandLine.Option(names = "--harmless",
            description = "For abliterate: optional text/JSONL file of harmless prompts (defaults to built-in set).")
    private String harmlessPromptsFile;

    @CommandLine.Option(names = "--max-prompts",
            description = "For abliterate: max prompts per set (default: 16).")
    private Integer maxPrompts;

    @CommandLine.Option(names = "--algorithm",
            description = "For align: DPO | ORPO | KTO | SIMPO | GRPO | DRGRPO | DAPO | GSPO | PPO.")
    private String alignmentAlgorithm;

    @CommandLine.Option(names = "--beta",
            description = "For align: KL/preference beta coefficient (default: 0.1).")
    private Double alignmentBeta;

    @CommandLine.Option(names = "--teacher",
            description = "For distill: teacher model id or local path.")
    private String teacherModelId;

    @CommandLine.Option(names = "--reward-model",
            description = "For align: optional reward model id or local path.")
    private String rewardModelId;

    @CommandLine.Option(names = "--temperature",
            description = "For distill: softmax temperature (default: 2.0).")
    private Double distillationTemperature;

    @CommandLine.Option(names = "--profile",
            description = "For optimize: DEFAULT | INFERENCE | QUANTIZATION | AGGRESSIVE.")
    private String optimizationProfile;

    @CommandLine.Option(names = "--dtype",
            description = "For optimize: optional weight dtype cast (fp32 | fp16 | bf16).")
    private String optimizationDtype;

    @CommandLine.Option(names = "--benchmark",
            description = "For evaluate: perplexity | mmlu | gsm8k | arc | hellaswag | truthfulqa | winogrande | custom.")
    private String evalBenchmark;

    @CommandLine.Option(names = "--save-format", defaultValue = "sdz",
            description = "For workflows: output artifact format (sdz | fb). Default: ${DEFAULT-VALUE}")
    private String saveFormat = "sdz";

    @CommandLine.Option(names = "--save-to-catalog", negatable = true, defaultValue = "true",
            description = "For workflows: save and register the output model in ~/.kompile/models (default: true).")
    private boolean saveToCatalog = true;

    @CommandLine.Option(names = "--wait",
            description = "For workflows: wait synchronously for completion instead of detaching.")
    private boolean waitForCompletion;

    @CommandLine.Option(names = "--status-filter", defaultValue = "all",
            description = "For jobs: filter by status (all | running | completed | failed | cancelled).")
    private String statusFilter = "all";

    @CommandLine.Option(names = "--tail", defaultValue = "100",
            description = "For job: number of recent log/event lines to include.")
    private int tailLines = 100;

    @CommandLine.Option(names = "--tag",
            description = "For workflows/register: repeatable catalog tag.")
    private java.util.List<String> tags = new java.util.ArrayList<>();

    @CommandLine.Option(names = "--heap-size",
            description = "For workflows: worker JVM heap size override (e.g. 8g, 16g).")
    private String heapSize;

    @CommandLine.Option(names = "--placement",
            description = "For workflows: compute placement override (e.g. gpu, cpu, gpu:0).")
    private String placement;

    @CommandLine.Option(names = "--post-train-json",
            description = "For workflows/datasets/pipeline: inline JSON object or @/path/to/spec.json with post-training options.")
    private String postTrainJson;

    @CommandLine.Option(names = "--chat-template",
            description = "For inspect-dataset/curate-dataset/workflows: AUTO | CHATML | QWEN | LLAMA3 | MISTRAL | ALPACA | RAW.")
    private String chatTemplate;

    @CommandLine.Option(names = "--mode", defaultValue = "auto",
            description = "For audio: execution mode (auto | local | peer | staging). Default: ${DEFAULT-VALUE}")
    private String audioMode = "auto";

    @CommandLine.Option(names = "--peer",
            description = "For audio: paired TLS peer name when executing via peer mode.")
    private String audioPeer;

    @CommandLine.Option(names = "--model",
            description = "For audio: Piper or Kokoro model id (preset, custom local id, or <peer>/<model>).")
    private String audioModel;

    @CommandLine.Option(names = "--text",
            description = "For audio: text to synthesize.")
    private String audioText;

    @CommandLine.Option(names = "--text-stdin",
            description = "For audio: read UTF-8 text to synthesize from standard input.")
    private boolean audioTextStdin;

    @CommandLine.Option(names = "--voice",
            description = "For audio: optional Kokoro voice or multi-speaker Piper speaker id.")
    private String audioVoice;

    @CommandLine.Option(names = "--language",
            description = "For audio: optional BCP-47 language code (e.g. en-us).")
    private String audioLanguage;

    @CommandLine.Option(names = "--speed",
            description = "For audio: optional speech speed multiplier (0.5 - 2.0).")
    private Double audioSpeed;

    @CommandLine.Option(names = "--sample-rate",
            description = "For audio: optional output PCM sample rate in Hz.")
    private Integer audioSampleRate;

    @CommandLine.Option(names = "--is-phonemes",
            description = "For audio: treat input text as pre-phonemized IPA.")
    private Boolean audioIsPhonemes;

    @CommandLine.Option(names = "--staging-url",
            description = "For audio: optional Model Staging base URL override (or peer://<name>).")
    private String audioStagingUrl;

    @CommandLine.Option(names = "--stream-ndjson",
            description = "For audio: emit chunk-by-chunk NDJSON PCM frames to stdout for real-time streaming.")
    private boolean audioStreamNdjson;

    @Override
    public Integer call() {
        Path home = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        Path installRoot = KompileHome.installDirectory().toPath().toAbsolutePath().normalize();
        Path effectiveWorkspace = workspace != null
                ? workspace.toAbsolutePath().normalize()
                : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        String act = action == null ? "status" : action.trim().toLowerCase(Locale.ROOT);
        try {
            ObjectNode result = switch (act) {
                case "status" -> {
                    ObjectNode statusNode = LocalModelManagerService.status(home, installRoot);
                    if (workspace != null || presetFile != null
                            || java.nio.file.Files.isRegularFile(effectiveWorkspace.resolve("config").resolve("model-presets.json"))
                            || java.nio.file.Files.isRegularFile(effectiveWorkspace.resolve("config").resolve("model-selections.json"))) {
                        LocalModelBootstrapService bootstrap = new LocalModelBootstrapService(home, installRoot);
                        statusNode.set("slotBootstrap", bootstrap.status(effectiveWorkspace, presetFile));
                    }
                    yield statusNode;
                }
                case "presets", "slots" -> new LocalModelBootstrapService(home, installRoot)
                        .status(effectiveWorkspace, presetFile);
                case "bootstrap", "install" -> {
                    java.util.List<String> requestedSlots = new java.util.ArrayList<>(slots == null ? java.util.List.of() : slots);
                    if (target != null && !target.isBlank() && requestedSlots.isEmpty()) {
                        requestedSlots.add(target.trim());
                    }
                    LocalModelBootstrapService bootstrap = new LocalModelBootstrapService(home, installRoot);
                    yield bootstrap.bootstrap(new LocalModelBootstrapService.BootstrapRequest(
                            effectiveWorkspace,
                            presetFile,
                            LocalModelBootstrapService.Scope.parse(scope),
                            requestedSlots,
                            includeAll,
                            dryRun,
                            force,
                            autoConvert,
                            null));
                }
                case "select" -> {
                    if (target == null || target.isBlank() || secondTarget == null || secondTarget.isBlank()) {
                        throw new IllegalArgumentException(
                                "Usage: kompile local-models select <slot> <owner/model|path|active-provider|none> [--workspace DIR]");
                    }
                    yield new LocalModelBootstrapService(home, installRoot)
                            .select(effectiveWorkspace, presetFile, target.trim(), secondTarget.trim());
                }
                case "list", "ls" -> LocalModelManagerService.list(home, installRoot);
                case "search", "hf" -> LocalModelManagerService.searchHuggingFace(
                        home, installRoot, target == null ? "" : target, ggufOnly, limit);
                case "inspect", "discover" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models inspect <owner/model> [--revision REV]");
                    }
                    yield LocalModelManagerService.inspectHuggingFaceRepo(home, installRoot, target, revision);
                }
                case "download", "pull" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models download <owner/model> [--quant QUANT]");
                    }
                    if (progressJsonl) {
                        var mapper = JsonUtils.standardMapper();
                        long startedAtNanos = System.nanoTime();
                        String repo = target.trim();
                        ObjectNode res = LocalModelManagerService.downloadFromHuggingFace(
                                home, repo, revision, null,
                                p -> {
                                    try {
                                        System.out.println(mapper.writeValueAsString(
                                                p.toJsonEvent(mapper, repo, startedAtNanos)));
                                        System.out.flush();
                                    } catch (Exception ignored) {
                                        // Do not fail download on progress formatting errors.
                                    }
                                },
                                quant);
                        res.put("type", "complete");
                        System.out.println(mapper.writeValueAsString(res));
                        System.out.flush();
                        yield res;
                    }
                    yield LocalModelManagerService.downloadFromHuggingFace(home, target, revision, null, null, quant);
                }
                case "start", "serve" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models start <model-id> [--port N] [--max-prefill N] [--max-kv-cache N] [--prefill-chunk N]");
                    }
                    Integer reqPrefill = maxPrefill != null ? LocalModelRuntimeConfig.parseTokenSetting(maxPrefill) : null;
                    Integer reqKv = maxKvCache != null ? LocalModelRuntimeConfig.parseTokenSetting(maxKvCache) : null;
                    Integer reqChunk = prefillChunk != null ? LocalModelRuntimeConfig.parseTokenSetting(prefillChunk) : null;
                    if (progressJsonl) {
                        var mapper = JsonUtils.standardMapper();
                        String requestedModel = target.trim();
                        ObjectNode res = LocalModelManagerService.startServer(
                                home, installRoot, target, host, port, viaStaging, timeoutSeconds,
                                reqPrefill, reqKv, reqChunk,
                                p -> emitStartupProgressJsonl(mapper, requestedModel, p));
                        res.put("type", "complete");
                        System.out.println(mapper.writeValueAsString(res));
                        System.out.flush();
                        yield res;
                    }
                    yield LocalModelManagerService.startServer(
                            home, installRoot, target, host, port, viaStaging, timeoutSeconds,
                            reqPrefill, reqKv, reqChunk);
                }
                case "config", "sizing" -> handleConfig(home);
                case "diagnostics", "diag" -> handleDiagnostics(home);
                case "adapters", "lora" -> handleAdapters(home);
                case "restart" -> {
                    if (progressJsonl) {
                        var mapper = JsonUtils.standardMapper();
                        String requestedModel = target == null ? "" : target.trim();
                        ObjectNode res = LocalModelManagerService.restartServers(
                                home, installRoot, target, timeoutSeconds,
                                p -> emitStartupProgressJsonl(mapper, requestedModel, p));
                        res.put("type", "complete");
                        System.out.println(mapper.writeValueAsString(res));
                        System.out.flush();
                        yield res;
                    }
                    yield LocalModelManagerService.restartServers(home, installRoot, target, timeoutSeconds);
                }
                case "stop", "unload" -> {
                    if (includeAll || (target != null && ("all".equalsIgnoreCase(target.trim()) || "--all".equalsIgnoreCase(target.trim())))) {
                        yield LocalModelManagerService.stopAllServers(home);
                    }
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models stop <model-id> | kompile local-models stop --all");
                    }
                    yield LocalModelManagerService.stopServer(home, target);
                }
                case "remove", "rm", "delete" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models remove <model-id> --yes");
                    }
                    if (!yes) {
                        throw new IllegalArgumentException("Pass --yes to confirm deleting cached model '" + target + "'.");
                    }
                    yield LocalModelManagerService.removeCachedModel(home, target);
                }
                case "register", "save" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException(
                                "Usage: kompile local-models register <path> --as <model-id> [--base-model <id>] [--workflow <type>] [--adapter-only]");
                    }
                    String regId = (outputModelId != null && !outputModelId.isBlank())
                            ? outputModelId.trim()
                            : (secondTarget != null && !secondTarget.isBlank() ? secondTarget.trim() : null);
                    if (regId == null || regId.isBlank()) {
                        throw new IllegalArgumentException("Pass --as <model-id> (or second positional arg) to name the catalog model.");
                    }
                    yield ModelWorkflowService.registerModel(
                            home, installRoot, regId, Path.of(target.trim()),
                            baseModelId, workflowTag, adapterOnly, tags);
                }
                case "workflows", "workflow-catalog" -> ModelWorkflowService.catalog(home, installRoot);
                case "datasets", "list-datasets" -> PostTrainDatasetService.listDatasets(home);
                case "inspect-dataset" -> {
                    String dsTarget = (target != null && !target.isBlank()) ? target.trim()
                            : (datasetPath != null && !datasetPath.isBlank() ? datasetPath.trim() : null);
                    if (dsTarget == null) {
                        throw new IllegalArgumentException("Usage: kompile local-models inspect-dataset <path-or-dataset-id> [--chat-template CHATML] [--limit 5]");
                    }
                    yield PostTrainDatasetService.inspectDataset(home, dsTarget, chatTemplate, limit > 0 ? Math.min(limit, 20) : 5);
                }
                case "curate-dataset" -> {
                    JsonNode spec = parseJsonOrFile(postTrainJson);
                    PostTrainDatasetService.CurateRequest creq = new PostTrainDatasetService.CurateRequest(
                            spec != null && spec.has("name") ? spec.path("name").asText() : (target != null ? target.trim() : outputModelId),
                            spec != null && spec.has("sourcePath") ? spec.path("sourcePath").asText(null) : datasetPath,
                            spec != null && spec.has("fromSessions") ? spec.path("fromSessions").asText(null) : fromSessions,
                            spec != null && spec.has("chatTemplate") ? spec.path("chatTemplate").asText(null) : chatTemplate,
                            spec != null && spec.has("deduplicate") ? spec.get("deduplicate").asBoolean() : Boolean.TRUE,
                            spec != null && spec.has("includeToolCalls") ? spec.get("includeToolCalls").asBoolean() : Boolean.TRUE,
                            spec != null && spec.has("includeThinking") ? spec.get("includeThinking").asBoolean() : Boolean.TRUE,
                            spec != null && spec.has("requireAssistant") ? spec.get("requireAssistant").asBoolean() : Boolean.TRUE,
                            spec != null && spec.has("minChars") ? spec.get("minChars").asInt() : null,
                            spec != null && spec.has("maxChars") ? spec.get("maxChars").asInt() : null,
                            spec != null && spec.has("valSplitRatio") ? spec.get("valSplitRatio").asDouble() : 0.1,
                            spec != null && spec.has("seed") ? spec.get("seed").asLong() : 42L,
                            tags
                    );
                    yield PostTrainDatasetService.curateDataset(home, creq);
                }
                case "pipeline", "run-pipeline" -> {
                    JsonNode spec = parseJsonOrFile(postTrainJson != null ? postTrainJson : target);
                    if (spec == null) {
                        throw new IllegalArgumentException("Usage: kompile local-models pipeline --post-train-json <json-or-@file>");
                    }
                    yield ModelWorkflowService.startPipeline(home, installRoot, spec);
                }
                case "compare-jobs" -> {
                    String rawIds = target != null && !target.isBlank() ? target.trim() : "";
                    java.util.List<String> ids = new java.util.ArrayList<>();
                    for (String part : rawIds.split(",")) {
                        if (!part.isBlank()) ids.add(part.trim());
                    }
                    if (secondTarget != null && !secondTarget.isBlank()) ids.add(secondTarget.trim());
                    yield ModelWorkflowService.compareJobs(home, ids);
                }
                case "environments", "list-environments" -> ModelWorkflowService.listEnvironments(home);
                case "save-environment" -> {
                    JsonNode spec = parseJsonOrFile(postTrainJson != null ? postTrainJson : target);
                    if (spec == null) {
                        throw new IllegalArgumentException("Usage: kompile local-models save-environment --post-train-json <json-or-@file>");
                    }
                    yield ModelWorkflowService.saveEnvironment(home, spec);
                }
                case "delete-environment" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models delete-environment <env-id>");
                    }
                    yield ModelWorkflowService.deleteEnvironment(home, target.trim());
                }
                case "test-environment" -> {
                    JsonNode req = parseJsonOrFile(postTrainJson);
                    if (req == null) {
                        com.fasterxml.jackson.databind.node.ObjectNode obj = ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode();
                        if (target != null && !target.isBlank()) obj.put("envId", target.trim());
                        req = obj;
                    }
                    yield ModelWorkflowService.testEnvironment(home, req);
                }
                case "trajectories", "job-trajectories" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models trajectories <job-id>");
                    }
                    yield ModelWorkflowService.getJobTrajectories(home, target.trim());
                }
                case "finetune", "fine-tune", "sft",
                     "abliterate", "abliteration",
                     "align", "alignment",
                     "distill", "distillation",
                     "lastkv", "last-kv",
                     "lastkv-merge", "nullspace-merge", "model-merge",
                     "vlm-finetune", "vlm", "vlm-sft",
                     "asr-finetune", "asr", "asr-sft",
                     "tts-finetune", "tts-sft",
                     "peft-create", "peft-merge",
                     "optimize", "quantize",
                     "pretrain", "continued-pretraining",
                     "evaluate", "eval" -> handleWorkflowAction(act, home, installRoot);
                case "jobs", "workflow-jobs" -> ModelWorkflowService.listJobs(home, statusFilter);
                case "job", "workflow-job" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models job <job-id> [--tail N]");
                    }
                    yield ModelWorkflowService.getJob(home, target.trim(), tailLines);
                }
                case "cancel-job", "workflow-cancel" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException("Usage: kompile local-models cancel-job <job-id>");
                    }
                    yield ModelWorkflowService.cancelJob(home, target.trim());
                }
                case "peers", "peer-list" -> (target != null && !target.isBlank())
                        ? PeerModelClient.listPeerModels(home, target.trim())
                        : PeerModelClient.discoverAllPeerModels(home);
                case "audio", "speak", "tts" -> handleAudioAction(home, installRoot);
                case "web-status" -> LocalWebModelService.webStatus(home);
                case "web-compile" -> {
                    if (target == null || target.isBlank()) {
                        throw new IllegalArgumentException(
                                "Usage: kompile local-models web-compile <model-id|path.sdz> [--output <out.sdz>] [--allow-f16] [--allow-subgroups] [--force] [--progress-jsonl]");
                    }
                    Path outPath = (outputModelId != null && !outputModelId.isBlank())
                            ? Path.of(outputModelId.trim())
                            : null;
                    yield LocalWebModelService.compileWebModel(
                            home,
                            installRoot,
                            target.trim(),
                            outPath,
                            webAllowF16,
                            webAllowSubgroups,
                            force,
                            progressJsonl ? event -> {
                                try {
                                    System.out.println(JsonUtils.standardMapper().writeValueAsString(event));
                                    System.out.flush();
                                } catch (Exception ignored) {
                                }
                            } : null);
                }
                case "web-package" -> {
                    if (webExportDir == null || webExportDir.isBlank()) {
                        throw new IllegalArgumentException(
                                "Usage: kompile local-models web-package --export-dir <dir> [--source-sdz <in.sdz>] [--output <out.sdz>]");
                    }
                    Path src = (webSourceSdz != null && !webSourceSdz.isBlank())
                            ? LocalWebModelService.resolveSdzPath(home, webSourceSdz)
                            : ((target != null && !target.isBlank()) ? LocalWebModelService.resolveSdzPath(home, target) : null);
                    Path outPath = (outputModelId != null && !outputModelId.isBlank()) ? Path.of(outputModelId.trim()) : null;
                    yield LocalWebModelService.packageWebModel(home, Path.of(webExportDir.trim()), src, outPath);
                }
                case "web-serve" -> {
                    int bindPort = port != null ? port : 8088;
                    SdxWebModelRunner runner;
                    if (webExportDir != null && !webExportDir.isBlank()) {
                        Path src = (webSourceSdz != null && !webSourceSdz.isBlank())
                                ? LocalWebModelService.resolveSdzPath(home, webSourceSdz)
                                : ((target != null && !target.isBlank()) ? LocalWebModelService.resolveSdzPath(home, target) : null);
                        runner = SdxWebModelRunner.serveExport(Path.of(webExportDir.trim()), src, host, bindPort, null);
                    } else {
                        if (target == null || target.isBlank()) {
                            throw new IllegalArgumentException(
                                    "Usage: kompile local-models web-serve <model-id|path.sdz> [--host 127.0.0.1] [--port 8088] [--open]");
                        }
                        Path modelSdz = LocalWebModelService.resolveSdzPath(home, target);
                        runner = SdxWebModelRunner.serve(modelSdz, host, bindPort, null);
                    }
                    Runtime.getRuntime().addShutdownHook(new Thread(runner::close, "kompile-web-runner-shutdown"));
                    ObjectNode info = JsonUtils.standardMapper().createObjectNode();
                    info.put("ok", true);
                    info.put("url", runner.url());
                    info.put("port", runner.port());
                    info.put("modelPath", runner.modelPath().toString());
                    info.put("bundledWasmAvailable", SdxWebModelRunner.isBundledWasmAvailable());
                    if (json) {
                        System.out.println(info.toPrettyString());
                    } else {
                        System.out.println("Kompile SDX WebGPU runner serving '" + runner.modelPath() + "' at " + runner.url());
                        System.out.println("Press Ctrl+C to stop.");
                    }
                    if (openBrowser) {
                        runner.openInBrowser();
                    }
                    Thread.currentThread().join();
                    yield info;
                }
                default -> throw new IllegalArgumentException(
                        "Unknown local-models action: " + action
                                + " (expected: status, list, search, inspect, download, bootstrap, presets, select, register, workflows, finetune, abliterate, align, distill, peft-create, peft-merge, optimize, pretrain, evaluate, jobs, job, cancel-job, start, stop, restart, remove, config, diagnostics, adapters, peers, audio, web-status, web-compile, web-package, web-serve)");
            };

            if (audioStreamNdjson && ("audio".equals(act) || "speak".equals(act) || "tts".equals(act))) {
                // Already emitted NDJSON audio chunk frames + done line in handleAudioAction.
            } else if (progressJsonl && ("download".equals(act) || "pull".equals(act)
                    || "start".equals(act) || "serve".equals(act) || "restart".equals(act)
                    || "web-compile".equals(act))) {
                // Already emitted NDJSON progress + final complete line above.
            } else if (progressJsonl && isWorkflowRunAction(act)) {
                // Already emitted NDJSON events + final complete line.
            } else if (json) {
                System.out.println(result.toPrettyString());
            } else {
                printText(act, result);
            }
            return result.path("ok").asBoolean(true) ? 0 : 1;
        } catch (Exception e) {
            if (audioStreamNdjson || progressJsonl) {
                System.out.println("{\"type\":\"error\",\"ok\":false,\"error\":"
                        + quoteJson(e.getMessage() != null ? e.getMessage() : e.toString()) + "}");
                System.out.flush();
            } else if (json) {
                System.out.println("{\"ok\":false,\"error\":" + quoteJson(e.getMessage() != null ? e.getMessage() : e.toString()) + "}");
            } else {
                System.err.println("Error: " + (e.getMessage() != null ? e.getMessage() : e.toString()));
            }
            return 1;
        }
    }

    private static void printText(String act, ObjectNode result) {
        switch (act) {
            case "status" -> {
                System.out.print(LocalModelManagerService.formatStatusText(result));
                JsonNode slotBootstrap = result.path("slotBootstrap");
                if (slotBootstrap.isObject()) {
                    System.out.println();
                    System.out.print(LocalModelBootstrapService.formatStatusText((ObjectNode) slotBootstrap));
                }
            }
            case "presets", "slots", "select" -> System.out.print(LocalModelBootstrapService.formatStatusText(result));
            case "bootstrap", "install" -> {
                System.out.println("Model Bootstrap (" + result.path("scope").asText("shared")
                        + (result.path("dryRun").asBoolean(false) ? ", dry-run" : "") + "):");
                for (JsonNode step : result.path("actions")) {
                    System.out.println("  [" + step.path("action").asText() + "] "
                            + step.path("slot").asText() + " -> " + step.path("model").asText()
                            + (step.hasNonNull("path") ? " (" + step.path("path").asText() + ")" : "")
                            + (step.hasNonNull("error") ? " — " + step.path("error").asText() : ""));
                }
                for (JsonNode warn : result.path("warnings")) {
                    System.out.println("  [WARN] " + warn.asText());
                }
                JsonNode status = result.path("status");
                if (status.isObject()) {
                    System.out.println();
                    System.out.print(LocalModelBootstrapService.formatStatusText((ObjectNode) status));
                }
            }
            case "list", "ls" -> System.out.print(LocalModelManagerService.formatListText(result));
            case "search", "hf" -> System.out.print(LocalModelManagerService.formatSearchText(result));
            case "inspect", "discover" -> System.out.print(LocalModelManagerService.formatInspectText(result));
            case "workflows", "workflow-catalog" -> System.out.print(ModelWorkflowService.formatWorkflowCatalogText(result));
            case "jobs", "workflow-jobs" -> System.out.print(ModelWorkflowService.formatJobsText(result));
            case "peers", "peer-list" -> {
                JsonNode models = result.path("models");
                System.out.println("Peer-Hosted Models (" + result.path("count").asInt(0) + "):");
                if (!models.isArray() || models.isEmpty()) {
                    System.out.println("  (No paired peers are currently exposing local models. Start a peer listener with --allow-models.)");
                } else {
                    for (JsonNode m : models) {
                        System.out.println("  [" + m.path("peer").asText() + "] "
                                + m.path("qualifiedId").asText()
                                + (m.path("serving").asBoolean() ? "  [running]" : ""));
                    }
                }
            }
            default -> System.out.println(result.path("message").asText(result.toPrettyString()));
        }
    }

    private static boolean isWorkflowRunAction(String act) {
        return switch (act) {
            case "finetune", "fine-tune", "sft", "abliterate", "abliteration",
                 "align", "alignment", "distill", "distillation",
                 "lastkv", "last-kv", "lastkv-merge", "nullspace-merge", "model-merge",
                 "vlm-finetune", "vlm", "vlm-sft",
                 "asr-finetune", "asr", "asr-sft",
                 "tts-finetune", "tts-sft",
                 "peft-create", "peft-merge", "optimize", "quantize",
                 "pretrain", "continued-pretraining", "evaluate", "eval" -> true;
            default -> false;
        };
    }

    private ObjectNode handleWorkflowAction(String act, Path home, Path installRoot) throws Exception {
        String modelTarget = (target != null && !target.isBlank())
                ? target.trim()
                : (baseModelId != null && !baseModelId.isBlank() ? baseModelId.trim() : null);
        if (modelTarget == null || modelTarget.isBlank()) {
            throw new IllegalArgumentException("Usage: kompile local-models " + act + " <model-id> [options]");
        }
        boolean effMerge = !adapterOnly && mergeAdapter;
        java.util.Map<String, Object> ptOpts = new java.util.LinkedHashMap<>(parseJsonMapOrFile(postTrainJson));
        if (chatTemplate != null && !chatTemplate.isBlank()) {
            ptOpts.putIfAbsent("chatTemplate", chatTemplate);
        }
        if (maxTokensPerBatch != null && maxTokensPerBatch >= 0) {
            ptOpts.put("maxTokensPerBatch", maxTokensPerBatch);
        }
        if (dspEnabled != null) {
            ptOpts.put("dspEnabled", dspEnabled);
        }
        if (dspExecutionMode != null && !dspExecutionMode.isBlank()) {
            ptOpts.put("dspExecutionMode", dspExecutionMode.trim());
        }
        if (bucketStrategy != null && !bucketStrategy.isBlank()) {
            ptOpts.put("bucketStrategy", bucketStrategy.trim());
        }
        if (seqBucketSize != null && seqBucketSize > 0) {
            ptOpts.put("seqBucketSize", seqBucketSize);
        }
        if (dspPlanManagement != null && !dspPlanManagement.isBlank()) {
            ptOpts.put("dspPlanManagement", dspPlanManagement.trim());
        }
        if (maxCachedPlans != null && maxCachedPlans > 0) {
            ptOpts.put("maxCachedPlans", maxCachedPlans);
        }
        ModelWorkflowService.WorkflowRequest req = new ModelWorkflowService.WorkflowRequest(
                act,
                modelTarget,
                outputModelId,
                teacherModelId,
                rewardModelId,
                datasetPath,
                fromSessions,
                peftType,
                loraRank,
                alphaParam,
                effMerge,
                epochs,
                batchSize,
                learningRate,
                optimizer,
                maxSeqLength,
                abliterationMethod,
                layerSelection,
                topK,
                ablationStrength,
                winsorize,
                harmfulPromptsFile,
                harmlessPromptsFile,
                null,
                null,
                maxPrompts,
                alignmentAlgorithm,
                alignmentBeta,
                distillationTemperature,
                alphaParam,
                optimizationProfile,
                optimizationDtype,
                evalBenchmark,
                limit > 0 ? limit : null,
                saveFormat,
                saveToCatalog,
                viaStaging,
                waitForCompletion || progressJsonl,
                dryRun,
                tags,
                heapSize,
                null,
                placement,
                null,
                ptOpts.isEmpty() ? null : ptOpts
        );
        if (progressJsonl) {
            var mapper = JsonUtils.standardMapper();
            ObjectNode res = ModelWorkflowService.startWorkflow(home, installRoot, req, ev -> {
                try {
                    System.out.println(mapper.writeValueAsString(ev));
                    System.out.flush();
                } catch (Exception ignored) {}
            });
            res.put("type", "complete");
            System.out.println(mapper.writeValueAsString(res));
            System.out.flush();
            return res;
        }
        return ModelWorkflowService.startWorkflow(home, installRoot, req, null);
    }

    private static JsonNode parseJsonOrFile(String raw) throws java.io.IOException {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        var mapper = JsonUtils.standardMapper();
        if (trimmed.startsWith("@")) {
            Path p = Path.of(trimmed.substring(1));
            return mapper.readTree(p.toFile());
        }
        return mapper.readTree(trimmed);
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Object> parseJsonMapOrFile(String raw) throws java.io.IOException {
        JsonNode node = parseJsonOrFile(raw);
        if (node == null || !node.isObject()) return java.util.Collections.emptyMap();
        return JsonUtils.standardMapper().convertValue(node, java.util.LinkedHashMap.class);
    }

    private ObjectNode handleAudioAction(Path home, Path installRoot) throws Exception {
        String text = audioText;
        if (audioTextStdin) {
            text = new String(System.in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException(
                    "Usage: kompile local-models audio [--mode auto|local|peer|staging] [--peer <name>] [--model <id>] (--text <text> | --text-stdin)");
        }
        String effectiveModel = (audioModel != null && !audioModel.isBlank())
                ? audioModel.trim()
                : (target != null && !target.isBlank() ? target.trim() : null);
        LocalAudioSynthesisService.AudioRequest req = new LocalAudioSynthesisService.AudioRequest(
                text,
                effectiveModel,
                audioVoice,
                audioLanguage,
                audioSpeed,
                audioSampleRate,
                audioIsPhonemes,
                audioMode,
                audioPeer,
                audioStagingUrl);

        var mapper = JsonUtils.standardMapper();
        if (audioStreamNdjson) {
            LocalAudioSynthesisService.SynthesizedAudio result =
                    LocalAudioSynthesisService.synthesizeStreaming(
                            home, installRoot, req, java.time.Duration.ofMinutes(3), chunk -> {
                                try {
                                    ObjectNode frame = mapper.createObjectNode();
                                    frame.put("type", "chunk");
                                    frame.put("sampleRateHz", chunk.sampleRateHz());
                                    frame.put("channels", chunk.channels());
                                    frame.put("format", chunk.format());
                                    frame.put("modelId", chunk.modelId() == null ? "" : chunk.modelId());
                                    frame.put("via", chunk.via() == null ? "" : chunk.via());
                                    frame.put("chunkIndex", chunk.chunkIndex());
                                    frame.put("totalChunks", chunk.totalChunks());
                                    frame.put("finalChunk", chunk.finalChunk());
                                    frame.put("audioBase64", java.util.Base64.getEncoder().encodeToString(chunk.pcmBytes()));
                                    System.out.println(mapper.writeValueAsString(frame));
                                    System.out.flush();
                                } catch (Exception ignored) {
                                }
                            });
            ObjectNode done = mapper.createObjectNode();
            done.put("type", "done");
            done.put("ok", true);
            done.put("sampleRateHz", result.sampleRateHz());
            done.put("channels", result.channels());
            done.put("format", result.format());
            done.put("modelId", result.modelId() == null ? "" : result.modelId());
            done.put("via", result.via() == null ? "" : result.via());
            done.put("byteLength", result.pcmBytes().length);
            System.out.println(mapper.writeValueAsString(done));
            System.out.flush();
            return done;
        }

        LocalAudioSynthesisService.SynthesizedAudio result =
                LocalAudioSynthesisService.synthesizeStreaming(
                        home, installRoot, req, java.time.Duration.ofMinutes(3), null);
        ObjectNode out = mapper.createObjectNode();
        out.put("ok", true);
        out.put("sampleRateHz", result.sampleRateHz());
        out.put("channels", result.channels());
        out.put("format", result.format());
        out.put("modelId", result.modelId() == null ? "" : result.modelId());
        out.put("via", result.via() == null ? "" : result.via());
        out.put("byteLength", result.pcmBytes().length);
        out.put("audioBase64", java.util.Base64.getEncoder().encodeToString(result.pcmBytes()));
        return out;
    }

    private ObjectNode handleConfig(Path home) throws Exception {
        String modelTarget = (target == null || target.isBlank() || "global".equalsIgnoreCase(target.trim()))
                ? null : target.trim();
        boolean hasMutation = resetConfig
                || maxPrefill != null
                || maxKvCache != null
                || prefillChunk != null
                || maxStreams != null
                || pagedKvBlockSize != null
                || failClosedAdmission != null
                || decodePipelineDepth != null
                || pagedKvAttention != null
                || maxQueueDepth != null
                || ngramSpeculation != null
                || kvPreemption != null
                || kvHostSwap != null
                || persistentPrefixCache != null
                || kvCacheQuantFormat != null
                || activeKvQuantFormat != null
                || asyncDetokenization != null
                || runtimeLoraHooks != null
                || idleUnloadMinutes != null
                || maxResidentServers != null
                || maxNewTokens != null
                || speculativeDrafter != null
                || maxSpeculativeTokens != null
                || draftModelPath != null
                || mtpHeadPath != null
                || decodeStrategy != null;
        int recycled = 0;
        LocalModelRuntimeConfig updated;
        if (resetConfig) {
            updated = LocalModelRuntimeConfig.reset(home, modelTarget);
            recycled = LocalModelManagerService.recycleServersForConfigChange(home, modelTarget);
        } else if (hasMutation) {
            Integer reqPrefill = maxPrefill != null ? LocalModelRuntimeConfig.parseTokenSetting(maxPrefill) : null;
            Integer reqKv = maxKvCache != null ? LocalModelRuntimeConfig.parseTokenSetting(maxKvCache) : null;
            Integer reqChunk = prefillChunk != null ? LocalModelRuntimeConfig.parseTokenSetting(prefillChunk) : null;
            Integer reqStreams = maxStreams != null
                    ? LocalModelRuntimeConfig.parsePositiveIntSetting(maxStreams, "maxStreams") : null;
            Integer reqPagedBlock = pagedKvBlockSize != null
                    ? LocalModelRuntimeConfig.parsePositiveIntSetting(pagedKvBlockSize, "pagedKvBlockSize") : null;
            Boolean reqFailClosed = failClosedAdmission != null
                    ? LocalModelRuntimeConfig.parseBooleanSetting(failClosedAdmission, "failClosedMemoryAdmission") : null;
            Integer reqDecodeDepth = decodePipelineDepth != null
                    ? LocalModelRuntimeConfig.parsePositiveIntSetting(decodePipelineDepth, "decodePipelineDepth") : null;
            Boolean reqPagedAttn = pagedKvAttention != null
                    ? LocalModelRuntimeConfig.parseBooleanSetting(pagedKvAttention, "pagedKvAttention") : null;
            Integer reqMaxQueue = maxQueueDepth != null
                    ? LocalModelRuntimeConfig.parseTokenSetting(maxQueueDepth) : null;
            Boolean reqNgramSpec = ngramSpeculation != null
                    ? LocalModelRuntimeConfig.parseBooleanSetting(ngramSpeculation, "enableNgramSpeculation") : null;
            Boolean reqKvPreempt = kvPreemption != null
                    ? LocalModelRuntimeConfig.parseBooleanSetting(kvPreemption, "enableKvPreemption") : null;
            Boolean reqKvHostSwap = kvHostSwap != null
                    ? LocalModelRuntimeConfig.parseBooleanSetting(kvHostSwap, "enableKvHostSwap") : null;
            Boolean reqPersistPrefix = persistentPrefixCache != null
                    ? LocalModelRuntimeConfig.parseBooleanSetting(persistentPrefixCache, "enablePersistentPrefixCache") : null;
            String reqColdKvQuant = kvCacheQuantFormat != null
                    ? LocalModelRuntimeConfig.parseKvQuantFormatSetting(kvCacheQuantFormat, "kvCacheQuantFormat") : null;
            String reqActiveKvQuant = activeKvQuantFormat != null
                    ? LocalModelRuntimeConfig.parseKvQuantFormatSetting(activeKvQuantFormat, "activeKvQuantFormat") : null;
            Boolean reqAsyncDetok = asyncDetokenization != null
                    ? LocalModelRuntimeConfig.parseBooleanSetting(asyncDetokenization, "enableAsyncDetokenization") : null;
            Boolean reqRuntimeLora = runtimeLoraHooks != null
                    ? LocalModelRuntimeConfig.parseBooleanSetting(runtimeLoraHooks, "enableRuntimeLoraHooks") : null;
            Integer reqIdleUnloadMinutes = idleUnloadMinutes != null
                    ? LocalModelRuntimeConfig.parseTokenSetting(idleUnloadMinutes) : null;
            Integer reqMaxResidentServers = maxResidentServers != null
                    ? LocalModelRuntimeConfig.parsePositiveIntSetting(maxResidentServers, "maxResidentServers") : null;
            Integer reqMaxNewTokens = maxNewTokens != null
                    ? LocalModelRuntimeConfig.parseTokenSetting(maxNewTokens) : null;
            if (reqMaxNewTokens != null && reqMaxNewTokens <= 0) {
                throw new IllegalArgumentException("maxNewTokens must be > 0 or 'auto'");
            }
            String reqSpecDrafter = speculativeDrafter != null
                    ? LocalModelRuntimeConfig.parseSpeculativeDrafterSetting(speculativeDrafter) : null;
            Integer reqSpecTokens = maxSpeculativeTokens != null
                    ? LocalModelRuntimeConfig.parseMaxSpeculativeTokensSetting(maxSpeculativeTokens) : null;
            String reqDraftModel = draftModelPath != null
                    ? LocalModelRuntimeConfig.parseDraftModelPathSetting(draftModelPath) : null;
            String reqMtpHead = mtpHeadPath != null
                    ? LocalModelRuntimeConfig.parseDraftModelPathSetting(mtpHeadPath) : null;
            String reqDecodeStrategy = decodeStrategy != null
                    ? LocalModelRuntimeConfig.parseDecodeStrategySetting(decodeStrategy) : null;
            updated = LocalModelRuntimeConfig.applyPatch(home, modelTarget,
                    new LocalModelRuntimeConfig.RuntimePatch(
                            reqPrefill, maxPrefill != null,
                            reqKv, maxKvCache != null,
                            reqChunk, prefillChunk != null,
                            reqStreams, maxStreams != null,
                            reqPagedBlock, pagedKvBlockSize != null,
                            reqFailClosed, failClosedAdmission != null,
                            reqDecodeDepth, decodePipelineDepth != null,
                            reqPagedAttn, pagedKvAttention != null,
                            reqMaxQueue, maxQueueDepth != null,
                            reqNgramSpec, ngramSpeculation != null,
                            reqKvPreempt, kvPreemption != null,
                            reqKvHostSwap, kvHostSwap != null,
                            reqPersistPrefix, persistentPrefixCache != null,
                            reqColdKvQuant, kvCacheQuantFormat != null,
                            reqActiveKvQuant, activeKvQuantFormat != null,
                            reqAsyncDetok, asyncDetokenization != null,
                            reqRuntimeLora, runtimeLoraHooks != null,
                            reqIdleUnloadMinutes, idleUnloadMinutes != null,
                            reqMaxResidentServers, maxResidentServers != null,
                            reqMaxNewTokens, maxNewTokens != null,
                            reqSpecDrafter, speculativeDrafter != null,
                            reqSpecTokens, maxSpeculativeTokens != null,
                            reqDraftModel, draftModelPath != null,
                            reqDecodeStrategy, decodeStrategy != null,
                            reqMtpHead, mtpHeadPath != null));
            recycled = LocalModelManagerService.recycleServersForConfigChange(home, modelTarget);
        } else {
            updated = LocalModelRuntimeConfig.load(home);
        }

        ObjectNode out = JsonUtils.standardMapper().createObjectNode();
        out.put("ok", true);
        out.put("changed", hasMutation);
        out.put("recycledServers", recycled);
        out.put("configFile", LocalModelRuntimeConfig.configFile(home).toString());
        if (modelTarget != null) {
            out.put("modelId", modelTarget);
            out.set("effective", updated.resolveForModel(modelTarget).toJson());
        } else {
            out.set("effective", updated.defaults().toJson());
        }
        out.set("config", updated.toJson());
        String scope = modelTarget == null ? "global defaults" : "model '" + modelTarget + "'";
        out.put("message", (hasMutation ? "Updated local runtime sizing for " + scope
                + (recycled > 0 ? " (recycled " + recycled + " running server(s))." : ".")
                : "Local runtime sizing (" + scope + "): " + updated.resolveForModel(modelTarget).signature()));
        return out;
    }

    private ObjectNode handleAdapters(Path home) throws Exception {
        String modelTarget = (target == null || target.isBlank() || "global".equalsIgnoreCase(target.trim()))
                ? null : target.trim();
        if (unloadAdapterId != null && !unloadAdapterId.isBlank()) {
            return LocalModelManagerService.unloadRuntimeAdapter(home, modelTarget, unloadAdapterId.trim());
        }
        if ((adapterId != null && !adapterId.isBlank()) || (adapterPath != null && !adapterPath.isBlank())) {
            if (adapterId == null || adapterId.isBlank() || adapterPath == null || adapterPath.isBlank()) {
                throw new IllegalArgumentException(
                        "Usage: kompile local-models adapters [model-id] --adapter-id <id> --adapter-path <dir>");
            }
            return LocalModelManagerService.loadRuntimeAdapter(home, modelTarget, adapterId.trim(), adapterPath.trim());
        }
        return LocalModelManagerService.listRuntimeAdapters(home, modelTarget);
    }

    private ObjectNode handleDiagnostics(Path home) throws Exception {
        boolean hasMutation = resetConfig
                || dspDiagnostics != null
                || dspLevel != null
                || opTiming != null
                || tritonVerbose != null
                || nd4jDebug != null
                || nd4jVerbose != null
                || javacppDebug != null
                || servingLogLevel != null;
        int recycled = 0;
        LocalModelDiagnosticsConfig updated;
        if (resetConfig) {
            updated = LocalModelDiagnosticsConfig.reset(home);
            recycled = LocalModelManagerService.recycleServersForConfigChange(home, null);
        } else if (hasMutation) {
            updated = LocalModelDiagnosticsConfig.update(
                    home,
                    dspDiagnostics, dspDiagnostics != null,
                    dspLevel, dspLevel != null,
                    opTiming, tritonVerbose, nd4jDebug, nd4jVerbose, javacppDebug,
                    servingLogLevel, servingLogLevel != null);
            recycled = LocalModelManagerService.recycleServersForConfigChange(home, null);
        } else {
            updated = LocalModelDiagnosticsConfig.load(home);
        }

        ObjectNode out = JsonUtils.standardMapper().createObjectNode();
        out.put("ok", true);
        out.put("changed", hasMutation);
        out.put("recycledServers", recycled);
        out.put("configFile", LocalModelDiagnosticsConfig.configFile(home).toString());
        out.set("diagnostics", updated.toJson());
        out.set("recentLogs", LocalModelDiagnosticsConfig.recentLogReferences(home));
        String configuredSig = updated.signature();
        out.put("configuredDiagnosticsSignature", configuredSig);
        var staleServers = out.putArray("staleRunningServers");
        for (LocalModelManagerService.RunningServer srv : LocalModelManagerService.activeRunningServers(home)) {
            String activeSig = LocalModelManagerService.extractDiagnosticsSignature(srv.runtimeSignature());
            if (!configuredSig.equals(activeSig)) {
                var item = staleServers.addObject();
                item.put("modelId", srv.modelId());
                item.put("pid", srv.pid());
                item.put("baseUrl", srv.baseUrl());
                item.put("activeDiagnosticsSignature", activeSig);
            }
        }
        out.put("hasDiagnosticsDrift", !staleServers.isEmpty());
        out.put("message", hasMutation
                ? "Updated ND4J/DSP diagnostics (" + updated.signature() + ")"
                        + (recycled > 0 ? " and recycled " + recycled + " running server(s)." : ".")
                : "ND4J/DSP diagnostics: " + updated.signature());
        return out;
    }

    static ObjectNode startupProgressToJson(
            com.fasterxml.jackson.databind.ObjectMapper mapper,
            String fallbackModelId,
            ai.kompile.cli.main.chat.KompileLocalServingBootstrap.StartupProgress progress) {
        ObjectNode node = mapper.createObjectNode();
        node.put("type", "progress");
        String effectiveModel = (progress.modelId() != null && !progress.modelId().isBlank())
                ? progress.modelId() : fallbackModelId;
        if (effectiveModel != null && !effectiveModel.isBlank()) {
            node.put("modelId", effectiveModel);
        }
        node.put("phase", (progress.phase() != null && !progress.phase().isBlank()) ? progress.phase() : "starting_server");
        if (progress.message() != null && !progress.message().isBlank()) {
            node.put("message", progress.message());
        }
        if (progress.detail() != null && !progress.detail().isBlank()) {
            node.put("detail", progress.detail());
        }
        node.put("elapsedMs", Math.max(0L, progress.elapsedMs()));
        if (progress.bytesDownloaded() >= 0L) {
            node.put("bytesProcessed", progress.bytesDownloaded());
            node.put("bytesDownloaded", progress.bytesDownloaded());
        }
        if (progress.totalBytes() > 0L) {
            node.put("totalBytes", progress.totalBytes());
            if (progress.bytesDownloaded() >= 0L && progress.bytesDownloaded() <= progress.totalBytes()) {
                double pct = Math.min(100.0, Math.max(0.0, (progress.bytesDownloaded() * 100.0) / progress.totalBytes()));
                node.put("percent", Math.round(pct * 10.0) / 10.0);
            }
        }
        if (progress.fileIndex() > 0) {
            node.put("fileIndex", progress.fileIndex());
        }
        if (progress.totalFiles() > 0) {
            node.put("totalFiles", progress.totalFiles());
        }
        return node;
    }

    private static void emitStartupProgressJsonl(
            com.fasterxml.jackson.databind.ObjectMapper mapper,
            String fallbackModelId,
            ai.kompile.cli.main.chat.KompileLocalServingBootstrap.StartupProgress progress) {
        if (progress == null) {
            return;
        }
        try {
            System.out.println(mapper.writeValueAsString(startupProgressToJson(mapper, fallbackModelId, progress)));
            System.out.flush();
        } catch (Exception ignored) {
            // Do not fail model startup on progress formatting errors.
        }
    }

    private static String quoteJson(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
