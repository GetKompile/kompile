/*
 *   Copyright 2026 Kompile Inc.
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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Inspects and (only when explicitly targeted) clears runtime sibling caches that sit outside
 * {@code ~/.kompile}: {@code ~/.nd4j} (OpenVINO/Triton caches), {@code ~/.cache/nd4j},
 * {@code ~/.javacpp/cache}, {@code ~/.cache/huggingface}, and project-local
 * {@code <project>/.kompile/javacpp}.
 *
 * <p>Never selected by default so routine {@code kompile gc run} never clears external caches.
 */
public final class ExternalCachesGcTarget implements GcTarget {

    public static final String ID = "external-caches";

    @Override public String id() { return ID; }

    @Override public String description() {
        return "Clear external runtime caches (~/.nd4j, ~/.javacpp/cache, ~/.cache/nd4j, ~/.cache/huggingface)";
    }

    @Override public boolean reversible() { return false; }

    @Override public boolean defaultSelected() { return false; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        Path userHome = ManagedCacheCatalog.resolveUserHome(options.getKompileHome(), options.getUserHome());
        List<ManagedCacheCatalog.CacheSpec> specs = ManagedCacheCatalog.discoverExternalCaches(
                userHome, options.getWorkingDirectory());
        if (specs.isEmpty()) {
            return new GcResult(ID, dryRun, 0L, 0L, 0, List.of("no external runtime caches present"), List.of());
        }

        record Measured(ManagedCacheCatalog.CacheSpec spec, long bytes) { }
        List<Measured> measured = new ArrayList<>(specs.size());
        long scanned = 0L;
        for (ManagedCacheCatalog.CacheSpec spec : specs) {
            long bytes = GcFiles.size(spec.path());
            scanned += bytes;
            measured.add(new Measured(spec, bytes));
        }
        measured.sort(Comparator.comparingLong(Measured::bytes).reversed());

        long reclaimed = 0L;
        int items = 0;
        List<String> failures = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        for (Measured m : measured) {
            if (m.bytes() <= 0L) continue;
            ManagedCacheCatalog.ClearOutcome outcome = ManagedCacheCatalog.clearCache(m.spec(), null, dryRun);
            reclaimed += outcome.reclaimedBytes();
            items += outcome.itemsRemoved();
            failures.addAll(outcome.failures());
            String subSummary = ManagedCachesGcTarget.topSubdirsSummary(m.spec().path());
            notes.add(m.spec().name() + ": " + GcReport.formatBytes(m.bytes())
                    + (subSummary.isEmpty() ? "" : " (" + subSummary + ")"));
        }
        if (notes.isEmpty()) {
            notes.add("external runtime caches are empty");
        } else {
            notes.add(0, (dryRun ? "explicit opt-in: would clear " : "cleared ")
                    + items + " external cache entr" + (items == 1 ? "y" : "ies"));
        }
        return new GcResult(ID, dryRun, scanned, reclaimed, items, notes, failures);
    }
}
