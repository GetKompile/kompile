/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.GitHubCredentials;
import ai.kompile.cli.main.install.DistributionArchiveInstaller;
import ai.kompile.cli.main.install.InstallLocalRuntime;
import ai.kompile.cli.main.util.OSResolver;
import ai.kompile.utils.NativeImageInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import picocli.CommandLine;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Updates a complete Kompile distribution and any installed companion components without changing their release lane. */
@CommandLine.Command(
        name = "update",
        subcommands = {
                UpdateCommand.ChannelCommand.class
        },
        description = "Update this managed Kompile distribution and installed companion components while preserving their variant and backend.")
public final class UpdateCommand implements Callable<Integer> {

    static final String INSTALLER_RESOURCE = "installer/install.sh";
    private static final String GITHUB_API =
            "https://api.github.com/repos/GetKompile/kompile/releases";
    private static final Pattern SAFE_TOKEN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final Pattern SAFE_VERSION = Pattern.compile(
            "[0-9]+(?:\\.[0-9]+)*(?:-[A-Za-z0-9][A-Za-z0-9._-]*)?");
    private static final Pattern QUALIFIER_TOKEN = Pattern.compile("[0-9]+|[A-Za-z]+");
    private static final Set<String> SUPPORTED_VARIANTS = Set.of(
            "full", "local", "cli-only", "cli-harness", "cli-remote", "hosted", "cpu-intel", "cpu-arm", "cuda", "amd-zluda");
    static final List<String> COMPANION_OVERLAY_VARIANTS = List.of(
            "local-runtime",
            "contextual-intelligence",
            "coding-tools",
            "kourier",
            "crawl-manager",
            "model-staging",
            "pipeline-serving");
    private static final Set<String> COMPANION_OVERLAY_VARIANT_SET = Set.copyOf(COMPANION_OVERLAY_VARIANTS);
    private static final Set<String> UPDATE_CONTROL_ENV = Set.of(
            "KOMPILE_BASE_URL", "KOMPILE_VERSION", "KOMPILE_VARIANT",
            "KOMPILE_BACKEND_PROFILE", "KOMPILE_DEV", "KOMPILE_MODIFY_PATH",
            "KOMPILE_UPDATE_TEST_FAIL_AFTER");

    @CommandLine.Option(names = {"-h", "--help"}, usageHelp = true,
            description = "Show this help message and exit.")
    private boolean help;

    @CommandLine.Option(names = "--check", description = "Check for a compatible update without changing files.")
    private boolean check;

    @CommandLine.Option(names = {"--version", "-v"}, paramLabel = "VERSION",
            description = "Install an exact version instead of the newest compatible release.")
    private String requestedVersion;

    @CommandLine.Option(names = {"--url", "-u"}, paramLabel = "BASE_URL",
            description = "Read versioned distribution archives from a custom HTTPS or file base URL.")
    private String requestedBaseUrl;

    @CommandLine.Option(names = "--force",
            description = "Reinstall the current version and replace locally modified managed payload files.")
    private boolean force;

    @CommandLine.Option(names = "--channel", paramLabel = "CHANNEL",
            description = "Release channel to check or install: prerelease (default) or stable.")
    private String requestedChannel;

    @CommandLine.Option(names = "--prerelease",
            description = "Use the prerelease channel (default; alias for --channel prerelease).")
    private boolean prerelease;

    @CommandLine.Option(names = "--stable",
            description = "Use the stable channel only (alias for --channel stable).")
    private boolean stable;

    @CommandLine.Option(names = "--base-only",
            description = "Update only the base Kompile distribution and skip installed companion components.")
    private boolean baseOnly;

    @CommandLine.Option(names = {"--component", "--components"}, paramLabel = "COMPONENT", split = ",",
            description = "Update only the named installed companion component(s) (e.g. local-runtime, model-staging).")
    private List<String> requestedComponents;

    @CommandLine.Option(names = "--verbose", description = "Show installer download and extraction details.")
    private boolean verbose;

    @FunctionalInterface
    interface ReleaseResolver {
        ReleaseArtifact resolve(InstalledDistribution installed, String version, String baseUrl,
                                boolean includePrerelease) throws Exception;
    }

    @FunctionalInterface
    interface InstallerMaterializer {
        Path materialize() throws IOException;
    }

    @FunctionalInterface
    interface InstallerLauncher {
        int launch(List<String> command, Map<String, String> environment)
                throws IOException, InterruptedException;
    }

    @FunctionalInterface
    public interface Transport {
        String get(URI uri) throws IOException, InterruptedException;

