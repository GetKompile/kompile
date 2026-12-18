/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.models.HuggingFaceModelLibrary;
import ai.kompile.cli.main.models.LocalModelBootstrapService;
import ai.kompile.cli.main.models.ModelWorkflowService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * MCP tool exposing local model inventory and HuggingFace model discovery, candidate resolution,
 * async acquisition, cancellation, preparation, slot presets/bootstrapping, and cache management
 * backed by {@link HuggingFaceModelLibrary} and {@link LocalModelBootstrapService}.
 */
public final class ModelLibraryTool implements CliTool {
    private static final Set<String> ACTIONS = Set.of(
            "status", "list", "search", "inspect", "resolve", "acquire", "cancel", "prepare",
            "download", "register", "remove", "slots", "select", "bootstrap");
    private static final Set<String> MUTATING_ACTIONS = Set.of(
            "acquire", "cancel", "prepare", "download", "register", "remove", "select", "bootstrap");
    private static final int MAX_TRACKED_JOBS = 64;
    private static final int MAX_CACHED_CANDIDATES = 512;

    private final ObjectMapper mapper;
    private final Supplier<HuggingFaceModelLibrary> librarySupplier;
    private final Supplier<LocalModelBootstrapService> bootstrapSupplier;
    private final ConcurrentHashMap<String, CandidateRef> candidates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AcquireJob> jobs = new ConcurrentHashMap<>();

    public ModelLibraryTool(ObjectMapper mapper) {
        this(mapper, HuggingFaceModelLibrary::new, LocalModelBootstrapService::new);
    }

    ModelLibraryTool(ObjectMapper mapper, Supplier<HuggingFaceModelLibrary> librarySupplier) {
        this(mapper, librarySupplier, LocalModelBootstrapService::new);
    }

    public ModelLibraryTool(
            ObjectMapper mapper,
            Supplier<HuggingFaceModelLibrary> librarySupplier,
            Supplier<LocalModelBootstrapService> bootstrapSupplier) {
        this.mapper = mapper;
        this.librarySupplier = librarySupplier;
        this.bootstrapSupplier = bootstrapSupplier != null ? bootstrapSupplier : LocalModelBootstrapService::new;
    }

    @Override
    public String id() {
        return "model_library";
    }

    @Override
    public String description() {
        return "Discover, inspect, resolve, asynchronously acquire, prepare, bootstrap slot presets, "
                + "list, and manage local/HuggingFace model artifacts in Kompile's shared model library cache "
                + "(status, list, search, inspect, resolve, acquire, cancel, prepare, download, remove, "
                + "slots, select, bootstrap). Works in any folder without a project or application server.";
    }

