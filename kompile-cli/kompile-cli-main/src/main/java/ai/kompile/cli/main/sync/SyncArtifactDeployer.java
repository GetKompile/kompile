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
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.SafePaths;
import ai.kompile.cli.main.Info;
import ai.kompile.cli.main.install.InstallLocalRuntime;
import ai.kompile.cli.main.install.NativeBinaryVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Plans and deploys Kompile runtime artifacts (launcher script, CLI jars, chat/serving jars)
 * onto an empty or existing local/SSH Kompile install with backend-profile safety, atomic
 * replacement, SHA-256 verification, {@code .boot-inf-extracted} cleanup, and
 * {@code .dist-info.json} updates.
 */
final class SyncArtifactDeployer {

    private static final String DEFAULT_INSTALL_SH_URL =
            "https://raw.githubusercontent.com/GetKompile/kompile/main/install.sh";

    enum Strategy {
        /** Local install artifacts match the target platform and backend (or are lane-agnostic). */
        DIRECT_COPY,
        /** Same OS/arch, different backend: build only the requested modules locally for targetBackend. */
        LOCAL_CROSS_BACKEND_BUILD,
        /** Bootstrap/update the target directly via install.sh for the requested backend/platform. */
        REMOTE_INSTALL_SCRIPT
    }

    record ArtifactSpec(
            String family,
            String relativeDest,
            String repoModule,
            String targetSuffix,
            String repoFallbackPath,
            boolean executable,
            boolean backendCoupled) { }

    record PlannedArtifact(
            ArtifactSpec spec,
            Path localSource) { }

    record DeploymentPlan(
            Strategy strategy,
            String localPlatform,
            String targetPlatform,
            String localBackend,
            String targetBackend,
            List<PlannedArtifact> items,
            boolean bootstrapDirs,
            String reason) {

        boolean hasJarArtifacts() {
            return items.stream().anyMatch(item -> item.spec().relativeDest().startsWith("lib/"));
        }

        boolean includesLauncher() {
            return items.stream().anyMatch(item -> SyncCatalog.ARTIFACT_LAUNCHER.equals(item.spec().family()));
        }
    }

    private static final Map<String, List<ArtifactSpec>> SPECS = buildSpecs();
    private static final Set<String> ALLOWED_RELATIVE_DESTS = buildAllowedRelativeDests();
    private static final Set<String> EXECUTABLE_DESTS = buildExecutableDests();
    private static final int MAX_DYNAMIC_ARTIFACT_FILES = 2048;
    private static final Set<String> ALLOWED_BACKEND_LIB_EXTS = Set.of(
            ".jar", ".so", ".dylib", ".dll", ".properties", ".json");

    record RemoteArtifactFile(
            String family,
            String relativeDest,
            long size,
            boolean executable,
            boolean backendCoupled) { }

    record ArtifactInventory(
            List<RemoteArtifactFile> files,
            List<String> installedFamilies,
            List<String> installedBackends,
            List<String> installedPlugins) {
        static ArtifactInventory empty() {
            return new ArtifactInventory(List.of(), List.of(), List.of(), List.of());
        }
    }

    record PeerProbeResult(
            RemoteInstallProbe probe,
            boolean allowArtifacts,
            ArtifactInventory remoteInventory) { }

    static Set<String> allowedRelativeDests() {
        return ALLOWED_RELATIVE_DESTS;
    }

    static boolean isAllowedRelativeDest(String relativeDest) {
        if (relativeDest == null || relativeDest.isBlank()) {
            return false;
        }
        if (ALLOWED_RELATIVE_DESTS.contains(relativeDest)) {
            return true;
        }
        return isAllowedBackendLibRelativeDest(relativeDest)
                || isAllowedPluginRelativeDest(relativeDest);
    }

    static boolean isAllowedBackendLibRelativeDest(String relativeDest) {
        if (!isSafeRelativeSubpath(relativeDest, "lib/backends/")) {
            return false;
        }
        String lower = relativeDest.toLowerCase(Locale.ROOT);
        for (String ext : ALLOWED_BACKEND_LIB_EXTS) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    static boolean isAllowedPluginRelativeDest(String relativeDest) {
        if (!isSafeRelativeSubpath(relativeDest, "extensions/")) {
            return false;
        }
        String[] parts = relativeDest.split("/");
        for (String part : parts) {
            if (part.startsWith(".stage-") || part.endsWith(".tmp") || part.endsWith(".lock")) {
                return false;
            }
        }
        return true;
    }

    private static boolean isSafeRelativeSubpath(String relativeDest, String requiredPrefix) {
        if (relativeDest == null || !relativeDest.startsWith(requiredPrefix)
                || relativeDest.length() <= requiredPrefix.length()) {
            return false;
        }
        if (relativeDest.contains("\\") || relativeDest.contains("\0") || relativeDest.endsWith("/")) {
            return false;
        }
        String[] segments = relativeDest.split("/");
        int minSegments = requiredPrefix.split("/").length + 1;
        if (segments.length < minSegments || segments.length > 16) {
            return false;
        }
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return false;
            }
            for (int i = 0; i < seg.length(); i++) {
                char c = seg.charAt(i);
                if (c < 0x20 || c == 0x7f) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean isExecutableDest(String relativeDest) {
        return EXECUTABLE_DESTS.contains(relativeDest);
    }

    static boolean isDynamicFamily(String family) {
        return SyncCatalog.ARTIFACT_BACKEND_LIBS.equals(family)
                || SyncCatalog.ARTIFACT_PLUGINS.equals(family);
    }

    /** Scans a local Kompile install root for installed runtime jars, backend libraries, and plugins. */
    static ArtifactInventory scanLocalArtifacts(Path installRoot) {
        if (installRoot == null || !Files.isDirectory(installRoot)) {
            return ArtifactInventory.empty();
        }
        Path root = SafePaths.resolveTrustedPrefix(installRoot);
        List<RemoteArtifactFile> files = new ArrayList<>();
        Set<String> families = new LinkedHashSet<>();
        Set<String> backends = new LinkedHashSet<>();
        Set<String> plugins = new LinkedHashSet<>();

        RemoteInstallProbe probe = RemoteInstallProbe.probeLocal(root);
        boolean isHarnessVariant = "cli-harness".equalsIgnoreCase(probe.installedVariant());
        if (probe.installedBackend() != null && !probe.installedBackend().isBlank()
                && !"none".equalsIgnoreCase(probe.installedBackend())) {
            backends.add(probe.installedBackend());
        }

        Set<String> seenRelative = new LinkedHashSet<>();
        for (Map.Entry<String, List<ArtifactSpec>> entry : SPECS.entrySet()) {
            String family = entry.getKey();
            // Avoid double-reporting lib/kompile-cli.jar as both cli and cli-harness.
            if (SyncCatalog.ARTIFACT_CLI_HARNESS.equals(family) && !isHarnessVariant) {
                continue;
            }
            if (SyncCatalog.ARTIFACT_CLI.equals(family) && isHarnessVariant) {
                continue;
            }
            boolean familyHasFile = false;
            for (ArtifactSpec spec : entry.getValue()) {
                Path candidate = root.resolve(spec.relativeDest());
                if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        long size = Files.size(candidate);
                        if (seenRelative.add(spec.relativeDest())) {
                            files.add(new RemoteArtifactFile(
                                    family,
                                    spec.relativeDest(),
                                    size,
                                    spec.executable() || Files.isExecutable(candidate),
                                    spec.backendCoupled()));
                        }
                        familyHasFile = true;
                    } catch (IOException ignored) { }
                }
            }
            if (familyHasFile) {
                families.add(family);
            }
        }

        // Scan native backend libraries under lib/backends/**
        Path backendsDir = root.resolve("lib").resolve("backends");
        if (Files.isDirectory(backendsDir, LinkOption.NOFOLLOW_LINKS)) {
            List<RemoteArtifactFile> backendFiles = scanDirectoryArtifacts(
                    root, backendsDir, SyncCatalog.ARTIFACT_BACKEND_LIBS, true,
                    SyncArtifactDeployer::isAllowedBackendLibRelativeDest);
            if (!backendFiles.isEmpty()) {
                families.add(SyncCatalog.ARTIFACT_BACKEND_LIBS);
                files.addAll(backendFiles);
                for (RemoteArtifactFile f : backendFiles) {
                    String rest = f.relativeDest().substring("lib/backends/".length());
                    int slash = rest.indexOf('/');
                    if (slash > 0) {
                        backends.add(rest.substring(0, slash));
                    }
                }
            }
        }

        // Scan CLI plugins/extensions under extensions/**
        Path extensionsDir = root.resolve("extensions");
        if (Files.isDirectory(extensionsDir, LinkOption.NOFOLLOW_LINKS)) {
            List<RemoteArtifactFile> pluginFiles = scanDirectoryArtifacts(
                    root, extensionsDir, SyncCatalog.ARTIFACT_PLUGINS, false,
                    SyncArtifactDeployer::isAllowedPluginRelativeDest);
            if (!pluginFiles.isEmpty()) {
                families.add(SyncCatalog.ARTIFACT_PLUGINS);
                files.addAll(pluginFiles);
            }
            discoverInstalledPluginIds(extensionsDir, plugins);
        }

        return new ArtifactInventory(
                List.copyOf(files),
                List.copyOf(families),
                List.copyOf(backends),
                List.copyOf(plugins));
    }

