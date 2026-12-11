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
 *  limitations under the License.
 */

package ai.kompile.cli.common.gc;

import ai.kompile.cli.common.logs.LogArchiver;
import ai.kompile.cli.common.logs.LogRetentionConfig;
import ai.kompile.cli.common.logs.LogRetentionManager;
import ai.kompile.cli.common.logs.LogRetentionPolicy;
import ai.kompile.cli.common.logs.RetentionSweeper;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.ToIntFunction;

/**
 * Runs the existing log retention on demand instead of waiting for the rate-limited startup
 * sweep. The policy is the user's {@code log-retention.json}; this target adds no rules of its
 * own. Log retention has no preview mode, so a dry run reports sizes only.
 */
public final class LogsGcTarget implements GcTarget {

    public static final String ID = "logs";

    /** Runs retention for the home logs and every given project root; returns runs retired. */
    @FunctionalInterface
    interface Sweep {
        int run(Path homeLogs, List<Path> projectRoots);
    }

    private final Sweep sweep;

    public LogsGcTarget() {
        this.sweep = LogsGcTarget::sweepConfiguredLogs;
    }

    /** @param sweep runs retention for the home logs and the given project (may be null); returns runs retired */
    public LogsGcTarget(ToIntFunction<Path> sweep) {
        this.sweep = (homeLogs, roots) -> {
            if (roots.isEmpty()) return sweep.applyAsInt(null);
            int retired = 0;
            for (Path root : roots) retired += sweep.applyAsInt(root);
            return retired;
        };
    }

    public LogsGcTarget(BiFunction<Path, Path, Integer> sweep) {
        this.sweep = (homeLogs, roots) -> {
            if (roots.isEmpty()) return sweep.apply(homeLogs, null);
            int retired = sweep.apply(homeLogs, roots.get(0));
            for (int i = 1; i < roots.size(); i++) retired += sweep.apply(null, roots.get(i));
            return retired;
        };
    }

    @Override public String id() { return ID; }

    @Override public String description() { return "Apply log retention (with gzip archival) to agent, subprocess, crawl, lsp and cli logs"; }

    @Override public boolean reversible() { return true; }

    @Override public boolean defaultSelected() { return true; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        Path homeLogs = options.getKompileHome().resolve("logs").toAbsolutePath().normalize();
        // Only a project's own store is counted, so running from the home directory never counts it twice.
        List<Path> roots = options.projectRoots();
        long before = GcFiles.size(homeLogs) + projectLogsSize(homeLogs, roots);
        if (dryRun)
            return new GcResult(ID, true, before, 0, 0,
                    List.of("log retention has no preview mode: sizes only, nothing was evaluated"), List.of());
        int retired = sweep.run(homeLogs, roots);
        long after = GcFiles.size(homeLogs) + projectLogsSize(homeLogs, roots);
        return new GcResult(ID, false, before, Math.max(0, before - after), retired,
                List.of("retired " + retired + " log run(s) under the configured log retention policy"
                        + (roots.size() > 1 ? " across " + roots.size() + " projects" : "")), List.of());
    }

    private static long projectLogsSize(Path homeLogs, List<Path> roots) throws IOException {
        long total = 0;
        for (Path root : roots) {
            Path projectLogs = projectLogs(root);
            if (!projectLogs.equals(homeLogs)) total += GcFiles.size(projectLogs);
        }
        return total;
    }

    private static Path projectLogs(Path root) {
        return root.resolve(".kompile").resolve("logs").toAbsolutePath().normalize();
    }

    private static int sweepConfiguredLogs(Path homeLogs, List<Path> roots) {
        LogRetentionPolicy policy = LogRetentionConfig.load().toPolicy();
        File homeLogsDir = homeLogs != null ? homeLogs.toFile() : null;
        int retired = RetentionSweeper.runNow(homeLogsDir, policy).totalRetired();
        for (Path root : roots) {
            Path projectLogs = projectLogs(root);
            if (homeLogs == null || !homeLogs.equals(projectLogs)) {
                retired += RetentionSweeper.runNow(projectLogs.toFile(), policy).totalRetired();
            }
        }
        return retired;
    }
}
