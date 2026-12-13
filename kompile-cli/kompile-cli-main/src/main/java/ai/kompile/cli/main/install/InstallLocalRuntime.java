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
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Installs the backend-coupled {@code kompile-local-runtime} companion overlay onto a
 * slim {@code cli-harness} install so local models, dense embeddings, knowledge graph
 * reasoning, and local crawls activate automatically on the next {@code kompile} run.
 */
@CommandLine.Command(
        name = "local-runtime",
        aliases = {"kompile-local-runtime"},
        description = "Install the local-runtime companion (ND4J, dense embeddings, graph reasoning, local models).")
public class InstallLocalRuntime implements Callable<Integer> {

    public static final String LOCAL_RUNTIME_INFO_FILE = ".local-runtime-info.json";
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @CommandLine.Option(names = {"-h", "--help"}, usageHelp = true,
            description = "Show this help message and exit.")
    private boolean help;

    @CommandLine.Option(names = {"--backend", "--backend-profile"}, defaultValue = "auto",
            description = "Backend profile: auto (detect host hardware), cpu, cpu-avx2, cuda-12.6, cuda-12.9, cuda-13.1, vulkan, zluda, zluda-rocm-7.2.4, hexagon, tpu. Default: ${DEFAULT-VALUE}")
    private String backend = "auto";

    @CommandLine.Option(names = "--status",
            description = "Show installed local-runtime status, detected platform, and hardware backend without modifying files.")
    private boolean statusOnly;

    @CommandLine.Option(names = "--version",
            description = "Release version to install (default: latest release).")
    private String version;

    @CommandLine.Option(names = "--url",
            description = "Custom base URL for distribution archives.")
    private String baseUrl;

    @CommandLine.Option(names = "--local",
            description = "Install from a local kompile-local-runtime JAR or local-runtime distribution ZIP.")
    private File localArtifact;

    @CommandLine.Option(names = "--from-source",
            description = "Install from a configured harness source or blob store (S3/R2/MinIO, github-releases, local-dir).")
    private String fromSource;

    @CommandLine.Option(names = "--artifact",
            description = "Optional explicit artifact ID inside --from-source (defaults to best platform/backend match).")
    private String artifactId;

    @CommandLine.Option(names = "--build-from-source",
            description = "Build kompile-local-runtime from a local Kompile repository checkout.")
    private File sourceRepo;

    @CommandLine.Option(names = {"--dir", "-d"},
            description = "Target Kompile install directory (default: active install root).")
    private File installDir;

