/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.web.SdxWebModelRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Built-in, ML-free WebGPU + WebAssembly browser model runner served directly by the
 * Kompile Web Harness (no extra port, no external tool installs).
 *
 * <p>Serves the auto-bundled {@code sdx_web_runtime_bg.wasm} (with in-browser Naga
 * SPIR-V &rarr; WGSL translation), JS host glue, and HTML UI directly from classpath
 * resources in {@code kompile-cli-common}, alongside HTTP {@code Range}-capable streaming
 * of locally cached {@code .sdz} models.</p>
 */
@RestController
@RequestMapping("/api/agents/chat/sources/local-models/web-runner")
public class HarnessWebModelRunnerController {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final String RUNNER_APP_BASE = "/api/agents/chat/sources/local-models/web-runner/app/";
    private static final String RUNNER_MODEL_BASE = "/api/agents/chat/sources/local-models/web-runner/model?modelId=";

    private final Path kompileHomeOverride;

    public HarnessWebModelRunnerController() {
        this(null);
    }

    HarnessWebModelRunnerController(Path kompileHomeOverride) {
        this.kompileHomeOverride = kompileHomeOverride;
    }

    public record PackageWebModelRequest(String exportDir, String sourceModelId, String outputName) { }

    @GetMapping("/status")
    public ObjectNode status() {
        Path home = resolveHome();
        ObjectNode out = MAPPER.createObjectNode();
        boolean wasmReady = SdxWebModelRunner.isBundledWasmAvailable();
        long wasmBytes = SdxWebModelRunner.bundledWasmByteSize(null);
        out.put("ok", true);
        out.put("bundledWasmAvailable", wasmReady);
        out.put("bundledWasmBytes", wasmBytes);
        out.put("spirvInBrowserCompiler", true);
        out.put("runnerAppUrl", RUNNER_APP_BASE);

        Map<String, Path> discovered = discoverSdzModels(home);
        ArrayNode models = out.putArray("models");
        int webReady = 0;
        for (Map.Entry<String, Path> entry : discovered.entrySet()) {
            SdxWebModelRunner.SdzInspection info = SdxWebModelRunner.inspectSdz(entry.getValue());
            if (!info.validZip()) {
                continue;
            }
            if (info.hasWebPlan()) {
                webReady++;
            }
            String id = entry.getKey();
            String encodedId = URLEncoder.encode(id, StandardCharsets.UTF_8);
            String modelUrl = RUNNER_MODEL_BASE + encodedId;
            String launchUrl = RUNNER_APP_BASE + "?model=" + URLEncoder.encode(modelUrl, StandardCharsets.UTF_8);

            ObjectNode node = models.addObject();
            node.put("id", id);
            node.put("hasWebPlan", info.hasWebPlan());
            node.put("shaderFormat", info.shaderFormat());
            node.put("spirvShaderCount", info.spirvShaderCount());
            node.put("wgslShaderCount", info.wgslShaderCount());
            node.put("wasmKernelCount", info.wasmKernelCount());
            node.put("sdnbShardCount", info.sdnbShardCount());
            node.put("sdnbTotalBytes", info.sdnbTotalBytes());
            node.put("archiveBytes", info.archiveBytes());
            node.put("modelUrl", modelUrl);
            node.put("launchUrl", launchUrl);
        }
        out.put("totalSdzModels", models.size());
        out.put("webReadyModels", webReady);
        return out;
    }

