/*
 * Copyright 2026 Kompile Inc.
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
package ai.kompile.cli.main.install;

import ai.kompile.cli.common.SafePaths;
import ai.kompile.cli.common.blob.ArchiveBlobStore;
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.GitHubCredentials;
import ai.kompile.cli.main.blob.BlobStoreRegistry;
import ai.kompile.cli.main.extensions.CliExtensionDiscovery;
import ai.kompile.cli.main.extensions.process.ProcessCliExtension;
import ai.kompile.cli.main.extensions.process.ProcessExtensionManifest;
import ai.kompile.cli.main.extensions.process.ProcessExtensionSourceResolver;
import ai.kompile.cli.main.extensions.process.ProcessExtensionStore;
import ai.kompile.cli.main.sources.GitHubReleasesHarnessSource;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sync.RemoteInstallProbe;
import ai.kompile.cli.plugin.api.CliExtension;
import ai.kompile.cli.plugin.api.CliExtensionCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Unified source-backed artifact &amp; extension registry for Kompile's minimal shim.
 *
 * <p>Discovers, downloads, verifies, installs, and publishes {@code local-runtime} companions,
 * {@code backend-libs}, {@code distribution} archives, and packaged {@code .zip} {@code extension}s
 * from any configured {@code blob-store} (S3/R2/MinIO, filesystem, kompile-http),
 * {@code github-releases} ({@code owner/repo}), or {@code local-dir} source.</p>
 */
public final class ArtifactSourceCatalog {

    public static final String KIND_LOCAL_RUNTIME = "local-runtime";
    public static final String KIND_CONTEXTUAL_INTELLIGENCE = "contextual-intelligence";
    public static final String KIND_CODING_TOOLS = "coding-tools";
    public static final String KIND_KOURIER = "kourier";
    public static final String KIND_CRAWL_MANAGER = "crawl-manager";
    public static final String KIND_MODEL_STAGING = "model-staging";
    public static final String KIND_PIPELINE_SERVING = "pipeline-serving";
    public static final String KIND_BACKEND_LIBS = "backend-libs";
    public static final String KIND_EXTENSION = "extension";
    public static final String KIND_DISTRIBUTION = "distribution";

    public static final List<String> KINDS = List.of(
            KIND_LOCAL_RUNTIME, KIND_CONTEXTUAL_INTELLIGENCE, KIND_CODING_TOOLS, KIND_KOURIER, KIND_CRAWL_MANAGER,
            KIND_MODEL_STAGING, KIND_PIPELINE_SERVING, KIND_BACKEND_LIBS, KIND_EXTENSION, KIND_DISTRIBUTION);

