/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.SafePaths;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Persistent global and per-model runtime sizing overrides for local LLM serving
 * ({@code ~/.kompile/local-models/config.json}).
 *
 * <p>Each sizing knob ({@code maxPrefillLength}, {@code maxKvCacheLength}, {@code prefillChunkSize})
 * is three-state:</p>
 * <ul>
 *   <li>{@code null} — {@code auto} (sized automatically from model geometry and hardware memory).</li>
 *   <li>{@code 0} — explicitly disabled (e.g. {@code maxPrefillLength=0} opts out of fixed-buffer
 *       prefill; {@code prefillChunkSize=0} forces monolithic prefill).</li>
 *   <li>{@code > 0} — explicit manual token limit.</li>
 * </ul>
 */
public final class LocalModelRuntimeConfig {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Object IO_LOCK = new Object();

    /**
     * Sizing overrides for either global defaults or one specific model.
     */
    public record RuntimeOverrides(
            Integer maxPrefillLength,
            Integer maxKvCacheLength,
            Integer prefillChunkSize) {

        public static final RuntimeOverrides AUTO = new RuntimeOverrides(null, null, null);

        public RuntimeOverrides {
            maxPrefillLength = sanitize(maxPrefillLength);
            maxKvCacheLength = sanitize(maxKvCacheLength);
            prefillChunkSize = sanitize(prefillChunkSize);
        }

        private static Integer sanitize(Integer value) {
            if (value == null) {
                return null;
            }
            if (value < 0) {
                throw new IllegalArgumentException("Runtime sizing override must be >= 0, got " + value);
            }
            return value;
        }

        public boolean isAllAuto() {
            return maxPrefillLength == null && maxKvCacheLength == null && prefillChunkSize == null;
        }

        /** Merge non-null fields from {@code this} over {@code fallback}. */
        public RuntimeOverrides mergeOver(RuntimeOverrides fallback) {
            if (fallback == null || fallback.isAllAuto()) {
                return this;
            }
            return new RuntimeOverrides(
                    maxPrefillLength != null ? maxPrefillLength : fallback.maxPrefillLength,
                    maxKvCacheLength != null ? maxKvCacheLength : fallback.maxKvCacheLength,
                    prefillChunkSize != null ? prefillChunkSize : fallback.prefillChunkSize);
        }

        public ObjectNode toJson() {
            ObjectNode node = MAPPER.createObjectNode();
            putNullableInt(node, "maxPrefillLength", maxPrefillLength);
            putNullableInt(node, "maxKvCacheLength", maxKvCacheLength);
            putNullableInt(node, "prefillChunkSize", prefillChunkSize);
            return node;
        }

        public static RuntimeOverrides fromJson(JsonNode node) {
            if (node == null || !node.isObject()) {
                return AUTO;
            }
            return new RuntimeOverrides(
                    readNullableNonNegativeInt(node, "maxPrefillLength"),
                    readNullableNonNegativeInt(node, "maxKvCacheLength"),
                    readNullableNonNegativeInt(node, "prefillChunkSize"));
        }

        public String signature() {
            return "p=" + (maxPrefillLength == null ? "auto" : maxPrefillLength)
                    + ",k=" + (maxKvCacheLength == null ? "auto" : maxKvCacheLength)
                    + ",c=" + (prefillChunkSize == null ? "auto" : prefillChunkSize);
        }
    }

    private final RuntimeOverrides defaults;
    private final Map<String, RuntimeOverrides> models;

    public LocalModelRuntimeConfig(RuntimeOverrides defaults, Map<String, RuntimeOverrides> models) {
        this.defaults = defaults == null ? RuntimeOverrides.AUTO : defaults;
        Map<String, RuntimeOverrides> copy = new LinkedHashMap<>();
        if (models != null) {
            for (Map.Entry<String, RuntimeOverrides> entry : models.entrySet()) {
                String key = normalizeModelKey(entry.getKey());
                RuntimeOverrides value = entry.getValue();
                if (!key.isEmpty() && value != null && !value.isAllAuto()) {
                    copy.put(key, value);
                }
            }
        }
        this.models = Collections.unmodifiableMap(copy);
    }

