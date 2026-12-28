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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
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

    /** Compute a stable, path-safe directory slug for a compiled web model under {@code models/web/<slug>/model.sdz}. */
    public static String defaultWebSlug(String modelRef, Path sourceSdz) {
        String raw = (modelRef != null && !modelRef.isBlank())
                ? modelRef.trim()
                : (sourceSdz != null ? stripExtension(sourceSdz.getFileName().toString()) : "model");
        if (raw.startsWith("web/")) {
            raw = raw.substring("web/".length());
        }
        if (raw.endsWith("/model")) {
            raw = raw.substring(0, raw.length() - "/model".length());
        }
        raw = stripExtension(raw);
        String slug = raw.replace('/', '-').replace('\\', '-').replaceAll("[^A-Za-z0-9._-]", "_");
        while (slug.startsWith(".") || slug.startsWith("-") || slug.startsWith("_")) {
            slug = slug.substring(1);
        }
        if (slug.isEmpty()) {
            slug = "model";
        }
        return slug;
    }

    /** Default isolated output path {@code <kompileHome>/models/web/<slug>/model.sdz}. */
    public static Path defaultWebOutputPath(Path kompileHome, String modelRef, Path sourceSdz) {
        String slug = defaultWebSlug(modelRef, sourceSdz);
        return kompileHome.resolve("models").resolve("web").resolve(slug).resolve("model.sdz")
                .toAbsolutePath().normalize();
    }

    /** Stable model ID corresponding to {@link #defaultWebOutputPath(Path, String, Path)}. */
    public static String defaultWebModelId(String modelRef, Path sourceSdz) {
        return "web/" + defaultWebSlug(modelRef, sourceSdz) + "/model";
    }

    /**
     * Compile a local {@code .sdz} model ahead-of-time into a browser-ready WebGPU + WebAssembly
     * {@code .sdz} archive by spawning {@code ai.kompile.app.subprocess.WebPlanCompileSubprocessMain}
     * with Vulkan + SDX native libraries on the subprocess classpath.
     */
    public static ObjectNode compileWebModel(
            Path kompileHome,
            Path installRoot,
            String modelRef,
            Path outputSdz,
            boolean allowF16,
            boolean allowSubgroups,
            boolean force,
            Consumer<ObjectNode> progressSink) throws IOException {
        Path sourceSdz = resolveSdzPath(kompileHome, modelRef);
        SdxWebModelRunner.SdzInspection srcInfo = SdxWebModelRunner.inspectSdz(sourceSdz);
        if (!srcInfo.validZip()) {
            throw new IOException("Source model is not a valid .sdz archive: " + sourceSdz);
        }

        Path targetOut = outputSdz != null
                ? outputSdz.toAbsolutePath().normalize()
                : defaultWebOutputPath(kompileHome, modelRef, sourceSdz);
        String readyModelId = outputSdz == null
                ? defaultWebModelId(modelRef, sourceSdz)
                : deriveModelId(kompileHome, targetOut);

        if (srcInfo.hasWebPlan() && !force) {
            ObjectNode ready = buildReadyResult(modelRef, sourceSdz, srcInfo, true);
            emitEvent(progressSink, ready);
            return ready;
        }
        if (!force && Files.isRegularFile(targetOut) && isUpToDate(targetOut, sourceSdz)) {
            SdxWebModelRunner.SdzInspection cached = SdxWebModelRunner.inspectSdz(targetOut);
            if (cached.hasWebPlan()) {
                ObjectNode ready = buildReadyResult(readyModelId, targetOut, cached, true);
                emitEvent(progressSink, ready);
                return ready;
            }
        }

        emitProgress(progressSink, "resolving_runtime", 5,
                "Resolving Vulkan + MLIR WebGPU compiler runtime…");
        String classpath = buildWebCompileClasspath(kompileHome, installRoot);
        if (classpath.isBlank()) {
            throw new IOException("No local runtime JAR found for WebGPU compilation. "
                    + "Install lib/kompile-local-runtime.jar with the Vulkan backend overlay.");
        }

        String javaBin = Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add("ai.kompile.app.subprocess.WebPlanCompileSubprocessMain");
        cmd.add("--source");
        cmd.add(sourceSdz.toString());
        cmd.add("--output");
        cmd.add(targetOut.toString());
        cmd.add("--ready-model-id");
        cmd.add(readyModelId);
        if (allowF16) {
            cmd.add("--allow-f16");
        }
        if (allowSubgroups) {
            cmd.add("--allow-subgroups");
        }

        emitProgress(progressSink, "starting_compiler", 8,
                "Launching WebGPU/WASM compiler subprocess for " + sourceSdz.getFileName() + "…");

        ProcessBuilder pb = new ProcessBuilder(cmd);
        Process proc = pb.start();
        StringBuilder stderrBuf = new StringBuilder();
        Thread errReader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (stderrBuf.length() < 65_536) {
                        stderrBuf.append(line).append('\n');
                    }
                }
            } catch (IOException ignored) {
            }
        }, "kompile-web-compile-stderr");
        errReader.setDaemon(true);
        errReader.start();

        ObjectNode finalDone = null;
        String reportedError = null;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                    try {
                        JsonNode node = MAPPER.readTree(trimmed);
                        if (node.isObject()) {
                            ObjectNode obj = (ObjectNode) node;
                            String type = obj.path("type").asText("");
                            if ("done".equalsIgnoreCase(type)) {
                                finalDone = obj;
                                emitEvent(progressSink, obj);
                            } else if ("error".equalsIgnoreCase(type)) {
                                reportedError = obj.path("error").asText(obj.path("message").asText(""));
                                emitEvent(progressSink, obj);
                            } else {
                                emitEvent(progressSink, obj);
                            }
                            continue;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        int exitCode;
        try {
            exitCode = proc.waitFor();
            errReader.join(3000L);
        } catch (InterruptedException ie) {
            proc.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("WebGPU compilation interrupted", ie);
        }

        if (exitCode == 0 && finalDone != null) {
            return finalDone;
        }
        String errDetail = (reportedError != null && !reportedError.isBlank())
                ? reportedError
                : extractTailError(stderrBuf.toString());
        if (errDetail.isBlank()) {
            errDetail = "WebGPU compiler subprocess failed with exit code " + exitCode;
        }
        throw new IOException(errDetail);
    }

    /**
     * Build a subprocess classpath that prioritizes Vulkan + SDX jars (required by
     * {@code sdxExportWebPlan}) ahead of {@code kompile-local-runtime.jar} and {@code kompile-cli.jar}.
     */
    public static String buildWebCompileClasspath(Path kompileHome, Path installRoot) {
        Set<String> entries = new LinkedHashSet<>();
        List<Path> roots = new ArrayList<>();
        if (installRoot != null) {
            roots.add(installRoot.toAbsolutePath().normalize());
        }
        if (kompileHome != null) {
            Path normalizedHome = kompileHome.toAbsolutePath().normalize();
            if (!roots.contains(normalizedHome)) {
                roots.add(normalizedHome);
            }
        }

        // 1. Prepend Vulkan + SDX backend overlay jars if installed under lib/backends/vulkan.
        for (Path root : roots) {
            addJarsInDir(root.resolve("lib").resolve("backends").resolve("vulkan"), entries);
            addFileIfExists(root.resolve("lib").resolve("kompile-local-runtime-vulkan.jar"), entries);
        }

        // 2. Developer/local Maven ~/.m2 Vulkan + SDX snapshots (lets CUDA-lane installs compile
        //    WebGPU plans seamlessly when nd4j-vulkan + nd4j-sdx were built locally).
        Path m2Dl4j = Path.of(System.getProperty("user.home", "."),
                ".m2", "repository", "org", "eclipse", "deeplearning4j");
        addLatestArtifactJars(m2Dl4j.resolve("nd4j-vulkan"), entries);
        addLatestArtifactJars(m2Dl4j.resolve("nd4j-vulkan-preset"), entries);
        addLatestArtifactJars(m2Dl4j.resolve("nd4j-sdx"), entries);
        addLatestArtifactJars(m2Dl4j.resolve("nd4j-sdx-preset"), entries);
        addLatestArtifactJars(m2Dl4j.resolve("nd4j-sdx-model"), entries);

        // 3. Installed runtime & CLI jars (contains WebPlanCompileSubprocessMain, SameDiff, SdxWebModelRunner).
        for (Path root : roots) {
            addFileIfExists(root.resolve("lib").resolve("kompile-local-runtime.jar"), entries);
            addFileIfExists(root.resolve("lib").resolve("kompile-cli.jar"), entries);
        }

        // 4. Current JVM classpath fallback (Maven / IDE test runs).
        String cp = System.getProperty("java.class.path", "");
        if (!cp.isBlank()) {
            for (String item : cp.split(Pattern.quote(File.pathSeparator))) {
                if (!item.isBlank()) {
                    entries.add(item.trim());
                }
            }
        }
        return String.join(File.pathSeparator, entries);
    }

    private static void addJarsInDir(Path dir, Set<String> out) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted()
                    .forEach(p -> out.add(p.toAbsolutePath().normalize().toString()));
        } catch (IOException ignored) {
        }
    }

    private static void addLatestArtifactJars(Path artifactDir, Set<String> out) {
        if (artifactDir == null || !Files.isDirectory(artifactDir)) {
            return;
        }
        try (Stream<Path> versions = Files.list(artifactDir)) {
            Optional<Path> latestVer = versions
                    .filter(Files::isDirectory)
                    .max(Comparator.comparing(p -> p.getFileName().toString()));
            if (latestVer.isEmpty()) {
                return;
            }
            Path verDir = latestVer.get();
            String ver = verDir.getFileName().toString();
            String artifact = artifactDir.getFileName().toString();
            addFileIfExists(verDir.resolve(artifact + "-" + ver + ".jar"), out);
            String platform = detectPlatformClassifier();
            addFileIfExists(verDir.resolve(artifact + "-" + ver + "-" + platform + "-vulkan.jar"), out);
            addFileIfExists(verDir.resolve(artifact + "-" + ver + "-" + platform + ".jar"), out);
        } catch (IOException ignored) {
        }
    }

    private static String detectPlatformClassifier() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String osPart = os.contains("mac") ? "macosx" : (os.contains("win") ? "windows" : "linux");
        String archPart = (arch.contains("aarch64") || arch.contains("arm64")) ? "arm64" : "x86_64";
        return osPart + "-" + archPart;
    }

    private static void addFileIfExists(Path p, Set<String> out) {
        if (p != null && Files.isRegularFile(p)) {
            out.add(p.toAbsolutePath().normalize().toString());
        }
    }

    private static boolean isUpToDate(Path targetOut, Path sourceSdz) {
        try {
            FileTime dstTime = Files.getLastModifiedTime(targetOut);
            FileTime srcTime = Files.getLastModifiedTime(sourceSdz);
            return dstTime.compareTo(srcTime) >= 0;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String deriveModelId(Path kompileHome, Path targetOut) {
        Path modelsRoot = kompileHome.resolve("models").toAbsolutePath().normalize();
        Path norm = targetOut.toAbsolutePath().normalize();
        if (norm.startsWith(modelsRoot)) {
            String rel = modelsRoot.relativize(norm).toString().replace('\\', '/');
            return stripExtension(rel);
        }
        return stripExtension(norm.getFileName().toString());
    }

    private static ObjectNode buildReadyResult(
            String readyModelId,
            Path path,
            SdxWebModelRunner.SdzInspection info,
            boolean alreadyReady) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("type", "done");
        out.put("ok", true);
        out.put("stage", "ready");
        out.put("progress", 100);
        out.put("alreadyReady", alreadyReady);
        out.put("readyModelId", readyModelId);
        out.put("outputPath", path.toAbsolutePath().normalize().toString());
        out.put("hasWebPlan", info.hasWebPlan());
        out.put("shaderFormat", info.shaderFormat());
        out.put("spirvShaderCount", info.spirvShaderCount());
        out.put("wgslShaderCount", info.wgslShaderCount());
        out.put("sdnbShardCount", info.sdnbShardCount());
        out.put("archiveBytes", info.archiveBytes());
        out.put("message", alreadyReady
                ? "WebGPU plan already compiled"
                : "Compiled WebGPU/WASM plan (" + info.spirvShaderCount() + " SPIR-V shaders)");
        return out;
    }

    private static void emitProgress(Consumer<ObjectNode> sink, String stage, int progress, String message) {
        if (sink == null) {
            return;
        }
        ObjectNode ev = MAPPER.createObjectNode();
        ev.put("type", "progress");
        ev.put("ok", true);
        ev.put("stage", stage);
        ev.put("progress", progress);
        ev.put("message", message);
        sink.accept(ev);
    }

    private static void emitEvent(Consumer<ObjectNode> sink, ObjectNode event) {
        if (sink != null && event != null) {
            sink.accept(event);
        }
    }

    private static String extractTailError(String stderr) {
        if (stderr == null || stderr.isBlank()) {
            return "";
        }
        String[] lines = stderr.trim().split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String l = lines[i].trim();
            if (!l.isEmpty() && !l.startsWith("at ")) {
                return l;
            }
        }
        return lines[lines.length - 1].trim();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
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
