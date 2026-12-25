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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Results of one run, in target registration order. */
public record GcReport(boolean dryRun, List<GcResult> results) {

    public GcReport {
        results = List.copyOf(results);
    }

    /** Returns a copy of this report with extra target results included before the total line. */
    public GcReport withAdditionalResults(List<GcResult> extra) {
        if (extra == null || extra.isEmpty()) return this;
        List<GcResult> combined = new ArrayList<>(results.size() + extra.size());
        combined.addAll(results);
        combined.addAll(extra);
        return new GcReport(dryRun, combined);
    }

    public long totalScannedBytes() {
        return results.stream().mapToLong(GcResult::scannedBytes).sum();
    }

    public long totalReclaimedBytes() {
        return results.stream().mapToLong(GcResult::reclaimedBytes).sum();
    }

    public boolean hasFailures() {
        return results.stream().anyMatch(GcResult::failed);
    }

    /** Plain text, one block per target. No colour codes, so any surface can show it. */
    public String render() {
        String reclaimLabel = dryRun ? "would reclaim" : "reclaimed";
        int nameWidth = Math.max(15, results.stream()
                .mapToInt(r -> r.targetId() == null ? 0 : r.targetId().length())
                .max().orElse(15));
        String rowFmt = "%-" + nameWidth + "s scanned %10s   %s %10s   items %d%n";
        String totalFmt = "%-" + nameWidth + "s scanned %10s   %s %10s%n";
        StringBuilder text = new StringBuilder();
        for (GcResult result : results) {
            text.append(String.format(Locale.ROOT, rowFmt,
                    result.targetId(), formatBytes(result.scannedBytes()),
                    reclaimLabel, formatBytes(result.reclaimedBytes()), result.items()));
            for (String note : result.notes()) text.append("    ").append(note).append('\n');
            for (String failure : result.failures()) text.append("    FAILED: ").append(failure).append('\n');
        }
        text.append(String.format(Locale.ROOT, totalFmt, "total",
                formatBytes(totalScannedBytes()), reclaimLabel, formatBytes(totalReclaimedBytes())));
        if (dryRun) text.append("Dry run: nothing was changed.\n");
        return text.toString();
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        String[] units = {"KiB", "MiB", "GiB", "TiB"};
        double value = bytes;
        int unit = -1;
        do {
            value /= 1024;
            unit++;
        } while (value >= 1024 && unit < units.length - 1);
        return String.format(Locale.ROOT, "%.1f %s", value, units[unit]);
    }
}
