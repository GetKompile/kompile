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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * User-editable garbage-collection defaults, persisted at
 * {@code <kompile-home>/config/gc-config.json}.
 *
 * <p>When the file is absent or unreadable, {@link #load()} returns the defaults. All fields
 * are optional on read, so a partial file is tolerated. Only the age rule is on by default:
 * the size and per-source caps archive recent sessions once a store is over the cap, so they
 * stay off until the user opts in.
 */
public final class GcConfig {

    public static final long DEFAULT_CHAT_MAX_AGE_DAYS = 30;
    public static final long DEFAULT_TRASH_GRACE_DAYS = 7;
    public static final long DEFAULT_SESSION_TMP_MAX_IDLE_DAYS = 7;
    public static final long DEFAULT_PROCESS_OUTPUT_MAX_IDLE_DAYS = 7;
    public static final long DEFAULT_AUX_MAX_AGE_DAYS = 30;
    public static final int DEFAULT_MEMORY_BACKUPS_KEEP = 5;
    public static final int DEFAULT_LIB_BACKUPS_KEEP = 2;
    public static final int DEFAULT_NATIVE_LIBS_KEEP = 1;

    private static final Logger log = LoggerFactory.getLogger(GcConfig.class);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    public long chatMaxAgeDays = DEFAULT_CHAT_MAX_AGE_DAYS;
    public long chatMaxTotalMb = 0;
    public int chatMaxPerSource = 0;
    public long trashGraceDays = DEFAULT_TRASH_GRACE_DAYS;
    /** Per-session scratch ({@code conversations/<id>/tmp}) idle longer than this is swept; 0 disables. */
    public long sessionTmpMaxIdleDays = DEFAULT_SESSION_TMP_MAX_IDLE_DAYS;
    /** Exited sessions' background process logs idle longer than this are swept; 0 disables. */
    public long processOutputMaxIdleDays = DEFAULT_PROCESS_OUTPUT_MAX_IDLE_DAYS;
    /** Auxiliary state (queues, stale session dirs, breakdowns, web state, enforcer archive) max age; 0 disables. */
    public long auxMaxAgeDays = DEFAULT_AUX_MAX_AGE_DAYS;
    /** Number of newest memory-compaction backup snapshots to retain per scope; 0 disables pruning. */
    public int memoryBackupsKeep = DEFAULT_MEMORY_BACKUPS_KEEP;
    /** Number of newest deploy jar backups to retain per artifact in {@code backups/lib/}; 0 disables pruning. */
    public int libBackupsKeep = DEFAULT_LIB_BACKUPS_KEEP;
    /** Number of newest extracted {@code classpath-*} native library caches to retain per platform; 0 disables pruning. */
    public int nativeLibsKeep = DEFAULT_NATIVE_LIBS_KEEP;
    /** Whether CLI startup runs a 24h rate-limited reversible archive+pack pass for idle unpinned chats (opt-in; off by default). */
    public boolean autoArchiveAtStartup = false;

    public GcOptions toOptions(Path kompileHome, Path workingDirectory) {
        return GcOptions.builder()
                .kompileHome(kompileHome)
                .workingDirectory(workingDirectory)
                .chatMaxAgeDays(chatMaxAgeDays)
                .chatMaxTotalMb(chatMaxTotalMb)
                .chatMaxPerSource(chatMaxPerSource)
                .trashGraceDays(trashGraceDays)
                .sessionTmpMaxIdleDays(sessionTmpMaxIdleDays)
                .processOutputMaxIdleDays(processOutputMaxIdleDays)
                .auxMaxAgeDays(auxMaxAgeDays)
                .memoryBackupsKeep(memoryBackupsKeep)
                .libBackupsKeep(libBackupsKeep)
                .nativeLibsKeep(nativeLibsKeep)
                .build();
    }

    /** {@code <kompile-home>/config/gc-config.json} */
    public static File configFile() {
        return new File(KompileHome.configDirectory(), "gc-config.json");
    }

    public static GcConfig load() {
        return load(configFile());
    }

    public static GcConfig load(File file) {
        if (!file.isFile()) {
            return new GcConfig();
        }
        try {
            GcConfig config = MAPPER.readValue(file, GcConfig.class);
            return config != null ? config : new GcConfig();
        } catch (IOException e) {
            log.warn("Failed to read {}: {}", file, e.getMessage());
            return new GcConfig();
        }
    }

    public void save() {
        save(configFile());
    }

    public void save(File file) {
        try {
            File parent = file.getParentFile();
            if (parent != null) {
                Files.createDirectories(parent.toPath());
            }
            Files.writeString(file.toPath(),
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(this),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Failed to write {}: {}", file, e.getMessage());
        }
    }
}
