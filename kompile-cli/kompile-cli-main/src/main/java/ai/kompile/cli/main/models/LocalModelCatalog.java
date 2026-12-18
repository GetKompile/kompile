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
import ai.kompile.cli.common.SafePaths;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Local model catalog under {@code ~/.kompile/models/} for models and PEFT adapters produced
 * by fine-tuning, abliteration, alignment, distillation, optimization, or user registration.
 *
 * <p>Persists a lightweight {@code catalog.json} index while self-healing from disk manifests
 * ({@code training-artifact.json}) so artifacts written by {@code ModelWorkflowSubprocessMain}
 * or {@code kompile-model-staging} are always discoverable, servable, and removable.</p>
 */
public final class LocalModelCatalog {

    public static final String CATALOG_FILE = "catalog.json";
    public static final String TRAINING_MANIFEST_FILE = "training-artifact.json";
    public static final String ARTIFACT_SCHEMA_VERSION = "kompile.training-artifact.v1";
    public static final String KIND_MODEL = "MODEL";
    public static final String KIND_PEFT_ADAPTER = "PEFT_ADAPTER";

    public static final List<String> COMPANION_ASSET_NAMES = List.of(
            "tokenizer.json",
            "tokenizer_config.json",
            "config.json",
            "generation_config.json",
            "special_tokens_map.json",
            "vocab.json",
            "merges.txt",
            "tokenizer.model",
            "chat_template.jinja",
            "added_tokens.json"
    );

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern SAFE_MODEL_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");

    private LocalModelCatalog() {
    }

    public record Entry(
            String id,
            String artifactKind,
            String workflowType,
            String baseModelId,
            String path,
            String modelFile,
            String format,
            boolean deployable,
            long sizeBytes,
            String createdAt,
            String manifestPath,
            Map<String, Object> metrics,
            Map<String, Object> dataset,
            List<String> tags
    ) {
        public boolean isAdapterOnly() {
            return KIND_PEFT_ADAPTER.equalsIgnoreCase(artifactKind) || !deployable;
        }
    }

    public static Path catalogRoot(Path kompileHome) {
        Path base = kompileHome != null ? kompileHome : KompileHome.homeDirectory().toPath();
        return SafePaths.resolveTrustedPrefix(base).resolve("models").toAbsolutePath().normalize();
    }

    public static Path catalogIndexFile(Path kompileHome) {
        return catalogRoot(kompileHome).resolve(CATALOG_FILE);
    }

    public static Path modelDirectory(Path kompileHome, String modelId) {
        String cleanId = requireValidModelId(modelId);
        Path root = catalogRoot(kompileHome);
        Path dir = root.resolve(cleanId).normalize();
        if (!dir.startsWith(root) || dir.equals(root)) {
            throw new IllegalArgumentException("Invalid modelId outside local catalog root: " + modelId);
        }
        return dir;
    }

