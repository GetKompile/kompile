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

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Ordered registry of {@link GcTarget}s and the one place that runs them. A target that
 * fails is reported in its own result and never stops the targets after it.
 */
public final class GcService {

    private final Map<String, GcTarget> targets = new LinkedHashMap<>();

    public GcService register(GcTarget target) {
        if (targets.putIfAbsent(target.id(), target) != null)
            throw new IllegalArgumentException("Duplicate gc target: " + target.id());
        return this;
    }

    public List<GcTarget> targets() {
        return List.copyOf(targets.values());
    }

    public Optional<GcTarget> target(String id) {
        return Optional.ofNullable(targets.get(id));
    }

    /**
     * Runs the named targets in registration order. No names means every target with
     * {@link GcTarget#defaultSelected()}.
     *
     * @throws IllegalArgumentException for an unknown target id, before anything runs
     */
    public GcReport run(Collection<String> targetIds, GcOptions options, boolean dryRun) {
        return execute(select(targetIds), options, dryRun);
    }

    /** Dry run of every registered target, including the report-only ones, executed concurrently. */
    public GcReport report(GcOptions options) {
        List<GcTarget> all = targets();
        if (all.size() <= 1) return execute(all, options, true);
        int threads = Math.min(4, all.size());
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "kompile-gc-report");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<GcResult>> futures = new ArrayList<>(all.size());
            for (GcTarget target : all) {
                Callable<GcResult> task = () -> runOne(target, options, true);
                futures.add(pool.submit(task));
            }
            List<GcResult> results = new ArrayList<>(all.size());
            for (int i = 0; i < all.size(); i++) {
                GcTarget target = all.get(i);
                try {
                    results.add(futures.get(i).get());
                } catch (Exception failure) {
                    Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
                    String message = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
                    results.add(GcResult.failure(target.id(), true, message));
                }
            }
            return new GcReport(true, results);
        } finally {
            pool.shutdownNow();
        }
    }

    private List<GcTarget> select(Collection<String> targetIds) {
        if (targetIds == null || targetIds.isEmpty())
            return targets.values().stream().filter(GcTarget::defaultSelected).toList();
        for (String id : targetIds)
            if (!targets.containsKey(id))
                throw new IllegalArgumentException("Unknown gc target: " + id + ". Valid targets: "
                        + String.join(", ", targets.keySet()));
        return targets.values().stream().filter(target -> targetIds.contains(target.id())).toList();
    }

    private static GcReport execute(List<GcTarget> selected, GcOptions options, boolean dryRun) {
        List<GcResult> results = new ArrayList<>();
        for (GcTarget target : selected) {
            results.add(runOne(target, options, dryRun));
        }
        return new GcReport(dryRun, results);
    }

    private static GcResult runOne(GcTarget target, GcOptions options, boolean dryRun) {
        try {
            return target.run(options, dryRun);
        } catch (IOException | RuntimeException failure) {
            String message = failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
            return GcResult.failure(target.id(), dryRun, message);
        }
    }

    /** The targets that need nothing beyond this module. Callers may register more. */
    public static GcService withDefaultTargets() {
        return new GcService()
                .register(new ChatArchiveGcTarget())
                .register(new TrashPurgeGcTarget())
                .register(new JournalGcTarget())
                .register(new LogsGcTarget())
                .register(new TempFilesGcTarget())
                .register(new SessionTmpGcTarget())
                .register(new ProcessOutputGcTarget())
                .register(new AuxiliaryStoresGcTarget())
                .register(new CompressArchivesGcTarget())
                .register(new DirectorySizeGcTarget("models", "models", "Downloaded and staged models"))
                .register(new DirectorySizeGcTarget("components", "components", "Installed components"))
                .register(new DirectorySizeGcTarget("harnesses", "harnesses", "Kompile-managed 3rd-party CLI harnesses"))
                .register(new NativeLibsGcTarget())
                .register(new DirectorySizeGcTarget("code-index", "code-index", "Code index stores"))
                .register(new DirectorySizeGcTarget("lib", "lib", "Distribution jars"))
                .register(new DirectorySizeGcTarget("backups", "backups", "Backups"))
                .register(new DirectorySizeGcTarget("agent-state", "agent-state", "Agent state and diff index"))
                .register(new ProjectStoresGcTarget())
                .register(new ManagedCachesGcTarget())
                .register(new ExternalCachesGcTarget());
    }
}
