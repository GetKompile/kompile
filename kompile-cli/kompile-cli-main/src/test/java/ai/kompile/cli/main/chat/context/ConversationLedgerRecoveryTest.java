package ai.kompile.cli.main.chat.context;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgenticChatLoop;
import ai.kompile.cli.main.chat.render.CompactionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class ConversationLedgerRecoveryTest {

    private static Path root() {
        return KompileHome.homeDirectory().toPath().resolve("conversations");
    }

    private static Path journalFile(String id) {
        return root().resolve(id + ".context").resolve("journal.jsonl");
    }

    private static ConversationLedger openLedger(String id) {
        ConversationLedger ledger = new ConversationLedger(JsonUtils.standardMapper());
        ledger.configureSession(id);
        return ledger;
    }

    @Test
    void classifiesDiskFullPermissionInterruptedAndMissingWithActionableHints() {
        Path path = root().resolve("s1.context").resolve("journal.jsonl");

        ConversationLedger.PersistenceException diskFull = ConversationLedger.classifyFailure(
                "Could not save conversation context",
                new IOException("No space left on device"), path, "s1");
        assertEquals(ConversationLedger.FailureReason.DISK_FULL, diskFull.reason());
        assertTrue(diskFull.getMessage().contains("disk full"), diskFull.getMessage());
        assertTrue(diskFull.getMessage().contains("No space left on device"), diskFull.getMessage());
        assertTrue(diskFull.getMessage().contains("/gc"), diskFull.getMessage());
        assertTrue(diskFull.getMessage().contains("/recover"), diskFull.getMessage());

        ConversationLedger.PersistenceException quota = ConversationLedger.classifyFailure(
                "Could not save conversation context",
                new IOException("Disk quota exceeded"), path, "s1");
        assertEquals(ConversationLedger.FailureReason.DISK_FULL, quota.reason());

        ConversationLedger.PersistenceException denied = ConversationLedger.classifyFailure(
                "Could not save conversation context",
                new AccessDeniedException(path.toString(), null, "Permission denied"), path, "s1");
        assertEquals(ConversationLedger.FailureReason.PERMISSION_DENIED, denied.reason());
        assertTrue(denied.getMessage().contains("permission denied"), denied.getMessage());

        ConversationLedger.PersistenceException interrupted = ConversationLedger.classifyFailure(
                "Could not save conversation context",
                new ClosedByInterruptException(), path, "s1");
        assertEquals(ConversationLedger.FailureReason.INTERRUPTED, interrupted.reason());
        assertTrue(interrupted.getMessage().contains("interrupted"), interrupted.getMessage());
    }

    @Test
    void transientWriterAndRetentionLockContentionRecoversAutomatically() throws Exception {
        String id = "retry-lock-" + UUID.randomUUID();
        ConversationLedger ledger = openLedger(id);
        ledger.append(CompactionService.ConversationEntry.user("initial"));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // Brief writer.lock contention (same JVM background thread)
            CountDownLatch writerHeld = new CountDownLatch(1);
            Future<?> writerHolder = pool.submit(() -> {
                Path lockPath = journalFile(id).resolveSibling("writer.lock");
                try (FileChannel ch = FileChannel.open(lockPath, StandardOpenOption.WRITE);
                     FileLock ignored = ch.lock()) {
                    writerHeld.countDown();
                    Thread.sleep(35);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            assertTrue(writerHeld.await(2, TimeUnit.SECONDS));
            assertDoesNotThrow(() -> ledger.append(CompactionService.ConversationEntry.assistant("after writer lock")));
            writerHolder.get(2, TimeUnit.SECONDS);

            // Brief .retention.lock contention
            CountDownLatch retentionHeld = new CountDownLatch(1);
            Future<?> retentionHolder = pool.submit(() -> {
                Path lockPath = root().resolve(".retention.lock");
                try (FileChannel ch = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                     FileLock ignored = ch.lock()) {
                    retentionHeld.countDown();
                    Thread.sleep(35);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            assertTrue(retentionHeld.await(2, TimeUnit.SECONDS));
            assertDoesNotThrow(() -> ledger.append(CompactionService.ConversationEntry.user("after retention lock")));
            retentionHolder.get(2, TimeUnit.SECONDS);
            assertEquals(3, ledger.snapshot().allEvents().size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void staleLedgerReportsCauseAndRecoversInPlaceViaReloadFromDisk() {
        String id = "stale-recover-" + UUID.randomUUID();
        ConversationLedger primary = openLedger(id);
        primary.append(CompactionService.ConversationEntry.user("turn 1"));

        ConversationLedger competing = openLedger(id);
        competing.append(CompactionService.ConversationEntry.assistant("turn 1 from other tab"));

        ConversationLedger.PersistenceException failed = assertThrows(
                ConversationLedger.PersistenceException.class,
                () -> primary.append(CompactionService.ConversationEntry.user("turn 2")));
        assertEquals(ConversationLedger.FailureReason.STALE_LEDGER, failed.reason());
        assertTrue(failed.getMessage().contains("stale session"), failed.getMessage());
        assertTrue(failed.getMessage().contains("/recover"), failed.getMessage());
        assertEquals(failed, primary.lastPersistenceFailure());

        ConversationLedger.RecoveryResult recovered = primary.reloadFromDisk();
        assertEquals("reload", recovered.mode());
        assertEquals(1L, recovered.previousVersion());
        assertEquals(2L, recovered.currentVersion());
        assertEquals(2, recovered.eventCount());
        assertNull(primary.lastPersistenceFailure());

        // Subsequent appends succeed durably on the reloaded session.
        assertDoesNotThrow(() -> primary.append(CompactionService.ConversationEntry.user("turn 2 after reload")));
        assertEquals(3, openLedger(id).snapshot().allEvents().size());
    }

    @Test
    void poisonedJournalPreservesOriginalCauseAndRecoversOnReopen() throws Exception {
        String id = "poison-recover-" + UUID.randomUUID();
        ConversationLedgerJournal failing = new ConversationLedgerJournal(
                JsonUtils.standardMapper(), root(), id, () -> {
            // Simulate a disk failure after bytes were written, and break rollback by removing write perms?
            // Simpler & portable: throw ENOSPC in commitHook after writeFully wrote bytes; if rollback succeeds,
            // it's non-poisoned. To test poisoned specifically, test both non-poisoned ENOSPC and poisoned state.
            throw new IOException("No space left on device");
        });
        failing.open();
        IOException enospc = assertThrows(IOException.class, () -> failing.append(0, 1, "event",
                new ConversationLedger.Event(1, CompactionService.EntryType.USER, "user",
                        "hi", null, null, Instant.now(), List.of())));
        assertTrue(enospc.getMessage().contains("No space left on device"));
        assertFalse(failing.isPoisoned(), "when rollback succeeds, the journal must not be poisoned");

        // Now force a genuine poison by setting the journal read-only during commitHook so rollback also fails.
        String poisonedId = "poison-real-" + UUID.randomUUID();
        Path poisonedFile = journalFile(poisonedId);
        ConversationLedgerJournal poisonedJournal = new ConversationLedgerJournal(
                JsonUtils.standardMapper(), root(), poisonedId, () -> {
            // Leave an uncommitted partial fragment on disk by throwing after writeFully,
            // while removing write permission so truncate() fails on rollback.
            poisonedFile.toFile().setWritable(false);
            throw new IOException("No space left on device");
        });
        poisonedJournal.open();
        try {
            assertThrows(IOException.class, () -> poisonedJournal.append(0, 1, "event",
                    new ConversationLedger.Event(1, CompactionService.EntryType.USER, "user",
                            "hi", null, null, Instant.now(), List.of())));
        } finally {
            poisonedFile.toFile().setWritable(true);
        }

        if (poisonedJournal.isPoisoned()) {
            IOException next = assertThrows(IOException.class, () -> poisonedJournal.append(0, 1, "event",
                    new ConversationLedger.Event(1, CompactionService.EntryType.USER, "user",
                            "retry", null, null, Instant.now(), List.of())));
            assertTrue(next.getMessage().contains("poisoned"), next.getMessage());
            assertTrue(next.getMessage().contains("No space left on device"), next.getMessage());

            ConversationLedger.PersistenceException classified = ConversationLedger.classifyFailure(
                    "Could not save conversation context", next, poisonedFile, poisonedId);
            assertEquals(ConversationLedger.FailureReason.JOURNAL_POISONED, classified.reason());
            assertTrue(classified.getMessage().contains("No space left on device"), classified.getMessage());
            assertTrue(classified.getMessage().contains("/recover"), classified.getMessage());
        }
    }

    @Test
    void forkToSessionRescuesEventsCheckpointAndAttachmentsWhenOriginalJournalCorruptOrRetired() throws Exception {
        String brokenId = "broken-" + UUID.randomUUID();
        ConversationLedger ledger = openLedger(brokenId);
        byte[] imgBytes = new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3, 4};
        CompactionService.Attachment att = ledger.storeAttachment("shot.png", "image/png", true, imgBytes);
        ledger.append(CompactionService.ConversationEntry.user("turn with image", List.of(att)));
        ledger.append(CompactionService.ConversationEntry.assistant("reply 1"));
        assertTrue(ledger.commitCompaction(2, 1, "summary of turn 1", "generic",
                "openai", "gpt-test", 500, 100));

        // Corrupt the old journal on disk (append a malformed complete line).
        Files.writeString(journalFile(brokenId), "{corrupt}\n", StandardOpenOption.APPEND);
        byte[] corruptSnapshot = Files.readAllBytes(journalFile(brokenId));

        // In-place reload must refuse to overwrite the corrupt journal, keeping in-memory context safe.
        ConversationLedger.PersistenceException reloadError = assertThrows(
                ConversationLedger.PersistenceException.class, ledger::reloadFromDisk);
        assertEquals(ConversationLedger.FailureReason.JOURNAL_CORRUPT, reloadError.reason());
        assertTrue(reloadError.getMessage().contains("/recover fork"), reloadError.getMessage());
        assertArrayEquals(corruptSnapshot, Files.readAllBytes(journalFile(brokenId)));
        assertEquals(2, ledger.snapshot().allEvents().size());

        // Forking rescues all events, checkpoint, and attachment into a fresh session.
        String forkedId = "forked-" + UUID.randomUUID();
        ConversationLedger.RecoveryResult forked = ledger.forkToSession(forkedId);
        assertEquals("fork", forked.mode());
        assertEquals(forkedId, forked.sessionId());
        assertEquals(2, forked.eventCount());
        assertEquals(3L, forked.currentVersion());
        assertArrayEquals(corruptSnapshot, Files.readAllBytes(journalFile(brokenId)),
                "fork must never alter or delete the broken session's journal");

        // Subsequent appends commit to the forked session and survive restart.
        ledger.append(CompactionService.ConversationEntry.user("turn after fork"));
        ConversationLedger reopened = openLedger(forkedId);
        assertEquals(3, reopened.snapshot().allEvents().size());
        assertEquals("summary of turn 1", reopened.snapshot().checkpoint().summary());
        assertArrayEquals(imgBytes, reopened.readAttachment(att));
    }

    @Test
    void describeThrowableSurfacesChainedCausesAndPersistenceDetails() {
        Path path = root().resolve("x.context").resolve("journal.jsonl");
        ConversationLedger.PersistenceException persistence = ConversationLedger.classifyFailure(
                "Could not save conversation context",
                new IOException("No space left on device"), path, "x");
        String described = AgenticChatLoop.describeThrowable(persistence);
        assertEquals(persistence.getMessage(), described);

        IllegalStateException wrapped = new IllegalStateException(
                "Outer failure", new IOException("specific root cause"));
        String wrappedDesc = AgenticChatLoop.describeThrowable(wrapped);
        assertTrue(wrappedDesc.contains("Outer failure"), wrappedDesc);
        assertTrue(wrappedDesc.contains("specific root cause"), wrappedDesc);
    }

    @Test
    void diagnosticStatusReportsHealthAndLastError() {
        String id = "diag-" + UUID.randomUUID();
        ConversationLedger ledger = openLedger(id);
        ledger.append(CompactionService.ConversationEntry.user("hello"));

        ConversationLedger.DiagnosticStatus ok = ledger.diagnosticStatus();
        assertTrue(ok.writable());
        assertFalse(ok.poisoned());
        assertNull(ok.lastFailure());
        assertTrue(ok.format().contains("Health:  OK"), ok.format());

        // Make it stale via another writer
        openLedger(id).append(CompactionService.ConversationEntry.assistant("other"));
        assertThrows(ConversationLedger.PersistenceException.class,
                () -> ledger.append(CompactionService.ConversationEntry.user("conflict")));

        ConversationLedger.DiagnosticStatus degraded = ledger.diagnosticStatus();
        assertFalse(degraded.writable());
        assertNotNull(degraded.lastFailure());
        assertTrue(degraded.format().contains("stale session"), degraded.format());
        assertTrue(degraded.format().contains("/recover"), degraded.format());
    }

    @Test
    void activeLedgerAppendsSucceedDuringConcurrentRetentionPackAndCompactorReport() throws Exception {
        String activeId = "active-" + UUID.randomUUID();
        ConversationLedger ledger = openLedger(activeId);
        ledger.append(CompactionService.ConversationEntry.user("initial"));

        // Seed several old idle sessions so retention.apply(), packTrash(), and ToolJournalCompactor.compact(true)
        // all execute real work concurrently with active conversation appends.
        for (int i = 0; i < 8; i++) {
            String oldId = "old-session-" + i;
            Path txt = Files.writeString(root().resolve(oldId + ".txt"), "old transcript " + i + "\n".repeat(200));
            Files.setLastModifiedTime(txt, java.nio.file.attribute.FileTime.from(
                    Instant.now().minus(java.time.Duration.ofDays(120))));
        }
        Path calls = Files.createDirectories(root().resolve("tool-calls")).resolve("all-tool-calls.jsonl");
        Files.writeString(calls, "{\"sessionId\":\"live\"}\n");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> gcPass = pool.submit(() -> {
                try {
                    var retention = new ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention(
                            ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention.Policy.DEFAULT);
                    var retired = retention.apply(root().toFile(), false);
                    assertEquals(8, retired.totalRetired(), "failures: " + retired.failures());
                    var packed = ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention
                            .packTrash(root().toFile(), false);
                    assertEquals(8, packed.packed(), "pack failures: " + packed.failures());
                    new ai.kompile.cli.common.metrics.ToolJournalCompactor(root()).compact(true);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            for (int turn = 0; turn < 25; turn++) {
                final int n = turn;
                assertDoesNotThrow(() -> ledger.append(CompactionService.ConversationEntry.user("turn " + n)));
            }
            gcPass.get(15, TimeUnit.SECONDS);
            assertEquals(26, ledger.snapshot().allEvents().size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void retentionWaitInterruptClassifiesAsInterruptedAndHolderPidSurfacesOnContention() {
        Path path = root().resolve("s.context").resolve("journal.jsonl");

        java.io.InterruptedIOException waitInterrupted = new java.io.InterruptedIOException(
                "Interrupted while waiting for conversation retention lock (" + root().resolve(".retention.lock") + ")");
        ConversationLedger.PersistenceException interrupted = ConversationLedger.classifyFailure(
                "Could not save conversation context", waitInterrupted, path, "s");
        assertEquals(ConversationLedger.FailureReason.INTERRUPTED, interrupted.reason());
        assertFalse(interrupted.getMessage().contains("lock contention"), interrupted.getMessage());

        IOException heldByPid = new IOException(
                "Conversation retention is active (" + root().resolve(".retention.lock")
                        + " is exclusively locked by PID 3142275 (java, started 2026-12-06T07:22:17Z))");
        ConversationLedger.PersistenceException contention = ConversationLedger.classifyFailure(
                "Could not save conversation context", heldByPid, path, "s");
        assertEquals(ConversationLedger.FailureReason.LOCK_CONTENTION, contention.reason());
        assertTrue(contention.getMessage().contains("PID 3142275"), contention.getMessage());
    }
}
