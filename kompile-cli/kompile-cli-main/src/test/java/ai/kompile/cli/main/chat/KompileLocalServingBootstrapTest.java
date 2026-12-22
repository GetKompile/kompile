package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// The installed-model scan also reads ~/.cache model roots; keep it off the developer's real home.
@TemporaryUserHome
class KompileLocalServingBootstrapTest {

    @TempDir
    Path tempDir;

    @Test
    void resolvesInstalledNativeServingExecutableFirst() throws Exception {
        Path install = tempDir.resolve("dist");
        Path component = install.resolve("components")
                .resolve("kompile-model-serving").resolve("1");
        Files.createDirectories(component);
        Path executable = executable(install.resolve("bin")
                .resolve(servingBinaryName()));

        KompileLocalServingBootstrap.LauncherArtifact resolved =
                KompileLocalServingBootstrap.resolveLauncher(
                        install, component, new Properties(), Map.of());

        assertEquals(executable, resolved.path());
        assertTrue(resolved.nativeExecutable());
    }

    @Test
    void resolvesInstalledFatApplicationJarAsJvmFallback() throws Exception {
        Path install = tempDir.resolve("dist");
        Path component = install.resolve("components")
                .resolve("kompile-model-serving").resolve("1");
        Files.createDirectories(component);
        Path jar = component.resolve("kompile-model-serving-1-exec.jar");
        Files.writeString(jar, "fat-jar");

        KompileLocalServingBootstrap.LauncherArtifact resolved =
                KompileLocalServingBootstrap.resolveLauncher(
                        install, component, new Properties(), Map.of());

        assertEquals(jar.toAbsolutePath(), resolved.path());
        assertFalse(resolved.nativeExecutable());
    }

    @Test
    void nativeParentRejectsInstalledExecutableJarFallback() throws Exception {
        Path install = tempDir.resolve("native-dist");
        Path component = install.resolve("components")
                .resolve("kompile-model-serving").resolve("1");
        Files.createDirectories(component);
        Path jar = component.resolve("kompile-model-serving-1-exec.jar");
        Files.writeString(jar, "fat-jar");

        Exception error = assertThrows(Exception.class,
                () -> KompileLocalServingBootstrap.resolveLauncher(
                        install, component, new Properties(), Map.of(), true));

        assertTrue(error.getMessage().contains("bin/kompile-model-serving"));
        assertTrue(error.getMessage().contains("Refusing to fall back"));
    }

    @Test
    void explicitServingExecutableOverrideWins() throws Exception {
        Path install = tempDir.resolve("dist");
        Path component = install.resolve("components")
                .resolve("kompile-model-serving").resolve("1");
        Files.createDirectories(component);
        executable(install.resolve("bin").resolve(servingBinaryName()));
        Path override = executable(tempDir.resolve("custom-serving"));
        Properties properties = new Properties();
        properties.setProperty(
                KompileLocalServingBootstrap.SERVING_EXECUTABLE_PROPERTY,
                override.toString());

        KompileLocalServingBootstrap.LauncherArtifact resolved =
                KompileLocalServingBootstrap.resolveLauncher(
                        install, component, properties, Map.of());

        assertEquals(override, resolved.path());
        assertTrue(resolved.nativeExecutable());
    }

    @Test
    void nativeAndExecutableJarCommandsUseStandaloneServingEntrypoint() throws Exception {
        Path args = tempDir.resolve("args.json");
        Files.writeString(args, "{}");
        Path nativeApp = executable(tempDir.resolve(servingBinaryName()));
        List<String> nativeCommand = KompileLocalServingBootstrap.buildCommand(
                new KompileLocalServingBootstrap.LauncherArtifact(nativeApp, true),
                args, new Properties());

        assertEquals(List.of(
                nativeApp.toString(),
                SessionTmpPaths.jvmTmpDirPropertyArg(),
                args.toAbsolutePath().toString()), nativeCommand);
        assertFalse(nativeCommand.contains("-jar"));
        assertFalse(nativeCommand.contains("-cp"));

        Path java = executable(tempDir.resolve(javaBinaryName()));
        Path jar = tempDir.resolve("kompile-model-serving-exec.jar");
        Files.writeString(jar, "jar");
        Properties properties = new Properties();
        properties.setProperty(
                KompileLocalServingBootstrap.JAVA_EXECUTABLE_PROPERTY,
                java.toString());

        List<String> jvmCommand = KompileLocalServingBootstrap.buildCommand(
                new KompileLocalServingBootstrap.LauncherArtifact(jar, false),
                args, properties);

        assertEquals(java.toString(), jvmCommand.get(0));
        assertTrue(jvmCommand.contains("-jar"));
        assertTrue(jvmCommand.contains(jar.toAbsolutePath().toString()));
        assertEquals(args.toAbsolutePath().toString(), jvmCommand.get(jvmCommand.size() - 1));
        assertFalse(jvmCommand.contains("-cp"));
        assertFalse(jvmCommand.contains("--subprocess=serving"));
        assertFalse(jvmCommand.stream().anyMatch(arg -> arg.startsWith(
                "-D" + KompileLocalServingBootstrap.IDLE_SHUTDOWN_MS_PROPERTY + "=")));

        List<String> nativeWithIdle = KompileLocalServingBootstrap.buildCommand(
                new KompileLocalServingBootstrap.LauncherArtifact(nativeApp, true),
                args, new Properties(), Map.of("idleShutdownMs", 600_000L));
        assertTrue(nativeWithIdle.contains(
                "-D" + KompileLocalServingBootstrap.IDLE_SHUTDOWN_MS_PROPERTY + "=600000"));

        List<String> jvmWithIdle = KompileLocalServingBootstrap.buildCommand(
                new KompileLocalServingBootstrap.LauncherArtifact(jar, false),
                args, properties, Map.of("idleShutdownMs", 600_000L));
        assertTrue(jvmWithIdle.contains(
                "-D" + KompileLocalServingBootstrap.IDLE_SHUTDOWN_MS_PROPERTY + "=600000"));
    }

