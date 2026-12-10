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

package ai.kompile.cli.main.chat.drafts;

import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.cli.main.chat.drafts.DraftStore.ApplyRecord;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftAuthor;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftFile;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftRevision;
import ai.kompile.cli.main.chat.drafts.DraftStore.FileChange;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Records draft revisions, applies and reverts in the diff index (project scope and the global
 * user index), so {@code diff_index} and the diff browser show drafted changes alongside
 * transcript-mined edits — with the session, agent and model that made them.
 *
 * <p>A revision entry is the change that revision made to a file (against the previous revision,
 * or the base for the file's first revision); apply and revert entries are the change written to
 * the project. Ids are derived from the draft-store commit and the path, so recording twice is a
 * no-op.</p>
 */
public final class DraftDiffIndexFeed {

    public static final String SOURCE = "kompile-draft";
    public static final String TOOL_NAME = "draft";
    public static final String TYPE_REVISION = "draft";
    public static final String TYPE_APPLY = "draft-apply";
    public static final String TYPE_REVERT = "draft-revert";

    /** The per-project index directory used by {@code diff_index} in local mode. */
    public static final String PROJECT_INDEX_DIR = ".kompile/agent-state/diff-index";

    private final Path projectRoot;
    private final List<Path> indexDirectories;

    public DraftDiffIndexFeed(Path projectRoot) {
        this(projectRoot, List.of(projectRoot.resolve(PROJECT_INDEX_DIR),
                Path.of(System.getProperty("user.home"), ".kompile", "agent-state", "diff-index")));
    }

    DraftDiffIndexFeed(Path projectRoot, List<Path> indexDirectories) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.indexDirectories = List.copyOf(indexDirectories);
    }

    /** Record what {@code revision} changed relative to {@code previous} (null for the first revision). */
    public int recordRevision(DraftRevision revision, DraftRevision previous) throws IOException {
        List<DiffIndexEntry> entries = new ArrayList<>();
        for (DraftFile file : revision.files()) {
            String before = previous == null ? file.base()
                    : previous.file(file.path()).map(DraftFile::work).orElse(file.base());
            if (Objects.equals(before, file.work())) continue;
            entries.add(entry(TYPE_REVISION, revision.draftId(), revision.commitId(), revision.author(),
                    revision.time(), file.path(), before, file.work()));
        }
        return write(entries);
    }

    /** Record the files an apply wrote ({@code revert=false}) or a revert restored. */
    public int recordApply(ApplyRecord record, boolean revert) throws IOException {
        List<DiffIndexEntry> entries = new ArrayList<>();
        for (FileChange change : record.changes()) {
            entries.add(revert
                    ? entry(TYPE_REVERT, record.draftId(), record.revertCommit(), record.revertedBy(),
                            Instant.now(), change.path(), change.after(), change.before())
                    : entry(TYPE_APPLY, record.draftId(), record.commitId(), record.author(),
                            record.time(), change.path(), change.before(), change.after()));
        }
        return write(entries);
    }

    private DiffIndexEntry entry(String type, String draftId, String commitId, DraftAuthor author, Instant time,
                                 String path, String before, String after) {
        String diff = DraftStore.unifiedDiff(path, before, after);
        return DiffIndexEntry.builder()
                .id(UUID.nameUUIDFromBytes((type + ":" + commitId + ":" + path)
                        .getBytes(StandardCharsets.UTF_8)).toString())
                .agent(author.agent())
                .source(SOURCE)
                .sessionId(author.sessionId())
                .sessionFingerprint(SOURCE + ":" + author.sessionId())
                .sourceCallId(commitId)
                .projectDirectory(projectRoot.toString())
                .filePath(projectRoot.resolve(path).toString())
                .toolName(TOOL_NAME)
                .diffType(type)
                .oldString(before)
                .newString(after)
                .unifiedDiff(diff)
                .timestamp(time.toString())
                .linesAdded(countLines(diff, '+'))
                .linesRemoved(countLines(diff, '-'))
                .model(author.model())
                .draftId(draftId)
                .commitId(commitId)
                .build();
    }

    /**
     * Persist entries not yet in each index directory. Ids are derived from an immutable commit and
     * path, so an existing entry file is already correct and the whole index never needs loading.
     *
     * @return entries newly written to the first (project) index directory
     */
    private int write(List<DiffIndexEntry> entries) throws IOException {
        int written = -1;
        for (Path directory : indexDirectories) {
            Files.createDirectories(directory);
            List<DiffIndexEntry> missing = entries.stream()
                    .filter(e -> !Files.exists(directory.resolve(e.getId() + ".json")))
                    .toList();
            int count = missing.isEmpty() ? 0 : new DiffIndexService(directory).upsertEntries(missing);
            if (written < 0) written = count;
        }
        return Math.max(written, 0);
    }

    private static long countLines(String diff, char marker) {
        String header = "" + marker + marker + marker;
        return diff.lines().filter(l -> !l.isEmpty() && l.charAt(0) == marker && !l.startsWith(header)).count();
    }
}
