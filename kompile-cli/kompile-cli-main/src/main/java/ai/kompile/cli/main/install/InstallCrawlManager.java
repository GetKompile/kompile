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
import ai.kompile.cli.main.install.registry.ComponentRegistry;
import picocli.CommandLine;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * Installs the standalone {@code kompile-crawl-manager} companion overlay (:8082 — crawls,
 * ingest, indexing, and note sync) from a GitHub/R2 release archive or a local JAR.
 */
@CommandLine.Command(
        name = "crawl-manager",
        aliases = {"kompile-crawl-manager", "kompile-app-crawl-manager"},
        description = "Install the standalone Crawl Manager companion app (:8082)",
        mixinStandardHelpOptions = true
)
public class InstallCrawlManager implements Callable<Integer> {

    @CommandLine.Option(names = {"--version"}, description = "Release version to install (default: latest)")
    private String version;

    @CommandLine.Option(names = {"--url", "--base-url"}, description = "Custom release archive base URL")
    private String baseUrl;

    @CommandLine.Option(names = {"--dir"}, description = "Target install directory (default: Kompile install root)")
    private File installDir;

    @CommandLine.Option(names = {"--local"}, description = "Stage a pre-built kompile-app-crawl-manager exec JAR")
    private File localJar;

    @CommandLine.Option(names = {"--force"}, description = "Overwrite existing installation")
    private boolean force;

    @CommandLine.Option(names = {"--verbose"}, description = "Enable verbose output")
    private boolean verbose;

    @Override
    public Integer call() {
        try {
            if (localJar != null) {
                ComponentRegistry registry = new ComponentRegistry();
                ComponentInstaller installer = new ComponentInstaller(registry);
                installer.setVerbose(verbose);
                File staged = installer.installDistributionRuntimeFromLocalJar(
                        ComponentRegistry.KOMPILE_APP_CRAWL_MANAGER, localJar);
                System.out.println("\nkompile-crawl-manager installed successfully!");
                System.out.println("  Runtime: " + staged.getAbsolutePath());
                return 0;
            }
            Path targetRoot = installDir != null
                    ? installDir.toPath().toAbsolutePath().normalize()
                    : KompileHome.installDirectory().toPath().toAbsolutePath().normalize();
            return installFromRelease(targetRoot);
        } catch (Exception e) {
            System.err.println("\nFailed to install crawl-manager: " + e.getMessage());
            if (verbose) e.printStackTrace();
            return 1;
        }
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
            cmd.add("crawl-manager");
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
            System.out.println("Installing crawl-manager overlay into " + targetRoot + "...");
            Process proc = new ProcessBuilder(cmd).inheritIO().start();
            return proc.waitFor();
        } catch (IOException e) {
            System.err.println("Could not launch bundled install.sh: " + e.getMessage());
            return 3;
        } finally {
            Files.deleteIfExists(installer);
        }
    }
}
