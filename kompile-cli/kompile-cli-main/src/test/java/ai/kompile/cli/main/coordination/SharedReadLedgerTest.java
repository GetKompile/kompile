package ai.kompile.cli.main.coordination;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** E9: cross-session read coverage — per (path, content) session counting, advisory only. */
class SharedReadLedgerTest {

    @TempDir
    Path workDir;

    @Test
    void firstReaderSeesNoOthersAndCountsUp() {
        Path file = workDir.resolve("src/Foo.java");
        int first = SharedReadLedger.record(workDir, "session-a", file, "hash-1");
        assertEquals(0, first);
        int second = SharedReadLedger.record(workDir, "session-b", file, "hash-1");
        assertEquals(1, second);
        int third = SharedReadLedger.record(workDir, "session-c", file, "hash-1");
        assertEquals(2, third);
    }

    @Test
    void sameSessionRereadingItsOwnCoverageDoesNotCount() {
        Path file = workDir.resolve("src/Foo.java");
        SharedReadLedger.record(workDir, "session-a", file, "hash-1");
        SharedReadLedger.record(workDir, "session-b", file, "hash-1");
        // The same session reading again reports prior coverage, not growth.
        assertEquals(1, SharedReadLedger.record(workDir, "session-b", file, "hash-1"));
    }

    @Test
    void changedContentIsNewCoverageNotStale() {
        Path file = workDir.resolve("src/Foo.java");
        SharedReadLedger.record(workDir, "session-a", file, "hash-1");
        SharedReadLedger.record(workDir, "session-b", file, "hash-1");
        // The file changed: the new generation starts fresh.
        assertEquals(0, SharedReadLedger.record(workDir, "session-c", file, "hash-2"));
    }

    @Test
    void coverageRoundTripsThroughDisk() {
        Path file = workDir.resolve("src/Bar.java");
        SharedReadLedger.record(workDir, "session-a", file, "hash-1");
        SharedReadLedger.record(workDir, "session-b", file, "hash-1");
        // A new JVM load (the registry is read back from disk) still sees both.
        assertEquals(2, SharedReadLedger.record(workDir, "session-c", file, "hash-1"));
        assertTrue(Files.exists(SharedReadLedger.path(workDir)));
    }

    @Test
    void brokenLedgerDegradesToNoAnnotation() throws Exception {
        Path store = SharedReadLedger.path(workDir);
        Files.createDirectories(store.getParent());
        Files.writeString(store, "not json {{{");
        assertEquals(-1, SharedReadLedger.record(workDir, "session-a", workDir.resolve("x"), "h"));
    }

    @Test
    void annotationNamesTheCountAndTheAdvice() {
        String annotation = SharedReadLedger.annotation(4, Path.of("repo/ADRs/0184.md"));
        assertTrue(annotation.contains("[shared-read]"));
        assertTrue(annotation.contains("4"));
        assertTrue(annotation.contains("0184.md"));
        assertTrue(annotation.contains("digest"));
        assertTrue(SharedReadLedger.worthAnnotation(1));
        assertFalse(SharedReadLedger.worthAnnotation(0));
        assertFalse(SharedReadLedger.worthAnnotation(-1));
    }

    @Test
    void filesOutsideTheWorkDirAreNotTracked() {
        Path outside = Path.of("/etc/hostname");
        assertEquals(-1, SharedReadLedger.record(workDir, "session-a", outside, "hash-1"));
    }

    @Test
    void generationBoundPrunesOldestContent() {
        Path file = workDir.resolve("src/Evolving.java");
        for (int generation = 0; generation < SharedReadLedger.MAX_GENERATIONS_PER_FILE + 2; generation++) {
            SharedReadLedger.record(workDir, "session-g" + generation, file, "hash-" + generation);
        }
        // The oldest generation was pruned: re-reading that content looks brand-new.
        assertEquals(0, SharedReadLedger.record(workDir, "session-final", file, "hash-0"));
        // The newest generation survived pruning and is still countable for new sessions.
        assertEquals(1, SharedReadLedger.record(workDir, "session-again", file,
                "hash-" + (SharedReadLedger.MAX_GENERATIONS_PER_FILE + 1)));
    }
}
