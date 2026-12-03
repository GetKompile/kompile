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

    private final BiFunction<Path, Path, Integer> sweep;

    public LogsGcTarget() {
        this(LogsGcTarget::sweepConfiguredLogs);
    }

    /** @param sweep runs retention for the home logs and the given project (may be null); returns runs retired */
    public LogsGcTarget(ToIntFunction<Path> sweep) {
        this((homeLogs, workingDirectory) -> sweep.applyAsInt(workingDirectory));
    }

    public LogsGcTarget(BiFunction<Path, Path, Integer> sweep) {
        this.sweep = sweep;
    }

    @Override public String id() { return ID; }

    @Override public String description() { return "Apply log retention (with gzip archival) to agent, subprocess, crawl, lsp and cli logs"; }

    @Override public boolean reversible() { return true; }

    @Override public boolean defaultSelected() { return true; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        Path homeLogs = options.getKompileHome().resolve("logs").toAbsolutePath().normalize();
        // Only a project's own store is counted, so running from the home directory never counts it twice.
        Path projectLogs = options.getWorkingDirectory() == null ? null
                : options.getWorkingDirectory().resolve(".kompile").resolve("logs").toAbsolutePath().normalize();
        if (homeLogs.equals(projectLogs)) projectLogs = null;
        long before = GcFiles.size(homeLogs) + GcFiles.size(projectLogs);
        if (dryRun)
            return new GcResult(ID, true, before, 0, 0,
                    List.of("log retention has no preview mode: sizes only, nothing was evaluated"), List.of());
        int retired = sweep.apply(homeLogs, options.getWorkingDirectory());
        long after = GcFiles.size(homeLogs) + GcFiles.size(projectLogs);
        return new GcResult(ID, false, before, Math.max(0, before - after), retired,
                List.of("retired " + retired + " log run(s) under the configured log retention policy"), List.of());
    }

    private static int sweepConfiguredLogs(Path homeLogs, Path workingDirectory) {
        LogRetentionPolicy policy = LogRetentionConfig.load().toPolicy();
        File homeLogsDir = homeLogs != null ? homeLogs.toFile() : null;
        int retired = RetentionSweeper.runNow(homeLogsDir, policy).totalRetired();
        if (workingDirectory != null) {
            Path projectLogs = workingDirectory.resolve(".kompile").resolve("logs").toAbsolutePath().normalize();
            if (homeLogs == null || !homeLogs.equals(projectLogs)) {
                retired += RetentionSweeper.runNow(projectLogs.toFile(), policy).totalRetired();
            }
        }
        return retired;
    }
}
