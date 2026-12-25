/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main;

import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.util.JavaRuntimeLocator;
import ai.kompile.utils.NativeImageInfo;
import com.sun.management.OperatingSystemMXBean;

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Resolves a distributable CLI process ABI for request-scoped children and the
 * optional local daemon. Native CLI processes re-exec the native binary;
 * executable-JAR processes use {@code java -jar}. Development classpaths are
 * deliberately not propagated into subprocesses.
 */
public final class CliProcessLauncher {

    private static final List<String> SHELL_NAMES =
            List.of("sh", "bash", "zsh", "dash", "fish");

    private CliProcessLauncher() { }

    /**
     * Native Kompile processes must remain native across request-scoped child
     * boundaries. Mixing a native parent with an executable Spring Boot JAR is
     * both operationally surprising and unsafe for the multi-gigabyte backend
     * artifacts shipped by local-model distributions.
     */
    public static boolean requiresNativeChildren() {
        return NativeImageInfo.isRunningInNativeImage();
    }

    public static boolean isChildArtifactCompatible(boolean nativeExecutable) {
        return childArtifactCompatible(requiresNativeChildren(), nativeExecutable);
    }

    static boolean childArtifactCompatible(boolean nativeParent, boolean nativeExecutable) {
        return !nativeParent || nativeExecutable;
    }

    public static void requireCompatibleChild(
            String component, boolean nativeExecutable, Path artifact) throws IOException {
        requireCompatibleChild(component, nativeExecutable, artifact, requiresNativeChildren());
    }

    static void requireCompatibleChild(
            String component, boolean nativeExecutable, Path artifact, boolean nativeParent)
            throws IOException {
        if (!childArtifactCompatible(nativeParent, nativeExecutable)) {
            throw new IOException("Native Kompile execution requires a native " + component
                    + " child executable, but resolved an executable JAR: " + artifact
                    + ". Install the matching bin/" + component
                    + " artifact or configure its native executable path. JAR fallbacks are "
                    + "available only when the parent Kompile process is running on the JVM.");
        }
    }

    /** Resolve the current native CLI or an explicitly runnable executable JAR. */
    public static Launcher find() {
        String binaryOverride = firstNonBlank(
                System.getProperty("kompile.cli.binary"),
                System.getenv("KOMPILE_CLI_BINARY"));
        if (isRunnableCommand(binaryOverride)) {
            return new Launcher(binaryOverride, List.of());
        }

        String currentCommand = normalizeCurrentCommand(
                ProcessHandle.current().info().command().orElse(null));
        if (currentCommand != null && !isJavaCommand(currentCommand)) {
            if (isShellCommand(currentCommand)) {
                String scriptLauncher = resolveShellWrappedLauncher();
                if (scriptLauncher != null) {
                    return new Launcher(scriptLauncher, List.of());
                }
            } else {
                return new Launcher(currentCommand, List.of());
            }
        }

        // A native process never drops into the executable-JAR tier. In particular,
        // KOMPILE_CLI_JAR must not override native self re-execution.
        if (requiresNativeChildren()) {
            return null;
        }

        String jarOverride = firstNonBlank(
                System.getProperty("kompile.cli.jar"),
                System.getenv("KOMPILE_CLI_JAR"));
        if (isRegularJar(jarOverride)) {
            return jvmLauncher(Path.of(jarOverride).toAbsolutePath().normalize());
        }

        Path codeSource = resolveCodeSource();
        if (codeSource != null && Files.isRegularFile(codeSource)
                && codeSource.getFileName().toString().endsWith(".jar")) {
            return jvmLauncher(codeSource);
        }
        return null;
    }

    private static Launcher jvmLauncher(Path jar) {
        return jvmLauncher(jar, System.getProperty("java.class.path", ""), System.getenv());
    }

    static Launcher jvmLauncher(Path jar, String currentClasspath, Map<String, String> environment) {
        List<String> args = new ArrayList<>(jvmMemoryArguments(environment));
        args.add(SessionTmpPaths.jvmTmpDirPropertyArg());
        Path localRuntimeJar = resolveCompanionLocalRuntimeJar(jar, currentClasspath, environment);
        if (localRuntimeJar != null && !localRuntimeJar.equals(jar.toAbsolutePath().normalize())) {
            args.add("-cp");
            args.add(jar + File.pathSeparator + localRuntimeJar);
            args.add(MainCommand.class.getName());
        } else {
            args.add("-jar");
            args.add(jar.toString());
        }
        return new Launcher(JavaRuntimeLocator.javaExecutable(), args);
    }