    @Test
    void writesTheServingSubprocessArgsContract() throws Exception {
        Path model = tempDir.resolve("model.gguf");
        Path tokenizer = tempDir.resolve("tokenizer.json");
        Files.writeString(model, "model");
        Files.writeString(tokenizer, "{}");
        KompileLocalServingBootstrap.ResolvedModel resolvedModel =
                new KompileLocalServingBootstrap.ResolvedModel(
                        "local-model", model, tokenizer);

        Path args = KompileLocalServingBootstrap.writeServingArgs(resolvedModel, 43123);
        try {
            JsonNode json = JsonUtils.standardMapper().readTree(args.toFile());
            assertEquals(43123, json.path("port").asInt());
            assertEquals("127.0.0.1", json.path("host").asText());
            assertEquals("local-model", json.path("modelId").asText());
            assertEquals(model.toAbsolutePath().toString(),
                    json.path("modelPath").asText());
            assertEquals(tokenizer.toAbsolutePath().toString(),
                    json.path("tokenizerPath").asText());
            assertEquals(1024, json.path("maxNewTokens").asInt());
            assertTrue(json.path("temperature").isNull(),
                    "absent temperature must preserve model-family sampling");
            assertTrue(json.path("topK").isNull(),
                    "absent topK must preserve model-family sampling");
            assertTrue(json.has("dspEnabled"));
            assertTrue(json.path("prefixCacheEnabled").isNull());
            assertTrue(json.path("prefixCacheMaxBytes").isNull());
            assertTrue(json.path("prefixCacheBlockSize").isNull());
            assertTrue(json.path("maxStreams").isNull());
            assertTrue(json.path("pagedKvBlockSize").isNull());
            assertTrue(json.path("failClosedMemoryAdmission").isNull());
            assertTrue(json.path("decodePipelineDepth").isNull());
            assertTrue(json.path("pagedKvAttention").isNull());
            assertTrue(json.path("deviceMemoryLimitsBytes").isNull());
        } finally {
            Files.deleteIfExists(args);
        }
    }

    @Test
    void writesExplicitLocalServingRuntimeTuningWithoutInventingDefaults() throws Exception {
        Path model = tempDir.resolve("model.gguf");
        Path tokenizer = tempDir.resolve("tokenizer.json");
        Files.writeString(model, "model");
        Files.writeString(tokenizer, "{}");
        KompileLocalServingBootstrap.ResolvedModel resolvedModel =
                new KompileLocalServingBootstrap.ResolvedModel(
                        "qwen3.5-2b-instruct", model, tokenizer);

        Path args = KompileLocalServingBootstrap.writeServingArgs(
                resolvedModel,
                43123,
                Map.ofEntries(
                        Map.entry("host", "0.0.0.0"),
                        Map.entry("maxNewTokens", 768),
                        Map.entry("temperature", 1.0),
                        Map.entry("topK", 20),
                        Map.entry("dspEnabled", true),
                        Map.entry("optimizerEnabled", false),
                        Map.entry("optimizerFp16", true),
                        Map.entry("memoryThresholdPercent", 81),
                        Map.entry("prefixCacheEnabled", true),
                        Map.entry("prefixCacheMaxBytes", 268_435_456L),
                        Map.entry("prefixCacheBlockSize", 32),
                        Map.entry("maxStreams", 4),
                        Map.entry("pagedKvBlockSize", 64),
                        Map.entry("failClosedMemoryAdmission", true),
                        Map.entry("decodePipelineDepth", 2),
                        Map.entry("pagedKvAttention", true),
                        Map.entry("deviceMemoryLimitsBytes", List.of(15_032_385_536L, 4_294_967_296L))));
        try {
            JsonNode json = JsonUtils.standardMapper().readTree(args.toFile());
            assertEquals("0.0.0.0", json.path("host").asText());
            assertEquals(768, json.path("maxNewTokens").asInt());
            assertEquals(1.0, json.path("temperature").asDouble());
            assertEquals(20, json.path("topK").asInt());
            assertTrue(json.path("dspEnabled").asBoolean());
            assertFalse(json.path("optimizerEnabled").asBoolean());
            assertTrue(json.path("optimizerFp16").asBoolean());
            assertEquals(81, json.path("memoryThresholdPercent").asInt());
            assertTrue(json.path("prefixCacheEnabled").asBoolean());
            assertEquals(268_435_456L, json.path("prefixCacheMaxBytes").asLong());
            assertEquals(32, json.path("prefixCacheBlockSize").asInt());
            assertEquals(4, json.path("maxStreams").asInt());
            assertEquals(64, json.path("pagedKvBlockSize").asInt());
            assertTrue(json.path("failClosedMemoryAdmission").asBoolean());
            assertEquals(2, json.path("decodePipelineDepth").asInt());
            assertTrue(json.path("pagedKvAttention").asBoolean());
            assertEquals(2, json.path("deviceMemoryLimitsBytes").size());
            assertEquals(15_032_385_536L, json.path("deviceMemoryLimitsBytes").get(0).longValue());
            assertEquals(4_294_967_296L, json.path("deviceMemoryLimitsBytes").get(1).longValue());
        } finally {
            Files.deleteIfExists(args);
        }
    }

    @Test
    void rejectsMalformedDeviceCapsBeforeWritingArgs() {
        var model = new KompileLocalServingBootstrap.ResolvedModel(
                "local-model", tempDir.resolve("model.sdz"), null);
        for (Object invalid : List.of(List.of(), List.of(0L), List.of(-1L), List.of(1.5),
                List.of("1024"), List.of(new java.math.BigInteger("9223372036854775808")),
                java.util.Arrays.asList(1024L, null), "1024", 1024L)) {
            assertThrows(IllegalArgumentException.class, () -> KompileLocalServingBootstrap.writeServingArgs(
                    model, 43123, Map.of("deviceMemoryLimitsBytes", invalid)), invalid.toString());
        }
    }