    @RequestMapping(value = {"/app", "/app/", "/app/index.html"}, method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> appIndex() {
        return serveBundledAsset("/index.html");
    }

    @RequestMapping(value = "/app/sdx-web-host.js", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> appHostJs() {
        return serveBundledAsset("/sdx-web-host.js");
    }

    @RequestMapping(value = "/app/pkg/sdx_web_runtime.js", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> appPkgJs() {
        return serveBundledAsset("/pkg/sdx_web_runtime.js");
    }

    @RequestMapping(value = "/app/pkg/sdx_web_runtime_bg.wasm", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> appPkgWasm() {
        return serveBundledAsset("/pkg/sdx_web_runtime_bg.wasm");
    }

    @RequestMapping(value = "/model", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> serveModel(
            @RequestParam("modelId") String modelId,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader) {
        if (modelId == null || modelId.isBlank() || modelId.contains("..") || modelId.contains("\\")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid modelId");
        }
        Map<String, Path> discovered = discoverSdzModels(resolveHome());
        Path modelPath = discovered.get(modelId.trim());
        if (modelPath == null) {
            for (Map.Entry<String, Path> entry : discovered.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(modelId.trim())) {
                    modelPath = entry.getValue();
                    break;
                }
            }
        }
        if (modelPath == null || !Files.isRegularFile(modelPath)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Local .sdz model not found: " + modelId);
        }

        try {
            long totalLen = Files.size(modelPath);
            long start = 0L;
            long end = totalLen > 0 ? totalLen - 1 : 0L;
            HttpStatus status = HttpStatus.OK;

            if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLen > 0) {
                String spec = rangeHeader.substring("bytes=".length()).trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String sPart = spec.substring(0, dash).trim();
                    String ePart = spec.substring(dash + 1).trim();
                    try {
                        long parsedStart = sPart.isEmpty() ? 0L : Long.parseLong(sPart);
                        long parsedEnd = ePart.isEmpty() ? totalLen - 1 : Math.min(Long.parseLong(ePart), totalLen - 1);
                        if (parsedStart >= 0 && parsedStart <= parsedEnd && parsedStart < totalLen) {
                            start = parsedStart;
                            end = parsedEnd;
                            status = HttpStatus.PARTIAL_CONTENT;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            long length = totalLen == 0 ? 0L : (end - start + 1);
            byte[] slice = readFileRange(modelPath, start, (int) length);

            HttpHeaders headers = securityHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
            headers.setContentLength(slice.length);
            if (status == HttpStatus.PARTIAL_CONTENT) {
                headers.set(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + totalLen);
            }
            return new ResponseEntity<>(slice, headers, status);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), e);
        }
    }

    @PostMapping("/package")
    public ObjectNode packageModel(@RequestBody PackageWebModelRequest req) {
        if (req == null || req.exportDir() == null || req.exportDir().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "exportDir is required");
        }
        Path home = resolveHome();
        Path exportDir = Path.of(req.exportDir().trim()).toAbsolutePath().normalize();
        if (!Files.isDirectory(exportDir) || !Files.isRegularFile(exportDir.resolve("plan.bin"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "exportDir must contain plan.bin");
        }
        Path sourceSdz = null;
        if (req.sourceModelId() != null && !req.sourceModelId().isBlank()) {
            sourceSdz = discoverSdzModels(home).get(req.sourceModelId().trim());
        }
        String rawName = (req.outputName() != null && !req.outputName().isBlank())
                ? req.outputName().trim().replaceAll("[^A-Za-z0-9._-]", "_")
                : exportDir.getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "_");
        if (!rawName.endsWith(".sdz")) {
            rawName = rawName + ".sdz";
        }
        Path outSdz = home.resolve("models").resolve("web").resolve(rawName);
        try {
            Path written = SdxWebModelRunner.packageWebSdz(exportDir, sourceSdz, outSdz);
            SdxWebModelRunner.SdzInspection info = SdxWebModelRunner.inspectSdz(written);
            String modelId = "web/" + rawName.substring(0, rawName.length() - 4);
            String modelUrl = RUNNER_MODEL_BASE + URLEncoder.encode(modelId, StandardCharsets.UTF_8);
            String launchUrl = RUNNER_APP_BASE + "?model=" + URLEncoder.encode(modelUrl, StandardCharsets.UTF_8);

            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("id", modelId);
            out.put("outputPath", written.toString());
            out.put("hasWebPlan", info.hasWebPlan());
            out.put("shaderFormat", info.shaderFormat());
            out.put("archiveBytes", info.archiveBytes());
            out.put("modelUrl", modelUrl);
            out.put("launchUrl", launchUrl);
            return out;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), e);
        }
    }

    private ResponseEntity<byte[]> serveBundledAsset(String route) {
        try {
            SdxWebModelRunner.BundledAsset asset = SdxWebModelRunner.loadBundledAsset(route, null);
            if (asset == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Bundled web runner asset not found: " + route);
            }
            HttpHeaders headers = securityHeaders();
            headers.set(HttpHeaders.CONTENT_TYPE, asset.contentType());
            headers.setContentLength(asset.bytes().length);
            return new ResponseEntity<>(asset.bytes(), headers, HttpStatus.OK);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), e);
        }
    }

    private static HttpHeaders securityHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl("no-store");
        headers.set("Cross-Origin-Opener-Policy", "same-origin");
        headers.set("Cross-Origin-Embedder-Policy", "require-corp");
        return headers;
    }

    private Path resolveHome() {
        return kompileHomeOverride != null ? kompileHomeOverride : KompileHome.homeDirectory().toPath();
    }

    private static Map<String, Path> discoverSdzModels(Path kompileHome) {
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

    private static byte[] readFileRange(Path file, long start, int length) throws IOException {
        if (length <= 0) {
            return new byte[0];
        }
        byte[] out = new byte[length];
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            ch.position(start);
            ByteBuffer buf = ByteBuffer.wrap(out);
            while (buf.hasRemaining()) {
                if (ch.read(buf) < 0) {
                    break;
                }
            }
        }
        return out;
    }
}
