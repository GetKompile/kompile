/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.pipeline.serving.launcher;

import ai.kompile.app.subprocess.BackendConfigurable;
import ai.kompile.app.subprocess.SubprocessEnvironmentPropagator;
import ai.kompile.app.subprocess.SubprocessPlacement;
import ai.kompile.app.subprocess.SubprocessPlacementSupport;
import ai.kompile.app.subprocess.SubprocessProtocolChannel;
import ai.kompile.cli.common.util.JavaRuntimeLocator;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import ai.kompile.pipeline.serving.subprocess.PipelineServingSubprocessArgs;
import ai.kompile.pipeline.serving.subprocess.PipelineServingSubprocessMain;
import ai.kompile.utils.NativeImageInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Starts the single reusable pipeline execution process.
 *
 * <p>There are no one-shot, HTTP, model-specific, or caller-executable branches. Every
 * definition is loaded into the same persistent bidirectional stdio runtime, whose lifecycle is
 * owned by the MCP-side runtime pool.</p>
 */
public class PipelineSubprocessLauncher implements BackendConfigurable {
    private static final Logger logger = LoggerFactory.getLogger(PipelineSubprocessLauncher.class);
    private static final long READY_TIMEOUT_MS = 120_000L;
    private static final String DEFAULT_JVM_HEAP_PROPERTY = "kompile.pipeline.serving.defaultHeapSize";
    private static final String DEFAULT_JVM_HEAP = "4g";
    private static final String BACKEND_SERVICE_RESOURCE =
            "META-INF/services/org.nd4j.linalg.factory.Nd4jBackend";
    private static final String[] FORWARDED_PROPERTY_PREFIXES = {
            "org.nd4j.", "org.bytedeco.", "nd4j.", "cuda.", "cudnn.", "openblas.", "mkl.", "vulkan.", "zluda."
    };

    private final SubprocessPlacementSupport placement = new SubprocessPlacementSupport();
    private final ObjectMapper objectMapper = JsonUtils.standardMapper();

    @Override
    public void applyPlacement(SubprocessPlacement placement) {
        this.placement.applyPlacement(placement);
    }

    /** Launch one reusable runtime session; callers must release it through a pool lease. */
    public PipelineRuntimeSession launch(UnifiedPipelineDefinition definition)
            throws Exception {
        PipelineServingSubprocessArgs args = buildArgs(definition);
        Path argsFile = args.writeToTempFile();
        Process process = null;
        PipelineRuntimeSession session = null;
        try {
            List<String> command = buildCommand(definition, argsFile);
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(false);
            UnifiedPipelineDefinition.ServingConfig serving = definition.getServing() != null
                    ? definition.getServing()
                    : UnifiedPipelineDefinition.ServingConfig.builder().build();
            propagateEnvironment(builder.environment(), serving);
            // Protocol messages get a pipe of their own, which native output written to fd 1 can't reach
            boolean wrapped = SubprocessProtocolChannel.apply(builder);
            process = builder.start();
            session = newSession(definition, process, command, serving.getHeapSize(), wrapped);
            session.awaitReady(Duration.ofMillis(READY_TIMEOUT_MS));
            return session;
        } catch (Throwable failure) {
            // Throwable, not Exception: an Error here (e.g. no native thread left for the
            // session's reader threads) would otherwise leave the started child running.
            if (session != null) session.close();
            else stopChild(process);
            throw failure;
        } finally {
            Files.deleteIfExists(argsFile);
        }
    }

    /** Test seam: the session that takes ownership of a started child. */
    PipelineRuntimeSession newSession(UnifiedPipelineDefinition definition, Process process,
                                      List<String> command, String heapSize, boolean wrapped) {
        return new PipelineRuntimeSession(definition, process, command, heapSize, wrapped);
    }

    private PipelineServingSubprocessArgs buildArgs(UnifiedPipelineDefinition definition)
            throws Exception {
        return new PipelineServingSubprocessArgs(objectMapper.writeValueAsString(definition));
    }

