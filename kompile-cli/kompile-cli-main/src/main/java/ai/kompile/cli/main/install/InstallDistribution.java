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
import ai.kompile.cli.main.UpdateCommand;
import picocli.CommandLine;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * Bootstraps or upgrades a Kompile installation from a thin {@code cli-harness}
 * archive to a full distribution ({@code full}, {@code local}, {@code hosted},
 * {@code cuda}, {@code amd-zluda}, {@code local-runtime}, etc.) using the bundled
 * {@code install.sh}.
 */
@CommandLine.Command(
        name = "distribution",
        aliases = {"full", "upgrade"},
        description = "Bootstrap or upgrade this installation to a full or specialized Kompile distribution.")
public class InstallDistribution implements Callable<Integer> {

    @CommandLine.Option(names = {"-h", "--help"}, usageHelp = true,
            description = "Show this help message and exit.")
    private boolean help;

    private static final Set<String> VALID_VARIANTS = Set.of(
            "full", "local", "cli-only", "cli-harness", "local-runtime",
            "hosted", "cpu-intel", "cpu-arm", "cuda", "amd-zluda");

    @CommandLine.Option(names = "--variant", defaultValue = "full",
            description = "Target distribution variant: full, local, local-runtime, cli-harness, cli-only, hosted, cpu-intel, cpu-arm, cuda, amd-zluda. Default: ${DEFAULT-VALUE}")
    private String variant = "full";

    @CommandLine.Option(names = {"--backend", "--backend-profile"},
            description = "Optional backend profile (e.g. cpu, cpu-avx2, cuda-12.9, cuda-13.1, vulkan, zluda-rocm-7.2.4).")
    private String backend;

    @CommandLine.Option(names = "--version",
            description = "Release version to install (default: latest release).")
    private String version;

    @CommandLine.Option(names = "--url",
            description = "Custom base URL for distribution archives.")
    private String baseUrl;

    @CommandLine.Option(names = "--local",
            description = "Install from a local distribution .zip or .tar.gz archive file.")
    private File localArchive;

    @CommandLine.Option(names = {"--dir", "-d"},
            description = "Target Kompile install directory (default: active install root).")
    private File installDir;

    @CommandLine.Option(names = "--force",
            description = "Replace modified managed files during installation.")
    private boolean force;

    @CommandLine.Option(names = "--verbose",
            description = "Enable verbose output.")
    private boolean verbose;

    @Override
    public Integer call() {
        String selectedVariant = variant == null ? "full" : variant.trim().toLowerCase(Locale.ROOT);
        if (!VALID_VARIANTS.contains(selectedVariant)) {
            System.err.println("Unknown distribution variant: " + selectedVariant);
            System.err.println("Valid variants: " + String.join(", ", VALID_VARIANTS));
            return 2;
        }
        Path targetRoot = (installDir != null ? installDir : KompileHome.installDirectory())
                .toPath().toAbsolutePath().normalize();
        try {
            DistributionArchiveInstaller installer = new DistributionArchiveInstaller();
            PrintWriter out = new PrintWriter(System.out, true);
            PrintWriter err = new PrintWriter(System.err, true);
            String effectiveVersion = version;
            if ((effectiveVersion == null || effectiveVersion.isBlank()) && localArchive != null) {
                effectiveVersion = inferVersionFromArchiveName(localArchive.getName(), selectedVariant);
            }
            System.out.println("Installing Kompile '" + selectedVariant + "' distribution into " + targetRoot + "...");
            if (localArchive != null) {
                return installer.installFromLocalArchive(
                        selectedVariant, localArchive.toPath(), targetRoot,
                        effectiveVersion, backend, force, verbose, out, err);
            }
            return installer.installFromRelease(
                    selectedVariant, targetRoot, effectiveVersion,
                    backend, baseUrl, force, verbose, out, err);
        } catch (IOException e) {
            System.err.println("Distribution installation failed: " + e.getMessage());
            if (verbose) {
                e.printStackTrace(System.err);
            }
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Distribution installation was interrupted.");
            return 130;
        }
    }

    public static String inferVersionFromArchiveName(String fileName, String variant) {
        if (fileName == null || variant == null) {
            return null;
        }
        String prefix = "kompile-dist-";
        String marker = "-" + variant + "-";
        if (!fileName.startsWith(prefix)) {
            return null;
        }
        int idx = fileName.indexOf(marker, prefix.length());
        if (idx <= prefix.length()) {
            return null;
        }
        return fileName.substring(prefix.length(), idx);
    }
}
