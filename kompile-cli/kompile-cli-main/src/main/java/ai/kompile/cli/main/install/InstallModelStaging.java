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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.install;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.UpdateCommand;
import ai.kompile.cli.main.install.registry.ComponentRegistry;
import ai.kompile.cli.main.util.OSResolver;
import picocli.CommandLine;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * Installs the standalone {@code kompile-model-staging} companion overlay (:8090 — model
 * downloads, conversion, quantization, and registry) from a GitHub/R2 release archive,
 * a configured harness source, a local JAR, or local Maven source checkout.
 */
@CommandLine.Command(name = "kompile-model-staging",
        aliases = {"model-staging", "staging"},
        description = "Install the standalone Model Staging companion service (:8090)",
        mixinStandardHelpOptions = true)
public class InstallModelStaging implements Callable<Integer> {

    public static final String JAR_NAME = "kompile-model-staging.jar";
    public static final String LAUNCHER_NAME = "kompile-model-staging";
    public static final int DEFAULT_PORT = 8090;

    @CommandLine.Option(names = {"--status"},
            description = "Show installed Model Staging status without modifying files")
    private boolean statusOnly;

    @CommandLine.Option(names = {"--source"},
            description = "Release source: github (overlay archive), maven, custom",
            defaultValue = "github")
    private String source = "github";

    @CommandLine.Option(names = {"--version"},
            description = "Release version to install (default: latest release)")
    private String version;

    @CommandLine.Option(names = {"--backend", "--backend-profile"},
            description = "Backend profile (default: match installed local-runtime backend if present)")
    private String backendProfile;

    @CommandLine.Option(names = {"--url", "--base-url"},
            description = "Custom download base URL (for overlay archive or --source=custom)")
    private String customUrl;

    @CommandLine.Option(names = {"--dir", "-d"},
            description = "Target Kompile install directory (default: active install root)")
    private File installDir;

    @CommandLine.Option(names = {"--from-source"},
            description = "Install from a configured harness source or blob store")
    private String fromSource;

    @CommandLine.Option(names = {"--artifact"},
            description = "Optional explicit artifact ID inside --from-source")
    private String artifactId;

    @CommandLine.Option(names = {"--force"},
            description = "Force re-download even if already installed")
    private boolean force = false;

    @CommandLine.Option(names = {"--verbose"},
            description = "Enable verbose output")
    private boolean verbose = false;

    @CommandLine.Option(names = {"--port"},
            description = "Default port for the staging service",
            defaultValue = "8090")
    private int port = DEFAULT_PORT;

    @CommandLine.Option(names = {"--build-from-source"},
            description = "Build from local source instead of downloading")
    private String sourceDir;