    private static List<RemoteArtifactFile> scanDirectoryArtifacts(
            Path root,
            Path dir,
            String family,
            boolean backendCoupled,
            Predicate<String> allowedPredicate) {
        List<RemoteArtifactFile> found = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dir, 12)) {
            List<Path> sorted = walk
                    .filter(p -> !Files.isSymbolicLink(p) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .sorted(Comparator.naturalOrder())
                    .limit(MAX_DYNAMIC_ARTIFACT_FILES)
                    .toList();
            for (Path file : sorted) {
                if (hasSymlinkParent(root, file)) {
                    continue;
                }
                String rel = root.relativize(file).toString().replace('\\', '/');
                if (!allowedPredicate.test(rel)) {
                    continue;
                }
                try {
                    long size = Files.size(file);
                    boolean executable = !backendCoupled && Files.isExecutable(file);
                    found.add(new RemoteArtifactFile(family, rel, size, executable, backendCoupled));
                } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
        return found;
    }

    private static boolean hasSymlinkParent(Path root, Path target) {
        Path rel = root.relativize(target);
        Path current = root;
        for (int i = 0; i < rel.getNameCount(); i++) {
            current = current.resolve(rel.getName(i));
            if (Files.isSymbolicLink(current)) {
                return true;
            }
        }
        return false;
    }

    private static void discoverInstalledPluginIds(Path extensionsDir, Set<String> plugins) {
        Path registry = extensionsDir.resolve("installed.json");
        if (Files.isRegularFile(registry, LinkOption.NOFOLLOW_LINKS)) {
            try {
                JsonNode node = SyncProtocol.mapper().readTree(registry.toFile());
                if (node != null && node.isObject()) {
                    JsonNode installedNode = node.has("installed") && node.get("installed").isObject()
                            ? node.get("installed") : node;
                    var fields = installedNode.fields();
                    while (fields.hasNext()) {
                        var entry = fields.next();
                        if (entry.getValue().isTextual()) {
                            plugins.add(entry.getKey() + "@" + entry.getValue().asText());
                        }
                    }
                }
            } catch (IOException ignored) { }
        }
        if (plugins.isEmpty()) {
            Path packagesDir = extensionsDir.resolve("packages");
            if (Files.isDirectory(packagesDir, LinkOption.NOFOLLOW_LINKS)) {
                try (Stream<Path> dirs = Files.list(packagesDir)) {
                    dirs.filter(p -> !Files.isSymbolicLink(p) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                            .sorted()
                            .forEach(p -> plugins.add(p.getFileName().toString()));
                } catch (IOException ignored) { }
            }
        }
    }

    private static Set<String> buildAllowedRelativeDests() {
        Set<String> dests = new LinkedHashSet<>();
        for (List<ArtifactSpec> specs : SPECS.values()) {
            for (ArtifactSpec spec : specs) {
                dests.add(spec.relativeDest());
            }
        }
        return Set.copyOf(dests);
    }

    private static Set<String> buildExecutableDests() {
        Set<String> dests = new LinkedHashSet<>();
        for (List<ArtifactSpec> specs : SPECS.values()) {
            for (ArtifactSpec spec : specs) {
                if (spec.executable()) {
                    dests.add(spec.relativeDest());
                }
            }
        }
        return Set.copyOf(dests);
    }

    private static Map<String, List<ArtifactSpec>> buildSpecs() {
        Map<String, List<ArtifactSpec>> m = new LinkedHashMap<>();
        m.put(SyncCatalog.ARTIFACT_LAUNCHER, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_LAUNCHER, "bin/kompile", null, null,
                "kompile-dist/src/main/scripts/kompile.sh", true, false)));
        m.put(SyncCatalog.ARTIFACT_CLI, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_CLI, "lib/kompile-cli.jar",
                "kompile-cli/kompile-cli-main", "-shaded.jar", null, false, true)));
        m.put(SyncCatalog.ARTIFACT_CLI_HARNESS, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_CLI_HARNESS, "lib/kompile-cli.jar",
                "kompile-cli/kompile-cli-harness", "-shaded.jar", null, false, false)));
        m.put(SyncCatalog.ARTIFACT_LOCAL_RUNTIME, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_LOCAL_RUNTIME, "lib/kompile-local-runtime.jar",
                "kompile-cli/kompile-local-runtime", "-shaded.jar", null, false, true)));
        m.put(SyncCatalog.ARTIFACT_AGENT_CLI, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_AGENT_CLI, "lib/kompile-agent.jar",
                "kompile-cli/kompile-agent-cli", "-shaded.jar", null, false, true)));
        m.put(SyncCatalog.ARTIFACT_APP_CLI, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_APP_CLI, "lib/kompile-app-cli.jar",
                "kompile-cli/kompile-app-cli", "-shaded.jar", null, false, true)));
        m.put(SyncCatalog.ARTIFACT_MODEL_CLI, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_MODEL_CLI, "lib/kompile-model.jar",
                "kompile-cli/kompile-model-cli", "-shaded.jar", null, false, true)));
        m.put(SyncCatalog.ARTIFACT_COMPONENT_CLI, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_COMPONENT_CLI, "lib/kompile-component.jar",
                "kompile-cli/kompile-component-cli", ".jar", null, false, true)));
        m.put(SyncCatalog.ARTIFACT_REMOTE_CLI, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_REMOTE_CLI, "lib/kompile-remote.jar",
                "kompile-cli/kompile-cli-remote", "-exec.jar", null, false, false)));
        m.put(SyncCatalog.ARTIFACT_CHAT, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_CHAT, "lib/kompile-chat.jar",
                "kompile-app/kompile-app-parent/kompile-app-chat", "-exec.jar", null, false, true)));
        m.put(SyncCatalog.ARTIFACT_CHAT_HARNESS, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_CHAT_HARNESS, "lib/kompile-chat-harness.jar",
                "kompile-app/kompile-app-parent/kompile-app-chat-harness", "-exec.jar", null, false, false)));
        m.put(SyncCatalog.ARTIFACT_CONTEXTUAL_INTELLIGENCE, List.of(new ArtifactSpec(
                SyncCatalog.ARTIFACT_CONTEXTUAL_INTELLIGENCE, "lib/kompile-contextual-intelligence.jar",
                "kompile-app/kompile-app-parent/kompile-app-contextual-intelligence", "-exec.jar", null, false, false)));
        m.put(SyncCatalog.ARTIFACT_SERVING, List.of(
                new ArtifactSpec(
                        SyncCatalog.ARTIFACT_SERVING, "lib/kompile-model-serving.jar",
                        "kompile-app/kompile-app-parent/kompile-app-subprocess/kompile-app-subprocess-serving",
                        "-exec.jar", null, false, true),
                new ArtifactSpec(
                        SyncCatalog.ARTIFACT_SERVING, "lib/kompile-pipeline-serving.jar",
                        "kompile-app/kompile-data/kompile-pipelines/kompile-pipeline-serving",
                        "-exec.jar", null, false, true)));
        return Map.copyOf(m);
    }

    private SyncArtifactDeployer() { }

    /** Maps a Kompile backend profile token to the Maven nd4j.backend coordinate (mirrors redeploy.sh). */
    static String nd4jBackendFor(String profile) {
        if (profile == null || profile.isBlank() || "cpu".equalsIgnoreCase(profile)
                || profile.toLowerCase(Locale.ROOT).startsWith("cpu-")) {
            return "nd4j-native";
        }
        String lower = profile.toLowerCase(Locale.ROOT);
        if (lower.equals("cuda-12.6")) return "nd4j-cuda-12.6";
        if (lower.equals("cuda-12.9")) return "nd4j-cuda-12.9";
        if (lower.equals("cuda-13.1")) return "nd4j-cuda-13.1";
        if (lower.equals("zluda")) return "nd4j-zluda";
        if (lower.startsWith("zluda-rocm-")) return "nd4j-zluda-12.9";
        if (lower.startsWith("vulkan")) return "nd4j-vulkan";
        if (lower.equals("hexagon")) return "nd4j-hexagon";
        if (lower.equals("tpu")) return "nd4j-tpu";
        throw new IllegalArgumentException("Unsupported backend profile: " + profile
                + " (expected: auto, cpu, cuda-12.6, cuda-12.9, cuda-13.1, vulkan, zluda, zluda-rocm-7.2.4, hexagon, tpu)");
    }

    static List<ArtifactSpec> specsFor(List<String> artifactFamilies) {
        List<ArtifactSpec> result = new ArrayList<>();
        for (String family : artifactFamilies) {
            if (isDynamicFamily(family)) {
                continue;
            }
            List<ArtifactSpec> familySpecs = SPECS.get(family);
            if (familySpecs == null) {
                throw new IllegalArgumentException("Unknown sync artifact family: " + family);
            }
            result.addAll(familySpecs);
        }
        return List.copyOf(result);
    }

    /**
     * Computes a safe artifact deployment plan (push: local -> target), enforcing platform
     * and backend-profile compatibility before any transfer or build runs.
     */
    static DeploymentPlan plan(List<String> artifactFamilies,
                               String requestedBackend,
                               Path localInstallRoot,
                               RemoteInstallProbe localProbe,
                               RemoteInstallProbe targetProbe,
                               Path repoRoot,
                               boolean fromRelease) throws IOException {
        List<ArtifactSpec> fixedSpecs = specsFor(artifactFamilies);
        boolean wantsBackendLibs = artifactFamilies.contains(SyncCatalog.ARTIFACT_BACKEND_LIBS);
        boolean wantsPlugins = artifactFamilies.contains(SyncCatalog.ARTIFACT_PLUGINS);

        String localPlatform = localProbe.platform();
        String targetPlatform = targetProbe.platform();
        String localBackend = localProbe.effectiveBackend();
        String targetBackend = (requestedBackend == null || requestedBackend.isBlank()
                || "auto".equalsIgnoreCase(requestedBackend))
                ? targetProbe.effectiveBackend()
                : requestedBackend.trim();
        // Validate the chosen backend profile token early.
        nd4jBackendFor(targetBackend);

        boolean needsBackendMatch = fixedSpecs.stream().anyMatch(ArtifactSpec::backendCoupled) || wantsBackendLibs;
        boolean platformMatch = localPlatform.equals(targetPlatform);
        boolean backendMatch = localBackend.equalsIgnoreCase(targetBackend);

        if (fromRelease) {
            return new DeploymentPlan(
                    Strategy.REMOTE_INSTALL_SCRIPT, localPlatform, targetPlatform,
                    localBackend, targetBackend,
                    fixedSpecs.stream().map(s -> new PlannedArtifact(s, null)).toList(),
                    targetProbe.emptyInstall(),
                    "Using remote install.sh (--from-release) for " + targetPlatform + "/" + targetBackend);
        }

        // Check if local lib/backends/<targetBackend>/ explicitly hosts backend libs matching targetBackend
        // even when localBackend differs (multi-backend distribution server!).
        List<PlannedArtifact> dynamicItems = new ArrayList<>();
        boolean backendLibsMatchedBySubdir = false;
        if (wantsBackendLibs || wantsPlugins) {
            ArtifactInventory localInv = scanLocalArtifacts(localInstallRoot);
            if (wantsBackendLibs) {
                List<RemoteArtifactFile> matchedLibs = selectBackendLibFiles(localInv.files(), targetBackend, backendMatch);
                if (matchedLibs.isEmpty()) {
                    throw new IOException("No local backend libraries found under "
                            + localInstallRoot.resolve("lib/backends")
                            + " for backend '" + targetBackend + "'"
                            + (localInv.installedBackends().isEmpty() ? "."
                            : " (available local backends: " + String.join(", ", localInv.installedBackends()) + ")."));
                }
                backendLibsMatchedBySubdir = matchedLibs.stream()
                        .allMatch(f -> f.relativeDest().startsWith("lib/backends/" + targetBackend + "/"));
                for (RemoteArtifactFile f : matchedLibs) {
                    ArtifactSpec spec = new ArtifactSpec(
                            SyncCatalog.ARTIFACT_BACKEND_LIBS, f.relativeDest(), null, null, null, f.executable(), true);
                    dynamicItems.add(new PlannedArtifact(spec, SafePaths.resolveTrustedPrefix(localInstallRoot).resolve(f.relativeDest())));
                }
            }
            if (wantsPlugins) {
                List<RemoteArtifactFile> pluginFiles = localInv.files().stream()
                        .filter(f -> SyncCatalog.ARTIFACT_PLUGINS.equals(f.family()))
                        .toList();
                if (pluginFiles.isEmpty()) {
                    throw new IOException("No local CLI plugins/extensions found under "
                            + localInstallRoot.resolve("extensions") + ".");
                }
                for (RemoteArtifactFile f : pluginFiles) {
                    ArtifactSpec spec = new ArtifactSpec(
                            SyncCatalog.ARTIFACT_PLUGINS, f.relativeDest(), null, null, null, f.executable(), false);
                    dynamicItems.add(new PlannedArtifact(spec, SafePaths.resolveTrustedPrefix(localInstallRoot).resolve(f.relativeDest())));
                }
            }
        }

        boolean fixedNeedsBackend = fixedSpecs.stream().anyMatch(ArtifactSpec::backendCoupled);
        boolean directEligible = (!fixedNeedsBackend && (!wantsBackendLibs || (platformMatch && (backendMatch || backendLibsMatchedBySubdir))))
                || (platformMatch && backendMatch);

        if (directEligible) {
            List<PlannedArtifact> items = new ArrayList<>();
            for (ArtifactSpec spec : fixedSpecs) {
                Path source = resolveLocalArtifact(spec, localInstallRoot, repoRoot);
                if (source == null) {
                    throw new IOException("Local artifact missing for '" + spec.family()
                            + "' (" + spec.relativeDest() + ") under " + localInstallRoot
                            + (repoRoot != null ? " or repo " + repoRoot : "")
                            + ". Run ./redeploy.sh or pass --from-release.");
                }
                items.add(new PlannedArtifact(spec, source));
            }
            items.addAll(dynamicItems);
            String reason = needsBackendMatch
                    ? "Local and target match (" + targetPlatform + ", " + targetBackend + "); direct artifact transfer."
                    : "Selected artifacts are backend-agnostic; direct transfer.";
            return new DeploymentPlan(
                    Strategy.DIRECT_COPY, localPlatform, targetPlatform,
                    localBackend, targetBackend, List.copyOf(items),
                    targetProbe.emptyInstall(), reason);
        }

        if (platformMatch && !wantsBackendLibs && repoRoot != null && isKompileRepo(repoRoot)) {
            List<PlannedArtifact> items = new ArrayList<>();
            for (ArtifactSpec s : fixedSpecs) {
                items.add(new PlannedArtifact(s,
                        s.backendCoupled() ? null : resolveLocalArtifact(s, localInstallRoot, repoRoot)));
            }
            items.addAll(dynamicItems);
            return new DeploymentPlan(
                    Strategy.LOCAL_CROSS_BACKEND_BUILD, localPlatform, targetPlatform,
                    localBackend, targetBackend, List.copyOf(items), targetProbe.emptyInstall(),
                    "Backend differs (local=" + localBackend + ", target=" + targetBackend
                            + ") on same platform " + targetPlatform
                            + "; will build selected modules for " + targetBackend + " from " + repoRoot + ".");
        }

        String mismatch = !platformMatch
                ? "Platform mismatch: local is " + localPlatform + " but target is " + targetPlatform
                : "Backend mismatch: local install is '" + localBackend + "' but target requires '" + targetBackend + "'";
        throw new IOException(mismatch + ". Refusing to copy mismatched backend jars. "
                + "Options: pass --from-release to bootstrap the target via install.sh, "
                + (platformMatch ? "pass --from-repo <kompile-repo> to build target-backend jars locally, " : "")
                + "pass --backend " + localBackend + " to override explicitly, "
                + "or select only lane-agnostic artifacts (--artifacts launcher,remote-cli,plugins).");
    }

    /**
     * Plans pulling runtime artifacts, native backend libraries, and/or plugins FROM a paired TLS peer
     * into the local Kompile install root.
     */
    static DeploymentPlan planPullFromPeer(List<String> artifactFamilies,
                                           String requestedBackend,
                                           RemoteInstallProbe localProbe,
                                           PeerProbeResult remoteProbeResult) throws IOException {
        RemoteInstallProbe remoteProbe = remoteProbeResult.probe();
        ArtifactInventory remoteInv = remoteProbeResult.remoteInventory();

        String localPlatform = localProbe.platform();
        String remotePlatform = remoteProbe.platform();
        String localBackend = localProbe.effectiveBackend();
        String remoteBackend = remoteProbe.effectiveBackend();
        boolean explicitBackend = requestedBackend != null && !requestedBackend.isBlank()
                && !"auto".equalsIgnoreCase(requestedBackend);
        String targetBackend = explicitBackend ? requestedBackend.trim() : localBackend;
        nd4jBackendFor(targetBackend);

        boolean needsBackendMatch = artifactFamilies.stream().anyMatch(SyncCatalog::isBackendCoupledArtifact);
        boolean platformMatch = localPlatform.equals(remotePlatform);

        List<PlannedArtifact> items = new ArrayList<>();
        Set<String> seenDest = new LinkedHashSet<>();

        for (String family : artifactFamilies) {
            if (SyncCatalog.ARTIFACT_BACKEND_LIBS.equals(family)) {
                List<RemoteArtifactFile> matchedLibs = selectBackendLibFiles(
                        remoteInv.files(), targetBackend, remoteBackend.equalsIgnoreCase(targetBackend));
                if (matchedLibs.isEmpty()) {
                    throw new IOException("Peer does not have backend libraries for '" + targetBackend
                            + "' (peer backend=" + remoteBackend
                            + (remoteInv.installedBackends().isEmpty() ? ""
                            : ", peer backend libs=" + String.join(", ", remoteInv.installedBackends())) + ").");
                }
                if (!platformMatch) {
                    throw new IOException("Platform mismatch: local is " + localPlatform
                            + " but peer is " + remotePlatform + ". Refusing to pull mismatched native backend libraries.");
                }
                for (RemoteArtifactFile f : matchedLibs) {
                    if (seenDest.add(f.relativeDest())) {
                        ArtifactSpec spec = new ArtifactSpec(
                                SyncCatalog.ARTIFACT_BACKEND_LIBS, f.relativeDest(), null, null, null, f.executable(), true);
                        items.add(new PlannedArtifact(spec, null));
                    }
                }
                continue;
            }
            if (SyncCatalog.ARTIFACT_PLUGINS.equals(family)) {
                List<RemoteArtifactFile> pluginFiles = remoteInv.files().stream()
                        .filter(f -> SyncCatalog.ARTIFACT_PLUGINS.equals(f.family()))
                        .toList();
                if (pluginFiles.isEmpty()) {
                    throw new IOException("Peer does not have any installed CLI plugins/extensions to pull.");
                }
                for (RemoteArtifactFile f : pluginFiles) {
                    if (seenDest.add(f.relativeDest())) {
                        ArtifactSpec spec = new ArtifactSpec(
                                SyncCatalog.ARTIFACT_PLUGINS, f.relativeDest(), null, null, null, f.executable(), false);
                        items.add(new PlannedArtifact(spec, null));
                    }
                }
                continue;
            }

            List<ArtifactSpec> specs = SPECS.get(family);
            if (specs == null) {
                throw new IllegalArgumentException("Unknown sync artifact family: " + family);
            }
            for (ArtifactSpec spec : specs) {
                RemoteArtifactFile remoteFile = remoteInv.files().stream()
                        .filter(f -> spec.relativeDest().equals(f.relativeDest()))
                        .findFirst()
                        .orElse(null);
                if (remoteFile == null) {
                    throw new IOException("Peer does not have artifact '" + family + "' (" + spec.relativeDest() + ")."
                            + (remoteInv.installedFamilies().isEmpty() ? ""
                            : " Available on peer: " + String.join(", ", remoteInv.installedFamilies()) + "."));
                }
                if (spec.backendCoupled()) {
                    if (!platformMatch) {
                        throw new IOException("Platform mismatch: local is " + localPlatform
                                + " but peer is " + remotePlatform
                                + ". Refusing to pull mismatched native runtime '" + family + "'.");
                    }
                    if (!explicitBackend && !remoteBackend.equalsIgnoreCase(localBackend)) {
                        throw new IOException("Backend mismatch: local host is '" + localBackend
                                + "' but peer is '" + remoteBackend + "'. Refusing to pull mismatched '" + family + "'. "
                                + "Pass --backend " + remoteBackend + " to pull explicitly, or pull lane-agnostic artifacts (harness, plugins).");
                    }
                    if (explicitBackend && !remoteBackend.equalsIgnoreCase(targetBackend)) {
                        throw new IOException("Requested backend '" + targetBackend
                                + "' does not match peer backend '" + remoteBackend + "'.");
                    }
                }
                if (seenDest.add(spec.relativeDest())) {
                    ArtifactSpec effective = new ArtifactSpec(
                            family, spec.relativeDest(), spec.repoModule(), spec.targetSuffix(),
                            spec.repoFallbackPath(), remoteFile.executable() || spec.executable(), spec.backendCoupled());
                    items.add(new PlannedArtifact(effective, null));
                }
            }
        }

        if (items.isEmpty()) {
            throw new IOException("No matching artifacts available to pull from peer.");
        }

        String effectiveTargetBackend = needsBackendMatch
                ? (explicitBackend ? targetBackend : remoteBackend)
                : localBackend;
        String reason = needsBackendMatch
                ? "Pulling " + items.size() + " artifact(s) from peer (" + remotePlatform + ", " + effectiveTargetBackend + ") into local install."
                : "Pulling " + items.size() + " backend-agnostic artifact(s) from peer into local install.";
        return new DeploymentPlan(
                Strategy.DIRECT_COPY,
                remotePlatform,
                localPlatform,
                remoteBackend,
                effectiveTargetBackend,
                List.copyOf(items),
                localProbe.emptyInstall(),
                reason);
    }

    private static List<RemoteArtifactFile> selectBackendLibFiles(
            List<RemoteArtifactFile> files,
            String targetBackend,
            boolean hostBackendMatches) {
        String exactPrefix = "lib/backends/" + targetBackend + "/";
        List<RemoteArtifactFile> exact = files.stream()
                .filter(f -> SyncCatalog.ARTIFACT_BACKEND_LIBS.equals(f.family())
                        && f.relativeDest().startsWith(exactPrefix))
                .toList();
        if (!exact.isEmpty()) {
            return exact;
        }
        if (!hostBackendMatches) {
            return List.of();
        }
        // When host backend matches and files sit directly under lib/backends/*.jar, include them.
        return files.stream()
                .filter(f -> SyncCatalog.ARTIFACT_BACKEND_LIBS.equals(f.family()))
                .toList();
    }

    /** Auto-detects a local Kompile repo checkout from cwd (if present). */
    static Path detectLocalRepo(Path explicitRepo) {
        if (explicitRepo != null) {
            Path resolved = SafePaths.resolveTrustedPrefix(explicitRepo);
            if (!isKompileRepo(resolved)) {
                throw new IllegalArgumentException("Not a Kompile repository root (missing pom.xml + kompile-cli/pom.xml): " + resolved);
            }
            return resolved;
        }
        Path cwd = SafePaths.resolveTrustedPrefix(Path.of(System.getProperty("user.dir", ".")));
        for (Path cursor = cwd; cursor != null; cursor = cursor.getParent()) {
            if (isKompileRepo(cursor)) {
                return cursor;
            }
        }
        return null;
    }

    static boolean isKompileRepo(Path dir) {
        return dir != null
                && Files.isRegularFile(dir.resolve("pom.xml"))
                && Files.isRegularFile(dir.resolve("kompile-cli/pom.xml"));
    }

    static Path resolveLocalArtifact(ArtifactSpec spec, Path localInstallRoot, Path repoRoot) {
        if (localInstallRoot != null) {
            boolean installMatchesVariant = true;
            if (SyncCatalog.ARTIFACT_CLI_HARNESS.equals(spec.family())
                    || SyncCatalog.ARTIFACT_CLI.equals(spec.family())) {
                RemoteInstallProbe localProbe = RemoteInstallProbe.probeLocal(localInstallRoot);
                boolean isHarnessVariant = "cli-harness".equalsIgnoreCase(localProbe.installedVariant());
                if (SyncCatalog.ARTIFACT_CLI_HARNESS.equals(spec.family()) && !isHarnessVariant) {
                    // Never push a backend-coupled full cli jar (e.g. 2.5G CUDA x86_64) as the
                    // slim backend-agnostic cli-harness artifact; fall back to repo target/ instead.
                    installMatchesVariant = false;
                } else if (SyncCatalog.ARTIFACT_CLI.equals(spec.family()) && isHarnessVariant) {
                    // Symmetrically, never push a slim cli-harness jar when full cli was requested.
                    installMatchesVariant = false;
                }
            }
            if (installMatchesVariant) {
                Path installed = SafePaths.resolveTrustedPrefix(localInstallRoot).resolve(spec.relativeDest());
                if (Files.isRegularFile(installed)) {
                    return installed;
                }
            }
        }
        if (repoRoot != null) {
            if (spec.repoFallbackPath() != null) {
                Path fallback = repoRoot.resolve(spec.repoFallbackPath());
                if (Files.isRegularFile(fallback)) {
                    return fallback;
                }
            }
            if (spec.repoModule() != null) {
                Path targetDir = repoRoot.resolve(spec.repoModule()).resolve("target");
                Path built = findBuiltJar(targetDir, spec.targetSuffix());
                if (built != null) {
                    return built;
                }
            }
        }
        return null;
    }

    private static Path findBuiltJar(Path targetDir, String suffix) {
        if (!Files.isDirectory(targetDir)) return null;
        try (Stream<Path> files = Files.list(targetDir)) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        if (name.startsWith("original-") || name.endsWith("-tests.jar") || name.endsWith("-sources.jar")) {
                            return false;
                        }
                        return suffix == null ? name.endsWith(".jar") : name.endsWith(suffix);
                    })
                    .sorted((a, b) -> {
                        try {
                            return Long.compare(Files.size(b), Files.size(a));
                        } catch (IOException e) {
                            return 0;
                        }
                    })
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** Executes an artifact deployment plan against a local target home directory. */
    static void executeLocal(DeploymentPlan plan, Path targetHome, Consumer<String> out) throws IOException {
        if (plan.strategy() != Strategy.DIRECT_COPY) {
            throw new IOException("Local target artifact sync only supports direct copy (strategy=" + plan.strategy() + ")");
        }
        Path root = SafePaths.resolveTrustedPrefix(targetHome);
        ensureStandardHomeLayout(root);

        boolean swappedJar = false;
        for (PlannedArtifact item : plan.items()) {
            Path dest = root.resolve(item.spec().relativeDest());
            Files.createDirectories(dest.getParent());
            String expectedHash = SyncInventoryScanner.sha256(item.localSource());
            Path tmp = dest.resolveSibling("." + dest.getFileName() + ".sync-" + UUID.randomUUID() + ".tmp");
            try {
                Files.copy(item.localSource(), tmp, StandardCopyOption.REPLACE_EXISTING);
                if (item.spec().executable()) {
                    setExecutable(tmp);
                }
                String actualHash = SyncInventoryScanner.sha256(tmp);
                if (!expectedHash.equals(actualHash)) {
                    throw new IOException("SHA-256 verification failed after copy for " + item.spec().relativeDest());
                }
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
            if (item.spec().relativeDest().startsWith("lib/")) {
                swappedJar = true;
            }
            out.accept("  deployed " + item.spec().relativeDest() + " (" + Files.size(dest) + " bytes, sha256=" + expectedHash.substring(0, 12) + "…)");
        }
        if (swappedJar) {
            purgeBootInfExtracted(root.resolve("lib"));
        }
        writeDistInfo(root, plan);
    }

    /** Probes a paired TLS peer's install metadata, backend capabilities, and available artifacts without SSH. */
    static PeerProbeResult probePeer(PeerConnection conn) throws IOException {
        JsonNode response = conn.request(SyncProtocol.request(1, PeerArtifactHandler.OP_PROBE));
        RemoteInstallProbe probe = new RemoteInstallProbe(
                response.path("realHome").asText(""),
                response.path("kompileHome").asText(""),
                response.path("platform").asText("unknown-unknown"),
                response.path("javaVersion").asText(""),
                response.path("kompileInstalled").asBoolean(false),
                response.hasNonNull("kompileBinary") ? response.path("kompileBinary").asText() : null,
                false,
                response.path("detectedBackend").asText("cpu"),
                response.path("installedBackend").asText(""),
                response.path("installedVariant").asText(""),
                response.path("installedVersion").asText(""));
        List<RemoteArtifactFile> files = new ArrayList<>();
        if (response.path("availableArtifacts").isArray()) {
            for (JsonNode n : response.path("availableArtifacts")) {
                String rel = n.path("relativeDest").asText("");
                if (isAllowedRelativeDest(rel)) {
                    files.add(new RemoteArtifactFile(
                            n.path("family").asText(""),
                            rel,
                            n.path("size").asLong(0L),
                            n.path("executable").asBoolean(false),
                            n.path("backendCoupled").asBoolean(false)));
                }
            }
        }
        List<String> installedFamilies = readStringArray(response.path("installedFamilies"));
        List<String> installedBackends = readStringArray(response.path("installedBackends"));
        List<String> installedPlugins = readStringArray(response.path("installedPlugins"));
        ArtifactInventory inventory = new ArtifactInventory(
                List.copyOf(files), installedFamilies, installedBackends, installedPlugins);
        return new PeerProbeResult(probe, response.path("allowArtifacts").asBoolean(false), inventory);
    }

    private static List<String> readStringArray(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode el : node) {
            if (el.isTextual() && !el.asText().isBlank()) {
                out.add(el.asText());
            }
        }
        return List.copyOf(out);
    }

    static boolean shouldUpdateDistInfo(DeploymentPlan plan) {
        return plan.items().stream().anyMatch(item -> !SyncCatalog.ARTIFACT_PLUGINS.equals(item.spec().family()));
    }

    /** Executes a pull plan directly over a pinned TLS {@link PeerConnection} into the local Kompile install root. */
    static void executePeerPull(DeploymentPlan plan,
                                Path localInstallRoot,
                                PeerConnection conn,
                                Consumer<String> out) throws IOException {
        Path root = SafePaths.resolveTrustedPrefix(localInstallRoot);
        ensureStandardHomeLayout(root);

        int requestId = 100;
        boolean swappedLib = false;
        boolean pulledLocalRuntime = false;
        int pulledRuntimeCount = 0;
        for (PlannedArtifact item : plan.items()) {
            String relativeDest = item.spec().relativeDest();
            if (!isAllowedRelativeDest(relativeDest)) {
                throw new IOException("Refusing to pull non-allowlisted artifact path: " + relativeDest);
            }
            Path destination = resolveSafeInstallTarget(root, relativeDest);
            Files.createDirectories(destination.getParent());
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(destination)) {
                throw new IOException("Refusing to overwrite symlink destination: " + relativeDest);
            }

            JsonNode beginResp = conn.request(SyncProtocol.request(requestId++, PeerArtifactHandler.OP_FETCH_BEGIN)
                    .put("relativeDest", relativeDest));
            String transferId = beginResp.path("transferId").asText("");
            long expectedSize = beginResp.path("size").asLong(-1L);
            String expectedSha = beginResp.path("sha256").asText("").toLowerCase(Locale.ROOT);
            boolean executable = beginResp.path("executable").asBoolean(item.spec().executable());
            int chunkSize = Math.max(64 * 1024,
                    Math.min(beginResp.path("chunkSize").asInt(PeerArtifactHandler.DEFAULT_CHUNK_BYTES), 2 * 1024 * 1024));
            if (transferId.isBlank() || expectedSize < 0 || !expectedSha.matches("[a-f0-9]{64}")) {
                throw new IOException("Invalid fetch header from peer for " + relativeDest);
            }

            Path staging = destination.resolveSibling("." + destination.getFileName() + ".pull-" + UUID.randomUUID() + ".tmp");
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 unavailable", e);
            }
            long received = 0L;
            try {
                try (OutputStream fileOut = Files.newOutputStream(staging)) {
                    boolean eof = expectedSize == 0L;
                    while (!eof) {
                        JsonNode chunkResp = conn.request(SyncProtocol.request(requestId++, PeerArtifactHandler.OP_FETCH_CHUNK)
                                .put("transferId", transferId)
                                .put("offset", received)
                                .put("length", chunkSize));
                        String b64 = chunkResp.path("dataBase64").asText("");
                        byte[] bytes = b64.isEmpty() ? new byte[0] : Base64.getDecoder().decode(b64);
                        if (bytes.length > 0) {
                            fileOut.write(bytes);
                            digest.update(bytes);
                            received += bytes.length;
                        }
                        eof = chunkResp.path("eof").asBoolean(false) || received >= expectedSize;
                        if (!eof && bytes.length == 0) {
                            throw new IOException("Peer returned empty chunk before EOF for " + relativeDest);
                        }
                    }
                }
                if (received != expectedSize) {
                    throw new IOException("Pulled artifact size mismatch for " + relativeDest
                            + ": expected " + expectedSize + ", received " + received);
                }
                String actualSha = hex(digest.digest());
                if (!expectedSha.equals(actualSha)) {
                    throw new IOException("Pulled artifact SHA-256 verification failed for " + relativeDest);
                }
                if (NativeBinaryVerifier.isNativeSharedLibraryName(relativeDest)
                        || NativeBinaryVerifier.isBinExecutableCandidate(relativeDest)) {
                    NativeBinaryVerifier.verifyNativeFile(staging, plan.targetPlatform());
                } else if (relativeDest.endsWith(".jar") || relativeDest.endsWith(".zip")) {
                    NativeBinaryVerifier.verifyArchiveIfZip(staging, plan.targetPlatform());
                }
                if (executable) {
                    setExecutable(staging);
                }
                moveAtomically(staging, destination);
                if (relativeDest.startsWith("lib/")) {
                    swappedLib = true;
                }
                if (SyncCatalog.ARTIFACT_LOCAL_RUNTIME.equals(item.spec().family())) {
                    pulledLocalRuntime = true;
                    pulledRuntimeCount++;
                } else if (SyncCatalog.ARTIFACT_BACKEND_LIBS.equals(item.spec().family())) {
                    pulledRuntimeCount++;
                }
                out.accept("  pulled " + relativeDest
                        + " via tls-peer (" + received + " bytes, sha256=" + expectedSha.substring(0, 12) + "…)");
            } finally {
                try { Files.deleteIfExists(staging); } catch (IOException ignored) { }
                try {
                    conn.request(SyncProtocol.request(requestId++, PeerArtifactHandler.OP_FETCH_CLOSE)
                            .put("transferId", transferId));
                } catch (IOException ignored) { }
            }
        }

        if (swappedLib) {
            purgeBootInfExtracted(root.resolve("lib"));
        }
        if (pulledLocalRuntime) {
            InstallLocalRuntime.recordLocalRuntimeMetadata(
                    root, plan.targetBackend(), "tls-peer", Math.max(1, pulledRuntimeCount));
        }
        if (shouldUpdateDistInfo(plan)) {
            writeDistInfo(root, plan);
            out.accept("  updated .dist-info.json (backend=" + plan.targetBackend() + ")");
        }
    }

    private static Path resolveSafeInstallTarget(Path root, String relativeDest) throws IOException {
        Path candidate = root.resolve(relativeDest).normalize();
        if (!candidate.startsWith(root)) {
            throw new IOException("Artifact destination escapes install root: " + relativeDest);
        }
        Path current = root;
        Path rel = root.relativize(candidate);
        for (int i = 0; i < rel.getNameCount() - 1; i++) {
            current = current.resolve(rel.getName(i));
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw new IOException("Refusing to traverse symlink parent: " + current);
            }
        }
        return candidate;
    }

    private static void moveAtomically(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    /** Executes an artifact deployment plan directly over a pinned TLS {@link PeerConnection} (no SSH). */
    static void executePeer(DeploymentPlan plan,
                            RemoteInstallProbe remoteProbe,
                            PeerConnection conn,
                            Path repoRoot,
                            Consumer<String> out) throws IOException {
        if (plan.strategy() == Strategy.REMOTE_INSTALL_SCRIPT) {
            throw new IOException("TLS peers do not run remote install scripts (--from-release). "
                    + "Omit --from-release to stream runtime artifacts directly over TLS, "
                    + "or use `kompile peer serve-install` to bootstrap a fresh host.");
        }

        List<PlannedArtifact> readyItems = plan.items();
        Path stagingDir = null;
        int requestId = 10;
        try {
            if (plan.strategy() == Strategy.LOCAL_CROSS_BACKEND_BUILD) {
                stagingDir = Files.createTempDirectory("kompile-sync-build-");
                readyItems = buildForTargetBackend(plan, repoRoot, stagingDir, out);
            }

            for (PlannedArtifact item : readyItems) {
                Path localFile = item.localSource();
                long fileSize = Files.size(localFile);
                String expectedHash = SyncInventoryScanner.sha256(localFile);

                ObjectNode beginReq = SyncProtocol.request(requestId++, PeerArtifactHandler.OP_BEGIN)
                        .put("family", item.spec().family())
                        .put("relativeDest", item.spec().relativeDest())
                        .put("size", fileSize)
                        .put("sha256", expectedHash)
                        .put("executable", item.spec().executable());
                JsonNode beginResp = conn.request(beginReq);
                String transferId = beginResp.path("transferId").asText("");
                int chunkSize = Math.max(64 * 1024,
                        Math.min(beginResp.path("chunkSize").asInt(PeerArtifactHandler.DEFAULT_CHUNK_BYTES), 2 * 1024 * 1024));

                boolean committed = false;
                try {
                    byte[] buffer = new byte[chunkSize];
                    long offset = 0;
                    try (InputStream in = Files.newInputStream(localFile)) {
                        int read;
                        while ((read = in.read(buffer)) != -1) {
                            byte[] slice = (read == buffer.length) ? buffer : Arrays.copyOf(buffer, read);
                            ObjectNode chunkReq = SyncProtocol.request(requestId++, PeerArtifactHandler.OP_CHUNK)
                                    .put("transferId", transferId)
                                    .put("offset", offset)
                                    .put("dataBase64", Base64.getEncoder().encodeToString(slice));
                            conn.request(chunkReq);
                            offset += read;
                        }
                    }
                    ObjectNode commitReq = SyncProtocol.request(requestId++, PeerArtifactHandler.OP_COMMIT)
                            .put("transferId", transferId);
                    conn.request(commitReq);
                    committed = true;
                } finally {
                    if (!committed && !transferId.isBlank()) {
                        try {
                            conn.request(SyncProtocol.request(requestId++, PeerArtifactHandler.OP_ABORT)
                                    .put("transferId", transferId));
                        } catch (IOException ignored) { }
                    }
                }
                out.accept("  deployed " + item.spec().relativeDest()
                        + " via tls-peer (" + fileSize + " bytes, sha256=" + expectedHash.substring(0, 12) + "…)");
            }

            if (shouldUpdateDistInfo(plan)) {
                String distInfoJson = buildDistInfoJson(plan, remoteProbe);
                conn.request(SyncProtocol.request(requestId++, PeerArtifactHandler.OP_FINALIZE)
                        .put("distInfoJson", distInfoJson));
                out.accept("  updated .dist-info.json (backend=" + plan.targetBackend() + ")");
            }
        } finally {
            if (stagingDir != null) {
                deleteTreeQuietly(stagingDir);
            }
        }
    }

    /** Executes an artifact deployment plan over SSH onto a remote host. */
    static void executeSsh(DeploymentPlan plan,
                           RemoteInstallProbe remoteProbe,
                           String sshTarget,
                           int port,
                           Path sshExecutable,
                           Path repoRoot,
                           Consumer<String> out) throws IOException {
        if (plan.strategy() == Strategy.REMOTE_INSTALL_SCRIPT) {
            runRemoteInstallScript(plan, remoteProbe, sshTarget, port, sshExecutable, out);
            return;
        }

        List<PlannedArtifact> readyItems = plan.items();
        Path stagingDir = null;
        try {
            if (plan.strategy() == Strategy.LOCAL_CROSS_BACKEND_BUILD) {
                stagingDir = Files.createTempDirectory("kompile-sync-build-");
                readyItems = buildForTargetBackend(plan, repoRoot, stagingDir, out);
            }

            String remoteHome = remoteProbe.kompileHome();
            if (remoteHome == null || remoteHome.isBlank()) {
                throw new IOException("Remote Kompile home could not be determined.");
            }
            // Create standard directory layout under remote canonical home.
            runSshCommand(sshTarget, port, sshExecutable,
                    "mkdir -p "
                            + SyncTransport.shellQuote(remoteHome + "/bin") + " "
                            + SyncTransport.shellQuote(remoteHome + "/lib") + " "
                            + SyncTransport.shellQuote(remoteHome + "/config") + " "
                            + SyncTransport.shellQuote(remoteHome + "/logs") + " "
                            + SyncTransport.shellQuote(remoteHome + "/conversations") + " "
                            + SyncTransport.shellQuote(remoteHome + "/extensions"),
                    60);

            boolean useRsync = remoteProbe.hasRsync() && RemoteInstallProbe.commandAvailable("rsync");
            boolean swappedJar = false;
            for (PlannedArtifact item : readyItems) {
                String expectedHash = SyncInventoryScanner.sha256(item.localSource());
                String remoteDest = remoteHome + "/" + item.spec().relativeDest();
                if (useRsync) {
                    transferViaRsync(item.localSource(), remoteDest, sshTarget, port, sshExecutable, item.spec().executable());
                } else {
                    transferViaSshStream(item.localSource(), remoteDest, sshTarget, port, sshExecutable, item.spec().executable());
                }
                verifyRemoteSha256(sshTarget, port, sshExecutable, remoteDest, expectedHash);
                if (item.spec().relativeDest().startsWith("lib/")) {
                    swappedJar = true;
                }
                out.accept("  deployed " + item.spec().relativeDest()
                        + " via " + (useRsync ? "rsync" : "ssh")
                        + " (" + Files.size(item.localSource()) + " bytes, sha256=" + expectedHash.substring(0, 12) + "…)");
            }

            if (swappedJar) {
                runSshCommand(sshTarget, port, sshExecutable,
                        "rm -rf " + SyncTransport.shellQuote(remoteHome + "/lib/.boot-inf-extracted"), 30);
            }

            // Write/update .dist-info.json atomically on remote.
            byte[] distInfoBytes = buildDistInfoJson(plan, remoteProbe).getBytes(StandardCharsets.UTF_8);
            Path tmpDist = Files.createTempFile("kompile-dist-info-", ".json");
            try {
                Files.write(tmpDist, distInfoBytes);
                transferViaSshStream(tmpDist, remoteHome + "/.dist-info.json", sshTarget, port, sshExecutable, false);
            } finally {
                Files.deleteIfExists(tmpDist);
            }

            // Smoke check when launcher + CLI jar are present.
            if (plan.includesLauncher() || remoteProbe.kompileInstalled()) {
                String smokeOut = runSshCommand(sshTarget, port, sshExecutable,
                        SyncTransport.shellQuote(remoteHome + "/bin/kompile") + " --version", 60).trim();
                out.accept("  remote smoke check OK: " + (smokeOut.isEmpty() ? "(exit 0)" : smokeOut.lines().findFirst().orElse("")));
            }
        } finally {
            if (stagingDir != null) {
                deleteTreeQuietly(stagingDir);
            }
        }
    }

    private static List<PlannedArtifact> buildForTargetBackend(DeploymentPlan plan, Path repoRoot,
                                                               Path stagingDir, Consumer<String> out) throws IOException {
        Set<String> modules = new LinkedHashSet<>();
        for (PlannedArtifact item : plan.items()) {
            if (item.spec().backendCoupled() && item.spec().repoModule() != null) {
                modules.add(item.spec().repoModule());
            }
        }
        String nd4jBackend = nd4jBackendFor(plan.targetBackend());
        String mvnBin = resolveMavenExecutable();
        List<String> cmd = new ArrayList<>();
        cmd.add(mvnBin);
        cmd.add("-B");
        cmd.add("-pl");
        cmd.add(String.join(",", modules));
        cmd.add("-am");
        cmd.add("package");
        cmd.add("-DskipTests");
        cmd.add("-Dnd4j.backend=" + nd4jBackend);
        cmd.add("-Dkompile.backend=" + plan.targetBackend());
        cmd.add("-Djavacpp.platform=" + plan.targetPlatform());

        out.accept("Building target-backend artifacts (" + plan.targetBackend() + " / " + nd4jBackend + ") from " + repoRoot + "...");
        Process process = new ProcessBuilder(cmd)
                .directory(repoRoot.toFile())
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        try {
            if (!process.waitFor(30, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException("Cross-backend Maven build timed out after 30 minutes.");
            }
            if (process.exitValue() != 0) {
                throw new IOException("Cross-backend Maven build failed with exit code " + process.exitValue());
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Cross-backend Maven build interrupted.", e);
        }

        List<PlannedArtifact> built = new ArrayList<>();
        for (PlannedArtifact item : plan.items()) {
            Path src;
            if (!item.spec().backendCoupled() && item.localSource() != null) {
                src = item.localSource();
            } else {
                src = resolveLocalArtifact(item.spec(), null, repoRoot);
                if (src == null) {
                    throw new IOException("Expected built artifact missing for " + item.spec().family()
                            + " under " + repoRoot.resolve(item.spec().repoModule()).resolve("target"));
                }
                Path staged = stagingDir.resolve(item.spec().relativeDest().replace('/', '_'));
                Files.copy(src, staged, StandardCopyOption.REPLACE_EXISTING);
                src = staged;
            }
            built.add(new PlannedArtifact(item.spec(), src));
        }
        return List.copyOf(built);
    }

    private static void runRemoteInstallScript(DeploymentPlan plan, RemoteInstallProbe remoteProbe,
                                               String sshTarget, int port, Path sshExecutable,
                                               Consumer<String> out) throws IOException {
        boolean wantsServer = plan.items().stream().anyMatch(i ->
                SyncCatalog.ARTIFACT_CHAT.equals(i.spec().family()) || SyncCatalog.ARTIFACT_SERVING.equals(i.spec().family()));
        String variant = wantsServer ? "full" : "cli-only";
        String installCmd = "curl -fsSL " + SyncTransport.shellQuote(DEFAULT_INSTALL_SH_URL)
                + " | bash -s -- --dir " + SyncTransport.shellQuote(remoteProbe.kompileHome())
                + " --variant " + SyncTransport.shellQuote(variant)
                + " --backend-profile " + SyncTransport.shellQuote(plan.targetBackend());
        out.accept("Bootstrapping remote host via install.sh (variant=" + variant + ", backend=" + plan.targetBackend() + ")...");
        String output = runSshCommand(sshTarget, port, sshExecutable, installCmd, 600);
        if (!output.isBlank()) {
            out.accept(output.trim());
        }
    }

    private static void transferViaRsync(Path localFile, String remoteDest, String sshTarget, int port,
                                         Path sshExecutable, boolean executable) throws IOException {
        String sshCmd = port > 0
                ? sshExecutable + " -p " + port + " -o BatchMode=yes"
                : sshExecutable + " -o BatchMode=yes";
        List<String> cmd = new ArrayList<>(List.of(
                "rsync", "-az", "--partial", "--delay-updates",
                "-e", sshCmd,
                localFile.toAbsolutePath().toString(),
                sshTarget + ":" + remoteDest));
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try {
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(20, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException("rsync timed out transferring " + localFile.getFileName());
            }
            if (process.exitValue() != 0) {
                throw new IOException("rsync failed for " + localFile.getFileName() + ": " + output.trim());
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("rsync interrupted for " + localFile.getFileName(), e);
        }
        if (executable) {
            runSshCommand(sshTarget, port, sshExecutable, "chmod 755 " + SyncTransport.shellQuote(remoteDest), 30);
        }
    }

    private static void transferViaSshStream(Path localFile, String remoteDest, String sshTarget, int port,
                                             Path sshExecutable, boolean executable) throws IOException {
        String tmpDest = remoteDest + ".sync-" + UUID.randomUUID() + ".tmp";
        String remoteCmd = "cat > " + SyncTransport.shellQuote(tmpDest)
                + (executable ? " && chmod 755 " + SyncTransport.shellQuote(tmpDest) : "")
                + " && mv -f " + SyncTransport.shellQuote(tmpDest) + " " + SyncTransport.shellQuote(remoteDest);
        List<String> cmd = buildSshPrefix(sshTarget, port, sshExecutable);
        cmd.add(remoteCmd);
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try (var in = Files.newInputStream(localFile); var out = process.getOutputStream()) {
            in.transferTo(out);
        }
        try {
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(20, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IOException("SSH stream transfer timed out for " + localFile.getFileName());
            }
            if (process.exitValue() != 0) {
                throw new IOException("SSH stream transfer failed for " + localFile.getFileName() + ": " + output.trim());
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("SSH stream transfer interrupted for " + localFile.getFileName(), e);
        }
    }

    private static void verifyRemoteSha256(String sshTarget, int port, Path sshExecutable,
                                           String remoteDest, String expectedHash) throws IOException {
        String checkCmd = "if command -v sha256sum >/dev/null 2>&1; then sha256sum " + SyncTransport.shellQuote(remoteDest)
                + " | awk '{print $1}'; "
                + "elif command -v shasum >/dev/null 2>&1; then shasum -a 256 " + SyncTransport.shellQuote(remoteDest)
                + " | awk '{print $1}'; else echo SKIP; fi";
        String actual = runSshCommand(sshTarget, port, sshExecutable, checkCmd, 120).trim();
        if (!"SKIP".equals(actual) && !expectedHash.equalsIgnoreCase(actual)) {
            throw new IOException("Remote SHA-256 mismatch for " + remoteDest
                    + " (expected " + expectedHash + ", got " + actual + ")");
        }
    }

    private static List<String> buildSshPrefix(String sshTarget, int port, Path sshExecutable) {
        List<String> cmd = new ArrayList<>();
        cmd.add(sshExecutable.toString());
        if (port > 0) {
            cmd.add("-p");
            cmd.add(String.valueOf(port));
        }
        cmd.add("-o");
        cmd.add("BatchMode=yes");
        cmd.add("--");
        cmd.add(sshTarget);
        return cmd;
    }

    private static String runSshCommand(String sshTarget, int port, Path sshExecutable,
                                        String remoteCommand, int timeoutSeconds) throws IOException {
        List<String> cmd = buildSshPrefix(sshTarget, port, sshExecutable);
        cmd.add(remoteCommand);
        Process process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try {
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("Remote SSH command timed out after " + timeoutSeconds + "s");
            }
            if (process.exitValue() != 0) {
                throw new IOException("Remote SSH command failed (exit " + process.exitValue() + "): " + output.trim());
            }
            return output;
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("Remote SSH command interrupted", e);
        }
    }

    private static void ensureStandardHomeLayout(Path root) throws IOException {
        for (String sub : List.of("bin", "lib", "config", "logs", "conversations", "extensions")) {
            Files.createDirectories(root.resolve(sub));
        }
    }

    private static void setExecutable(Path file) throws IOException {
        try {
            if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
                return;
            }
        } catch (UnsupportedOperationException ignored) {
            // Fall back to File.setExecutable.
        }
        file.toFile().setExecutable(true, false);
    }

    static void purgeBootInfExtracted(Path libDir) throws IOException {
        Path extracted = libDir.resolve(".boot-inf-extracted");
        if (Files.exists(extracted)) {
            deleteTreeQuietly(extracted);
        }
    }

    private static void writeDistInfo(Path targetRoot, DeploymentPlan plan) throws IOException {
        RemoteInstallProbe probe = RemoteInstallProbe.probeLocal(targetRoot);
        String json = buildDistInfoJson(plan, probe);
        Path target = targetRoot.resolve(".dist-info.json");
        Path tmp = targetRoot.resolve(".dist-info-" + UUID.randomUUID() + ".tmp");
        try {
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static String buildDistInfoJson(DeploymentPlan plan, RemoteInstallProbe targetProbe) throws IOException {
        String version = Info.getVersion();
        String variant;
        if (targetProbe.installedVariant() != null && !targetProbe.installedVariant().isBlank()) {
            variant = targetProbe.installedVariant();
        } else if (plan.items().stream().anyMatch(i ->
                SyncCatalog.ARTIFACT_CHAT.equals(i.spec().family())
                        || SyncCatalog.ARTIFACT_SERVING.equals(i.spec().family()))) {
            variant = "full";
        } else if (plan.items().stream().anyMatch(i ->
                SyncCatalog.ARTIFACT_CLI_HARNESS.equals(i.spec().family())
                        || SyncCatalog.ARTIFACT_CHAT_HARNESS.equals(i.spec().family()))
                && plan.items().stream().noneMatch(i -> i.spec().backendCoupled())) {
            variant = "cli-harness";
        } else {
            variant = "cli-only";
        }
        boolean backendAgnosticVariant = "cli-harness".equals(variant) || "cli-remote".equals(variant);
        String backendProfile = backendAgnosticVariant ? "none" : plan.targetBackend();
        String nd4jBackend = backendAgnosticVariant ? "none" : nd4jBackendFor(backendProfile);
        String platform = plan.targetPlatform();
        String distributionClassifier = backendAgnosticVariant
                ? variant + "-" + platform
                : variant + "-" + platform + "-" + backendProfile;

        ObjectNode root = SyncProtocol.mapper().createObjectNode();
        root.put("version", version);
        root.put("variant", variant);
        root.put("platform", platform);
        root.put("backendProfile", backendProfile);
        root.put("sdkClassifier", platform);
        root.put("distributionClassifier", distributionClassifier);
        root.put("buildDate", Instant.now().toString());
        root.put("backend", nd4jBackend);
        return SyncProtocol.mapper().writeValueAsString(root) + "\n";
    }

    private static String resolveMavenExecutable() {
        String envMvn = System.getenv("MVN");
        if (envMvn != null && !envMvn.isBlank() && Files.isExecutable(Path.of(envMvn))) {
            return envMvn;
        }
        Path devMvn = KompileHome.userHomeDirectory().resolve("dev-apps/mvn/bin/mvn");
        if (Files.isExecutable(devMvn)) {
            return devMvn.toString();
        }
        return "mvn";
    }

    private static void deleteTreeQuietly(Path dir) {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
    }
}