        default boolean exists(URI uri) throws IOException, InterruptedException {
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                return Files.isRegularFile(Path.of(uri));
            }
            return false;
        }
    }

    @FunctionalInterface
    interface UpdateApplier {
        int apply(InstalledDistribution target, ReleaseArtifact artifact, boolean overlay,
                  boolean force, boolean verbose, PrintWriter out, PrintWriter err)
                throws IOException, InterruptedException;
    }

    public record InstalledDistribution(
            Path root,
            String version,
            String variant,
            String platform,
            String backendProfile,
            String distributionClassifier) {
    }

    public record ReleaseArtifact(String version, String archiveName, URI archiveUri, URI checksumUri) {
    }

    private final Supplier<Path> installRoot;
    private final Supplier<String> platform;
    private final Supplier<Boolean> managedRuntime;
    private final Map<String, String> environment;
    private final ReleaseResolver releaseResolver;
    private final InstallerMaterializer installerMaterializer;
    private final InstallerLauncher installerLauncher;
    private final UpdateApplier updateApplier;
    private final ObjectMapper objectMapper;
    private final PrintWriter out;
    private final PrintWriter err;
    private final Path configPath;
    private final Path cachePath;

    public UpdateCommand() {
        this(UpdateCommand::currentInstallRoot,
                OSResolver::javacppPlatform,
                UpdateCommand::currentRuntimeIsManaged,
                System.getenv(),
                new DefaultReleaseResolver(new JdkTransport(System.getenv()), JsonUtils.standardMapper()),
                null,
                null,
                UpdateCommand::applyWithJavaInstaller,
                JsonUtils.standardMapper(),
                new PrintWriter(System.out, true),
                new PrintWriter(System.err, true),
                UpdateConfig.defaultConfigPath(),
                UpdateCheckNotifier.defaultCachePath());
    }

    UpdateCommand(Supplier<Path> installRoot,
                  Supplier<String> platform,
                  Supplier<Boolean> managedRuntime,
                  Map<String, String> environment,
                  ReleaseResolver releaseResolver,
                  InstallerMaterializer installerMaterializer,
                  InstallerLauncher installerLauncher,
                  ObjectMapper objectMapper,
                  PrintWriter out,
                  PrintWriter err) {
        this(installRoot, platform, managedRuntime, environment, releaseResolver,
                installerMaterializer, installerLauncher, null, objectMapper, out, err, null, null);
    }

    UpdateCommand(Supplier<Path> installRoot,
                  Supplier<String> platform,
                  Supplier<Boolean> managedRuntime,
                  Map<String, String> environment,
                  ReleaseResolver releaseResolver,
                  InstallerMaterializer installerMaterializer,
                  InstallerLauncher installerLauncher,
                  ObjectMapper objectMapper,
                  PrintWriter out,
                  PrintWriter err,
                  Path configPath,
                  Path cachePath) {
        this(installRoot, platform, managedRuntime, environment, releaseResolver,
                installerMaterializer, installerLauncher, null, objectMapper, out, err, configPath, cachePath);
    }

    UpdateCommand(Supplier<Path> installRoot,
                  Supplier<String> platform,
                  Supplier<Boolean> managedRuntime,
                  Map<String, String> environment,
                  ReleaseResolver releaseResolver,
                  InstallerMaterializer installerMaterializer,
                  InstallerLauncher installerLauncher,
                  UpdateApplier updateApplier,
                  ObjectMapper objectMapper,
                  PrintWriter out,
                  PrintWriter err,
                  Path configPath,
                  Path cachePath) {
        this.installRoot = installRoot;
        this.platform = platform;
        this.managedRuntime = managedRuntime;
        this.environment = Map.copyOf(environment);
        this.releaseResolver = releaseResolver;
        this.installerMaterializer = installerMaterializer;
        this.installerLauncher = installerLauncher;
        this.updateApplier = updateApplier;
        this.objectMapper = objectMapper;
        this.out = out;
        this.err = err;
        this.configPath = configPath;
        this.cachePath = cachePath;
    }

    @Override
    public Integer call() {
        UpdateConfig storedConfig = UpdateConfig.load(configPath, objectMapper);
        UpdateConfig.ResolvedChannel resolvedChannel;
        try {
            UpdateChannel cliChannel = parseCliChannelOverride();
            resolvedChannel = UpdateConfig.resolveChannel(cliChannel, environment, storedConfig);
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return 2;
        }

        Path root = installRoot.get().toAbsolutePath().normalize();
        if (!managedRuntime.get()) {
            err.println("Cannot safely update Kompile: the running CLI does not belong to a managed distribution.");
            Path runtimeRoot = runningDistributionRoot();
            if (runtimeRoot != null && !samePath(root, runtimeRoot)) {
                err.println("Running CLI is in " + runtimeRoot
                        + ", while target install root is " + root
                        + " (check KOMPILE_INSTALL_DIR / KOMPILE_DIST_HOME).");
            }
            printUnmanagedRuntimeGuidance(root);
            return 3;
        }
        InstalledDistribution installed;
        try {
            installed = readInstalledDistribution(root, platform.get(), objectMapper);
        } catch (IOException | IllegalArgumentException e) {
            err.println("Cannot safely update Kompile: " + e.getMessage());
            printUnmanagedRuntimeGuidance(root);
            return 3;
        }

        String version = firstNonBlank(requestedVersion, environment.get("KOMPILE_VERSION"));
        String baseUrl = firstNonBlank(requestedBaseUrl, environment.get("KOMPILE_BASE_URL"));
        if (baseUrl != null && version == null) {
            err.println("A custom update URL requires --version (or KOMPILE_VERSION). ");
            return 2;
        }

        List<String> componentFilter;
        try {
            componentFilter = parseRequestedComponents();
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return 2;
        }
        if (baseOnly && !componentFilter.isEmpty()) {
            err.println("Cannot combine --base-only with --component.");
            return 2;
        }

        List<InstalledDistribution> installedOverlays = List.of();
        if (!baseOnly) {
            try {
                installedOverlays = readInstalledOverlays(root, platform.get(), objectMapper);
            } catch (IOException | IllegalArgumentException e) {
                err.println("Cannot safely read installed component metadata: " + e.getMessage());
                return 3;
            }
        }

        List<InstalledDistribution> selectedOverlays;
        if (componentFilter.isEmpty()) {
            selectedOverlays = installedOverlays;
        } else {
            Map<String, InstalledDistribution> byVariant = new LinkedHashMap<>();
            for (InstalledDistribution overlay : installedOverlays) {
                byVariant.put(overlay.variant(), overlay);
            }
            selectedOverlays = new ArrayList<>();
            for (String requested : componentFilter) {
                InstalledDistribution match = byVariant.get(requested);
                if (match == null) {
                    err.println("Component '" + requested + "' is not installed as a managed overlay in "
                            + installed.root() + ". Install it first with 'kompile install " + requested + "'.");
                    return 2;
                }
                selectedOverlays.add(match);
            }
        }

        boolean includeBase = componentFilter.isEmpty();
        boolean includePrerelease = resolvedChannel.channel().includesPrereleases();
        record PlannedUpdate(InstalledDistribution target, ReleaseArtifact artifact, boolean overlay,
                             boolean sameVersion, int versionComparison, boolean needsApply) {
        }

        List<PlannedUpdate> planned = new ArrayList<>();
        if (includeBase) {
            ReleaseArtifact artifact;
            try {
                artifact = releaseResolver.resolve(installed, version, baseUrl, includePrerelease);
            } catch (Exception e) {
                err.println("Could not resolve a compatible Kompile update: " + usefulMessage(e));
                err.println("No fallback variant or backend was selected; the installed lane was left unchanged.");
                return 1;
            }
            if (baseUrl == null && version == null) {
                UpdateCheckNotifier.recordCheckResult(
                        cachePath, resolvedChannel.channel(), installed, artifact, Instant.now(), objectMapper);
            }
            boolean sameVersion = installed.version().equals(normalizeVersion(artifact.version()));
            int versionComparison = compareVersions(artifact.version(), installed.version());
            boolean needsApply = shouldApply(version, sameVersion, versionComparison, force);
            planned.add(new PlannedUpdate(installed, artifact, false, sameVersion, versionComparison, needsApply));
        }

        InstalledDistribution activeLocalRuntime = installedOverlays.stream()
                .filter(overlay -> "local-runtime".equals(overlay.variant()))
                .findFirst()
                .orElse(null);

        for (InstalledDistribution overlay : selectedOverlays) {
            InstalledDistribution resolveTarget = overlay;
            ReleaseArtifact overlayArtifact = null;
            boolean backendUpgraded = false;
            InstalledDistribution alignedTarget = alignOverlayWithLocalRuntime(overlay, activeLocalRuntime);
            if (alignedTarget != null) {
                try {
                    overlayArtifact = releaseResolver.resolve(alignedTarget, version, baseUrl, includePrerelease);
                    resolveTarget = alignedTarget;
                    backendUpgraded = true;
                } catch (Exception alignedError) {
                    if ("pipeline-serving".equals(overlay.variant())) {
                        String message = "no " + alignedTarget.backendProfile()
                                + " archive was found; local-runtime (" + activeLocalRuntime.backendProfile()
                                + ") already provides the matching lib/kompile-pipeline-serving.jar";
                        if (!componentFilter.isEmpty()) {
                            err.println("Could not resolve a compatible update for component "
                                    + overlay.variant() + " (" + alignedTarget.distributionClassifier() + "): "
                                    + message);
                            err.println("Refusing to downgrade lib/kompile-pipeline-serving.jar to "
                                    + overlay.backendProfile() + ".");
                            return 1;
                        }
                        out.println("Skipping component " + overlay.variant()
                                + " (" + overlay.backendProfile() + "): " + message + ".");
                        continue;
                    }
                    // model-staging is not bundled in local-runtime; fall back to its recorded archive
                    // while install.sh preserves local-runtime's backend metadata.
                }
            }
            if (overlayArtifact == null) {
                try {
                    overlayArtifact = releaseResolver.resolve(resolveTarget, version, baseUrl, includePrerelease);
                } catch (Exception e) {
                    if (!componentFilter.isEmpty()) {
                        err.println("Could not resolve a compatible update for component "
                                + resolveTarget.variant() + " (" + resolveTarget.distributionClassifier() + "): "
                                + usefulMessage(e));
                        err.println("No fallback variant or backend was selected; the installed lane was left unchanged.");
                        return 1;
                    }
                    err.println("Skipping component " + resolveTarget.variant()
                            + " (" + resolveTarget.distributionClassifier() + "): " + usefulMessage(e));
                    continue;
                }
            }
            boolean sameVersion = overlay.version().equals(normalizeVersion(overlayArtifact.version()));
            int versionComparison = compareVersions(overlayArtifact.version(), overlay.version());
            boolean needsApply = backendUpgraded || shouldApply(version, sameVersion, versionComparison, force);
            planned.add(new PlannedUpdate(resolveTarget, overlayArtifact, true, sameVersion, versionComparison, needsApply));
        }

        for (PlannedUpdate entry : planned) {
            printResolution(entry.target(), entry.artifact(), resolvedChannel, entry.overlay());
            if (!entry.needsApply() || check) {
                printTargetStatus(entry.target(), entry.artifact(), entry.overlay(),
                        version, entry.sameVersion(), entry.versionComparison());
            }
        }
        if (check) {
            return 0;
        }

        List<PlannedUpdate> toApply = planned.stream().filter(PlannedUpdate::needsApply).toList();
        if (toApply.isEmpty()) {
            return 0;
        }

        boolean hasWindowsBaseUpdate = false;
        for (PlannedUpdate entry : toApply) {
            InstalledDistribution target = entry.target();
            boolean isWindowsTarget = DistributionArchiveInstaller.isWindowsDeferredUpdateTarget(target.platform());
            if (isWindowsTarget && updateApplier == null) {
                err.println("Windows updates require the built-in Java updater; the legacy bash installer is not supported on Windows.");
                err.println("Close Kompile and run the installer for " + entry.artifact().version()
                        + " with variant " + target.variant() + " at " + target.root() + ".");
                return 3;
            }
            if (isWindowsTarget && !entry.overlay()) {
                hasWindowsBaseUpdate = true;
            }
        }

        // On Windows, apply companion overlays synchronously first and run the base CLI update last
        // so the detached post-exit promoter runs right as this process exits.
        List<PlannedUpdate> orderedToApply = hasWindowsBaseUpdate
                ? toApply.stream()
                        .sorted((a, b) -> Boolean.compare(b.overlay(), a.overlay()))
                        .toList()
                : toApply;

        if (updateApplier != null) {
            try {
                for (PlannedUpdate entry : orderedToApply) {
                    int rc = updateApplier.apply(entry.target(), entry.artifact(), entry.overlay(),
                            force, verbose, out, err);
                    if (rc != 0) {
                        if (entry.overlay()) {
                            err.println("Kompile component updater failed for " + entry.target().variant()
                                    + " (exit code " + rc + ").");
                        } else {
                            err.println("Kompile updater failed (exit code " + rc + ").");
                        }
                        return rc;
                    }
                    if (entry.overlay()) {
                        clearBootInfExtracted(entry.target().root());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                err.println("Kompile update was interrupted.");
                return 1;
            } catch (IOException | RuntimeException e) {
                err.println("Kompile update failed: " + usefulMessage(e));
                return 1;
            }
        } else {
            Path installer = null;
            try {
                installer = installerMaterializer.materialize();
                Map<String, String> childEnvironment = installerEnvironment(environment, installed.root());
                String configuredBash = environment.get("KOMPILE_BASH");
                for (PlannedUpdate entry : toApply) {
                    List<String> command = entry.overlay()
                            ? overlayInstallerCommand(installer, entry.target(), entry.artifact(),
                                    force, verbose, configuredBash)
                            : installerCommand(installer, entry.target(), entry.artifact(),
                                    force, verbose, configuredBash);
                    int launchCode = installerLauncher.launch(command, childEnvironment);
                    if (launchCode != 0) {
                        if (entry.overlay()) {
                            err.println("Kompile component updater failed for " + entry.target().variant()
                                    + " (exit code " + launchCode + ").");
                        } else {
                            err.println("Kompile updater failed (exit code " + launchCode + ").");
                        }
                        return launchCode;
                    }
                    if (entry.overlay()) {
                        clearBootInfExtracted(entry.target().root());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                err.println("Kompile update launch was interrupted.");
                return 1;
            } catch (IOException | RuntimeException e) {
                err.println("Could not start the Kompile updater: " + usefulMessage(e));
                return 1;
            } finally {
                deleteQuietly(installer);
            }
        }

        UpdateCheckNotifier.invalidateCache(cachePath);
        boolean updatedBase = toApply.stream().anyMatch(entry -> !entry.overlay());
        List<String> updatedComponents = toApply.stream()
                .filter(PlannedUpdate::overlay)
                .map(entry -> entry.target().variant() + " " + entry.artifact().version())
                .toList();
        if (updatedBase) {
            String baseVersion = toApply.stream()
                    .filter(entry -> !entry.overlay())
                    .findFirst()
                    .map(entry -> entry.artifact().version())
                    .orElse("");
            if (hasWindowsBaseUpdate) {
                Path logPath = installed.root().resolve(DistributionArchiveInstaller.WINDOWS_UPDATE_LOG_NAME);
                if (updatedComponents.isEmpty()) {
                    out.println("Kompile update to " + baseVersion
                            + " staged and applying automatically as Kompile exits (log: " + logPath + ").");
                } else {
                    out.println("Kompile update to " + baseVersion
                            + " staged (components updated: " + String.join(", ", updatedComponents)
                            + ") and applying automatically as Kompile exits (log: " + logPath + ").");
                }
            } else if (updatedComponents.isEmpty()) {
                out.println("Kompile updated to " + baseVersion + ". Restart running Kompile services to use it.");
            } else {
                out.println("Kompile updated to " + baseVersion
                        + " (components: " + String.join(", ", updatedComponents)
                        + "). Restart running Kompile services to use it.");
            }
        } else {
            out.println("Kompile components updated (" + String.join(", ", updatedComponents)
                    + "). Restart running Kompile services to use them.");
        }
        return 0;
    }

    private static boolean shouldApply(String requestedVersion, boolean sameVersion,
                                       int versionComparison, boolean force) {
        if (requestedVersion == null) {
            return versionComparison > 0 || (versionComparison == 0 && force);
        }
        return !sameVersion || force;
    }

    static InstalledDistribution alignOverlayWithLocalRuntime(
            InstalledDistribution overlay, InstalledDistribution localRuntime) {
        if (overlay == null || localRuntime == null) {
            return null;
        }
        if (!"pipeline-serving".equals(overlay.variant()) && !"model-staging".equals(overlay.variant())) {
            return null;
        }
        String activeBackend = localRuntime.backendProfile();
        if (activeBackend == null || activeBackend.isBlank()
                || "none".equals(activeBackend) || "cpu".equals(activeBackend)) {
            return null;
        }
        if (activeBackend.equals(overlay.backendProfile())) {
            return null;
        }
        String localClassifier = localRuntime.distributionClassifier();
        if (localClassifier == null || !localClassifier.startsWith("local-runtime-")) {
            return null;
        }
        String laneSuffix = localClassifier.substring("local-runtime-".length());
        return new InstalledDistribution(
                overlay.root(),
                overlay.version(),
                overlay.variant(),
                localRuntime.platform(),
                activeBackend,
                overlay.variant() + "-" + laneSuffix);
    }

    private void printTargetStatus(
            InstalledDistribution target,
            ReleaseArtifact artifact,
            boolean overlay,
            String requestedVersion,
            boolean sameVersion,
            int versionComparison) {
        String label = overlay ? "Component " + target.variant() : "Kompile";
        if (requestedVersion == null && (versionComparison < 0 || (versionComparison == 0 && !force))) {
            out.println(sameVersion
                    ? label + " is up to date."
                    : "No newer compatible release was found"
                            + (overlay ? " for " + target.variant() : "")
                            + " (newest: " + artifact.version() + ").");
            return;
        }
        if (check) {
            if (sameVersion) {
                out.println(label + " is up to date.");
            } else if (versionComparison > 0) {
                out.println((overlay ? "Update available (" + target.variant() + "): " : "Update available: ")
                        + target.version() + " -> " + artifact.version());
            } else {
                out.println("Requested version " + artifact.version() + " is older than " + target.version() + ".");
            }
            return;
        }
        if (sameVersion && !force) {
            out.println(label + " is already at " + target.version() + ". Use --force to reinstall it.");
        }
    }

    private List<String> parseRequestedComponents() {
        if (requestedComponents == null || requestedComponents.isEmpty()) {
            return List.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String raw : requestedComponents) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String token = normalizeComponentName(raw);
            if (!COMPANION_OVERLAY_VARIANT_SET.contains(token)) {
                throw new IllegalArgumentException("Unknown component '" + raw.trim()
                        + "' (supported: " + String.join(", ", COMPANION_OVERLAY_VARIANTS) + ").");
            }
            normalized.add(token);
        }
        return List.copyOf(normalized);
    }

    static String normalizeComponentName(String raw) {
        String token = raw.trim().toLowerCase(Locale.ROOT);
        if (token.startsWith("kompile-")) {
            token = token.substring("kompile-".length());
        }
        if ("staging".equals(token)) {
            return "model-staging";
        }
        return token;
    }

    private UpdateChannel parseCliChannelOverride() {
        if (prerelease && stable) {
            throw new IllegalArgumentException("Cannot combine --prerelease and --stable.");
        }
        UpdateChannel parsed = null;
        if (requestedChannel != null && !requestedChannel.isBlank()) {
            parsed = UpdateChannel.parse(requestedChannel);
        }
        if (prerelease) {
            if (parsed != null && parsed != UpdateChannel.PRERELEASE) {
                throw new IllegalArgumentException(
                        "Cannot combine --channel " + parsed.id() + " with --prerelease.");
            }
            return UpdateChannel.PRERELEASE;
        }
        if (stable) {
            if (parsed != null && parsed != UpdateChannel.STABLE) {
                throw new IllegalArgumentException(
                        "Cannot combine --channel " + parsed.id() + " with --stable.");
            }
            return UpdateChannel.STABLE;
        }
        return parsed;
    }

    private void printResolution(
            InstalledDistribution installed,
            ReleaseArtifact artifact,
            UpdateConfig.ResolvedChannel resolvedChannel,
            boolean overlay) {
        out.println(overlay ? "Kompile component update (" + installed.variant() + ")" : "Kompile update");
        out.println("  Install:    " + installed.root());
        out.println("  Channel:    " + resolvedChannel.channel().id()
                + " (" + resolvedChannel.source().label() + ")");
        out.println("  Current:    " + installed.version());
        out.println("  Target:     " + artifact.version());
        out.println("  Variant:    " + installed.variant());
        out.println("  Backend:    " + installed.backendProfile());
        out.println("  Classifier: " + installed.distributionClassifier());
        out.println("  Archive:    " + artifact.archiveUri());
    }

    private void printUnmanagedRuntimeGuidance(Path root) {
        err.println("Expected managed distribution metadata at " + root.resolve(".dist-info.json") + ".");
        err.println("JBang/stable-JAR runs must refresh their catalog/version; source or --dev installs must be rebuilt;");
        err.println("Docker installs must pull a new image; component-only installs use 'kompile install ... --force'.");
    }

    static boolean currentRuntimeIsManaged() {
        return samePath(currentInstallRoot(), runningDistributionRoot());
    }

    static Path selectInstallRoot(Path configuredRoot, boolean explicitlyConfigured, Path runtimeRoot) {
        return !explicitlyConfigured && runtimeRoot != null ? runtimeRoot : configuredRoot;
    }

    static Path currentInstallRoot() {
        Path configured = KompileHome.installDirectory().toPath();
        return selectInstallRoot(configured, hasExplicitInstallRoot(), runningDistributionRoot());
    }

    private static boolean hasExplicitInstallRoot() {
        return hasText(System.getProperty("kompile.install.dir"))
                || hasText(System.getenv("KOMPILE_INSTALL_DIR"))
                || hasText(System.getProperty("kompile.dist.home"))
                || hasText(System.getenv("KOMPILE_DIST_HOME"));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static Path runningDistributionRoot() {
        Path nativeRoot = distributionRoot(NativeImageInfo.getExecutablePathAsPath());
        if (nativeRoot != null) return nativeRoot;
        try {
            URI location = UpdateCommand.class.getProtectionDomain().getCodeSource().getLocation().toURI();
            return "file".equalsIgnoreCase(location.getScheme())
                    ? distributionRoot(Path.of(location))
                    : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Path distributionRoot(Path artifact) {
        java.io.File root = KompileHome.inferDistributionHome(artifact);
        return root == null ? null : root.toPath();
    }

    private static boolean samePath(Path first, Path second) {
        if (first == null || second == null) return false;
        try {
            return Files.isSameFile(first, second);
        } catch (IOException ignored) {
            return first.toAbsolutePath().normalize().equals(second.toAbsolutePath().normalize());
        }
    }

    static InstalledDistribution readInstalledDistribution(
            Path root, String currentPlatform, ObjectMapper objectMapper) throws IOException {
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("installation directory does not exist: " + root);
        }
        Path resolvedRoot = root.toRealPath();
        Path metadata = resolvedRoot.resolve(".dist-info.json");
        if (!Files.isRegularFile(metadata)) {
            InstalledDistribution reconstructed = reconstructBaseDistribution(
                    resolvedRoot, null, null, null, currentPlatform, objectMapper);
            if (reconstructed != null) {
                return reconstructed;
            }
            throw new IllegalArgumentException("this is not a managed distribution (missing .dist-info.json)");
        }
        return readDistributionMetadata(resolvedRoot, metadata, currentPlatform, objectMapper, null);
    }

    static List<InstalledDistribution> readInstalledOverlays(
            Path root, String currentPlatform, ObjectMapper objectMapper) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        Path resolvedRoot = root.toRealPath();
        List<InstalledDistribution> overlays = new ArrayList<>();
        for (String overlayVariant : COMPANION_OVERLAY_VARIANTS) {
            Path metadata = resolvedRoot.resolve("." + overlayVariant + "-dist-info.json");
            if (Files.isRegularFile(metadata)) {
                InstalledDistribution parsed = readOverlayDistributionResilient(
                        resolvedRoot, metadata, currentPlatform, objectMapper, overlayVariant);
                if (parsed != null) {
                    overlays.add(parsed);
                }
            } else if ("local-runtime".equals(overlayVariant)) {
                InstalledDistribution fallback = readLocalRuntimeFallbackMetadata(
                        resolvedRoot, currentPlatform, objectMapper);
                if (fallback != null) {
                    overlays.add(fallback);
                }
            }
        }
        return List.copyOf(overlays);
    }

    private static InstalledDistribution readOverlayDistributionResilient(
            Path resolvedRoot,
            Path metadata,
            String currentPlatform,
            ObjectMapper objectMapper,
            String overlayVariant) {
        try {
            return readDistributionMetadata(resolvedRoot, metadata, currentPlatform, objectMapper, overlayVariant);
        } catch (IOException | IllegalArgumentException corrupt) {
            if (!isOverlayPayloadPresent(resolvedRoot, overlayVariant)) {
                return null;
            }
            InstalledDistribution repaired = reconstructOverlayDistribution(
                    resolvedRoot, metadata, null, overlayVariant, currentPlatform, objectMapper);
            if (repaired != null) {
                persistDistributionMetadata(resolvedRoot, metadata, repaired, null, objectMapper, false);
            }
            return repaired;
        }
    }

    private static InstalledDistribution readLocalRuntimeFallbackMetadata(
            Path resolvedRoot, String currentPlatform, ObjectMapper objectMapper) throws IOException {
        Path runtimeJar = resolvedRoot.resolve("lib").resolve("kompile-local-runtime.jar");
        Path infoFile = resolvedRoot.resolve(InstallLocalRuntime.LOCAL_RUNTIME_INFO_FILE);
        if (!Files.isRegularFile(runtimeJar) || !Files.isRegularFile(infoFile)) {
            return null;
        }
        JsonNode info = readJsonObjectQuietly(infoFile, objectMapper);
        String recordedPlatform = info != null
                ? safeOptionalToken(info, "platform", currentPlatform)
                : currentPlatform;
        if (!"any".equals(recordedPlatform) && !"noarch".equals(recordedPlatform)
                && !recordedPlatform.equals(currentPlatform)) {
            return null;
        }
        String inferredBackend = inferInstalledLocalRuntimeBackend(resolvedRoot);
        String backendProfile = info != null
                ? safeOptionalToken(info, "backendProfile", inferredBackend)
                : inferredBackend;
        String version = info != null ? safeOptionalToken(info, "version", "") : "";
        if (version.isBlank()) {
            version = readVersionFromRoot(resolvedRoot, objectMapper);
        }
        String classifier = ("none".equals(backendProfile) || "cpu".equals(backendProfile))
                ? "local-runtime-" + recordedPlatform
                : "local-runtime-" + recordedPlatform + "-" + backendProfile;
        InstalledDistribution overlay = new InstalledDistribution(
                resolvedRoot, normalizeVersion(version), "local-runtime",
                recordedPlatform, backendProfile, classifier);
        persistDistributionMetadata(
                resolvedRoot, resolvedRoot.resolve(".local-runtime-dist-info.json"),
                overlay, null, objectMapper, false);
        return overlay;
    }

    private static InstalledDistribution readDistributionMetadata(
            Path resolvedRoot,
            Path metadata,
            String currentPlatform,
            ObjectMapper objectMapper,
            String expectedOverlayVariant) throws IOException {
        String rawMetadata = Files.readString(metadata, java.nio.charset.StandardCharsets.UTF_8);
        boolean hadBom = !rawMetadata.isEmpty() && rawMetadata.charAt(0) == '\uFEFF';
        if (hadBom) {
            rawMetadata = rawMetadata.substring(1);
        }
        JsonNode parsedNode = null;
        try {
            if (!rawMetadata.isBlank()) {
                parsedNode = objectMapper.readTree(rawMetadata);
            }
        } catch (IOException corruptJson) {
            if (expectedOverlayVariant == null) {
                InstalledDistribution repaired = reconstructBaseDistribution(
                        resolvedRoot, metadata, null, null, currentPlatform, objectMapper);
                if (repaired != null) {
                    return repaired;
                }
            }
            throw corruptJson;
        }
        if (parsedNode == null || !parsedNode.isObject()) {
            if (expectedOverlayVariant == null) {
                InstalledDistribution repaired = reconstructBaseDistribution(
                        resolvedRoot, metadata, null, null, currentPlatform, objectMapper);
                if (repaired != null) {
                    return repaired;
                }
            }
            throw new IllegalArgumentException("corrupt metadata in " + metadata.getFileName());
        }
        com.fasterxml.jackson.databind.node.ObjectNode json =
                (com.fasterxml.jackson.databind.node.ObjectNode) parsedNode;
        String version = safeOptionalToken(json, "version", "");
        String variant = safeOptionalToken(json, "variant", "");
        String installedPlatform = safeOptionalToken(json, "platform", "");
        String classifier = safeOptionalToken(json, "distributionClassifier", "");
        String backendProfile = safeOptionalToken(json, "backendProfile", "none");
        boolean needsPatch = hadBom;

        if (expectedOverlayVariant != null) {
            if (variant.isBlank() || !expectedOverlayVariant.equals(variant)) {
                if (isOverlayPayloadPresent(resolvedRoot, expectedOverlayVariant)) {
                    InstalledDistribution repaired = reconstructOverlayDistribution(
                            resolvedRoot, metadata, json, expectedOverlayVariant, currentPlatform, objectMapper);
                    if (repaired != null) {
                        persistDistributionMetadata(resolvedRoot, metadata, repaired, json, objectMapper, false);
                        return repaired;
                    }
                }
                throw new IllegalArgumentException("overlay metadata " + metadata.getFileName()
                        + " declares unexpected variant: " + variant);
            }
        } else if (variant.isBlank() || !SUPPORTED_VARIANTS.contains(variant)) {
            InstalledDistribution recovered = recoverClobberedBaseDistribution(
                    resolvedRoot, metadata, version, variant, currentPlatform, json, objectMapper);
            if (recovered != null) {
                return recovered;
            }
            InstalledDistribution repaired = reconstructBaseDistribution(
                    resolvedRoot, metadata, json, version, currentPlatform, objectMapper);
            if (repaired != null) {
                return repaired;
            }
            throw new IllegalArgumentException("unsupported installed variant: " + variant);
        }

        if (version.isBlank()) {
            version = readVersionFromRoot(resolvedRoot, objectMapper);
            needsPatch = true;
        }
        if (installedPlatform.isBlank()) {
            installedPlatform = (expectedOverlayVariant != null && isPortableOverlayVariant(expectedOverlayVariant))
                    ? "any"
                    : currentPlatform;
            needsPatch = true;
        }
        boolean platformNeutral = "any".equals(installedPlatform) || "noarch".equals(installedPlatform);
        if (!platformNeutral && !installedPlatform.equals(currentPlatform)) {
            throw new IllegalArgumentException("installed platform " + installedPlatform
                    + " does not match this machine (" + currentPlatform + ")");
        }
        // Slim cli-harness archives are backend-agnostic (backendProfile=none) even when a
        // local-runtime companion overlay or peer deploy has stamped a backend into .dist-info.json.
        if (expectedOverlayVariant == null && "cli-harness".equals(variant)) {
            if (!"none".equals(backendProfile)) {
                backendProfile = "none";
                needsPatch = true;
            }
            String backendSuffixedPrefix = "cli-harness-" + installedPlatform + "-";
            if (classifier.startsWith(backendSuffixedPrefix)) {
                classifier = "cli-harness-" + installedPlatform;
                needsPatch = true;
            }
        }
        boolean classifierMatches = !classifier.isBlank()
                && (classifier.equals(variant)
                || (classifier.startsWith(variant + "-") && classifier.contains(installedPlatform)));
        if (!classifierMatches) {
            classifier = computeClassifier(variant, installedPlatform, backendProfile);
            needsPatch = true;
        }

        InstalledDistribution resolved = new InstalledDistribution(
                resolvedRoot, normalizeVersion(version), variant, installedPlatform, backendProfile, classifier);
        if (needsPatch) {
            persistDistributionMetadata(
                    resolvedRoot, metadata, resolved, json, objectMapper, expectedOverlayVariant == null);
        }
        return resolved;
    }

    /**
     * Self-heals installations where a companion overlay (e.g. {@code local-runtime} installed by an
     * earlier Windows {@code install.ps1}) overwrote {@code .dist-info.json}. Preserves the overlay
     * metadata under {@code .<overlay>-dist-info.json} so companion updates continue working, infers
     * the actual base distribution variant from the installed binaries/JARs, and patches
     * {@code .dist-info.json} (and its digest in {@code manifest.sha256}) on disk.
     */
    private static InstalledDistribution recoverClobberedBaseDistribution(
            Path resolvedRoot,
            Path metadata,
            String version,
            String clobberingVariant,
            String currentPlatform,
            com.fasterxml.jackson.databind.node.ObjectNode clobberingJson,
            ObjectMapper objectMapper) {
        if (clobberingVariant == null || !COMPANION_OVERLAY_VARIANT_SET.contains(clobberingVariant)) {
            return null;
        }
        String inferredVariant = inferBaseVariantFromInstalledFiles(resolvedRoot);
        if (inferredVariant == null) {
            return null;
        }
        Path overlayDistInfo = resolvedRoot.resolve("." + clobberingVariant + "-dist-info.json");
        if (!Files.isRegularFile(overlayDistInfo) || readJsonObjectQuietly(overlayDistInfo, objectMapper) == null) {
            try {
                // Write BOM-free overlay metadata so future overlay updates parse cleanly.
                String cleanOverlay = objectMapper.writerWithDefaultPrettyPrinter()
                        .writeValueAsString(clobberingJson) + "\n";
                writeFileAtomically(overlayDistInfo, cleanOverlay);
            } catch (IOException ignored) {
                // Best effort preservation; base update still proceeds safely.
            }
        }
        String effectiveVersion = !version.isBlank() ? version : readVersionFromRoot(resolvedRoot, objectMapper);
        String normalizedVersion = normalizeVersion(effectiveVersion);
        String classifier = inferredVariant + "-" + currentPlatform;
        InstalledDistribution recovered = new InstalledDistribution(
                resolvedRoot, normalizedVersion, inferredVariant, currentPlatform, "none", classifier);
        persistDistributionMetadata(resolvedRoot, metadata, recovered, null, objectMapper, true);
        return recovered;
    }

    private static InstalledDistribution reconstructBaseDistribution(
            Path resolvedRoot,
            Path metadata,
            com.fasterxml.jackson.databind.node.ObjectNode existing,
            String candidateVersion,
            String currentPlatform,
            ObjectMapper objectMapper) {
        String inferredVariant = inferBaseVariantFromInstalledFiles(resolvedRoot);
        if (inferredVariant == null) {
            return null;
        }
        String version = (candidateVersion != null && !candidateVersion.isBlank())
                ? candidateVersion
                : readVersionFromRoot(resolvedRoot, objectMapper);
        String normalizedVersion = normalizeVersion(version);
        String classifier = inferredVariant + "-" + currentPlatform;
        InstalledDistribution reconstructed = new InstalledDistribution(
                resolvedRoot, normalizedVersion, inferredVariant, currentPlatform, "none", classifier);
        Path target = metadata != null ? metadata : resolvedRoot.resolve(".dist-info.json");
        persistDistributionMetadata(resolvedRoot, target, reconstructed, existing, objectMapper, true);
        return reconstructed;
    }

    private static InstalledDistribution reconstructOverlayDistribution(
            Path resolvedRoot,
            Path metadata,
            com.fasterxml.jackson.databind.node.ObjectNode existing,
            String overlayVariant,
            String currentPlatform,
            ObjectMapper objectMapper) {
        String version = existing != null ? safeOptionalToken(existing, "version", "") : "";
        if (version.isBlank()) {
            version = readVersionFromRoot(resolvedRoot, objectMapper);
        }
        String platform = isPortableOverlayVariant(overlayVariant) ? "any" : currentPlatform;
        String backendProfile = "none";
        if ("local-runtime".equals(overlayVariant)) {
            String existingBackend = existing != null ? safeOptionalToken(existing, "backendProfile", "") : "";
            backendProfile = (!existingBackend.isBlank() && !"none".equals(existingBackend))
                    ? existingBackend
                    : inferInstalledLocalRuntimeBackend(resolvedRoot);
        } else if ("pipeline-serving".equals(overlayVariant)) {
            String existingBackend = existing != null ? safeOptionalToken(existing, "backendProfile", "") : "";
            backendProfile = !existingBackend.isBlank() ? existingBackend : "cpu";
        }
        String classifier = computeClassifier(overlayVariant, platform, backendProfile);
        return new InstalledDistribution(
                resolvedRoot, normalizeVersion(version), overlayVariant, platform, backendProfile, classifier);
    }

    private static String computeClassifier(String variant, String platform, String backendProfile) {
        if ("none".equals(backendProfile) || "cli-harness".equals(variant) || "cli-only".equals(variant)
                || "full".equals(variant) || isPortableOverlayVariant(variant)) {
            return variant + "-" + platform;
        }
        if ("local-runtime".equals(variant) && "cpu".equals(backendProfile)) {
            return "local-runtime-" + platform;
        }
        return variant + "-" + platform + "-" + backendProfile;
    }

    private static boolean isPortableOverlayVariant(String variant) {
        return "contextual-intelligence".equals(variant)
                || "coding-tools".equals(variant)
                || "kourier".equals(variant)
                || "crawl-manager".equals(variant)
                || "model-staging".equals(variant);
    }

    private static boolean isOverlayPayloadPresent(Path root, String overlayVariant) {
        return Files.isRegularFile(root.resolve("lib").resolve("kompile-" + overlayVariant + ".jar"));
    }

    private static String inferInstalledLocalRuntimeBackend(Path root) {
        Path infoFile = root.resolve(InstallLocalRuntime.LOCAL_RUNTIME_INFO_FILE);
        JsonNode info = readJsonObjectQuietly(infoFile, JsonUtils.standardMapper());
        if (info != null) {
            String recorded = safeOptionalToken(info, "backendProfile", "");
            if (!recorded.isBlank() && !"none".equals(recorded)) {
                return recorded;
            }
        }
        Path backendsDir = root.resolve("lib").resolve("backends");
        if (Files.isDirectory(backendsDir)) {
            try (Stream<Path> dirs = Files.list(backendsDir)) {
                List<String> names = dirs.filter(Files::isDirectory)
                        .map(p -> p.getFileName().toString())
                        .filter(n -> SAFE_TOKEN.matcher(n).matches())
                        .sorted()
                        .toList();
                for (String name : names) {
                    if (!"cpu".equals(name)) {
                        return name;
                    }
                }
                if (!names.isEmpty()) {
                    return names.get(0);
                }
            } catch (IOException ignored) {
                // Fall back to cpu.
            }
        }
        return "cpu";
    }

    private static String readVersionFromRoot(Path resolvedRoot, ObjectMapper objectMapper) {
        Path versionFile = resolvedRoot.resolve(".version");
        if (Files.isRegularFile(versionFile)) {
            try {
                String raw = Files.readString(versionFile, java.nio.charset.StandardCharsets.UTF_8);
                if (!raw.isEmpty() && raw.charAt(0) == '\uFEFF') {
                    raw = raw.substring(1);
                }
                String trimmed = raw.trim();
                if (!trimmed.isBlank() && SAFE_TOKEN.matcher(trimmed).matches()) {
                    return trimmed;
                }
            } catch (IOException ignored) {
            }
        }
        Path baseDistInfo = resolvedRoot.resolve(".dist-info.json");
        JsonNode baseNode = readJsonObjectQuietly(baseDistInfo, objectMapper);
        if (baseNode != null) {
            String v = safeOptionalToken(baseNode, "version", "");
            if (!v.isBlank()) {
                return v;
            }
        }
        try {
            String runtimeVersion = Info.getVersion();
            if (runtimeVersion != null && !runtimeVersion.isBlank()) {
                String trimmed = runtimeVersion.trim();
                if (SAFE_TOKEN.matcher(trimmed).matches() && !trimmed.endsWith("-SNAPSHOT")) {
                    return trimmed;
                }
            }
        } catch (Throwable ignored) {
        }
        return "0.0.0";
    }

    private static JsonNode readJsonObjectQuietly(Path file, ObjectMapper objectMapper) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            String raw = Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
            if (!raw.isEmpty() && raw.charAt(0) == '\uFEFF') {
                raw = raw.substring(1);
            }
            if (raw.isBlank()) {
                return null;
            }
            JsonNode parsed = objectMapper.readTree(raw);
            return parsed != null && parsed.isObject() ? parsed : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String safeOptionalToken(JsonNode json, String field, String defaultValue) {
        if (json == null || !json.isObject()) {
            return defaultValue;
        }
        JsonNode value = json.path(field);
        if (!value.isTextual() || value.asText().isBlank()) {
            return defaultValue;
        }
        String trimmed = value.asText().trim();
        return SAFE_TOKEN.matcher(trimmed).matches() ? trimmed : defaultValue;
    }

    private static void persistDistributionMetadata(
            Path resolvedRoot,
            Path target,
            InstalledDistribution dist,
            com.fasterxml.jackson.databind.node.ObjectNode existing,
            ObjectMapper objectMapper,
            boolean refreshBaseManifest) {
        try {
            com.fasterxml.jackson.databind.node.ObjectNode outNode = existing != null
                    ? existing.deepCopy()
                    : objectMapper.createObjectNode();
            outNode.put("version", dist.version());
            outNode.put("variant", dist.variant());
            outNode.put("platform", dist.platform());
            outNode.put("backendProfile", dist.backendProfile());
            outNode.put("distributionClassifier", dist.distributionClassifier());
            String content = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(outNode) + "\n";
            writeFileAtomically(target, content);
            if (refreshBaseManifest) {
                Path manifestPath = resolvedRoot.resolve("manifest.sha256");
                if (Files.isRegularFile(manifestPath)) {
                    DistributionArchiveInstaller.refreshManifestDigestIfPresent(
                            manifestPath, ".dist-info.json", target);
                }
            }
        } catch (IOException ignored) {
            // Best-effort disk patch: callers still receive the repaired in-memory InstalledDistribution.
        }
    }

    private static void writeFileAtomically(Path target, String content) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent, target.getFileName().toString() + ".", ".tmp");
        try {
            Files.writeString(temp, content, java.nio.charset.StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static String inferBaseVariantFromInstalledFiles(Path root) {
        if (Files.isRegularFile(root.resolve("lib").resolve("kompile-server.jar"))
                || Files.isRegularFile(root.resolve("bin").resolve("kompile-server"))
                || Files.isRegularFile(root.resolve("bin").resolve("kompile-server.exe"))) {
            return "full";
        }
        if (Files.isRegularFile(root.resolve("lib").resolve("kompile-chat-harness.jar"))
                || Files.isRegularFile(root.resolve("lib").resolve("kompile-cli-harness.jar"))
                || Files.isRegularFile(root.resolve("bin").resolve("kompile-chat-harness"))
                || Files.isRegularFile(root.resolve("bin").resolve("kompile-chat-harness.cmd"))
                || Files.isRegularFile(root.resolve("bin").resolve("kompile-chat-harness.exe"))) {
            return "cli-harness";
        }
        if (Files.isRegularFile(root.resolve("lib").resolve("kompile-cli.jar"))
                || Files.isRegularFile(root.resolve("bin").resolve("kompile"))
                || Files.isRegularFile(root.resolve("bin").resolve("kompile.cmd"))
                || Files.isRegularFile(root.resolve("bin").resolve("kompile.exe"))) {
            return "cli-only";
        }
        return null;
    }

    private static String requiredToken(JsonNode json, String field) {
        JsonNode value = json.path(field);
        if (!value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("missing " + field + " in .dist-info.json");
        }
        return validateToken(field, value.asText().trim());
    }

    private static String optionalToken(JsonNode json, String field, String defaultValue) {
        JsonNode value = json.path(field);
        String result = value.isTextual() && !value.asText().isBlank()
                ? value.asText().trim()
                : defaultValue;
        return validateToken(field, result);
    }

    private static String validateToken(String name, String value) {
        if (!SAFE_TOKEN.matcher(value).matches()) {
            throw new IllegalArgumentException("unsafe " + name + " in .dist-info.json: " + value);
        }
        return value;
    }

    static List<String> installerCommand(
            Path installer,
            InstalledDistribution installed,
            ReleaseArtifact artifact,
            boolean force,
            boolean verbose,
            String configuredBash) {
        String bash = configuredBash == null || configuredBash.isBlank() ? "bash" : configuredBash.trim();
        List<String> command = new ArrayList<>();
        command.add(bash);
        command.add(installer.toString());
        command.add("--update");
        command.add("--version");
        command.add(artifact.version());
        command.add("--variant");
        command.add(installed.variant());
        if (!"none".equals(installed.backendProfile())) {
            command.add("--backend-profile");
            command.add(installed.backendProfile());
        }
        command.add("--distribution-classifier");
        command.add(installed.distributionClassifier());
        command.add("--dir");
        command.add(installed.root().toString());
        command.add("--archive-url");
        command.add(formatInstallerUri(artifact.archiveUri()));
        command.add("--checksum-url");
        command.add(formatInstallerUri(artifact.checksumUri()));
        if (force) command.add("--force");
        if (verbose) command.add("--verbose");
        return List.copyOf(command);
    }

    static List<String> overlayInstallerCommand(
            Path installer,
            InstalledDistribution installed,
            ReleaseArtifact artifact,
            boolean force,
            boolean verbose,
            String configuredBash) {
        String bash = configuredBash == null || configuredBash.isBlank() ? "bash" : configuredBash.trim();
        List<String> command = new ArrayList<>();
        command.add(bash);
        command.add(installer.toString());
        command.add("--no-modify-path");
        command.add("--version");
        command.add(artifact.version());
        command.add("--variant");
        command.add(installed.variant());
        if (!"none".equals(installed.backendProfile())) {
            command.add("--backend-profile");
            command.add(installed.backendProfile());
        }
        command.add("--distribution-classifier");
        command.add(installed.distributionClassifier());
        command.add("--dir");
        command.add(installed.root().toString());
        command.add("--archive-url");
        command.add(formatInstallerUri(artifact.archiveUri()));
        command.add("--checksum-url");
        command.add(formatInstallerUri(artifact.checksumUri()));
        if (force) command.add("--force");
        if (verbose) command.add("--verbose");
        return List.copyOf(command);
    }

    private static void clearBootInfExtracted(Path installRoot) {
        Path extracted = installRoot.resolve("lib").resolve(".boot-inf-extracted");
        if (!Files.exists(extracted)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(extracted)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Best-effort cache cleanup after swapping an overlay JAR.
                }
            });
        } catch (IOException ignored) {
            // Best-effort cache cleanup.
        }
    }

    static String formatInstallerUri(URI uri) {
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return Path.of(uri).toUri().toString();
        }
        return uri.toString();
    }

    static Map<String, String> installerEnvironment(Map<String, String> source, Path installRoot) {
        Map<String, String> result = new HashMap<>(source);
        UPDATE_CONTROL_ENV.forEach(result::remove);
        result.put("KOMPILE_INSTALL_DIR", installRoot.toString());
        result.put("KOMPILE_DEV", "0");
        result.put("KOMPILE_MODIFY_PATH", "0");
        return Map.copyOf(result);
    }

    public static Path materializeBundledInstaller() throws IOException {
        ClassLoader loader = UpdateCommand.class.getClassLoader();
        try (InputStream input = loader.getResourceAsStream(INSTALLER_RESOURCE)) {
            if (input == null) {
                throw new IOException("bundled installer resource is missing: " + INSTALLER_RESOURCE);
            }
            Path installer = SessionTmpPaths.createTempFile("kompile-update-installer-", ".sh");
            Files.copy(input, installer, StandardCopyOption.REPLACE_EXISTING);
            return installer;
        }
    }

    private static int applyWithJavaInstaller(
            InstalledDistribution target,
            ReleaseArtifact artifact,
            boolean overlay,
            boolean force,
            boolean verbose,
            PrintWriter out,
            PrintWriter err) throws IOException, InterruptedException {
        DistributionArchiveInstaller installer = new DistributionArchiveInstaller();
        DistributionArchiveInstaller.InstallRequest req = new DistributionArchiveInstaller.InstallRequest(
                target.root(),
                artifact.version(),
                target.variant(),
                target.platform(),
                target.backendProfile(),
                target.distributionClassifier(),
                artifact.archiveName(),
                artifact.archiveUri(),
                artifact.checksumUri(),
                !overlay,
                overlay,
                force,
                verbose,
                0
        );
        installer.install(req, out, err);
        return 0;
    }

    private static int launchInstaller(
            List<String> command, Map<String, String> environment)
            throws IOException, InterruptedException {
        ProcessBuilder processBuilder = new ProcessBuilder(command).inheritIO();
        processBuilder.environment().clear();
        processBuilder.environment().putAll(environment);
        Process process = processBuilder.start();
        return process.waitFor();
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) return first.trim();
        if (second != null && !second.isBlank()) return second.trim();
        return null;
    }

    static String normalizeVersion(String version) {
        String normalized = version == null ? "" : version.trim();
        if (normalized.startsWith("v")) normalized = normalized.substring(1);
        if (!SAFE_VERSION.matcher(normalized).matches()) {
            throw new IllegalArgumentException("invalid version: " + version);
        }
        return normalized;
    }

    static int compareVersions(String first, String second) {
        VersionParts left = VersionParts.parse(normalizeVersion(first));
        VersionParts right = VersionParts.parse(normalizeVersion(second));
        int length = Math.max(left.core().size(), right.core().size());
        for (int i = 0; i < length; i++) {
            BigInteger leftPart = i < left.core().size() ? left.core().get(i) : BigInteger.ZERO;
            BigInteger rightPart = i < right.core().size() ? right.core().get(i) : BigInteger.ZERO;
            int comparison = leftPart.compareTo(rightPart);
            if (comparison != 0) return comparison;
        }
        if (left.qualifier().isEmpty() && !right.qualifier().isEmpty()) return 1;
        if (!left.qualifier().isEmpty() && right.qualifier().isEmpty()) return -1;
        return compareQualifier(left.qualifier(), right.qualifier());
    }

    private static int compareQualifier(String first, String second) {
        List<String> left = qualifierTokens(first);
        List<String> right = qualifierTokens(second);
        int length = Math.max(left.size(), right.size());
        for (int i = 0; i < length; i++) {
            if (i >= left.size()) return -1;
            if (i >= right.size()) return 1;
            String leftToken = left.get(i);
            String rightToken = right.get(i);
            boolean leftNumeric = Character.isDigit(leftToken.charAt(0));
            boolean rightNumeric = Character.isDigit(rightToken.charAt(0));
            int comparison;
            if (leftNumeric && rightNumeric) {
                comparison = new BigInteger(leftToken).compareTo(new BigInteger(rightToken));
            } else if (leftNumeric != rightNumeric) {
                comparison = leftNumeric ? -1 : 1;
            } else {
                comparison = leftToken.compareToIgnoreCase(rightToken);
            }
            if (comparison != 0) return comparison;
        }
        return first.compareToIgnoreCase(second);
    }

    private static List<String> qualifierTokens(String qualifier) {
        List<String> tokens = new ArrayList<>();
        java.util.regex.Matcher matcher = QUALIFIER_TOKEN.matcher(qualifier);
        while (matcher.find()) tokens.add(matcher.group());
        return List.copyOf(tokens);
    }

    private record VersionParts(List<BigInteger> core, String qualifier) {
        static VersionParts parse(String version) {
            int qualifierIndex = version.indexOf('-');
            String coreValue = qualifierIndex < 0 ? version : version.substring(0, qualifierIndex);
            String qualifier = qualifierIndex < 0 ? "" : version.substring(qualifierIndex + 1);
            List<BigInteger> parts = new ArrayList<>();
            for (String part : coreValue.split("\\.")) {
                if (!part.matches("[0-9]+")) {
                    throw new IllegalArgumentException("version is not comparable: " + version);
                }
                parts.add(new BigInteger(part));
            }
            return new VersionParts(List.copyOf(parts), qualifier);
        }
    }

    private static String usefulMessage(Throwable throwable) {
        String message = throwable.getMessage();
        return message == null || message.isBlank()
                ? throwable.getClass().getSimpleName()
                : message;
    }

    private static void deleteQuietly(Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Best-effort cleanup; the system temporary directory remains the fallback.
        }
    }

    public static final class DefaultReleaseResolver implements ReleaseResolver {
        private final Transport transport;
        private final ObjectMapper objectMapper;
        private final Map<URI, JsonNode> responseCache = new java.util.concurrent.ConcurrentHashMap<>();

        public DefaultReleaseResolver(Transport transport, ObjectMapper objectMapper) {
            this.transport = transport;
            this.objectMapper = objectMapper;
        }

        @Override
        public ReleaseArtifact resolve(
                InstalledDistribution installed, String version, String baseUrl,
                boolean includePrerelease) throws Exception {
            String normalizedVersion = version == null ? null : normalizeVersion(version);
            if (baseUrl != null) {
                if (normalizedVersion == null) {
                    throw new IllegalArgumentException("custom update URLs require an exact version");
                }
                return resolveFromBase(installed, normalizedVersion, baseUrl);
            }

            URI endpoint = normalizedVersion == null
                    ? URI.create(GITHUB_API + "?per_page=100")
                    : URI.create(GITHUB_API + "/tags/v" + normalizedVersion);
            JsonNode response = responseCache.get(endpoint);
            if (response == null) {
                response = objectMapper.readTree(transport.get(endpoint));
                responseCache.put(endpoint, response);
            }
            List<JsonNode> releases = new ArrayList<>();
            if (response.isArray()) {
                response.forEach(releases::add);
            } else if (response.isObject()) {
                releases.add(response);
            } else {
                throw new IOException("GitHub returned an unexpected releases response");
            }

            ReleaseArtifact best = null;
            ReleaseArtifact bestPrerelease = null;
            for (JsonNode release : releases) {
                if (release.path("draft").asBoolean(false)) continue;
                String tag = release.path("tag_name").asText("");
                String candidateVersion;
                try {
                    candidateVersion = normalizeVersion(tag);
                } catch (IllegalArgumentException ignored) {
                    continue; // Model/data releases such as the current `opennlp` tag are not product versions.
                }
                boolean isPrerelease = release.path("prerelease").asBoolean(false)
                        || UpdateChannel.isPrereleaseVersion(candidateVersion);
                if (normalizedVersion != null && !normalizedVersion.equals(candidateVersion)) continue;
                ReleaseArtifact artifact = selectAsset(release, installed, candidateVersion);
                if (artifact == null) continue;
                if (normalizedVersion == null && isPrerelease && !includePrerelease) {
                    if (bestPrerelease == null
                            || compareVersions(artifact.version(), bestPrerelease.version()) > 0) {
                        bestPrerelease = artifact;
                    }
                    continue;
                }
                if (normalizedVersion != null || best == null
                        || compareVersions(artifact.version(), best.version()) > 0) {
                    best = artifact;
                }
            }
            if (best != null) return best;

            String requested = normalizedVersion == null ? "the release catalog" : "v" + normalizedVersion;
            if (bestPrerelease != null) {
                throw new IOException("no stable checksummed " + installed.distributionClassifier()
                        + " archive was found in " + requested
                        + " (newest prerelease: " + bestPrerelease.version()
                        + "; rerun with --channel prerelease or --prerelease)");
            }
            throw new IOException("no checksummed " + installed.distributionClassifier()
                    + " archive was found in " + requested);
        }

        private ReleaseArtifact resolveFromBase(
                InstalledDistribution installed, String version, String baseUrl) throws Exception {
            URI base = validatedBaseUri(baseUrl);
            for (String extension : preferredExtensions(installed.platform())) {
                String name = archiveName(version, installed.distributionClassifier(), extension);
                URI archive = append(base, name);
                URI parts = append(base, name + ".parts");
                URI checksum = append(base, name + ".sha256");
                if ((transport.exists(archive) || transport.exists(parts)) && transport.exists(checksum)) {
                    return new ReleaseArtifact(version, name, archive, checksum);
                }
            }
            throw new IOException("no checksummed " + installed.distributionClassifier()
                    + " archive exists at " + base);
        }

        private ReleaseArtifact selectAsset(
                JsonNode release, InstalledDistribution installed, String version) {
            Map<String, URI> assets = new LinkedHashMap<>();
            for (JsonNode asset : release.path("assets")) {
                String name = asset.path("name").asText("");
                String url = asset.path("browser_download_url").asText("");
                if (!name.isBlank() && !url.isBlank()) assets.put(name, URI.create(url));
            }
            for (String extension : preferredExtensions(installed.platform())) {
                String name = archiveName(version, installed.distributionClassifier(), extension);
                URI checksum = assets.get(name + ".sha256");
                if (checksum == null) continue;
                URI archive = assets.get(name);
                if (archive != null) {
                    return new ReleaseArtifact(version, name, archive, checksum);
                }
                URI parts = assets.get(name + ".parts");
                if (parts != null) {
                    URI logicalArchive = stripPartsSuffix(parts);
                    if (logicalArchive != null) {
                        return new ReleaseArtifact(version, name, logicalArchive, checksum);
                    }
                }
            }
            return null;
        }

        private static URI stripPartsSuffix(URI partsUri) {
            String text = partsUri.toString();
            if (!text.endsWith(".parts")) {
                return null;
            }
            return URI.create(text.substring(0, text.length() - ".parts".length()));
        }

        private static URI validatedBaseUri(String raw) {
            URI base = URI.create(raw.endsWith("/") ? raw : raw + "/");
            String scheme = base.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("https")
                    || scheme.equalsIgnoreCase("file"))) {
                throw new IllegalArgumentException("update URL must use https or file");
            }
            return base;
        }

        private static URI append(URI base, String name) {
            if ("file".equalsIgnoreCase(base.getScheme())) {
                return Path.of(base).resolve(name).toUri();
            }
            return base.resolve(name);
        }

        private static String archiveName(String version, String classifier, String extension) {
            return "kompile-dist-" + version + "-" + classifier + "." + extension;
        }

        private static List<String> preferredExtensions(String platform) {
            return List.of("zip");
        }
    }

    public static final class JdkTransport implements Transport {
        private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(15);
        private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);

        private final HttpClient client;
        private final Duration requestTimeout;
        private final Map<String, String> environment;
        private String githubToken;
        private boolean githubTokenResolved;

        public JdkTransport() {
            this(System.getenv());
        }

        public JdkTransport(Map<String, String> environment) {
            this(environment, DEFAULT_CONNECT_TIMEOUT, DEFAULT_REQUEST_TIMEOUT);
        }

        JdkTransport(Map<String, String> environment, Duration connectTimeout, Duration requestTimeout) {
            this.client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .connectTimeout(connectTimeout != null ? connectTimeout : DEFAULT_CONNECT_TIMEOUT)
                    .build();
            this.requestTimeout = requestTimeout != null ? requestTimeout : DEFAULT_REQUEST_TIMEOUT;
            this.environment = environment == null ? Map.of() : Map.copyOf(environment);
        }

        /** Environment-only resolution (no stored credential); kept for callers without a store. */
        static String githubToken(Map<String, String> environment) {
            try {
                return githubToken(null, environment);
            } catch (IOException impossible) {
                // Only a store read can fail, and no store is consulted here.
                return null;
            }
        }

        /** The stored {@code github} credential first, then GITHUB_TOKEN / GH_TOKEN. */
        static String githubToken(CredentialStore store, Map<String, String> environment) throws IOException {
            Map<String, String> env = environment == null ? Map.of() : environment;
            return GitHubCredentials.resolve(store, null, env::get)
                    .map(GitHubCredentials.Token::value)
                    .orElse(null);
        }

        /** Resolved on the first GitHub API request so other commands never read the credential store. */
        private synchronized String githubToken() throws IOException {
            if (!githubTokenResolved) {
                githubToken = githubToken(CredentialStore.create(), environment);
                githubTokenResolved = true;
            }
            return githubToken;
        }

        static boolean targetsGithubApi(URI uri) {
            return "https".equalsIgnoreCase(uri.getScheme())
                    && "api.github.com".equalsIgnoreCase(uri.getHost());
        }

        static boolean shouldAttachGithubAuth(URI uri, String token) {
            return token != null && !token.isBlank() && targetsGithubApi(uri);
        }

        @Override
        public String get(URI uri) throws IOException, InterruptedException {
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(requestTimeout)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "kompile-update")
                    .GET();
            String token = targetsGithubApi(uri) ? githubToken() : null;
            if (shouldAttachGithubAuth(uri, token)) {
                builder.header("Authorization", "Bearer " + token);
            }
            HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                if ("api.github.com".equalsIgnoreCase(uri.getHost())) {
                    if (status == 403 || status == 429) {
                        throw new IOException("GitHub API rate limit or authorization error (HTTP " + status
                                + "); add a GitHub token (`kompile auth login github --stdin`) "
                                + "or set GH_TOKEN / GITHUB_TOKEN and retry");
                    }
                    if (status == 404 && uri.getPath() != null && uri.getPath().contains("/releases/tags/")) {
                        throw new IOException("release tag not found on GitHub: " + uri);
                    }
                }
                throw new IOException("GET " + uri + " returned HTTP " + status);
            }
            return response.body();
        }

        @Override
        public boolean exists(URI uri) throws IOException, InterruptedException {
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                return Transport.super.exists(uri);
            }
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(requestTimeout)
                    .header("User-Agent", "kompile-update")
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() >= 200 && response.statusCode() < 400;
        }
    }

    /** Show or switch the persisted release channel and startup update-check setting. */
    @CommandLine.Command(
            name = "channel",
            description = "Show or switch the release channel (prerelease [default] or stable).")
    public static final class ChannelCommand implements Callable<Integer> {

        @CommandLine.ParentCommand
        private UpdateCommand parent;

        @CommandLine.Option(names = {"-h", "--help"}, usageHelp = true,
                description = "Show this help message and exit.")
        private boolean help;

        @CommandLine.Parameters(index = "0", arity = "0..1", paramLabel = "CHANNEL",
                description = "Release channel to persist: prerelease or stable.")
        private String targetChannel;

        @CommandLine.Option(names = "--startup-check", paramLabel = "on|off",
                description = "Enable or disable automatic startup update checks.")
        private String startupCheck;

        @Override
        public Integer call() {
            UpdateConfig current = UpdateConfig.load(parent.configPath, parent.objectMapper);
            boolean modified = false;
            UpdateChannel updatedChannel = current.channel();
            boolean updatedStartupCheck = current.checkOnStartup();

            if (targetChannel != null && !targetChannel.isBlank()) {
                try {
                    updatedChannel = UpdateChannel.parse(targetChannel);
                    modified = true;
                } catch (IllegalArgumentException e) {
                    parent.err.println(e.getMessage());
                    return 2;
                }
            }

            if (startupCheck != null && !startupCheck.isBlank()) {
                Boolean parsedToggle = parseToggle(startupCheck);
                if (parsedToggle == null) {
                    parent.err.println("Invalid --startup-check value '" + startupCheck.trim()
                            + "' (expected: on or off).");
                    return 2;
                }
                updatedStartupCheck = parsedToggle;
                modified = true;
            }

            if (modified) {
                UpdateConfig next = new UpdateConfig(
                        updatedChannel, updatedStartupCheck, current.checkIntervalHours());
                Path destination = parent.configPath != null
                        ? parent.configPath
                        : UpdateConfig.defaultConfigPath();
                try {
                    UpdateConfig.save(destination, next, parent.objectMapper);
                } catch (IOException e) {
                    parent.err.println("Could not save update settings to " + destination + ": "
                            + usefulMessage(e));
                    return 1;
                }
                if (targetChannel != null && !targetChannel.isBlank()) {
                    UpdateCheckNotifier.invalidateCache(parent.cachePath);
                }
                current = next;
                if (targetChannel != null && !targetChannel.isBlank()) {
                    parent.out.println("Update channel set to: " + updatedChannel.id());
                }
                if (startupCheck != null && !startupCheck.isBlank()) {
                    parent.out.println("Startup update checks: " + (updatedStartupCheck ? "enabled" : "disabled"));
                }
            }

            UpdateConfig.ResolvedChannel effective;
            try {
                effective = UpdateConfig.resolveChannel(null, parent.environment, current);
            } catch (IllegalArgumentException e) {
                parent.err.println(e.getMessage());
                return 2;
            }

            if (!modified) {
                parent.out.println("Kompile update channel");
                parent.out.println("  Active:        " + effective.channel().id()
                        + " (" + effective.source().label() + ")");
                parent.out.println("  Available:     prerelease (default), stable");
                boolean checksEnabled = UpdateConfig.isStartupCheckEnabled(parent.environment, current);
                parent.out.println("  Startup check: " + (checksEnabled ? "enabled" : "disabled"));
                UpdateCheckNotifier.Snapshot snapshot = UpdateCheckNotifier.readSnapshot(
                        parent.cachePath, parent.objectMapper);
                if (snapshot != null) {
                    parent.out.println("  Last check:    " + Instant.ofEpochMilli(snapshot.checkedAtMillis())
                            + " (" + snapshot.channel().id() + ", latest " + snapshot.latestVersion() + ")");
                }
            } else if (effective.source() == UpdateConfig.ChannelSource.ENVIRONMENT) {
                parent.out.println("Note: " + UpdateConfig.ENV_CHANNEL + " is currently overriding the active channel to '"
                        + effective.channel().id() + "'.");
            }
            return 0;
        }

        private static Boolean parseToggle(String raw) {
            String normalized = raw.trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "on", "true", "yes", "1", "enable", "enabled" -> Boolean.TRUE;
                case "off", "false", "no", "0", "disable", "disabled" -> Boolean.FALSE;
                default -> null;
            };
        }
    }
}