    static Path resolveCompanionLocalRuntimeJar(
            Path cliJar, String currentClasspath, Map<String, String> environment) {
        String remoteOnly = firstNonBlank(
                System.getProperty("kompile.cli.remoteOnly"),
                environment == null ? null : environment.get("KOMPILE_CLI_REMOTE_ONLY"));
        if (remoteOnly != null) {
            return null;
        }
        // Full kompile-cli.jar already embeds the local runtime; appending a duplicate
        // ~2.8 GB kompile-local-runtime.jar doubles classpath scan and native-extraction work.
        if (hasEmbeddedLocalRuntime(cliJar)) {
            return null;
        }
        if (currentClasspath != null && !currentClasspath.isBlank()) {
            for (String entry : currentClasspath.split(Pattern.quote(File.pathSeparator))) {
                if (entry == null || entry.isBlank()) continue;
                Path candidate = Path.of(entry.trim());
                Path fileName = candidate.getFileName();
                if (fileName == null) continue;
                String lower = fileName.toString().toLowerCase(Locale.ROOT);
                if (lower.startsWith("kompile-local-runtime") && lower.endsWith(".jar")
                        && Files.isRegularFile(candidate)) {
                    return candidate.toAbsolutePath().normalize();
                }
            }
        }
        if (cliJar != null && cliJar.getParent() != null) {
            Path sibling = cliJar.toAbsolutePath().normalize()
                    .getParent().resolve("kompile-local-runtime.jar");
            if (Files.isRegularFile(sibling)) {
                return sibling;
            }
        }
        return null;
    }

    private static final String EMBEDDED_LOCAL_RUNTIME_MARKER =
            "ai/kompile/graph/reasoning/unified/UnifiedGraph.class";