    List<String> buildCommand(UnifiedPipelineDefinition definition, Path argsFile)
            throws IOException {
        LauncherArtifact launcher = resolveLauncher();
        UnifiedPipelineDefinition.ServingConfig serving = definition.getServing() != null
                ? definition.getServing()
                : UnifiedPipelineDefinition.ServingConfig.builder().build();
        List<String> command = new ArrayList<>();
        if (serving.getProcessNice() != null && isPosixHost()) {
            int clampedNice = Math.max(-20, Math.min(19, serving.getProcessNice()));
            command.add("nice");
            command.add("-n");
            command.add(Integer.toString(clampedNice));
        }
        if (launcher.nativeExecutable()) {
            // A GraalVM native image consumes -Xmx and -D before main() but rejects HotSpot -XX
            // flags, so it gets the same heap, properties and device placement without them.
            command.add(launcher.path().toString());
            addRuntimeFlags(command, serving, false);
        } else {
            command.add(JavaRuntimeLocator.javaExecutable());
            command.add("-XX:+UseG1GC");
            command.add("-XX:MaxGCPauseMillis=200");
            command.add("-XX:+ExitOnOutOfMemoryError");
            addRuntimeFlags(command, serving, true);
            if (launcher.classpathMode()) {
                command.add("-cp");
                command.add(launcher.classpath());
                command.add(PipelineServingSubprocessMain.class.getName());
            } else {
                command.add("-jar");
                command.add(launcher.path().toString());
            }
        }
        command.add(argsFile.toAbsolutePath().normalize().toString());
        return command;
    }

    /** Heap cap, forwarded ND4J/JavaCPP properties and device placement, shared by both forms. */
    private void addRuntimeFlags(
            List<String> command,
            UnifiedPipelineDefinition.ServingConfig serving,
            boolean jvmMode) {
        String heapSize = serving.getHeapSize();
        if (heapSize != null && !heapSize.isBlank()) {
            command.add("-Xmx" + heapSize.trim());
        } else if (jvmMode) {
            String defaultHeap = System.getProperty(DEFAULT_JVM_HEAP_PROPERTY, DEFAULT_JVM_HEAP);
            if (defaultHeap != null && !defaultHeap.isBlank()
                    && !"off".equalsIgnoreCase(defaultHeap.trim())
                    && !"none".equalsIgnoreCase(defaultHeap.trim())) {
                command.add("-Xmx" + defaultHeap.trim());
            }
        }
        command.add("-Dorg.bytedeco.javacpp.nopointergc=true");
        if (serving.getMaxCpuThreads() != null && serving.getMaxCpuThreads() > 0) {
            String threads = Integer.toString(serving.getMaxCpuThreads());
            command.add("-Dorg.nd4j.linalg.cpu.threads=" + threads);
            command.add("-Domp.num.threads=" + threads);
        }
        var properties = System.getProperties();
        for (String prefix : FORWARDED_PROPERTY_PREFIXES) {
            for (String key : properties.stringPropertyNames()) {
                if (key.startsWith(prefix)) {
                    command.add("-D" + key + "=" + properties.getProperty(key));
                }
            }
        }
        command.addAll(placement.jvmFlags());
    }

    private LauncherArtifact resolveLauncher() throws IOException {
        return resolveLauncher(
                currentChildClasspath(),
                NativeImageInfo.isRunningInNativeImage(),
                Path.of(System.getProperty("user.dir", ".")),
                System.getenv("KOMPILE_INSTALL_DIR"));
    }

