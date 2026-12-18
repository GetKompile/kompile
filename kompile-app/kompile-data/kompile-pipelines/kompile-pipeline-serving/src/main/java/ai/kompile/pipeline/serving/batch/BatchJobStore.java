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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Durable filesystem store for offline batch pipeline jobs under
 * {@code <root>/<batchId>/} containing {@code manifest.json},
 * {@code results.jsonl}, and {@code errors.jsonl}.
 */
public final class BatchJobStore {

    public static final String MANIFEST_FILE = "manifest.json";
    public static final String RESULTS_FILE = "results.jsonl";
    public static final String ERRORS_FILE = "errors.jsonl";

    private final Path rootDir;
    private final ObjectMapper mapper;

    public BatchJobStore(Path rootDir) {
        this.rootDir = Objects.requireNonNull(rootDir, "rootDir").toAbsolutePath().normalize();
        this.mapper = new ObjectMapper().findAndRegisterModules()
                .enable(SerializationFeature.INDENT_OUTPUT);
    }

    public static BatchJobStore forProject(Path projectRoot) {
        return new BatchJobStore(projectRoot.resolve("data").resolve("pipelines").resolve("batches"));
    }

    public Path rootDir() {
        return rootDir;
    }

    public Path batchDir(String batchId) {
        validateBatchId(batchId);
        Path dir = rootDir.resolve(batchId).normalize();
        if (!dir.startsWith(rootDir)) {
            throw new IllegalArgumentException("batchId escaped batch root");
        }
        return dir;
    }

    public Path resultsFile(String batchId) {
        return batchDir(batchId).resolve(RESULTS_FILE);
    }

    public Path errorsFile(String batchId) {
        return batchDir(batchId).resolve(ERRORS_FILE);
    }

    public void saveManifest(BatchJobManifest manifest) throws IOException {
        Objects.requireNonNull(manifest, "manifest");
        Path dir = batchDir(manifest.getBatchId());
        Files.createDirectories(dir);
        Path target = dir.resolve(MANIFEST_FILE);
        Path temp = Files.createTempFile(dir, ".manifest-", ".tmp");
        try {
            mapper.writeValue(temp.toFile(), manifest);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
    }

    public Optional<BatchJobManifest> loadManifest(String batchId) throws IOException {
        Path file = batchDir(batchId).resolve(MANIFEST_FILE);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        return Optional.of(mapper.readValue(file.toFile(), BatchJobManifest.class));
    }

    public List<BatchJobManifest> listManifests() throws IOException {
        if (!Files.isDirectory(rootDir)) {
            return List.of();
        }
        List<BatchJobManifest> result = new ArrayList<>();
        try (var stream = Files.list(rootDir)) {
            for (Path child : stream.toList()) {
                Path mf = child.resolve(MANIFEST_FILE);
                if (Files.isRegularFile(mf)) {
                    try {
                        result.add(mapper.readValue(mf.toFile(), BatchJobManifest.class));
                    } catch (IOException ignored) {
                        // Skip unreadable manifests
                    }
                }
            }
        }
        result.sort(Comparator.comparing(
                m -> m.getCreatedAt() == null ? "" : m.getCreatedAt(),
                Comparator.reverseOrder()));
        return result;
    }

    public void appendResults(String batchId, List<BatchItemResult> items) throws IOException {
        if (items == null || items.isEmpty()) {
            return;
        }
        Path dir = batchDir(batchId);
        Files.createDirectories(dir);
        ObjectMapper lineMapper = new ObjectMapper().findAndRegisterModules();
        try (BufferedWriter okWriter = Files.newBufferedWriter(resultsFile(batchId), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
             BufferedWriter errWriter = Files.newBufferedWriter(errorsFile(batchId), StandardCharsets.UTF_8,
                     StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            for (BatchItemResult item : items) {
                String json = lineMapper.writeValueAsString(item);
                if (item.succeeded()) {
                    okWriter.write(json);
                    okWriter.newLine();
                } else {
                    errWriter.write(json);
                    errWriter.newLine();
                }
            }
        }
    }

    public Set<String> loadCompletedIds(String batchId) throws IOException {
        Path file = resultsFile(batchId);
        if (!Files.isRegularFile(file)) {
            return Set.of();
        }
        Set<String> completed = new LinkedHashSet<>();
        ObjectMapper lineMapper = new ObjectMapper().findAndRegisterModules();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                BatchItemResult item = lineMapper.readValue(line, BatchItemResult.class);
                if (item.succeeded() && item.customId() != null) {
                    completed.add(item.customId());
                }
            }
        }
        return completed;
    }

    public List<BatchItemResult> readResults(String batchId) throws IOException {
        return readJsonlResults(resultsFile(batchId));
    }

    public List<BatchItemResult> readErrors(String batchId) throws IOException {
        return readJsonlResults(errorsFile(batchId));
    }

    private List<BatchItemResult> readJsonlResults(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<BatchItemResult> list = new ArrayList<>();
        ObjectMapper lineMapper = new ObjectMapper().findAndRegisterModules();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                list.add(lineMapper.readValue(line, BatchItemResult.class));
            }
        }
        return list;
    }

    /**
     * Load batch input items from either a JSONL file (one JSON object per line)
     * or a JSON array file. Each object may be {@code {"customId":"...","input":{...}}}
     * or a direct input map.
     */
    @SuppressWarnings("unchecked")
    public static List<BatchInputItem> loadInputItems(Path inputFile) throws IOException {
        Objects.requireNonNull(inputFile, "inputFile");
        if (!Files.isRegularFile(inputFile)) {
            throw new IOException("Batch input file not found: " + inputFile);
        }
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        String trimmedContent = Files.readString(inputFile, StandardCharsets.UTF_8).trim();
        if (trimmedContent.isEmpty()) {
            return List.of();
        }
        List<BatchInputItem> items = new ArrayList<>();
        if (trimmedContent.startsWith("[")) {
            JsonNode array = mapper.readTree(trimmedContent);
            int idx = 0;
            for (JsonNode node : array) {
                idx++;
                items.add(toInputItem(mapper, node, idx));
            }
            return items;
        }
        try (BufferedReader reader = Files.newBufferedReader(inputFile, StandardCharsets.UTF_8)) {
            String line;
            int idx = 0;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                idx++;
                JsonNode node = mapper.readTree(line);
                items.add(toInputItem(mapper, node, idx));
            }
        }
        return items;
    }

    @SuppressWarnings("unchecked")
    private static BatchInputItem toInputItem(ObjectMapper mapper, JsonNode node, int index) {
        if (!node.isObject()) {
            throw new IllegalArgumentException("Batch input entry #" + index + " must be a JSON object");
        }
        String customId = node.hasNonNull("customId") ? node.get("customId").asText()
                : (node.hasNonNull("custom_id") ? node.get("custom_id").asText()
                : (node.hasNonNull("id") ? node.get("id").asText() : String.format("item-%06d", index)));
        Map<String, Object> input;
        if (node.has("input") && node.get("input").isObject()) {
            input = mapper.convertValue(node.get("input"), LinkedHashMap.class);
        } else if (node.has("body") && node.get("body").isObject()) {
            input = mapper.convertValue(node.get("body"), LinkedHashMap.class);
        } else {
            Map<String, Object> all = mapper.convertValue(node, LinkedHashMap.class);
            all.remove("customId");
            all.remove("custom_id");
            input = all;
        }
        return new BatchInputItem(customId, input);
    }

    private static void validateBatchId(String batchId) {
        if (batchId == null || batchId.isBlank() || !batchId.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("Invalid batchId: " + batchId);
        }
    }
}
