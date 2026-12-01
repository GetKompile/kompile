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
 * limitations under the License.
 */

package ai.kompile.cli.main.codeindex;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Lightweight, immutable snapshot of a workspace/project code index's lifecycle state.
 * Safe to inspect from UI rendering ({@code StatusBar}, {@code TerminalRenderer}),
 * prompt construction, and tool responses without opening SQLite or walking disk.
 */
public record CodeIndexState(
        String projectId,
        Path rootPath,
        Phase phase,
        int filesIndexed,
        int filesTotal,
        int entitiesFound,
        Instant indexedAt,
        String detail
) {
    public enum Phase {
        UNINDEXED,
        INDEXING,
        READY,
        REFRESHING,
        STALE,
        ERROR
    }

    /** True only when a committed local index is present and queryable. */
    public boolean isUsable() {
        return phase == Phase.READY || phase == Phase.REFRESHING || phase == Phase.STALE;
    }

    /** True while background indexing or incremental refresh is actively running. */
    public boolean isActive() {
        return phase == Phase.INDEXING || phase == Phase.REFRESHING;
    }

    /** Compact badge text for tool completion rows (e.g. {@code ready · 12.4k files}). */
    public String compactBadge() {
        return switch (phase) {
            case UNINDEXED -> "unindexed";
            case INDEXING -> filesTotal > 0
                    ? "indexing " + formatCount(filesIndexed) + "/" + formatCount(filesTotal)
                    : "indexing";
            case READY -> filesIndexed > 0
                    ? "ready · " + formatCount(filesIndexed) + " files"
                    : "ready";
            case REFRESHING -> filesIndexed > 0
                    ? "refreshing · " + formatCount(filesIndexed) + " files"
                    : "refreshing";
            case STALE -> filesIndexed > 0
                    ? "stale · " + formatCount(filesIndexed) + " files"
                    : "stale";
            case ERROR -> detail != null && !detail.isBlank() ? "error" : "error";
        };
    }

    /** Concise segment text for the bottom {@code StatusBar}. */
    public String statusBarLabel() {
        return switch (phase) {
            case UNINDEXED -> "index: unindexed";
            case INDEXING -> filesTotal > 0
                    ? "index " + formatCount(filesIndexed) + "/" + formatCount(filesTotal)
                    : "index building…";
            case READY -> filesIndexed > 0
                    ? "index: " + formatCount(filesIndexed) + " files"
                    : "index: ready";
            case REFRESHING -> "index: updating…";
            case STALE -> "index: stale";
            case ERROR -> "index: error";
        };
    }

    /** Structured metadata entries attached to code-index tool results. */
    public Map<String, Object> metadataMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("indexPhase", phase.name().toLowerCase(Locale.ROOT));
        out.put("indexState", compactBadge());
        if (projectId != null && !projectId.isBlank()) {
            out.put("indexProjectId", projectId);
        }
        if (filesIndexed > 0) out.put("indexFiles", filesIndexed);
        if (filesTotal > 0) out.put("indexTotal", filesTotal);
        return out;
    }

    public static String formatCount(int count) {
        if (count < 1_000) return Integer.toString(count);
        if (count < 10_000) return String.format(Locale.ROOT, "%.1fk", count / 1_000.0);
        return String.format(Locale.ROOT, "%.1fk", count / 1_000.0);
    }

    public static CodeIndexState unindexed(String projectId, Path rootPath) {
        return new CodeIndexState(projectId, rootPath, Phase.UNINDEXED, 0, 0, 0, null, null);
    }
}
