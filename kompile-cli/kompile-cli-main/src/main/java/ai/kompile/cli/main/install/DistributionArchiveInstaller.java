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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.UpdateChannel;
import ai.kompile.cli.main.UpdateCommand;
import ai.kompile.cli.main.UpdateConfig;
import ai.kompile.cli.main.sync.RemoteInstallProbe;
import ai.kompile.cli.main.util.OSResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.nd4j.common.io.ResumableDownloader;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pure-Java, cross-platform distribution &amp; companion-overlay downloader, validator, and
 * atomic installer backed by DeepLearning4J's {@link ResumableDownloader}.
 *
 * <p>Replaces shelling out to {@code bash install.sh} / {@code curl} from Java CLI commands
 * ({@code kompile update} and {@code kompile install <variant>}). Works identically on Linux,
 * macOS, and Windows with HTTP/1.1 byte-range resume, persistent {@code .partial} caching,
 * exponential backoff, multipart {@code .parts} assembly, SHA-256 verification, symlink and
 * path-traversal rejection, and atomic promotion with rollback.</p>
 */
public final class DistributionArchiveInstaller {

    public static final String WINDOWS_UPDATE_LOG_NAME = ".last-windows-update.log";

    private static final int BUFFER_SIZE = 1024 * 1024;
    private static final int DEFAULT_MAX_ATTEMPTS = 6;
    private static final int DEFAULT_PART_CONCURRENCY = 2;
    private static final int DEFAULT_PARALLEL_CONNECTIONS = 12;
    private static final long DEFAULT_MIN_PARALLEL_BYTES = 8L * 1024L * 1024L;
    private static final int MAX_EXTRACT_WORKERS = 8;
    private static final long PARALLEL_EXTRACT_MIN_BYTES = 4L * 1024L * 1024L;
    private static final int UNIX_SYMLINK_TYPE = 0120000;
    private static final int UNIX_FILE_TYPE_MASK = 0170000;
    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final Pattern SAFE_PART_INDEX = Pattern.compile("^[0-9]+$");

    private static final Set<String> COMPANION_OVERLAY_VARIANTS = Set.of(
            "local-runtime",
            "contextual-intelligence",
            "coding-tools",
            "kourier",
            "crawl-manager",
            "model-staging",
            "pipeline-serving"
    );

    private static final Set<String> PORTABLE_VARIANTS = Set.of(
            "cli-harness",
            "contextual-intelligence",
            "coding-tools",
            "kourier"
    );

    private static final Set<String> STATE_OWNED_ROOTS = Set.of(
            "config", "data", "models", "components", "fact-sheets", "archives", "anserini"
    );

    @FunctionalInterface
    interface WindowsDeferredLauncher {
        void launch(Path scriptPath, Path planPath, Path logPath) throws IOException;
    }

    private final ResumableDownloader downloader;
    private final ResumableDownloader.DownloadPolicy policy;
    private final ObjectMapper objectMapper;
    private final WindowsDeferredLauncher windowsDeferredLauncher;

    public DistributionArchiveInstaller() {
        this(new ResumableDownloader(), defaultPolicy(), JsonUtils.standardMapper(),
                DistributionArchiveInstaller::launchWindowsDeferredPromoter);
    }

    public DistributionArchiveInstaller(ResumableDownloader downloader,
                                        ResumableDownloader.DownloadPolicy policy,
                                        ObjectMapper objectMapper) {
        this(downloader, policy, objectMapper, DistributionArchiveInstaller::launchWindowsDeferredPromoter);
    }

    DistributionArchiveInstaller(ResumableDownloader downloader,
                                 ResumableDownloader.DownloadPolicy policy,
                                 ObjectMapper objectMapper,
                                 WindowsDeferredLauncher windowsDeferredLauncher) {
        this.downloader = Objects.requireNonNull(downloader, "downloader");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.windowsDeferredLauncher = Objects.requireNonNull(windowsDeferredLauncher, "windowsDeferredLauncher");
    }

    public static boolean isWindowsDeferredUpdateTarget(String platform) {
        if (platform == null) {
            return false;
        }
        return platform.startsWith("windows-")
                || ("any".equals(platform) && "windows".equalsIgnoreCase(OSResolver.os()));
    }

    public static ResumableDownloader.DownloadPolicy defaultPolicy() {
        return ResumableDownloader.DownloadPolicy.builder()
                .maxAttempts(DEFAULT_MAX_ATTEMPTS)
                .connectTimeout(Duration.ofSeconds(30))
                .readIdleTimeout(Duration.ofMinutes(2))
                .attemptTimeout(Duration.ZERO)
                .initialBackoff(Duration.ofSeconds(2))
                .maxBackoff(Duration.ofSeconds(30))
                .maxRetryAfter(Duration.ofMinutes(2))
                .progressInterval(Duration.ofMillis(750))
                .maxRedirects(10)
                .parallelConnections(DEFAULT_PARALLEL_CONNECTIONS)
                .minParallelBytes(DEFAULT_MIN_PARALLEL_BYTES)
                .build();
    }

