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

import java.util.List;

/**
 * What one target found and did.
 *
 * @param scannedBytes   size of the store the target looked at
 * @param reclaimedBytes bytes freed; in a dry run, bytes a real run would free. Zero when
 *                       the amount cannot be known up front, in which case a note says so.
 * @param items          sessions, files or records acted on (or that would be)
 */
public record GcResult(String targetId, boolean dryRun, long scannedBytes, long reclaimedBytes, int items,
                       List<String> notes, List<String> failures) {

    public GcResult {
        notes = notes == null ? List.of() : List.copyOf(notes);
        failures = failures == null ? List.of() : List.copyOf(failures);
    }

    public boolean failed() {
        return !failures.isEmpty();
    }

    public static GcResult failure(String targetId, boolean dryRun, String message) {
        return new GcResult(targetId, dryRun, 0, 0, 0, List.of(), List.of(message));
    }
}
