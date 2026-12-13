/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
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

/** Install and stage the standalone unified-pipeline serving companion overlay. */
@CommandLine.Command(name = "kompile-pipeline-serving",
        aliases = {"pipeline-serving", "model-serving"},
        description = "Install the request-scoped unified pipeline serving runtime",
        mixinStandardHelpOptions = true)
public class InstallPipelineServing implements Callable<Integer> {

    @CommandLine.Option(names = "--verbose", description = "Enable verbose output")
    private boolean verbose;

    @CommandLine.Option(names = "--local",
            description = "Stage a pre-built pipeline-serving executable JAR instead of downloading a release overlay")
    private File localJar;

    @CommandLine.Option(names = "--version", description = "Release version to install (default: latest)")
    private String version;

    @CommandLine.Option(names = {"--backend", "--backend-profile"},
            description = "Backend profile (default: match installed local-runtime backend if present)")
    private String backendProfile;

    @CommandLine.Option(names = {"--url", "--base-url"}, description = "Custom release archive base URL")
    private String baseUrl;

    @CommandLine.Option(names = "--dir", description = "Target install directory (default: Kompile install root)")
    private File installDir;

    @CommandLine.Option(names = "--force", description = "Overwrite existing installation")
    private boolean force;

    @Override
    public Integer call() {
        try {
            if (localJar != null) {
                ComponentRegistry registry = new ComponentRegistry();
                ComponentInstaller installer = new ComponentInstaller(registry);
                installer.setVerbose(verbose);
                File staged = installer.installDistributionRuntimeFromLocalJar(
                        ComponentRegistry.KOMPILE_PIPELINE_SERVING, localJar);
                System.out.println("\nkompile-pipeline-serving installed successfully!");
                System.out.println("  Runtime: " + staged.getAbsolutePath());
                System.out.println("  New pipeline requests will use this artifact; restart an existing pooled child first.");
                return 0;
            }
            Path targetRoot = installDir != null
                    ? installDir.toPath().toAbsolutePath().normalize()
                    : KompileHome.installDirectory().toPath().toAbsolutePath().normalize();
            return installFromRelease(targetRoot);
        } catch (Exception failure) {
            System.err.println("\nFailed to install kompile-pipeline-serving: " + failure.getMessage());
            if (verbose) failure.printStackTrace();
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
            cmd.add("pipeline-serving");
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
            System.out.println("Installing pipeline-serving overlay into " + targetRoot + "...");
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