    static boolean hasEmbeddedLocalRuntime(Path cliJar) {
        if (cliJar == null || !Files.isRegularFile(cliJar)) return false;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(cliJar.toFile())) {
            return zip.getEntry(EMBEDDED_LOCAL_RUNTIME_MARKER) != null;
        } catch (IOException ignored) {
            return false;
        }
    }

    /** The default heap cap: min(2 GiB, 25% of RAM), as in kompile.sh. */
    private static final long DEFAULT_MAX_HEAP_MB = 2048;

    /** Keep in sync with kompile-dist/src/main/scripts/kompile.sh; native children are untouched. */
    static List<String> jvmMemoryArguments(Map<String, String> environment) {
        return jvmMemoryArguments(environment, totalRamMb());
    }

    static List<String> jvmMemoryArguments(Map<String, String> environment, long totalRamMb) {
        List<String> args = new ArrayList<>();
        args.add("-Xms" + firstNonBlank(environment.get("KOMPILE_CLI_INITIAL_HEAP"), "64m"));
        args.add("-XX:G1PeriodicGCInterval=" + firstNonBlank(environment.get("KOMPILE_CLI_IDLE_GC_MS"), "60000"));
        // Tighter heap-free ratios let periodic idle GC actually uncommit unused G1 regions.
        args.add("-XX:MinHeapFreeRatio=15");
        args.add("-XX:MaxHeapFreeRatio=30");
        // Cap ergonomic GC and JIT threads so CLI/MCP JVMs on high-core hosts do not spawn
        // dozens of background threads and per-thread glibc malloc arenas.
        String gcThreads = firstNonBlank(environment.get("KOMPILE_CLI_GC_THREADS"), "2");
        if (!"off".equals(gcThreads)) {
            args.add("-XX:ParallelGCThreads=" + gcThreads);
            args.add("-XX:ConcGCThreads=1");
            args.add("-XX:G1ConcRefinementThreads=" + gcThreads);
            args.add("-XX:CICompilerCount=2");
        }
        String maxHeap = firstNonBlank(environment.get("KOMPILE_CLI_MAX_HEAP"));
        if (maxHeap == null && totalRamMb > 0) maxHeap = Math.min(DEFAULT_MAX_HEAP_MB, totalRamMb / 4) + "m";
        if (maxHeap != null && !maxHeap.equals("off")) args.add("-Xmx" + maxHeap);
        return List.copyOf(args);
    }

    /** Apply glibc arena, trim, and Kompile temp-dir defaults to a child JVM process environment. */
    public static void applyChildMemoryEnvironment(Map<String, String> environment) {
        if (environment == null) return;
        SessionTmpPaths.applyTmpEnvironment(environment, null);
        String arenaMax = firstNonBlank(environment.get("KOMPILE_CLI_MALLOC_ARENA_MAX"), "2");
        if (!"off".equals(arenaMax)) {
            environment.putIfAbsent("MALLOC_ARENA_MAX", arenaMax);
        }
        String trimThreshold = firstNonBlank(environment.get("KOMPILE_CLI_MALLOC_TRIM_THRESHOLD"), "131072");
        if (!"off".equals(trimThreshold)) {
            environment.putIfAbsent("MALLOC_TRIM_THRESHOLD_", trimThreshold);
        }
    }

    private static long totalRamMb() {
        try {
            return ((OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean())
                    .getTotalMemorySize() / (1024 * 1024);
        } catch (RuntimeException | LinkageError e) {
            return 0L;
        }
    }

    /** Build a complete child command or fail with an actionable artifact requirement. */
    public static List<String> commandFor(List<String> applicationArgs) throws IOException {
        Launcher launcher = find();
        if (launcher == null) {
            throw new IOException("No native Kompile CLI or executable CLI JAR is available. "
                    + "Run the installed CLI, or set KOMPILE_CLI_BINARY / KOMPILE_CLI_JAR.");
        }
        return launcher.withArgs(applicationArgs);
    }

    /**
     * Remove Linux's diagnostic {@code " (deleted)"} suffix only when the
     * replacement path is a real executable.
     */
    public static String normalizeCurrentCommand(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        String candidate = command.strip();
        String deletedSuffix = " (deleted)";
        if (candidate.endsWith(deletedSuffix)) {
            candidate = candidate.substring(0, candidate.length() - deletedSuffix.length()).strip();
        }
        return isRunnableCommand(candidate) ? candidate : null;
    }

    private static Path resolveCodeSource() {
        try {
            return Path.of(MainCommand.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toAbsolutePath()
                    .normalize();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String resolveShellWrappedLauncher() {
        String[] arguments = ProcessHandle.current().info().arguments().orElse(null);
        if (arguments == null || arguments.length == 0) {
            return null;
        }
        try {
            Path scriptPath = Path.of(arguments[0]).toAbsolutePath().normalize();
            return Files.isExecutable(scriptPath) ? scriptPath.toString() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isJavaCommand(String command) {
        String name = Path.of(command).getFileName().toString().toLowerCase(Locale.ROOT);
        return name.equals("java") || name.equals("java.exe");
    }

    private static boolean isShellCommand(String command) {
        String name = Path.of(command).getFileName().toString().toLowerCase(Locale.ROOT);
        return SHELL_NAMES.contains(name);
    }

    private static boolean isRegularJar(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            Path path = Path.of(value);
            return Files.isRegularFile(path) && path.getFileName().toString().endsWith(".jar");
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean isRunnableCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        try {
            Path candidate = Path.of(command);
            boolean explicitPath = candidate.isAbsolute()
                    || command.contains("/")
                    || command.contains("\\");
            return !explicitPath || Files.isExecutable(candidate);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    /** A command plus fixed launcher arguments such as {@code -jar <artifact>}. */
    public record Launcher(String command, List<String> prefixArgs) {
        public Launcher {
            prefixArgs = List.copyOf(prefixArgs);
        }

        public List<String> withArgs(List<String> applicationArgs) {
            List<String> commandLine = new ArrayList<>(1 + prefixArgs.size()
                    + applicationArgs.size());
            commandLine.add(command);
            commandLine.addAll(prefixArgs);
            commandLine.addAll(applicationArgs);
            return commandLine;
        }
    }
}
