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
import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.logs.LogPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Archives idle chat sessions and gzips the archives. Reversible: a session comes back with
 * {@link ChatTranscriptRetention#restore} until its archive is purged. Live and pinned
 * sessions are protected by the retention rules themselves.
 */
public final class ChatArchiveGcTarget implements GcTarget {

    public static final String ID = "chats";
    private static final Logger log = LoggerFactory.getLogger(ChatArchiveGcTarget.class);
    private static final Duration MIN_SWEEP_INTERVAL = Duration.ofHours(24);

    @Override public String id() { return ID; }

    @Override public String description() { return "Archive idle chat sessions and gzip the archives"; }

    @Override public boolean reversible() { return true; }

    @Override public boolean defaultSelected() { return true; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        File conversations = options.conversationsDirectory().toFile();
        ChatTranscriptRetention.Policy policy = ChatTranscriptRetention.Policy.of(
                options.getChatMaxAgeDays(), options.getChatMaxTotalMb(), options.getChatMaxPerSource());
        ChatTranscriptRetention.Result archived = new ChatTranscriptRetention(policy).apply(conversations, dryRun);
        ChatTranscriptRetention.PackResult packed = ChatTranscriptRetention.packTrash(conversations, dryRun);

        List<String> notes = new ArrayList<>();
        String verb = dryRun ? "would archive " : "archived ";
        notes.add(verb + archived.totalRetired() + " session(s), "
                + GcReport.formatBytes(archived.archivedBytes()) + " (by age " + archived.deletedByAge()
                + ", by count " + archived.deletedByCount() + ", by size " + archived.deletedBySize() + ")");
        if (archived.protectedSessions() > 0)
            notes.add(archived.protectedSessions() + " matching session(s) left alone: live or pinned");
        if (dryRun) {
            long toPack = archived.archivedBytes() + packed.originalBytes();
            if (toPack > 0)
                notes.add(GcReport.formatBytes(toPack) + " would be gzip-packed; the saving depends on how well it compresses");
        } else if (packed.packed() > 0) {
            notes.add("packed " + packed.packed() + " archive(s): " + GcReport.formatBytes(packed.originalBytes())
                    + " -> " + GcReport.formatBytes(packed.packedBytes()));
        }
        if (packed.skipped() > 0) notes.add(packed.skipped() + " pinned archive(s) not packed");

        List<String> failures = new ArrayList<>(archived.failures());
        failures.addAll(packed.failures());
        return new GcResult(ID, dryRun, archived.hotBytesBefore(), packed.reclaimedBytes(),
                archived.totalRetired() + packed.packed(), notes, failures);
    }

    /**
     * Best-effort, 24h rate-limited reversible archive+pack pass for aged unpinned chats.
     * Controlled by {@link GcConfig#autoArchiveAtStartup}; never performs irreversible purge.
     */
    public static void sweepAtStartup() {
        try {
            GcConfig config = GcConfig.load();
            if (!config.autoArchiveAtStartup) return;
            File stamp = new File(LogPaths.logsDirectory(), ".chat-archive-sweep.stamp");
            if (stamp.isFile()
                    && System.currentTimeMillis() - stamp.lastModified() < MIN_SWEEP_INTERVAL.toMillis()) {
                return;
            }
            new ChatArchiveGcTarget().run(config.toOptions(KompileHome.homeDirectory().toPath(), null), false);
            File parent = stamp.getParentFile();
            if (parent != null) Files.createDirectories(parent.toPath());
            Files.writeString(stamp.toPath(), Instant.now().toString());
        } catch (Throwable failure) {
            log.debug("Automatic chat archive sweep skipped: {}", failure.getMessage());
        }
    }
}