    @CommandLine.Option(names = {"--local"},
            description = "Install from a local JAR file (e.g., a pre-built kompile-model-staging exec JAR)")
    private File localJar;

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
                        ArtifactSourceCatalog.KIND_MODEL_STAGING,
                        OSResolver.javacppPlatform(),
                        force,
                        verbose);
                System.out.println(res.path("message").asText(
                        "Installed kompile-model-staging from source " + fromSource.trim()));
                return 0;
            }
            if (localJar != null) {
                if (!localJar.isFile()) {
                    System.err.println("Local JAR not found: " + localJar.getAbsolutePath());
                    return 1;
                }
                ComponentRegistry registry = new ComponentRegistry();
                ComponentInstaller installer = new ComponentInstaller(registry);
                installer.setForceDownload(force);
                installer.setVerbose(verbose);
                File staged = installDir != null
                        ? stageLocalJarIntoDir(localJar, targetRoot)
                        : installer.installDistributionRuntimeFromLocalJar(
                                ComponentRegistry.KOMPILE_MODEL_STAGING, localJar);
                System.out.println("\nkompile-model-staging installed successfully!");
                System.out.println("  Runtime: " + staged.getAbsolutePath());
                System.out.println("  Default port: " + port);
                System.out.println("\nTo start the service:");
                System.out.println("  bin/kompile-model-staging  (or kompile manage start kompile-model-staging --port " + port + ")");
                return 0;
            }
            if (sourceDir != null && !sourceDir.isBlank()) {
                ComponentRegistry registry = new ComponentRegistry();
                if (version != null) {
                    registry.setVersion(version);
                }
                ComponentInstaller installer = new ComponentInstaller(registry);
                installer.setForceDownload(force);
                installer.setVerbose(verbose);
                File installedJar = installer.buildFromSource(ComponentRegistry.KOMPILE_MODEL_STAGING, sourceDir);
                System.out.println("\nkompile-model-staging built and installed successfully!");
                System.out.println("  JAR: " + installedJar.getAbsolutePath());
                return 0;
            }

            String normalizedSource = source == null ? "github" : source.trim().toLowerCase(Locale.ROOT);
            if ("github".equals(normalizedSource)) {
                return installFromRelease(targetRoot);
            }

            ComponentRegistry registry = new ComponentRegistry();
            if (version != null) {
                registry.setVersion(version);
            }
            if (customUrl != null) {
                registry.setCustomUrl(ComponentRegistry.KOMPILE_MODEL_STAGING, customUrl);
            }
            ComponentInstaller installer = new ComponentInstaller(registry);
            installer.setForceDownload(force);
            installer.setVerbose(verbose);
            ComponentRegistry.ReleaseSource releaseSource = parseLegacySource(normalizedSource);
            File installedJar = installer.installComponent(ComponentRegistry.KOMPILE_MODEL_STAGING, releaseSource);
            System.out.println("\nkompile-model-staging installed successfully!");
            System.out.println("  JAR: " + installedJar.getAbsolutePath());
            System.out.println("  Default port: " + port);
            return 0;
        } catch (Exception e) {
            System.err.println("\nFailed to install kompile-model-staging: " + e.getMessage());
            if (verbose) {
                e.printStackTrace();
            }
            return 1;
        }
    }

    private static void printStatus(Path targetRoot) {
        Path jar = targetRoot.resolve("lib").resolve(JAR_NAME);
        Path launcher = targetRoot.resolve("bin").resolve(LAUNCHER_NAME);
        Path cmdLauncher = targetRoot.resolve("bin").resolve(LAUNCHER_NAME + ".cmd");
        System.out.println("Model Staging companion status (" + targetRoot + "):");
        System.out.println("  JAR:      " + (Files.isRegularFile(jar) ? jar : "not installed"));
        System.out.println("  Launcher: " + (Files.isRegularFile(launcher)
                ? launcher
                : (Files.isRegularFile(cmdLauncher) ? cmdLauncher : "not installed")));
        System.out.println("  Port:     " + DEFAULT_PORT);
    }

    private static File stageLocalJarIntoDir(File localJar, Path targetRoot) throws IOException {
        Path libDir = targetRoot.resolve("lib");
        Files.createDirectories(libDir);
        Path dest = libDir.resolve(JAR_NAME);
        Files.copy(localJar.toPath(), dest, StandardCopyOption.REPLACE_EXISTING);
        return dest.toFile();
    }

    private int installFromRelease(Path targetRoot) throws Exception {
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
            cmd.add("model-staging");
            cmd.add("--dir");
            cmd.add(targetRoot.toString());
            if (version != null && !version.isBlank()) {
                cmd.add("--version");
                cmd.add(version.trim());
            }
            if (backendProfile != null && !backendProfile.isBlank()) {
                cmd.add("--backend-profile");
                cmd.add(backendProfile.trim());
            }
            if (customUrl != null && !customUrl.isBlank()) {
                cmd.add("--url");
                cmd.add(customUrl.trim());
            }
            if (force) {
                cmd.add("--force");
            }
            if (verbose) {
                cmd.add("--verbose");
            }
            System.out.println("Installing model-staging overlay into " + targetRoot + "...");
            Process proc = new ProcessBuilder(cmd).inheritIO().start();
            return proc.waitFor();
        } catch (IOException e) {
            System.err.println("Could not launch bundled install.sh: " + e.getMessage());
            return 3;
        } finally {
            Files.deleteIfExists(installer);
        }
    }

    private ComponentRegistry.ReleaseSource parseLegacySource(String normalizedSource) {
        return switch (normalizedSource) {
            case "maven" -> ComponentRegistry.ReleaseSource.MAVEN;
            case "custom" -> {
                if (customUrl == null || customUrl.isBlank()) {
                    throw new IllegalArgumentException("--url is required when using --source=custom");
                }
                yield ComponentRegistry.ReleaseSource.CUSTOM;
            }
            default -> throw new IllegalArgumentException(
                    "Unknown source: " + normalizedSource + ". Use: github, maven, or custom");
        };
    }
}
