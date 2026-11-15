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

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Archives idle chat sessions and gzips the archives. Reversible: a session comes back with
 * {@link ChatTranscriptRetention#restore} until its archive is purged. Live and pinned
 * sessions are protected by the retention rules themselves.
 */
public final class ChatArchiveGcTarget implements GcTarget {

    public static final String ID = "chats";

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
}