    public static final String GITHUB_API_BASE_PROP = "kompile.github.api.baseUrl";
    private static final String DEFAULT_GITHUB_API_BASE = "https://api.github.com";

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern DIST_ARCHIVE_PATTERN = Pattern.compile(
            "^kompile-dist-([0-9A-Za-z._-]+?)-(local-runtime|contextual-intelligence|coding-tools|kourier|crawl-manager|model-staging|pipeline-serving|cli-harness|cli-only|cli-remote|full|local|hosted|cuda|cpu-intel|cpu-arm|amd-zluda)-(linux-x86_64|linux-arm64|macosx-arm64|macosx-x86_64|windows-x86_64|any)(?:-([a-z0-9._-]+))?\\.(zip|tar\\.gz|jar)$");
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-fA-F]{64}");
    private static final Set<String> BACKEND_LIB_EXTS = Set.of(
            ".jar", ".so", ".dylib", ".dll", ".properties", ".json");

    private ArtifactSourceCatalog() { }

    public record ArtifactEntry(
            String id,
            String kind,
            String name,
            String version,
            String platform,
            String backend,
            long sizeBytes,
            String sha256,
            String sha256Ref,
            String downloadRef,
            String transport,
            String modifiedAt,
            String description,
            boolean compatible) { }

    private record ResolvedSource(
            String name,
            String type,
            String ref,
            String prefix,
            boolean writable,
            HarnessSourceConfig.SourceEntry configEntry,
            BlobStoreConfig.StoreEntry directBlobEntry) { }

    public static String normalizeKind(String raw) {
        if (raw == null || raw.isBlank() || "all".equalsIgnoreCase(raw.trim())) {
            return "all";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "local-runtime", "native-runtime", "runtime" -> KIND_LOCAL_RUNTIME;
            case "contextual-intelligence", "kompile-contextual-intelligence", "ci-app" -> KIND_CONTEXTUAL_INTELLIGENCE;
            case "coding-tools", "kompile-coding-tools", "code-review", "coding" -> KIND_CODING_TOOLS;
            case "kourier", "kompile-kourier", "kompile-app-kourier", "schedule-inbox", "inbox" -> KIND_KOURIER;
            case "crawl-manager", "kompile-crawl-manager", "kompile-app-crawl-manager" -> KIND_CRAWL_MANAGER;
            case "model-staging", "kompile-model-staging" -> KIND_MODEL_STAGING;
            case "pipeline-serving", "kompile-pipeline-serving", "model-serving" -> KIND_PIPELINE_SERVING;
            case "backend-libs", "backends", "native-libs" -> KIND_BACKEND_LIBS;
            case "extension", "extensions", "plugin", "plugins" -> KIND_EXTENSION;
            case "distribution", "dist", "full" -> KIND_DISTRIBUTION;
            default -> throw new IllegalArgumentException(
                    "Unknown artifact kind: " + raw + " (expected: all, local-runtime, contextual-intelligence, crawl-manager, model-staging, pipeline-serving, backend-libs, extension, distribution)");
        };
    }

    /** Probes a GitHub repository's releases API and returns the count of discovered release assets. */
    public static int probeGitHubRepo(String repo) throws IOException {
        List<ArtifactEntry> entries = scanGitHubReleases(repo, RemoteInstallProbe.currentPlatform(), "cpu");
        return entries.size();
    }

    /** Lists all installable runtimes, backend libraries, distributions, and extensions in a source. */
    public static ObjectNode listCatalog(Path kompileHome,
                                         Path installRoot,
                                         String sourceName,
                                         String kindFilter) throws IOException {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        Path normInstall = SafePaths.resolveTrustedPrefix(installRoot);
        String kind = normalizeKind(kindFilter);
        RemoteInstallProbe localProbe = RemoteInstallProbe.probeLocal(normInstall);
        ResolvedSource resolved = resolveSource(normHome, sourceName);

        List<ArtifactEntry> all = switch (resolved.type()) {
            case HarnessSourceConfig.TYPE_BLOB_STORE -> scanBlobStore(normHome, resolved, localProbe);
            case HarnessSourceConfig.TYPE_GITHUB_RELEASES -> scanGitHubReleases(
                    new GitHubReleasesHarnessSource(resolved.name(), resolved.ref(), true).repo(),
                    localProbe.platform(), localProbe.effectiveBackend());
            case HarnessSourceConfig.TYPE_LOCAL_DIR -> scanLocalDir(resolved, localProbe);
            default -> throw new IllegalArgumentException(
                    "Source '" + sourceName + "' (type=" + resolved.type()
                            + ") does not host packaged release/extension catalogs. Use a blob-store (S3/filesystem/HTTP), github-releases, or local-dir source — or `kompile peer artifacts` for TLS peers.");
        };

        List<ArtifactEntry> filtered = all.stream()
                .filter(e -> "all".equals(kind) || kind.equals(e.kind()))
                .sorted(Comparator.comparing(ArtifactEntry::compatible).reversed()
                        .thenComparing(ArtifactEntry::kind)
                        .thenComparing(ArtifactEntry::name)
                        .thenComparing(ArtifactEntry::version, Comparator.reverseOrder()))
                .toList();

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("source", resolved.name());
        out.put("sourceType", resolved.type());
        out.put("sourceRef", resolved.ref());
        out.put("writable", resolved.writable());
        out.put("kind", kind);
        out.put("localPlatform", localProbe.platform());
        out.put("localBackendProfile", localProbe.effectiveBackend());
        out.put("localInstalledBackend", localProbe.installedBackend());
        out.put("count", filtered.size());
        out.set("availableKinds", MAPPER.valueToTree(KINDS));
        ArrayNode items = out.putArray("items");
        for (ArtifactEntry entry : filtered) {
            items.add(entryToJson(entry));
        }
        return out;
    }

    /**
     * Installs (or previews when {@code dryRun == true}) a {@code local-runtime}, {@code backend-libs},
     * {@code extension}, or {@code distribution} artifact from any configured source.
     */
    public static ObjectNode installFromSource(Path kompileHome,
                                               Path installRoot,
                                               String sourceName,
                                               String artifactRef,
                                               String kindHint,
                                               String backendOverride,
                                               boolean replace,
                                               boolean dryRun) throws IOException, InterruptedException {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        Path normInstall = SafePaths.resolveTrustedPrefix(installRoot);
        RemoteInstallProbe localProbe = RemoteInstallProbe.probeLocal(normInstall);
        String effectiveBackend = (backendOverride != null && !backendOverride.isBlank()
                && !"auto".equalsIgnoreCase(backendOverride.trim()))
                ? backendOverride.trim()
                : localProbe.effectiveBackend();
        String normKind = normalizeKind(kindHint);
        ResolvedSource resolved = resolveSource(normHome, sourceName);

        ObjectNode catalog = listCatalog(normHome, normInstall, sourceName, "all");
        List<ArtifactEntry> entries = parseEntriesFromCatalog(catalog);
        ArtifactEntry chosen = pickEntry(entries, artifactRef, normKind, localProbe.platform(), effectiveBackend);
        if (chosen == null) {
            throw new IOException("No matching artifact found in source '" + sourceName + "'"
                    + (artifactRef != null && !artifactRef.isBlank() ? " for '" + artifactRef + "'" : "")
                    + (!"all".equals(normKind) ? " (kind=" + normKind + ", platform=" + localProbe.platform() + ", backend=" + effectiveBackend + ")" : "")
                    + ". Run `kompile sources catalog " + sourceName + "` to see available items.");
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("dryRun", dryRun);
        out.put("source", resolved.name());
        out.put("sourceType", resolved.type());
        out.put("targetInstallRoot", normInstall.toString());
        out.put("localPlatform", localProbe.platform());
        out.put("localBackendProfile", effectiveBackend);
        out.set("item", entryToJson(chosen));

        if (!KIND_EXTENSION.equals(chosen.kind())) {
            boolean platformCompatible = isBlankOrAny(chosen.platform())
                    || chosen.platform().equalsIgnoreCase(localProbe.platform());
            boolean backendCompatible = isBackendCompatible(chosen.backend(), effectiveBackend);
            if (!platformCompatible) {
                String msg = "Incompatible platform: artifact '" + chosen.id() + "' targets "
                        + chosen.platform() + " but this host is " + localProbe.platform() + ".";
                if (dryRun) {
                    out.put("ok", false);
                    out.put("compatible", false);
                    out.put("message", msg);
                    return out;
                }
                throw new IOException("Refusing to install " + msg);
            }
            if (!backendCompatible) {
                String msg = "Incompatible backend: artifact '" + chosen.id() + "' targets backend "
                        + chosen.backend() + " but this host expects " + effectiveBackend
                        + " (pass --backend " + chosen.backend() + " to explicitly select it).";
                if (dryRun) {
                    out.put("ok", false);
                    out.put("compatible", false);
                    out.put("message", msg);
                    return out;
                }
                throw new IOException("Refusing to install " + msg);
            }
        }

        if (dryRun) {
            out.put("message", "Preview: would download and install " + chosen.kind() + " '" + chosen.id()
                    + "' from source '" + resolved.name() + "' into " + normInstall);
            return out;
        }

        Path stagingDir = createStagingDir(normHome);
        try {
            String fileName = leafName(chosen.id());
            Path downloaded = stagingDir.resolve(fileName);
            downloadEntry(normHome, resolved, chosen, downloaded);

            String expectedSha = resolveExpectedSha256(normHome, resolved, chosen, stagingDir);
            String actualSha = ArchiveBlobStore.sha256File(downloaded);
            if (expectedSha != null && !expectedSha.equalsIgnoreCase(actualSha)) {
                throw new IOException("SHA-256 verification failed for " + chosen.id()
                        + ": expected " + expectedSha + ", got " + actualSha);
            }
            out.put("sha256", actualSha);
            out.put("sha256Verified", expectedSha != null);

            if (!KIND_EXTENSION.equals(chosen.kind())) {
                verifyDownloadedBinary(downloaded, chosen.kind(), localProbe.platform());
                out.put("binaryVerified", true);
            }

            switch (chosen.kind()) {
                case KIND_LOCAL_RUNTIME -> {
                    String targetBackend = !isBlankOrAny(chosen.backend()) ? chosen.backend() : effectiveBackend;
                    int stagedCount = InstallLocalRuntime.installLocalArtifact(downloaded, normInstall, targetBackend);
                    if (!normHome.equals(normInstall)) {
                        ai.kompile.cli.main.models.LocalModelManagerService.recycleServersForConfigChange(normHome, null);
                    }
                    out.put("installedJars", stagedCount);
                    out.put("message", "Installed local-runtime (" + targetBackend + ", " + stagedCount
                            + " JAR(s)) from source '" + resolved.name() + "'. bin/kompile activates it on the next run.");
                }
                case KIND_CONTEXTUAL_INTELLIGENCE -> {
                    int stagedCount = InstallContextualIntelligence.installLocalArtifact(downloaded, normInstall);
                    out.put("installedFiles", stagedCount);
                    out.put("message", "Installed contextual-intelligence (" + stagedCount
                            + " file(s)) from source '" + resolved.name()
                            + "'. Launch with `kompile web --app contextual-intelligence`.");
                }
                case KIND_CODING_TOOLS -> {
                    int stagedCount = InstallCodingTools.installLocalArtifact(downloaded, normInstall);
                    out.put("installedFiles", stagedCount);
                    out.put("message", "Installed coding-tools (" + stagedCount
                            + " file(s)) from source '" + resolved.name()
                            + "'. Launch with `kompile web --app coding-tools`.");
                }
                case KIND_KOURIER -> {
                    int stagedCount = InstallKourier.installLocalArtifact(downloaded, normInstall);
                    out.put("installedFiles", stagedCount);
                    out.put("message", "Installed kourier (" + stagedCount
                            + " file(s)) from source '" + resolved.name()
                            + "'. Launch with `kompile web --app kourier`.");
                }
                case KIND_BACKEND_LIBS -> {
                    String targetBackend = !isBlankOrAny(chosen.backend()) ? chosen.backend() : effectiveBackend;
                    int stagedCount = installBackendLibsArtifact(downloaded, normInstall, targetBackend);
                    ai.kompile.cli.main.models.LocalModelManagerService.recycleServersForConfigChange(normInstall, null);
                    if (!normHome.equals(normInstall)) {
                        ai.kompile.cli.main.models.LocalModelManagerService.recycleServersForConfigChange(normHome, null);
                    }
                    out.put("installedFiles", stagedCount);
                    out.put("message", "Installed " + stagedCount + " backend library file(s) into lib/backends/"
                            + targetBackend + " from source '" + resolved.name() + "'.");
                }
                case KIND_EXTENSION -> {
                    ProcessExtensionStore.InstalledExtension installed = installExtensionZip(
                            downloaded, normHome, replace, actualSha);
                    out.put("extensionId", installed.manifest().id());
                    out.put("extensionVersion", installed.manifest().version());
                    out.put("message", "Installed extension " + installed.manifest().id() + " "
                            + installed.manifest().version() + " from source '" + resolved.name()
                            + "'; available in new sessions.");
                }
                case KIND_DISTRIBUTION -> {
                    int rc = installDistributionArchive(downloaded, normInstall, chosen);
                    if (rc != 0) {
                        throw new IOException("Distribution installer exited with status " + rc);
                    }
                    out.put("message", "Installed distribution archive '" + chosen.id()
                            + "' from source '" + resolved.name() + "' into " + normInstall + ".");
                }
                default -> throw new IOException("Unsupported artifact kind: " + chosen.kind());
            }
            return out;
        } finally {
            deleteTreeQuietly(stagingDir);
        }
    }

    /**
     * Publishes a local runtime JAR, backend library archive/JAR, extension ZIP, or distribution archive
     * (+ {@code .sha256} sidecar) into a writable {@code blob-store} (S3/R2/MinIO/filesystem/HTTP) or {@code local-dir} source.
     */
    public static ObjectNode publishToSource(Path kompileHome,
                                             String sourceName,
                                             Path localFile,
                                             String kindRaw,
                                             String version,
                                             String name,
                                             String platform,
                                             String backend,
                                             boolean dryRun) throws IOException {
        Path normHome = SafePaths.resolveTrustedPrefix(kompileHome);
        if (localFile == null || !Files.isRegularFile(localFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Local artifact file not found: " + localFile);
        }
        String kind = normalizeKind(kindRaw);
        if ("all".equals(kind)) {
            throw new IllegalArgumentException("Specify --kind local-runtime|backend-libs|extension|distribution");
        }
        ResolvedSource resolved = resolveSource(normHome, sourceName);
        if (!resolved.writable()) {
            throw new IOException("Source '" + sourceName + "' is read-only and cannot accept published artifacts.");
        }
        if (HarnessSourceConfig.TYPE_GITHUB_RELEASES.equals(resolved.type())) {
            throw new IOException("Publishing directly to github-releases is not supported; publish to an S3/blob-store or local-dir source, or upload via `gh release upload`.");
        }

        String fileName = localFile.getFileName().toString();
        String ver = (version != null && !version.isBlank()) ? version.trim() : "0.1.0-SNAPSHOT";
        String pkgName = (name != null && !name.isBlank()) ? name.trim() : stripArchiveExt(fileName);
        String plat = (platform != null && !platform.isBlank()) ? platform.trim() : RemoteInstallProbe.currentPlatform();
        String back = (backend != null && !backend.isBlank()) ? backend.trim() : RemoteInstallProbe.detectLocalHardwareBackend();

        String relKey = switch (kind) {
            case KIND_EXTENSION -> "extensions/" + sanitizeSeg(pkgName) + "/" + sanitizeSeg(ver) + "/" + fileName;
            case KIND_BACKEND_LIBS -> "backends/" + sanitizeSeg(plat) + "/" + sanitizeSeg(back) + "/" + fileName;
            case KIND_LOCAL_RUNTIME -> "releases/" + sanitizeSeg(ver) + "/" + sanitizeSeg(plat) + "/" + sanitizeSeg(back) + "/" + fileName;
            case KIND_CONTEXTUAL_INTELLIGENCE, KIND_CODING_TOOLS -> "releases/" + sanitizeSeg(ver) + "/any/" + fileName;
            default -> "releases/" + sanitizeSeg(ver) + "/" + fileName;
        };
        String fullKey = resolved.prefix().isEmpty() ? relKey : resolved.prefix() + "/" + relKey;
        String shaKey = fullKey + ".sha256";
        String sha256 = ArchiveBlobStore.sha256File(localFile);
        long size = Files.size(localFile);

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("dryRun", dryRun);
        out.put("source", resolved.name());
        out.put("sourceType", resolved.type());
        out.put("kind", kind);
        out.put("key", fullKey);
        out.put("sha256Key", shaKey);
        out.put("sha256", sha256);
        out.put("sizeBytes", size);

        if (dryRun) {
            out.put("message", "Preview: would publish " + fileName + " (" + size + " bytes) to " + resolved.name() + " at " + fullKey);
            return out;
        }

        Path staging = createStagingDir(normHome);
        try {
            Path shaFile = staging.resolve(fileName + ".sha256");
            Files.writeString(shaFile, sha256 + "  " + fileName + "\n", StandardCharsets.UTF_8);

            if (HarnessSourceConfig.TYPE_BLOB_STORE.equals(resolved.type())) {
                try (ArchiveBlobStore store = openBlobStore(normHome, resolved)) {
                    store.put(fullKey, localFile, sha256);
                    store.put(shaKey, shaFile, null);
                }
            } else if (HarnessSourceConfig.TYPE_LOCAL_DIR.equals(resolved.type())) {
                Path root = SafePaths.resolveTrustedPrefix(Path.of(expandTilde(resolved.ref())));
                Path dest = root.resolve(fullKey).normalize();
                if (!dest.startsWith(root)) {
                    throw new IOException("Publish destination escapes local-dir source root.");
                }
                Files.createDirectories(dest.getParent());
                Files.copy(localFile, dest, StandardCopyOption.REPLACE_EXISTING);
                Files.copy(shaFile, root.resolve(shaKey).normalize(), StandardCopyOption.REPLACE_EXISTING);
            } else {
                throw new IOException("Unsupported writable source type for publish: " + resolved.type());
            }
            out.put("message", "Published " + fileName + " to source '" + resolved.name() + "' (" + fullKey + ", sha256=" + sha256.substring(0, 12) + "…)");
            return out;
        } finally {
            deleteTreeQuietly(staging);
        }
    }

    public static String formatCatalogText(ObjectNode catalog) {
        StringBuilder sb = new StringBuilder();
        sb.append("Artifact & Extension Catalog — ").append(catalog.path("source").asText())
                .append(" (").append(catalog.path("sourceType").asText())
                .append(" · ").append(catalog.path("sourceRef").asText()).append(")\n");
        sb.append("Host: ").append(catalog.path("localPlatform").asText())
                .append(" · backend=").append(catalog.path("localBackendProfile").asText())
                .append(" · items=").append(catalog.path("count").asInt(0)).append("\n");
        JsonNode items = catalog.path("items");
        if (!items.isArray() || items.isEmpty()) {
            sb.append("  (No installable runtimes, backend libraries, distributions, or extensions discovered.)\n");
            return sb.toString();
        }
        for (JsonNode item : items) {
            boolean compat = item.path("compatible").asBoolean(false);
            sb.append(compat ? "  [ok] " : "  [--] ")
                    .append("[").append(item.path("kind").asText()).append("] ")
                    .append(item.path("id").asText())
                    .append("  (").append(item.path("platform").asText("any"))
                    .append(" / ").append(item.path("backend").asText("any"))
                    .append(", ").append(formatBytes(item.path("sizeBytes").asLong(0L))).append(")\n");
        }
        return sb.toString();
    }

    // ── Source Resolution & Scanning ────────────────────────────────────────

    private static ResolvedSource resolveSource(Path kompileHome, String sourceName) throws IOException {
        if (sourceName == null || sourceName.isBlank()) {
            throw new IllegalArgumentException("Source name is required.");
        }
        String trimmed = sourceName.trim();
        HarnessSourceConfig srcCfg = HarnessSourceConfig.load(kompileHome);
        HarnessSourceConfig.SourceEntry srcEntry = srcCfg.sources.get(trimmed);
        if (srcEntry != null) {
            if (!srcEntry.enabled) {
                throw new IllegalArgumentException("Source '" + trimmed + "' is currently disabled.");
            }
            String normType = HarnessSourceConfig.normalizeType(srcEntry.type);
            String prefix = normalizePrefix(srcEntry.prefix);
            return new ResolvedSource(trimmed, normType, srcEntry.ref == null ? "" : srcEntry.ref.trim(),
                    prefix, srcEntry.allowsWrite(), srcEntry, null);
        }
        // Fallback: allow passing a configured blob-store name directly even if not attached in sources.json.
        BlobStoreConfig blobCfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
        BlobStoreConfig.StoreEntry blobEntry = blobCfg.stores.get(trimmed);
        if (blobEntry != null) {
            return new ResolvedSource(trimmed, HarnessSourceConfig.TYPE_BLOB_STORE, trimmed,
                    normalizePrefix(blobEntry.prefix), !blobEntry.readOnly, null, blobEntry);
        }
        throw new IllegalArgumentException("Unknown source or blob store: '" + trimmed
                + "'. Add one with `kompile sources add` or `kompile blob-store add`.");
    }

    private static ArchiveBlobStore openBlobStore(Path kompileHome, ResolvedSource resolved) throws IOException {
        BlobStoreConfig blobCfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
        BlobStoreConfig.StoreEntry storeEntry = resolved.directBlobEntry() != null
                ? resolved.directBlobEntry()
                : blobCfg.stores.get(resolved.ref());
        if (storeEntry == null) {
            throw new IOException("Blob store '" + resolved.ref() + "' not found in blob-store.json.");
        }
        return new BlobStoreRegistry(kompileHome).open(resolved.ref(), storeEntry);
    }

    private static List<ArtifactEntry> scanBlobStore(Path kompileHome,
                                                     ResolvedSource resolved,
                                                     RemoteInstallProbe localProbe) throws IOException {
        Map<String, ArtifactEntry> byId = new LinkedHashMap<>();
        try (ArchiveBlobStore store = openBlobStore(kompileHome, resolved)) {
            String prefix = resolved.prefix().isEmpty() ? "" : resolved.prefix() + "/";
            // 1. Optional catalog.json manifest
            for (String manifestKey : List.of(prefix + "catalog.json", prefix + "artifacts/catalog.json")) {
                if (store.head(manifestKey).isPresent()) {
                    Path tmp = createStagingDir(kompileHome);
                    try {
                        Path localManifest = tmp.resolve("catalog.json");
                        store.get(manifestKey, localManifest);
                        parseManifestJson(Files.readString(localManifest, StandardCharsets.UTF_8),
                                prefix, "blob-store", localProbe, byId);
                    } finally {
                        deleteTreeQuietly(tmp);
                    }
                }
            }

            // 2. Auto-discover standard layout (releases/, backends/, extensions/)
            List<ArchiveBlobStore.BlobMeta> metas = store.list(prefix);
            Map<String, String> shaSidecars = new HashMap<>();
            for (ArchiveBlobStore.BlobMeta meta : metas) {
                if (meta.key().endsWith(".sha256")) {
                    shaSidecars.put(meta.key().substring(0, meta.key().length() - 7), meta.key());
                }
            }
            for (ArchiveBlobStore.BlobMeta meta : metas) {
                String key = meta.key();
                String relKey = !prefix.isEmpty() && key.startsWith(prefix) ? key.substring(prefix.length()) : key;
                if (byId.containsKey(relKey) || byId.containsKey(key)) continue;
                ArtifactEntry classified = classifyKey(relKey, key, meta.size(),
                        shaSidecars.get(key), "blob-store",
                        meta.lastModified() != null ? meta.lastModified().toString() : "",
                        localProbe.platform(), localProbe.effectiveBackend());
                if (classified != null) {
                    byId.put(classified.id(), classified);
                }
            }
        }
        return new ArrayList<>(byId.values());
    }

    private static List<ArtifactEntry> scanLocalDir(ResolvedSource resolved,
                                                    RemoteInstallProbe localProbe) throws IOException {
        Path root = SafePaths.resolveTrustedPrefix(Path.of(expandTilde(resolved.ref())));
        if (!resolved.prefix().isEmpty()) {
            root = root.resolve(resolved.prefix()).normalize();
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        Map<String, ArtifactEntry> byId = new LinkedHashMap<>();
        Path manifestFile = root.resolve("catalog.json");
        if (Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
            parseManifestJson(Files.readString(manifestFile, StandardCharsets.UTF_8),
                    "", "local-dir", localProbe, byId);
        }
        Map<String, String> shaSidecars = new HashMap<>();
        List<Path> regularFiles = new ArrayList<>();
        Path scanRoot = root;
        try (Stream<Path> walk = Files.walk(scanRoot, 6)) {
            walk.filter(p -> !Files.isSymbolicLink(p) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .limit(2000)
                    .forEach(p -> {
                        String rel = scanRoot.relativize(p).toString().replace('\\', '/');
                        if (rel.endsWith(".sha256")) {
                            shaSidecars.put(rel.substring(0, rel.length() - 7), rel);
                        } else {
                            regularFiles.add(p);
                        }
                    });
        }
        for (Path file : regularFiles) {
            String rel = root.relativize(file).toString().replace('\\', '/');
            if (byId.containsKey(rel)) continue;
            long size = Files.size(file);
            String mod = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant().toString();
            ArtifactEntry entry = classifyKey(rel, rel, size, shaSidecars.get(rel), "local-dir", mod,
                    localProbe.platform(), localProbe.effectiveBackend());
            if (entry != null) {
                byId.put(entry.id(), entry);
            }
        }
        return new ArrayList<>(byId.values());
    }

    private static List<ArtifactEntry> scanGitHubReleases(String repo,
                                                          String localPlatform,
                                                          String localBackend) throws IOException {
        String apiBase = System.getProperty(GITHUB_API_BASE_PROP, DEFAULT_GITHUB_API_BASE);
        if (apiBase.endsWith("/")) apiBase = apiBase.substring(0, apiBase.length() - 1);
        URI uri = URI.create(apiBase + "/repos/" + repo + "/releases?per_page=15");
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(25))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "kompile-cli")
                .GET();
        String token = githubToken();
        if (token != null && !token.isBlank()) {
            req.header("Authorization", "Bearer " + token.trim());
        }
        HttpResponse<String> resp;
        try {
            resp = client.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted querying GitHub Releases for " + repo, e);
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("GitHub Releases API returned HTTP " + resp.statusCode() + " for " + repo);
        }
        JsonNode root = MAPPER.readTree(resp.body());
        if (root == null || !root.isArray()) {
            return List.of();
        }
        List<ArtifactEntry> out = new ArrayList<>();
        for (JsonNode release : root) {
            if (release.path("draft").asBoolean(false)) continue;
            String tag = release.path("tag_name").asText("").trim();
            String ver = tag.startsWith("v") ? tag.substring(1) : tag;
            String publishedAt = release.path("published_at").asText("");
            JsonNode assets = release.path("assets");
            if (!assets.isArray()) continue;

            Map<String, String> shaUrls = new HashMap<>();
            for (JsonNode asset : assets) {
                String aName = asset.path("name").asText("");
                String url = asset.path("browser_download_url").asText("");
                if (aName.endsWith(".sha256") && !url.isBlank()) {
                    shaUrls.put(aName.substring(0, aName.length() - 7), url);
                }
            }
            for (JsonNode asset : assets) {
                String aName = asset.path("name").asText("");
                String url = asset.path("browser_download_url").asText("");
                long size = asset.path("size").asLong(0L);
                if (aName.isBlank() || url.isBlank() || aName.endsWith(".sha256")) continue;
                String syntheticRel = classifyGitHubSyntheticKey(aName, ver);
                if (syntheticRel == null) continue;
                ArtifactEntry entry = classifyKey(syntheticRel, url, size, shaUrls.get(aName), "https",
                        publishedAt, localPlatform, localBackend);
                if (entry != null) {
                    String ghId = (tag.isBlank() ? "latest" : tag) + "/" + aName;
                    out.add(new ArtifactEntry(
                            ghId, entry.kind(), entry.name(),
                            !ver.isBlank() ? ver : entry.version(),
                            entry.platform(), entry.backend(),
                            entry.sizeBytes(), entry.sha256(), entry.sha256Ref(),
                            entry.downloadRef(), entry.transport(), entry.modifiedAt(),
                            release.path("name").asText(""), entry.compatible()));
                }
            }
        }
        return out;
    }

    private static String classifyGitHubSyntheticKey(String assetName, String version) {
        String lower = assetName.toLowerCase(Locale.ROOT);
        if (lower.startsWith("kompile-dist-") && (lower.endsWith(".zip") || lower.endsWith(".tar.gz") || lower.endsWith(".jar"))) {
            return "releases/" + (version.isBlank() ? "latest" : version) + "/" + assetName;
        }
        if (lower.startsWith("kompile-local-runtime") && lower.endsWith(".jar")) {
            return "releases/" + (version.isBlank() ? "latest" : version) + "/" + assetName;
        }
        if (lower.endsWith(".zip")) {
            String base = stripArchiveExt(assetName);
            String extName = base.replaceFirst("(?i)^kompile-(?:extension|plugin)-", "")
                    .replaceFirst("(?i)-v?[0-9]+\\.[0-9]+(?:\\.[0-9]+)?(?:-[0-9A-Za-z._-]+)?$", "");
            if (extName.isBlank()) extName = base;
            return "extensions/" + extName + "/" + (version.isBlank() ? "latest" : version) + "/" + assetName;
        }
        return null;
    }

    private static void parseManifestJson(String json,
                                          String prefix,
                                          String transport,
                                          RemoteInstallProbe localProbe,
                                          Map<String, ArtifactEntry> out) {
        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode arr = root.isArray() ? root : root.path("items");
            if (!arr.isArray()) return;
            for (JsonNode n : arr) {
                String id = n.path("id").asText("").trim();
                String kindRaw = n.path("kind").asText("").trim();
                String key = n.path("key").asText(n.path("url").asText(id)).trim();
                if (id.isEmpty() || kindRaw.isEmpty() || key.isEmpty()) continue;
                String kind = normalizeKind(kindRaw);
                if ("all".equals(kind)) continue;
                String name = n.path("name").asText(stripArchiveExt(leafName(id)));
                String version = n.path("version").asText("0.1.0");
                String platform = n.path("platform").asText("any");
                String backend = n.path("backend").asText("any");
                long size = n.path("sizeBytes").asLong(n.path("size").asLong(0L));
                String sha = n.path("sha256").asText("");
                String downloadRef = "blob-store".equals(transport) && !prefix.isEmpty() && !key.startsWith(prefix)
                        ? prefix + key : key;
                boolean compat = isCompatible(kind, platform, backend, localProbe.platform(), localProbe.effectiveBackend());
                out.put(id, new ArtifactEntry(
                        id, kind, name, version, platform, backend, size,
                        sha, null, downloadRef, transport,
                        n.path("modifiedAt").asText(""), n.path("description").asText(""), compat));
            }
        } catch (Exception ignored) {
            // Malformed optional manifest falls back to directory auto-discovery.
        }
    }

    static ArtifactEntry classifyKey(String relKey,
                                     String downloadRef,
                                     long sizeBytes,
                                     String sha256Ref,
                                     String transport,
                                     String modifiedAt,
                                     String localPlatform,
                                     String localBackend) {
        if (relKey == null || relKey.isBlank()) return null;
        String fileName = leafName(relKey);
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sha256") || lower.equals("catalog.json")) return null;

        // 1. Standard kompile-dist-<ver>-<variant>-<platform>[-<backend>].zip|tar.gz
        Matcher m = DIST_ARCHIVE_PATTERN.matcher(fileName);
        if (m.matches()) {
            String ver = m.group(1);
            String variant = m.group(2);
            String plat = m.group(3);
            String back = m.group(4) != null ? m.group(4) : ("any".equals(plat) ? "any" : "cpu");
            String kind = switch (variant) {
                case "local-runtime" -> KIND_LOCAL_RUNTIME;
                case "contextual-intelligence" -> KIND_CONTEXTUAL_INTELLIGENCE;
                case "coding-tools" -> KIND_CODING_TOOLS;
                case "kourier" -> KIND_KOURIER;
                case "crawl-manager" -> KIND_CRAWL_MANAGER;
                case "model-staging" -> KIND_MODEL_STAGING;
                case "pipeline-serving" -> KIND_PIPELINE_SERVING;
                default -> KIND_DISTRIBUTION;
            };
            boolean compat = isCompatible(kind, plat, back, localPlatform, localBackend);
            return new ArtifactEntry(relKey, kind, variant, ver, plat, back, sizeBytes,
                    "", sha256Ref, downloadRef, transport, modifiedAt, "", compat);
        }

        // 1b. Direct kompile-contextual-intelligence*.jar under releases/<ver>/
        if ((lower.startsWith("kompile-contextual-intelligence")
                || lower.startsWith("kompile-app-contextual-intelligence")) && lower.endsWith(".jar")) {
            String ver = extractSegment(relKey, "releases/", 0, "0.1.0-SNAPSHOT");
            return new ArtifactEntry(relKey, KIND_CONTEXTUAL_INTELLIGENCE, "contextual-intelligence", ver,
                    "any", "any", sizeBytes, "", sha256Ref, downloadRef, transport, modifiedAt, "", true);
        }

        // 1c. Direct kompile-coding-tools*.jar under releases/<ver>/
        if ((lower.startsWith("kompile-coding-tools")
                || lower.startsWith("kompile-app-coding-tools")) && lower.endsWith(".jar")) {
            String ver = extractSegment(relKey, "releases/", 0, "0.1.0-SNAPSHOT");
            return new ArtifactEntry(relKey, KIND_CODING_TOOLS, "coding-tools", ver,
                    "any", "any", sizeBytes, "", sha256Ref, downloadRef, transport, modifiedAt, "", true);
        }

        // 1d. Direct kompile-kourier*.jar under releases/<ver>/
        if ((lower.startsWith("kompile-kourier")
                || lower.startsWith("kompile-app-kourier")) && lower.endsWith(".jar")) {
            String ver = extractSegment(relKey, "releases/", 0, "0.1.0-SNAPSHOT");
            return new ArtifactEntry(relKey, KIND_KOURIER, "kourier", ver,
                    "any", "any", sizeBytes, "", sha256Ref, downloadRef, transport, modifiedAt, "", true);
        }

        // 2. Direct kompile-local-runtime*.jar under releases/<ver>[/<platform>/<backend>]/
        if (lower.startsWith("kompile-local-runtime") && lower.endsWith(".jar")) {
            String ver = extractSegment(relKey, "releases/", 0, "0.1.0-SNAPSHOT");
            String plat = "any";
            String back = inferBackendFromName(lower, "any");
            if (relKey.startsWith("releases/")) {
                String[] segs = relKey.split("/");
                if (segs.length >= 5) {
                    ver = segs[1];
                    plat = segs[2];
                    back = segs[3];
                }
            }
            if ("any".equals(plat)) {
                plat = inferPlatformFromName(lower, "any");
            }
            boolean compat = isCompatible(KIND_LOCAL_RUNTIME, plat, back, localPlatform, localBackend);
            return new ArtifactEntry(relKey, KIND_LOCAL_RUNTIME, "local-runtime", ver, plat, back, sizeBytes,
                    "", sha256Ref, downloadRef, transport, modifiedAt, "", compat);
        }

        // 3. Backend libraries under backends/<platform>/<backend>/*
        if (relKey.startsWith("backends/")) {
            String[] segs = relKey.split("/");
            if (segs.length >= 4 && (lower.endsWith(".zip") || hasBackendLibExt(lower))) {
                String plat = segs[1];
                String back = segs[2];
                boolean compat = isCompatible(KIND_BACKEND_LIBS, plat, back, localPlatform, localBackend);
                return new ArtifactEntry(relKey, KIND_BACKEND_LIBS, stripArchiveExt(fileName), back, plat, back,
                        sizeBytes, "", sha256Ref, downloadRef, transport, modifiedAt, "", compat);
            }
        }

        // 4. Packaged .zip extensions under extensions/
        if (relKey.startsWith("extensions/") && lower.endsWith(".zip")) {
            String[] segs = relKey.split("/");
            String extName = segs.length >= 3 ? segs[1] : stripArchiveExt(fileName);
            String ver = segs.length >= 4 ? segs[2] : "latest";
            return new ArtifactEntry(relKey, KIND_EXTENSION, extName, ver, "any", "any",
                    sizeBytes, "", sha256Ref, downloadRef, transport, modifiedAt, "", true);
        }

        return null;
    }

    private static boolean isCompatible(String kind, String platform, String backend,
                                        String localPlatform, String localBackend) {
        if (KIND_EXTENSION.equals(kind)) return true;
        boolean platOk = isBlankOrAny(platform) || platform.equalsIgnoreCase(localPlatform);
        boolean backOk = isBackendCompatible(backend, localBackend);
        return platOk && backOk;
    }

    private static boolean isBackendCompatible(String artifactBackend, String targetBackend) {
        if (isBlankOrAny(artifactBackend)) {
            return true;
        }
        if (artifactBackend.equalsIgnoreCase(targetBackend)) {
            return true;
        }
        // CPU fallback runtimes/libraries are always runnable on hosts with the same OS/arch.
        return "cpu".equalsIgnoreCase(artifactBackend.trim());
    }

    private static void verifyDownloadedBinary(Path downloaded, String kind, String expectedPlatform) throws IOException {
        String lower = downloaded.getFileName().toString().toLowerCase(Locale.ROOT);
        switch (kind) {
            case KIND_LOCAL_RUNTIME, KIND_DISTRIBUTION -> {
                if (lower.endsWith(".jar") || lower.endsWith(".zip")) {
                    NativeBinaryVerifier.verifyArchiveNativeEntries(downloaded, expectedPlatform);
                }
            }
            case KIND_BACKEND_LIBS -> {
                if (lower.endsWith(".zip") || lower.endsWith(".jar")) {
                    NativeBinaryVerifier.verifyArchiveNativeEntries(downloaded, expectedPlatform);
                } else if (NativeBinaryVerifier.isNativeSharedLibraryName(lower)) {
                    NativeBinaryVerifier.verifyNativeFile(downloaded, expectedPlatform);
                }
            }
            default -> {
            }
        }
    }

    private static ArtifactEntry pickEntry(List<ArtifactEntry> entries,
                                           String artifactRef,
                                           String kindHint,
                                           String localPlatform,
                                           String effectiveBackend) {
        if (entries.isEmpty()) return null;
        if (artifactRef != null && !artifactRef.isBlank()) {
            String needle = artifactRef.trim();
            // Exact ID match first
            for (ArtifactEntry e : entries) {
                if (e.id().equals(needle) && ("all".equals(kindHint) || kindHint.equals(e.kind()))) {
                    return e;
                }
            }
            // Exact filename or name match (preferring compatible)
            List<ArtifactEntry> nameMatches = entries.stream()
                    .filter(e -> ("all".equals(kindHint) || kindHint.equals(e.kind()))
                            && (e.name().equalsIgnoreCase(needle)
                            || leafName(e.id()).equalsIgnoreCase(needle)))
                    .sorted(Comparator.comparing((ArtifactEntry e) ->
                                    isCompatible(e.kind(), e.platform(), e.backend(), localPlatform, effectiveBackend))
                            .reversed()
                            .thenComparing(ArtifactEntry::version, Comparator.reverseOrder()))
                    .toList();
            if (!nameMatches.isEmpty()) return nameMatches.get(0);
            String lowerNeedle = needle.toLowerCase(Locale.ROOT);
            List<ArtifactEntry> partialMatches = entries.stream()
                    .filter(e -> ("all".equals(kindHint) || kindHint.equals(e.kind()))
                            && (e.name().toLowerCase(Locale.ROOT).contains(lowerNeedle)
                            || leafName(e.id()).toLowerCase(Locale.ROOT).contains(lowerNeedle)))
                    .sorted(Comparator.comparing((ArtifactEntry e) ->
                                    isCompatible(e.kind(), e.platform(), e.backend(), localPlatform, effectiveBackend))
                            .reversed()
                            .thenComparing(ArtifactEntry::version, Comparator.reverseOrder()))
                    .toList();
            if (!partialMatches.isEmpty()) return partialMatches.get(0);
            return null;
        }
        // Auto-select best compatible entry for kindHint + effectiveBackend
        if ("all".equals(kindHint)) return null;
        return entries.stream()
                .filter(e -> kindHint.equals(e.kind())
                        && isCompatible(e.kind(), e.platform(), e.backend(), localPlatform, effectiveBackend))
                .sorted(Comparator.comparing((ArtifactEntry e) -> e.backend().equalsIgnoreCase(effectiveBackend)).reversed()
                        .thenComparing(ArtifactEntry::version, Comparator.reverseOrder()))
                .findFirst()
                .orElse(null);
    }

    // ── Download & Install Helpers ──────────────────────────────────────────

    private static void downloadEntry(Path kompileHome,
                                      ResolvedSource resolved,
                                      ArtifactEntry entry,
                                      Path destination) throws IOException, InterruptedException {
        switch (entry.transport()) {
            case "blob-store" -> {
                try (ArchiveBlobStore store = openBlobStore(kompileHome, resolved)) {
                    store.get(entry.downloadRef(), destination);
                }
            }
            case "local-dir" -> {
                Path root = SafePaths.resolveTrustedPrefix(Path.of(expandTilde(resolved.ref())));
                if (!resolved.prefix().isEmpty()) {
                    root = root.resolve(resolved.prefix()).normalize();
                }
                Path src = root.resolve(entry.downloadRef()).normalize();
                if (!src.startsWith(root) || Files.isSymbolicLink(src) || !Files.isRegularFile(src, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Refusing to read unsafe local-dir artifact: " + entry.downloadRef());
                }
                Files.copy(src, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            case "https" -> downloadHttps(URI.create(entry.downloadRef()), destination);
            default -> throw new IOException("Unsupported artifact transport: " + entry.transport());
        }
    }

    private static String resolveExpectedSha256(Path kompileHome,
                                                ResolvedSource resolved,
                                                ArtifactEntry entry,
                                                Path stagingDir) {
        if (entry.sha256() != null && SHA256_HEX.matcher(entry.sha256().trim()).matches()) {
            return entry.sha256().trim().toLowerCase(Locale.ROOT);
        }
        if (entry.sha256Ref() == null || entry.sha256Ref().isBlank()) {
            return null;
        }
        try {
            Path shaTmp = stagingDir.resolve("expected.sha256");
            ArtifactEntry shaEntry = new ArtifactEntry(
                    entry.id() + ".sha256", entry.kind(), entry.name(), entry.version(),
                    entry.platform(), entry.backend(), 0L, "", null, entry.sha256Ref(),
                    entry.transport(), "", "", true);
            downloadEntry(kompileHome, resolved, shaEntry, shaTmp);
            String text = Files.readString(shaTmp, StandardCharsets.UTF_8).trim();
            String firstToken = text.split("\\s+")[0];
            return SHA256_HEX.matcher(firstToken).matches() ? firstToken.toLowerCase(Locale.ROOT) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void downloadHttps(URI uri, Path dest) throws IOException, InterruptedException {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !isLocalTestHttp(uri)) {
            throw new IOException("Refusing non-HTTPS artifact download URL: " + uri);
        }
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMinutes(10))
                .header("User-Agent", "kompile-cli")
                .GET();
        String token = uri.getHost() != null && uri.getHost().contains("github") ? githubToken() : null;
        if (token != null && !token.isBlank()) {
            req.header("Authorization", "Bearer " + token.trim());
        }
        HttpResponse<Path> resp = client.send(req.build(), HttpResponse.BodyHandlers.ofFile(dest));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            Files.deleteIfExists(dest);
            throw new IOException("Failed to download " + uri + " (HTTP " + resp.statusCode() + ")");
        }
    }

    private static boolean isLocalTestHttp(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        return "http".equals(scheme)
                && ("127.0.0.1".equals(host) || "localhost".equals(host))
                && System.getProperty(GITHUB_API_BASE_PROP) != null;
    }

    private static int installBackendLibsArtifact(Path downloaded, Path installRoot, String backend) throws IOException {
        String safeBackend = sanitizeSeg(backend);
        Path targetDir = installRoot.resolve("lib").resolve("backends").resolve(safeBackend);
        Files.createDirectories(targetDir);
        String lower = downloaded.getFileName().toString().toLowerCase(Locale.ROOT);
        int staged = 0;
        if (lower.endsWith(".zip")) {
            try (ZipFile zip = new ZipFile(downloaded.toFile())) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry ze = entries.nextElement();
                    if (ze.isDirectory()) continue;
                    String entryName = ze.getName().replace('\\', '/');
                    if (entryName.contains("..")) throw new IOException("Unsafe zip entry: " + entryName);
                    String leaf = leafName(entryName);
                    if (!hasBackendLibExt(leaf.toLowerCase(Locale.ROOT))) continue;
                    Path dest = targetDir.resolve(leaf).normalize();
                    if (!dest.startsWith(targetDir)) throw new IOException("Zip entry escapes backend dir: " + leaf);
                    Path tmp = Files.createTempFile(targetDir, ".stage-", ".tmp");
                    try (InputStream in = zip.getInputStream(ze)) {
                        Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                        atomicMove(tmp, dest);
                        staged++;
                    } finally {
                        Files.deleteIfExists(tmp);
                    }
                }
            }
        } else if (hasBackendLibExt(lower)) {
            Path dest = targetDir.resolve(downloaded.getFileName().toString()).normalize();
            Path tmp = Files.createTempFile(targetDir, ".stage-", ".tmp");
            try {
                Files.copy(downloaded, tmp, StandardCopyOption.REPLACE_EXISTING);
                atomicMove(tmp, dest);
                staged = 1;
            } finally {
                Files.deleteIfExists(tmp);
            }
        } else {
            throw new IOException("Unsupported backend-libs artifact format: " + downloaded.getFileName());
        }
        if (staged > 0) {
            InstallLocalRuntime.clearBootInfExtracted(installRoot.resolve("lib"));
        }
        return staged;
    }

    private static ProcessExtensionStore.InstalledExtension installExtensionZip(
            Path downloadedZip,
            Path kompileHome,
            boolean replace,
            String expectedSha) throws IOException, InterruptedException {
        try (ProcessExtensionSourceResolver.ResolvedPackage resolved =
                     ProcessExtensionSourceResolver.resolve(downloadedZip.toString(), expectedSha)) {
            Path packageDir = resolved.directory();
            Path manifestPath = packageDir.toAbsolutePath().normalize().resolve("extension.json");
            if (!Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS) || Files.size(manifestPath) > 1_048_576) {
                throw new IllegalArgumentException("A regular extension.json of at most 1 MiB is required in extension package");
            }
            ProcessExtensionManifest manifest;
            try (InputStream in = Files.newInputStream(manifestPath)) {
                manifest = ProcessExtensionManifest.parse(MAPPER.readTree(in));
            }
            ProcessExtensionStore store = new ProcessExtensionStore(kompileHome.resolve("extensions"), MAPPER);
            List<CliExtension> compiled = CliExtensionDiscovery.providers();
            List<CliExtension> proposed = new ArrayList<>(compiled);
            for (var inst : store.installed()) {
                if (!inst.manifest().id().equals(manifest.id())) {
                    proposed.add(new ProcessCliExtension(inst));
                }
            }
            proposed.add(new ProcessCliExtension(new ProcessExtensionStore.InstalledExtension(manifest, packageDir)));
            CliExtensionCatalog catalog = new CliExtensionCatalog(proposed, Set.of());
            return store.install(packageDir, replace,
                    compiled.stream().map(catalog::descriptorOf).toList(), Set.of("extension"));
        }
    }

    private static int installDistributionArchive(Path downloaded, Path installRoot, ArtifactEntry entry) {
        List<String> args = new ArrayList<>(List.of(
                "--variant", entry.name(),
                "--local", downloaded.toString(),
                "--dir", installRoot.toString(),
                "--force"));
        if (!isBlankOrAny(entry.backend())) {
            args.add("--backend");
            args.add(entry.backend());
        }
        if (!entry.version().isBlank()) {
            args.add("--version");
            args.add(entry.version());
        }
        return new CommandLine(new InstallDistribution()).execute(args.toArray(String[]::new));
    }

    private static ObjectNode entryToJson(ArtifactEntry e) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", e.id());
        node.put("kind", e.kind());
        node.put("name", e.name());
        node.put("version", e.version());
        node.put("platform", e.platform());
        node.put("backend", e.backend());
        node.put("sizeBytes", e.sizeBytes());
        boolean hasSha = (e.sha256() != null && !e.sha256().isBlank())
                || (e.sha256Ref() != null && !e.sha256Ref().isBlank());
        node.put("hasSha256", hasSha);
        if (e.sha256() != null && !e.sha256().isBlank()) node.put("sha256", e.sha256());
        if (e.sha256Ref() != null && !e.sha256Ref().isBlank()) node.put("sha256Ref", e.sha256Ref());
        node.put("downloadRef", e.downloadRef());
        node.put("transport", e.transport());
        if (e.modifiedAt() != null && !e.modifiedAt().isBlank()) node.put("modifiedAt", e.modifiedAt());
        if (e.description() != null && !e.description().isBlank()) node.put("description", e.description());
        node.put("compatible", e.compatible());
        return node;
    }

    private static List<ArtifactEntry> parseEntriesFromCatalog(ObjectNode catalog) {
        List<ArtifactEntry> out = new ArrayList<>();
        for (JsonNode n : catalog.path("items")) {
            out.add(new ArtifactEntry(
                    n.path("id").asText(""),
                    n.path("kind").asText(""),
                    n.path("name").asText(""),
                    n.path("version").asText(""),
                    n.path("platform").asText("any"),
                    n.path("backend").asText("any"),
                    n.path("sizeBytes").asLong(0L),
                    n.path("sha256").asText(""),
                    n.path("sha256Ref").asText(""),
                    n.path("downloadRef").asText(""),
                    n.path("transport").asText(""),
                    n.path("modifiedAt").asText(""),
                    n.path("description").asText(""),
                    n.path("compatible").asBoolean(false)));
        }
        return out;
    }

    /** The stored {@code github} credential first, then GITHUB_TOKEN / GH_TOKEN (see {@link GitHubCredentials}). */
    private static String githubToken() throws IOException {
        return GitHubCredentials.resolve(null).map(GitHubCredentials.Token::value).orElse(null);
    }

    private static boolean isBlankOrAny(String v) {
        return v == null || v.isBlank() || "any".equalsIgnoreCase(v.trim()) || "none".equalsIgnoreCase(v.trim());
    }

    private static boolean hasBackendLibExt(String lower) {
        for (String ext : BACKEND_LIB_EXTS) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    private static String inferPlatformFromName(String lower, String fallback) {
        for (String tok : List.of("linux-x86_64", "linux-arm64", "macosx-arm64", "macosx-x86_64", "windows-x86_64", "windows-arm64")) {
            if (lower.contains(tok)) return tok;
        }
        return fallback;
    }

    private static String inferBackendFromName(String lower, String fallback) {
        for (String tok : List.of("cuda-13.1", "cuda-12.9", "cuda-12.6", "zluda-rocm-7.2.4", "zluda", "vulkan", "cpu-avx2", "cpu")) {
            if (lower.contains(tok)) return tok;
        }
        return fallback;
    }

    private static String extractSegment(String key, String prefix, int idx, String fallback) {
        if (!key.startsWith(prefix)) return fallback;
        String[] parts = key.substring(prefix.length()).split("/");
        return parts.length > idx + 1 && !parts[idx].isBlank() ? parts[idx] : fallback;
    }

    private static String normalizePrefix(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String p = raw.trim().replace('\\', '/');
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    private static String leafName(String path) {
        if (path == null) return "";
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String stripArchiveExt(String fileName) {
        if (fileName.endsWith(".tar.gz")) return fileName.substring(0, fileName.length() - 7);
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static String sanitizeSeg(String raw) {
        String clean = raw == null ? "item" : raw.trim().replaceAll("[^A-Za-z0-9._-]", "-");
        return clean.isBlank() ? "item" : clean;
    }

    private static String expandTilde(String raw) {
        if (raw.equals("~")) return System.getProperty("user.home");
        if (raw.startsWith("~/")) return System.getProperty("user.home") + raw.substring(1);
        return raw;
    }

    private static Path createStagingDir(Path kompileHome) throws IOException {
        Path base = kompileHome.resolve("tmp").resolve("artifact-source-" + UUID.randomUUID());
        Files.createDirectories(base);
        return base;
    }

    private static void atomicMove(Path tmp, Path dest) throws IOException {
        try {
            Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTreeQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