    @Test
    void installedModelAliasPrefersQuantizedGguf() throws Exception {
        Path install = tempDir.resolve("dist");
        Path home = tempDir.resolve("home");
        Path models = home.resolve("models").resolve("chat");
        Files.createDirectories(models);
        Files.writeString(models.resolve(
                "qwen2.5-0.5b-instruct-fp16.gguf"), "fp16");
        Path quantized = models.resolve(
                "qwen2.5-0.5b-instruct-q4_k_m.gguf");
        Files.writeString(quantized, "q4");
        Path tokenizer = home.resolve("models").resolve("tokenizers")
                .resolve("qwen2.5-0.5b").resolve("tokenizer.json");
        Files.createDirectories(tokenizer.getParent());
        Files.writeString(tokenizer, "{}");

        KompileLocalServingBootstrap.ResolvedModel resolved =
                KompileLocalServingBootstrap.resolveModel(
                        "Qwen2.5-0.5B-Instruct", install, home, Map.of());

        assertEquals(quantized.toAbsolutePath(), resolved.modelPath());
        assertEquals(tokenizer.toAbsolutePath(), resolved.tokenizerPath());
    }

    @Test
    void explicitLocalModelUsesSidecarTokenizer() throws Exception {
        Path modelDirectory = tempDir.resolve("model");
        Files.createDirectories(modelDirectory);
        Path model = modelDirectory.resolve("weights.gguf");
        Path tokenizer = modelDirectory.resolve("tokenizer.json");
        Files.writeString(model, "weights");
        Files.writeString(tokenizer, "{}");

        KompileLocalServingBootstrap.ResolvedModel resolved =
                KompileLocalServingBootstrap.resolveLocalModel(
                        modelDirectory, "my-model");

        assertEquals("my-model", resolved.modelId());
        assertEquals(model.toAbsolutePath(), resolved.modelPath());
        assertEquals(tokenizer.toAbsolutePath(), resolved.tokenizerPath());
    }

    @Test
    void explicitStageDirectoryKeepsGeneratedArtifactsAwayFromTheSource() throws Exception {
        Path source = tempDir.resolve("immutable-release/model.gguf");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "weights");
        Path cache = tempDir.resolve("workspace/.kompile/model-cache").toAbsolutePath();

        Path isolated = KompileLocalServingBootstrap.stagedSdzPath(
                source, "int4", Map.of(
                        KompileLocalServingBootstrap.MODEL_STAGE_DIR_ENV, cache.toString()));
        Path defaultPath = KompileLocalServingBootstrap.stagedSdzPath(
                source, "int4", Map.of());

