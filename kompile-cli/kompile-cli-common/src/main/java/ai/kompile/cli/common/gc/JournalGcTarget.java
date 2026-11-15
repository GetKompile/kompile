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

import ai.kompile.cli.common.metrics.ToolJournalCompactor;

import java.io.IOException;
import java.util.List;

/**
 * Drops records of purged sessions from the shared tool-call and usage journals. Not
 * reversible. Sessions that are only archived keep their records.
 */
public final class JournalGcTarget implements GcTarget {

    public static final String ID = "journals";

    @Override public String id() { return ID; }

    @Override public String description() { return "Remove purged sessions from the shared tool-call journals"; }

    @Override public boolean reversible() { return false; }

    @Override public boolean defaultSelected() { return false; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        ToolJournalCompactor.Result result = new ToolJournalCompactor(options.conversationsDirectory()).compact(dryRun);
        long scanned = result.files().stream().mapToLong(ToolJournalCompactor.FileResult::originalBytes).sum();
        int records = (int) Math.min(Integer.MAX_VALUE, result.removedRecords());
        String note = result.files().isEmpty()
                ? "no purged sessions to remove"
                : (dryRun ? "would remove " : "removed ") + result.removedRecords() + " record(s) of purged sessions";
        return new GcResult(ID, dryRun, scanned, result.reclaimableBytes(), records, List.of(note), List.of());
    }
}
