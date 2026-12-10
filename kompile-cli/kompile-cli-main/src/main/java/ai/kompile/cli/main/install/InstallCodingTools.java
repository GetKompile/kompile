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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Installs the standalone {@code kompile-coding-tools} companion extension (:8084):
 * GitHub-like pull-request/diff browser &amp; reviewer over the Diff Index, JGit Drafts,
 * conversation/session linking, Git history, and structural Code Index exploration.
 */
@CommandLine.Command(
        name = "coding-tools",
        aliases = {"kompile-coding-tools", "code-review", "coding"},
        description = "Install the Coding Tools companion app (GitHub-like PR/diff/draft reviewer & code explorer).")
public class InstallCodingTools implements Callable<Integer> {

    public static final String INFO_FILE = ".coding-tools-info.json";
    public static final String JAR_NAME = "kompile-coding-tools.jar";
    public static final String LAUNCHER_NAME = "kompile-coding-tools";
    public static final int DEFAULT_PORT = 8084;
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @CommandLine.Option(names = {"-h", "--help"}, usageHelp = true,
            description = "Show this help message and exit.")
    private boolean help;

    @CommandLine.Option(names = "--status",
            description = "Show installed Coding Tools status without modifying files.")
    private boolean statusOnly;

    @CommandLine.Option(names = "--version",
            description = "Release version to install (default: latest release).")
    private String version;

    @CommandLine.Option(names = "--url",
            description = "Custom base URL for distribution archives.")
    private String baseUrl;

    @CommandLine.Option(names = "--local",
            description = "Install from a local kompile-coding-tools exec JAR or overlay distribution ZIP.")
    private File localArtifact;

    @CommandLine.Option(names = "--from-source",
            description = "Install from a configured harness source or blob store.")
    private String fromSource;

    @CommandLine.Option(names = "--artifact",
            description = "Optional explicit artifact ID inside --from-source.")
    private String artifactId;

    @CommandLine.Option(names = "--build-from-source",
            description = "Build kompile-app-coding-tools from a local Kompile repository checkout.")
    private File sourceRepo;

    @CommandLine.Option(names = {"--dir", "-d"},
            description = "Target Kompile install directory (default: active install root).")
    private File installDir;