    public static String requireValidModelId(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            throw new IllegalArgumentException("modelId is required");
        }
        String clean = modelId.trim();
        if (!SAFE_MODEL_ID.matcher(clean).matches() || clean.contains("..")) {
            throw new IllegalArgumentException(
                    "Invalid modelId '" + modelId + "' (use letters, digits, '.', '_', '-')");
        }
        return clean;
    }

    public static String sanitizeModelId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "model-" + System.currentTimeMillis();
        }
        String cleaned = raw.trim()
                .replace('/', '-')
                .replace('\\', '-')
                .replaceAll("[^A-Za-z0-9._-]+", "-")
                .replaceAll("^-+", "")
                .replaceAll("-+$", "");
        if (cleaned.isEmpty() || !Character.isLetterOrDigit(cleaned.charAt(0))) {
            cleaned = "m-" + cleaned;
        }
        if (cleaned.length() > 120) {
            cleaned = cleaned.substring(0, 120);
        }
        return cleaned;
    }

    /**
     * Registers a model or PEFT adapter into {@code ~/.kompile/models/<modelId>/}, copying files
     * if {@code sourcePath} lives outside the target directory and propagating companion tokenizer/config
     * files from {@code baseModelDir} when missing.
     */
    public static Entry register(Path kompileHome,
                                 String modelId,
                                 Path sourcePath,
                                 String baseModelId,
                                 Path baseModelDir,
                                 String workflowType,
                                 String artifactKind,
                                 Map<String, Object> metrics,
                                 Map<String, Object> dataset,
                                 List<String> tags) throws IOException {
        String cleanId = requireValidModelId(modelId);
        if (sourcePath == null || !Files.exists(sourcePath)) {
            throw new IOException("Model artifact path does not exist: " + sourcePath);
        }
        Path normSource = sourcePath.toAbsolutePath().normalize();
        Path targetDir = modelDirectory(kompileHome, cleanId);
        Files.createDirectories(targetDir);

        // Copy payload into ~/.kompile/models/<cleanId>/ if source is elsewhere
        if (Files.isRegularFile(normSource)) {
            Path destFile = targetDir.resolve(normSource.getFileName());
            if (!destFile.equals(normSource)) {
                Files.copy(normSource, destFile, StandardCopyOption.REPLACE_EXISTING);
            }
            copyCompanionAssets(normSource.getParent(), targetDir);
        } else if (Files.isDirectory(normSource) && !normSource.equals(targetDir)) {
            copyDirectoryShallow(normSource, targetDir);
        }

        if (baseModelDir != null && Files.isDirectory(baseModelDir)) {
            copyCompanionAssets(baseModelDir, targetDir);
        }

        // Read existing training-artifact.json if present so we preserve rich metadata
        Path manifestPath = targetDir.resolve(TRAINING_MANIFEST_FILE);
        ObjectNode manifest = Files.isRegularFile(manifestPath)
                ? (ObjectNode) MAPPER.readTree(manifestPath.toFile())
                : MAPPER.createObjectNode();

        Path primaryModelFile = findPrimaryArtifactFile(targetDir, manifest.path("modelFile").asText(null));
        if (primaryModelFile == null) {
            throw new IOException("No supported model artifact (.sdz, .fb, .gguf, .safetensors, adapter) found in " + targetDir);
        }

        String effKind = (artifactKind != null && !artifactKind.isBlank())
                ? artifactKind.trim().toUpperCase(Locale.ROOT)
                : manifest.path("artifactKind").asText(KIND_MODEL);
        boolean deployable = !KIND_PEFT_ADAPTER.equalsIgnoreCase(effKind);
        String effWorkflow = (workflowType != null && !workflowType.isBlank())
                ? workflowType.trim().toUpperCase(Locale.ROOT)
                : manifest.path("trainingType").asText("IMPORTED");
        String effBaseModel = (baseModelId != null && !baseModelId.isBlank())
                ? baseModelId.trim()
                : manifest.path("baseModelId").asText("");
        String createdAt = manifest.path("createdAt").asText(null);
        if (createdAt == null || createdAt.isBlank()) {
            createdAt = Instant.now().toString();
        }
        String fileName = primaryModelFile.getFileName().toString();
        String format = inferFormat(fileName);

        manifest.put("schemaVersion", ARTIFACT_SCHEMA_VERSION);
        manifest.put("createdAt", createdAt);
        manifest.put("trainedModelId", cleanId);
        manifest.put("baseModelId", effBaseModel);
        manifest.put("trainingType", effWorkflow);
        manifest.put("artifactKind", effKind);
        manifest.put("outputDir", targetDir.toString());
        manifest.put("manifestFile", TRAINING_MANIFEST_FILE);
        manifest.put("modelFile", fileName);
        manifest.put("modelPath", primaryModelFile.toString());
        manifest.put("modelFormat", format);
        manifest.put("deployable", deployable);
        manifest.put("exportable", true);
        manifest.put("registryEligible", true);
        if (metrics != null && !metrics.isEmpty()) {
            manifest.set("metrics", MAPPER.valueToTree(metrics));
        }
        if (dataset != null && !dataset.isEmpty()) {
            manifest.set("dataset", MAPPER.valueToTree(dataset));
        }
        if (tags != null && !tags.isEmpty()) {
            manifest.set("tags", MAPPER.valueToTree(tags));
        }
        writeJsonAtomic(manifestPath, manifest);

        Entry entry = buildEntryFromDirectory(cleanId, targetDir, manifest);
        upsertCatalogIndex(kompileHome, entry);
        return entry;
    }

    /**
     * Lists all catalog entries by reconciling {@code catalog.json} with {@code ~/.kompile/models/*}
     * directories that contain a {@code training-artifact.json} or model payload.
     */
    public static List<Entry> list(Path kompileHome) {
        Path root = catalogRoot(kompileHome);
        Path pipelines = root.resolve("pipelines");
        Path tokenizers = root.resolve("tokenizers");
        Map<String, Entry> byIdLower = new LinkedHashMap<>();

        // 1. Existing catalog.json entries whose directories still exist
        Path indexFile = catalogIndexFile(kompileHome);
        if (Files.isRegularFile(indexFile)) {
            try {
                JsonNode rootNode = MAPPER.readTree(indexFile.toFile());
                JsonNode arr = rootNode.path("models");
                if (arr.isArray()) {
                    for (JsonNode n : arr) {
                        String id = n.path("id").asText("").trim();
                        String dirStr = n.path("path").asText("").trim();
                        if (id.isEmpty() || dirStr.isEmpty()) continue;
                        Path dir = Path.of(dirStr);
                        if (!Files.exists(dir)) continue;
                        Entry e = entryFromJson(n, dir);
                        byIdLower.put(id.toLowerCase(Locale.ROOT), e);
                    }
                }
            } catch (IOException ignored) {
                // Reconcile from filesystem below.
            }
        }

        // 2. Scan ~/.kompile/models/<dir>/ for training-artifact.json
        if (Files.isDirectory(root)) {
            try (Stream<Path> children = Files.list(root)) {
                children.filter(Files::isDirectory)
                        .filter(p -> !p.equals(pipelines) && !p.equals(tokenizers))
                        .filter(p -> !p.getFileName().toString().startsWith("."))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .forEach(dir -> {
                            Path manifestFile = dir.resolve(TRAINING_MANIFEST_FILE);
                            if (!Files.isRegularFile(manifestFile)) return;
                            try {
                                JsonNode manifest = MAPPER.readTree(manifestFile.toFile());
                                String id = manifest.path("trainedModelId").asText("").trim();
                                if (id.isEmpty()) {
                                    id = dir.getFileName().toString();
                                }
                                Entry e = buildEntryFromDirectory(id, dir, manifest);
                                if (e != null) {
                                    byIdLower.put(id.toLowerCase(Locale.ROOT), e);
                                }
                            } catch (IOException ignored) {
                                // Skip malformed manifest.
                            }
                        });
            } catch (IOException ignored) {
                // Best effort.
            }
        }

        return new ArrayList<>(byIdLower.values());
    }

    public static Optional<Entry> find(Path kompileHome, String modelId) {
        if (modelId == null || modelId.isBlank()) return Optional.empty();
        String needle = modelId.trim();
        for (Entry e : list(kompileHome)) {
            if (e.id().equalsIgnoreCase(needle)) {
                return Optional.of(e);
            }
        }
        return Optional.empty();
    }

    /** Removes a catalog model directory under {@code ~/.kompile/models/<id>} and updates {@code catalog.json}. */
    public static boolean remove(Path kompileHome, String modelId) throws IOException {
        if (modelId == null || modelId.isBlank()) return false;
        String clean = modelId.trim();
        Path root = catalogRoot(kompileHome);
        Optional<Entry> existing = find(kompileHome, clean);
        Path targetDir = existing.map(e -> Path.of(e.path()).toAbsolutePath().normalize())
                .orElseGet(() -> root.resolve(clean).normalize());

        if (!targetDir.startsWith(root) || targetDir.equals(root)) {
            throw new IOException("Refusing to remove catalog entry outside " + root + ": " + clean);
        }
        boolean deleted = false;
        if (Files.exists(targetDir)) {
            deleteTree(targetDir);
            deleted = true;
        }
        removeFromCatalogIndex(kompileHome, clean);
        return deleted || existing.isPresent();
    }

    /**
     * Returns {@code true} if {@code directory} carries a {@code training-artifact.json} explicitly
     * marking it as a non-standalone {@code PEFT_ADAPTER}.
     */
    public static boolean isAdapterOnlyDirectory(Path directory) {
        if (directory == null || !Files.isDirectory(directory)) return false;
        Path manifestFile = directory.resolve(TRAINING_MANIFEST_FILE);
        if (!Files.isRegularFile(manifestFile)) return false;
        try {
            JsonNode manifest = MAPPER.readTree(manifestFile.toFile());
            String kind = manifest.path("artifactKind").asText("");
            if (KIND_PEFT_ADAPTER.equalsIgnoreCase(kind)) {
                return true;
            }
            return manifest.has("deployable") && !manifest.path("deployable").asBoolean(true);
        } catch (IOException ignored) {
            return false;
        }
    }

    public static ObjectNode toJsonNode(Entry e) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", e.id());
        node.put("source", "local-catalog");
        node.put("artifactKind", e.artifactKind());
        node.put("workflowType", e.workflowType());
        if (e.baseModelId() != null && !e.baseModelId().isBlank()) {
            node.put("baseModelId", e.baseModelId());
        }
        node.put("path", e.path());
        if (e.modelFile() != null && !e.modelFile().isBlank()) {
            node.put("modelFile", e.modelFile());
        }
        node.put("format", e.format());
        node.put("deployable", e.deployable());
        node.put("sizeBytes", e.sizeBytes());
        if (e.createdAt() != null && !e.createdAt().isBlank()) {
            node.put("createdAt", e.createdAt());
        }
        if (e.manifestPath() != null && !e.manifestPath().isBlank()) {
            node.put("manifestPath", e.manifestPath());
        }
        if (e.metrics() != null && !e.metrics().isEmpty()) {
            node.set("metrics", MAPPER.valueToTree(e.metrics()));
        }
        if (e.dataset() != null && !e.dataset().isEmpty()) {
            node.set("dataset", MAPPER.valueToTree(e.dataset()));
        }
        if (e.tags() != null && !e.tags().isEmpty()) {
            node.set("tags", MAPPER.valueToTree(e.tags()));
        }
        node.put("removable", true);
        return node;
    }

    // ==================== Internal Helpers ====================

    @SuppressWarnings("unchecked")
    private static Entry buildEntryFromDirectory(String id, Path dir, JsonNode manifest) {
        Path primary = findPrimaryArtifactFile(dir, manifest.path("modelFile").asText(null));
        String fileName = primary != null ? primary.getFileName().toString() : manifest.path("modelFile").asText("");
        String kind = manifest.path("artifactKind").asText(KIND_MODEL);
        if (kind.isBlank()) kind = KIND_MODEL;
        boolean deployable = manifest.has("deployable")
                ? manifest.path("deployable").asBoolean(true)
                : !KIND_PEFT_ADAPTER.equalsIgnoreCase(kind);
        String workflow = manifest.path("trainingType").asText("IMPORTED");
        String baseModelId = manifest.path("baseModelId").asText("");
        String format = manifest.path("modelFormat").asText(inferFormat(fileName));
        String createdAt = manifest.path("createdAt").asText("");
        Path manifestPath = dir.resolve(TRAINING_MANIFEST_FILE);

        Map<String, Object> metrics = manifest.has("metrics") && manifest.get("metrics").isObject()
                ? MAPPER.convertValue(manifest.get("metrics"), Map.class)
                : Map.of();
        Map<String, Object> dataset = manifest.has("dataset") && manifest.get("dataset").isObject()
                ? MAPPER.convertValue(manifest.get("dataset"), Map.class)
                : Map.of();
        List<String> tags = new ArrayList<>();
        if (manifest.has("tags") && manifest.get("tags").isArray()) {
            for (JsonNode t : manifest.get("tags")) {
                if (t.isTextual() && !t.asText().isBlank()) tags.add(t.asText());
            }
        }

        return new Entry(
                id,
                kind,
                workflow,
                baseModelId,
                dir.toAbsolutePath().normalize().toString(),
                fileName,
                format,
                deployable,
                computeDirSize(dir),
                createdAt,
                Files.isRegularFile(manifestPath) ? manifestPath.toString() : "",
                metrics,
                dataset,
                tags
        );
    }

    @SuppressWarnings("unchecked")
    private static Entry entryFromJson(JsonNode n, Path dir) {
        Path manifestFile = dir.resolve(TRAINING_MANIFEST_FILE);
        if (Files.isRegularFile(manifestFile)) {
            try {
                return buildEntryFromDirectory(n.path("id").asText(dir.getFileName().toString()),
                        dir, MAPPER.readTree(manifestFile.toFile()));
            } catch (IOException ignored) {
                // Fall back to catalog.json entry.
            }
        }
        Map<String, Object> metrics = n.has("metrics") && n.get("metrics").isObject()
                ? MAPPER.convertValue(n.get("metrics"), Map.class) : Map.of();
        Map<String, Object> dataset = n.has("dataset") && n.get("dataset").isObject()
                ? MAPPER.convertValue(n.get("dataset"), Map.class) : Map.of();
        List<String> tags = new ArrayList<>();
        if (n.has("tags") && n.get("tags").isArray()) {
            for (JsonNode t : n.get("tags")) tags.add(t.asText());
        }
        return new Entry(
                n.path("id").asText(""),
                n.path("artifactKind").asText(KIND_MODEL),
                n.path("workflowType").asText("IMPORTED"),
                n.path("baseModelId").asText(""),
                dir.toAbsolutePath().normalize().toString(),
                n.path("modelFile").asText(""),
                n.path("format").asText("UNKNOWN"),
                n.path("deployable").asBoolean(true),
                computeDirSize(dir),
                n.path("createdAt").asText(""),
                n.path("manifestPath").asText(""),
                metrics,
                dataset,
                tags
        );
    }

    private static void upsertCatalogIndex(Path kompileHome, Entry entry) throws IOException {
        List<Entry> existing = new ArrayList<>(list(kompileHome));
        existing.removeIf(e -> e.id().equalsIgnoreCase(entry.id()));
        existing.add(entry);
        writeCatalogIndex(kompileHome, existing);
    }

    private static void removeFromCatalogIndex(Path kompileHome, String modelId) throws IOException {
        Path indexFile = catalogIndexFile(kompileHome);
        if (!Files.isRegularFile(indexFile)) return;
        List<Entry> existing = new ArrayList<>(list(kompileHome));
        existing.removeIf(e -> e.id().equalsIgnoreCase(modelId));
        writeCatalogIndex(kompileHome, existing);
    }

    private static void writeCatalogIndex(Path kompileHome, List<Entry> entries) throws IOException {
        Path indexFile = catalogIndexFile(kompileHome);
        Files.createDirectories(indexFile.getParent());
        ObjectNode root = MAPPER.createObjectNode();
        root.put("schemaVersion", 1);
        root.put("updatedAt", Instant.now().toString());
        ArrayNode arr = root.putArray("models");
        for (Entry e : entries) {
            arr.add(toJsonNode(e));
        }
        writeJsonAtomic(indexFile, root);
    }

    private static void writeJsonAtomic(Path dest, JsonNode node) throws IOException {
        Files.createDirectories(dest.getParent());
        Path tmp = Files.createTempFile(dest.getParent(), ".catalog-", ".tmp");
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), node);
            Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static Path findPrimaryArtifactFile(Path dir, String preferredName) {
        if (preferredName != null && !preferredName.isBlank()) {
            Path preferred = dir.resolve(preferredName);
            if (Files.isRegularFile(preferred)) return preferred;
        }
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> candidates = files.filter(Files::isRegularFile).sorted().toList();
            for (String ext : List.of(".sdz", ".fb", ".gguf", ".safetensors")) {
                for (Path p : candidates) {
                    if (p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(ext)) {
                        return p;
                    }
                }
            }
            for (Path p : candidates) {
                if ("adapter_config.json".equalsIgnoreCase(p.getFileName().toString())) {
                    return p;
                }
            }
        } catch (IOException ignored) {
            // Best effort.
        }
        return null;
    }

    private static void copyCompanionAssets(Path sourceDir, Path targetDir) {
        if (sourceDir == null || !Files.isDirectory(sourceDir) || sourceDir.equals(targetDir)) return;
        for (String name : COMPANION_ASSET_NAMES) {
            Path src = sourceDir.resolve(name);
            Path dst = targetDir.resolve(name);
            if (Files.isRegularFile(src) && !Files.exists(dst)) {
                try {
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException ignored) {
                    // Best effort.
                }
            }
        }
    }

    private static void copyDirectoryShallow(Path sourceDir, Path targetDir) throws IOException {
        try (Stream<Path> files = Files.list(sourceDir)) {
            for (Path p : files.toList()) {
                if (Files.isRegularFile(p)) {
                    Files.copy(p, targetDir.resolve(p.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static String inferFormat(String fileName) {
        if (fileName == null) return "UNKNOWN";
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sdz")) return "SDX_BUNDLE";
        if (lower.endsWith(".fb")) return "SAMEDIFF_FLATBUFFERS";
        if (lower.endsWith(".gguf")) return "GGUF";
        if (lower.endsWith(".safetensors")) return "SAFETENSORS";
        if (lower.endsWith(".json")) return "PEFT_ADAPTER";
        return "UNKNOWN";
    }

    private static long computeDirSize(Path dir) {
        try (Stream<Path> s = Files.walk(dir, 4)) {
            return s.filter(Files::isRegularFile).mapToLong(p -> {
                try { return Files.size(p); } catch (IOException e) { return 0L; }
            }).sum();
        } catch (IOException e) {
            return 0L;
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
