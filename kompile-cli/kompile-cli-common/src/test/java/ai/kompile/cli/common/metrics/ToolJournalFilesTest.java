package ai.kompile.cli.common.metrics;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ToolJournalFilesTest {

    @TempDir Path temp;

    @Test
    void parseProcLocksExclusiveHoldersMatchesActiveWriteLocksAndSkipsWaitersAndReads() {
        // Device major=0x00, minor=0x1f -> Linux dev_t = 31 (0x1f), inode = 1178886805
        long dev = 0x1fL;
        long ino = 1178886805L;
        String sample = String.join("\n",
                "1: POSIX  ADVISORY  READ  11111 00:1f:1178886805 0 EOF",
                "2: -> POSIX  ADVISORY  WRITE 22222 00:1f:1178886805 0 EOF",
                "3: POSIX  ADVISORY  WRITE 33333 00:1e:1178886805 0 EOF",
                "4: POSIX  ADVISORY  WRITE 44444 00:1f:9999999999 0 EOF",
                "5: POSIX  ADVISORY  WRITE 3142275 00:1f:1178886805 0 EOF",
                "6: FLOCK  ADVISORY  WRITE 2982943 00:1f:1178886805 0 EOF"
        );

        Set<Long> holders = ToolJournalFiles.parseProcLocksExclusiveHolders(sample, dev, ino);
        assertEquals(Set.of(3142275L, 2982943L), holders);
    }

    @Test
    void describeExclusiveHolderIdentifiesLiveWriteLockOwnerOnLinux() throws Exception {
        if (!Files.isReadable(Path.of("/proc/locks"))) {
            return;
        }
        Path lockFile = temp.resolve(".retention.lock");
        try (FileChannel ch = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = ch.lock()) {
            String desc = ToolJournalFiles.describeExclusiveHolder(lockFile);
            long myPid = ProcessHandle.current().pid();
            assertTrue(desc.contains("PID " + myPid),
                    "expected live holder PID " + myPid + " in diagnostic, got: '" + desc + "'");
        }
    }

    @Test
    void interruptedWaitDuringExclusiveRetentionThrowsInterruptedIOException() throws Exception {
        Path root = Files.createDirectories(temp.resolve("conversations"));
        CountDownLatch exclusiveHeld = new CountDownLatch(1);
        CountDownLatch releaseExclusive = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> holder = pool.submit(() -> {
                ToolJournalFiles.exclusiveRetention(root, 2000L, "busy", () -> {
                    exclusiveHeld.countDown();
                    try {
                        assertTrue(releaseExclusive.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", interrupted);
                    }
                    return null;
                });
                return null;
            });
            assertTrue(exclusiveHeld.await(2, TimeUnit.SECONDS));

            AtomicReference<Throwable> thrown = new AtomicReference<>();
            AtomicBoolean interruptedFlagAfter = new AtomicBoolean(false);
            CountDownLatch waiterStarted = new CountDownLatch(1);
            Thread waiter = new Thread(() -> {
                waiterStarted.countDown();
                try {
                    ToolJournalFiles.sharedRetention(root, true, () -> null);
                } catch (Throwable t) {
                    thrown.set(t);
                    interruptedFlagAfter.set(Thread.currentThread().isInterrupted());
                }
            }, "retention-waiter-test");
            waiter.start();
            assertTrue(waiterStarted.await(2, TimeUnit.SECONDS));
            Thread.sleep(40);
            waiter.interrupt();
            waiter.join(2000);

            assertInstanceOf(InterruptedIOException.class, thrown.get(),
                    "expected InterruptedIOException, got: " + thrown.get());
            assertTrue(interruptedFlagAfter.get(), "interrupt flag must remain set");
            assertFalse(thrown.get().getMessage().toLowerCase().contains("retention is active"),
                    "must not misclassify interrupted wait as retention lock contention: " + thrown.get().getMessage());

            releaseExclusive.countDown();
            holder.get(3, TimeUnit.SECONDS);
        } finally {
            releaseExclusive.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void sharedRetentionReportsSameJvmHolderWhenNoRetryRequested() throws Exception {
        Path root = Files.createDirectories(temp.resolve("conversations-same-jvm"));
        Path lockFile = root.resolve(".retention.lock");
        try (FileChannel ch = FileChannel.open(lockFile,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = ch.lock()) {
            IOException ex = assertThrows(IOException.class,
                    () -> ToolJournalFiles.sharedRetention(root, false, () -> null));
            assertTrue(ex.getMessage().contains("Conversation retention is active"), ex.getMessage());
            assertTrue(ex.getMessage().contains("in this JVM"), ex.getMessage());
        }
    }
}
