/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mobile;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.web.SdxWebModelRunner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Self-contained loopback WebGPU + WebAssembly model runner bridge for Android and iOS
 * mobile chat via {@link MobileHarnessEngine}.
 *
 * <p>Allows the mobile chat app to inspect locally staged {@code .sdz} models, package
 * raw {@code sdxExportWebPlan} exports, and start/stop an embedded {@link SdxWebModelRunner}
 * server on {@code 127.0.0.1} for in-app WebView / WKWebView or mobile browser WebGPU
 * execution with zero external tool installs.</p>
 */
final class MobileWebModelRunnerBridge implements AutoCloseable {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final Path kompileHome;
    private SdxWebModelRunner activeRunner;

    MobileWebModelRunnerBridge(Path kompileHome) {
        this.kompileHome = kompileHome;
    }

    synchronized ObjectNode status() {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("bundledWasmAvailable", SdxWebModelRunner.isBundledWasmAvailable());
        out.put("bundledWasmBytes", SdxWebModelRunner.bundledWasmByteSize(null));
        out.put("spirvInBrowserCompiler", true);
        out.put("running", activeRunner != null);
        if (activeRunner != null) {
            out.put("url", activeRunner.url());
            out.put("port", activeRunner.port());
            out.put("modelPath", activeRunner.modelPath().toString());
        } else {
            out.put("url", "");
            out.put("port", 0);
            out.put("modelPath", "");
        }

        ArrayNode models = out.putArray("models");
        int webReady = 0;
        for (Map.Entry<String, Path> entry : discoverLocalSdzModels().entrySet()) {
            SdxWebModelRunner.SdzInspection info = SdxWebModelRunner.inspectSdz(entry.getValue());
            if (!info.validZip()) {
                continue;
            }
            if (info.hasWebPlan()) {
                webReady++;
            }
            ObjectNode item = models.addObject();
            item.put("id", entry.getKey());
            item.put("path", entry.getValue().toString());
            item.put("hasWebPlan", info.hasWebPlan());
            item.put("shaderFormat", info.shaderFormat());
            item.put("sdnbShardCount", info.sdnbShardCount());
            item.put("archiveBytes", info.archiveBytes());
        }
        out.put("totalSdzModels", models.size());
        out.put("webReadyModels", webReady);
        return out;
    }

    synchronized ObjectNode serve(JsonNode params) throws IOException {
        stopInternal();

        String host = params.path("host").asText("127.0.0.1");
        if (host == null || host.isBlank()) {
            host = "127.0.0.1";
        }
        int port = params.path("port").asInt(0);
        String exportDirStr = params.path("exportDir").asText("").trim();
        String sourceSdzStr = params.path("sourceSdz").asText("").trim();
        String modelPathStr = params.path("modelPath").asText("").trim();
        if (modelPathStr.isEmpty()) {
            modelPathStr = params.path("modelId").asText("").trim();
        }

        if (!exportDirStr.isEmpty()) {
            Path src = sourceSdzStr.isEmpty() ? null : resolveSdzPath(sourceSdzStr);
            activeRunner = SdxWebModelRunner.serveExport(Path.of(exportDirStr), src, host, port, null);
        } else if (!modelPathStr.isEmpty()) {
            Path resolved = resolveSdzPath(modelPathStr);
            activeRunner = SdxWebModelRunner.serve(resolved, host, port, null);
        } else {
            throw new IllegalArgumentException("models.web_runner_serve requires modelPath (or modelId) or exportDir");
        }

        SdxWebModelRunner.SdzInspection info = SdxWebModelRunner.inspectSdz(activeRunner.modelPath());
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("running", true);
        out.put("url", activeRunner.url());
        out.put("port", activeRunner.port());
        out.put("modelPath", activeRunner.modelPath().toString());
        out.put("hasWebPlan", info.hasWebPlan());
        out.put("shaderFormat", info.shaderFormat());
        out.put("bundledWasmAvailable", SdxWebModelRunner.isBundledWasmAvailable());
        return out;
    }

    synchronized ObjectNode stop() {
        boolean wasRunning = activeRunner != null;
        stopInternal();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("stopped", wasRunning);
        out.put("running", false);
        return out;
    }

    synchronized ObjectNode packageModel(JsonNode params) throws IOException {
        String exportDirStr = params.path("exportDir").asText("").trim();
        if (exportDirStr.isEmpty()) {
            throw new IllegalArgumentException("models.web_runner_package requires exportDir");
        }
        String sourceSdzStr = params.path("sourceSdz").asText("").trim();
        String outputPathStr = params.path("outputPath").asText("").trim();
        Path exportDir = Path.of(exportDirStr);
        Path sourceSdz = sourceSdzStr.isEmpty() ? null : resolveSdzPath(sourceSdzStr);
        Path outSdz = outputPathStr.isEmpty()
                ? kompileHome.resolve("models").resolve("web").resolve(exportDir.getFileName() + "-web.sdz")
                : Path.of(outputPathStr);
        Path written = SdxWebModelRunner.packageWebSdz(exportDir, sourceSdz, outSdz);
        SdxWebModelRunner.SdzInspection info = SdxWebModelRunner.inspectSdz(written);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("outputPath", written.toString());
        out.put("hasWebPlan", info.hasWebPlan());
        out.put("shaderFormat", info.shaderFormat());
        out.put("archiveBytes", info.archiveBytes());
        return out;
    }

    @Override
    public synchronized void close() {
        stopInternal();
    }

    private void stopInternal() {
        if (activeRunner != null) {
            try {
                activeRunner.close();
            } finally {
                activeRunner = null;
            }
        }
    }

    private Path resolveSdzPath(String modelRef) throws IOException {
        Path direct = Path.of(modelRef);
        if (Files.isRegularFile(direct)) {
            return direct.toAbsolutePath().normalize();
        }
        Map<String, Path> discovered = discoverLocalSdzModels();
        Path match = discovered.get(modelRef);
        if (match != null) {
            return match;
        }
        for (Map.Entry<String, Path> entry : discovered.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(modelRef)) {
                return entry.getValue();
            }
        }
        throw new IOException("Local .sdz model not found: " + modelRef);
    }

    private Map<String, Path> discoverLocalSdzModels() {
        Map<String, Path> out = new LinkedHashMap<>();
        Path modelsRoot = kompileHome.resolve("models");
        if (!Files.isDirectory(modelsRoot)) {
            return out;
        }
        try (Stream<Path> walk = Files.walk(modelsRoot, 4)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".sdz"))
                    .sorted()
                    .forEach(p -> {
                        String rel = modelsRoot.relativize(p).toString().replace('\\', '/');
                        String id = rel.toLowerCase().endsWith(".sdz") ? rel.substring(0, rel.length() - 4) : rel;
                        out.putIfAbsent(id, p.toAbsolutePath().normalize());
                    });
        } catch (IOException ignored) {
        }
        return out;
    }
}