    @Override
    public String compactHint() {
        return "action=status|list|search|inspect|resolve|acquire|cancel|prepare|download|remove|slots|select|bootstrap";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ArrayNode actions = props.putObject("action").put("type", "string")
                .put("description", "Library action.")
                .putArray("enum");
        ACTIONS.stream().sorted().forEach(actions::add);
        props.putObject("reference").put("type", "string")
                .put("description", "resolve/acquire: model reference (e.g. org/model or org/model@main).");
        props.putObject("candidateId").put("type", "string")
                .put("description", "acquire: candidateId returned by action=resolve.");
        props.putObject("jobId").put("type", "string")
                .put("description", "status/cancel: async acquisition job id returned by action=acquire.");
        props.putObject("preparation").put("type", "object")
                .put("description", "prepare: optional target preparation configuration object.");
        props.putObject("query").put("type", "string")
                .put("description", "search: search query string for HuggingFace models.");
        props.putObject("tag").put("type", "string")
                .put("description", "search: optional HuggingFace pipeline/task tag filter (e.g. image-text-to-text, gguf).");
        props.putObject("limit").put("type", "integer").put("minimum", 1).put("maximum", 50).put("default", 15);
        props.putObject("repoId").put("type", "string")
                .put("description", "inspect/download/resolve: HuggingFace repository id (e.g. org/model-name).");
        props.putObject("revision").put("type", "string")
                .put("description", "inspect/download/acquire: optional repository branch, tag, or commit revision.");
        props.putObject("filename").put("type", "string")
                .put("description", "download: optional specific file to download from the repository.");
        props.putObject("modelId").put("type", "string")
                .put("description", "prepare/download/remove/select: local model identifier or HuggingFace repo id.");
        props.putObject("slot").put("type", "string")
                .put("description", "select/bootstrap: model slot name (e.g. embeddingEnglish, speech, reranker, visionOcr).");
        props.putObject("slots").put("type", "array")
                .put("description", "bootstrap: optional list of slot names to bootstrap.")
                .putObject("items").put("type", "string");
        props.putObject("scope").put("type", "string").put("default", "shared")
                .put("description", "bootstrap: storage scope (shared | workspace).");
        props.putObject("all").put("type", "boolean").put("default", false)
                .put("description", "bootstrap: include optional slots in addition to bootstrapByDefault slots.");
        props.putObject("dryRun").put("type", "boolean").put("default", false)
                .put("description", "bootstrap: inspect remote metadata and plan downloads without modifying files.");
        props.putObject("force").put("type", "boolean").put("default", false)
                .put("description", "bootstrap: re-acquire slots even if already ready.");
        props.putObject("convert").put("type", "boolean").put("default", true)
                .put("description", "bootstrap: auto-convert ONNX/SafeTensors to SameDiff when local-runtime is installed.");
        props.putObject("presetPath").put("type", "string")
                .put("description", "slots/select/bootstrap: optional explicit path to a model-presets.json file.");
        props.putObject("sourcePath").put("type", "string")
                .put("description", "register: local model file or directory path to register in ~/.kompile/models.");
        props.putObject("baseModelId").put("type", "string")
                .put("description", "register: optional base model id to copy companion tokenizer/config files from.");
        props.putObject("workflowType").put("type", "string")
                .put("description", "register: lineage tag (FINETUNE, ABLITERATION, LORA, ALIGNMENT, DISTILLATION, OPTIMIZED, IMPORTED).");
        props.putObject("adapterOnly").put("type", "boolean").put("default", false)
                .put("description", "register: true when registering a non-standalone PEFT adapter.");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() {
        return "model_library";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.WRITE;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) {
            return ToolResult.error("Unknown model_library action: " + action
                    + ". Expected one of: " + String.join(", ", ACTIONS.stream().sorted().toList()) + ".");
        }
        if (MUTATING_ACTIONS.contains(action)) {
            context.checkPermission(permissionKey(), "Modify local model library cache");
        }
        try {
            HuggingFaceModelLibrary library = librarySupplier.get();
            Path workspace = context != null && context.getWorkingDirectory() != null
                    ? context.getWorkingDirectory().toAbsolutePath().normalize() : null;
            String presetStr = optionalText(params, "presetPath");
            Path presetFile = presetStr != null ? Path.of(presetStr) : null;
            ObjectNode result = switch (action) {
                case "status" -> {
                    ObjectNode status = statusAction(library, optionalText(params, "jobId"));
                    if (optionalText(params, "jobId") == null && workspace != null
                            && (presetFile != null
                                || Files.isRegularFile(workspace.resolve("config").resolve("model-presets.json"))
                                || Files.isRegularFile(workspace.resolve("config").resolve("model-selections.json")))) {
                        status.set("slotBootstrap", bootstrapSupplier.get().status(workspace, presetFile));
                    }
                    yield status;
                }
                case "slots" -> bootstrapSupplier.get().status(workspace, presetFile);
                case "select" -> bootstrapSupplier.get().select(
                        workspace,
                        presetFile,
                        requiredText(params, "slot"),
                        optionalText(params, "modelId") != null
                                ? optionalText(params, "modelId")
                                : requiredText(params, "reference"));
                case "bootstrap" -> {
                    List<String> targetSlots = new ArrayList<>();
                    String singleSlot = optionalText(params, "slot");
                    if (singleSlot != null) targetSlots.add(singleSlot);
                    JsonNode slotsNode = params.path("slots");
                    if (slotsNode.isArray()) {
                        for (JsonNode s : slotsNode) {
                            String v = s.asText("").trim();
                            if (!v.isEmpty()) targetSlots.add(v);
                        }
                    }
                    yield bootstrapSupplier.get().bootstrap(new LocalModelBootstrapService.BootstrapRequest(
                            workspace,
                            presetFile,
                            LocalModelBootstrapService.Scope.parse(optionalText(params, "scope")),
                            targetSlots,
                            params.path("all").asBoolean(false),
                            params.path("dryRun").asBoolean(false),
                            params.path("force").asBoolean(false),
                            params.path("convert").asBoolean(true),
                            optionalText(params, "token")));
                }
                case "list" -> library.listLocal();
                case "search" -> library.search(
                        optionalText(params, "query"),
                        optionalText(params, "tag"),
                        params.path("limit").asInt(15));
                case "inspect" -> library.inspectRepo(
                        requiredText(params, "repoId"),
                        optionalText(params, "revision"));
                case "resolve" -> resolveAction(library, params);
                case "acquire" -> acquireAction(library, params);
                case "cancel" -> cancelAction(requiredText(params, "jobId"));
                case "prepare" -> library.prepareModel(
                        requiredText(params, "modelId"),
                        params.path("preparation"));
                case "download" -> library.download(
                        requiredText(params, "repoId"),
                        optionalText(params, "revision") != null
                                ? optionalText(params, "revision")
                                : optionalText(params, "filename"),
                        optionalText(params, "token"));
                case "register" -> ModelWorkflowService.registerModel(
                        KompileHome.homeDirectory().toPath().toAbsolutePath().normalize(),
                        KompileHome.installDirectory().toPath().toAbsolutePath().normalize(),
                        requiredText(params, "modelId"),
                        Path.of(requiredText(params, "sourcePath")),
                        optionalText(params, "baseModelId"),
                        optionalText(params, "workflowType"),
                        params.path("adapterOnly").asBoolean(false),
                        List.of());
                case "remove" -> library.removeCached(requiredText(params, "modelId"));
                default -> throw new IllegalStateException("Unhandled action: " + action);
            };
            return ToolResult.success("model_library " + action,
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result),
                    Map.of("action", action));
        } catch (Exception failure) {
            return ToolResult.error("model_library " + action + " failed: " + failure.getMessage());
        }
    }

    private ObjectNode statusAction(HuggingFaceModelLibrary library, String jobId) throws Exception {
        if (jobId == null) {
            return library.status();
        }
        AcquireJob job = jobs.get(jobId);
        if (job == null) {
            ObjectNode missing = mapper.createObjectNode();
            missing.put("jobId", jobId);
            missing.put("status", "NOT_FOUND");
            missing.put("terminal", true);
            return missing;
        }
        return job.toNode(mapper);
    }

    private ObjectNode resolveAction(HuggingFaceModelLibrary library, JsonNode params) throws Exception {
        String reference = optionalText(params, "reference");
        if (reference == null) reference = optionalText(params, "repoId");
        if (reference == null) {
            throw new IllegalArgumentException("reference is required");
        }
        ObjectNode resolved = library.resolveReference(reference);
        String repository = resolved.path("repository").asText("");
        String revision = resolved.path("revision").asText("main");
        JsonNode candidateList = resolved.path("candidates");
        if (candidateList.isArray()) {
            if (candidates.size() > MAX_CACHED_CANDIDATES) {
                candidates.clear();
            }
            for (JsonNode cand : candidateList) {
                String candidateId = cand.path("candidateId").asText("");
                if (candidateId.isBlank()) continue;
                List<String> assets = new ArrayList<>();
                JsonNode assetsNode = cand.path("assets");
                if (assetsNode.isArray()) {
                    for (JsonNode a : assetsNode) {
                        if (a.isTextual()) assets.add(a.asText());
                    }
                }
                candidates.put(candidateId, new CandidateRef(
                        candidateId,
                        repository,
                        revision,
                        cand.path("path").asText(""),
                        cand.path("size").asLong(0L),
                        cand.path("format").asText("unknown"),
                        cand.path("quantization").asText("unknown"),
                        List.copyOf(assets)));
            }
        }
        return resolved;
    }

    private ObjectNode acquireAction(HuggingFaceModelLibrary library, JsonNode params) {
        String candidateId = optionalText(params, "candidateId");
        CandidateRef candidate = candidateId != null ? candidates.get(candidateId) : null;
        if (candidate == null && candidateId != null) {
            candidate = parseCandidateId(candidateId);
        }
        if (candidate == null) {
            String ref = optionalText(params, "reference");
            if (ref == null) ref = optionalText(params, "repoId");
            if (ref == null) {
                throw new IllegalArgumentException(candidateId != null
                        ? "Unknown candidateId '" + candidateId + "'; call action=resolve first"
                        : "candidateId (or reference/repoId) is required");
            }
            HuggingFaceModelLibrary.ParsedReference parsed = HuggingFaceModelLibrary.parseReference(ref);
            String rev = optionalText(params, "revision");
            if (rev == null) rev = parsed.revision() != null ? parsed.revision() : "main";
            String synthesizedId = parsed.repository() + "@" + rev + "::*";
            candidate = new CandidateRef(synthesizedId, parsed.repository(), rev, "", 0L, "auto", "unknown", List.of());
        }

        pruneJobs();
        String jobId = "acq-" + UUID.randomUUID();
        String token = optionalText(params, "token");
        AcquireJob job = new AcquireJob(jobId, candidate);
        jobs.put(jobId, job);
        job.start(library, token);
        return job.toNode(mapper);
    }

    private ObjectNode cancelAction(String jobId) {
        AcquireJob job = jobs.get(jobId);
        if (job == null) {
            ObjectNode missing = mapper.createObjectNode();
            missing.put("jobId", jobId);
            missing.put("status", "NOT_FOUND");
            missing.put("terminal", true);
            missing.put("cancelled", false);
            return missing;
        }
        job.cancel();
        return job.toNode(mapper);
    }

    private static CandidateRef parseCandidateId(String candidateId) {
        int sep = candidateId.indexOf("::");
        if (sep <= 0) return null;
        String repoAndRev = candidateId.substring(0, sep);
        String path = candidateId.substring(sep + 2);
        HuggingFaceModelLibrary.ParsedReference parsed = HuggingFaceModelLibrary.parseReference(repoAndRev);
        String revision = parsed.revision() != null ? parsed.revision() : "main";
        return new CandidateRef(candidateId, parsed.repository(), revision, path, 0L, "auto", "unknown", List.of());
    }

    private void pruneJobs() {
        if (jobs.size() < MAX_TRACKED_JOBS) return;
        for (var entry : jobs.entrySet()) {
            if (entry.getValue().isTerminal()) {
                jobs.remove(entry.getKey());
            }
        }
    }

    private static String requiredText(JsonNode params, String field) {
        String value = optionalText(params, field);
        if (value == null) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static String optionalText(JsonNode params, String field) {
        String value = params.path(field).asText(null);
        return value == null || value.isBlank() ? null : value.strip();
    }

    private record CandidateRef(
            String candidateId,
            String repository,
            String revision,
            String path,
            long size,
            String format,
            String quantization,
            List<String> assets) {
    }

    private static final class AcquireJob {
        private final String jobId;
        private final CandidateRef candidate;
        private final long startedAt = System.currentTimeMillis();

        private volatile Thread worker;
        private volatile String status = "QUEUED";
        private volatile boolean terminal;
        private volatile boolean cancelled;
        private volatile Long completedAt;
        private volatile ObjectNode result;
        private volatile String error;

        AcquireJob(String jobId, CandidateRef candidate) {
            this.jobId = jobId;
            this.candidate = candidate;
        }

        void start(HuggingFaceModelLibrary library, String token) {
            Thread thread = new Thread(() -> {
                if (cancelled) {
                    markCancelled();
                    return;
                }
                status = "RUNNING";
                try {
                    ObjectNode downloaded = library.download(candidate.repository(), candidate.revision(), token);
                    if (cancelled || Thread.currentThread().isInterrupted()) {
                        markCancelled();
                        return;
                    }
                    result = downloaded;
                    status = "COMPLETED";
                    completedAt = System.currentTimeMillis();
                    terminal = true;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    markCancelled();
                } catch (Exception failure) {
                    if (cancelled) {
                        markCancelled();
                    } else {
                        error = failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
                        status = "FAILED";
                        completedAt = System.currentTimeMillis();
                        terminal = true;
                    }
                }
            }, "mcp-model-acquire-" + jobId);
            thread.setDaemon(true);
            this.worker = thread;
            thread.start();
        }

        void cancel() {
            cancelled = true;
            Thread t = worker;
            if (t != null) t.interrupt();
            markCancelled();
        }

        private void markCancelled() {
            cancelled = true;
            status = "CANCELLED";
            if (completedAt == null) completedAt = System.currentTimeMillis();
            terminal = true;
        }

        boolean isTerminal() {
            return terminal;
        }

        ObjectNode toNode(ObjectMapper mapper) {
            ObjectNode node = mapper.createObjectNode();
            node.put("jobId", jobId);
            node.put("status", status);
            node.put("terminal", terminal);
            node.put("cancelled", cancelled);
            node.put("candidateId", candidate.candidateId());
            node.put("repository", candidate.repository());
            node.put("revision", candidate.revision());
            if (!candidate.path().isEmpty()) node.put("path", candidate.path());
            node.put("format", candidate.format());
            node.put("quantization", candidate.quantization());
            node.put("startedAt", startedAt);
            if (completedAt != null) node.put("completedAt", completedAt);
            if (result != null) node.set("result", result.deepCopy());
            if (error != null) node.put("error", error);
            return node;
        }
    }
}
