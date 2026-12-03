/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.mcp;

import ai.kompile.cli.common.util.NativeCliProcess;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Bootstraps the {@code pi-mcp-adapter} Pi extension on demand into
 * {@code ~/.kompile/cache/pi-mcp-adapter/<version>/<platform>/}, matching how
 * Kompile bootstraps managed CLI harnesses without vendoring third-party
 * packages in the source tree or JAR artifacts.
 */
public final class PiMcpAdapterProvisioner {
    public static final String ADAPTER_PACKAGE = "pi-mcp-adapter";
    public static final String ADAPTER_VERSION = "2.21.0";
    public static final String ADAPTER_SPEC = ADAPTER_PACKAGE + "@" + ADAPTER_VERSION;

    private static final long INSTALL_TIMEOUT_MINUTES = 5;
    private static final int OUTPUT_TAIL_LINES = 40;

    @FunctionalInterface
    interface AdapterInstaller {
        void install(Path stagingDir, String packageSpec) throws IOException;
    }

    private PiMcpAdapterProvisioner() {
    }

    /**
     * Return a local Pi extension directory, bootstrapping {@value #ADAPTER_SPEC}
     * via {@code npm} once per version/platform when first needed. An explicit
     * override ({@code kompile.pi.adapter.path} or {@code KOMPILE_PI_MCP_ADAPTER})
     * is used as-is and is never copied or modified.
     */
    public static Path ensureProvisioned() throws IOException {
        return ensureProvisioned(PiMcpAdapterProvisioner::installWithNpm);
    }

