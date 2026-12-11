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

import lombok.Builder;
import lombok.Value;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Inputs for one garbage-collection run. Every path a target touches is derived from
 * {@link #kompileHome} or {@link #workingDirectory}, so a run can be pointed at any tree.
 */
@Value
@Builder(toBuilder = true)
public class GcOptions {

    /** The Kompile home to clean, normally {@code ~/.kompile}. */
    Path kompileHome;

    /** Project directory for project-scoped stores; may be null. */
    Path workingDirectory;

    /**
     * Further project roots whose {@code .kompile} stores project-scoped targets clean, in
     * addition to {@link #workingDirectory}. Empty by default, so a run cleans only the current
     * project; callers fill it with {@link KnownProjects#roots} when the user opts into every
     * known project.
     */
    @Builder.Default
    List<Path> projectDirectories = List.of();

    /**
     * Optional OS user home override for external sibling caches ({@code ~/.nd4j},
     * {@code ~/.javacpp/cache}, {@code ~/.cache/nd4j}, {@code ~/.cache/huggingface});
     * when null, {@link ManagedCacheCatalog#resolveUserHome} resolves only for the real default home.
     */
    Path userHome;

    /** Sessions idle longer than this are archived; 0 disables the age rule. */
    @Builder.Default
    long chatMaxAgeDays = GcConfig.DEFAULT_CHAT_MAX_AGE_DAYS;

    /** Cap on hot conversation payload; 0 disables the size rule. */
    @Builder.Default
    long chatMaxTotalMb = 0;

    /** Cap on sessions per source namespace; 0 disables the count rule. */
    @Builder.Default
    int chatMaxPerSource = 0;

    /** Archives younger than this are never purged. Retention rejects less than one day. */
    @Builder.Default
    long trashGraceDays = GcConfig.DEFAULT_TRASH_GRACE_DAYS;

    /**
     * Explicit opt-in for permanent deletion of archived conversations in {@code .trash/}.
     * Off by default so garbage collection losslessly compresses conversation archives instead
     * of deleting them.
     */
    @Builder.Default
    boolean allowConversationDeletion = false;

    /** Per-session scratch ({@code conversations/<id>/tmp}) idle longer than this is swept; 0 disables. */
    @Builder.Default
    long sessionTmpMaxIdleDays = GcConfig.DEFAULT_SESSION_TMP_MAX_IDLE_DAYS;

    /** Exited sessions' background process logs idle longer than this are swept; 0 disables. */
    @Builder.Default
    long processOutputMaxIdleDays = GcConfig.DEFAULT_PROCESS_OUTPUT_MAX_IDLE_DAYS;

    /** Auxiliary state (queues, stale session dirs, breakdowns, web state, enforcer archive) max age; 0 disables. */
    @Builder.Default
    long auxMaxAgeDays = GcConfig.DEFAULT_AUX_MAX_AGE_DAYS;

    /** Number of newest memory-compaction backups to retain per scope; 0 disables pruning. */
    @Builder.Default
    int memoryBackupsKeep = GcConfig.DEFAULT_MEMORY_BACKUPS_KEEP;

    /** Number of newest deploy jar backups to retain per artifact under {@code backups/lib/}; 0 disables. */
    @Builder.Default
    int libBackupsKeep = GcConfig.DEFAULT_LIB_BACKUPS_KEEP;

    /** Number of newest extracted {@code classpath-*} native caches to retain per platform; 0 disables. */
    @Builder.Default
    int nativeLibsKeep = GcConfig.DEFAULT_NATIVE_LIBS_KEEP;

    /**
     * Session whose scratch is cleaned regardless of age (the {@code session_id} parameter,
     * including {@code "current"} resolved by the caller); null = age rule only.
     */
    String explicitSessionTmpId;

    /** The interactive session running gc; its scratch is never swept by the age rule. */
    String currentSessionId;

    public Path conversationsDirectory() {
        return kompileHome.resolve("conversations");
    }

    /**
     * The project roots project-scoped targets act on: {@link #workingDirectory} first, then
     * {@link #projectDirectories}; absolute and normalized. Duplicates are dropped by real path, so
     * a symlinked working directory and the real path {@link KnownProjects} records for the same
     * project count once (the first spelling is kept).
     */
    public List<Path> projectRoots() {
        Map<Path, Path> roots = new LinkedHashMap<>();
        if (workingDirectory != null) addRoot(roots, workingDirectory);
        if (projectDirectories != null) {
            for (Path root : projectDirectories) {
                if (root != null) addRoot(roots, root);
            }
        }
        return List.copyOf(roots.values());
    }

    private static void addRoot(Map<Path, Path> roots, Path root) {
        Path normalized = root.toAbsolutePath().normalize();
        Path key;
        try {
            key = normalized.toRealPath();
        } catch (IOException | RuntimeException missing) {
            key = normalized;
        }
        roots.putIfAbsent(key, normalized);
    }
}