    public static LocalModelRuntimeConfig empty() {
        return new LocalModelRuntimeConfig(RuntimeOverrides.AUTO, Map.of());
    }

    public RuntimeOverrides defaults() {
        return defaults;
    }

    public Map<String, RuntimeOverrides> models() {
        return models;
    }

    /** Effective overrides for {@code modelId} (per-model override merged over global defaults). */
    public RuntimeOverrides resolveForModel(String modelId) {
        String key = normalizeModelKey(modelId);
        if (key.isEmpty()) {
            return defaults;
        }
        RuntimeOverrides specific = models.get(key);
        if (specific == null) {
            // Also match short tail name (e.g. "qwen3.5-9b" for "Qwen/Qwen3.5-9B")
            int slash = key.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < key.length()) {
                specific = models.get(key.substring(slash + 1));
            }
        }
        return specific == null ? defaults : specific.mergeOver(defaults);
    }

    public static Path configFile(Path kompileHome) {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        return normHome.resolve("local-models").resolve("config.json");
    }

    public static LocalModelRuntimeConfig load(Path kompileHome) {
        if (kompileHome == null) {
            return empty();
        }
        Path file = configFile(kompileHome);
        if (!Files.isRegularFile(file)) {
            return empty();
        }
        synchronized (IO_LOCK) {
            try {
                JsonNode root = MAPPER.readTree(file.toFile());
                if (root == null || !root.isObject()) {
                    return empty();
                }
                RuntimeOverrides defs = RuntimeOverrides.fromJson(root.get("defaults"));
                Map<String, RuntimeOverrides> perModel = new LinkedHashMap<>();
                JsonNode modelsNode = root.get("models");
                if (modelsNode != null && modelsNode.isObject()) {
                    modelsNode.fields().forEachRemaining(e -> {
                        RuntimeOverrides ov = RuntimeOverrides.fromJson(e.getValue());
                        if (!ov.isAllAuto()) {
                            perModel.put(normalizeModelKey(e.getKey()), ov);
                        }
                    });
                }
                return new LocalModelRuntimeConfig(defs, perModel);
            } catch (Exception ignored) {
                return empty();
            }
        }
    }

    public static RuntimeOverrides resolveForModel(Path kompileHome, String modelId) {
        return load(kompileHome).resolveForModel(modelId);
    }

    public static LocalModelRuntimeConfig updateGlobal(
            Path kompileHome,
            Integer maxPrefill, boolean setPrefill,
            Integer maxKv, boolean setKv,
            Integer prefillChunk, boolean setChunk) throws IOException {
        synchronized (IO_LOCK) {
            LocalModelRuntimeConfig current = load(kompileHome);
            RuntimeOverrides d = current.defaults();
            RuntimeOverrides updatedDefaults = new RuntimeOverrides(
                    setPrefill ? maxPrefill : d.maxPrefillLength(),
                    setKv ? maxKv : d.maxKvCacheLength(),
                    setChunk ? prefillChunk : d.prefillChunkSize());
            LocalModelRuntimeConfig next = new LocalModelRuntimeConfig(updatedDefaults, current.models());
            save(kompileHome, next);
            return next;
        }
    }

    public static LocalModelRuntimeConfig updateModel(
            Path kompileHome,
            String modelId,
            Integer maxPrefill, boolean setPrefill,
            Integer maxKv, boolean setKv,
            Integer prefillChunk, boolean setChunk) throws IOException {
        String key = normalizeModelKey(modelId);
        if (key.isEmpty()) {
            return updateGlobal(kompileHome, maxPrefill, setPrefill, maxKv, setKv, prefillChunk, setChunk);
        }
        synchronized (IO_LOCK) {
            LocalModelRuntimeConfig current = load(kompileHome);
            Map<String, RuntimeOverrides> nextModels = new LinkedHashMap<>(current.models());
            RuntimeOverrides existing = nextModels.getOrDefault(key, RuntimeOverrides.AUTO);
            RuntimeOverrides updated = new RuntimeOverrides(
                    setPrefill ? maxPrefill : existing.maxPrefillLength(),
                    setKv ? maxKv : existing.maxKvCacheLength(),
                    setChunk ? prefillChunk : existing.prefillChunkSize());
            if (updated.isAllAuto()) {
                nextModels.remove(key);
            } else {
                nextModels.put(key, updated);
            }
            LocalModelRuntimeConfig next = new LocalModelRuntimeConfig(current.defaults(), nextModels);
            save(kompileHome, next);
            return next;
        }
    }

    public static LocalModelRuntimeConfig reset(Path kompileHome, String modelId) throws IOException {
        synchronized (IO_LOCK) {
            LocalModelRuntimeConfig current = load(kompileHome);
            String key = normalizeModelKey(modelId);
            LocalModelRuntimeConfig next;
            if (key.isEmpty()) {
                next = new LocalModelRuntimeConfig(RuntimeOverrides.AUTO, current.models());
            } else {
                Map<String, RuntimeOverrides> nextModels = new LinkedHashMap<>(current.models());
                nextModels.remove(key);
                next = new LocalModelRuntimeConfig(current.defaults(), nextModels);
            }
            save(kompileHome, next);
            return next;
        }
    }

    public static void save(Path kompileHome, LocalModelRuntimeConfig config) throws IOException {
        Objects.requireNonNull(kompileHome, "kompileHome");
        Path file = configFile(kompileHome);
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling("config.json.tmp");
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), config.toJson());
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public ObjectNode toJson() {
        ObjectNode root = MAPPER.createObjectNode();
        root.set("defaults", defaults.toJson());
        ObjectNode modelsNode = root.putObject("models");
        for (Map.Entry<String, RuntimeOverrides> entry : models.entrySet()) {
            modelsNode.set(entry.getKey(), entry.getValue().toJson());
        }
        return root;
    }

    /**
     * Parse a CLI/chat token-count argument:
     * {@code "auto"} / {@code "default"} / blank -> {@code null};
     * {@code "off"} / {@code "none"} / {@code "0"} -> {@code 0};
     * {@code "16k"} / {@code "16K"} -> {@code 16384};
     * positive integer -> exact value.
     */
    public static Integer parseTokenSetting(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || "auto".equals(trimmed) || "default".equals(trimmed)) {
            return null;
        }
        if ("0".equals(trimmed) || "off".equals(trimmed) || "none".equals(trimmed) || "disabled".equals(trimmed)) {
            return 0;
        }
        int multiplier = 1;
        if (trimmed.endsWith("k")) {
            multiplier = 1024;
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        try {
            int parsed = Integer.parseInt(trimmed);
            if (parsed < 0) {
                throw new IllegalArgumentException("Token count must be >= 0 (or 'auto'): " + raw);
            }
            long scaled = (long) parsed * multiplier;
            if (scaled > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Token count too large: " + raw);
            }
            return (int) scaled;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Invalid token setting '" + raw + "' — expected a positive integer (e.g. 8192, 16k), 0, or 'auto'.",
                    e);
        }
    }

    public static String normalizeModelKey(String modelId) {
        if (modelId == null) {
            return "";
        }
        String trimmed = modelId.trim();
        if (trimmed.startsWith("local:") || trimmed.startsWith("Local:")) {
            trimmed = trimmed.substring(6).trim();
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static void putNullableInt(ObjectNode node, String field, Integer value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static Integer readNullableNonNegativeInt(JsonNode node, String field) {
        JsonNode child = node.get(field);
        if (child == null || child.isNull()) {
            return null;
        }
        if (child.isIntegralNumber()) {
            int v = child.asInt(-1);
            return v >= 0 ? v : null;
        }
        if (child.isTextual()) {
            try {
                return parseTokenSetting(child.asText());
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return null;
    }
}