    static Path ensureProvisioned(AdapterInstaller installer) throws IOException {
        String explicit = System.getProperty("kompile.pi.adapter.path");
        if (explicit == null || explicit.isBlank()) {
            explicit = System.getenv("KOMPILE_PI_MCP_ADAPTER");
        }
        if (explicit != null && !explicit.isBlank()) {
            Path path = Path.of(explicit).toAbsolutePath().normalize();
            if (!Files.exists(path)) {
                throw new IOException("Configured Pi MCP adapter path does not exist: " + path);
            }
            return path;
        }

        String platform = platformId();
        Path cacheParent = Path.of(System.getProperty("user.home"), ".kompile", "cache",
                ADAPTER_PACKAGE, ADAPTER_VERSION);
        Path cacheRoot = cacheParent.resolve(platform);
        Path installedPackage = cacheRoot.resolve("node_modules").resolve(ADAPTER_PACKAGE);
        Files.createDirectories(cacheParent);
        Path lockPath = cacheParent.resolve(platform + ".lock");

        try (var channel = java.nio.channels.FileChannel.open(lockPath,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
            Path marker = cacheRoot.resolve(".complete");
            if (Files.isRegularFile(marker)
                    && Files.isRegularFile(installedPackage.resolve("package.json"))) {
                return installedPackage;
            }

            Path temp = cacheParent.resolve(platform + ".tmp-" + ProcessHandle.current().pid());
            boolean moved = false;
            try {
                deleteTree(temp);
                Files.createDirectories(temp);

                McpDiagnostics.log("[MCP] Bootstrapping " + ADAPTER_SPEC + " into " + cacheRoot);
                installer.install(temp, ADAPTER_SPEC);

                Path stagedPackage = temp.resolve("node_modules").resolve(ADAPTER_PACKAGE);
                if (!Files.isRegularFile(stagedPackage.resolve("package.json"))) {
                    throw new IOException("Bootstrapped Pi MCP adapter is missing "
                            + ADAPTER_PACKAGE + "/package.json under " + temp);
                }

                Files.writeString(temp.resolve(".complete"), ADAPTER_SPEC + "\n", StandardCharsets.UTF_8);
                deleteTree(cacheRoot);
                try {
                    Files.move(temp, cacheRoot, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(temp, cacheRoot, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
                McpDiagnostics.log("[MCP] Bootstrapped " + ADAPTER_SPEC + " at " + installedPackage);
                return installedPackage;
            } finally {
                if (!moved) {
                    deleteTreeQuietly(temp);
                }
            }
        }
    }

    static List<String> npmCommand(Path stagingDir, String packageSpec, boolean windows) {
        return List.of(
                windows ? "npm.cmd" : "npm",
                "--prefix", stagingDir.toString(),
                "install",
                "--no-save",
                "--omit=dev",
                packageSpec);
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static void installWithNpm(Path stagingDir, String packageSpec) throws IOException {
        List<String> command = npmCommand(stagingDir, packageSpec, isWindows());
        ProcessBuilder builder = NativeCliProcess.processBuilder(command, stagingDir)
                .redirectErrorStream(true);
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new IOException("Failed to bootstrap " + packageSpec + ": could not start '"
                    + command.get(0) + "' (" + e.getMessage() + "). Install Node.js/npm so Kompile "
                    + "can bootstrap the Pi MCP adapter on demand, or set KOMPILE_PI_MCP_ADAPTER "
                    + "to a local extension directory.", e);
        }

        Deque<String> tail = new ArrayDeque<>(OUTPUT_TAIL_LINES);
        Thread reader = new Thread(() -> {
            try (BufferedReader lines = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()) {
                        synchronized (tail) {
                            if (tail.size() >= OUTPUT_TAIL_LINES) {
                                tail.removeFirst();
                            }
                            tail.addLast(trimmed);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Stream closes when npm exits or is terminated.
            }
        }, "pi-mcp-adapter-installer-output");
        reader.setDaemon(true);
        reader.start();

        boolean finished;
        try {
            finished = process.waitFor(INSTALL_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while bootstrapping " + packageSpec, e);
        }

        if (!finished) {
            process.destroyForcibly();
            joinQuietly(reader);
            throw new IOException("Timed out after " + INSTALL_TIMEOUT_MINUTES + " minutes while bootstrapping "
                    + packageSpec + " with " + String.join(" ", command)
                    + formatOutputTail(tail));
        }

        joinQuietly(reader);
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            throw new IOException("Failed to bootstrap " + packageSpec + " (npm exited with code "
                    + exitCode + "). Ensure npm can reach the registry, or install it manually and set "
                    + "KOMPILE_PI_MCP_ADAPTER." + formatOutputTail(tail));
        }
    }

    private static void joinQuietly(Thread reader) {
        try {
            reader.join(TimeUnit.SECONDS.toMillis(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String formatOutputTail(Deque<String> tail) {
        synchronized (tail) {
            if (tail.isEmpty()) {
                return "";
            }
            return "\n" + String.join("\n", tail);
        }
    }

    public static List<String> launchArguments() throws IOException {
        return List.of("-e", ensureProvisioned().toString());
    }

    public static boolean isPiAgent(String agentName) {
        if (agentName == null) {
            return false;
        }
        String normalized = agentName.toLowerCase(Locale.ROOT).trim();
        return normalized.equals("pi") || normalized.equals("pi-cli")
                || normalized.endsWith("/pi") || normalized.endsWith("\\pi");
    }

    private static String platformId() {
        String os = System.getProperty("os.name", "unknown").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "unknown").toLowerCase(Locale.ROOT);
        String osId = os.contains("win") ? "windows" : os.contains("mac") || os.contains("darwin")
                ? "macos" : os.contains("linux") ? "linux" : os.replaceAll("[^a-z0-9]+", "-");
        String archId = arch.contains("aarch64") || arch.contains("arm64") ? "arm64"
                : arch.contains("x86_64") || arch.contains("amd64") ? "x86_64"
                : arch.replaceAll("[^a-z0-9]+", "-");
        return osId + "-" + archId;
    }

    private static void deleteTreeQuietly(Path root) {
        try {
            deleteTree(root);
        } catch (IOException ignored) {
            // Best-effort cleanup of a failed staging directory.
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    throw new TreeDeleteException(e);
                }
            });
        } catch (TreeDeleteException e) {
            throw e.cause;
        }
    }

    private static final class TreeDeleteException extends RuntimeException {
        private final IOException cause;

        private TreeDeleteException(IOException cause) {
            this.cause = cause;
        }
    }
}
