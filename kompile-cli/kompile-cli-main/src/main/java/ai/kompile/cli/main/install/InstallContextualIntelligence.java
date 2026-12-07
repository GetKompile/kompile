/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.install;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.blob.ArchiveBlobStore;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.UpdateCommand;
import ai.kompile.cli.main.sync.RemoteInstallProbe;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.io.FileUtils;
import picocli.CommandLine;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Installs the standalone {@code kompile-contextual-intelligence} companion overlay (graphs,
 * schemas, ontologies, OWL RL entailment traces, probabilistic/logical reasoning, grounding, and
 * simulation) onto an existing Kompile install, mirroring {@link InstallLocalRuntime}.
 */
@CommandLine.Command(
        name = "contextual-intelligence",
        aliases = {"kompile-contextual-intelligence", "ci-app"},
        description = "Install the Contextual Intelligence app (graphs, ontologies, entailment traces, reasoning).")
public class InstallContextualIntelligence implements Callable<Integer> {

    public static final String INFO_FILE = ".contextual-intelligence-info.json";
    public static final String JAR_NAME = "kompile-contextual-intelligence.jar";
    public static final String LAUNCHER_NAME = "kompile-contextual-intelligence";
    public static final int DEFAULT_PORT = 8083;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @CommandLine.Option(names = {"-h", "--help"}, usageHelp = true,
            description = "Show this help message and exit.")
    private boolean help;

    @CommandLine.Option(names = "--status",
            description = "Show installed Contextual Intelligence app status without modifying files.")
    private boolean statusOnly;

    @CommandLine.Option(names = "--version",
            description = "Release version to install (default: latest release).")
    private String version;

    @CommandLine.Option(names = "--url",
            description = "Custom base URL for distribution archives.")
    private String baseUrl;

    @CommandLine.Option(names = "--local",
            description = "Install from a local kompile-contextual-intelligence exec JAR or overlay distribution ZIP.")
    private File localArtifact;

    @CommandLine.Option(names = "--from-source",
            description = "Install from a configured harness source or blob store (S3/R2/MinIO, github-releases, local-dir).")
    private String fromSource;

    @CommandLine.Option(names = "--artifact",
            description = "Optional explicit artifact ID inside --from-source.")
    private String artifactId;

    @CommandLine.Option(names = "--build-from-source",
            description = "Build kompile-app-contextual-intelligence from a local Kompile repository checkout.")
    private File sourceRepo;

    @CommandLine.Option(names = {"--dir", "-d"},
            description = "Target Kompile install directory (default: active install root).")
    private File installDir;

    @CommandLine.Option(names = "--force",
            description = "Overwrite an existing Contextual Intelligence installation.")
    private boolean force;

    @CommandLine.Option(names = "--verbose",
            description = "Enable verbose output.")
    private boolean verbose;

    @Override
    public Integer call() {
        Path targetRoot = (installDir != null ? installDir : KompileHome.installDirectory())
                .toPath().toAbsolutePath().normalize();
        try {
            if (statusOnly) {
                printStatus(targetRoot);
                return 0;
            }
            if (fromSource != null && !fromSource.isBlank()) {
                var res = ArtifactSourceCatalog.installFromSource(
                        KompileHome.homeDirectory().toPath(),
                        targetRoot,
                        fromSource.trim(),
                        artifactId,
                        ArtifactSourceCatalog.KIND_CONTEXTUAL_INTELLIGENCE,
                        "any",
                        force,
                        false);
                System.out.println(res.path("message").asText(
                        "Installed contextual-intelligence from source " + fromSource));
                return 0;
            }
            if (localArtifact != null) {
                return installFromLocal(localArtifact.toPath().toAbsolutePath().normalize(), targetRoot);
            }
            if (sourceRepo != null) {
                return buildAndInstallFromSource(sourceRepo.toPath().toAbsolutePath().normalize(), targetRoot);
            }
            return installFromRelease(targetRoot);
        } catch (Exception e) {
            System.err.println("Failed to install contextual-intelligence: " + e.getMessage());
            if (verbose) {
                e.printStackTrace(System.err);
            }
            return 1;
        }
    }