    @CommandLine.Option(names = "--force",
            description = "Overwrite an existing local-runtime installation.")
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
                        ArtifactSourceCatalog.KIND_LOCAL_RUNTIME,
                        backend,
                        force,
                        false);
                System.out.println(res.path("message").asText("Installed local-runtime from source " + fromSource));
                return 0;
            }
            String effectiveBackend = resolveEffectiveBackend(backend, targetRoot);
            if (localArtifact != null) {
                return installFromLocal(localArtifact.toPath().toAbsolutePath().normalize(), targetRoot, effectiveBackend);
            }
            if (sourceRepo != null) {
                return buildAndInstallFromSource(sourceRepo.toPath().toAbsolutePath().normalize(), targetRoot, effectiveBackend);
            }
            return installFromRelease(targetRoot, resolveReleaseBackend(backend, targetRoot));
        } catch (Exception e) {
            System.err.println("Failed to install local-runtime: " + e.getMessage());
            if (verbose) {
                e.printStackTrace(System.err);
            }
            return 1;
        }
    }

    static String resolveEffectiveBackend(String requestedBackend, Path targetRoot) {
        if (requestedBackend != null && !requestedBackend.isBlank()
                && !"auto".equalsIgnoreCase(requestedBackend.trim())) {
            return requestedBackend.trim();
        }
        return RemoteInstallProbe.probeLocal(targetRoot).effectiveBackend();
    }

    /**
     * Backend handed to the release installer. With no backend requested and no lane recorded
     * for the install, {@code auto} lets install.sh pick among the lanes the release publishes
     * for this host.
     */
    static String resolveReleaseBackend(String requestedBackend, Path targetRoot) {
        if (requestedBackend != null && !requestedBackend.isBlank()
                && !"auto".equalsIgnoreCase(requestedBackend.trim())) {
            return requestedBackend.trim();
        }
        RemoteInstallProbe probe = RemoteInstallProbe.probeLocal(targetRoot);
        return probe.hasInstalledBackend() ? probe.installedBackend() : "auto";
    }

    private static void printStatus(Path targetRoot) throws IOException {
        RemoteInstallProbe probe = RemoteInstallProbe.probeLocal(targetRoot);
        Path jar = targetRoot.resolve("lib").resolve("kompile-local-runtime.jar");
        Path infoFile = targetRoot.resolve(LOCAL_RUNTIME_INFO_FILE);
        System.out.println("Local Runtime Status:");
        System.out.println("  Install root:      " + targetRoot);
        System.out.println("  Host platform:     " + probe.platform());
        System.out.println("  Detected backend:  " + probe.detectedBackend());
        System.out.println("  Effective backend: " + probe.effectiveBackend());
        if (Files.isRegularFile(jar)) {
            long bytes = Files.size(jar);
            System.out.println("  Companion JAR:     installed (" + jar + ", " + String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0)) + ")");
        } else {
            System.out.println("  Companion JAR:     not installed (run `kompile install local-runtime --from-source <source>`)");
        }
        if (Files.isRegularFile(infoFile)) {
            try {
                JsonNode info = MAPPER.readTree(infoFile.toFile());
                System.out.println("  Recorded backend:  " + info.path("backendProfile").asText("unknown"));
                System.out.println("  Recorded platform: " + info.path("platform").asText("unknown"));
                String installedAt = info.path("installedAt").asText("");
                if (!installedAt.isBlank()) {
                    System.out.println("  Installed at:      " + installedAt);
                }
            } catch (IOException ignored) {
                // Ignore malformed metadata during status display.
            }
        }
        Path backendsDir = targetRoot.resolve("lib").resolve("backends");
        if (Files.isDirectory(backendsDir)) {
            List<String> dirs = new ArrayList<>();
            try (Stream<Path> stream = Files.list(backendsDir)) {
                stream.filter(Files::isDirectory)
                        .map(p -> p.getFileName().toString())
                        .sorted()
                        .forEach(dirs::add);
            }
            if (!dirs.isEmpty()) {
                System.out.println("  Backend libs:      " + String.join(", ", dirs));
            }
        }
    }

    private int installFromLocal(Path source, Path targetRoot, String effectiveBackend) throws IOException {
        if (!Files.isRegularFile(source)) {
            System.err.println("Local artifact not found: " + source);
            return 1;
        }
        String name = source.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".jar") && !name.endsWith(".zip")) {
            System.err.println("Unsupported local artifact (expected .jar or .zip): " + source);
            return 2;
        }
        int stagedCount = installLocalArtifact(source, targetRoot, effectiveBackend);
        if (name.endsWith(".jar")) {
            System.out.println("Installed local-runtime companion (" + effectiveBackend + "): "
                    + targetRoot.resolve("lib").resolve("kompile-local-runtime.jar"));
        } else {
            System.out.println("Installed local-runtime overlay (" + effectiveBackend + ", " + stagedCount
                    + " file(s)) into " + targetRoot.resolve("lib"));
        }
        System.out.println("bin/kompile detects it automatically on the next invocation.");
        return 0;
    }

    private int buildAndInstallFromSource(Path repoRoot, Path targetRoot, String effectiveBackend) throws Exception {
        if (!Files.isRegularFile(repoRoot.resolve("pom.xml"))
                || !Files.isRegularFile(repoRoot.resolve("kompile-cli/kompile-local-runtime/pom.xml"))) {
            System.err.println("Not a Kompile repository root (missing kompile-cli/kompile-local-runtime/pom.xml): " + repoRoot);
            return 2;
        }
        String mvnCmd = "mvn";
        File configuredMvn = new File(System.getProperty("user.home"), "dev-apps/mvn/bin/mvn");
        if (configuredMvn.isFile() && configuredMvn.canExecute()) {
            mvnCmd = configuredMvn.getAbsolutePath();
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(mvnCmd);
        cmd.add("package");
        cmd.add("-pl");
        cmd.add(":kompile-local-runtime");
        cmd.add("-am");
        cmd.add("-DskipTests");
        cmd.add("-Dkompile.backend=" + effectiveBackend);
        System.out.println("Building kompile-local-runtime (" + effectiveBackend + ") from " + repoRoot + "...");
        Process proc = new ProcessBuilder(cmd).directory(repoRoot.toFile()).inheritIO().start();
        int rc = proc.waitFor();
        if (rc != 0) {
            System.err.println("Maven build failed (exit code " + rc + ").");
            return rc;
        }
        Path targetDir = repoRoot.resolve("kompile-cli/kompile-local-runtime/target");
        Path shadedJar = findShadedJar(targetDir);
        if (shadedJar == null) {
            System.err.println("Built shaded JAR not found under " + targetDir);
            return 1;
        }
        StagedRuntimeJar staged = stageLocalRuntimeJarWithDigest(shadedJar, targetRoot);
        recordLocalRuntimeMetadata(targetRoot, effectiveBackend, shadedJar.getFileName().toString(), 1, staged.sha256());
        System.out.println("Built and installed local-runtime companion (" + effectiveBackend + "): " + staged.path());
        System.out.println("bin/kompile detects it automatically on the next invocation.");
        return 0;
    }

    private int installFromRelease(Path targetRoot, String effectiveBackend) throws Exception {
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
            cmd.add("local-runtime");
            cmd.add("--backend-profile");
            cmd.add(effectiveBackend);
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
            System.out.println("Installing local-runtime companion (backend=" + effectiveBackend + ") into " + targetRoot + "...");
            Process proc = new ProcessBuilder(cmd).inheritIO().start();
            return proc.waitFor();
        } catch (IOException e) {
            if (os.contains("win")) {
                System.err.println("bash is required for automated release downloads on Windows.");
                System.err.println("Download kompile-dist-<version>-local-runtime-windows-x86_64[-<backend>].zip and run:");
                System.err.println("  kompile install local-runtime --local <path-to-zip>");
                return 3;
            }
            throw e;
        } finally {
            Files.deleteIfExists(installer);
        }
    }

    static int installLocalArtifact(Path source, Path targetRoot, String backendProfile) throws IOException {
        if (!Files.isRegularFile(source)) {
            throw new IOException("Local artifact not found: " + source);
        }
        String name = source.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".jar") && !name.endsWith(".zip")) {
            throw new IOException("Unsupported local-runtime artifact (expected .jar or .zip): " + source);
        }
        String hostPlatform = RemoteInstallProbe.currentPlatform();
        NativeBinaryVerifier.verifyArchiveNativeEntries(source, hostPlatform);

        int stagedCount;
        String runtimeJarSha256;
        if (name.endsWith(".jar")) {
            StagedRuntimeJar staged = stageLocalRuntimeJarWithDigest(source, targetRoot);
            stagedCount = 1;
            runtimeJarSha256 = staged.sha256();
        } else {
            OverlayExtractResult extracted = extractOverlayZip(source, targetRoot, hostPlatform);
            stagedCount = extracted.stagedCount();
            runtimeJarSha256 = extracted.runtimeJarSha256();
            if (stagedCount == 0) {
                throw new IOException("Archive did not contain lib/kompile-local-runtime.jar: " + source);
            }
        }
        String effectiveBackend = (backendProfile == null || backendProfile.isBlank()
                || "auto".equalsIgnoreCase(backendProfile.trim()))
                ? RemoteInstallProbe.probeLocal(targetRoot).effectiveBackend()
                : backendProfile.trim();
        recordLocalRuntimeMetadata(targetRoot, effectiveBackend, source.getFileName().toString(), stagedCount, runtimeJarSha256);
        return stagedCount;
    }

    private static final int STREAM_COPY_BUFFER_BYTES = 1 << 20;

    private record StagedRuntimeJar(Path path, String sha256) {}

    private record OverlayExtractResult(int stagedCount, String runtimeJarSha256) {}

    static Path stageLocalRuntimeJar(Path sourceJar, Path targetRoot) throws IOException {
        return stageLocalRuntimeJarWithDigest(sourceJar, targetRoot).path();
    }

    private static StagedRuntimeJar stageLocalRuntimeJarWithDigest(Path sourceJar, Path targetRoot) throws IOException {
        validateJar(sourceJar);
        Path libDir = targetRoot.resolve("lib");
        Files.createDirectories(libDir);
        Path targetJar = libDir.resolve("kompile-local-runtime.jar");
        String sha256 = atomicCopyWithSha256(sourceJar, targetJar);
        clearBootInfExtracted(libDir);
        return new StagedRuntimeJar(targetJar, sha256);
    }

    private static OverlayExtractResult extractOverlayZip(Path zipPath, Path targetRoot, String hostPlatform) throws IOException {
        Path libDir = targetRoot.resolve("lib");
        Files.createDirectories(libDir);
        int staged = 0;
        String runtimeJarSha256 = null;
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
                Path dest = resolveOverlayDestination(entryName, libDir);
                if (dest == null) {
                    continue;
                }
                Files.createDirectories(dest.getParent());
                String destName = dest.getFileName().toString().toLowerCase(Locale.ROOT);
                boolean isMainRuntimeJar = "kompile-local-runtime.jar".equals(destName);
                Path tmp = Files.createTempFile(dest.getParent(), dest.getFileName().toString() + ".staging-", ".tmp");
                try {
                    String digest;
                    try (InputStream in = zip.getInputStream(entry)) {
                        digest = copyStream(in, tmp, isMainRuntimeJar);
                    }
                    if (destName.endsWith(".jar")) {
                        validateJar(tmp);
                        NativeBinaryVerifier.verifyArchiveNativeEntries(tmp, hostPlatform);
                    } else if (NativeBinaryVerifier.isNativeSharedLibraryName(destName)) {
                        NativeBinaryVerifier.verifyNativeFile(tmp, hostPlatform);
                    }
                    atomicMove(tmp, dest);
                    if (isMainRuntimeJar && digest != null) {
                        runtimeJarSha256 = digest;
                    }
                    staged++;
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
        }
        if (staged > 0) {
            clearBootInfExtracted(libDir);
        }
        return new OverlayExtractResult(staged, runtimeJarSha256);
    }

    private static Path resolveOverlayDestination(String entryName, Path libDir) throws IOException {
        if (entryName.endsWith("/lib/kompile-local-runtime.jar") || entryName.equals("lib/kompile-local-runtime.jar")) {
            return libDir.resolve("kompile-local-runtime.jar");
        }
        if (entryName.endsWith("/lib/kompile-model-serving.jar") || entryName.equals("lib/kompile-model-serving.jar")) {
            return libDir.resolve("kompile-model-serving.jar");
        }
        if (entryName.endsWith("/lib/kompile-pipeline-serving.jar") || entryName.equals("lib/kompile-pipeline-serving.jar")) {
            return libDir.resolve("kompile-pipeline-serving.jar");
        }
        String backendsRel = null;
        if (entryName.startsWith("lib/backends/")) {
            backendsRel = entryName.substring("lib/backends/".length());
        } else {
            int marker = entryName.indexOf("/lib/backends/");
            if (marker >= 0) {
                backendsRel = entryName.substring(marker + "/lib/backends/".length());
            }
        }
        if (backendsRel != null && !backendsRel.isBlank()) {
            Path backendsRoot = libDir.resolve("backends").normalize();
            Path dest = backendsRoot.resolve(backendsRel).normalize();
            if (!dest.startsWith(backendsRoot)) {
                throw new IOException("Unsafe backend library entry path: " + entryName);
            }
            return dest;
        }
        return null;
    }

    public static void recordLocalRuntimeMetadata(Path targetRoot, String backendProfile,
                                                  String sourceFile, int stagedFiles) {
        recordLocalRuntimeMetadata(targetRoot, backendProfile, sourceFile, stagedFiles, null);
    }

    public static void recordLocalRuntimeMetadata(Path targetRoot, String backendProfile,
                                                  String sourceFile, int stagedFiles,
                                                  String precomputedSha256) {
        try {
            ObjectNode info = MAPPER.createObjectNode();
            info.put("schemaVersion", 1);
            info.put("platform", RemoteInstallProbe.currentPlatform());
            info.put("backendProfile", backendProfile);
            info.put("installedAt", Instant.now().toString());
            if (sourceFile != null && !sourceFile.isBlank()) {
                info.put("sourceFile", sourceFile);
            }
            info.put("stagedFiles", stagedFiles);
            Path jar = targetRoot.resolve("lib").resolve("kompile-local-runtime.jar");
            if (precomputedSha256 != null && !precomputedSha256.isBlank()) {
                info.put("sha256", precomputedSha256);
            } else if (Files.isRegularFile(jar)) {
                info.put("sha256", ArchiveBlobStore.sha256File(jar));
            }
            Path infoPath = targetRoot.resolve(LOCAL_RUNTIME_INFO_FILE);
            Path tmp = Files.createTempFile(targetRoot, ".local-runtime-info-", ".tmp");
            try {
                MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), info);
                atomicMove(tmp, infoPath);
            } finally {
                Files.deleteIfExists(tmp);
            }

            // If a thin cli-harness .dist-info.json exists with backendProfile=none/empty,
            // update its backendProfile so RemoteInstallProbe and peer tools see the active backend.
            Path distInfoPath = targetRoot.resolve(".dist-info.json");
            if (Files.isRegularFile(distInfoPath)) {
                JsonNode parsed = MAPPER.readTree(distInfoPath.toFile());
                if (parsed instanceof ObjectNode distObj) {
                    String existing = distObj.path("backendProfile").asText("");
                    if (existing.isBlank() || "none".equalsIgnoreCase(existing)) {
                        distObj.put("backendProfile", backendProfile);
                        Path distTmp = Files.createTempFile(targetRoot, ".dist-info-", ".tmp");
                        try {
                            MAPPER.writerWithDefaultPrettyPrinter().writeValue(distTmp.toFile(), distObj);
                            atomicMove(distTmp, distInfoPath);
                        } finally {
                            Files.deleteIfExists(distTmp);
                        }
                        refreshManifestChecksum(targetRoot, ".dist-info.json", distInfoPath);
                    }
                }
            }
        } catch (IOException ignored) {
            // Metadata recording is best-effort; staged runtime JARs remain valid.
        }
    }

    private static void refreshManifestChecksum(Path targetRoot, String relativePath, Path file) throws IOException {
        Path manifest = targetRoot.resolve("manifest.sha256");
        if (!Files.isRegularFile(manifest)) {
            return;
        }
        String digest = ArchiveBlobStore.sha256File(file);
        List<String> lines = Files.readAllLines(manifest);
        boolean changed = false;
        List<String> updated = new ArrayList<>(lines.size());
        for (String line : lines) {
            int sep = line.indexOf("  ");
            if (sep > 0 && relativePath.equals(line.substring(sep + 2))) {
                updated.add(digest + "  " + relativePath);
                changed = true;
            } else {
                updated.add(line);
            }
        }
        if (changed) {
            Path tmp = Files.createTempFile(targetRoot, ".manifest-refresh-", ".tmp");
            try {
                Files.write(tmp, updated);
                atomicMove(tmp, manifest);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
    }

    private static void validateJar(Path jarPath) throws IOException {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            if (jar.size() == 0) {
                throw new IOException("JAR archive is empty: " + jarPath);
            }
        }
    }

    private static String atomicCopyWithSha256(Path src, Path dest) throws IOException {
        Path tmp = Files.createTempFile(dest.getParent(), dest.getFileName().toString() + ".staging-", ".jar");
        try {
            String sha256;
            try (InputStream in = Files.newInputStream(src)) {
                sha256 = copyStream(in, tmp, true);
            }
            atomicMove(tmp, dest);
            return sha256;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static String copyStream(InputStream in, Path dest, boolean computeSha256) throws IOException {
        MessageDigest digest = null;
        if (computeSha256) {
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
        }
        byte[] buffer = new byte[STREAM_COPY_BUFFER_BYTES];
        try (OutputStream out = Files.newOutputStream(dest)) {
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    out.write(buffer, 0, read);
                    if (digest != null) {
                        digest.update(buffer, 0, read);
                    }
                }
            }
        }
        return digest == null ? null : HexFormat.of().formatHex(digest.digest());
    }

    private static void atomicMove(Path tmp, Path dest) throws IOException {
        try {
            Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static void clearBootInfExtracted(Path libDir) {
        File extracted = libDir.resolve(".boot-inf-extracted").toFile();
        if (extracted.exists()) {
            FileUtils.deleteQuietly(extracted);
        }
    }

    private static Path findShadedJar(Path targetDir) throws IOException {
        if (!Files.isDirectory(targetDir)) {
            return null;
        }
        try (var stream = Files.list(targetDir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith("-shaded.jar"))
                    .findFirst()
                    .orElse(null);
        }
    }
}