    LauncherArtifact resolveLauncher(
            String childClasspath, boolean nativeParent, Path startDir, String installDir)
            throws IOException {
        String configuredExecutable = firstNonBlank(
                System.getProperty("kompile.pipeline.serving.executable"),
                System.getenv("KOMPILE_PIPELINE_SERVING_EXECUTABLE"));
        if (configuredExecutable != null) {
            Path executable = Path.of(configuredExecutable).toAbsolutePath().normalize();
            if (!Files.isRegularFile(executable) || !Files.isExecutable(executable)) {
                throw new IOException("Configured pipeline runtime is not executable: " + executable);
            }
            return new LauncherArtifact(executable, true);
        }

        String executableName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? "kompile-pipeline-serving.exe" : "kompile-pipeline-serving";
        List<Path> binaries = new ArrayList<>();
        addDistributionCandidates(binaries, executableName, "bin", installDir);
        for (Path candidate : binaries) {
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate) && isNativeBinary(candidate)) {
                return new LauncherArtifact(candidate, true);
            }
        }
        if (nativeParent) {
            throw new IOException("Native Kompile distribution is missing bin/" + executableName);
        }

        String configuredJar = firstNonBlank(
                System.getProperty("kompile.pipeline.serving.jar"),
                System.getenv("KOMPILE_PIPELINE_SERVING_JAR"));
        if (configuredJar != null) {
            Path jar = Path.of(configuredJar).toAbsolutePath().normalize();
            if (!Files.isRegularFile(jar)) {
                throw new IOException("Configured pipeline runtime JAR does not exist: " + jar);
            }
            return new LauncherArtifact(jar, false);
        }

        // When launched from the slim CLI harness + kompile-local-runtime.jar companion, prefer
        // re-using the harness's own classpath so the pipeline child runs on the exact same
        // loaded ND4J/DL4J backend as the parent instead of a separate shaded JAR that can drift.
        Path harnessRuntimeJar = findLocalRuntimeJarOnClasspath(childClasspath);
        if (harnessRuntimeJar != null && isMainAvailableOnClasspath()) {
            return LauncherArtifact.forClasspath(harnessRuntimeJar, childClasspath);
        }

        // Prefer the distribution's single authoritative lib/kompile-local-runtime.jar over
        // standalone duplicate exec JARs so pipeline-serving stays on the same ND4J/DL4J version.
        List<Path> localRuntimeJars = new ArrayList<>();
        addDistributionCandidates(localRuntimeJars, "kompile-local-runtime.jar", "lib", installDir);
        for (Path candidate : localRuntimeJars) {
            if (Files.isRegularFile(candidate)) {
                return LauncherArtifact.forClasspath(candidate, buildLocalRuntimeClasspath(candidate));
            }
        }

        List<Path> jars = new ArrayList<>();
        addDistributionCandidates(jars, "kompile-pipeline-serving.jar", "lib", installDir);
        addDistributionCandidates(jars, "kompile-pipeline-serving-exec.jar", "lib", installDir);
        Path developmentJar = findDevelopmentExecJar(startDir);
        if (developmentJar != null) jars.add(developmentJar);
        for (Path candidate : jars) {
            if (Files.isRegularFile(candidate)) return new LauncherArtifact(candidate, false);
        }

        if (childClasspath != null && !childClasspath.isBlank()
                && isMainAvailableOnClasspath() && hasNd4jBackendOnClasspath()) {
            return LauncherArtifact.forClasspath(Path.of(".").toAbsolutePath().normalize(), childClasspath);
        }
        throw new IOException("No packaged pipeline runtime found; install kompile-pipeline-serving");
    }

    static String currentChildClasspath() {
        return firstNonBlank(
                System.getProperty("kompile.pipeline.serving.classpath"),
                System.getProperty("surefire.test.class.path"),
                System.getProperty("java.class.path", ""));
    }

    static Path findLocalRuntimeJarOnClasspath(String childClasspath) {
        if (childClasspath == null || childClasspath.isBlank()) {
            return null;
        }
        for (String entry : childClasspath.split(Pattern.quote(File.pathSeparator))) {
            if (entry == null || entry.isBlank()) continue;
            Path path = Path.of(entry.trim());
            Path fileName = path.getFileName();
            if (fileName == null) continue;
            String lower = fileName.toString().toLowerCase(Locale.ROOT);
            if (lower.startsWith("kompile-local-runtime") && lower.endsWith(".jar")
                    && Files.isRegularFile(path)) {
                return path.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    static String buildLocalRuntimeClasspath(Path localRuntimeJar) {
        Path normalized = localRuntimeJar.toAbsolutePath().normalize();
        Path libDir = normalized.getParent();
        if (libDir != null) {
            Path cliJar = libDir.resolve("kompile-cli.jar");
            if (Files.isRegularFile(cliJar)) {
                return cliJar.toAbsolutePath().normalize() + File.pathSeparator + normalized;
            }
        }
        return normalized.toString();
    }

    private static boolean isMainAvailableOnClasspath() {
        ClassLoader cl = PipelineSubprocessLauncher.class.getClassLoader();
        if (cl == null) return false;
        String resource = PipelineServingSubprocessMain.class.getName().replace('.', '/') + ".class";
        return cl.getResource(resource) != null;
    }

    private static boolean hasNd4jBackendOnClasspath() {
        ClassLoader cl = PipelineSubprocessLauncher.class.getClassLoader();
        return cl != null && cl.getResource(BACKEND_SERVICE_RESOURCE) != null;
    }

    private void addDistributionCandidates(
            List<Path> candidates, String name, String directory, String installDir) {
        if (installDir != null && !installDir.isBlank()) {
            candidates.add(Path.of(installDir).resolve(directory).resolve(name));
        }
        ProcessHandle.current().info().command().ifPresent(command -> {
            Path executable = Path.of(command).toAbsolutePath().normalize();
            Path bin = executable.getParent();
            if (bin != null && bin.getParent() != null) {
                candidates.add(bin.getParent().resolve(directory).resolve(name));
            }
        });
        candidates.add(Path.of(System.getProperty("user.home"), ".kompile", directory, name));
    }

    /**
     * The newest {@code *-exec.jar} in the serving module's {@code target/}, searching up from
     * {@code start}. A version bump built without {@code clean} leaves the old jar beside the new
     * one, and a directory lists its files in no useful order.
     */
    static Path findDevelopmentExecJar(Path start) {
        Path cursor = start.toAbsolutePath().normalize();
        for (int i = 0; i < 8 && cursor != null; i++, cursor = cursor.getParent()) {
            Path target = cursor.resolve("kompile-app/kompile-data/kompile-pipelines/kompile-pipeline-serving/target");
            if (!Files.isDirectory(target)) continue;
            try (var files = Files.list(target)) {
                Path match = files.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().endsWith("-exec.jar"))
                        .max(Comparator.comparing(PipelineSubprocessLauncher::modifiedTime)
                                .thenComparing(path -> path.getFileName().toString()))
                        .orElse(null);
                if (match != null) return match.toAbsolutePath().normalize();
            } catch (IOException ignored) {
                // Continue toward the workspace root.
            }
        }
        return null;
    }

    private static FileTime modifiedTime(Path path) {
        try {
            return Files.getLastModifiedTime(path);
        } catch (IOException unreadable) {
            return FileTime.fromMillis(0L); // removed or unreadable since it was listed: never the newest
        }
    }

    private void propagateEnvironment(Map<String, String> environment,
                                      UnifiedPipelineDefinition.ServingConfig serving) {
        SubprocessEnvironmentPropagator.propagateToEnvironment(environment);
        placement.applyEnv(environment);
        if (serving != null && serving.getMaxCpuThreads() != null && serving.getMaxCpuThreads() > 0) {
            String threads = Integer.toString(serving.getMaxCpuThreads());
            environment.put("OMP_NUM_THREADS", threads);
            environment.put("OPENBLAS_NUM_THREADS", threads);
            environment.put("MKL_NUM_THREADS", threads);
            environment.put("ND4J_CPU_THREADS", threads);
        }
    }

    private static boolean isPosixHost() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return !os.contains("win");
    }

    /**
     * Distinguish a real compiled native image (ELF, Mach-O, PE) from a JVM shell/batch launcher
     * script under {@code bin/}. Passing HotSpot-less {@code -Xmx} / {@code -D} flags directly to
     * a {@code #!/usr/bin/env bash} wrapper forwards them after {@code -jar} into {@code main()}.
     */
    static boolean isNativeBinary(Path candidate) {
        if (candidate == null || !Files.isRegularFile(candidate)) {
            return false;
        }
        try (var in = Files.newInputStream(candidate)) {
            byte[] magic = in.readNBytes(4);
            if (magic.length < 2) {
                return false;
            }
            // Reject shebang scripts immediately (#!)
            if (magic[0] == '#' && magic[1] == '!') {
                return false;
            }
            // PE / Windows executable ("MZ")
            if (magic[0] == 'M' && magic[1] == 'Z') {
                return true;
            }
            if (magic.length < 4) {
                return false;
            }
            // ELF ("\x7fELF")
            if (magic[0] == 0x7f && magic[1] == 'E' && magic[2] == 'L' && magic[3] == 'F') {
                return true;
            }
            // Mach-O 32/64-bit & universal fat binaries
            int b0 = magic[0] & 0xff;
            int b1 = magic[1] & 0xff;
            int b2 = magic[2] & 0xff;
            int b3 = magic[3] & 0xff;
            boolean machO = (b0 == 0xfe && b1 == 0xed && b2 == 0xfa && (b3 == 0xce || b3 == 0xcf))
                    || ((b0 == 0xce || b0 == 0xcf) && b1 == 0xfa && b2 == 0xed && b3 == 0xfe)
                    || (b0 == 0xca && b1 == 0xfe && b2 == 0xba && b3 == 0xbe);
            return machO;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.trim();
        }
        return null;
    }

    private static void stopChild(Process process) {
        if (process == null || !process.isAlive()) return;
        // Process.destroy(), not a handle signal: nothing reads this child's pipes, and closing
        // them keeps a full, unread pipe from holding the child up while it shuts down.
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    record LauncherArtifact(Path path, boolean nativeExecutable, boolean classpathMode, String classpath) {
        LauncherArtifact {
            path = path.toAbsolutePath().normalize();
        }

        LauncherArtifact(Path path, boolean nativeExecutable) {
            this(path, nativeExecutable, false, null);
        }

        static LauncherArtifact forClasspath(Path anchorJar, String classpath) {
            return new LauncherArtifact(anchorJar, false, true, classpath);
        }
    }
}
