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
import ai.kompile.cli.common.config.HardwareAutoConfigurator;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.KompileLocalModels;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.extensions.OptionalToolAvailability;
import ai.kompile.cli.main.project.LocalProjectModelAcquisition;
import ai.kompile.cli.main.project.LocalProjectModelBootstrap;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Unified local model slot bootstrapper shared by {@code kompile local-models},
 * local MCP tools ({@code model_library}, {@code model_runtime}, {@code semantic_memory},
 * {@code dictation}), and downstream Kompile spins ({@code kronicle}, {@code krucible},
 * {@code elthoria}).
 *
 * <p>Requires neither the upscaled Kompile app nor a {@code kompile.project.json} manifest.
 * By default models are downloaded into Kompile's shared local cache so spins and plain
 * local MCP sessions reuse weights without duplicating gigabytes on disk; callers can opt
 * into workspace-isolated acquisition via {@link Scope#WORKSPACE}.</p>
 *
 * <p>All architecture dimensions, sequence limits, formats, and disk/RAM footprints are
 * derived dynamically through {@link LocalModelMetadataResolver} — never from hardcoded
 * per-model constants.</p>
 */
public final class LocalModelBootstrapService {

    public static final String PRESETS_SCHEMA_VERSION = "kompile.model-presets.v1";
    public static final String SELECTIONS_SCHEMA_VERSION = "kompile.model-selections.v1";
    public static final String CONFIG_DIR = "config";
    public static final String PRESETS_FILENAME = "model-presets.json";
    public static final String SELECTIONS_FILENAME = "model-selections.json";

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Set<String> PROVIDER_SENTINELS = Set.of(
            "active-provider",
            "active-multimodal-chat",
            "active-provider-or-kompile-local",
            "provider");
    private static final Set<String> DISABLED_SENTINELS = Set.of("none", "disabled", "off");
    private static final double DISK_SAFETY_HEADROOM = 1.15;

    private final Path kompileHome;
    private final Path installRoot;
    private final HuggingFaceModelLibrary library;
    private final BooleanSupplier localRuntimeCheck;
    private final ModelConverter converter;
    private final WorkspaceAcquirer workspaceAcquirer;
    private final RemoteMetadataFetcher remoteMetadataFetcher;

    public enum Scope {
        SHARED,
        WORKSPACE;

        public static Scope parse(String raw) {
            if (raw == null || raw.isBlank()) return SHARED;
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "shared", "global", "cache" -> SHARED;
                case "workspace", "local", "project", "folder" -> WORKSPACE;
                default -> throw new IllegalArgumentException(
                        "Unknown scope '" + raw + "' (expected: shared | workspace)");
            };
        }
    }

    public record SlotSpec(
            String name,
            String defaultRef,
            List<String> options,
            String role,
            String runtime,
            boolean bootstrapByDefault,
            boolean flexible,
            String notes) {
    }

    public record ResolvedSlot(
            SlotSpec spec,
            String selectedRef,
            String state,
            String scope,
            Path localPath,
            LocalModelMetadataResolver.ModelMetadata metadata,
            String remediation) {
    }

    public record BootstrapRequest(
            Path workspace,
            Path presetFile,
            Scope scope,
            List<String> slots,
            boolean includeAll,
            boolean dryRun,
            boolean force,
            boolean autoConvert,
            String hfToken) {

        public static BootstrapRequest defaults(Path workspace) {
            return new BootstrapRequest(workspace, null, Scope.SHARED, List.of(), false, false, false, true, null);
        }
    }

    @FunctionalInterface
    public interface ModelConverter {
        Map<String, Object> convert(Path workspace, String modelId, Path sourcePath, Map<String, Object> options)
                throws IOException, InterruptedException;
    }

    @FunctionalInterface
    public interface WorkspaceAcquirer {
        Path acquire(Path workspace, String modelRef, boolean force, boolean dryRun, String hfToken)
                throws IOException, InterruptedException;
    }

    @FunctionalInterface
    public interface RemoteMetadataFetcher {
        LocalModelMetadataResolver.ModelMetadata inspect(String repoId, String revision)
                throws IOException, InterruptedException;
    }

    public LocalModelBootstrapService() {
        this(
                KompileHome.homeDirectory().toPath().toAbsolutePath().normalize(),
                KompileHome.installDirectory().toPath().toAbsolutePath().normalize(),
                new HuggingFaceModelLibrary(),
                InstalledCliExtensions::isLocalRuntimePresent,
                LocalModelBootstrapService::defaultConvert,
                LocalModelBootstrapService::defaultWorkspaceAcquire,
                null);
    }

    public LocalModelBootstrapService(Path kompileHome, Path installRoot) {
        this(
                kompileHome.toAbsolutePath().normalize(),
                installRoot == null
                        ? kompileHome.toAbsolutePath().normalize()
                        : installRoot.toAbsolutePath().normalize(),
                new HuggingFaceModelLibrary(kompileHome, installRoot),
                InstalledCliExtensions::isLocalRuntimePresent,
                LocalModelBootstrapService::defaultConvert,
                LocalModelBootstrapService::defaultWorkspaceAcquire,
                null);
    }

    /** Test seam for deterministic unit tests without network, subprocesses, or global home state. */
    LocalModelBootstrapService(
            Path kompileHome,
            Path installRoot,
            HuggingFaceModelLibrary library,
            BooleanSupplier localRuntimeCheck,
            ModelConverter converter,
            WorkspaceAcquirer workspaceAcquirer,
            RemoteMetadataFetcher remoteMetadataFetcher) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.installRoot = installRoot == null ? this.kompileHome : installRoot.toAbsolutePath().normalize();
        this.library = library != null ? library : new HuggingFaceModelLibrary(this.kompileHome, this.installRoot);
        this.localRuntimeCheck = localRuntimeCheck != null
                ? localRuntimeCheck : InstalledCliExtensions::isLocalRuntimePresent;
        this.converter = converter != null ? converter : LocalModelBootstrapService::defaultConvert;
        this.workspaceAcquirer = workspaceAcquirer != null
                ? workspaceAcquirer : LocalModelBootstrapService::defaultWorkspaceAcquire;
        this.remoteMetadataFetcher = remoteMetadataFetcher != null
                ? remoteMetadataFetcher
                : (repo, rev) -> LocalModelMetadataResolver.inspectRemoteHuggingFace(repo, rev, this.library);
    }

    /**
     * Inspect truthful on-disk readiness for every configured slot in {@code workspace}
     * (or global user selections when no workspace preset file exists).
     */
    public ObjectNode status(Path workspace, Path explicitPresetFile) throws IOException {
        Path normWorkspace = normalizeWorkspace(workspace);
        Path presetFile = resolvePresetFile(normWorkspace, explicitPresetFile);
        Path selectionsFile = resolveSelectionsFile(normWorkspace, presetFile != null);
        boolean localRuntimeInstalled = localRuntimeCheck.getAsBoolean();

        Map<String, SlotSpec> specs = loadPresetSpecs(presetFile);
        Map<String, String> overrides = loadSelections(selectionsFile);
        // Include any user-selected slot that is not declared in a preset file.
        for (var entry : overrides.entrySet()) {
            specs.putIfAbsent(entry.getKey(), new SlotSpec(
                    entry.getKey(), entry.getValue(), List.of(),
                    inferRoleFromSlotName(entry.getKey()),
                    inferRuntimeFromSlotName(entry.getKey()),
                    true, true, null));
        }

        List<ResolvedSlot> resolvedSlots = new ArrayList<>();
        int ready = 0;
        int notInstalled = 0;
        int runtimeMissing = 0;
        int needsConversion = 0;
        int providerDelegated = 0;
        int disabled = 0;

        for (SlotSpec spec : specs.values()) {
            String selected = overrides.getOrDefault(spec.name(), spec.defaultRef());
            ResolvedSlot resolved = resolveSlot(normWorkspace, spec, selected, localRuntimeInstalled);
            resolvedSlots.add(resolved);
            switch (resolved.state()) {
                case "READY" -> ready++;
                case "NOT_INSTALLED" -> notInstalled++;
                case "RUNTIME_MISSING" -> runtimeMissing++;
                case "NEEDS_CONVERSION" -> needsConversion++;
                case "PROVIDER_DELEGATED" -> providerDelegated++;
                case "DISABLED" -> disabled++;
                default -> { }
            }
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("schemaVersion", PRESETS_SCHEMA_VERSION);
        if (normWorkspace != null) out.put("workspace", normWorkspace.toString());
        if (presetFile != null) out.put("presetFile", presetFile.toString());
        out.put("selectionsFile", selectionsFile.toString());
        out.put("localRuntimeInstalled", localRuntimeInstalled);
        if (!localRuntimeInstalled) {
            out.put("localRuntimeInstallHint", OptionalToolAvailability.LOCAL_RUNTIME_INSTALL_HINT);
        }
        out.put("sharedCacheDir", LocalModelManagerService.defaultPipelinesCacheDir().toString());
        out.put("readyCount", ready);
        out.put("notInstalledCount", notInstalled);
        out.put("runtimeMissingCount", runtimeMissing);
        out.put("needsConversionCount", needsConversion);
        out.put("providerDelegatedCount", providerDelegated);
        out.put("disabledCount", disabled);

        ArrayNode slotsArr = out.putArray("slots");
        for (ResolvedSlot slot : resolvedSlots) {
            slotsArr.add(slotToJson(slot));
        }
        return out;
    }

    /**
     * Persist a user's model selection for a slot into {@code config/model-selections.json}
     * (never overwriting the spin's shipped {@code config/model-presets.json}).
     */
    public ObjectNode select(Path workspace, Path explicitPresetFile, String slotName, String modelRef)
            throws IOException {
        if (slotName == null || slotName.isBlank()) {
            throw new IllegalArgumentException("slot name is required");
        }
        if (modelRef == null || modelRef.isBlank()) {
            throw new IllegalArgumentException("model reference is required");
        }
        Path normWorkspace = normalizeWorkspace(workspace);
        Path presetFile = resolvePresetFile(normWorkspace, explicitPresetFile);
        Path selectionsFile = resolveSelectionsFile(normWorkspace, presetFile != null);

        Map<String, SlotSpec> specs = loadPresetSpecs(presetFile);
        String trimmedSlot = slotName.trim();
        String trimmedRef = modelRef.trim();

        SlotSpec spec = specs.get(trimmedSlot);
        if (spec != null && !spec.flexible() && !spec.options().isEmpty()
                && !spec.options().contains(trimmedRef) && !trimmedRef.equals(spec.defaultRef())) {
            throw new IllegalArgumentException("Slot '" + trimmedSlot + "' is fixed to options "
                    + spec.options() + " (got '" + trimmedRef + "')");
        }

        Map<String, String> selections = loadSelections(selectionsFile);
        selections.put(trimmedSlot, trimmedRef);
        saveSelections(selectionsFile, selections);

        ObjectNode result = status(normWorkspace, explicitPresetFile);
        result.put("selectedSlot", trimmedSlot);
        result.put("selectedModel", trimmedRef);
        return result;
    }

    /**
     * Acquire (and optionally convert) declared local models for the selected slots.
     */
    public ObjectNode bootstrap(BootstrapRequest request) throws IOException, InterruptedException {
        Path normWorkspace = normalizeWorkspace(request.workspace());
        Path presetFile = resolvePresetFile(normWorkspace, request.presetFile());
        Path selectionsFile = resolveSelectionsFile(normWorkspace, presetFile != null);
        Scope scope = request.scope() == null ? Scope.SHARED : request.scope();
        boolean localRuntimeInstalled = localRuntimeCheck.getAsBoolean();

        Map<String, SlotSpec> specs = loadPresetSpecs(presetFile);
        Map<String, String> overrides = loadSelections(selectionsFile);
        for (var entry : overrides.entrySet()) {
            specs.putIfAbsent(entry.getKey(), new SlotSpec(
                    entry.getKey(), entry.getValue(), List.of(),
                    inferRoleFromSlotName(entry.getKey()),
                    inferRuntimeFromSlotName(entry.getKey()),
                    true, true, null));
        }

        List<SlotSpec> targetSpecs = selectTargetSpecs(specs, request.slots(), request.includeAll());
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("scope", scope.name().toLowerCase(Locale.ROOT));
        out.put("dryRun", request.dryRun());
        out.put("localRuntimeInstalled", localRuntimeInstalled);
        if (normWorkspace != null) out.put("workspace", normWorkspace.toString());
        if (presetFile != null) out.put("presetFile", presetFile.toString());

        ArrayNode actions = out.putArray("actions");
        ArrayNode warnings = out.putArray("warnings");

        if (targetSpecs.isEmpty()) {
            warnings.add("No matching model slots configured. Add config/model-presets.json or select a slot first.");
            out.set("status", status(normWorkspace, presetFile));
            return out;
        }

        long availableDiskBytes = resolveAvailableDiskBytes(scope, normWorkspace);
        long totalRamBytes = resolveHostRamBytes();
        long plannedDownloadBytes = 0L;
        boolean anyFailed = false;

        for (SlotSpec spec : targetSpecs) {
            String selected = overrides.getOrDefault(spec.name(), spec.defaultRef());
            ResolvedSlot current = resolveSlot(normWorkspace, spec, selected, localRuntimeInstalled);
            ObjectNode step = actions.addObject();
            step.put("slot", spec.name());
            step.put("model", selected == null ? "" : selected);

            if ("PROVIDER_DELEGATED".equals(current.state())) {
                step.put("action", "skipped_provider");
                step.put("state", current.state());
                continue;
            }
            if ("DISABLED".equals(current.state())) {
                step.put("action", "skipped_disabled");
                step.put("state", current.state());
                continue;
            }
            if ("READY".equals(current.state()) && !request.force()) {
                step.put("action", "already_ready");
                step.put("state", current.state());
                if (current.localPath() != null) step.put("path", current.localPath().toString());
                if (current.metadata() != null) step.set("metadata", current.metadata().toJson());
                continue;
            }

            boolean needsLocalRuntime = requiresLocalRuntime(spec, selected);
            if (needsLocalRuntime && !localRuntimeInstalled) {
                step.put("action", "runtime_missing");
                step.put("state", "RUNTIME_MISSING");
                step.put("remediation", OptionalToolAvailability.LOCAL_RUNTIME_INSTALL_HINT);
                warnings.add("Slot '" + spec.name() + "' (" + selected + ") requires local-runtime. Run '"
                        + OptionalToolAvailability.LOCAL_RUNTIME_INSTALL_HINT + "' first.");
                anyFailed = true;
                continue;
            }

            // Remote preflight metadata (size + RAM check) when acquiring from HuggingFace.
            LocalModelMetadataResolver.ModelMetadata remoteMeta = null;
            if (KompileLocalModels.isHuggingFaceRepoId(selected)) {
                try {
                    remoteMeta = remoteMetadataFetcher.inspect(selected, null);
                    if (remoteMeta != null) {
                        step.set("metadata", remoteMeta.toJson());
                        if (remoteMeta.diskBytes() != null && remoteMeta.diskBytes() > 0L) {
                            plannedDownloadBytes += remoteMeta.diskBytes();
                            if (availableDiskBytes > 0L
                                    && (long) Math.ceil(plannedDownloadBytes * DISK_SAFETY_HEADROOM) > availableDiskBytes) {
                                String msg = "Insufficient free disk space for '" + selected + "' ("
                                        + formatBytes(remoteMeta.diskBytes()) + " needed, "
                                        + formatBytes(availableDiskBytes) + " free).";
                                step.put("action", "insufficient_disk");
                                step.put("state", "NOT_INSTALLED");
                                step.put("error", msg);
                                warnings.add(msg);
                                anyFailed = true;
                                continue;
                            }
                        }
                        if (remoteMeta.estimatedRamBytes() != null && totalRamBytes > 0L
                                && remoteMeta.estimatedRamBytes() > totalRamBytes) {
                            warnings.add("Model '" + selected + "' estimated RAM ("
                                    + formatBytes(remoteMeta.estimatedRamBytes())
                                    + ") exceeds host RAM (" + formatBytes(totalRamBytes) + ").");
                        }
                    }
                } catch (Exception inspectFailure) {
                    warnings.add("Could not pre-inspect remote metadata for '" + selected + "': "
                            + inspectFailure.getMessage());
                }
            }

            if (request.dryRun()) {
                step.put("action", "NEEDS_CONVERSION".equals(current.state()) ? "would_convert" : "would_download");
                step.put("state", current.state());
                continue;
            }

            try {
                Path localArtifactPath = current.localPath();
                boolean downloadedNow = false;
                if (localArtifactPath == null || !Files.exists(localArtifactPath) || request.force()) {
                    localArtifactPath = acquireModelArtifact(scope, normWorkspace, selected, request);
                    downloadedNow = true;
                }

                LocalModelMetadataResolver.ModelMetadata localMeta =
                        LocalModelMetadataResolver.inspectLocal(selected, localArtifactPath);
                boolean convertedNow = false;

                if (!localMeta.runnableDirectly()
                        && request.autoConvert()
                        && localRuntimeInstalled
                        && needsConversionFormat(localMeta.format())) {
                    Path convertRoot = normWorkspace != null ? normWorkspace : kompileHome;
                    converter.convert(convertRoot, selected, localArtifactPath, Map.of());
                    convertedNow = true;
                    localMeta = LocalModelMetadataResolver.inspectLocal(selected, localArtifactPath);
                }

                step.put("action", convertedNow
                        ? (downloadedNow ? "downloaded_and_converted" : "converted")
                        : "downloaded");
                step.put("state", localMeta.runnableDirectly() ? "READY" : "NEEDS_CONVERSION");
                if (localArtifactPath != null) step.put("path", localArtifactPath.toString());
                step.set("metadata", localMeta.toJson());
            } catch (Exception failure) {
                step.put("action", "failed");
                step.put("error", failure.getMessage() != null ? failure.getMessage() : failure.toString());
                warnings.add("Failed to bootstrap slot '" + spec.name() + "' (" + selected + "): "
                        + (failure.getMessage() != null ? failure.getMessage() : failure.toString()));
                anyFailed = true;
            }
        }

        out.put("plannedDownloadBytes", plannedDownloadBytes);
        if (anyFailed && !request.dryRun()) {
            out.put("ok", false);
        }
        out.set("status", status(normWorkspace, presetFile));
        return out;
    }

    /**
     * Resolve the active configured model reference and optional on-disk path for any matching
     * slot name (e.g., {@code "embedding"}, {@code "embeddingEnglish"}, {@code "speech"}).
     * Returns empty if no slot is configured or the slot is disabled / provider-delegated.
     */
    public Optional<ResolvedSlot> resolveActiveSlot(Path workspace, String... slotNames) {
        if (slotNames == null || slotNames.length == 0) return Optional.empty();
        try {
            Path normWorkspace = normalizeWorkspace(workspace);
            Path presetFile = resolvePresetFile(normWorkspace, null);
            Path selectionsFile = resolveSelectionsFile(normWorkspace, presetFile != null);
            Map<String, SlotSpec> specs = loadPresetSpecs(presetFile);
            Map<String, String> overrides = loadSelections(selectionsFile);
            boolean runtimeInstalled = localRuntimeCheck.getAsBoolean();

            for (String candidateName : slotNames) {
                if (candidateName == null || candidateName.isBlank()) continue;
                SlotSpec spec = specs.get(candidateName);
                String selected = overrides.get(candidateName);
                if (selected == null && spec != null) {
                    selected = spec.defaultRef();
                }
                if (selected == null || selected.isBlank()
                        || isProviderSentinel(selected) || isDisabledSentinel(selected)) {
                    continue;
                }
                SlotSpec effectiveSpec = spec != null ? spec : new SlotSpec(
                        candidateName, selected, List.of(),
                        inferRoleFromSlotName(candidateName),
                        inferRuntimeFromSlotName(candidateName),
                        true, true, null);
                return Optional.of(resolveSlot(normWorkspace, effectiveSpec, selected, runtimeInstalled));
            }
        } catch (IOException ignored) {
            // Fall through to empty when workspace config is unreadable.
        }
        return Optional.empty();
    }

    /** Human-readable status table for CLI output ({@code kompile local-models presets} / {@code kronicle models status}). */
    public static String formatStatusText(ObjectNode status) {
        StringBuilder sb = new StringBuilder();
        boolean runtime = status.path("localRuntimeInstalled").asBoolean(false);
        sb.append("Local Model Runtime: ").append(runtime ? "installed" : "NOT installed");
        if (!runtime && status.hasNonNull("localRuntimeInstallHint")) {
            sb.append(" (run '").append(status.path("localRuntimeInstallHint").asText()).append("')");
        }
        sb.append("\n");
        if (status.hasNonNull("workspace")) {
            sb.append("Workspace:           ").append(status.path("workspace").asText()).append("\n");
        }
        if (status.hasNonNull("presetFile")) {
            sb.append("Presets:             ").append(status.path("presetFile").asText()).append("\n");
        }
        sb.append("Shared cache:        ").append(status.path("sharedCacheDir").asText("")).append("\n\n");

        JsonNode slots = status.path("slots");
        if (!slots.isArray() || slots.isEmpty()) {
            sb.append("No model slots declared. Use 'kompile local-models select <slot> <owner/model>' "
                    + "or add config/model-presets.json.\n");
            return sb.toString();
        }
        sb.append(String.format("%-22s %-34s %-18s %s%n", "SLOT", "MODEL", "STATE", "DETAILS"));
        sb.append(String.format("%-22s %-34s %-18s %s%n", "----", "-----", "-----", "-------"));
        for (JsonNode slot : slots) {
            String name = slot.path("slot").asText("");
            String model = slot.path("selected").asText("");
            String state = slot.path("state").asText("");
            StringBuilder detail = new StringBuilder();
            JsonNode meta = slot.path("metadata");
            if (meta.isObject()) {
                if (meta.hasNonNull("format")) detail.append(meta.path("format").asText());
                if (meta.hasNonNull("embeddingDim")) detail.append(" ").append(meta.path("embeddingDim").asInt()).append("d");
                if (meta.hasNonNull("maxSequenceLength")) detail.append(" ctx=").append(meta.path("maxSequenceLength").asInt());
                if (meta.hasNonNull("diskBytes")) detail.append(" ").append(formatBytes(meta.path("diskBytes").asLong()));
            }
            if (detail.isEmpty() && slot.hasNonNull("remediation")) {
                detail.append(slot.path("remediation").asText());
            }
            sb.append(String.format("%-22s %-34s %-18s %s%n", name, model, state, detail.toString().trim()));
        }
        return sb.toString();
    }

    private ResolvedSlot resolveSlot(
            Path workspace, SlotSpec spec, String selectedRef, boolean localRuntimeInstalled) throws IOException {
        if (selectedRef == null || selectedRef.isBlank() || isDisabledSentinel(selectedRef)) {
            return new ResolvedSlot(spec, selectedRef == null ? "none" : selectedRef,
                    "DISABLED", null, null, null, null);
        }
        if (isProviderSentinel(selectedRef)) {
            return new ResolvedSlot(spec, selectedRef, "PROVIDER_DELEGATED", null, null, null,
                    "Uses active chat/multimodal provider");
        }

        FoundArtifact found = findOnDiskArtifact(workspace, selectedRef);
        boolean needsRuntime = requiresLocalRuntime(spec, selectedRef);

        if (found != null) {
            LocalModelMetadataResolver.ModelMetadata meta =
                    LocalModelMetadataResolver.inspectLocal(selectedRef, found.path());
            if (needsRuntime && !localRuntimeInstalled) {
                return new ResolvedSlot(spec, selectedRef, "RUNTIME_MISSING", found.scope(), found.path(), meta,
                        "Run '" + OptionalToolAvailability.LOCAL_RUNTIME_INSTALL_HINT + "'");
            }
            if (!meta.runnableDirectly() && needsConversionFormat(meta.format())) {
                return new ResolvedSlot(spec, selectedRef, "NEEDS_CONVERSION", found.scope(), found.path(), meta,
                        "Run 'kompile local-models bootstrap --slot " + spec.name() + "' to convert");
            }
            return new ResolvedSlot(spec, selectedRef, "READY", found.scope(), found.path(), meta, null);
        }

        if (needsRuntime && !localRuntimeInstalled) {
            return new ResolvedSlot(spec, selectedRef, "RUNTIME_MISSING", null, null, null,
                    "Run '" + OptionalToolAvailability.LOCAL_RUNTIME_INSTALL_HINT + "' then bootstrap");
        }
        return new ResolvedSlot(spec, selectedRef, "NOT_INSTALLED", null, null, null,
                "Run 'kompile local-models bootstrap --slot " + spec.name() + "'");
    }

    private record FoundArtifact(String scope, Path path) { }

    private FoundArtifact findOnDiskArtifact(Path workspace, String modelRef) {
        if (modelRef == null || modelRef.isBlank()) return null;
        String trimmed = modelRef.trim();

        // 1. Direct filesystem path
        Path direct = Path.of(trimmed.startsWith("~/")
                ? System.getProperty("user.home") + trimmed.substring(1) : trimmed);
        if (Files.exists(direct)) {
            return new FoundArtifact("local", direct.toAbsolutePath().normalize());
        }

        // 2. Workspace-local project inventory (<workspace>/data/models)
        if (workspace != null && Files.isDirectory(workspace)) {
            for (Map<String, Object> item : LocalProjectModelBootstrap.inventory(workspace)) {
                String id = String.valueOf(item.getOrDefault("modelId", ""));
                String repo = String.valueOf(item.getOrDefault("sourceRepository", ""));
                if (matchesModelId(trimmed, id) || matchesModelId(trimmed, repo)) {
                    Object pathObj = item.get("path");
                    if (pathObj != null && !String.valueOf(pathObj).isBlank()) {
                        Path candidate = Path.of(String.valueOf(pathObj));
                        if (Files.exists(candidate)) {
                            return new FoundArtifact("workspace", candidate.toAbsolutePath().normalize());
                        }
                    }
                }
            }
            Path wsDataModels = workspace.resolve("data").resolve("models");
            Path wsMatch = searchDirectoryForModel(wsDataModels, trimmed);
            if (wsMatch != null) {
                return new FoundArtifact("workspace", wsMatch);
            }
        }

        // 3. Shared HuggingFace pipeline cache (~/.cache/kompile/models/pipelines)
        Path pipelinesDir = LocalModelManagerService.defaultPipelinesCacheDir();
        if (Files.isDirectory(pipelinesDir)) {
            Path exact = pipelinesDir.resolve(trimmed.replace("/", "_"));
            if (Files.isDirectory(exact) && hasAnyWeightFile(exact)) {
                return new FoundArtifact("shared", exact.toAbsolutePath().normalize());
            }
            Path match = searchDirectoryForModel(pipelinesDir, trimmed);
            if (match != null) {
                return new FoundArtifact("shared", match);
            }
        }

        // 4. Shared Kompile models directories (~/.kompile/models, <installRoot>/models)
        for (Path dir : List.of(kompileHome.resolve("models"), installRoot.resolve("models"))) {
            Path match = searchDirectoryForModel(dir, trimmed);
            if (match != null) {
                return new FoundArtifact("shared", match);
            }
        }

        // 5. Shared DL4J Whisper cache (~/.cache/dl4j-whisper-models)
        Path whisperCache = KompileHome.userHomeDirectory().resolve(".cache").resolve("dl4j-whisper-models");
        if (Files.isDirectory(whisperCache)) {
            Path match = searchDirectoryForModel(whisperCache, trimmed);
            if (match != null) {
                return new FoundArtifact("shared", match);
            }
        }

        return null;
    }

    private Path searchDirectoryForModel(Path root, String modelRef) {
        if (root == null || !Files.isDirectory(root)) return null;
        try (Stream<Path> walk = Files.walk(root, 3)) {
            return walk.filter(p -> !p.equals(root))
                    .filter(p -> matchesPath(modelRef, p))
                    .filter(p -> Files.isRegularFile(p) || hasAnyWeightFile(p))
                    .findFirst()
                    .map(Path::toAbsolutePath)
                    .map(Path::normalize)
                    .orElse(null);
        } catch (IOException ignored) {
            return null;
        }
    }

    private boolean matchesPath(String modelRef, Path candidate) {
        String name = candidate.getFileName() == null ? "" : candidate.getFileName().toString();
        String stripped = stripExtension(name);
        if (matchesModelId(modelRef, name) || matchesModelId(modelRef, stripped)) {
            return true;
        }
        String sanitized = modelRef.replace("/", "_");
        return name.equalsIgnoreCase(sanitized) || stripped.equalsIgnoreCase(sanitized);
    }

    private static boolean matchesModelId(String requested, String candidate) {
        if (requested == null || candidate == null || candidate.isBlank()) return false;
        String r = requested.trim().toLowerCase(Locale.ROOT);
        String c = candidate.trim().toLowerCase(Locale.ROOT);
        if (r.equals(c)) return true;
        String rShort = r.contains("/") ? r.substring(r.lastIndexOf('/') + 1) : r;
        String cShort = c.contains("/") ? c.substring(c.lastIndexOf('/') + 1) : c;
        return rShort.equals(cShort);
    }

    private static boolean hasAnyWeightFile(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return false;
        try (Stream<Path> walk = Files.walk(dir, 3)) {
            return walk.filter(Files::isRegularFile).anyMatch(p -> {
                String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return lower.endsWith(".sdz") || lower.endsWith(".fb")
                        || lower.endsWith(".gguf") || lower.endsWith(".ggml")
                        || lower.endsWith(".onnx") || lower.endsWith(".safetensors")
                        || lower.endsWith(".bin") || lower.endsWith(".pt");
            });
        } catch (IOException ignored) {
            return false;
        }
    }

    private Path acquireModelArtifact(Scope scope, Path workspace, String modelRef, BootstrapRequest request)
            throws IOException, InterruptedException {
        if (scope == Scope.WORKSPACE && workspace != null) {
            return workspaceAcquirer.acquire(workspace, modelRef, request.force(), false, request.hfToken());
        }
        if (KompileLocalModels.isHuggingFaceRepoId(modelRef)) {
            ObjectNode downloaded = library.download(modelRef, null, request.hfToken());
            String pathStr = downloaded.path("path").asText(downloaded.path("directory").asText(""));
            if (!pathStr.isBlank()) {
                return Path.of(pathStr).toAbsolutePath().normalize();
            }
            Path expected = LocalModelManagerService.defaultPipelinesCacheDir().resolve(modelRef.replace("/", "_"));
            if (Files.exists(expected)) return expected;
        }
        // Fallback for non-HF local/catalog ids (delegates through LocalProjectModelAcquisition).
        Path targetRoot = workspace != null ? workspace : kompileHome;
        return workspaceAcquirer.acquire(targetRoot, modelRef, request.force(), false, request.hfToken());
    }

    private static Path defaultWorkspaceAcquire(
            Path workspace, String modelRef, boolean force, boolean dryRun, String hfToken)
            throws IOException, InterruptedException {
        Map<String, Object> opts = new LinkedHashMap<>();
        if (hfToken != null && !hfToken.isBlank()) opts.put("hfToken", hfToken);
        LocalProjectModelAcquisition.Result result = LocalProjectModelAcquisition.acquire(
                workspace, modelRef, opts, force, dryRun);
        return result.modelPath();
    }

    private static Map<String, Object> defaultConvert(
            Path workspace, String modelId, Path sourcePath, Map<String, Object> options)
            throws IOException, InterruptedException {
        Map<String, Object> opts = new LinkedHashMap<>(options == null ? Map.of() : options);
        opts.putIfAbsent("modelId", modelId);
        Path inputFile = findPrimaryConvertibleFile(sourcePath);
        if (inputFile == null) {
            throw new IOException("No convertible ONNX/SafeTensors file found under " + sourcePath);
        }
        Path outputDir = Files.isDirectory(sourcePath) ? sourcePath : sourcePath.getParent();
        String baseName = modelId.replace("/", "_").replaceAll("[^A-Za-z0-9._-]", "_");
        Path outputFile = outputDir.resolve(baseName + ".sdz");
        return LocalProjectModelBootstrap.convert(workspace, inputFile, outputFile, null, opts);
    }

    private static Path findPrimaryConvertibleFile(Path sourcePath) throws IOException {
        if (sourcePath == null || !Files.exists(sourcePath)) return null;
        if (Files.isRegularFile(sourcePath)) return sourcePath;
        try (Stream<Path> walk = Files.walk(sourcePath, 3)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> {
                        String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return lower.endsWith(".onnx") || lower.endsWith(".safetensors");
                    })
                    .findFirst()
                    .orElse(null);
        }
    }

    private Map<String, SlotSpec> loadPresetSpecs(Path presetFile) throws IOException {
        Map<String, SlotSpec> out = new LinkedHashMap<>();
        if (presetFile == null || !Files.isRegularFile(presetFile)) return out;
        JsonNode root = MAPPER.readTree(presetFile.toFile());
        JsonNode slots = root.path("slots");
        if (!slots.isObject()) return out;
        Iterator<Map.Entry<String, JsonNode>> fields = slots.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String slotName = entry.getKey();
            JsonNode node = entry.getValue();
            if (!node.isObject()) continue;
            String defaultRef = firstNonBlank(
                    node.path("default").asText(null),
                    node.path("repo").asText(null),
                    node.path("model").asText(null));
            List<String> options = new ArrayList<>();
            JsonNode optsNode = node.path("options");
            if (optsNode.isArray()) {
                for (JsonNode opt : optsNode) {
                    String val = opt.asText("").trim();
                    if (!val.isEmpty()) options.add(val);
                }
            }
            String role = firstNonBlank(node.path("role").asText(null), inferRoleFromSlotName(slotName));
            String runtime = firstNonBlank(node.path("runtime").asText(null), inferRuntimeFromSlotName(slotName));
            boolean bootstrapByDefault = node.has("bootstrapByDefault")
                    ? node.path("bootstrapByDefault").asBoolean(false)
                    : node.path("required").asBoolean(false);
            boolean flexible = node.path("flexible").asBoolean(true);
            String notes = node.path("notes").asText(null);
            out.put(slotName, new SlotSpec(
                    slotName, defaultRef, List.copyOf(options), role, runtime, bootstrapByDefault, flexible, notes));
        }
        return out;
    }

    private Map<String, String> loadSelections(Path selectionsFile) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (selectionsFile == null || !Files.isRegularFile(selectionsFile)) return out;
        JsonNode root = MAPPER.readTree(selectionsFile.toFile());
        JsonNode selections = root.has("selections") ? root.path("selections") : root;
        if (!selections.isObject()) return out;
        Iterator<Map.Entry<String, JsonNode>> fields = selections.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (entry.getValue().isTextual()) {
                String value = entry.getValue().asText("").trim();
                if (!value.isEmpty()) out.put(entry.getKey(), value);
            }
        }
        return out;
    }

    private void saveSelections(Path selectionsFile, Map<String, String> selections) throws IOException {
        Files.createDirectories(selectionsFile.getParent());
        ObjectNode root = MAPPER.createObjectNode();
        root.put("schemaVersion", SELECTIONS_SCHEMA_VERSION);
        root.put("updatedAt", Instant.now().toString());
        ObjectNode mapNode = root.putObject("selections");
        selections.forEach(mapNode::put);
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(selectionsFile.toFile(), root);
    }

    private List<SlotSpec> selectTargetSpecs(
            Map<String, SlotSpec> specs, List<String> requestedSlots, boolean includeAll) {
        if (requestedSlots != null && !requestedSlots.isEmpty()) {
            List<SlotSpec> selected = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (String slot : requestedSlots) {
                if (slot == null || slot.isBlank()) continue;
                String key = slot.trim();
                if (!seen.add(key)) continue;
                SlotSpec spec = specs.get(key);
                if (spec == null) {
                    throw new IllegalArgumentException("Unknown model slot '" + key
                            + "'. Available slots: " + specs.keySet());
                }
                selected.add(spec);
            }
            return selected;
        }
        if (includeAll) {
            return new ArrayList<>(specs.values());
        }
        List<SlotSpec> defaults = specs.values().stream().filter(SlotSpec::bootstrapByDefault).toList();
        return defaults.isEmpty() ? new ArrayList<>(specs.values()) : defaults;
    }

    private ObjectNode slotToJson(ResolvedSlot resolved) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("slot", resolved.spec().name());
        if (resolved.spec().role() != null) node.put("role", resolved.spec().role());
        if (resolved.spec().defaultRef() != null) node.put("default", resolved.spec().defaultRef());
        node.put("selected", resolved.selectedRef() == null ? "" : resolved.selectedRef());
        node.put("bootstrapByDefault", resolved.spec().bootstrapByDefault());
        node.put("flexible", resolved.spec().flexible());
        if (resolved.spec().runtime() != null) node.put("runtime", resolved.spec().runtime());
        node.put("state", resolved.state());
        if (resolved.scope() != null) node.put("scope", resolved.scope());
        if (resolved.localPath() != null) node.put("path", resolved.localPath().toString());
        if (resolved.metadata() != null) node.set("metadata", resolved.metadata().toJson());
        if (resolved.remediation() != null) node.put("remediation", resolved.remediation());
        ArrayNode opts = node.putArray("options");
        resolved.spec().options().forEach(opts::add);
        return node;
    }

    private Path normalizeWorkspace(Path workspace) {
        return workspace == null ? null : workspace.toAbsolutePath().normalize();
    }

    private Path resolvePresetFile(Path workspace, Path explicitPresetFile) {
        if (explicitPresetFile != null) {
            return explicitPresetFile.toAbsolutePath().normalize();
        }
        if (workspace != null) {
            Path wsPreset = workspace.resolve(CONFIG_DIR).resolve(PRESETS_FILENAME);
            if (Files.isRegularFile(wsPreset)) return wsPreset;
        }
        Path homePreset = kompileHome.resolve(CONFIG_DIR).resolve(PRESETS_FILENAME);
        return Files.isRegularFile(homePreset) ? homePreset : null;
    }

    private Path resolveSelectionsFile(Path workspace, boolean hasWorkspacePreset) {
        if (workspace != null && (hasWorkspacePreset || Files.isDirectory(workspace.resolve(CONFIG_DIR)))) {
            return workspace.resolve(CONFIG_DIR).resolve(SELECTIONS_FILENAME);
        }
        return kompileHome.resolve(CONFIG_DIR).resolve(SELECTIONS_FILENAME);
    }

    private long resolveAvailableDiskBytes(Scope scope, Path workspace) {
        Path probe = scope == Scope.WORKSPACE && workspace != null
                ? workspace
                : LocalModelManagerService.defaultPipelinesCacheDir();
        Path existing = probe;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) return -1L;
        try {
            FileStore store = Files.getFileStore(existing);
            return store.getUsableSpace();
        } catch (IOException ignored) {
            return -1L;
        }
    }

    private static long resolveHostRamBytes() {
        try {
            long bytes = HardwareAutoConfigurator.detectSystemRamBytes();
            if (bytes > 0) {
                return bytes;
            }
        } catch (Throwable ignored) {
            // Fall through when hardware detection is unavailable in constrained environments.
        }
        return -1L;
    }

    private static boolean requiresLocalRuntime(SlotSpec spec, String selectedRef) {
        if (isProviderSentinel(selectedRef) || isDisabledSentinel(selectedRef)) return false;
        String runtime = spec.runtime() == null ? "" : spec.runtime().toLowerCase(Locale.ROOT);
        if (runtime.contains("provider") && !runtime.contains("local")) return false;
        return runtime.contains("local-runtime")
                || runtime.contains("samediff")
                || runtime.contains("pipeline-serving")
                || runtime.contains("loader-audio")
                || "embedding".equalsIgnoreCase(spec.role())
                || "reranker".equalsIgnoreCase(spec.role())
                || "vision-ocr".equalsIgnoreCase(spec.role());
    }

    private static boolean needsConversionFormat(String format) {
        return "onnx".equalsIgnoreCase(format) || "safetensors".equalsIgnoreCase(format);
    }

    static boolean isProviderSentinel(String ref) {
        return ref != null && PROVIDER_SENTINELS.contains(ref.trim().toLowerCase(Locale.ROOT));
    }

    static boolean isDisabledSentinel(String ref) {
        return ref != null && DISABLED_SENTINELS.contains(ref.trim().toLowerCase(Locale.ROOT));
    }

    private static String inferRoleFromSlotName(String slot) {
        String lower = slot == null ? "" : slot.toLowerCase(Locale.ROOT);
        if (lower.contains("embed")) return "embedding";
        if (lower.contains("rerank")) return "reranker";
        if (lower.contains("speech") || lower.contains("audio") || lower.contains("stt")) return "speech";
        if (lower.contains("vision") || lower.contains("ocr") || lower.contains("vlm")) return "vision-ocr";
        if (lower.contains("llm") || lower.contains("chat")) return "llm";
        return "model";
    }

    private static String inferRuntimeFromSlotName(String slot) {
        String role = inferRoleFromSlotName(slot);
        return switch (role) {
            case "speech" -> "kompile-loader-audio / dictation";
            case "llm" -> "local-runtime";
            default -> "local-runtime";
        };
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024.0) return String.format(Locale.ROOT, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024.0) return String.format(Locale.ROOT, "%.1f MB", mb);
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0);
    }
}
