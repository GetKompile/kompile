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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.web.SdxWebModelRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * CLI/harness facade for discovering, inspecting, packaging, and serving SDX
 * {@code .sdz} models through the self-contained bundled WebGPU + WebAssembly runner.
 */
public final class LocalWebModelService {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private LocalWebModelService() { }

    /** Inspect bundled WASM availability and all locally discoverable {@code .sdz} models. */
    public static ObjectNode webStatus(Path kompileHome) {
        ObjectNode out = MAPPER.createObjectNode();
        boolean wasmReady = SdxWebModelRunner.isBundledWasmAvailable();
        long wasmBytes = SdxWebModelRunner.bundledWasmByteSize(null);
        out.put("ok", true);
        out.put("bundledWasmAvailable", wasmReady);
        out.put("bundledWasmBytes", wasmBytes);
        out.put("spirvInBrowserCompiler", true);

        Map<String, Path> discovered = discoverLocalSdzModels(kompileHome);
        ArrayNode models = out.putArray("models");
        int webReadyCount = 0;
        for (Map.Entry<String, Path> entry : discovered.entrySet()) {
            Path path = entry.getValue();
            SdxWebModelRunner.SdzInspection info = SdxWebModelRunner.inspectSdz(path);
            if (!info.validZip()) {
                continue;
            }
            if (info.hasWebPlan()) {
                webReadyCount++;
            }
            ObjectNode item = models.addObject();
            item.put("id", entry.getKey());
            item.put("path", path.toAbsolutePath().normalize().toString());
            item.put("hasWebPlan", info.hasWebPlan());
            item.put("shaderFormat", info.shaderFormat());
            item.put("spirvShaderCount", info.spirvShaderCount());
            item.put("wgslShaderCount", info.wgslShaderCount());
            item.put("wasmKernelCount", info.wasmKernelCount());
            item.put("sdnbShardCount", info.sdnbShardCount());
            item.put("sdnbTotalBytes", info.sdnbTotalBytes());
            item.put("archiveBytes", info.archiveBytes());
        }
        out.put("totalSdzModels", models.size());
        out.put("webReadyModels", webReadyCount);
        return out;
    }

    /**
     * Resolve a model ID or filesystem path to a concrete {@code .sdz} file.
     * Supports direct {@code .sdz} paths, directories containing a {@code .sdz}, catalog IDs,
     * and models stored under {@code kompileHome/models}.
     */
    public static Path resolveSdzPath(Path kompileHome, String modelRef) throws IOException {
        if (modelRef == null || modelRef.isBlank()) {
            throw new IllegalArgumentException("Model ID or .sdz path is required");
        }
        String trimmed = modelRef.trim();
        Path direct = Path.of(trimmed);
        if (Files.isRegularFile(direct) && trimmed.toLowerCase().endsWith(".sdz")) {
            return direct.toAbsolutePath().normalize();
        }
        if (Files.isDirectory(direct)) {
            Optional<Path> nested = findFirstSdz(direct);
            if (nested.isPresent()) {
                return nested.get().toAbsolutePath().normalize();
            }
        }
        Map<String, Path> discovered = discoverLocalSdzModels(kompileHome);
        Path byId = discovered.get(trimmed);
        if (byId != null && Files.isRegularFile(byId)) {
            return byId.toAbsolutePath().normalize();
        }
        for (Map.Entry<String, Path> entry : discovered.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(trimmed)) {
                return entry.getValue().toAbsolutePath().normalize();
            }
        }
        throw new IOException("No local .sdz model found for '" + trimmed + "'");
    }

    /**
     * Package a raw {@code sdxExportWebPlan} directory (+ optional source {@code .sdz} with
     * {@code .sdnb} shards) into an uncompressed ({@code STORED}) browser-ready {@code .sdz}.
     */
    public static ObjectNode packageWebModel(
            Path kompileHome,
            Path exportDir,
            Path sourceSdz,
            Path outputSdz) throws IOException {
        if (exportDir == null || !Files.isDirectory(exportDir)) {
            throw new IllegalArgumentException("Valid --export-dir containing plan.bin is required");
        }
        Path targetOut = outputSdz;
        if (targetOut == null) {
            String baseName = sourceSdz != null
                    ? stripExtension(sourceSdz.getFileName().toString())
                    : exportDir.getFileName().toString();
            targetOut = kompileHome.resolve("models").resolve("web").resolve(baseName + "-web.sdz");
        }
        Path written = SdxWebModelRunner.packageWebSdz(exportDir, sourceSdz, targetOut);
        SdxWebModelRunner.SdzInspection info = SdxWebModelRunner.inspectSdz(written);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("outputPath", written.toString());
        out.put("hasWebPlan", info.hasWebPlan());
        out.put("shaderFormat", info.shaderFormat());
        out.put("spirvShaderCount", info.spirvShaderCount());
        out.put("wgslShaderCount", info.wgslShaderCount());
        out.put("sdnbShardCount", info.sdnbShardCount());
        out.put("sdnbTotalBytes", info.sdnbTotalBytes());
        out.put("archiveBytes", info.archiveBytes());
        out.put("bundledWasmAvailable", SdxWebModelRunner.isBundledWasmAvailable());
        return out;
    }

    /** Discover locally cached and cataloged {@code .sdz} archives keyed by stable model ID. */
    public static Map<String, Path> discoverLocalSdzModels(Path kompileHome) {
        Map<String, Path> out = new LinkedHashMap<>();
        if (kompileHome == null) {
            return out;
        }
        try {
            for (LocalModelCatalog.Entry entry : LocalModelCatalog.list(kompileHome)) {
                if (entry == null || entry.path() == null || entry.path().isBlank()) {
                    continue;
                }
                Path p = Path.of(entry.path());
                if (Files.isRegularFile(p) && p.getFileName().toString().toLowerCase().endsWith(".sdz")) {
                    out.putIfAbsent(entry.id(), p.toAbsolutePath().normalize());
                } else if (Files.isDirectory(p)) {
                    findFirstSdz(p).ifPresent(sdz -> out.putIfAbsent(entry.id(), sdz.toAbsolutePath().normalize()));
                }
            }
        } catch (Exception ignored) {
            // Catalog may not exist yet on fresh homes
        }

        Path modelsRoot = kompileHome.resolve("models");
        scanSdzTree(modelsRoot, out);
        return out;
    }

    private static void scanSdzTree(Path root, Map<String, Path> out) {
        if (root == null || !Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root, 4)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".sdz"))
                    .sorted()
                    .forEach(p -> {
                        String rel = root.relativize(p).toString().replace('\\', '/');
                        String id = stripExtension(rel);
                        out.putIfAbsent(id, p.toAbsolutePath().normalize());
                    });
        } catch (IOException ignored) {
        }
    }

    private static Optional<Path> findFirstSdz(Path dir) {
        try (Stream<Path> walk = Files.walk(dir, 3)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".sdz"))
                    .sorted()
                    .findFirst();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static String stripExtension(String name) {
        return name.toLowerCase().endsWith(".sdz") ? name.substring(0, name.length() - 4) : name;
    }
}