    private static void printStatus(Path targetRoot) throws IOException {
        Path jar = targetRoot.resolve("lib").resolve(JAR_NAME);
        Path launcher = targetRoot.resolve("bin").resolve(LAUNCHER_NAME);
        Path localRuntimeJar = targetRoot.resolve("lib").resolve("kompile-local-runtime.jar");
        Path infoFile = targetRoot.resolve(INFO_FILE);
        System.out.println("Contextual Intelligence App Status:");
        System.out.println("  Install root:  " + targetRoot);
        System.out.println("  Default port:  " + DEFAULT_PORT);
        if (Files.isRegularFile(jar)) {
            long bytes = Files.size(jar);
            System.out.println("  App JAR:       installed (" + jar + ", "
                    + String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0)) + ")");
        } else {
            System.out.println("  App JAR:       not installed (run `kompile install contextual-intelligence`)");
        }
        System.out.println("  Launcher:      " + (Files.isRegularFile(launcher) ? launcher : "not installed"));
        System.out.println("  Local runtime: " + (Files.isRegularFile(localRuntimeJar)
                ? "present (" + localRuntimeJar + ")"
                : "not installed — run `kompile install local-runtime` for ND4J graph/reasoning compute"));
        if (Files.isRegularFile(infoFile)) {
            try {
                JsonNode info = MAPPER.readTree(infoFile.toFile());
                String installedAt = info.path("installedAt").asText("");
                if (!installedAt.isBlank()) {
                    System.out.println("  Installed at:  " + installedAt);
                }
                String sourceFile = info.path("sourceFile").asText("");
                if (!sourceFile.isBlank()) {
                    System.out.println("  Source:        " + sourceFile);
                }
            } catch (IOException ignored) {
                // Ignore malformed metadata during status display.
            }
        }
    }

    private int installFromLocal(Path source, Path targetRoot) throws IOException {
        if (!Files.isRegularFile(source)) {
            System.err.println("Local artifact not found: " + source);
            return 1;
        }
        String name = source.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".jar") && !name.endsWith(".zip")) {
            System.err.println("Unsupported local artifact (expected .jar or .zip): " + source);
            return 2;
        }
        int stagedCount = installLocalArtifact(source, targetRoot);
        System.out.println("Installed contextual-intelligence (" + stagedCount + " file(s)) into " + targetRoot);
        printLaunchHint(targetRoot);
        return 0;
    }

    private int buildAndInstallFromSource(Path repoRoot, Path targetRoot) throws Exception {
        Path appPom = repoRoot.resolve("kompile-app/kompile-app-parent/kompile-app-contextual-intelligence/pom.xml");
        if (!Files.isRegularFile(repoRoot.resolve("pom.xml")) || !Files.isRegularFile(appPom)) {
            System.err.println("Not a Kompile repository root (missing " + appPom + "): " + repoRoot);
            return 1;
        }
        String mvnBin = System.getenv("MVN_BIN");
        if (mvnBin == null || mvnBin.isBlank()) {
            mvnBin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "mvn.cmd" : "mvn";
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(mvnBin);
        cmd.add("package");
        cmd.add("-pl");
        cmd.add(":kompile-app-contextual-intelligence");
        cmd.add("-am");
        cmd.add("-DskipTests");
        cmd.add("-Dkompile.skip.nd4j.backend=true");
        System.out.println("Building kompile-app-contextual-intelligence from " + repoRoot + "...");
        Process proc = new ProcessBuilder(cmd).directory(repoRoot.toFile()).inheritIO().start();
        int rc = proc.waitFor();
        if (rc != 0) {
            System.err.println("Maven build failed (exit code " + rc + ").");
            return rc;
        }
        Path targetDir = repoRoot.resolve("kompile-app/kompile-app-parent/kompile-app-contextual-intelligence/target");
        Path execJar = findExecJar(targetDir);
        if (execJar == null) {
            System.err.println("Built exec JAR not found under " + targetDir);
            return 1;
        }
        int staged = installLocalArtifact(execJar, targetRoot);
        System.out.println("Built and installed contextual-intelligence (" + staged + " file(s)) into " + targetRoot);
        printLaunchHint(targetRoot);
        return 0;
    }

    private int installFromRelease(Path targetRoot) throws Exception {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String bashBin = System.getenv("KOMPILE_BASH");
        if (bashBin == null || bashBin.isBlank()) {
            bashBin = "bash";
        }
        Path installer = UpdateCommand.materializeBundledInstaller();
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(bashBin);
            cmd.add(installer.toString());
            cmd.add("--variant");
            cmd.add("contextual-intelligence");
            cmd.add("--dir");
            cmd.add(targetRoot.toString());
            if (version != null && !version.isBlank()) {
                cmd.add("--version");
                cmd.add(version.trim());
            }
            if (baseUrl != null && !baseUrl.isBlank()) {
                cmd.add("--url");
                cmd.add(baseUrl.trim());
            }
            if (force) {
                cmd.add("--force");
            }
            if (verbose) {
                cmd.add("--verbose");
            }
            System.out.println("Installing contextual-intelligence overlay into " + targetRoot + "...");
            Process proc = new ProcessBuilder(cmd).inheritIO().start();
            return proc.waitFor();
        } catch (IOException e) {
            if (os.contains("win")) {
                System.err.println("bash is required for automated release downloads on Windows.");
                System.err.println("Download kompile-dist-<version>-contextual-intelligence-any.zip and run:");
                System.err.println("  kompile install contextual-intelligence --local <path-to-zip>");
                return 3;
            }
            throw e;
        } finally {
            Files.deleteIfExists(installer);
        }
    }

    public static int installLocalArtifact(Path source, Path targetRoot) throws IOException {
        if (!Files.isRegularFile(source)) {
            throw new IOException("Local artifact not found: " + source);
        }
        String name = source.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".jar") && !name.endsWith(".zip")) {
            throw new IOException("Unsupported contextual-intelligence artifact (expected .jar or .zip): " + source);
        }

        int stagedCount;
        if (name.endsWith(".jar")) {
            stageAppJar(source, targetRoot);
            writeLauncherScript(targetRoot);
            stagedCount = 2;
        } else {
            stagedCount = extractOverlayZip(source, targetRoot);
            if (stagedCount == 0) {
                throw new IOException("Archive did not contain lib/" + JAR_NAME + ": " + source);
            }
            if (!Files.isRegularFile(targetRoot.resolve("bin").resolve(LAUNCHER_NAME))) {
                writeLauncherScript(targetRoot);
                stagedCount++;
            }
        }
        recordMetadata(targetRoot, source.getFileName().toString(), stagedCount);
        return stagedCount;
    }

    static Path stageAppJar(Path sourceJar, Path targetRoot) throws IOException {
        validateJar(sourceJar);
        Path libDir = targetRoot.resolve("lib");
        Files.createDirectories(libDir);
        Path targetJar = libDir.resolve(JAR_NAME);
        atomicCopy(sourceJar, targetJar);
        clearBootInfExtracted(libDir);
        return targetJar;
    }

    private static int extractOverlayZip(Path zipPath, Path targetRoot) throws IOException {
        Path libDir = targetRoot.resolve("lib");
        Path binDir = targetRoot.resolve("bin");
        Files.createDirectories(libDir);
        Files.createDirectories(binDir);
        int staged = 0;
        boolean sawJar = false;
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String entryName = entry.getName().replace('\\', '/');
                if (entryName.contains("..")) {
                    throw new IOException("Unsafe ZIP entry path: " + entryName);
                }
                Path dest = resolveOverlayDestination(entryName, libDir, binDir);
                if (dest == null) {
                    continue;
                }
                Files.createDirectories(dest.getParent());
                String destName = dest.getFileName().toString().toLowerCase(Locale.ROOT);
                Path tmp = Files.createTempFile(dest.getParent(), dest.getFileName().toString() + ".staging-", ".tmp");
                try {
                    try (InputStream in = zip.getInputStream(entry)) {
                        Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                    }
                    if (destName.endsWith(".jar")) {
                        validateJar(tmp);
                        sawJar = true;
                    }
                    atomicMove(tmp, dest);
                    if (dest.startsWith(binDir) && !destName.endsWith(".cmd")) {
                        makeExecutable(dest);
                    }
                    staged++;
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
        }
        if (!sawJar) {
            return 0;
        }
        clearBootInfExtracted(libDir);
        return staged;
    }

    private static Path resolveOverlayDestination(String entryName, Path libDir, Path binDir) {
        if (entryName.equals("lib/" + JAR_NAME) || entryName.endsWith("/lib/" + JAR_NAME)) {
            return libDir.resolve(JAR_NAME);
        }
        if (entryName.equals("bin/" + LAUNCHER_NAME) || entryName.endsWith("/bin/" + LAUNCHER_NAME)) {
            return binDir.resolve(LAUNCHER_NAME);
        }
        if (entryName.equals("bin/" + LAUNCHER_NAME + ".cmd")
                || entryName.endsWith("/bin/" + LAUNCHER_NAME + ".cmd")) {
            return binDir.resolve(LAUNCHER_NAME + ".cmd");
        }
        return null;
    }

    /**
     * Generates a portable POSIX shell launcher {@code bin/kompile-contextual-intelligence} that
     * attaches {@code lib/kompile-local-runtime.jar} and {@code lib/backends/*} onto Spring Boot's
     * {@code PropertiesLauncher} {@code -Dloader.path} automatically.
     */
    public static Path writeLauncherScript(Path targetRoot) throws IOException {
        Path binDir = targetRoot.resolve("bin");
        Files.createDirectories(binDir);
        Path launcher = binDir.resolve(LAUNCHER_NAME);
        String script = """
                #!/usr/bin/env bash
                set -euo pipefail
                SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
                INSTALL_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
                APP_JAR="${INSTALL_DIR}/lib/kompile-contextual-intelligence.jar"
                if [ ! -f "${APP_JAR}" ]; then
                    echo "ERROR: ${APP_JAR} not found. Install with: kompile install contextual-intelligence" >&2
                    exit 1
                fi
                JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/java}"
                JAVA_BIN="${JAVA_BIN:-java}"
                LOADER_PATHS=()
                if [ -f "${INSTALL_DIR}/lib/kompile-local-runtime.jar" ]; then
                    LOADER_PATHS+=("${INSTALL_DIR}/lib/kompile-local-runtime.jar")
                fi
                if [ -d "${INSTALL_DIR}/lib/backends" ]; then
                    LOADER_PATHS+=("${INSTALL_DIR}/lib/backends")
                fi
                export KOMPILE_DIST_HOME="${KOMPILE_DIST_HOME:-${INSTALL_DIR}}"
                LOADER_ARG=()
                if [ "${#LOADER_PATHS[@]}" -gt 0 ]; then
                    IFS=,
                    LOADER_ARG=("-Dloader.path=${LOADER_PATHS[*]}")
                    unset IFS
                fi
                exec "${JAVA_BIN}" "${LOADER_ARG[@]}" ${KOMPILE_CI_JVM_OPTS:-} -jar "${APP_JAR}" "$@"
                """;
        Path tmp = Files.createTempFile(binDir, "." + LAUNCHER_NAME + "-", ".tmp");
        try {
            Files.writeString(tmp, script, StandardCharsets.UTF_8);
            makeExecutable(tmp);
            atomicMove(tmp, launcher);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return launcher;
    }

    public static void recordMetadata(Path targetRoot, String sourceFile, int stagedFiles) {
        try {
            ObjectNode info = MAPPER.createObjectNode();
            info.put("schemaVersion", 1);
            info.put("component", "kompile-app-contextual-intelligence");
            info.put("platform", RemoteInstallProbe.currentPlatform());
            info.put("defaultPort", DEFAULT_PORT);
            info.put("installedAt", Instant.now().toString());
            if (sourceFile != null && !sourceFile.isBlank()) {
                info.put("sourceFile", sourceFile);
            }
            info.put("stagedFiles", stagedFiles);
            Path jar = targetRoot.resolve("lib").resolve(JAR_NAME);
            if (Files.isRegularFile(jar)) {
                info.put("sha256", ArchiveBlobStore.sha256File(jar));
            }
            Path infoPath = targetRoot.resolve(INFO_FILE);
            Path tmp = Files.createTempFile(targetRoot, ".contextual-intelligence-info-", ".tmp");
            try {
                MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), info);
                atomicMove(tmp, infoPath);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ignored) {
            // Best-effort metadata recording.
        }
    }

    private static void printLaunchHint(Path targetRoot) {
        System.out.println("Launch with:");
        System.out.println("  kompile web --app contextual-intelligence");
        System.out.println("  " + targetRoot.resolve("bin").resolve(LAUNCHER_NAME));
        if (!Files.isRegularFile(targetRoot.resolve("lib").resolve("kompile-local-runtime.jar"))) {
            System.out.println("Note: install the local-runtime companion for local ND4J graph/reasoning compute:");
            System.out.println("  kompile install local-runtime");
        }
    }

    private static Path findExecJar(Path targetDir) throws IOException {
        if (!Files.isDirectory(targetDir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(targetDir)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith("kompile-app-contextual-intelligence-") && n.endsWith("-exec.jar");
                    })
                    .findFirst()
                    .orElse(null);
        }
    }

    private static void validateJar(Path jarPath) throws IOException {
        try (JarFile jf = new JarFile(jarPath.toFile())) {
            if (jf.size() == 0) {
                throw new IOException("Empty JAR: " + jarPath);
            }
        }
    }

    private static void atomicCopy(Path source, Path target) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString() + ".staging-", ".tmp");
        try {
            Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING);
            atomicMove(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void atomicMove(Path src, Path dest) throws IOException {
        try {
            Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void makeExecutable(Path file) {
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ,
                    PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(file, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            file.toFile().setExecutable(true, false);
        }
    }

    private static void clearBootInfExtracted(Path libDir) {
        Path extracted = libDir.resolve(".boot-inf-extracted");
        if (Files.exists(extracted)) {
            try {
                FileUtils.deleteDirectory(extracted.toFile());
            } catch (IOException ignored) {
                // Best-effort cleanup of stale extracted subprocess jars.
            }
        }
    }
}
