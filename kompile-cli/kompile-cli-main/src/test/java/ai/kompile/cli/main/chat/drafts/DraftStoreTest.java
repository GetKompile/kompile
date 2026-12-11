package ai.kompile.cli.main.chat.drafts;

import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.cli.main.chat.drafts.DraftStore.ApplyEntry;
import ai.kompile.cli.main.chat.drafts.DraftStore.ApplyRecord;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftAuthor;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftException;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftRevision;
import ai.kompile.cli.main.chat.drafts.DraftStore.FileChange;
import ai.kompile.cli.main.chat.drafts.DraftStore.RebaseResult;
import ai.kompile.cli.main.chat.drafts.DraftStore.Workspace;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DraftStoreTest {

    private static final DraftAuthor WORKER = new DraftAuthor("sess-worker-1", "worker", "sonnet", "agent-config");
    private static final DraftAuthor LEAD = new DraftAuthor("sess-lead-2", "lead", "opus", "self-reported");

    @TempDir Path project;

    private void file(String rel, String content) throws IOException {
        Path path = project.resolve(rel);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }

    private String read(String rel) throws IOException {
        return Files.readString(project.resolve(rel));
    }

    @Test
    void revisionsAreCommitsCarryingSessionAgentAndModel() throws Exception {
        file("src/a.txt", "one\ntwo\nthree\n");
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision r1 = store.create("Change two", WORKER,
                    Map.of("src/a.txt", "one\nTWO\nthree\n"), store.projectWorkspace());
            DraftRevision r2 = store.revise(r1.draftId(), r1.commitId(), "also three", LEAD,
                    Map.of("src/a.txt", "one\nTWO\nTHREE\n", "src/new.txt", "fresh\n"), List.of(),
                    store.projectWorkspace());

            assertEquals(1, r1.revision());
            assertEquals(2, r2.revision());
            assertEquals("one\ntwo\nthree\n", r2.file("src/a.txt").orElseThrow().base(),
                    "a file keeps its original base across revisions");
            assertTrue(r2.file("src/new.txt").orElseThrow().isNew());
            assertEquals("one\ntwo\nthree\n", read("src/a.txt"), "drafting never touches the project");

            List<DraftRevision> log = store.log(r1.draftId());
            assertEquals(List.of(2, 1), log.stream().map(DraftRevision::revision).toList());
            assertEquals("opus", log.get(0).author().model());
            assertEquals("sonnet", log.get(1).author().model());
            assertEquals("sess-worker-1", log.get(1).author().sessionId());
            assertEquals("also three", log.get(0).note());
        }
        // The draft history is plain git: the head commit carries the trailers.
        try (Repository repo = new FileRepositoryBuilder()
                .setGitDir(project.resolve(DraftStore.REPO_DIR).toFile()).setBare().build();
             RevWalk walk = new RevWalk(repo)) {
            String ref = repo.getRefDatabase().getRefsByPrefix(DraftStore.DRAFT_REFS).get(0).getName();
            RevCommit head = walk.parseCommit(repo.exactRef(ref).getObjectId());
            assertTrue(head.getFullMessage().contains("Kompile-Model: opus"));
            assertTrue(head.getFullMessage().contains("Kompile-Session: sess-lead-2"));
            assertEquals(1, head.getParentCount());
        }
    }

    @Test
    void reviseRefusesAStaleExpectedRevision() throws Exception {
        file("a.txt", "x\n");
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision r1 = store.create("t", WORKER, Map.of("a.txt", "y\n"), store.projectWorkspace());
            store.revise(r1.draftId(), null, null, WORKER, Map.of("a.txt", "z\n"), List.of(), store.projectWorkspace());
            DraftException stale = assertThrows(DraftException.class, () -> store.revise(r1.draftId(),
                    r1.commitId(), null, LEAD, Map.of("a.txt", "w\n"), List.of(), store.projectWorkspace()));
            assertTrue(stale.getMessage().contains("not " + r1.commitId()));
        }
    }

    @Test
    void applyIsAtomicAuditedAndRevertible() throws Exception {
        file("a.txt", "a\n");
        file("b.txt", "b\n");
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision draft = store.create("two files", WORKER,
                    Map.of("a.txt", "A\n", "b.txt", "B\n", "c.txt", "C\n"), store.projectWorkspace());

            ApplyRecord applied = store.apply(draft.draftId(), null, LEAD, store.projectWorkspace());
            assertEquals("A\n", read("a.txt"));
            assertEquals("B\n", read("b.txt"));
            assertEquals("C\n", read("c.txt"));
            assertEquals(DraftStore.STATUS_APPLIED, applied.status());
            assertEquals("opus", applied.author().model());
            assertEquals(DraftStore.STATUS_APPLIED, store.status(draft.draftId()));
            assertEquals(3, applied.changes().size());

            DraftException again = assertThrows(DraftException.class,
                    () -> store.apply(draft.draftId(), null, LEAD, store.projectWorkspace()));
            assertTrue(again.getMessage().startsWith("Nothing to apply"));

            ApplyRecord reverted = store.revert(applied.applyId(), "wrong window", WORKER, store.projectWorkspace());
            assertEquals("a\n", read("a.txt"));
            assertEquals("b\n", read("b.txt"));
            assertFalse(Files.exists(project.resolve("c.txt")), "a file the apply created is removed");
            assertEquals(DraftStore.STATUS_REVERTED, reverted.status());
            assertEquals("sonnet", reverted.revertedBy().model());
            assertEquals(1, store.applies().size(), "revert is recorded on the same apply ref");
        }
    }

    @Test
    void applyEntriesAndCountsMatchTheFullRecordsWithoutTheirContent() throws Exception {
        file("a.txt", "a\n");
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision first = store.create("first", WORKER, Map.of("a.txt", "A\n", "new.txt", "N\n"),
                    store.projectWorkspace());
            ApplyRecord undone = store.apply(first.draftId(), null, LEAD, store.projectWorkspace());
            store.revert(undone.applyId(), "undo", WORKER, store.projectWorkspace());
            store.apply(first.draftId(), null, LEAD, store.projectWorkspace());
            DraftRevision second = store.create("second", LEAD, Map.of("b.txt", "B\n"), store.projectWorkspace());
            store.apply(second.draftId(), null, WORKER, store.projectWorkspace());

            Map<String, ApplyRecord> full = new TreeMap<>();
            store.applies().forEach(r -> full.put(r.applyId(), r));
            Map<String, ApplyEntry> entries = new TreeMap<>();
            store.applyEntries(null).forEach(e -> entries.put(e.applyId(), e));
            assertEquals(3, full.size());
            assertEquals(full.keySet(), entries.keySet());
            for (ApplyRecord r : full.values()) {
                ApplyEntry e = entries.get(r.applyId());
                assertEquals(r.commitId(), e.commitId());
                assertEquals(r.draftId(), e.draftId());
                assertEquals(r.draftCommit(), e.draftCommit());
                assertEquals(r.revision(), e.revision());
                assertEquals(r.author(), e.author());
                assertEquals(r.time(), e.time());
                assertEquals(r.status(), e.status());
                assertEquals(r.changes().stream().map(FileChange::path).toList(), e.paths(),
                        "the same paths as the full record, read from the tree");
                assertEquals(r.revertedBy(), e.revertedBy());
                assertEquals(r.revertCommit(), e.revertCommit());
            }
            ApplyEntry reverted = entries.get(undone.applyId());
            assertEquals(DraftStore.STATUS_REVERTED, reverted.status());
            assertEquals("sonnet", reverted.revertedBy().model());
            assertEquals(List.of("a.txt", "new.txt"), reverted.paths(), "a created file is listed too");

            assertEquals(Map.of(first.draftId(), 2, second.draftId(), 1), store.applyCounts());
            assertEquals(2, store.applyEntries(first.draftId()).size());
            assertEquals(List.of(second.draftId()),
                    store.applyEntries(second.draftId()).stream().map(ApplyEntry::draftId).toList());
            assertTrue(store.applyEntries("no-such-draft").isEmpty());
        }
    }

    @Test
    void applyRefusesDriftAndWritesNothing() throws Exception {
        file("a.txt", "a\n");
        file("b.txt", "b\n");
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision draft = store.create("t", WORKER, Map.of("a.txt", "A\n", "b.txt", "B\n"),
                    store.projectWorkspace());
            file("b.txt", "someone else\n");
            DraftException drift = assertThrows(DraftException.class,
                    () -> store.apply(draft.draftId(), null, LEAD, store.projectWorkspace()));
            assertTrue(drift.getMessage().contains("b.txt"));
            assertTrue(drift.getMessage().contains("rebase"));
            assertEquals("a\n", read("a.txt"), "all or nothing: the clean file is not written either");
            assertTrue(store.applies().isEmpty());
        }
    }

    @Test
    void failedWriteRollsBackEveryWrittenFile() throws Exception {
        file("a.txt", "a\n");
        file("b.txt", "b\n");
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision draft = store.create("t", WORKER, Map.of("a.txt", "A\n", "b.txt", "B\n"),
                    store.projectWorkspace());
            Workspace project = store.projectWorkspace();
            Workspace failing = new Workspace() {
                @Override public Optional<String> read(String path) throws IOException { return project.read(path); }
                @Override public void write(String path, String content) throws IOException {
                    if (path.equals("b.txt") && content.equals("B\n")) throw new IOException("disk full");
                    project.write(path, content);
                }
                @Override public void delete(String path) throws IOException { project.delete(path); }
            };
            DraftException failure = assertThrows(DraftException.class,
                    () -> store.apply(draft.draftId(), null, LEAD, failing));
            assertTrue(failure.getMessage().contains("disk full"));
            assertEquals("a\n", read("a.txt"));
            assertTrue(store.applies().isEmpty(), "no apply is recorded for a rolled-back write");
        }
    }

    @Test
    void revertRefusesFilesEditedAfterTheApply() throws Exception {
        file("a.txt", "a\n");
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision draft = store.create("t", WORKER, Map.of("a.txt", "A\n"), store.projectWorkspace());
            ApplyRecord applied = store.apply(draft.draftId(), null, LEAD, store.projectWorkspace());
            file("a.txt", "A plus later work\n");
            assertThrows(DraftException.class,
                    () -> store.revert(applied.applyId(), null, LEAD, store.projectWorkspace()));
            assertEquals("A plus later work\n", read("a.txt"));
        }
    }

    @Test
    void rebaseMergesCleanlyOrReportsConflictsWithoutCommitting() throws Exception {
        file("a.txt", "1\n2\n3\n4\n5\n");
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision draft = store.create("t", WORKER, Map.of("a.txt", "1\nTWO\n3\n4\n5\n"),
                    store.projectWorkspace());
            file("a.txt", "1\n2\n3\n4\nFIVE\n");

            RebaseResult clean = store.rebase(draft.draftId(), null, LEAD, store.projectWorkspace());
            assertFalse(clean.hasConflicts());
            DraftRevision rebased = clean.revision();
            assertEquals(2, rebased.revision());
            assertEquals("1\nTWO\n3\n4\nFIVE\n", rebased.file("a.txt").orElseThrow().work());
            assertEquals("1\n2\n3\n4\nFIVE\n", rebased.file("a.txt").orElseThrow().base());
            store.apply(draft.draftId(), null, LEAD, store.projectWorkspace());
            assertEquals("1\nTWO\n3\n4\nFIVE\n", read("a.txt"));

            DraftRevision second = store.create("t2", WORKER, Map.of("a.txt", "1\nTWO\n3\nfour\nFIVE\n"),
                    store.projectWorkspace());
            file("a.txt", "1\nTWO\n3\nIV\nFIVE\n");
            RebaseResult conflicted = store.rebase(second.draftId(), null, LEAD, store.projectWorkspace());
            assertTrue(conflicted.hasConflicts());
            assertTrue(conflicted.conflicts().get("a.txt").contains("<<<<<<<"));
            assertEquals(1, store.head(second.draftId()).revision(), "a conflicted rebase commits nothing");
        }
    }

    @Test
    void discardedDraftsNoLongerApplyAndPathsStayInsideTheProject() throws Exception {
        file("a.txt", "a\n");
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision draft = store.create("t", WORKER, Map.of("a.txt", "A\n"), store.projectWorkspace());
            store.discard(draft.draftId(), "superseded", LEAD);
            assertThrows(DraftException.class, () -> store.apply(draft.draftId(), null, LEAD, store.projectWorkspace()));
            assertEquals(Set.of(DraftStore.STATUS_DISCARDED),
                    Set.of(store.list().get(0).status()));

            assertThrows(DraftException.class, () -> store.relativize(project.resolve("../outside.txt")));
            assertThrows(DraftException.class, () -> store.relativize(project.resolve(".git/config")));
            assertThrows(DraftException.class, () -> store.relativize(project.resolve(DraftStore.REPO_DIR + "/HEAD")));
            assertEquals("src/x.java", store.relativize(project.resolve("src/x.java")));
        }
    }

    @Test
    void feedRecordsRevisionsAndAppliesWithTheirModel() throws Exception {
        file("a.txt", "a\n");
        Path index = project.resolve("index");
        DraftDiffIndexFeed feed = new DraftDiffIndexFeed(project, List.of(index));
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision r1 = store.create("t", WORKER, Map.of("a.txt", "A\n"), store.projectWorkspace());
            DraftRevision r2 = store.revise(r1.draftId(), null, null, WORKER, Map.of("a.txt", "AA\n"), List.of(),
                    store.projectWorkspace());
            assertEquals(1, feed.recordRevision(r1, null));
            assertEquals(1, feed.recordRevision(r2, r1));
            ApplyRecord applied = store.apply(r1.draftId(), null, LEAD, store.projectWorkspace());
            assertEquals(1, feed.recordApply(applied, false));
            ApplyRecord reverted = store.revert(applied.applyId(), null, LEAD, store.projectWorkspace());
            assertEquals(1, feed.recordApply(reverted, true));
            assertEquals(0, feed.recordRevision(r1, null), "recording twice is a no-op");
        }
        DiffIndexService service = new DiffIndexService(index);
        service.init();
        List<DiffIndexEntry> entries = service.search(null, null, null, null, DraftDiffIndexFeed.SOURCE,
                null, null, 50, "timestamp", "asc");
        assertEquals(4, entries.size());
        DiffIndexEntry revisionTwo = entries.stream()
                .filter(e -> "AA\n".equals(e.getNewString()) && DraftDiffIndexFeed.TYPE_REVISION.equals(e.getDiffType()))
                .findFirst().orElseThrow();
        assertEquals("A\n", revisionTwo.getOldString(), "a revision entry is the change against the previous revision");
        assertEquals("sonnet", revisionTwo.getModel());
        DiffIndexEntry apply = entries.stream()
                .filter(e -> DraftDiffIndexFeed.TYPE_APPLY.equals(e.getDiffType())).findFirst().orElseThrow();
        assertEquals("opus", apply.getModel());
        assertEquals("a\n", apply.getOldString());
        assertEquals("AA\n", apply.getNewString());
        assertNotNull(apply.getDraftId());
        assertEquals(project.resolve("a.txt").toString(), apply.getFilePath());
        assertTrue(entries.stream().anyMatch(e -> DraftDiffIndexFeed.TYPE_REVERT.equals(e.getDiffType())
                && "a\n".equals(e.getNewString())));
    }

    @Test
    void supersededDraftsCarryTheirReplacementAndNoLongerApply() throws Exception {
        file("Test.java", "import old.Helper;\nclass Test {}\n");
        try (DraftStore store = DraftStore.open(project)) {
            // Two drafts on one file, both based on HEAD: an earlier fix and a shared-helper rewrite.
            DraftRevision earlierFix = store.create("earlier fix", WORKER,
                    Map.of("Test.java", "import old.Helper;\nclass Test { int fix; }\n"), store.projectWorkspace());
            DraftRevision rewrite = store.create("shared-helper rewrite", LEAD,
                    Map.of("Test.java", "import shared.Helper;\nclass Test {}\n"), store.projectWorkspace());

            // A draft cannot be stacked on an unapplied draft, so r2 of the rewrite folds the fix in
            // straight from HEAD and the earlier fix is superseded by it.
            DraftRevision rewriteR2 = store.revise(rewrite.draftId(), null, "folds in the earlier fix", LEAD,
                    Map.of("Test.java", "import shared.Helper;\nclass Test { int fix; }\n"), List.of(),
                    store.projectWorkspace());
            DraftRevision closed = store.supersede(earlierFix.draftId(), rewrite.draftId(),
                    "carried by r" + rewriteR2.revision() + " of " + rewrite.draftId(), WORKER);

            assertEquals(DraftStore.STATUS_SUPERSEDED, closed.status());
            assertEquals(rewrite.draftId(), closed.supersededBy());
            assertEquals(2, closed.revision(), "superseding is a revision on the superseded draft");
            assertEquals("import old.Helper;\nclass Test { int fix; }\n", closed.file("Test.java").orElseThrow().work(),
                    "the superseded content is kept for the history");
            assertEquals("import old.Helper;\nclass Test {}\n", read("Test.java"), "superseding writes nothing");

            assertEquals(DraftStore.STATUS_SUPERSEDED, store.status(earlierFix.draftId()));
            assertEquals(DraftStore.STATUS_OPEN, store.status(rewrite.draftId()), "the replacement stays open");
            assertTrue(store.list().stream().filter(d -> d.draftId().equals(earlierFix.draftId()))
                    .allMatch(d -> rewrite.draftId().equals(d.supersededBy())));

            DraftException apply = assertThrows(DraftException.class,
                    () -> store.apply(earlierFix.draftId(), null, LEAD, store.projectWorkspace()));
            assertTrue(apply.getMessage().contains("superseded by " + rewrite.draftId()), apply.getMessage());
            assertThrows(DraftException.class, () -> store.revise(earlierFix.draftId(), null, null, LEAD,
                    Map.of("Test.java", "x\n"), List.of(), store.projectWorkspace()));
            assertThrows(DraftException.class, () -> store.rebase(earlierFix.draftId(), null, LEAD,
                    store.projectWorkspace()));
            assertThrows(DraftException.class, () -> store.discard(earlierFix.draftId(), null, LEAD));
            assertTrue(store.applies().isEmpty());

            // Only the replacement is applied, and it carries the earlier fix.
            store.apply(rewrite.draftId(), null, LEAD, store.projectWorkspace());
            assertEquals("import shared.Helper;\nclass Test { int fix; }\n", read("Test.java"));
        }
    }

    @Test
    void supersedeRefusesSelfUnknownDiscardedAndChainedReplacements() throws Exception {
        file("a.txt", "a\n");
        try (DraftStore store = DraftStore.open(project)) {
            DraftRevision one = store.create("one", WORKER, Map.of("a.txt", "A\n"), store.projectWorkspace());
            DraftRevision two = store.create("two", WORKER, Map.of("a.txt", "B\n"), store.projectWorkspace());
            DraftRevision gone = store.create("gone", WORKER, Map.of("a.txt", "C\n"), store.projectWorkspace());
            store.discard(gone.draftId(), null, WORKER);

            DraftException self = assertThrows(DraftException.class,
                    () -> store.supersede(one.draftId(), one.draftId(), null, LEAD));
            assertTrue(self.getMessage().contains("cannot supersede itself"), self.getMessage());

            DraftException unknown = assertThrows(DraftException.class,
                    () -> store.supersede(one.draftId(), "no-such-draft", null, LEAD));
            assertTrue(unknown.getMessage().contains("No draft"), unknown.getMessage());

            DraftException discarded = assertThrows(DraftException.class,
                    () -> store.supersede(one.draftId(), gone.draftId(), null, LEAD));
            assertTrue(discarded.getMessage().contains("was discarded"), discarded.getMessage());

            // A supersede chain must end at a draft that can still be applied: 1 -> 2 is fine, 2 -> 1 is not.
            store.supersede(one.draftId(), two.draftId(), null, LEAD);
            assertEquals(2, store.head(one.draftId()).revision(), "one is closed at r2");
            DraftException chain = assertThrows(DraftException.class,
                    () -> store.supersede(two.draftId(), one.draftId(), null, LEAD));
            assertTrue(chain.getMessage().contains("itself superseded by " + two.draftId()), chain.getMessage());
            assertEquals(DraftStore.STATUS_OPEN, store.status(two.draftId()), "the refused chain commits nothing");

            DraftException twice = assertThrows(DraftException.class,
                    () -> store.supersede(one.draftId(), two.draftId(), null, LEAD));
            assertTrue(twice.getMessage().contains("was superseded by " + two.draftId()), twice.getMessage());
            assertEquals(2, store.head(one.draftId()).revision(), "a second supersede is refused, not stacked");
        }
    }

    /**
     * Regression for the 30-minute {@code draft action=list} hang: the listing used to inflate every
     * base and work blob of every draft, and every before/after blob of every apply. A store shaped
     * like the real one (about a hundred drafts of a dozen large files each) must list in well under a
     * second because it reads commit metadata and tree paths only.
     */
    @Test
    void listingAHundredLargeDraftsDoesNotInflateBlobs() throws Exception {
        String big = "x".repeat(40_000);
        try (DraftStore store = DraftStore.open(project)) {
            for (int i = 0; i < 60; i++) {
                Map<String, String> files = new TreeMap<>();
                for (int f = 0; f < 12; f++) files.put("pkg/File" + f + ".java", "// draft " + i + "\n" + big);
                DraftRevision draft = store.create("draft " + i, WORKER, files, store.projectWorkspace());
                if (i % 3 == 0) store.apply(draft.draftId(), null, LEAD, store.projectWorkspace());
            }
            for (int i = 0; i < 6; i++) file("live" + i + ".txt", "live\n");
            for (int i = 60; i < 108; i++) {
                store.create("draft " + i, WORKER, Map.of("live" + (i % 6) + ".txt", "changed " + i + "\n"),
                        store.projectWorkspace());
            }

            long started = System.nanoTime();
            List<DraftStore.DraftSummary> all = store.list();
            long listMillis = (System.nanoTime() - started) / 1_000_000;
            started = System.nanoTime();
            store.status(all.get(all.size() - 1).draftId());
            long statusMillis = (System.nanoTime() - started) / 1_000_000;

            assertEquals(108, all.size(), "every draft is listed");
            assertEquals(20, all.stream().filter(d -> DraftStore.STATUS_APPLIED.equals(d.status())).count(),
                    "applies are still attributed without reading their blobs");
            assertTrue(all.stream().allMatch(d -> !d.paths().isEmpty()), "paths come from the tree, not the blobs");
            String appliedId = all.stream().filter(d -> DraftStore.STATUS_APPLIED.equals(d.status()))
                    .findFirst().orElseThrow().draftId();
            assertEquals(DraftStore.STATUS_APPLIED, store.status(appliedId),
                    "status() reflects the latest apply without reading its blobs");
            assertTrue(listMillis < 2_000, "list() took " + listMillis + " ms; it must not inflate blobs");
            assertTrue(statusMillis < 2_000, "status() took " + statusMillis + " ms; it must not inflate blobs");

            started = System.nanoTime();
            List<ApplyEntry> applyEntries = store.applyEntries(null);
            Map<String, Integer> applyCounts = store.applyCounts();
            long appliesMillis = (System.nanoTime() - started) / 1_000_000;
            assertEquals(20, applyEntries.size());
            assertTrue(applyEntries.stream().allMatch(e -> e.paths().size() == 12), "each apply wrote 12 files");
            assertEquals(20, applyCounts.values().stream().mapToInt(Integer::intValue).sum());
            assertTrue(appliesMillis < 2_000, "applyEntries()+applyCounts() took " + appliesMillis
                    + " ms; they must not inflate before/after blobs");
        }
    }
}
