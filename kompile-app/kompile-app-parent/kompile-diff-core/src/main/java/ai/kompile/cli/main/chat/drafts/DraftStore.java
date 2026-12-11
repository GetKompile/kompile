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

import org.eclipse.jgit.diff.DiffAlgorithm;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.EditList;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.dircache.DirCache;
import org.eclipse.jgit.dircache.DirCacheBuilder;
import org.eclipse.jgit.dircache.DirCacheEntry;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.merge.MergeAlgorithm;
import org.eclipse.jgit.merge.MergeFormatter;
import org.eclipse.jgit.merge.MergeResult;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Version-controlled drafts of project edits, stored in a bare JGit repository at
 * {@code <project>/.kompile/drafts.git}.
 *
 * <p>This replaces the out-of-tree workflow agents improvised — copying repository files into
 * {@code ~/.cache/<session>-overlay-vN/} directories, writing hunks into markdown files, keeping
 * {@code path|base sha256|reviewed sha256} manifests and hand-written save/restore/diff3 scripts.
 * Every draft revision is a commit; every apply and revert is a commit; each carries the session,
 * agent and model that made it, so the history is reviewable and feeds the diff index.</p>
 *
 * <ul>
 *   <li>Draft head: {@code refs/kompile/drafts/<draftId>}. Each revision commit's tree holds
 *       {@code base/<path>} (the file as it was in the project when the draft first touched it;
 *       absent for a new file) and {@code work/<path>} (the drafted content). Revisions chain by
 *       parent, so the draft's own history is {@code git log} of that ref.</li>
 *   <li>Apply record: {@code refs/kompile/applies/<applyId>}. The apply commit's parent is the
 *       applied revision and its tree holds {@code before/<path>} (the live file before the apply;
 *       absent when the apply created it) and {@code after/<path>}. A revert is a commit on top of
 *       the apply commit, so an apply ref's head tells whether it is still in effect.</li>
 *   <li>Superseding: drafts are based on the live project files, so one draft cannot be stacked on
 *       another that has not been applied yet — when a later revision of draft B folds in draft A's
 *       change, A is closed with a revision whose status is {@code superseded} and whose
 *       {@code Kompile-Superseded-By} trailer names B. The files are carried unchanged for the history;
 *       the draft no longer applies and the default list hides it.</li>
 * </ul>
 *
 * <p>Applying is all-or-nothing and refuses when any live file no longer matches the draft's base
 * (the caller rebases first, a JGit three-way merge). The store never takes edit locks or checks
 * permissions — the tool layer does that before calling {@link #apply} or {@link #revert}.</p>
 */
public final class DraftStore implements AutoCloseable {

    /** Repository location relative to the project root; {@code .kompile/} is gitignored. */
    public static final String REPO_DIR = ".kompile/drafts.git";

    static final String DRAFT_REFS = "refs/kompile/drafts/";
    static final String APPLY_REFS = "refs/kompile/applies/";
    private static final String BASE = "base/";
    private static final String WORK = "work/";
    private static final String BEFORE = "before/";
    private static final String AFTER = "after/";

    public static final String STATUS_OPEN = "open";
    public static final String STATUS_APPLIED = "applied";
    public static final String STATUS_REVERTED = "reverted";
    public static final String STATUS_DISCARDED = "discarded";
    /** Closed because another draft's revision now carries the change ({@code Kompile-Superseded-By}). */
    public static final String STATUS_SUPERSEDED = "superseded";

    private static final Pattern TRAILER = Pattern.compile("^Kompile-([A-Za-z-]+): ?(.*)$");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Who made a revision, apply or revert. {@code modelSource} says how the model was learned. */
    public record DraftAuthor(String sessionId, String agent, String model, String modelSource) {
        public DraftAuthor {
            sessionId = blankToUnknown(sessionId);
            agent = blankToUnknown(agent);
            model = blankToUnknown(model);
            modelSource = blankToUnknown(modelSource);
        }
    }

    /** One drafted file; {@code base} is null when the draft creates the file. */
    public record DraftFile(String path, String base, String work) {
        public boolean isNew() { return base == null; }
    }

    /**
     * One revision of a draft. {@code supersededBy} names the draft that replaced this one when the
     * revision's status is {@link #STATUS_SUPERSEDED}; otherwise null.
     */
    public record DraftRevision(String draftId, String commitId, int revision, String title, String note,
                                DraftAuthor author, Instant time, String status, List<DraftFile> files,
                                String supersededBy) {
        public Optional<DraftFile> file(String path) {
            return files.stream().filter(f -> f.path().equals(path)).findFirst();
        }

        public boolean isSuperseded() { return STATUS_SUPERSEDED.equals(status); }
    }

    /** Draft listing row. {@code supersededBy} is set only when the status is {@link #STATUS_SUPERSEDED}. */
    public record DraftSummary(String draftId, String title, String status, int revision, String headCommit,
                               DraftAuthor lastAuthor, Instant updated, List<String> paths, String lastApplyId,
                               String supersededBy) {}

    /** One file written by an apply or revert; null {@code before}/{@code after} = file absent. */
    public record FileChange(String path, String before, String after) {}

    /** An apply and its current state ({@link #STATUS_APPLIED} or {@link #STATUS_REVERTED}). */
    public record ApplyRecord(String applyId, String commitId, String draftId, String draftCommit, int revision,
                              DraftAuthor author, Instant time, String status, List<FileChange> changes,
                              DraftAuthor revertedBy, String revertCommit) {}

    /**
     * An apply as listings show it: the {@link ApplyRecord} metadata and the paths it wrote, without
     * any file content. Read by {@link #applyEntries(String)}; use {@link #readApply(String)} for content.
     */
    public record ApplyEntry(String applyId, String commitId, String draftId, String draftCommit, int revision,
                             DraftAuthor author, Instant time, String status, List<String> paths,
                             DraftAuthor revertedBy, String revertCommit) {}

    /** Outcome of a rebase: a new revision, nothing to do, or per-file conflicts (nothing committed). */
    public record RebaseResult(DraftRevision revision, List<String> mergedPaths, Map<String, String> conflicts) {
        public boolean hasConflicts() { return !conflicts.isEmpty(); }
    }

    /** Where drafts are applied. The default is the project directory itself. */
    public interface Workspace {
        Optional<String> read(String path) throws IOException;
        void write(String path, String content) throws IOException;
        void delete(String path) throws IOException;
    }

    /** A request the store refuses; the message is agent-facing guidance. */
    public static final class DraftException extends Exception {
        public DraftException(String message) { super(message); }
    }

    private final Path projectRoot;
    private final Repository repo;

    private DraftStore(Path projectRoot, Repository repo) {
        this.projectRoot = projectRoot;
        this.repo = repo;
    }

    /** Open (creating on first use) the draft repository of {@code projectRoot}. */
    public static DraftStore open(Path projectRoot) throws IOException {
        Path root = projectRoot.toAbsolutePath().normalize();
        Path gitDir = root.resolve(REPO_DIR);
        Repository repo = new FileRepositoryBuilder().setGitDir(gitDir.toFile()).setBare().build();
        if (!repo.getObjectDatabase().exists()) {
            try {
                repo.create(true);
            } catch (IllegalStateException alreadyCreated) {
                // Another process created it between the check and the create.
            }
        }
        return new DraftStore(root, repo);
    }

    public Path projectRoot() { return projectRoot; }

    public Path repositoryDirectory() { return repo.getDirectory().toPath(); }

    /** Workspace over the project directory. */
    public Workspace projectWorkspace() {
        return new Workspace() {
            @Override
            public Optional<String> read(String path) throws IOException {
                Path file = resolve(path);
                return Files.isRegularFile(file)
                        ? Optional.of(Files.readString(file, StandardCharsets.UTF_8)) : Optional.empty();
            }

            @Override
            public void write(String path, String content) throws IOException {
                Path file = resolve(path);
                Path parent = file.getParent();
                if (parent != null) Files.createDirectories(parent);
                Files.writeString(file, content, StandardCharsets.UTF_8);
            }

            @Override
            public void delete(String path) throws IOException {
                Files.deleteIfExists(resolve(path));
            }
        };
    }

    /** Absolute path of a project-relative draft path. */
    public Path resolve(String path) {
        return projectRoot.resolve(path).normalize();
    }

    /**
     * Project-relative, slash-separated form of {@code file}; refuses paths outside the project and
     * paths inside version-control or draft metadata.
     */
    public String relativize(Path file) throws DraftException {
        Path absolute = file.toAbsolutePath().normalize();
        if (!absolute.startsWith(projectRoot)) {
            throw new DraftException("Drafts can only cover files inside the project (" + projectRoot
                    + "); " + absolute + " is outside it.");
        }
        String rel = projectRoot.relativize(absolute).toString().replace('\\', '/');
        if (rel.isEmpty()) throw new DraftException("A draft entry must name a file, not the project root.");
        if (rel.equals(".git") || rel.startsWith(".git/") || rel.startsWith(REPO_DIR)) {
            throw new DraftException("Drafts cannot cover version-control metadata: " + rel);
        }
        return rel;
    }

    // ── Drafting ─────────────────────────────────────────────────────────────

    /**
     * Start a draft. {@code work} maps project-relative paths to drafted content; each file's base is
     * read from {@code live} now.
     */
    public DraftRevision create(String title, DraftAuthor author, Map<String, String> work, Workspace live)
            throws IOException, DraftException {
        if (title == null || title.isBlank()) throw new DraftException("A draft needs a title.");
        if (work.isEmpty()) throw new DraftException("A draft needs at least one file.");
        Map<String, DraftFile> files = new TreeMap<>();
        for (Map.Entry<String, String> entry : work.entrySet()) {
            String path = entry.getKey();
            files.put(path, new DraftFile(path, live.read(path).orElse(null), entry.getValue()));
        }
        String draftId = newDraftId(author.sessionId(), title);
        ObjectId id = commitRevision(draftId, null, 1, title.strip(), null, author, files, STATUS_OPEN, Map.of());
        return readRevision(draftId, id);
    }

    /**
     * Add a revision. Files already in the draft keep their base; files new to the draft take their
     * base from {@code live}. {@code expectedHead} (optional) refuses the revision when someone else
     * revised the draft since the caller read it.
     */
    public DraftRevision revise(String draftId, String expectedHead, String note, DraftAuthor author,
                                Map<String, String> work, Collection<String> dropPaths, Workspace live)
            throws IOException, DraftException {
        DraftRevision head = head(draftId);
        requireOpen(head);
        if (expectedHead != null && !expectedHead.isBlank() && !head.commitId().startsWith(expectedHead.strip())) {
            throw new DraftException("Draft " + draftId + " is at revision " + head.revision() + " ("
                    + shortId(head.commitId()) + "), not " + expectedHead + ". Show it again and redo the change.");
        }
        Map<String, DraftFile> files = new TreeMap<>();
        for (DraftFile file : head.files()) files.put(file.path(), file);
        for (String path : dropPaths) {
            if (files.remove(path) == null) throw new DraftException("Draft " + draftId + " has no file " + path);
        }
        for (Map.Entry<String, String> entry : work.entrySet()) {
            String path = entry.getKey();
            DraftFile existing = files.get(path);
            String base = existing != null ? existing.base() : live.read(path).orElse(null);
            files.put(path, new DraftFile(path, base, entry.getValue()));
        }
        if (files.isEmpty()) throw new DraftException("A revision cannot drop every file; discard the draft instead.");
        ObjectId id = commitRevision(draftId, ObjectId.fromString(head.commitId()), head.revision() + 1,
                head.title(), note, author, files, STATUS_OPEN, Map.of());
        return readRevision(draftId, id);
    }

    /** Close a draft without applying it. The history stays; the draft no longer applies. */
    public DraftRevision discard(String draftId, String note, DraftAuthor author) throws IOException, DraftException {
        DraftRevision head = head(draftId);
        requireOpen(head);
        Map<String, DraftFile> files = new TreeMap<>();
        for (DraftFile file : head.files()) files.put(file.path(), file);
        ObjectId id = commitRevision(draftId, ObjectId.fromString(head.commitId()), head.revision() + 1,
                head.title(), note, author, files, STATUS_DISCARDED, Map.of());
        return readRevision(draftId, id);
    }

    /**
     * Close a draft because another draft now carries its change (drafts are based on the live files,
     * so a revision of {@code replacementId} that folds this draft's work in is the only way to
     * "stack" it). The files are kept unchanged for the history; the draft no longer applies and the
     * default list hides it. Refuses an unknown, discarded or itself-superseded replacement, so a
     * supersede chain always ends at a draft that can still be applied.
     */
    public DraftRevision supersede(String draftId, String replacementId, String note, DraftAuthor author)
            throws IOException, DraftException {
        DraftRevision head = head(draftId);
        requireOpen(head);
        if (replacementId == null || replacementId.isBlank()) {
            throw new DraftException("supersede needs the id of the draft that replaces " + draftId + ".");
        }
        String replacement = requireId(replacementId);
        if (replacement.equals(draftId)) {
            throw new DraftException("Draft " + draftId + " cannot supersede itself.");
        }
        DraftRevision target = head(replacement);
        if (STATUS_DISCARDED.equals(target.status())) {
            throw new DraftException("Draft " + replacement + " was discarded; it cannot supersede " + draftId
                    + ". Discard " + draftId + " instead.");
        }
        if (target.isSuperseded()) {
            throw new DraftException("Draft " + replacement + " is itself superseded by " + target.supersededBy()
                    + "; supersede " + draftId + " with that draft instead.");
        }
        Map<String, DraftFile> files = new TreeMap<>();
        for (DraftFile file : head.files()) files.put(file.path(), file);
        ObjectId id = commitRevision(draftId, ObjectId.fromString(head.commitId()), head.revision() + 1,
                head.title(), note, author, files, STATUS_SUPERSEDED, Map.of("Superseded-By", replacement));
        return readRevision(draftId, id);
    }

    /**
     * Three-way merge the draft onto the live files ({@code base}: the draft's base, {@code ours}: the
     * draft, {@code theirs}: live). Clean merges become a new revision whose base is the live file;
     * any conflict commits nothing and returns the conflicted text per file.
     */
    public RebaseResult rebase(String draftId, String note, DraftAuthor author, Workspace live)
            throws IOException, DraftException {
        DraftRevision head = head(draftId);
        requireOpen(head);
        Map<String, DraftFile> next = new TreeMap<>();
        Map<String, String> conflicts = new LinkedHashMap<>();
        List<String> merged = new ArrayList<>();
        for (DraftFile file : head.files()) {
            Optional<String> current = live.read(file.path());
            if (same(current, file.base())) {
                next.put(file.path(), file);
                continue;
            }
            if (current.isEmpty()) {
                conflicts.put(file.path(), "The file was deleted from the project after the draft was based on it.");
                continue;
            }
            String theirs = current.get();
            if (theirs.equals(file.work())) {
                next.put(file.path(), new DraftFile(file.path(), theirs, theirs));
                merged.add(file.path());
                continue;
            }
            MergeOutcome outcome = merge(file.base() == null ? "" : file.base(), file.work(), theirs);
            if (outcome.conflicted()) {
                conflicts.put(file.path(), outcome.text());
            } else {
                next.put(file.path(), new DraftFile(file.path(), theirs, outcome.text()));
                merged.add(file.path());
            }
        }
        if (!conflicts.isEmpty()) return new RebaseResult(null, merged, conflicts);
        if (merged.isEmpty()) return new RebaseResult(head, List.of(), Map.of());
        ObjectId id = commitRevision(draftId, ObjectId.fromString(head.commitId()), head.revision() + 1,
                head.title(), note == null || note.isBlank() ? "Rebased onto the project files" : note,
                author, next, STATUS_OPEN, Map.of("Rebase", String.join(",", merged)));
        return new RebaseResult(readRevision(draftId, id), merged, Map.of());
    }

    // ── Applying ─────────────────────────────────────────────────────────────

    /**
     * Write a revision (head when {@code commitId} is null) into {@code workspace}, all or nothing,
     * and record the apply. Refuses when a live file no longer matches the draft's base.
     */
    public ApplyRecord apply(String draftId, String commitId, DraftAuthor author, Workspace workspace)
            throws IOException, DraftException {
        DraftRevision revision = commitId == null || commitId.isBlank()
                ? head(draftId) : revision(draftId, commitId);
        requireOpen(head(draftId));
        List<FileChange> changes = new ArrayList<>();
        List<String> drifted = new ArrayList<>();
        for (DraftFile file : revision.files()) {
            Optional<String> current = workspace.read(file.path());
            if (same(current, file.work())) continue;
            if (!same(current, file.base())) {
                drifted.add(file.path());
                continue;
            }
            changes.add(new FileChange(file.path(), current.orElse(null), file.work()));
        }
        if (!drifted.isEmpty()) {
            throw new DraftException("Nothing written: these files changed in the project since the draft was based on "
                    + "them: " + String.join(", ", drifted) + ". Run draft action=rebase, review the merged revision, "
                    + "then apply again.");
        }
        if (changes.isEmpty()) {
            throw new DraftException("Nothing to apply: the project files already match revision "
                    + revision.revision() + " of " + draftId + ".");
        }

        String applyId = draftId + "-apply-" + randomHex(3);
        Map<String, String> trailers = new LinkedHashMap<>();
        trailers.put("Apply", applyId);
        trailers.put("Draft", draftId);
        trailers.put("Draft-Commit", revision.commitId());
        trailers.put("Revision", Integer.toString(revision.revision()));
        trailers.put("Status", STATUS_APPLIED);
        ObjectId recordCommit;
        try (ObjectInserter inserter = repo.newObjectInserter()) {
            DirCache cache = DirCache.newInCore();
            DirCacheBuilder builder = cache.builder();
            for (FileChange change : changes) {
                if (change.before() != null) addBlob(builder, inserter, BEFORE + change.path(), change.before());
                addBlob(builder, inserter, AFTER + change.path(), change.after());
            }
            builder.finish();
            ObjectId tree = cache.writeTree(inserter);
            recordCommit = insertCommit(inserter, tree, List.of(ObjectId.fromString(revision.commitId())),
                    "Apply " + draftId + " revision " + revision.revision() + ": " + revision.title(),
                    null, author, trailers);
            inserter.flush();
        }

        writeAll(workspace, changes, true);
        try {
            updateRef(APPLY_REFS + applyId, ObjectId.zeroId(), recordCommit, "apply " + draftId);
        } catch (IOException | DraftException e) {
            writeAll(workspace, changes, false);
            throw new DraftException("The apply could not be recorded (" + e.getMessage()
                    + "); every written file was restored.");
        }
        return readApply(applyId);
    }

    /**
     * Undo an apply, all or nothing: every file it wrote must still hold exactly what it wrote.
     * Files the apply created are deleted; the others get their pre-apply content back.
     */
    public ApplyRecord revert(String applyId, String note, DraftAuthor author, Workspace workspace)
            throws IOException, DraftException {
        ApplyRecord record = readApply(applyId);
        if (STATUS_REVERTED.equals(record.status())) {
            throw new DraftException("Apply " + applyId + " was already reverted (" + shortId(record.revertCommit()) + ").");
        }
        List<String> drifted = new ArrayList<>();
        List<FileChange> undo = new ArrayList<>();
        for (FileChange change : record.changes()) {
            if (!same(workspace.read(change.path()), change.after())) drifted.add(change.path());
            undo.add(new FileChange(change.path(), change.after(), change.before()));
        }
        if (!drifted.isEmpty()) {
            throw new DraftException("Nothing restored: these files were edited after apply " + applyId + ": "
                    + String.join(", ", drifted) + ". Reverting would discard those edits; resolve them first.");
        }
        Map<String, String> trailers = new LinkedHashMap<>();
        trailers.put("Apply", applyId);
        trailers.put("Draft", record.draftId());
        trailers.put("Draft-Commit", record.draftCommit());
        trailers.put("Revision", Integer.toString(record.revision()));
        trailers.put("Status", STATUS_REVERTED);
        ObjectId revertCommit;
        try (ObjectInserter inserter = repo.newObjectInserter(); RevWalk walk = new RevWalk(repo)) {
            RevCommit applyCommit = walk.parseCommit(ObjectId.fromString(record.commitId()));
            revertCommit = insertCommit(inserter, applyCommit.getTree(), List.of(applyCommit),
                    "Revert " + applyId, note, author, trailers);
            inserter.flush();
        }
        writeAll(workspace, undo, true);
        try {
            updateRef(APPLY_REFS + applyId, ObjectId.fromString(record.commitId()), revertCommit, "revert " + applyId);
        } catch (IOException | DraftException e) {
            writeAll(workspace, undo, false);
            throw new DraftException("The revert could not be recorded (" + e.getMessage()
                    + "); every file was put back to the applied content.");
        }
        return readApply(applyId);
    }

    // ── Reading ──────────────────────────────────────────────────────────────

    public DraftRevision head(String draftId) throws IOException, DraftException {
        Ref ref = repo.exactRef(DRAFT_REFS + requireId(draftId));
        if (ref == null || ref.getObjectId() == null) throw new DraftException("No draft named " + draftId + ".");
        return readRevision(draftId, ref.getObjectId());
    }

    /** A specific revision of a draft, by full or abbreviated commit id. */
    public DraftRevision revision(String draftId, String commitId) throws IOException, DraftException {
        for (DraftRevision revision : log(draftId)) {
            if (revision.commitId().startsWith(commitId.strip().toLowerCase(Locale.ROOT))) return revision;
        }
        throw new DraftException("Draft " + draftId + " has no revision " + commitId + ".");
    }

    /** Revisions newest first. */
    public List<DraftRevision> log(String draftId) throws IOException, DraftException {
        DraftRevision head = head(draftId);
        List<DraftRevision> revisions = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repo)) {
            RevCommit commit = walk.parseCommit(ObjectId.fromString(head.commitId()));
            while (commit != null) {
                revisions.add(readRevision(draftId, commit));
                commit = commit.getParentCount() == 0 ? null : walk.parseCommit(commit.getParent(0));
            }
        }
        return revisions;
    }

    /** Status of a draft head given its latest apply. Reads commit metadata only; never inflates blobs. */
    public String status(String draftId) throws IOException, DraftException {
        Ref ref = repo.exactRef(DRAFT_REFS + requireId(draftId));
        if (ref == null || ref.getObjectId() == null) throw new DraftException("No draft named " + draftId + ".");
        try (RevWalk walk = new RevWalk(repo)) {
            RevCommit commit = walk.parseCommit(ref.getObjectId());
            return effectiveStatus(trailers(commit).getOrDefault("Status", STATUS_OPEN), commit.name(),
                    latestApply(draftId));
        }
    }

    private ApplySummary latestApply(String draftId) throws IOException {
        ApplySummary latest = null;
        for (ApplySummary apply : applySummaries()) {
            if (apply.draftId().equals(draftId) && (latest == null || apply.time().isAfter(latest.time()))) {
                latest = apply;
            }
        }
        return latest;
    }

    /** All drafts, newest update first. Reads commit metadata and tree paths only; never inflates blobs. */
    public List<DraftSummary> list() throws IOException, DraftException {
        Map<String, ApplySummary> latestApply = new HashMap<>();
        for (ApplySummary apply : applySummaries()) {
            latestApply.merge(apply.draftId(), apply, (a, b) -> a.time().isAfter(b.time()) ? a : b);
        }
        List<DraftSummary> drafts = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repo)) {
            for (Ref ref : repo.getRefDatabase().getRefsByPrefix(DRAFT_REFS)) {
                String draftId = ref.getName().substring(DRAFT_REFS.length());
                RevCommit commit = walk.parseCommit(ref.getObjectId());
                Map<String, String> trailers = trailers(commit);
                ApplySummary apply = latestApply.get(draftId);
                String status = trailers.getOrDefault("Status", STATUS_OPEN);
                drafts.add(new DraftSummary(draftId, commit.getShortMessage(),
                        effectiveStatus(status, commit.name(), apply),
                        parseInt(trailers.get("Revision")), commit.name(), author(trailers),
                        Instant.ofEpochSecond(commit.getCommitTime()),
                        treePaths(commit, walk, WORK),
                        apply == null ? null : apply.applyId(),
                        STATUS_SUPERSEDED.equals(status) ? trailers.get("Superseded-By") : null));
            }
        }
        drafts.sort(Comparator.comparing(DraftSummary::updated).reversed());
        return drafts;
    }

    /**
     * Paths under {@code prefix} ({@code work/}, {@code after/}) of a commit, without opening a single
     * blob. A listing row needs only the path set; inflating every blob of every draft is what made
     * {@code draft action=list} take minutes on a store with a hundred large drafts.
     */
    private static List<String> treePaths(RevCommit commit, RevWalk walk, String prefix) throws IOException {
        List<String> paths = new ArrayList<>();
        try (TreeWalk tree = new TreeWalk(walk.getObjectReader())) {
            tree.addTree(commit.getTree());
            tree.setRecursive(true);
            while (tree.next()) {
                String path = tree.getPathString();
                if (path.startsWith(prefix)) paths.add(path.substring(prefix.length()));
            }
        }
        return List.copyOf(paths);
    }

    /**
     * Applies of one draft, or of every draft when {@code draftId} is null, newest first, with the
     * paths each wrote (the same paths as {@link ApplyRecord#changes()}). Reads commit metadata and
     * tree paths only: {@link #applies()} inflates every before/after blob, which on a store with a
     * thousand applies costs seconds to minutes when a listing needs only paths.
     */
    public List<ApplyEntry> applyEntries(String draftId) throws IOException {
        List<ApplyEntry> entries = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repo)) {
            for (Ref ref : repo.getRefDatabase().getRefsByPrefix(APPLY_REFS)) {
                RevCommit head = walk.parseCommit(ref.getObjectId());
                Map<String, String> headTrailers = trailers(head);
                boolean reverted = STATUS_REVERTED.equals(headTrailers.get("Status"));
                RevCommit applyCommit = reverted ? walk.parseCommit(head.getParent(0)) : head;
                Map<String, String> trailers = trailers(applyCommit);
                if (draftId != null && !draftId.equals(trailers.get("Draft"))) continue;
                entries.add(new ApplyEntry(ref.getName().substring(APPLY_REFS.length()), applyCommit.name(),
                        trailers.get("Draft"), trailers.get("Draft-Commit"), parseInt(trailers.get("Revision")),
                        author(trailers), Instant.ofEpochSecond(applyCommit.getCommitTime()),
                        reverted ? STATUS_REVERTED : STATUS_APPLIED, treePaths(applyCommit, walk, AFTER),
                        reverted ? author(headTrailers) : null, reverted ? head.name() : null));
            }
        }
        entries.sort(Comparator.comparing(ApplyEntry::time).reversed());
        return entries;
    }

    /** How many applies each draft has (draft id to count), from commit metadata alone. */
    public Map<String, Integer> applyCounts() throws IOException {
        Map<String, Integer> counts = new HashMap<>();
        for (ApplySummary apply : applySummaries()) {
            if (apply.draftId() != null) counts.merge(apply.draftId(), 1, Integer::sum);
        }
        return counts;
    }

    /** Every apply record, newest first, with full before/after content (for audit and revert). */
    public List<ApplyRecord> applies() throws IOException, DraftException {
        List<ApplyRecord> records = new ArrayList<>();
        for (Ref ref : repo.getRefDatabase().getRefsByPrefix(APPLY_REFS)) {
            records.add(readApply(ref.getName().substring(APPLY_REFS.length())));
        }
        records.sort(Comparator.comparing(ApplyRecord::time).reversed());
        return records;
    }

    /** Apply ref metadata for listing: no {@code before/} or {@code after/} blob is inflated. */
    private record ApplySummary(String applyId, String draftId, String draftCommit, Instant time, boolean reverted) {}

    private List<ApplySummary> applySummaries() throws IOException {
        List<ApplySummary> summaries = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repo)) {
            for (Ref ref : repo.getRefDatabase().getRefsByPrefix(APPLY_REFS)) {
                RevCommit head = walk.parseCommit(ref.getObjectId());
                Map<String, String> trailers = trailers(head);
                boolean reverted = STATUS_REVERTED.equals(trailers.get("Status"));
                RevCommit applyCommit = reverted ? walk.parseCommit(head.getParent(0)) : head;
                trailers = trailers(applyCommit);
                summaries.add(new ApplySummary(ref.getName().substring(APPLY_REFS.length()),
                        trailers.get("Draft"), trailers.get("Draft-Commit"),
                        Instant.ofEpochSecond(applyCommit.getCommitTime()), reverted));
            }
        }
        return summaries;
    }

    public ApplyRecord readApply(String applyId) throws IOException, DraftException {
        Ref ref = repo.exactRef(APPLY_REFS + requireId(applyId));
        if (ref == null || ref.getObjectId() == null) throw new DraftException("No apply named " + applyId + ".");
        try (RevWalk walk = new RevWalk(repo)) {
            RevCommit head = walk.parseCommit(ref.getObjectId());
            Map<String, String> headTrailers = trailers(head);
            RevCommit applyCommit = head;
            DraftAuthor revertedBy = null;
            String revertCommit = null;
            if (STATUS_REVERTED.equals(headTrailers.get("Status"))) {
                revertedBy = author(headTrailers);
                revertCommit = head.name();
                applyCommit = walk.parseCommit(head.getParent(0));
            }
            Map<String, String> trailers = trailers(applyCommit);
            Map<String, String> before = new TreeMap<>();
            Map<String, String> after = new TreeMap<>();
            readTree(applyCommit, (path, content) -> {
                if (path.startsWith(BEFORE)) before.put(path.substring(BEFORE.length()), content);
                else if (path.startsWith(AFTER)) after.put(path.substring(AFTER.length()), content);
            });
            List<FileChange> changes = new ArrayList<>();
            for (Map.Entry<String, String> entry : after.entrySet()) {
                changes.add(new FileChange(entry.getKey(), before.get(entry.getKey()), entry.getValue()));
            }
            return new ApplyRecord(applyId, applyCommit.name(), trailers.get("Draft"), trailers.get("Draft-Commit"),
                    parseInt(trailers.get("Revision")), author(trailers),
                    Instant.ofEpochSecond(applyCommit.getCommitTime()),
                    revertCommit == null ? STATUS_APPLIED : STATUS_REVERTED, changes, revertedBy, revertCommit);
        }
    }

    /** Unified diff of one file, {@code a/} and {@code b/} prefixed; null sides are empty files. */
    public static String unifiedDiff(String path, String before, String after) {
        RawText a = before == null ? RawText.EMPTY_TEXT : new RawText(before.getBytes(StandardCharsets.UTF_8));
        RawText b = after == null ? RawText.EMPTY_TEXT : new RawText(after.getBytes(StandardCharsets.UTF_8));
        EditList edits = DiffAlgorithm.getAlgorithm(DiffAlgorithm.SupportedAlgorithm.HISTOGRAM)
                .diff(RawTextComparator.DEFAULT, a, b);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DiffFormatter formatter = new DiffFormatter(out)) {
            formatter.format(edits, a, b);
        } catch (IOException e) {
            throw new IllegalStateException("in-memory diff failed", e);
        }
        return "--- " + (before == null ? "/dev/null" : "a/" + path) + "\n"
                + "+++ " + (after == null ? "/dev/null" : "b/" + path) + "\n"
                + out.toString(StandardCharsets.UTF_8);
    }

    /**
     * Runs JGit garbage collection (packs loose objects and prunes unreachable ones) on
     * {@code drafts.git}. Returns bytes reclaimed (never negative).
     */
    public long gc() throws IOException {
        if (!(repo instanceof org.eclipse.jgit.internal.storage.file.FileRepository fileRepo)) {
            return 0L;
        }
        Path gitDir = fileRepo.getDirectory().toPath();
        long before = directoryBytes(gitDir);
        try {
            org.eclipse.jgit.internal.storage.file.GC gc = new org.eclipse.jgit.internal.storage.file.GC(fileRepo);
            gc.gc();
        } catch (java.text.ParseException e) {
            throw new IOException("DraftStore git gc failed: " + e.getMessage(), e);
        }
        long after = directoryBytes(gitDir);
        return Math.max(0L, before - after);
    }

    private static long directoryBytes(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return 0L;
        try (var stream = Files.walk(dir)) {
            return stream.filter(Files::isRegularFile).mapToLong(p -> {
                try { return Files.size(p); } catch (IOException e) { return 0L; }
            }).sum();
        }
    }

    @Override
    public void close() {
        repo.close();
    }

    // ── Internals ────────────────────────────────────────────────────────────

    private record MergeOutcome(String text, boolean conflicted) {}

    private static MergeOutcome merge(String base, String ours, String theirs) {
        MergeAlgorithm algorithm = new MergeAlgorithm(
                DiffAlgorithm.getAlgorithm(DiffAlgorithm.SupportedAlgorithm.HISTOGRAM));
        MergeResult<RawText> result = algorithm.merge(RawTextComparator.DEFAULT,
                new RawText(base.getBytes(StandardCharsets.UTF_8)),
                new RawText(ours.getBytes(StandardCharsets.UTF_8)),
                new RawText(theirs.getBytes(StandardCharsets.UTF_8)));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            new MergeFormatter().formatMerge(out, result, List.of("base", "draft", "project"),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("in-memory merge failed", e);
        }
        return new MergeOutcome(out.toString(StandardCharsets.UTF_8), result.containsConflicts());
    }

    /** Write {@code after} (forward) or {@code before} (rollback) of every change; rolls back on failure. */
    private static void writeAll(Workspace workspace, List<FileChange> changes, boolean forward)
            throws IOException, DraftException {
        List<FileChange> done = new ArrayList<>();
        for (FileChange change : changes) {
            String target = forward ? change.after() : change.before();
            try {
                if (target == null) workspace.delete(change.path());
                else workspace.write(change.path(), target);
                done.add(change);
            } catch (IOException e) {
                if (!forward) throw e;
                for (int i = done.size() - 1; i >= 0; i--) {
                    FileChange undo = done.get(i);
                    if (undo.before() == null) workspace.delete(undo.path());
                    else workspace.write(undo.path(), undo.before());
                }
                throw new DraftException("Writing " + change.path() + " failed (" + e.getMessage()
                        + "); the " + done.size() + " file(s) already written were restored.");
            }
        }
    }

    private ObjectId commitRevision(String draftId, ObjectId parent, int number, String title, String note,
                                    DraftAuthor author, Map<String, DraftFile> files, String status,
                                    Map<String, String> extraTrailers) throws IOException, DraftException {
        Map<String, String> trailers = new LinkedHashMap<>();
        trailers.put("Draft", draftId);
        trailers.put("Revision", Integer.toString(number));
        trailers.put("Status", status);
        trailers.putAll(extraTrailers);
        ObjectId id;
        try (ObjectInserter inserter = repo.newObjectInserter()) {
            DirCache cache = DirCache.newInCore();
            DirCacheBuilder builder = cache.builder();
            for (DraftFile file : files.values()) {
                if (file.base() != null) addBlob(builder, inserter, BASE + file.path(), file.base());
                addBlob(builder, inserter, WORK + file.path(), file.work());
            }
            builder.finish();
            ObjectId tree = cache.writeTree(inserter);
            id = insertCommit(inserter, tree, parent == null ? List.of() : List.of(parent), title, note,
                    author, trailers);
            inserter.flush();
        }
        updateRef(DRAFT_REFS + draftId, parent == null ? ObjectId.zeroId() : parent, id,
                "draft " + draftId + " revision " + number);
        return id;
    }

    private ObjectId insertCommit(ObjectInserter inserter, ObjectId tree, List<? extends ObjectId> parents,
                                  String title, String note, DraftAuthor author, Map<String, String> trailers)
            throws IOException {
        StringBuilder message = new StringBuilder(oneLine(title)).append("\n\n");
        if (note != null && !note.isBlank()) message.append(note.strip()).append("\n\n");
        Map<String, String> all = new LinkedHashMap<>(trailers);
        all.put("Session", author.sessionId());
        all.put("Agent", author.agent());
        all.put("Model", author.model());
        all.put("Model-Source", author.modelSource());
        all.put("Project", projectRoot.toString());
        all.forEach((key, value) -> message.append("Kompile-").append(key).append(": ")
                .append(oneLine(value)).append('\n'));
        PersonIdent ident = new PersonIdent(author.agent() + " (" + author.model() + ")",
                author.sessionId().replaceAll("[^A-Za-z0-9._-]", "_") + "@kompile.draft",
                Date.from(Instant.now()), TimeZone.getDefault());
        CommitBuilder commit = new CommitBuilder();
        commit.setTreeId(tree);
        commit.setParentIds(parents.toArray(new ObjectId[0]));
        commit.setAuthor(ident);
        commit.setCommitter(ident);
        commit.setMessage(message.toString());
        return inserter.insert(commit);
    }

    private void updateRef(String ref, ObjectId expected, ObjectId next, String reason)
            throws IOException, DraftException {
        RefUpdate update = repo.updateRef(ref);
        update.setExpectedOldObjectId(expected);
        update.setNewObjectId(next);
        update.setRefLogMessage(reason, false);
        RefUpdate.Result result = update.update();
        switch (result) {
            case NEW, FAST_FORWARD, FORCED -> { }
            case LOCK_FAILURE, REJECTED -> throw new DraftException(ref.substring(ref.lastIndexOf('/') + 1)
                    + " was changed by someone else at the same moment; read it again and retry.");
            default -> throw new IOException("Updating " + ref + " failed: " + result);
        }
    }

    private DraftRevision readRevision(String draftId, ObjectId commitId) throws IOException {
        try (RevWalk walk = new RevWalk(repo)) {
            return readRevision(draftId, walk.parseCommit(commitId));
        }
    }

    private DraftRevision readRevision(String draftId, RevCommit commit) throws IOException {
        Map<String, String> trailers = trailers(commit);
        Map<String, String> base = new TreeMap<>();
        Map<String, String> work = new TreeMap<>();
        readTree(commit, (path, content) -> {
            if (path.startsWith(BASE)) base.put(path.substring(BASE.length()), content);
            else if (path.startsWith(WORK)) work.put(path.substring(WORK.length()), content);
        });
        List<DraftFile> files = new ArrayList<>();
        work.forEach((path, content) -> files.add(new DraftFile(path, base.get(path), content)));
        String body = commit.getFullMessage();
        return new DraftRevision(draftId, commit.name(), parseInt(trailers.get("Revision")),
                commit.getShortMessage(), note(body), author(trailers),
                Instant.ofEpochSecond(commit.getCommitTime()),
                trailers.getOrDefault("Status", STATUS_OPEN), List.copyOf(files),
                STATUS_SUPERSEDED.equals(trailers.get("Status")) ? trailers.get("Superseded-By") : null);
    }

    private interface BlobVisitor {
        void visit(String path, String content) throws IOException;
    }

    private void readTree(RevCommit commit, BlobVisitor visitor) throws IOException {
        try (TreeWalk walk = new TreeWalk(repo)) {
            walk.addTree(commit.getTree());
            walk.setRecursive(true);
            while (walk.next()) {
                byte[] bytes = repo.open(walk.getObjectId(0), Constants.OBJ_BLOB).getBytes();
                visitor.visit(walk.getPathString(), new String(bytes, StandardCharsets.UTF_8));
            }
        }
    }

    private static void addBlob(DirCacheBuilder builder, ObjectInserter inserter, String path, String content)
            throws IOException {
        DirCacheEntry entry = new DirCacheEntry(path);
        entry.setFileMode(FileMode.REGULAR_FILE);
        entry.setObjectId(inserter.insert(Constants.OBJ_BLOB, content.getBytes(StandardCharsets.UTF_8)));
        builder.add(entry);
    }

    private static Map<String, String> trailers(RevCommit commit) {
        Map<String, String> trailers = new LinkedHashMap<>();
        for (String line : commit.getFullMessage().split("\n")) {
            Matcher matcher = TRAILER.matcher(line);
            if (matcher.matches()) trailers.put(matcher.group(1), matcher.group(2).strip());
        }
        return trailers;
    }

    private static String note(String fullMessage) {
        String[] parts = fullMessage.split("\n", -1);
        StringBuilder note = new StringBuilder();
        for (int i = 1; i < parts.length; i++) {
            if (TRAILER.matcher(parts[i]).matches()) break;
            note.append(parts[i]).append('\n');
        }
        String text = note.toString().strip();
        return text.isEmpty() ? null : text;
    }

    private static DraftAuthor author(Map<String, String> trailers) {
        return new DraftAuthor(trailers.get("Session"), trailers.get("Agent"), trailers.get("Model"),
                trailers.get("Model-Source"));
    }

    private static String effectiveStatus(DraftRevision head, ApplyRecord latestApply) {
        if (STATUS_DISCARDED.equals(head.status())) return STATUS_DISCARDED;
        if (head.isSuperseded()) return STATUS_SUPERSEDED;
        if (latestApply == null) return STATUS_OPEN;
        if (STATUS_REVERTED.equals(latestApply.status())) return STATUS_REVERTED;
        return Objects.equals(latestApply.draftCommit(), head.commitId()) ? STATUS_APPLIED : STATUS_OPEN;
    }

    /** Metadata-only twin of {@link #effectiveStatus(DraftRevision, ApplyRecord)} for the listing path. */
    private static String effectiveStatus(String headStatus, String headCommitId, ApplySummary latestApply) {
        if (STATUS_DISCARDED.equals(headStatus)) return STATUS_DISCARDED;
        if (STATUS_SUPERSEDED.equals(headStatus)) return STATUS_SUPERSEDED;
        if (latestApply == null) return STATUS_OPEN;
        if (latestApply.reverted()) return STATUS_REVERTED;
        return Objects.equals(latestApply.draftCommit(), headCommitId) ? STATUS_APPLIED : STATUS_OPEN;
    }

    /** A closed draft (discarded or superseded) can no longer be revised, rebased or applied. */
    private static void requireOpen(DraftRevision head) throws DraftException {
        if (STATUS_DISCARDED.equals(head.status())) {
            throw new DraftException("Draft " + head.draftId() + " was discarded; start a new draft.");
        }
        if (head.isSuperseded()) {
            throw new DraftException("Draft " + head.draftId() + " was superseded by " + head.supersededBy()
                    + "; work on that draft instead.");
        }
    }

    private static boolean same(Optional<String> live, String expected) {
        return expected == null ? live.isEmpty() : live.isPresent() && live.get().equals(expected);
    }

    private static String requireId(String id) throws DraftException {
        if (id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9._-]*") || id.contains("..") || id.endsWith(".lock")) {
            throw new DraftException("Invalid id: " + id);
        }
        return id;
    }

    private String newDraftId(String sessionId, String title) throws IOException {
        String session = sessionId.replaceAll("[^A-Za-z0-9]", "");
        session = session.length() > 8 ? session.substring(0, 8) : session;
        String slug = title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-+|-+$)", "");
        if (slug.length() > 32) slug = slug.substring(0, 32).replaceAll("-+$", "");
        String stem = (session.isEmpty() ? "draft" : session) + (slug.isEmpty() ? "" : "-" + slug);
        String candidate = stem;
        while (repo.exactRef(DRAFT_REFS + candidate) != null) {
            candidate = stem + "-" + randomHex(2);
        }
        return candidate;
    }

    private static String randomHex(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    public static String shortId(String commitId) {
        return commitId == null ? "" : commitId.substring(0, Math.min(10, commitId.length()));
    }

    private static int parseInt(String value) {
        try {
            return value == null ? 0 : Integer.parseInt(value.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String oneLine(String value) {
        return value == null ? "" : value.replaceAll("[\\r\\n]+", " ").strip();
    }

    private static String blankToUnknown(String value) {
        return value == null || value.isBlank() ? "unknown" : value.strip();
    }
}