    @CommandLine.Option(names = "--force",
            description = "Overwrite an existing Coding Tools installation.")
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
                        ArtifactSourceCatalog.KIND_CODING_TOOLS,
                        "any",
                        force,
                        false);
                System.out.println(res.path("message").asText(
                        "Installed coding-tools from source " + fromSource));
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
            System.err.println("Failed to install coding-tools: " + e.getMessage());
            if (verbose) {
                e.printStackTrace(System.err);
            }
            return 1;
        }
    }

    private void printStatus(Path targetRoot) throws IOException {
        Path jar = targetRoot.resolve("lib").resolve(JAR_NAME);
        Path launcher = targetRoot.resolve("bin").resolve(LAUNCHER_NAME);
        Path info = targetRoot.resolve(INFO_FILE);
        System.out.println("Kompile Coding Tools status:");
        System.out.println("  Install dir: " + targetRoot);
        System.out.println("  Installed:   " + (Files.isRegularFile(jar) ? "yes" : "no"));
        if (Files.isRegularFile(jar)) {
            System.out.println("  JAR:         " + jar + " (" + (Files.size(jar) / (1024 * 1024)) + " MB)");
        }
        if (Files.isRegularFile(launcher)) {
            System.out.println("  Launcher:    " + launcher);
        }
        if (Files.isRegularFile(info)) {
            JsonNode node = MAPPER.readTree(info.toFile());
            System.out.println("  Version:     " + node.path("version").asText("unknown"));
            System.out.println("  InstalledAt: " + node.path("installedAt").asText("unknown"));
        }
    }

    private int installFromLocal(Path localPath, Path targetRoot) throws IOException {
        if (!Files.isRegularFile(localPath)) {
            System.err.println("Local artifact not found: " + localPath);
            return 1;
        }
        Path existing = targetRoot.resolve("lib").resolve(JAR_NAME);
        if (Files.isRegularFile(existing) && !force) {
            System.out.println("Coding Tools is already installed at " + existing + " (pass --force to overwrite).");
            return 0;
        }
        int files = installLocalArtifact(localPath, targetRoot);
        System.out.println("Installed Kompile Coding Tools (" + files + " file(s)) into " + targetRoot);
        System.out.println("Launch with: kompile web --app coding-tools");
        return 0;
    }

    private int buildAndInstallFromSource(Path repoRoot, Path targetRoot) throws Exception {
        if (!Files.isRegularFile(repoRoot.resolve("pom.xml"))) {
            System.err.println("Not a Kompile repository checkout: " + repoRoot);
            return 1;
        }
        String mvn = resolveMavenCommand();
        List<String> cmd = new ArrayList<>();
        cmd.add(mvn);
        cmd.add("package");
        cmd.add("-pl");
        cmd.add(":kompile-app-coding-tools");
        cmd.add("-am");
        cmd.add("-DskipTests");
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repoRoot.toFile()).inheritIO();
        int rc = pb.start().waitFor();
        if (rc != 0) {
            System.err.println("Maven build failed with exit code " + rc);
            return rc;
        }
        Path targetDir = repoRoot.resolve("kompile-app/kompile-app-parent/kompile-app-coding-tools/target");
        Path built = null;
        try (var s = Files.list(targetDir)) {
            built = s.filter(p -> p.getFileName().toString().endsWith("-exec.jar"))
                    .findFirst().orElse(null);
        }
        if (built == null) {
            System.err.println("Could not locate kompile-app-coding-tools *-exec.jar in " + targetDir);
            return 1;
        }
        int files = installLocalArtifact(built, targetRoot);
        System.out.println("Built and installed Kompile Coding Tools (" + files + " file(s)) into " + targetRoot);
        System.out.println("Launch with: kompile web --app coding-tools");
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
            cmd.add("coding-tools");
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
            System.out.println("Installing coding-tools overlay into " + targetRoot + "...");
            Process proc = new ProcessBuilder(cmd).inheritIO().start();
            return proc.waitFor();
        } catch (IOException e) {
            if (os.contains("win")) {
                System.err.println("bash is required for automated release downloads on Windows.");
                System.err.println("Download kompile-dist-<version>-coding-tools-any.zip and run:");
                System.err.println("  kompile install coding-tools --local <path-to-zip>");
                return 3;
            }
            throw e;
        } finally {
            Files.deleteIfExists(installer);
        }
    }

    /**
     * Installs either an executable {@code kompile-coding-tools*.jar} or an overlay ZIP
     * into {@code <targetRoot>/lib/kompile-coding-tools.jar}, writes the launcher script
     * under {@code <targetRoot>/bin/kompile-coding-tools}, and records {@value #INFO_FILE}.
     */
    public static int installLocalArtifact(Path artifactPath, Path targetRoot) throws IOException {
        Path libDir = targetRoot.resolve("lib");
        Path binDir = targetRoot.resolve("bin");
        Files.createDirectories(libDir);
        Files.createDirectories(binDir);

        String name = artifactPath.getFileName().toString().toLowerCase(Locale.ROOT);
        int staged = 0;
        Path destJar = libDir.resolve(JAR_NAME);

        if (name.endsWith(".jar")) {
            verifyExecJar(artifactPath);
            copyAtomically(artifactPath, destJar);
            staged++;
        } else if (name.endsWith(".zip")) {
            staged += extractZipOverlay(artifactPath, targetRoot, destJar);
        } else {
            throw new IOException("Unsupported coding-tools artifact format: " + artifactPath.getFileName()
                    + " (expected .jar or .zip)");
        }

        if (!Files.isRegularFile(destJar)) {
            throw new IOException("Coding Tools archive did not contain " + JAR_NAME);
        }

        writeLauncherScript(binDir.resolve(LAUNCHER_NAME));
        staged++;
        writeInfoFile(targetRoot, destJar, artifactPath.getFileName().toString());
        return staged;
    }

    private static int extractZipOverlay(Path zipPath, Path targetRoot, Path destJar) throws IOException {
        int count = 0;
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String entryName = entry.getName().replace('\\', '/');
                if (entryName.contains("..")) {
                    throw new IOException("Unsafe zip entry path: " + entryName);
                }
                String baseName = entryName.substring(entryName.lastIndexOf('/') + 1);
                if (baseName.equals(JAR_NAME)
                        || (baseName.startsWith("kompile-app-coding-tools") && baseName.endsWith("-exec.jar"))) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        Path tmp = Files.createTempFile(destJar.getParent(), ".coding-tools-", ".jar.tmp");
                        Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                        moveAtomically(tmp, destJar);
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private static void verifyExecJar(Path jarPath) throws IOException {
        try (JarFile jf = new JarFile(jarPath.toFile())) {
            if (jf.getManifest() == null) {
                throw new IOException("JAR is missing MANIFEST.MF: " + jarPath);
            }
        }
    }

    private static void writeLauncherScript(Path launcher) throws IOException {
        String script = """
                #!/usr/bin/env bash
                set -euo pipefail
                SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
                DIST_HOME="$(cd "${SCRIPT_DIR}/.." && pwd)"
                JAR="${DIST_HOME}/lib/kompile-coding-tools.jar"
                if [ ! -f "${JAR}" ]; then
                  echo "Error: ${JAR} not found. Run: kompile install coding-tools" >&2
                  exit 1
                fi
                export KOMPILE_DIST_HOME="${DIST_HOME}"
                exec "${JAVA_HOME:+${JAVA_HOME}/bin/}java" -jar "${JAR}" "$@"
                """;
        Files.writeString(launcher, script, StandardCharsets.UTF_8);
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(launcher, perms);
        } catch (UnsupportedOperationException ignored) { }
    }

    private static void writeInfoFile(Path targetRoot, Path destJar, String sourceName) throws IOException {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("component", "kompile-app-coding-tools");
        node.put("jar", JAR_NAME);
        node.put("defaultPort", DEFAULT_PORT);
        node.put("source", sourceName);
        node.put("sha256", ArchiveBlobStore.sha256File(destJar));
        node.put("sizeBytes", Files.size(destJar));
        node.put("installedAt", Instant.now().toString());
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(targetRoot.resolve(INFO_FILE).toFile(), node);
    }

    private static void copyAtomically(Path src, Path dst) throws IOException {
        Path tmp = Files.createTempFile(dst.getParent(), ".coding-tools-", ".tmp");
        try {
            Files.copy(src, tmp, StandardCopyOption.REPLACE_EXISTING);
            moveAtomically(tmp, dst);
        } catch (IOException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
    }

    private static void moveAtomically(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String resolveMavenCommand() {
        String custom = System.getenv("MVN_BIN");
        if (custom != null && !custom.isBlank()) return custom.trim();
        return "mvn";
    }
}
