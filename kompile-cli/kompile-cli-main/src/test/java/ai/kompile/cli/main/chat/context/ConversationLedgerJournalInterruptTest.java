package ai.kompile.cli.main.chat.context;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.render.CompactionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Turn cancellation leaves the writing thread's interrupt flag set while the chat
 * loop keeps appending (INC-a925609eb468). Every FileChannel operation then fails
 * with a message-less {@link java.nio.channels.ClosedByInterruptException}, and a
 * mid-write interrupt used to poison the journal until process restart.
 */
@TemporaryUserHome
class ConversationLedgerJournalInterruptTest {

    private static ConversationLedger.Event event(long sequence) {
        return new ConversationLedger.Event(sequence, CompactionService.EntryType.USER,
                "user", "request " + sequence, null, null, Instant.now(), List.of());
    }

    private static ConversationLedgerJournal journal(String id) {
        return new ConversationLedgerJournal(JsonUtils.standardMapper(),
                Path.of(System.getProperty("user.home"), ".kompile", "conversations"), id);
    }

    @Test
    void anInterruptedThreadFailsWithADescribedErrorAndNeverPoisonsTheJournal() throws Exception {
        ConversationLedgerJournal journal = journal("interrupt-" + UUID.randomUUID());
        journal.open();

        Thread.currentThread().interrupt();
        IOException refused = assertThrows(IOException.class,
                () -> journal.append(0, 1, "event", event(1)));
        assertNotNull(refused.getMessage(), "the surfaced failure must explain itself");
        assertTrue(refused.getMessage().contains("interrupted"), refused.getMessage());

        Thread.interrupted();
        assertDoesNotThrow(() -> journal.append(0, 1, "event", event(1)),
                "the same-version retry must succeed once the flag is cleared");
        assertDoesNotThrow(() -> journal.append(1, 2, "event", event(2)),
                "no poisoning: later versions still commit");
    }

    @Test
    void anInterruptLandingMidWriteRollsBackOnAFreshChannelWithoutPoisoning() throws Exception {
        AtomicBoolean interruptOnce = new AtomicBoolean(true);
        ConversationLedgerJournal journal = new ConversationLedgerJournal(
                JsonUtils.standardMapper(),
                Path.of(System.getProperty("user.home"), ".kompile", "conversations"),
                "mid-write-" + UUID.randomUUID(), () -> {
                    if (interruptOnce.compareAndSet(true, false))
                        Thread.currentThread().interrupt();
                });
        journal.open();

        IOException failed = assertThrows(IOException.class,
                () -> journal.append(0, 1, "event", event(1)));
        assertNotNull(failed.getMessage(), "a message-less ClosedByInterruptException must be wrapped");

        Thread.interrupted();
        assertTrue(journal.isCurrent(0), "the rolled-back journal stays writable, not poisoned");
        assertDoesNotThrow(() -> journal.append(0, 1, "event", event(1)));
        assertDoesNotThrow(() -> journal.append(1, 2, "event", event(2)));
    }

    @Test
    void theLedgerSurfacesTheUnderlyingPersistFailure() {
        ConversationLedger ledger = new ConversationLedger(JsonUtils.standardMapper());
        ledger.configureSession("ledger-interrupt-" + UUID.randomUUID());

        Thread.currentThread().interrupt();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> ledger.append(CompactionService.ConversationEntry.user("hello")));
        assertTrue(failure.getMessage().contains("durably append"), failure.getMessage());
        assertNotNull(failure.getCause(), "the surfaced error must chain the underlying cause");
        assertTrue(String.valueOf(failure.getCause().getMessage()).contains("interrupted"),
                String.valueOf(failure.getCause().getMessage()));

        Thread.interrupted();
        assertDoesNotThrow(() -> ledger.append(CompactionService.ConversationEntry.user("hello")),
                "the retry after the flag clears must persist and clear the failure");
        assertTrue(ledger.snapshot().activeEntries().stream()
                .anyMatch(entry -> "hello".equals(entry.content)));
    }
}
