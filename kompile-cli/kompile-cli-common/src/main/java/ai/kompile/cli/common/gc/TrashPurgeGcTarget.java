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

import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Permanently deletes archived sessions older than the grace period. Not reversible, so it
 * only runs when named. The grace period is passed through untouched: retention rejects
 * anything under one day and that rejection is reported, never silently adjusted.
 */
public final class TrashPurgeGcTarget implements GcTarget {

    public static final String ID = "trash";

    @Override public String id() { return ID; }

    @Override public String description() { return "Permanently delete archived chats past the grace period"; }

    @Override public boolean reversible() { return false; }

    @Override public boolean defaultSelected() { return false; }

    @Override public GcResult run(GcOptions options, boolean dryRun) throws IOException {
        Path conversations = options.conversationsDirectory();
        long scanned = GcFiles.size(conversations.resolve(".trash"));
        long reclaimed = ChatTranscriptRetention.purgeTrash(conversations.toFile(),
                Duration.ofDays(options.getTrashGraceDays()), dryRun);
        String note = (dryRun ? "would purge " : "purged ") + "archives retired more than "
                + options.getTrashGraceDays() + " day(s) ago; pinned sessions are kept";
        return new GcResult(ID, dryRun, scanned, reclaimed, 0, List.of(note), List.of());
    }
}