        assertEquals(cache, isolated.getParent());
        assertTrue(Files.isDirectory(cache));
        assertTrue(isolated.getFileName().toString().contains("-int4-"));
        assertEquals(source.getParent(), defaultPath.getParent());
    }

    @Test
    void cachedStageMustMatchTheCurrentConverterFormat() throws Exception {
        Path staged = Files.writeString(tempDir.resolve("model.sdz"), "staged");
        Path report = staged.resolveSibling(staged.getFileName() + ".stage.json");

        Files.writeString(report, "{\"stageFormatVersion\": \"6\"}");
        assertFalse(KompileLocalServingBootstrap.isStagedArtifactValid(staged),
                "a converter-v6 artifact must be restaged by the v7 runtime");

        Files.writeString(report, "{\"stageFormatVersion\": \"7\"}");
        assertTrue(KompileLocalServingBootstrap.isStagedArtifactValid(staged));

        Path primary = Files.writeString(tempDir.resolve("model.safetensors"), "trunk");
        Path mtp = Files.writeString(tempDir.resolve("model_mtp.safetensors"), "mtp-v1");
        assertFalse(KompileLocalServingBootstrap.isStagedArtifactValid(staged, primary),
                "presence of an untracked model_mtp.safetensors sidecar must invalidate stale cache");
        String fp = KompileLocalServingBootstrap.computeSidecarFingerprint(primary);
        Files.writeString(report, "{\"stageFormatVersion\": \"7\", \"sidecarFingerprint\": \"" + fp + "\"}");
        assertTrue(KompileLocalServingBootstrap.isStagedArtifactValid(staged, primary));

        Files.writeString(mtp, "mtp-v2-longer");
        assertFalse(KompileLocalServingBootstrap.isStagedArtifactValid(staged, primary),
                "modifying model_mtp.safetensors must invalidate the cached staged artifact");
    }

    @Test
    void resolvedProjectModelDirectoryUsesTheSameGgufAndTokenizerRules() throws Exception {
        Path modelDirectory = tempDir.resolve("project-model");
        Files.createDirectories(modelDirectory);
        Path model = modelDirectory.resolve("weights.gguf");
        Path tokenizer = modelDirectory.resolve("tokenizer.json");
        Files.writeString(model, "weights");
        Files.writeString(tokenizer, "{}");

        KompileLocalServingBootstrap.ResolvedModel resolved =
                KompileLocalServingBootstrap.resolveProjectModel(
                        "project-model", modelDirectory, null);

        assertEquals("project-model", resolved.modelId());
        assertEquals(model.toAbsolutePath(), resolved.modelPath());
        assertEquals(tokenizer.toAbsolutePath(), resolved.tokenizerPath());
    }

    @Test
    void startupResultInjectsOnlyThePrivateServingEndpoint() throws Exception {
        Path model = tempDir.resolve("model.gguf");
        Files.writeString(model, "model");
        Path app = executable(tempDir.resolve(servingBinaryName()));
        URI endpoint = URI.create("http://127.0.0.1:43123");

        ChatConfig config = new ChatConfig(
                "kompile-local", null,
                "local-test-model", null);
        KompileLocalServingBootstrap.StartupResult result =
                new KompileLocalServingBootstrap.StartupResult(
                        "model", model, null, endpoint,
                        new KompileLocalServingBootstrap.LauncherArtifact(app, true),
                        null, null, null);

        result.applyTo(config);

        assertEquals("model", config.getModel());
        assertEquals(endpoint.toString(), config.getBaseUrl());
        assertTrue(config.isValid());
    }

    @Test
    void missingConfiguredServingExecutableFailsClearly() {
        Properties properties = new Properties();
        properties.setProperty(
                KompileLocalServingBootstrap.SERVING_EXECUTABLE_PROPERTY,
                tempDir.resolve("missing-serving").toString());

        Exception error = assertThrows(Exception.class,
                () -> KompileLocalServingBootstrap.resolveLauncher(
                        tempDir.resolve("dist"), tempDir.resolve("component"),
                        properties, Map.of()));

        assertTrue(error.getMessage().contains("not an executable file"));
    }

    // ── Vision-language packages ──

    @Test
    void visionLanguagePackageIsServedAsItsDirectoryWithItsOwnTokenizer() throws Exception {
        Path pkg = visionPackage(tempDir.resolve("smoldocling-256m"));

        KompileLocalServingBootstrap.ResolvedModel byDirectory =
                KompileLocalServingBootstrap.resolveLocalModel(pkg, null);
        KompileLocalServingBootstrap.ResolvedModel byPart =
                KompileLocalServingBootstrap.resolveLocalModel(
                        pkg.resolve("decoder_model_merged.onnx"), "smol");

        assertEquals("smoldocling-256m", byDirectory.modelId());
        assertEquals(pkg, byDirectory.modelPath());
        assertEquals(pkg.resolve("tokenizer.json"), byDirectory.tokenizerPath());
        assertEquals("smol", byPart.modelId());
        assertEquals(pkg, byPart.modelPath(),
                "a part names its package, never a text model of its own");
    }

    @Test
    void installedVisionLanguagePackageResolvesByItsName() throws Exception {
        Path home = tempDir.resolve("home");
        Path pkg = visionPackage(home.resolve("models").resolve("vlm").resolve("smoldocling-256m"));

        KompileLocalServingBootstrap.ResolvedModel resolved =
                KompileLocalServingBootstrap.resolveModel(
                        "SmolDocling-256M", tempDir.resolve("dist"), home, Map.of());

        assertEquals("SmolDocling-256M", resolved.modelId());
        assertEquals(pkg, resolved.modelPath());
        assertEquals(pkg.resolve("tokenizer.json"), resolved.tokenizerPath());
    }

    @Test
    void aPackageWithoutItsOwnTokenizerFailsInsteadOfBorrowingOne() throws Exception {
        Path home = tempDir.resolve("home");
        Path pkg = visionPackage(home.resolve("models").resolve("vlm").resolve("smoldocling-256m"));
        Files.delete(pkg.resolve("tokenizer.json"));
        Path packaged = home.resolve("models").resolve("tokenizers")
                .resolve("smoldocling-256m").resolve("tokenizer.json");
        Files.createDirectories(packaged.getParent());
        Files.writeString(packaged, "{}");

        IOException error = assertThrows(IOException.class,
                () -> KompileLocalServingBootstrap.resolveModel(
                        "smoldocling-256m", tempDir.resolve("dist"), home, Map.of()));

        assertTrue(error.getMessage().contains(pkg + " has no tokenizer.json"), error.getMessage());
    }

    @Test
    void stagingNeverConvertsAPackagePartIntoATextModel() throws Exception {
        Path pkg = visionPackage(tempDir.resolve("smoldocling-256m"));
        KompileLocalServingBootstrap.ResolvedModel part = new KompileLocalServingBootstrap.ResolvedModel(
                "smol", pkg.resolve("decoder_model_merged.onnx"), null);

        KompileLocalServingBootstrap.ResolvedModel staged =
                KompileLocalServingBootstrap.ensureStagedModel(
                        part, tempDir.resolve("dist"), new Properties(), Map.of(), Map.of());

        assertEquals(part, staged);
        try (var files = Files.list(pkg)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".sdz")),
                    "nothing was staged beside the package parts");
        }
    }

    @Test
    void projectModelNamingAPackagePartServesThePackageWithItsOwnTokenizer() throws Exception {
        Path pkg = visionPackage(tempDir.resolve("project-vlm"));
        Path elsewhere = Files.writeString(tempDir.resolve("other-tokenizer.json"), "{}");

        KompileLocalServingBootstrap.ResolvedModel resolved =
                KompileLocalServingBootstrap.resolveProjectModel(
                        "project-vlm", pkg.resolve("vision_encoder.onnx"), elsewhere);

        assertEquals("project-vlm", resolved.modelId());
        assertEquals(pkg, resolved.modelPath());
        assertEquals(pkg.resolve("tokenizer.json"), resolved.tokenizerPath(),
                "the package loader reads its own tokenizer, so that is the one reported");
    }

    @Test
    void aTextModelBesideVisionPartsStaysATextModel() throws Exception {
        Path pkg = visionPackage(tempDir.resolve("mixed"));
        Path text = Files.writeString(pkg.resolve("model.sdz"), "text model");

        KompileLocalServingBootstrap.ResolvedModel resolved =
                KompileLocalServingBootstrap.resolveLocalModel(text, "text");

        assertEquals(text, resolved.modelPath());
    }

    @Test
    void classpathLauncherForwardsNd4jPropertiesAndPlacementFlags() throws Exception {
        Path args = tempDir.resolve("args.json");
        Files.writeString(args, "{}");
        Path java = executable(tempDir.resolve(javaBinaryName()));
        Path runtimeJar = Files.writeString(tempDir.resolve("kompile-local-runtime.jar"), "jar");
        String harnessCp = tempDir.resolve("kompile-cli.jar") + File.pathSeparator + runtimeJar;
        Properties properties = new Properties();
        properties.setProperty(KompileLocalServingBootstrap.JAVA_EXECUTABLE_PROPERTY, java.toString());

        String previousProp = System.getProperty("org.nd4j.test.servingForwarded");
        System.setProperty("org.nd4j.test.servingForwarded", "yes");
        try {
            List<String> command = KompileLocalServingBootstrap.buildCommand(
                    KompileLocalServingBootstrap.LauncherArtifact.forClasspath(runtimeJar, harnessCp),
                    args,
                    properties,
                    Map.of("servingPlacement", "gpu:1:4096"));

            int cpFlag = command.indexOf("-cp");
            assertTrue(cpFlag > 0, command.toString());
            assertEquals(harnessCp, command.get(cpFlag + 1));
            assertEquals(KompileLocalServingBootstrap.SERVING_MAIN_CLASS, command.get(cpFlag + 2));
            assertEquals(args.toAbsolutePath().toString(), command.get(command.size() - 1));
            assertFalse(command.contains("-jar"), command.toString());
            assertTrue(command.contains("-Dorg.nd4j.test.servingForwarded=yes"), command.toString());
            assertTrue(command.contains("-Dorg.nd4j.gpu.priority=1000"), command.toString());
            assertTrue(command.contains("-Dnd4j.placement.defaultDevice=1"), command.toString());
            assertTrue(command.contains("-Dnd4j.environment.maxDeviceMemory=4096"), command.toString());

            List<String> cpuCommand = KompileLocalServingBootstrap.buildCommand(
                    KompileLocalServingBootstrap.LauncherArtifact.forClasspath(runtimeJar, harnessCp),
                    args,
                    properties,
                    Map.of("servingPlacement", "cpu"));
            assertTrue(cpuCommand.contains("-Dorg.nd4j.cpu.priority=1000"), cpuCommand.toString());
            assertTrue(cpuCommand.contains("-Dorg.nd4j.gpu.priority=0"), cpuCommand.toString());
            assertTrue(cpuCommand.contains("-Dnd4j.multibackend.disabled=true"), cpuCommand.toString());
        } finally {
            if (previousProp == null) {
                System.clearProperty("org.nd4j.test.servingForwarded");
            } else {
                System.setProperty("org.nd4j.test.servingForwarded", previousProp);
            }
        }
    }

    @Test
    void conversionClasspathHonorsExplicitJarAndComponentDir() throws Exception {
        Path install = Files.createDirectories(tempDir.resolve("install"));
        Path explicit = Files.writeString(tempDir.resolve("custom-serving.jar"), "jar");
        Properties properties = new Properties();
        properties.setProperty(KompileLocalServingBootstrap.SERVING_JAR_PROPERTY, explicit.toString());

        assertEquals(explicit.toAbsolutePath().normalize().toString(),
                KompileLocalServingBootstrap.resolveConversionClasspath(install, null, properties, Map.of()));

        Path componentDir = Files.createDirectories(tempDir.resolve("components"));
        Path componentJar = Files.writeString(
                componentDir.resolve("kompile-model-serving-1-exec.jar"), "jar");
        assertEquals(componentJar.toAbsolutePath().normalize().toString(),
                KompileLocalServingBootstrap.resolveConversionClasspath(
                        install, componentDir, new Properties(), Map.of()));
    }

    @Test
    void waitForReadyEmitsLiveLoadingPhasesAndReadyProgress() throws Exception {
        var polls = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/llm/status", exchange -> {
            int n = polls.incrementAndGet();
            String body = switch (n) {
                case 1 -> "{\"loaded\":false,\"loading\":true,\"loadingModelId\":\"qwen-test\",\"loadingPhase\":\"Loading tokenizer\",\"loadElapsedMs\":400}";
                case 2 -> "{\"loaded\":false,\"loading\":true,\"loadingModelId\":\"qwen-test\",\"loadingPhase\":\"Loading pipeline\",\"dspPlanPhase\":\"COMPILING\",\"loadElapsedMs\":1200}";
                default -> "{\"loaded\":true,\"modelId\":\"qwen-test\"}";
            };
            byte[] bytes = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        Process alive = new ProcessBuilder("sleep", "10").start();
        try {
            List<KompileLocalServingBootstrap.StartupProgress> updates = new java.util.ArrayList<>();
            KompileLocalServingBootstrap.waitForReady(
                    alive,
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "qwen-test",
                    10,
                    List.of(),
                    updates::add);

            assertTrue(updates.stream().anyMatch(u -> "loading_model".equals(u.phase())
                    && "Loading tokenizer".equals(u.detail())), updates.toString());
            assertTrue(updates.stream().anyMatch(u -> "loading_model".equals(u.phase())
                    && "Loading pipeline (DSP: COMPILING)".equals(u.detail())), updates.toString());
            assertTrue(updates.stream().anyMatch(u -> "ready".equals(u.phase())
                    && "qwen-test".equals(u.modelId())), updates.toString());
        } finally {
            alive.destroyForcibly();
            server.stop(0);
        }
    }

    @Test
    void waitForReadyFailsFastWhenStatusReportsPreloadError() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/llm/status", exchange -> {
            byte[] bytes = "{\"loaded\":false,\"loading\":false,\"preloadError\":\"out of VRAM\"}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        Process alive = new ProcessBuilder("sleep", "10").start();
        try {
            IOException error = assertThrows(IOException.class, () ->
                    KompileLocalServingBootstrap.waitForReady(
                            alive,
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                            "qwen-test",
                            5,
                            List.of(),
                            null));
            assertTrue(error.getMessage().contains("out of VRAM"), error.getMessage());
        } finally {
            alive.destroyForcibly();
            server.stop(0);
        }
    }

    @Test
    void headlessStatusEventSerializesStructuredPayload() throws Exception {
        var event = ai.kompile.cli.main.chat.exec.HeadlessRunEvent.status(
                "web-1", "loading_model", "Loading Qwen3-4B from disk...",
                "Qwen3-4B", "Loading weights", 2500L).withSequence(1);
        var mapper = ai.kompile.cli.common.util.JsonUtils.standardMapper();
        String line = ai.kompile.cli.main.chat.exec.ExecJsonEvents.event(mapper, event);
        var json = mapper.readTree(line);
        assertEquals("status", json.path("type").asText());
        assertEquals("web-1", json.path("session_id").asText());
        assertEquals("loading_model", json.path("data").path("phase").asText());
        assertEquals("Loading Qwen3-4B from disk...", json.path("data").path("message").asText());
        assertEquals("Qwen3-4B", json.path("data").path("model").asText());
        assertEquals("Loading weights", json.path("data").path("detail").asText());
        assertEquals(2500L, json.path("data").path("elapsedMs").asLong());
    }

    @Test
    void managedNd4jConfigMergesProjectConfigOverGlobalConfig(@TempDir Path tempDir) throws Exception {
        Path globalDir = tempDir.resolve("global-home").resolve(".kompile").resolve("config");
        Path projectDir = tempDir.resolve("my-project");
        Path projectConfigDir = projectDir.resolve("config");
        Files.createDirectories(globalDir);
        Files.createDirectories(projectConfigDir);
        Files.writeString(globalDir.resolve("nd4j-environment-config.json"),
                "{\"optimizerFp16\":true,\"dspEnabled\":true,\"maxDeviceMemory\":1073741824}");
        Files.writeString(projectConfigDir.resolve("nd4j-environment-config.json"),
                "{\"optimizerFp16\":false,\"dspCaptureOomRetries\":3}");

        String prevUserHome = System.getProperty("user.home");
        String prevDistHome = System.getProperty("kompile.dist.home");
        String prevProp = System.getProperty("kompile.nd4j.config.json");
        try {
            System.setProperty("user.home", tempDir.resolve("global-home").toString());
            System.clearProperty("kompile.dist.home");
            System.clearProperty("kompile.nd4j.config.json");

            String mergedJson = KompileLocalServingBootstrap.managedNd4jConfigJson(
                    Map.of("projectRoot", projectDir.toString()));
            assertNotNull(mergedJson);
            JsonNode parsed = new ObjectMapper().readTree(mergedJson);
            assertFalse(parsed.path("optimizerFp16").asBoolean(), "project key must override global key");
            assertTrue(parsed.path("dspEnabled").asBoolean(), "unset project key must inherit global key");
            assertEquals(1073741824L, parsed.path("maxDeviceMemory").asLong());
            assertEquals(3, parsed.path("dspCaptureOomRetries").asInt());
        } finally {
            if (prevUserHome == null) System.clearProperty("user.home"); else System.setProperty("user.home", prevUserHome);
            if (prevDistHome == null) System.clearProperty("kompile.dist.home"); else System.setProperty("kompile.dist.home", prevDistHome);
            if (prevProp == null) System.clearProperty("kompile.nd4j.config.json"); else System.setProperty("kompile.nd4j.config.json", prevProp);
        }
    }

    @Test
    void prefersInstalledLocalRuntimeJarOverStandaloneServingJar() throws Exception {
        Path install = tempDir.resolve("slim-dist");
        Path lib = Files.createDirectories(install.resolve("lib"));
        Path cliJar = lib.resolve("kompile-cli.jar");
        Path runtimeJar = lib.resolve("kompile-local-runtime.jar");
        Path legacyServingJar = lib.resolve("kompile-model-serving.jar");
        Files.writeString(cliJar, "cli-jar");
        Files.writeString(runtimeJar, "local-runtime-jar");
        Files.writeString(legacyServingJar, "legacy-serving-jar");

        KompileLocalServingBootstrap.LauncherArtifact resolved =
                KompileLocalServingBootstrap.resolveLauncher(
                        install, tempDir.resolve("components"), new Properties(), Map.of(), false);

        assertEquals(runtimeJar.toAbsolutePath().normalize(), resolved.path());
        assertFalse(resolved.nativeExecutable());
        assertTrue(resolved.classpathMode());
        assertEquals(
                cliJar.toAbsolutePath().normalize() + File.pathSeparator + runtimeJar.toAbsolutePath().normalize(),
                resolved.classpath());

        String convertCp = KompileLocalServingBootstrap.resolveConversionClasspath(
                install, tempDir.resolve("components"), new Properties(), Map.of());
        assertEquals(
                cliJar.toAbsolutePath().normalize() + File.pathSeparator + runtimeJar.toAbsolutePath().normalize(),
                convertCp);
    }

    @Test
    void managedDiagnosticsOffStripsInheritedEnvVarsAndSuppressesParentJvmFlags() {
        Map<String, String> env = new java.util.LinkedHashMap<>();
        env.put("ND4J_DSP_DIAGNOSTICS", "ALL");
        env.put("ND4J_DSP_DIAGNOSTICS_LEVEL", "full");
        env.put("ND4J_OP_TIMING", "true");
        env.put("PATH", "/usr/bin");

        Map<String, Object> optsOff = Map.of(
                "nd4jConfigJson",
                "{\"dspDiagnostics\":null,\"opTiming\":false,\"servingLogLevel\":\"WARN\"}");
        KompileLocalServingBootstrap.applyManagedDiagnosticsEnvironment(env, optsOff);

        assertFalse(env.containsKey("ND4J_DSP_DIAGNOSTICS"), "diagnostics off must strip inherited ND4J_DSP_DIAGNOSTICS");
        assertFalse(env.containsKey("ND4J_DSP_DIAGNOSTICS_LEVEL"), "diagnostics off must strip inherited ND4J_DSP_DIAGNOSTICS_LEVEL");
        assertFalse(env.containsKey("ND4J_OP_TIMING"), "opTiming=false must strip inherited ND4J_OP_TIMING");
        assertEquals("/usr/bin", env.get("PATH"));

        String prevDsp = System.getProperty("nd4j.dsp.diagnostics");
        String prevOpTiming = System.getProperty("nd4j.op.timing");
        try {
            System.setProperty("nd4j.dsp.diagnostics", "ALL");
            System.setProperty("nd4j.op.timing", "true");
            List<String> cmd = new java.util.ArrayList<>();
            KompileLocalServingBootstrap.appendManagedDiagnosticsJvmFlags(cmd, optsOff);
            KompileLocalServingBootstrap.appendForwardedNd4jProperties(cmd, optsOff);

            assertTrue(cmd.stream().noneMatch(a -> a.startsWith("-Dnd4j.dsp.diagnostics=")),
                    "managed diagnostics off must not forward parent -Dnd4j.dsp.diagnostics: " + cmd);
            assertTrue(cmd.stream().noneMatch(a -> a.startsWith("-Dnd4j.op.timing=")),
                    "managed diagnostics off must not forward parent -Dnd4j.op.timing: " + cmd);
        } finally {
            if (prevDsp == null) System.clearProperty("nd4j.dsp.diagnostics");
            else System.setProperty("nd4j.dsp.diagnostics", prevDsp);
            if (prevOpTiming == null) System.clearProperty("nd4j.op.timing");
            else System.setProperty("nd4j.op.timing", prevOpTiming);
        }
    }

    @Test
    void failedInlineConversionPersistsSubprocessLogAndIncludesPathInError() throws Exception {
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return;
        }
        Path fakeJava = tempDir.resolve("fake-java.sh");
        Files.writeString(fakeJava,
                "#!/bin/sh\n"
                        + "echo '[stage] converting qwen3.8-flash-next.gguf -> staged.sdz'\n"
                        + "echo '[stage] conversion failed: unsupported tensor quant' >&2\n"
                        + "exit 1\n");
        assertTrue(fakeJava.toFile().setExecutable(true));

        Path fakeJar = tempDir.resolve("kompile-local-runtime.jar");
        Files.writeString(fakeJar, "jar");
        Path gguf = tempDir.resolve("qwen3.8-flash-next.gguf");
        Files.writeString(gguf, "GGUF");

        Properties props = new Properties();
        props.setProperty(KompileLocalServingBootstrap.JAVA_EXECUTABLE_PROPERTY, fakeJava.toString());
        props.setProperty(KompileLocalServingBootstrap.SERVING_JAR_PROPERTY, fakeJar.toString());

        KompileLocalServingBootstrap.ResolvedModel model =
                new KompileLocalServingBootstrap.ResolvedModel("qwen3.8-flash-next", gguf, null);

        KompileLocalServingBootstrap.BootstrapException ex = assertThrows(
                KompileLocalServingBootstrap.BootstrapException.class,
                () -> KompileLocalServingBootstrap.ensureStagedModel(
                        model, tempDir, props, Map.of(), Map.of()));

        assertTrue(ex.getMessage().contains("unsupported tensor quant"), ex.getMessage());
        assertTrue(ex.getMessage().contains("model-convert"), ex.getMessage());

        Path convertDir = KompileHome.homeDirectory().toPath()
                .resolve("logs").resolve("subprocesses").resolve("model-convert");
        assertTrue(Files.isDirectory(convertDir), "Expected model-convert log dir: " + convertDir);
        List<Path> logFiles;
        try (var stream = Files.list(convertDir)) {
            logFiles = stream.filter(p -> p.getFileName().toString().endsWith(".log")).toList();
        }
        assertEquals(1, logFiles.size(), "Expected one conversion log file in " + convertDir);
        String logContent = Files.readString(logFiles.get(0));
        assertTrue(logContent.contains("converting qwen3.8-flash-next.gguf"), logContent);
        assertTrue(logContent.contains("unsupported tensor quant"), logContent);

        Path metaFile = convertDir.resolve(
                logFiles.get(0).getFileName().toString().replace(".log", ".meta.json"));
        assertTrue(Files.isRegularFile(metaFile), "Expected meta sidecar: " + metaFile);
        String metaContent = Files.readString(metaFile);
        assertTrue(metaContent.contains("\"FAILED\""), metaContent);
        assertTrue(metaContent.contains("qwen3.8-flash-next"), metaContent);
    }

    @Test
    void resolveLocalModelSkipsMmprojAndMtpSidecarsAndPicksFirstSplitShard() throws Exception {
        Path modelDir = tempDir.resolve("qwen38-gguf");
        Files.createDirectories(modelDir);
        Files.writeString(modelDir.resolve("mmproj-BF16.gguf"), "mmproj");
        Files.writeString(modelDir.resolve("mtp-qwen3.8-flash-next-q8_0.gguf"), "mtp");
        Files.writeString(modelDir.resolve("qwen3.8-flash-next-ud-q2_k_xl-00002-of-00004.gguf"), "p2");
        Files.writeString(modelDir.resolve("qwen3.8-flash-next-ud-q2_k_xl-00001-of-00004.gguf"), "p1");
        Files.writeString(modelDir.resolve("tokenizer.json"), "{}");

        KompileLocalServingBootstrap.ResolvedModel resolved =
                KompileLocalServingBootstrap.resolveLocalModel(modelDir, "unsloth/Qwen3.8-Flash-Next-GGUF");

        assertEquals("qwen3.8-flash-next-ud-q2_k_xl-00001-of-00004.gguf",
                resolved.modelPath().getFileName().toString());
    }

    @Test
    void resolveLocalModelPrefersSourceSafetensorsOverStagedSdzAndSkipsMtpSidecar() throws Exception {
        Path modelDir = tempDir.resolve("qwen38-nvfp4");
        Files.createDirectories(modelDir);
        Files.writeString(modelDir.resolve("model-auto-1797574814662.sdz"), "stale-v3-sdz");
        Files.writeString(modelDir.resolve("model-auto-1797574814662.sdz.stage.json"),
                "{\"stageFormatVersion\": \"3\"}");
        Files.writeString(modelDir.resolve("model_mtp.safetensors"), "mtp-sidecar");
        Files.writeString(modelDir.resolve("model.safetensors"), "main-weights");
        Files.writeString(modelDir.resolve("tokenizer.json"), "{}");

        KompileLocalServingBootstrap.ResolvedModel resolved =
                KompileLocalServingBootstrap.resolveLocalModel(modelDir, "unsloth/Qwen3.8-27B-NVFP4");

        assertEquals("model.safetensors", resolved.modelPath().getFileName().toString());
    }

    @Test
    void resolveHuggingFaceModelEmitsLiveDownloadByteProgress() throws Exception {
        Path modelDir = tempDir.resolve("cache").resolve("pipelines").resolve("org_demo-gguf");
        ai.kompile.modelmanager.KompileModelManager manager =
                new ai.kompile.modelmanager.KompileModelManager(tempDir.resolve("cache")) {
                    @Override
                    public boolean isPipelineModelCached(String huggingFaceRepoId) {
                        return false;
                    }

                    @Override
                    public Path getPipelineModelDirectory(String huggingFaceRepoId) {
                        return modelDir;
                    }

                    @Override
                    public Path downloadPipelineModel(
                            String huggingFaceRepoId,
                            String revision,
                            String hfToken,
                            java.util.function.Consumer<String> progressConsumer,
                            java.util.function.Consumer<DownloadProgress> structuredProgress) throws IOException {
                        Files.createDirectories(modelDir);
                        if (structuredProgress != null) {
                            structuredProgress.accept(new DownloadProgress(
                                    "downloading", "demo-q4_k_m-00001-of-00002.gguf",
                                    1024L, 2048L, 1024L, 4096L, 1, 2, "Downloading shard 1"));
                            structuredProgress.accept(new DownloadProgress(
                                    "downloading", "demo-q4_k_m-00002-of-00002.gguf",
                                    2048L, 2048L, 4096L, 4096L, 2, 2, "Downloaded shard 2"));
                        }
                        Files.writeString(modelDir.resolve("demo-q4_k_m-00001-of-00002.gguf"), "p1");
                        Files.writeString(modelDir.resolve("demo-q4_k_m-00002-of-00002.gguf"), "p2");
                        Files.writeString(modelDir.resolve("tokenizer.json"), "{}");
                        return modelDir;
                    }
                };

        List<KompileLocalServingBootstrap.StartupProgress> events = new java.util.ArrayList<>();
        KompileLocalServingBootstrap.ResolvedModel resolved =
                KompileLocalServingBootstrap.resolveHuggingFaceModel(
                        "org/demo-gguf", tempDir, tempDir, Map.of(), manager, events::add);

        assertEquals("demo-q4_k_m-00001-of-00002.gguf", resolved.modelPath().getFileName().toString());
        assertTrue(events.stream().anyMatch(e -> "downloading".equals(e.phase())
                && e.totalBytes() == 4096L
                && e.bytesDownloaded() == 1024L
                && e.fileIndex() == 1
                && e.totalFiles() == 2
                && e.message().contains("25%")
                && e.detail() != null && e.detail().contains("File 1/2")),
                "Expected percentage + shard download progress event, got: " + events);
    }

    @Test
    void parsesStageConverterStepLinesAndFormatsHeadlines() {
        KompileLocalServingBootstrap.StageStep importing =
                KompileLocalServingBootstrap.parseStageStepLine(
                        "[stage] step=importing | Reading and importing Qwen3-35B.gguf (33.10 GB) into SameDiff graph");
        assertNotNull(importing);
        assertEquals("importing", importing.step());
        assertTrue(importing.detail().contains("33.10 GB"));
        assertTrue(KompileLocalServingBootstrap.conversionStepHeadline("org/qwen-35b", importing.step())
                .contains("importing weights"));

        KompileLocalServingBootstrap.StageStep saving =
                KompileLocalServingBootstrap.parseStageStepLine(
                        "[stage] step=saving | Writing staged SameDiff (.sdz) archive (1200 ops, 450 variables)");
        assertNotNull(saving);
        assertEquals("saving", saving.step());
        assertTrue(KompileLocalServingBootstrap.conversionStepHeadline("org/qwen-35b", saving.step())
                .contains("saving archive to disk"));

        org.junit.jupiter.api.Assertions.assertNull(KompileLocalServingBootstrap.parseStageStepLine("[stage] converting foo -> bar"));
        org.junit.jupiter.api.Assertions.assertNull(KompileLocalServingBootstrap.parseStageStepLine("ordinary log output"));
    }

    /** A SmolDocling-shaped ONNX package: vision encoder, merged decoder, embed tokens, tokenizer. */
    private static Path visionPackage(Path directory) throws Exception {
        Files.createDirectories(directory);
        for (String part : List.of("vision_encoder.onnx", "decoder_model_merged.onnx",
                "embed_tokens.onnx", "tokenizer.json")) {
            Files.writeString(directory.resolve(part), "{}");
        }
        return directory.toAbsolutePath().normalize();
    }

    private Path executable(Path path) throws Exception {
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        Files.writeString(path, "#!/bin/sh\nexit 0\n");
        assertTrue(path.toFile().setExecutable(true));
        return path.toAbsolutePath();
    }

    private static String servingBinaryName() {
        return System.getProperty("os.name", "").toLowerCase().contains("win")
                ? "kompile-model-serving.exe" : "kompile-model-serving";
    }

    private static String javaBinaryName() {
        return System.getProperty("os.name", "").toLowerCase().contains("win")
                ? "java.exe" : "java";
    }
}
