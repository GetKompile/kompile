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
import com.fasterxml.jackson.databind.ObjectMapper;
import picocli.CommandLine;

import java.io.File;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * Lists the active Kompile distribution and installed companion components
 * ({@code kompile list} / {@code kompile install list}).
 */
@CommandLine.Command(
        name = "list",
        aliases = {"components"},
        description = "List installed Kompile distribution and companion components.",
        mixinStandardHelpOptions = true)
public class ListComponentsCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @CommandLine.Option(names = {"--dir", "-d"},
            description = "Target Kompile install directory (default: active install root).")
    private File installDir;

    @CommandLine.Option(names = {"--all", "-a"},
            description = "Include available companion components that are not installed.")
    private boolean showAll;

    @CommandLine.Option(names = "--json",
            description = "Print installed distribution and component metadata as JSON.")
    private boolean jsonOutput;

    private final PrintWriter out;
    private final PrintWriter err;

    public ListComponentsCommand() {
        this(new PrintWriter(System.out, true), new PrintWriter(System.err, true));
    }

    public ListComponentsCommand(PrintWriter out, PrintWriter err) {
        this.out = out;
        this.err = err;
    }

    @Override
    public Integer call() {
        Path root = installDir != null
                ? installDir.toPath().toAbsolutePath().normalize()
                : CompanionOverlayManager.defaultInstallRoot();
        try {
            CompanionOverlayManager.InstallSummary summary = CompanionOverlayManager.inspect(root);
            if (jsonOutput) {
                out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(summary));
                return 0;
            }
            printTable(summary);
            return 0;
        } catch (Exception e) {
            err.println("Could not list installed components: " + e.getMessage());
            return 1;
        }
    }

    private void printTable(CompanionOverlayManager.InstallSummary summary) {
        CompanionOverlayManager.BaseDistributionInfo base = summary.base();
        out.println("Kompile installation: " + base.installRoot());
        if (base.present()) {
            out.println("  Base:       " + nonEmpty(base.variant(), "unknown")
                    + " " + nonEmpty(base.version(), "unknown")
                    + " (" + nonEmpty(base.distributionClassifier(), nonEmpty(base.platform(), "unknown")) + ")");
        } else {
            out.println("  Base:       unmanaged (no .dist-info.json)");
        }
        out.println();

        List<CompanionOverlayManager.InstalledComponentInfo> rows = showAll
                ? summary.components()
                : summary.components().stream().filter(CompanionOverlayManager.InstalledComponentInfo::installed).toList();

        if (rows.isEmpty()) {
            out.println("No companion components installed.");
            out.println("Run 'kompile list --all' to see available components or 'kompile install <component>' to add one.");
            return;
        }

        out.printf("%-25s %-11s %-13s %-18s %-12s %s%n",
                "COMPONENT", "STATUS", "VERSION", "BACKEND", "SOURCE", "SIZE");
        out.printf("%-25s %-11s %-13s %-18s %-12s %s%n",
                "-------------------------", "-----------", "-------------",
                "------------------", "------------", "--------");
        for (CompanionOverlayManager.InstalledComponentInfo info : rows) {
            out.printf("%-25s %-11s %-13s %-18s %-12s %s%n",
                    info.id(),
                    info.installed() ? "installed" : "available",
                    nonEmpty(info.version(), "-"),
                    nonEmpty(info.backendProfile(), "-"),
                    nonEmpty(info.source(), "-"),
                    info.installed() && info.estimatedBytes() > 0 ? formatBytes(info.estimatedBytes()) : "-");
        }
    }

    private static String nonEmpty(String value, String fallback) {
        return value != null && !value.isBlank() ? value : fallback;
    }

    private static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        if (bytes >= 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        if (bytes >= 1024L) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }
}