    public static boolean isCompanionOverlay(String variant) {
        return variant != null && COMPANION_OVERLAY_VARIANTS.contains(variant.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Request describing a single distribution or companion-overlay installation/update.
     */
    public record InstallRequest(
            Path installRoot,
            String version,
            String variant,
            String platform,
            String backendProfile,
            String distributionClassifier,
            String archiveName,
            URI archiveUri,
            URI checksumUri,
            boolean updateMode,
            boolean overlayMode,
            boolean force,
            boolean verbose,
            int faultAfterFiles
    ) {
        public InstallRequest {
            Objects.requireNonNull(installRoot, "installRoot");
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(variant, "variant");
            Objects.requireNonNull(platform, "platform");
            Objects.requireNonNull(distributionClassifier, "distributionClassifier");
            Objects.requireNonNull(archiveName, "archiveName");
            Objects.requireNonNull(archiveUri, "archiveUri");
        }
    }

    /**
     * Downloads, verifies, extracts, validates, and promotes a distribution or companion overlay
     * archive into {@code request.installRoot()}.
     */
    public void install(InstallRequest request, PrintWriter out, PrintWriter err)
            throws IOException, InterruptedException {
        Path installRoot = request.installRoot().toAbsolutePath().normalize();
        String expectedBackend = normalizeBackend(request.backendProfile());

        if (request.updateMode()) {
            validateSchemeForUpdate(request.archiveUri(), "archive");
            if (request.checksumUri() != null) {
                validateSchemeForUpdate(request.checksumUri(), "checksum");
            }
            if (!request.archiveName().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                throw new IOException("Managed updates require a ZIP archive so link-free extraction can be validated safely");
            }
            if (Files.isSymbolicLink(installRoot)) {
                throw new IOException("Update install root must not be a symbolic link: " + installRoot);
            }
        }

        Files.createDirectories(installRoot);
        Path downloadCacheDir = installRoot.resolve(".download-cache");
        Files.createDirectories(downloadCacheDir);

        Path lockDir = request.updateMode() ? acquireUpdateLock(installRoot) : null;
        Path workDir = null;
        boolean handedOffToDeferredPromoter = false;
        try {
            out.println("==> Downloading " + request.archiveName());
            String expectedSha256 = resolveExpectedChecksum(request, downloadCacheDir, out);
            if (request.updateMode() && expectedSha256 == null) {
                throw new IOException("A checksum is required for updates but was not found: " + request.checksumUri());
            }

            Path archiveFile = downloadArchive(request, downloadCacheDir, expectedSha256, out);

            out.println("==> Staging and validating " + request.archiveName());
            workDir = createSiblingWorkDir(installRoot, request.updateMode() ? ".update." : ".install.");
            Path stageDir = workDir.resolve("stage");
            Files.createDirectories(stageDir);

            ExtractionResult extraction = extractAndValidateZip(archiveFile, stageDir);
            String topDir = extraction.topDir();
            Path stagedRoot = stageDir.resolve(topDir);
            if (!Files.isDirectory(stagedRoot, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Archive top-level directory is missing: " + topDir);
            }

            if (request.updateMode()) {
                validateStagedDistribution(stagedRoot, request, expectedBackend, extraction.relPathSha256());
                if (isWindowsDeferredUpdateTarget(request.platform()) && request.faultAfterFiles() <= 0) {
                    out.println("==> Preparing post-exit Windows update promotion into " + installRoot);
                    stageAndLaunchWindowsDeferredUpdate(
                            stagedRoot, installRoot, workDir, lockDir, archiveFile, downloadCacheDir,
                            request.force(), out);
                    handedOffToDeferredPromoter = true;
                } else {
                    out.println("==> Promoting update payload into " + installRoot);
                    promoteManagedUpdate(stagedRoot, installRoot, workDir, request.force(), request.faultAfterFiles());
                    setExecutablePermissions(installRoot, readManifestPaths(stagedRoot.resolve("manifest.sha256"), true));
                    clearBootInfExtracted(installRoot);
                    out.println("==> Update complete (" + request.distributionClassifier() + " " + request.version() + ")");
                }
            } else if (request.overlayMode() || isCompanionOverlay(request.variant())) {
                out.println("==> Overlaying " + request.variant() + " into " + installRoot);
                promoteCompanionOverlay(stagedRoot, installRoot, request.variant(), workDir);
                clearBootInfExtracted(installRoot);
                out.println("==> Overlay install complete (" + request.variant() + " " + request.version() + ")");
            } else {
                out.println("==> Installing " + request.variant() + " into " + installRoot);
                promoteFreshDistribution(stagedRoot, installRoot, workDir);
                clearBootInfExtracted(installRoot);
                out.println("==> Installation complete (" + request.variant() + " " + request.version() + ")");
            }

            if (request.faultAfterFiles() <= 0) {
                verifyAndEnsureAgyToolPermissions(
                        ai.kompile.cli.common.agent.acp.AgyAccountPolicy.geminiDir(System.getenv()),
                        ai.kompile.cli.common.KompileHome.homeDirectory().toPath().resolve("guards").resolve("agy-native-tools"),
                        installRoot,
                        true,
                        out);
            }

            if (!handedOffToDeferredPromoter) {
                // Clean up cached archive after successful install; keep .partial on failure so retries resume.
                Files.deleteIfExists(archiveFile);
                Files.deleteIfExists(sibling(archiveFile, ".partial.metadata"));
                cleanupEmptyDirQuietly(downloadCacheDir);
            }
        } finally {
            if (!handedOffToDeferredPromoter) {
                deleteTreeQuietly(workDir);
                if (lockDir != null) {
                    deleteTreeQuietly(lockDir);
                }
            }
        }
    }

    static ai.kompile.cli.common.agent.acp.AgyToolPermissions.VerificationReport verifyAndEnsureAgyToolPermissions(
            Path geminiDir, Path guardWorkspace, Path installRoot, boolean refreshGuardWorkspace, PrintWriter out) {
        ai.kompile.cli.common.agent.acp.AgyToolPermissions.VerificationReport report =
                ai.kompile.cli.common.agent.acp.AgyToolPermissions.ensureAndVerifyForInstallOrUpdate(
                        geminiDir, guardWorkspace, installRoot, refreshGuardWorkspace);
        if (!report.agyPresent() || out == null) {
            return report;
        }
        if (report.ok()) {
            out.println("==> Verified Antigravity (agy) Kompile tool permissions: " + report.summary());
        } else {
            out.println("==> Warning: Antigravity (agy) Kompile tool permissions need attention: " + report.summary());
            for (String remediation : report.remediations()) {
                out.println("    -> " + remediation);
            }
        }
        return report;
    }

    /**
     * Convenience entry point for {@code kompile install <variant>} commands: resolves the
     * compatible release archive from GitHub Releases or a custom base URL, downloads it with
     * DL4J's {@link ResumableDownloader}, and installs it directly into {@code targetRoot}.
     */
    public int installFromRelease(
            String variant,
            Path targetRoot,
            String requestedVersion,
            String requestedBackend,
            String baseUrl,
            boolean force,
            boolean verbose,
            PrintWriter out,
            PrintWriter err) throws IOException, InterruptedException {
        Path normRoot = targetRoot.toAbsolutePath().normalize();
        String hostPlatform = OSResolver.javacppPlatform();
        boolean overlay = isCompanionOverlay(variant);
        String effectiveBackend = resolveBackendForInstall(variant, requestedBackend, normRoot);

        Map<String, String> env = System.getenv();
        UpdateCommand.DefaultReleaseResolver resolver = new UpdateCommand.DefaultReleaseResolver(
                new UpdateCommand.JdkTransport(env), objectMapper);
        boolean includePrerelease = UpdateConfig.load(
                UpdateConfig.defaultConfigPath(), objectMapper).channel()
                == UpdateChannel.PRERELEASE;

        List<CandidateTarget> candidates = buildCandidateTargets(normRoot, variant, hostPlatform, effectiveBackend);
        CandidateTarget matchedTarget = null;
        UpdateCommand.ReleaseArtifact artifact = null;
        Exception lastError = null;

        for (CandidateTarget candidate : candidates) {
            try {
                UpdateCommand.InstalledDistribution probeTarget = new UpdateCommand.InstalledDistribution(
                        normRoot, "0.0.0", variant, candidate.platform(),
                        candidate.backend(), candidate.classifier());
                artifact = resolver.resolve(probeTarget, requestedVersion, baseUrl, includePrerelease);
                matchedTarget = candidate;
                break;
            } catch (Exception e) {
                lastError = e;
                if (verbose) {
                    err.println("  Candidate " + candidate.classifier() + " unavailable: " + e.getMessage());
                }
            }
        }

        if (artifact == null || matchedTarget == null) {
            String msg = lastError != null ? lastError.getMessage() : "no compatible release archive found";
            err.println("Could not resolve a compatible release archive for " + variant + ": " + msg);
            return 1;
        }

        out.println("Resolved " + variant + " " + artifact.version()
                + " (" + matchedTarget.classifier() + ") from " + artifact.archiveUri());
        InstallRequest request = new InstallRequest(
                normRoot,
                artifact.version(),
                variant,
                matchedTarget.platform(),
                matchedTarget.backend(),
                matchedTarget.classifier(),
                artifact.archiveName(),
                artifact.archiveUri(),
                artifact.checksumUri(),
                false,
                overlay,
                force,
                verbose,
                0
        );
        install(request, out, err);
        return 0;
    }

    /**
     * Installs from an already-local archive file (e.g. {@code kompile install distribution --local <zip>})
     * without invoking bash or curl.
     */
    public int installFromLocalArchive(
            String variant,
            Path archivePath,
            Path targetRoot,
            String requestedVersion,
            String requestedBackend,
            boolean force,
            boolean verbose,
            PrintWriter out,
            PrintWriter err) throws IOException, InterruptedException {
        Path absArchive = archivePath.toAbsolutePath().normalize();
        if (!Files.isRegularFile(absArchive)) {
            err.println("Local archive not found: " + absArchive);
            return 1;
        }
        String fileName = absArchive.getFileName().toString();
        if (!fileName.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            err.println("Unsupported local archive format (expected .zip): " + absArchive);
            return 2;
        }
        Path sidecar = absArchive.resolveSibling(fileName + ".sha256");
        URI checksumUri = Files.isRegularFile(sidecar) ? sidecar.toUri() : null;
        String hostPlatform = OSResolver.javacppPlatform();
        String effectiveBackend = normalizeBackend(requestedBackend);
        String classifier = buildClassifier(variant, hostPlatform, effectiveBackend);
        String effectiveVersion = (requestedVersion != null && !requestedVersion.isBlank())
                ? requestedVersion.trim() : "0.0.0-local";
        InstallRequest request = new InstallRequest(
                targetRoot.toAbsolutePath().normalize(),
                effectiveVersion,
                variant,
                hostPlatform,
                effectiveBackend,
                classifier,
                fileName,
                absArchive.toUri(),
                checksumUri,
                false,
                isCompanionOverlay(variant),
                force,
                verbose,
                0
        );
        install(request, out, err);
        return 0;
    }

    // ── Candidate target resolution ──────────────────────────────────────────

    record CandidateTarget(String platform, String backend, String classifier) {
    }

    private static String resolveBackendForInstall(String variant, String requestedBackend, Path targetRoot) {
        if (requestedBackend != null && !requestedBackend.isBlank()
                && !"auto".equalsIgnoreCase(requestedBackend.trim())) {
            return requestedBackend.trim();
        }
        if ("local-runtime".equals(variant) || "pipeline-serving".equals(variant) || "model-staging".equals(variant)) {
            RemoteInstallProbe probe = RemoteInstallProbe.probeLocal(targetRoot);
            if (probe.hasInstalledBackend()) {
                return probe.installedBackend();
            }
            if ("local-runtime".equals(variant) || "pipeline-serving".equals(variant)) {
                return probe.effectiveBackend();
            }
            return "none";
        }
        return "none";
    }

    static List<CandidateTarget> buildCandidateTargets(
            Path targetRoot, String variant, String hostPlatform, String effectiveBackend) {
        List<CandidateTarget> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        if (PORTABLE_VARIANTS.contains(variant) && ("none".equals(effectiveBackend) || effectiveBackend.isBlank())) {
            addCandidate(out, seen, "any", "none", variant + "-any");
            addCandidate(out, seen, hostPlatform, "none", variant + "-" + hostPlatform);
            return out;
        }

        if ("local-runtime".equals(variant) || "pipeline-serving".equals(variant) || "model-staging".equals(variant)) {
            List<String> backends = new ArrayList<>();
            if (effectiveBackend != null && !effectiveBackend.isBlank() && !"none".equals(effectiveBackend)) {
                String normalized = effectiveBackend.trim();
                // Prefer -compile classifier first where published (standing convention).
                if (!normalized.endsWith("-compile") && !"vulkan".equals(normalized)) {
                    backends.add(normalized + "-compile");
                }
                backends.add(normalized);
                if (normalized.endsWith("-compile")) {
                    backends.add(normalized.substring(0, normalized.length() - "-compile".length()));
                }
            }
            // Fall back to default/unqualified platform archive for model-staging and pipeline-serving
            // when a backend-suffixed archive (e.g. windows-x86_64-vulkan or -cpu) is not published.
            if ("model-staging".equals(variant) || "pipeline-serving".equals(variant)) {
                backends.add("none");
            }
            for (String b : backends) {
                addCandidate(out, seen, hostPlatform, b, buildClassifier(variant, hostPlatform, b));
            }
            if (out.isEmpty()) {
                addCandidate(out, seen, hostPlatform, "none", variant + "-" + hostPlatform);
            }
            return out;
        }

        String b = normalizeBackend(effectiveBackend);
        addCandidate(out, seen, hostPlatform, b, buildClassifier(variant, hostPlatform, b));
        return out;
    }

    private static void addCandidate(List<CandidateTarget> out, Set<String> seen,
                                     String platform, String backend, String classifier) {
        if (seen.add(classifier)) {
            out.add(new CandidateTarget(platform, backend, classifier));
        }
    }

    private static String buildClassifier(String variant, String platform, String backend) {
        if (backend == null || backend.isBlank() || "none".equals(backend)) {
            return variant + "-" + platform;
        }
        return variant + "-" + platform + "-" + backend;
    }

    // ── Download via DL4J ResumableDownloader ────────────────────────────────

    private String resolveExpectedChecksum(InstallRequest request, Path downloadCacheDir, PrintWriter out)
            throws IOException {
        URI checksumUri = request.checksumUri();
        if (checksumUri == null) {
            return null;
        }
        String text;
        if (isFileUri(checksumUri)) {
            Path local = Path.of(checksumUri);
            if (!Files.isRegularFile(local)) {
                return null;
            }
            text = Files.readString(local, StandardCharsets.UTF_8);
        } else {
            Path checksumDest = downloadCacheDir.resolve(request.archiveName() + ".sha256");
            Files.deleteIfExists(checksumDest);
            try {
                ResumableDownloader.DownloadRequest req = ResumableDownloader.DownloadRequest
                        .builder(checksumUri, checksumDest)
                        .maxBytes(64 * 1024)
                        .header("User-Agent", "kompile-cli")
                        .build();
                downloader.download(req, policy.toBuilder().computeSha256(false).build(),
                        event -> { }, new ResumableDownloader.CancellationHandle());
                text = Files.readString(checksumDest, StandardCharsets.UTF_8);
                Files.deleteIfExists(checksumDest);
            } catch (ResumableDownloader.HttpStatusException status) {
                if (status.getStatusCode() == 404 && !request.updateMode()) {
                    return null;
                }
                throw status;
            } catch (IOException e) {
                if (!request.updateMode()) {
                    return null;
                }
                throw e;
            }
        }
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String firstToken = trimmed.split("\\s+")[0];
        if (!SHA256_HEX.matcher(firstToken).matches()) {
            throw new IOException("Invalid checksum sidecar: " + checksumUri);
        }
        return firstToken.toLowerCase(Locale.ROOT);
    }

    private Path downloadArchive(InstallRequest request, Path downloadCacheDir,
                                 String expectedSha256, PrintWriter out)
            throws IOException, InterruptedException {
        URI archiveUri = request.archiveUri();
        Path archiveDest = downloadCacheDir.resolve(request.archiveName());

        if (isFileUri(archiveUri)) {
            Path localArchive = Path.of(archiveUri);
            Path localParts = Path.of(URI.create(archiveUri + ".parts"));
            if (!Files.isRegularFile(localArchive) && Files.isRegularFile(localParts)) {
                return assembleParts(request, localParts.toUri(), downloadCacheDir, expectedSha256, out);
            }
            if (!Files.isRegularFile(localArchive)) {
                throw new IOException("Archive file not found: " + localArchive);
            }
            if (expectedSha256 != null) {
                String actual = sha256File(localArchive);
                if (!expectedSha256.equals(actual)) {
                    throw new IOException("Checksum mismatch for " + request.archiveName()
                            + "! Expected " + expectedSha256 + ", got " + actual);
                }
            }
            Files.copy(localArchive, archiveDest, StandardCopyOption.REPLACE_EXISTING);
            return archiveDest;
        }

        // Reuse an already-downloaded verified archive if present in the cache dir.
        if (Files.isRegularFile(archiveDest)) {
            if (expectedSha256 != null && expectedSha256.equals(sha256File(archiveDest))) {
                out.println("  Using verified cached archive: " + archiveDest.getFileName());
                return archiveDest;
            }
            Files.deleteIfExists(archiveDest);
        }

        // Try single-file resumable download via DL4J ResumableDownloader; on 404 fall back to .parts manifest.
        try {
            ResumableDownloader.DownloadRequest.Builder reqBuilder = ResumableDownloader.DownloadRequest
                    .builder(archiveUri, archiveDest)
                    .header("User-Agent", "kompile-cli");
            if (expectedSha256 != null) {
                reqBuilder.expectedSha256(expectedSha256);
            }
            ResumableDownloader.DownloadPolicy archivePolicy = expectedSha256 != null
                    ? policy
                    : policy.toBuilder().computeSha256(false).build();
            ResumableDownloader.DownloadResult result = downloader.download(
                    reqBuilder.build(),
                    archivePolicy,
                    createProgressListener(request.archiveName(), out, request.verbose()),
                    new ResumableDownloader.CancellationHandle());
            out.println("  Verified " + request.archiveName()
                    + " (" + formatBytes(result.getBytes()) + ", attempts=" + result.getAttempts()
                    + (result.isResumed() ? ", resumed" : "") + ")");
            return result.getPath();
        } catch (ResumableDownloader.HttpStatusException status) {
            if (status.getStatusCode() == 404) {
                URI partsUri = URI.create(archiveUri + ".parts");
                return assembleParts(request, partsUri, downloadCacheDir, expectedSha256, out);
            }
            throw status;
        }
    }

    private record PartSpec(String sha256, String name) {
    }

    private Path assembleParts(InstallRequest request, URI partsUri, Path downloadCacheDir,
                               String expectedArchiveSha256, PrintWriter out)
            throws IOException, InterruptedException {
        Path partsManifestPath = downloadCacheDir.resolve(request.archiveName() + ".parts");
        if (isFileUri(partsUri)) {
            Path localParts = Path.of(partsUri);
            if (!Files.isRegularFile(localParts)) {
                throw new IOException("Missing parts manifest: " + localParts);
            }
            Files.copy(localParts, partsManifestPath, StandardCopyOption.REPLACE_EXISTING);
        } else {
            Files.deleteIfExists(partsManifestPath);
            ResumableDownloader.DownloadRequest manifestReq = ResumableDownloader.DownloadRequest
                    .builder(partsUri, partsManifestPath)
                    .maxBytes(1024 * 1024)
                    .header("User-Agent", "kompile-cli")
                    .build();
            downloader.download(manifestReq, policy.toBuilder().computeSha256(false).build(),
                    event -> { }, new ResumableDownloader.CancellationHandle());
        }

        List<PartSpec> parts = parsePartsManifest(partsManifestPath, request.archiveName(), partsUri);
        if (parts.isEmpty()) {
            throw new IOException("No parts listed in " + partsUri);
        }

        String archiveUriStr = request.archiveUri().toString();
        int lastSlash = archiveUriStr.lastIndexOf('/');
        String basePartUri = lastSlash >= 0 ? archiveUriStr.substring(0, lastSlash + 1) : archiveUriStr;

        out.println("  Downloading " + parts.size() + " archive part(s) with resumable DL4J downloader...");
        List<Path> partPaths = new ArrayList<>(parts.size());
        for (PartSpec part : parts) {
            partPaths.add(downloadCacheDir.resolve(part.name()));
        }

        if (isFileUri(partsUri) || parts.size() == 1) {
            for (int i = 0; i < parts.size(); i++) {
                downloadSinglePart(parts.get(i), URI.create(basePartUri + parts.get(i).name()),
                        partPaths.get(i), policy, out, request.verbose());
            }
        } else {
            int concurrency = Math.min(DEFAULT_PART_CONCURRENCY, parts.size());
            int perPartConnections = policy.getParallelConnections() <= 1
                    ? 1
                    : Math.max(6, (policy.getParallelConnections() + concurrency - 1) / concurrency);
            ResumableDownloader.DownloadPolicy partPolicy = policy.toBuilder()
                    .parallelConnections(perPartConnections)
                    .build();
            ExecutorService pool = Executors.newFixedThreadPool(concurrency);
            try {
                List<Future<?>> futures = new ArrayList<>(parts.size());
                for (int i = 0; i < parts.size(); i++) {
                    final PartSpec part = parts.get(i);
                    final URI partUri = URI.create(basePartUri + part.name());
                    final Path partPath = partPaths.get(i);
                    futures.add(pool.submit(() -> {
                        downloadSinglePart(part, partUri, partPath, partPolicy, out, request.verbose());
                        return null;
                    }));
                }
                for (Future<?> f : futures) {
                    try {
                        f.get();
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause();
                        if (cause instanceof IOException io) throw io;
                        if (cause instanceof RuntimeException re) throw re;
                        throw new IOException("Part download failed", cause);
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        Path assembled = downloadCacheDir.resolve(request.archiveName());
        MessageDigest digest = sha256Digest();
        byte[] buf = new byte[BUFFER_SIZE];
        try (OutputStream outStream = Files.newOutputStream(
                assembled, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            for (Path partPath : partPaths) {
                try (InputStream in = Files.newInputStream(partPath)) {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (n > 0) {
                            digest.update(buf, 0, n);
                            outStream.write(buf, 0, n);
                        }
                    }
                }
            }
        }
        String actualSha = HexFormat.of().formatHex(digest.digest());
        if (expectedArchiveSha256 != null && !expectedArchiveSha256.equals(actualSha)) {
            Files.deleteIfExists(assembled);
            throw new IOException("Checksum mismatch after assembling " + request.archiveName()
                    + "! Expected " + expectedArchiveSha256 + ", got " + actualSha);
        }

        // Remove individual part files once assembled & verified.
        for (Path partPath : partPaths) {
            Files.deleteIfExists(partPath);
            Files.deleteIfExists(sibling(partPath, ".partial.metadata"));
        }
        Files.deleteIfExists(partsManifestPath);
        return assembled;
    }

    private void downloadSinglePart(PartSpec part, URI partUri, Path partDest,
                                    ResumableDownloader.DownloadPolicy partPolicy,
                                    PrintWriter out, boolean verbose)
            throws IOException {
        if (Files.isRegularFile(partDest)) {
            if (part.sha256().equals(sha256File(partDest))) {
                return;
            }
            Files.deleteIfExists(partDest);
        }
        if (isFileUri(partUri)) {
            Path localPart = Path.of(partUri);
            if (!Files.isRegularFile(localPart)) {
                throw new IOException("Missing part file: " + localPart);
            }
            String actual = sha256File(localPart);
            if (!part.sha256().equals(actual)) {
                throw new IOException("Checksum mismatch for " + part.name()
                        + "! Expected " + part.sha256() + ", got " + actual);
            }
            Files.copy(localPart, partDest, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        ResumableDownloader.DownloadRequest partReq = ResumableDownloader.DownloadRequest
                .builder(partUri, partDest)
                .expectedSha256(part.sha256())
                .header("User-Agent", "kompile-cli")
                .build();
        ResumableDownloader.DownloadResult res = downloader.download(
                partReq,
                partPolicy,
                createProgressListener(part.name(), out, verbose),
                new ResumableDownloader.CancellationHandle());
        out.println("  Verified part " + part.name() + " (" + formatBytes(res.getBytes()) + ")");
    }

    private static List<PartSpec> parsePartsManifest(Path manifestFile, String archiveName, URI partsUri)
            throws IOException {
        List<PartSpec> parts = new ArrayList<>();
        String expectedPrefix = archiveName + ".part-";
        for (String rawLine : Files.readAllLines(manifestFile, StandardCharsets.UTF_8)) {
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            String[] tokens = line.split("\\s+", 2);
            if (tokens.length != 2) {
                throw new IOException("Invalid entry in " + partsUri + ": " + line);
            }
            String sha = tokens[0].toLowerCase(Locale.ROOT);
            String name = tokens[1].startsWith("*") ? tokens[1].substring(1) : tokens[1];
            if (!SHA256_HEX.matcher(sha).matches()
                    || !name.startsWith(expectedPrefix)
                    || !SAFE_PART_INDEX.matcher(name.substring(expectedPrefix.length())).matches()) {
                throw new IOException("Invalid entry in " + partsUri + ": " + line);
            }
            parts.add(new PartSpec(sha, name));
        }
        return parts;
    }

    private static ResumableDownloader.ProgressListener createProgressListener(
            String label, PrintWriter out, boolean verbose) {
        AtomicLong lastPrintMs = new AtomicLong(0);
        return event -> {
            switch (event.getType()) {
                case RESUME -> out.println("  Resuming " + label + " from " + formatBytes(event.getBytesDownloaded())
                        + (event.getTotalBytes() > 0 ? " / " + formatBytes(event.getTotalBytes()) : ""));
                case RETRY -> out.println("  Download interrupted for " + label + " (" + event.getMessage()
                        + "); retrying in " + (event.getDelayMillis() / 1000.0) + "s (attempt "
                        + (event.getAttempt() + 1) + ", saved " + formatBytes(event.getBytesDownloaded()) + ")");
                case PROGRESS -> {
                    long now = System.currentTimeMillis();
                    long minInterval = verbose ? 1_000L : 3_000L;
                    long prev = lastPrintMs.get();
                    if (now - prev >= minInterval && lastPrintMs.compareAndSet(prev, now)) {
                        String pct = event.getTotalBytes() > 0
                                ? String.format(Locale.ROOT, " (%.1f%%)", (event.getBytesDownloaded() * 100.0) / event.getTotalBytes())
                                : "";
                        String rate = event.getBytesPerSecond() > 0
                                ? " @ " + formatBytes((long) event.getBytesPerSecond()) + "/s"
                                : "";
                        out.println("  " + label + ": " + formatBytes(event.getBytesDownloaded())
                                + (event.getTotalBytes() > 0 ? " / " + formatBytes(event.getTotalBytes()) : "")
                                + pct + rate);
                    }
                }
                case VERIFY -> {
                    if (verbose && event.getBytesDownloaded() == 0) {
                        out.println("  Verifying SHA-256 for " + label + "...");
                    }
                }
                default -> { }
            }
        };
    }

    // ── ZIP validation & extraction (commons-compress for POSIX symlink check) ──

    private record ExtractionResult(String topDir, Map<String, String> relPathSha256) {
    }

    private record ExtractedEntrySpec(String rawName, String relInsideTop, Path target, long uncompressedSize) {
    }

    private static ExtractionResult extractAndValidateZip(Path archiveFile, Path stageDir) throws IOException {
        String topDir = null;
        List<ExtractedEntrySpec> fileEntries = new ArrayList<>();
        long totalUncompressed = 0L;

        // Pass 1: validate every entry name, traversal, symlink, and top-level directory before
        // extracting any file bytes, and pre-create all required parent directories.
        try (ZipFile zip = ZipFile.builder().setPath(archiveFile).get()) {
            Enumeration<ZipArchiveEntry> entries = zip.getEntries();
            while (entries.hasMoreElements()) {
                ZipArchiveEntry entry = entries.nextElement();
                String rawName = entry.getName();
                if (rawName == null || rawName.isEmpty()) {
                    continue;
                }
                // Reject Windows backslashes, absolute paths, drive prefixes, and traversal segments.
                if (rawName.indexOf('\\') >= 0) {
                    throw new IOException("Unsafe archive path: " + rawName);
                }
                boolean isDir = entry.isDirectory();
                String normalized = rawName.endsWith("/") ? rawName.substring(0, rawName.length() - 1) : rawName;
                if (normalized.isEmpty()) {
                    continue;
                }
                if (!isSafeRelativePath(normalized)) {
                    throw new IOException("Unsafe archive path: " + rawName);
                }
                if (isZipSymlink(entry)) {
                    throw new IOException("Archive contains symbolic link entry (rejected): " + rawName);
                }

                int slash = normalized.indexOf('/');
                String entryTop = slash >= 0 ? normalized.substring(0, slash) : normalized;
                if (topDir == null) {
                    topDir = entryTop;
                } else if (!topDir.equals(entryTop)) {
                    throw new IOException("Archive has multiple top-level directories: " + topDir + " and " + entryTop);
                }

                String relInsideTop = slash >= 0 ? normalized.substring(slash + 1) : "";
                if (slash >= 0 && isReservedUpdatePath(relInsideTop)) {
                    throw new IOException("Archive uses an updater-reserved path: " + relInsideTop);
                }

                Path target = stageDir.resolve(normalized).normalize();
                if (!target.startsWith(stageDir)) {
                    throw new IOException("Archive entry escapes staging directory: " + rawName);
                }
                if (isDir) {
                    Files.createDirectories(target);
                } else {
                    if (target.getParent() != null) {
                        Files.createDirectories(target.getParent());
                    }
                    long size = Math.max(0L, entry.getSize());
                    totalUncompressed += size;
                    fileEntries.add(new ExtractedEntrySpec(rawName, relInsideTop, target, size));
                }
            }

            if (topDir == null) {
                throw new IOException("Archive is empty: " + archiveFile.getFileName());
            }

            // Pass 2: extract file entries and compute SHA-256 inline so manifest verification
            // does not need to re-read multi-GB extracted payloads back from disk.
            Map<String, String> relPathSha256 = new ConcurrentHashMap<>();
            if (fileEntries.size() <= 1 || totalUncompressed < PARALLEL_EXTRACT_MIN_BYTES) {
                byte[] copyBuf = new byte[BUFFER_SIZE];
                for (ExtractedEntrySpec spec : fileEntries) {
                    ZipArchiveEntry entry = zip.getEntry(spec.rawName());
                    if (entry == null) {
                        throw new IOException("Archive entry missing during extraction: " + spec.rawName());
                    }
                    String digest = extractSingleEntryAndHash(zip, entry, spec.target(), copyBuf);
                    if (!spec.relInsideTop().isEmpty()) {
                        relPathSha256.put(spec.relInsideTop(), digest);
                    }
                }
                return new ExtractionResult(topDir, relPathSha256);
            }
        }

        // Parallel extraction for large multi-file archives: sort largest entries first (LPT
        // scheduling) and give each worker its own read-only ZipFile handle to avoid channel
        // lock contention while inflating and hashing concurrently across CPU cores.
        fileEntries.sort(Comparator.comparingLong(ExtractedEntrySpec::uncompressedSize).reversed());
        int workers = Math.min(
                Math.min(MAX_EXTRACT_WORKERS, Math.max(2, Runtime.getRuntime().availableProcessors())),
                fileEntries.size());
        Map<String, String> relPathSha256 = new ConcurrentHashMap<>();
        java.util.concurrent.atomic.AtomicInteger nextIdx = new java.util.concurrent.atomic.AtomicInteger(0);
        ExecutorService pool = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "kompile-zip-extract");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>(workers);
            for (int w = 0; w < workers; w++) {
                futures.add(pool.submit(() -> {
                    byte[] copyBuf = new byte[BUFFER_SIZE];
                    try (ZipFile workerZip = ZipFile.builder().setPath(archiveFile).get()) {
                        while (true) {
                            int i = nextIdx.getAndIncrement();
                            if (i >= fileEntries.size()) {
                                break;
                            }
                            ExtractedEntrySpec spec = fileEntries.get(i);
                            ZipArchiveEntry entry = workerZip.getEntry(spec.rawName());
                            if (entry == null) {
                                throw new IOException("Archive entry missing during extraction: " + spec.rawName());
                            }
                            String digest = extractSingleEntryAndHash(workerZip, entry, spec.target(), copyBuf);
                            if (!spec.relInsideTop().isEmpty()) {
                                relPathSha256.put(spec.relInsideTop(), digest);
                            }
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted during archive extraction", interrupted);
                } catch (ExecutionException exec) {
                    Throwable cause = exec.getCause();
                    if (cause instanceof IOException io) throw io;
                    if (cause instanceof RuntimeException re) throw re;
                    throw new IOException("Archive extraction failed", cause);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return new ExtractionResult(topDir, relPathSha256);
    }

    private static String extractSingleEntryAndHash(ZipFile zip, ZipArchiveEntry entry,
                                                    Path target, byte[] copyBuf) throws IOException {
        MessageDigest digest = sha256Digest();
        try (InputStream in = zip.getInputStream(entry);
             OutputStream outStream = Files.newOutputStream(target,
                     StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                     StandardOpenOption.WRITE)) {
            int n;
            while ((n = in.read(copyBuf)) >= 0) {
                if (n > 0) {
                    digest.update(copyBuf, 0, n);
                    outStream.write(copyBuf, 0, n);
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static boolean isZipSymlink(ZipArchiveEntry entry) {
        if (entry.isUnixSymlink()) {
            return true;
        }
        int unixMode = entry.getUnixMode();
        return unixMode != 0 && (unixMode & UNIX_FILE_TYPE_MASK) == UNIX_SYMLINK_TYPE;
    }

    // ── Staged distribution & manifest validation ────────────────────────────

    private void validateStagedDistribution(Path stagedRoot, InstallRequest request, String expectedBackend,
                                            Map<String, String> precomputedDigests)
            throws IOException {
        Path metadataPath = stagedRoot.resolve(".dist-info.json");
        if (!Files.isRegularFile(metadataPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Archive is missing .dist-info.json");
        }
        JsonNode meta = readJsonStrippingBom(metadataPath, objectMapper);
        String actualVersion = meta.path("version").asText("");
        String actualVariant = meta.path("variant").asText("");
        String actualPlatform = meta.path("platform").asText("");
        String actualBackend = normalizeBackend(meta.path("backendProfile").asText("none"));
        String actualClassifier = meta.path("distributionClassifier").asText("");

        if (!request.version().equals(actualVersion)) {
            throw new IOException("Archive version mismatch: expected " + request.version() + ", got " + actualVersion);
        }
        if (!request.variant().equals(actualVariant)) {
            throw new IOException("Archive variant mismatch: expected " + request.variant() + ", got " + actualVariant);
        }
        if (!request.platform().equals(actualPlatform)) {
            boolean portableOk = PORTABLE_VARIANTS.contains(request.variant())
                    && ("any".equals(actualPlatform) || "noarch".equals(actualPlatform));
            if (!portableOk) {
                throw new IOException("Archive platform mismatch: expected " + request.platform() + ", got " + actualPlatform);
            }
        }
        if (!expectedBackend.equals(actualBackend)) {
            throw new IOException("Archive backend mismatch: expected " + expectedBackend + ", got " + actualBackend);
        }
        if (!request.distributionClassifier().equals(actualClassifier)) {
            throw new IOException("Archive classifier mismatch: expected "
                    + request.distributionClassifier() + ", got " + actualClassifier);
        }

        verifyManifest(stagedRoot, stagedRoot.resolve("manifest.sha256"), false, precomputedDigests);
    }

    private static Map<String, String> readManifestEntries(Path manifest, boolean ignoreState) throws IOException {
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing internal manifest: " + manifest);
        }
        Map<String, String> entries = new LinkedHashMap<>();
        for (String rawLine : Files.readAllLines(manifest, StandardCharsets.UTF_8)) {
            String line = stripLeadingBom(rawLine);
            if (!line.isEmpty() && line.charAt(line.length() - 1) == '\r') {
                line = line.substring(0, line.length() - 1);
            }
            if (line.isBlank()) continue;
            int sep = line.indexOf("  ");
            if (sep <= 0) {
                throw new IOException("Malformed manifest line: " + line);
            }
            String digest = stripLeadingBom(line.substring(0, sep).trim());
            String path = line.substring(sep + 2);
            if (!SHA256_HEX.matcher(digest).matches()) {
                throw new IOException("Invalid manifest checksum for " + path);
            }
            if (!isSafeRelativePath(path)) {
                throw new IOException("Unsafe manifest path: " + path);
            }
            if (isReservedUpdatePath(path)) {
                throw new IOException("Manifest uses an updater-reserved path: " + path);
            }
            if (ignoreState && isStateOwnedPath(path)) {
                continue;
            }
            entries.put(path, digest.toLowerCase(Locale.ROOT));
        }
        return entries;
    }

    private static Map<String, String> readExistingInstalledManifest(Path oldManifestPath, PrintWriter out) {
        if (!Files.isRegularFile(oldManifestPath, LinkOption.NOFOLLOW_LINKS)) {
            return Map.of();
        }
        try {
            return readManifestEntries(oldManifestPath, true);
        } catch (IOException corrupt) {
            if (out != null) {
                out.println("==> Warning: existing manifest.sha256 is corrupt (" + corrupt.getMessage()
                        + "); rebuilding from update archive.");
            }
            return Map.of();
        }
    }

    private static String stripLeadingBom(String value) {
        if (value == null || value.isEmpty()) {
            return value == null ? "" : value;
        }
        return value.charAt(0) == '\uFEFF' ? value.substring(1) : value;
    }

    private static JsonNode readJsonStrippingBom(Path file, ObjectMapper mapper) throws IOException {
        String raw = stripLeadingBom(Files.readString(file, StandardCharsets.UTF_8));
        return mapper.readTree(raw);
    }

    private static List<String> readManifestPaths(Path manifest, boolean ignoreState) throws IOException {
        return new ArrayList<>(readManifestEntries(manifest, ignoreState).keySet());
    }

    private static void verifyManifest(Path root, Path manifest, boolean ignoreState,
                                       Map<String, String> precomputedDigests) throws IOException {
        Map<String, String> entries = readManifestEntries(manifest, ignoreState);
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            Path target = root.resolve(entry.getKey());
            if (Files.isSymbolicLink(target) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Manifest entry missing or invalid: " + entry.getKey());
            }
            String actual = precomputedDigests != null ? precomputedDigests.get(entry.getKey()) : null;
            if (actual == null) {
                actual = sha256File(target);
            }
            if (!entry.getValue().equals(actual)) {
                throw new IOException("Manifest checksum validation failed for " + entry.getKey()
                        + " (expected " + entry.getValue() + ", got " + actual + ")");
            }
        }
    }

    // ── Managed atomic base update with backup & rollback ────────────────────

    private static boolean isInstallerMetadataPath(String relativePath) {
        return ".dist-info.json".equals(relativePath)
                || ".version".equals(relativePath)
                || ".variant".equals(relativePath)
                || ".local-runtime-info.json".equals(relativePath)
                || (relativePath != null && relativePath.startsWith(".")
                        && (relativePath.endsWith("-dist-info.json") || relativePath.endsWith("-manifest.sha256")));
    }

    private static void verifyUnmodifiedManagedFiles(
            Path installRoot,
            Map<String, String> oldManaged,
            boolean force) throws IOException {
        if (force || oldManaged.isEmpty()) {
            return;
        }
        List<Map.Entry<String, String>> existingOld = new ArrayList<>();
        for (Map.Entry<String, String> oldEntry : oldManaged.entrySet()) {
            if (isInstallerMetadataPath(oldEntry.getKey())) {
                continue;
            }
            Path target = installRoot.resolve(oldEntry.getKey());
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                existingOld.add(oldEntry);
            }
        }
        if (existingOld.size() <= 1) {
            for (Map.Entry<String, String> oldEntry : existingOld) {
                Path target = installRoot.resolve(oldEntry.getKey());
                String actual = sha256File(target);
                if (!oldEntry.getValue().equals(actual)) {
                    throw new IOException("Managed file was modified locally: " + oldEntry.getKey()
                            + " (re-run with --force to replace it)");
                }
            }
            return;
        }
        int workers = Math.min(
                Math.min(MAX_EXTRACT_WORKERS, Math.max(2, Runtime.getRuntime().availableProcessors())),
                existingOld.size());
        ExecutorService pool = Executors.newFixedThreadPool(workers, r -> {
            Thread t = new Thread(r, "kompile-manifest-verify");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<?>> futures = new ArrayList<>(existingOld.size());
            for (Map.Entry<String, String> oldEntry : existingOld) {
                futures.add(pool.submit(() -> {
                    Path target = installRoot.resolve(oldEntry.getKey());
                    String actual = sha256File(target);
                    if (!oldEntry.getValue().equals(actual)) {
                        throw new IOException("Managed file was modified locally: " + oldEntry.getKey()
                                + " (re-run with --force to replace it)");
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted verifying installed managed files", interrupted);
                } catch (ExecutionException exec) {
                    Throwable cause = exec.getCause();
                    if (cause instanceof IOException io) throw io;
                    if (cause instanceof RuntimeException re) throw re;
                    throw new IOException("Failed verifying installed managed files", cause);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Stages a verified base CLI update on Windows and hands final file replacement off to a
     * detached post-exit PowerShell promoter so Windows file locks on the running CLI JAR/EXE
     * and launcher scripts are released before promotion begins.
     */
    private void stageAndLaunchWindowsDeferredUpdate(
            Path stagedRoot,
            Path installRoot,
            Path workDir,
            Path lockDir,
            Path archiveFile,
            Path downloadCacheDir,
            boolean force,
            PrintWriter out) throws IOException {
        Path newManifestPath = stagedRoot.resolve("manifest.sha256");
        Map<String, String> newManaged = readManifestEntries(newManifestPath, true);
        Map<String, String> newAll = readManifestEntries(newManifestPath, false);

        Path oldManifestPath = installRoot.resolve("manifest.sha256");
        Map<String, String> oldManaged = readExistingInstalledManifest(oldManifestPath, out);

        // Run all local-modification and symlink checks in-process BEFORE handing off.
        verifyUnmodifiedManagedFiles(installRoot, oldManaged, force);
        for (String path : newAll.keySet()) {
            validateInstallTargetParent(installRoot, path);
        }
        for (String path : oldManaged.keySet()) {
            validateInstallTargetParent(installRoot, path);
        }

        // Compute deterministic backup, non-bin, bin, and state-seed file lists.
        Set<String> toBackup = new LinkedHashSet<>(oldManaged.keySet());
        toBackup.addAll(newManaged.keySet());
        if (Files.exists(oldManifestPath, LinkOption.NOFOLLOW_LINKS)) {
            toBackup.add("manifest.sha256");
        }
        List<String> nonBinManaged = new ArrayList<>();
        List<String> binManaged = new ArrayList<>();
        for (String rel : newManaged.keySet()) {
            if (rel.startsWith("bin/")) {
                binManaged.add(rel);
            } else {
                nonBinManaged.add(rel);
            }
        }
        List<String> stateSeedFiles = new ArrayList<>();
        for (String rel : newAll.keySet()) {
            if (isStateOwnedPath(rel)) {
                stateSeedFiles.add(rel);
            }
        }

        StringBuilder manifestOut = new StringBuilder();
        for (Map.Entry<String, String> entry : newManaged.entrySet()) {
            manifestOut.append(entry.getValue()).append("  ").append(entry.getKey()).append('\n');
        }
        Path manifestFile = workDir.resolve("new-manifest.sha256");
        Files.writeString(manifestFile, manifestOut.toString(), StandardCharsets.UTF_8);

        Path backupRoot = workDir.resolve("backup");
        Path logFile = installRoot.resolve(WINDOWS_UPDATE_LOG_NAME);
        ObjectNode plan = objectMapper.createObjectNode();
        plan.put("parentPid", ProcessHandle.current().pid());
        plan.put("installRoot", installRoot.toString());
        plan.put("stagedRoot", stagedRoot.toString());
        plan.put("backupRoot", backupRoot.toString());
        plan.put("workDir", workDir.toString());
        plan.put("lockDir", lockDir != null ? lockDir.toString() : "");
        plan.put("archiveFile", archiveFile.toString());
        plan.put("archiveMetaFile", sibling(archiveFile, ".partial.metadata").toString());
        plan.put("downloadCacheDir", downloadCacheDir.toString());
        plan.put("manifestFile", manifestFile.toString());
        plan.put("logFile", logFile.toString());
        var toBackupArr = plan.putArray("toBackup");
        toBackup.forEach(toBackupArr::add);
        var nonBinArr = plan.putArray("nonBinManaged");
        nonBinManaged.forEach(nonBinArr::add);
        var binArr = plan.putArray("binManaged");
        binManaged.forEach(binArr::add);
        var seedArr = plan.putArray("stateSeedFiles");
        stateSeedFiles.forEach(seedArr::add);

        Path planPath = workDir.resolve("promotion-plan.json");
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(planPath.toFile(), plan);

        Path scriptPath = workDir.resolve("apply-windows-update.ps1");
        Files.writeString(scriptPath, buildWindowsDeferredPromoterScript(), StandardCharsets.UTF_8);

        windowsDeferredLauncher.launch(scriptPath, planPath, logFile);
        out.println("==> Staged Windows update; detached promoter started (log: " + logFile + ")");
    }

    static String buildWindowsDeferredPromoterScript() {
        return """
                param(
                    [Parameter(Mandatory = $true)]
                    [string]$PlanPath
                )
                Set-StrictMode -Version Latest
                $ErrorActionPreference = "Stop"

                $plan = Get-Content -LiteralPath $PlanPath -Raw -Encoding UTF8 | ConvertFrom-Json
                $parentPid = [int]$plan.parentPid
                $installRoot = [string]$plan.installRoot
                $stagedRoot = [string]$plan.stagedRoot
                $backupRoot = [string]$plan.backupRoot
                $workDir = [string]$plan.workDir
                $lockDir = [string]$plan.lockDir
                $archiveFile = [string]$plan.archiveFile
                $archiveMetaFile = [string]$plan.archiveMetaFile
                $downloadCacheDir = [string]$plan.downloadCacheDir
                $manifestFile = [string]$plan.manifestFile

                function Write-Log([string]$Msg) {
                    $ts = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
                    Write-Output "[$ts] $Msg"
                }

                function Resolve-RelPath([string]$Base, [string]$Rel) {
                    $osRel = $Rel -replace '/', [System.IO.Path]::DirectorySeparatorChar
                    return [System.IO.Path]::Combine($Base, $osRel)
                }

                function Move-WithRetry([string]$Src, [string]$Dst) {
                    $parent = [System.IO.Path]::GetDirectoryName($Dst)
                    if (-not [string]::IsNullOrWhiteSpace($parent) -and -not (Test-Path -LiteralPath $parent)) {
                        [System.IO.Directory]::CreateDirectory($parent) | Out-Null
                    }
                    $lastErr = $null
                    for ($attempt = 1; $attempt -le 40; $attempt++) {
                        try {
                            if (Test-Path -LiteralPath $Dst) {
                                [System.IO.File]::Delete($Dst)
                            }
                            [System.IO.File]::Move($Src, $Dst)
                            return
                        }
                        catch {
                            $lastErr = $_
                            Start-Sleep -Milliseconds 250
                        }
                    }
                    throw "Failed moving '$Src' -> '$Dst' after retries (close running Kompile processes and retry): $lastErr"
                }

                Write-Log "Waiting for Kompile process $parentPid to exit..."
                $deadline = (Get-Date).AddSeconds(30)
                while ((Get-Date) -lt $deadline) {
                    $proc = Get-Process -Id $parentPid -ErrorAction SilentlyContinue
                    if ($null -eq $proc) { break }
                    Start-Sleep -Milliseconds 150
                }
                # Allow parent cmd.exe batch wrapper (kompile.cmd) to finish its final exit line.
                Start-Sleep -Milliseconds 500

                $backedUp = New-Object System.Collections.Generic.List[string]
                $installed = New-Object System.Collections.Generic.List[string]
                $cleanWorkDir = $false

                try {
                    [System.IO.Directory]::CreateDirectory($backupRoot) | Out-Null

                    Write-Log "Backing up existing managed files..."
                    foreach ($rel in @($plan.toBackup)) {
                        if ([string]::IsNullOrWhiteSpace([string]$rel)) { continue }
                        $existing = Resolve-RelPath $installRoot ([string]$rel)
                        if (Test-Path -LiteralPath $existing -PathType Leaf) {
                            $backupTarget = Resolve-RelPath $backupRoot ([string]$rel)
                            Move-WithRetry $existing $backupTarget
                            $backedUp.Add([string]$rel)
                        }
                    }

                    Write-Log "Promoting updated payload files..."
                    foreach ($rel in @($plan.nonBinManaged)) {
                        if ([string]::IsNullOrWhiteSpace([string]$rel)) { continue }
                        $src = Resolve-RelPath $stagedRoot ([string]$rel)
                        $dst = Resolve-RelPath $installRoot ([string]$rel)
                        $installed.Add([string]$rel)
                        Move-WithRetry $src $dst
                    }
                    foreach ($rel in @($plan.binManaged)) {
                        if ([string]::IsNullOrWhiteSpace([string]$rel)) { continue }
                        $src = Resolve-RelPath $stagedRoot ([string]$rel)
                        $dst = Resolve-RelPath $installRoot ([string]$rel)
                        $installed.Add([string]$rel)
                        Move-WithRetry $src $dst
                    }

                    foreach ($rel in @($plan.stateSeedFiles)) {
                        if ([string]::IsNullOrWhiteSpace([string]$rel)) { continue }
                        $src = Resolve-RelPath $stagedRoot ([string]$rel)
                        $dst = Resolve-RelPath $installRoot ([string]$rel)
                        if (-not (Test-Path -LiteralPath $dst)) {
                            $parent = [System.IO.Path]::GetDirectoryName($dst)
                            if (-not [string]::IsNullOrWhiteSpace($parent) -and -not (Test-Path -LiteralPath $parent)) {
                                [System.IO.Directory]::CreateDirectory($parent) | Out-Null
                            }
                            $installed.Add([string]$rel)
                            [System.IO.File]::Copy($src, $dst, $false)
                        }
                    }

                    $manifestDst = Resolve-RelPath $installRoot "manifest.sha256"
                    $installed.Add("manifest.sha256")
                    Move-WithRetry $manifestFile $manifestDst

                    foreach ($rel in (@($plan.nonBinManaged) + @($plan.binManaged))) {
                        if ([string]::IsNullOrWhiteSpace([string]$rel)) { continue }
                        $target = Resolve-RelPath $installRoot ([string]$rel)
                        if (-not (Test-Path -LiteralPath $target -PathType Leaf)) {
                            throw "Promoted file missing after move: $rel"
                        }
                    }

                    foreach ($stale in @(".boot-inf-extracted", "lib/.boot-inf-extracted")) {
                        $stalePath = Resolve-RelPath $installRoot $stale
                        if (Test-Path -LiteralPath $stalePath) {
                            Remove-Item -LiteralPath $stalePath -Recurse -Force -ErrorAction SilentlyContinue
                        }
                    }
                    foreach ($cacheItem in @($archiveFile, $archiveMetaFile)) {
                        if (-not [string]::IsNullOrWhiteSpace($cacheItem) -and (Test-Path -LiteralPath $cacheItem)) {
                            Remove-Item -LiteralPath $cacheItem -Force -ErrorAction SilentlyContinue
                        }
                    }
                    if (-not [string]::IsNullOrWhiteSpace($downloadCacheDir) -and (Test-Path -LiteralPath $downloadCacheDir)) {
                        $remaining = @(Get-ChildItem -LiteralPath $downloadCacheDir -Force -ErrorAction SilentlyContinue)
                        if ($remaining.Count -eq 0) {
                            Remove-Item -LiteralPath $downloadCacheDir -Force -ErrorAction SilentlyContinue
                        }
                    }

                    Write-Log "Kompile Windows update applied successfully."
                    $cleanWorkDir = $true
                }
                catch {
                    Write-Log "ERROR: $_"
                    Write-Log "Rolling back partial Windows update..."
                    $rollbackOk = $true
                    for ($i = $installed.Count - 1; $i -ge 0; $i--) {
                        $rel = $installed[$i]
                        try {
                            $target = Resolve-RelPath $installRoot $rel
                            if (Test-Path -LiteralPath $target -PathType Leaf) {
                                [System.IO.File]::Delete($target)
                            }
                        }
                        catch {
                            $rollbackOk = $false
                            Write-Log "Rollback remove warning for '$rel': $_"
                        }
                    }
                    for ($i = $backedUp.Count - 1; $i -ge 0; $i--) {
                        $rel = $backedUp[$i]
                        try {
                            $bak = Resolve-RelPath $backupRoot $rel
                            $dst = Resolve-RelPath $installRoot $rel
                            if (Test-Path -LiteralPath $bak -PathType Leaf) {
                                Move-WithRetry $bak $dst
                            }
                        }
                        catch {
                            $rollbackOk = $false
                            Write-Log "Rollback restore warning for '$rel': $_"
                        }
                    }
                    if ($rollbackOk) {
                        Write-Log "Rollback completed cleanly."
                        $cleanWorkDir = $true
                    }
                    else {
                        Write-Log "Rollback encountered errors; staging backup preserved at $workDir"
                    }
                    exit 1
                }
                finally {
                    if (-not [string]::IsNullOrWhiteSpace($lockDir) -and (Test-Path -LiteralPath $lockDir)) {
                        Remove-Item -LiteralPath $lockDir -Recurse -Force -ErrorAction SilentlyContinue
                    }
                    if ($cleanWorkDir -and -not [string]::IsNullOrWhiteSpace($workDir) -and (Test-Path -LiteralPath $workDir)) {
                        Remove-Item -LiteralPath $workDir -Recurse -Force -ErrorAction SilentlyContinue
                    }
                }
                """;
    }

    private static void launchWindowsDeferredPromoter(Path scriptPath, Path planPath, Path logPath) throws IOException {
        String powerShell = resolveWindowsPowerShellExecutable();
        if (logPath.getParent() != null) {
            Files.createDirectories(logPath.getParent());
        }
        List<String> cmd = List.of(
                powerShell,
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy", "Bypass",
                "-WindowStyle", "Hidden",
                "-File", scriptPath.toAbsolutePath().normalize().toString(),
                "-PlanPath", planPath.toAbsolutePath().normalize().toString()
        );
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.to(logPath.toFile()));
        File nullFile = new File("windows".equalsIgnoreCase(OSResolver.os()) ? "NUL" : "/dev/null");
        if (nullFile.exists() || "windows".equalsIgnoreCase(OSResolver.os())) {
            pb.redirectInput(ProcessBuilder.Redirect.from(nullFile));
        }
        pb.start();
    }

    private static String resolveWindowsPowerShellExecutable() {
        String systemRoot = System.getenv("SystemRoot");
        if (systemRoot != null && !systemRoot.isBlank()) {
            Path builtin = Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
            if (Files.isRegularFile(builtin)) {
                return builtin.toString();
            }
        }
        return "powershell.exe";
    }

    private static void promoteManagedUpdate(
            Path stagedRoot,
            Path installRoot,
            Path workDir,
            boolean force,
            int faultAfterFiles) throws IOException {
        Path newManifestPath = stagedRoot.resolve("manifest.sha256");
        Map<String, String> newManaged = readManifestEntries(newManifestPath, true);
        Map<String, String> newAll = readManifestEntries(newManifestPath, false);

        Path oldManifestPath = installRoot.resolve("manifest.sha256");
        Map<String, String> oldManaged = readExistingInstalledManifest(oldManifestPath, null);

        // Reject locally modified managed files unless --force (hash in parallel across cores).
        verifyUnmodifiedManagedFiles(installRoot, oldManaged, force);

        // Validate all target parents before mutating anything (reject symlink traversal).
        for (String path : newAll.keySet()) {
            validateInstallTargetParent(installRoot, path);
        }
        for (String path : oldManaged.keySet()) {
            validateInstallTargetParent(installRoot, path);
        }

        Path backupRoot = workDir.resolve("backup");
        Files.createDirectories(backupRoot);
        List<String> backedUpPaths = new ArrayList<>();
        List<String> installedPaths = new ArrayList<>();

        try {
            // 1. Back up existing managed files that will be replaced or removed.
            Set<String> toBackup = new LinkedHashSet<>(oldManaged.keySet());
            toBackup.addAll(newManaged.keySet());
            if (Files.exists(oldManifestPath, LinkOption.NOFOLLOW_LINKS)) {
                toBackup.add("manifest.sha256");
            }
            for (String rel : toBackup) {
                Path existing = installRoot.resolve(rel);
                if (Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
                    Path backupTarget = backupRoot.resolve(rel);
                    if (backupTarget.getParent() != null) {
                        Files.createDirectories(backupTarget.getParent());
                    }
                    moveOrCopyReplace(existing, backupTarget);
                    backedUpPaths.add(rel);
                }
            }

            // 2. Promote new managed files (non-launcher files first, then bin/* last).
            int promotedCount = 0;
            for (int pass = 0; pass < 2; pass++) {
                boolean binPass = pass == 1;
                for (String rel : newManaged.keySet()) {
                    boolean isBin = rel.startsWith("bin/");
                    if (isBin != binPass) continue;
                    Path src = stagedRoot.resolve(rel);
                    Path dst = installRoot.resolve(rel);
                    if (dst.getParent() != null) {
                        Files.createDirectories(dst.getParent());
                    }
                    installedPaths.add(rel);
                    moveOrCopyReplace(src, dst);
                    promotedCount++;
                    if (faultAfterFiles > 0 && promotedCount >= faultAfterFiles) {
                        throw new IOException("Injected update promotion failure after " + promotedCount + " files");
                    }
                }
            }

            // 3. Seed state-owned files only when absent.
            for (String rel : newAll.keySet()) {
                if (!isStateOwnedPath(rel)) continue;
                Path src = stagedRoot.resolve(rel);
                Path dst = installRoot.resolve(rel);
                if (!Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) {
                    if (dst.getParent() != null) {
                        Files.createDirectories(dst.getParent());
                    }
                    installedPaths.add(rel);
                    Files.copy(src, dst, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }

            // 4. Write filtered manifest.sha256 (excluding state-owned seeds).
            StringBuilder manifestOut = new StringBuilder();
            for (Map.Entry<String, String> entry : newManaged.entrySet()) {
                manifestOut.append(entry.getValue()).append("  ").append(entry.getKey()).append('\n');
            }
            Path tmpManifest = installRoot.resolve(".manifest.sha256.update." + ProcessHandle.current().pid());
            Files.writeString(tmpManifest, manifestOut.toString(), StandardCharsets.UTF_8);
            installedPaths.add("manifest.sha256");
            moveOrCopyReplace(tmpManifest, installRoot.resolve("manifest.sha256"));

            // 5. Verify promoted regular files exist.
            for (String rel : newManaged.keySet()) {
                Path target = installRoot.resolve(rel);
                if (Files.isSymbolicLink(target) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Promoted file missing or invalid after move: " + rel);
                }
            }
        } catch (IOException | RuntimeException failure) {
            rollbackUpdate(installRoot, backupRoot, installedPaths, backedUpPaths);
            throw failure;
        }
    }

    private static void rollbackUpdate(
            Path installRoot,
            Path backupRoot,
            List<String> installedPaths,
            List<String> backedUpPaths) {
        for (int i = installedPaths.size() - 1; i >= 0; i--) {
            Path target = installRoot.resolve(installedPaths.get(i));
            try {
                Files.deleteIfExists(target);
            } catch (IOException ignored) {
            }
        }
        for (String rel : backedUpPaths) {
            Path backup = backupRoot.resolve(rel);
            Path target = installRoot.resolve(rel);
            if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    if (target.getParent() != null) {
                        Files.createDirectories(target.getParent());
                    }
                    moveOrCopyReplace(backup, target);
                } catch (IOException ignored) {
                }
            }
        }
    }

    // ── Companion overlay promotion (preserves base CLI metadata & manifest) ─

    private void promoteCompanionOverlay(Path stagedRoot, Path installRoot, String variant, Path workDir)
            throws IOException {
        Path baseDistInfo = installRoot.resolve(".dist-info.json");
        Path baseManifest = installRoot.resolve("manifest.sha256");
        Path baseVersion = installRoot.resolve(".version");
        Path baseVariant = installRoot.resolve(".variant");
        Path mcpConfig = installRoot.resolve("data").resolve("mcp-config.json");

        Path savedDistInfo = copyIfRegular(baseDistInfo, workDir.resolve("base-dist-info.json"));
        Path savedManifest = copyIfRegular(baseManifest, workDir.resolve("base-manifest.sha256"));
        Path savedVersion = copyIfRegular(baseVersion, workDir.resolve("base-version"));
        Path savedVariant = copyIfRegular(baseVariant, workDir.resolve("base-variant"));
        Path savedMcpConfig = copyIfRegular(mcpConfig, workDir.resolve("base-mcp-config.json"));

        List<String> promotedRelPaths = new ArrayList<>();
        mergeTree(stagedRoot, installRoot, "", promotedRelPaths);
        setExecutablePermissions(installRoot, promotedRelPaths);

        if (savedMcpConfig != null) {
            Files.createDirectories(mcpConfig.getParent());
            Files.copy(savedMcpConfig, mcpConfig, StandardCopyOption.REPLACE_EXISTING);
        }

        Path overlayDistInfo = installRoot.resolve("." + variant + "-dist-info.json");
        if (savedDistInfo != null) {
            if (Files.isRegularFile(baseDistInfo)) {
                Files.copy(baseDistInfo, overlayDistInfo, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.copy(savedDistInfo, baseDistInfo, StandardCopyOption.REPLACE_EXISTING);
            if (savedVersion != null) {
                Files.copy(savedVersion, baseVersion, StandardCopyOption.REPLACE_EXISTING);
            }
            if (savedVariant != null) {
                Files.copy(savedVariant, baseVariant, StandardCopyOption.REPLACE_EXISTING);
            }
            mergeOverlayMetadataIntoBase(baseDistInfo, overlayDistInfo, variant);
        } else if (Files.isRegularFile(baseDistInfo)) {
            Files.move(baseDistInfo, overlayDistInfo, StandardCopyOption.REPLACE_EXISTING);
        }

        Path overlayManifest = installRoot.resolve("." + variant + "-manifest.sha256");
        if (savedManifest != null) {
            if (Files.isRegularFile(baseManifest)) {
                Files.copy(baseManifest, overlayManifest, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.copy(savedManifest, baseManifest, StandardCopyOption.REPLACE_EXISTING);
            if (Files.isRegularFile(baseDistInfo)) {
                refreshManifestDigestForPath(baseManifest, ".dist-info.json", sha256File(baseDistInfo));
            }
        } else if (Files.isRegularFile(baseManifest)) {
            Files.move(baseManifest, overlayManifest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void mergeOverlayMetadataIntoBase(Path baseDistInfo, Path overlayDistInfo, String variant) {
        if (!Files.isRegularFile(baseDistInfo) || !Files.isRegularFile(overlayDistInfo)) {
            return;
        }
        try {
            JsonNode baseNode = readJsonStrippingBom(baseDistInfo, objectMapper);
            JsonNode ovNode = readJsonStrippingBom(overlayDistInfo, objectMapper);
            if (!(baseNode instanceof ObjectNode baseObj) || !(ovNode instanceof ObjectNode ovObj)) {
                return;
            }
            ObjectNode comps = baseObj.has("components") && baseObj.get("components").isObject()
                    ? (ObjectNode) baseObj.get("components")
                    : baseObj.putObject("components");
            JsonNode ovComps = ovObj.get("components");
            if (ovComps != null && ovComps.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = ovComps.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> entry = fields.next();
                    if (entry.getValue().isObject() && entry.getValue().path("present").asBoolean(false)) {
                        comps.set(entry.getKey(), entry.getValue().deepCopy());
                    }
                }
            }
            if ("local-runtime".equals(variant)) {
                String ovBackend = ovObj.path("backendProfile").asText("");
                if (!ovBackend.isBlank() && !"none".equals(ovBackend)) {
                    baseObj.put("localRuntimeBackendProfile", ovBackend);
                }
            }
            String pretty = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(baseObj) + "\n";
            Files.writeString(baseDistInfo, pretty, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // Preserve base metadata as-is if JSON merge fails.
        }
    }

    public static void refreshManifestDigestIfPresent(Path manifestPath, String relPath, Path targetFile) {
        if (manifestPath == null || targetFile == null
                || !Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(targetFile, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            refreshManifestDigestForPath(manifestPath, relPath, sha256File(targetFile));
        } catch (IOException ignored) {
            // Best effort manifest refresh; corrupt manifests are rebuilt on update.
        }
    }

    private static void refreshManifestDigestForPath(Path manifestPath, String relPath, String newDigest)
            throws IOException {
        List<String> lines = Files.readAllLines(manifestPath, StandardCharsets.UTF_8);
        List<String> updated = new ArrayList<>(lines.size());
        for (String rawLine : lines) {
            String line = stripLeadingBom(rawLine);
            int sep = line.indexOf("  ");
            if (sep > 0 && relPath.equals(line.substring(sep + 2))) {
                updated.add(newDigest + "  " + relPath);
            } else {
                updated.add(line);
            }
        }
        Path tmp = manifestPath.resolveSibling(".manifest.sha256.refresh." + ProcessHandle.current().pid());
        Files.write(tmp, updated, StandardCharsets.UTF_8);
        moveOrCopyReplace(tmp, manifestPath);
    }

    // ── Fresh non-overlay distribution install ───────────────────────────────

    private static void promoteFreshDistribution(Path stagedRoot, Path installRoot, Path workDir) throws IOException {
        Path mcpConfig = installRoot.resolve("data").resolve("mcp-config.json");
        Path savedMcpConfig = copyIfRegular(mcpConfig, workDir.resolve("base-mcp-config.json"));

        Path oldManifest = installRoot.resolve("manifest.sha256");
        for (String managedPath : readExistingInstalledManifest(oldManifest, null).keySet()) {
            Files.deleteIfExists(installRoot.resolve(managedPath));
        }
        List<String> promotedRelPaths = new ArrayList<>();
        mergeTree(stagedRoot, installRoot, "", promotedRelPaths);
        setExecutablePermissions(installRoot, promotedRelPaths);

        if (savedMcpConfig != null) {
            Files.createDirectories(mcpConfig.getParent());
            Files.copy(savedMcpConfig, mcpConfig, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void mergeTree(Path source, Path target, String relPrefix, List<String> promotedRelPaths)
            throws IOException {
        Files.createDirectories(target);
        try (Stream<Path> entries = Files.list(source)) {
            for (Path entry : entries.toList()) {
                String name = entry.getFileName().toString();
                String rel = relPrefix.isEmpty() ? name : relPrefix + "/" + name;
                Path dest = target.resolve(name);
                if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(dest, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Cannot replace file " + dest + " with directory from archive");
                    }
                    mergeTree(entry, dest, rel, promotedRelPaths);
                } else {
                    if (Files.isDirectory(dest, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Cannot replace directory " + dest + " with file from archive");
                    }
                    moveOrCopyReplace(entry, dest);
                    promotedRelPaths.add(rel);
                }
            }
        }
    }

    // ── Filesystem & security helpers ────────────────────────────────────────

    private static Path acquireUpdateLock(Path installRoot) throws IOException {
        Path lockDir = installRoot.resolve(".update.lock");
        try {
            Files.createDirectory(lockDir);
        } catch (FileAlreadyExistsException exists) {
            throw new IOException("Another update is active or recovery is required: " + lockDir, exists);
        }
        Files.writeString(lockDir.resolve("pid"), ProcessHandle.current().pid() + "\n", StandardCharsets.UTF_8);
        return lockDir;
    }

    private static void validateInstallTargetParent(Path installRoot, String relPath) throws IOException {
        int lastSlash = relPath.lastIndexOf('/');
        if (lastSlash < 0) return;
        String parentRel = relPath.substring(0, lastSlash);
        Path current = installRoot;
        for (String segment : parentRel.split("/")) {
            if (segment.isEmpty()) continue;
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) {
                throw new IOException("Managed path traverses a symbolic-link directory: " + relPath);
            }
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Managed path parent is not a directory: " + relPath);
            }
        }
    }

    private static boolean isSafeRelativePath(String path) {
        if (path == null || path.isEmpty() || ".".equals(path) || path.startsWith("/")
                || path.startsWith("./") || path.contains("//") || path.contains("\\")) {
            return false;
        }
        if (path.length() >= 2 && Character.isLetter(path.charAt(0)) && path.charAt(1) == ':') {
            return false;
        }
        for (String seg : path.split("/")) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isStateOwnedPath(String relPath) {
        int slash = relPath.indexOf('/');
        String root = slash >= 0 ? relPath.substring(0, slash) : relPath;
        return STATE_OWNED_ROOTS.contains(root);
    }

    private static boolean isReservedUpdatePath(String relPath) {
        return ".update.lock".equals(relPath)
                || relPath.startsWith(".update.lock/")
                || relPath.startsWith(".manifest.sha256.update.");
    }

    private static void setExecutablePermissions(Path installRoot, List<String> relPaths) {
        for (String rel : relPaths) {
            if (rel.startsWith("bin/") || rel.startsWith("runtime/bin/")) {
                Path target = installRoot.resolve(rel);
                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    Set<PosixFilePermission> perms = new LinkedHashSet<>(Files.getPosixFilePermissions(target));
                    perms.add(PosixFilePermission.OWNER_EXECUTE);
                    perms.add(PosixFilePermission.GROUP_EXECUTE);
                    perms.add(PosixFilePermission.OTHERS_EXECUTE);
                    Files.setPosixFilePermissions(target, perms);
                } catch (UnsupportedOperationException | IOException ignored) {
                    target.toFile().setExecutable(true, false);
                }
            }
        }
    }

    private static void clearBootInfExtracted(Path installRoot) {
        deleteTreeQuietly(installRoot.resolve("lib").resolve(".boot-inf-extracted"));
    }

    private static void moveOrCopyReplace(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException moveErr) {
            try {
                Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException fallbackErr) {
                Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                Files.deleteIfExists(src);
            }
        }
    }

    private static Path createSiblingWorkDir(Path installRoot, String prefix) throws IOException {
        Path parent = installRoot.getParent();
        String baseName = installRoot.getFileName().toString();
        if (parent != null && Files.isWritable(parent)) {
            return Files.createTempDirectory(parent, baseName + prefix);
        }
        return Files.createTempDirectory("kompile" + prefix);
    }

    private static Path copyIfRegular(Path src, Path dst) throws IOException {
        if (!Files.isRegularFile(src, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
        return dst;
    }

    private static void validateSchemeForUpdate(URI uri, String label) throws IOException {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !"file".equals(scheme)) {
            throw new IOException("Update " + label + " URL must use https or file: " + uri);
        }
    }

    private static boolean isFileUri(URI uri) {
        return uri != null && "file".equalsIgnoreCase(uri.getScheme());
    }

    private static String normalizeBackend(String backend) {
        return (backend == null || backend.isBlank()) ? "none" : backend.trim();
    }

    private static Path sibling(Path path, String suffix) {
        return path.resolveSibling(path.getFileName() + suffix);
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    static String sha256File(Path path) throws IOException {
        MessageDigest digest = sha256Digest();
        byte[] buf = new byte[BUFFER_SIZE];
        try (InputStream in = Files.newInputStream(path)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) digest.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.ROOT, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.ROOT, "%.1f MB", mb);
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0);
    }

    private static void deleteTreeQuietly(Path root) {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static void cleanupEmptyDirQuietly(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> s = Files.list(dir)) {
            if (s.findAny().isEmpty()) {
                Files.deleteIfExists(dir);
            }
        } catch (IOException ignored) {
        }
    }
}
