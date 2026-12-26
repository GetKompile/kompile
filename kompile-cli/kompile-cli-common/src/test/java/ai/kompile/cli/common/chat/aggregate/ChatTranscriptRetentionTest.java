package ai.kompile.cli.common.chat.aggregate;

import ai.kompile.cli.common.util.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.jupiter.api.Assertions.*;

class ChatTranscriptRetentionTest {
    @TempDir Path home;

    private Path root() throws Exception {
        return Files.createDirectories(home.resolve("conversations"));
    }

    private void old(Path path) throws Exception {
        try (var files = Files.walk(path)) {
            for (Path file : files.toList()) Files.setAttribute(file, "basic:lastModifiedTime",
                    FileTime.from(Instant.now().minus(Duration.ofDays(100))), NOFOLLOW_LINKS);
        }
    }

    private Path session(String id) throws Exception {
        Path root = root();
        Files.writeString(root.resolve(id + ".txt"), "user\nassistant\n");
        Files.writeString(root.resolve(id + ".context.json"), "{\"events\":[]}");
        Path payload = Files.createDirectories(root.resolve(id).resolve("tool-results"));
        Files.writeString(payload.resolve("0001-read.txt"), "full result\n");
        old(root);
        return root;
    }

    private ChatTranscriptRetention retention() {
        return new ChatTranscriptRetention(ChatTranscriptRetention.Policy.DEFAULT);
    }

    @Test void dryRunCountsAllOwnedBytesWithoutWritingOrRemovingAnything() throws Exception {
        Path root = session("session-a");
        long expected = Files.size(root.resolve("session-a.txt"))
                + Files.size(root.resolve("session-a.context.json"))
                + Files.size(root.resolve("session-a/tool-results/0001-read.txt"));
        var result = retention().apply(root.toFile(), true);
        assertEquals(1, result.totalRetired());
        assertEquals(expected, result.archivedBytes());
        assertEquals(expected, result.hotBytesBefore());
        assertEquals(0, result.reclaimedBytes());
        assertTrue(Files.exists(root.resolve("session-a.txt")));
        assertFalse(Files.exists(root.resolve(".trash")));
        assertFalse(Files.exists(root.resolve(".retention.lock")));
        assertFalse(Files.exists(home.resolve("logs")));
    }

    @Test void archiveAndRestoreAllSidecarsWithoutFollowingNativeLinks() throws Exception {
        Path root = session("session-a");
        Path external = Files.writeString(home.resolve("provider-original.jsonl"), "provider secret");
        Path nativeDir = Files.createDirectories(root.resolve("session-a/claude-code"));
        Files.createSymbolicLink(nativeDir.resolve("native.jsonl"), external);
        Files.writeString(nativeDir.resolve("native.path"), external.toString());
        Files.createDirectories(root.resolve("tool-calls/details/session-a/invocation"));
        Files.writeString(root.resolve("tool-calls/session-a.jsonl"), "{\"sessionId\":\"session-a\"}\n");
        Files.writeString(root.resolve("tool-calls/details/session-a/invocation/output.txt"), "exact");
        Files.writeString(root.resolve("tool-calls/all-tool-calls.jsonl"), "shared retained\n");
        Files.createDirectories(root.resolve("kompile__session-a.activity"));
        Files.writeString(root.resolve("kompile__session-a.activity/activity-events.jsonl"), "activity");
        old(root);
        var result = retention().apply(root.toFile());
        assertEquals(1, result.totalRetired());
        assertFalse(Files.exists(root.resolve("session-a.txt")));
        assertFalse(Files.exists(root.resolve("session-a.context.json")));
        assertFalse(Files.exists(root.resolve("tool-calls/session-a.jsonl")));
        assertTrue(Files.exists(root.resolve("tool-calls/all-tool-calls.jsonl")));
        assertEquals("provider secret", Files.readString(external));
        assertTrue(Files.exists(root.resolve(".retired/session-a")));
        ChatTranscriptRetention.restore(root.toFile(), "session-a");
        assertTrue(Files.exists(root.resolve("session-a.context.json")));
        assertEquals("exact", Files.readString(root.resolve("tool-calls/details/session-a/invocation/output.txt")));
        assertTrue(Files.isSymbolicLink(root.resolve("session-a/claude-code/native.jsonl")));
        assertFalse(Files.exists(root.resolve(".retired/session-a")));
    }

    @Test void listingIsMovedBeforePayloadsToAvoidAdvertisingPartialCrashState() throws Exception {
        Path root = session("crash-safe");
        retention().apply(root.toFile());
        Path archive = root.resolve(Files.readString(root.resolve(".retired/crash-safe")));
        var manifest = JsonUtils.standardMapper().readTree(archive.resolve("manifest.json").toFile());
        assertEquals("crash-safe.txt", manifest.path("paths").get(0).asText());
        assertFalse(Files.exists(root.resolve("crash-safe.txt")));
    }

    @Test void pinAndLiveRegistryPidProtectSessions() throws Exception {
        Path root = session("pinned");
        session("live");
        ChatTranscriptRetention.setPinned(root.toFile(), "pinned", true);
        Files.createDirectories(home.resolve("sessions"));
        JsonUtils.standardMapper().writeValue(home.resolve("sessions/registry.json").toFile(),
                Map.of("sessions", List.of(Map.of("kompileSessionId", "live", "pid", ProcessHandle.current().pid()))));
        var result = retention().apply(root.toFile());
        assertEquals(0, result.totalRetired());
        assertEquals(2, result.protectedSessions());
        assertTrue(Files.exists(root.resolve("live.txt")));
        assertTrue(Files.exists(root.resolve("pinned.txt")));
    }

    @Test void existingWriterLockProtectsEvenWithoutRegistry() throws Exception {
        String id = "123e4567-e89b-12d3-a456-426614174000";
        Path root = session(id);
        Path directory = Files.createDirectories(home.resolve("logs/transcripts").resolve(id));
        try (FileChannel channel = FileChannel.open(directory.resolve("writer.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = channel.lock()) {
            var result = retention().apply(root.toFile());
            assertEquals(0, result.totalRetired());
            assertEquals(1, result.protectedSessions());
            assertTrue(Files.exists(root.resolve(id + ".txt")));
        }
    }

    @Test void recentSidecarPreventsAgePruningOfOldTranscript() throws Exception {
        Path root = session("recent");
        Files.writeString(root.resolve("recent.context.json"), "new events");
        assertEquals(0, retention().apply(root.toFile(), true).totalRetired());
    }

    @Test void countsArePerSourceNamespaceAndSizeIncludesPayloads() throws Exception {
        Path root = session("claude__a");
        session("codex__b");
        var count = new ChatTranscriptRetention(new ChatTranscriptRetention.Policy(Duration.ZERO, 0, 1));
        assertEquals(0, count.apply(root.toFile(), true).totalRetired());
        session("claude__c");
        assertEquals(1, count.apply(root.toFile(), true).deletedByCount());
        var size = new ChatTranscriptRetention(new ChatTranscriptRetention.Policy(Duration.ZERO, 1, 0));
        assertEquals(3, size.apply(root.toFile(), true).deletedBySize());
    }

    @Test void orphanContextAndResultSessionAreRetired() throws Exception {
        Path root = session("orphan");
        Files.delete(root.resolve("orphan.txt"));
        assertEquals(1, retention().apply(root.toFile()).totalRetired());
        assertFalse(Files.exists(root.resolve("orphan.context.json")));
    }

    @Test void incrementalLedgerDirectoryIsOwnedEvenWithoutReadableTranscript() throws Exception {
        Path root = root();
        Path journal = Files.createDirectories(root.resolve("incremental.context"));
        Files.writeString(journal.resolve("journal.jsonl"), "seed\nready\nevent\n");
        Files.writeString(journal.resolve("committed"), "marker");
        old(root);
        assertEquals(1, retention().apply(root.toFile()).totalRetired());
        assertFalse(Files.exists(journal));
        ChatTranscriptRetention.restore(root.toFile(), "incremental");
        assertEquals("seed\nready\nevent\n", Files.readString(journal.resolve("journal.jsonl")));
    }

    @Test void interruptedArchiveIsRecoveredOnNextCleanup() throws Exception {
        Path root = session("pending");
        Path archive = Files.createDirectories(root.resolve(".trash/pending/run"));
        Path archivedFiles = Files.createDirectories(archive.resolve("files"));
        Files.move(root.resolve("pending.context.json"), archivedFiles.resolve("pending.context.json"));
        JsonUtils.standardMapper().writeValue(archive.resolve("manifest.json").toFile(),
                Map.of("sessionId", "pending", "complete", false, "retiredAt", 1,
                        "paths", List.of("pending.context.json", "pending", "pending.txt")));
        retention().apply(root.toFile());
        assertFalse(Files.exists(root.resolve("pending.txt")));
        assertTrue(Files.exists(root.resolve(".retired/pending")));
        assertTrue(JsonUtils.standardMapper().readTree(archive.resolve("manifest.json").toFile()).path("complete").asBoolean());
    }

    @Test void purgeRequiresGraceAndNeverDeletesLinkedNativeOriginal() throws Exception {
        Path root = session("purge");
        Path original = Files.writeString(home.resolve("native.jsonl"), "keep");
        Files.createSymbolicLink(root.resolve("purge/tool-results/native.jsonl"), original);
        old(root);
        retention().apply(root.toFile());
        Path archive = root.resolve(Files.readString(root.resolve(".retired/purge")));
        Path manifestPath = archive.resolve("manifest.json");
        assertEquals(0, ChatTranscriptRetention.purgeTrash(root.toFile(), Duration.ofDays(7), false));
        var manifest = (com.fasterxml.jackson.databind.node.ObjectNode) JsonUtils.standardMapper().readTree(manifestPath.toFile());
        manifest.put("retiredAt", Instant.now().minus(Duration.ofDays(10)).toEpochMilli());
        JsonUtils.standardMapper().writeValue(manifestPath.toFile(), manifest);
        long preview = ChatTranscriptRetention.purgeTrash(root.toFile(), Duration.ofDays(7), true);
        assertTrue(preview > 0);
        assertTrue(Files.exists(archive));
        assertEquals(preview, ChatTranscriptRetention.purgeTrash(root.toFile(), Duration.ofDays(7), false));
        assertFalse(Files.exists(archive));
        assertTrue(Files.exists(root.resolve(".purged/purge")));
        assertEquals("keep", Files.readString(original));
        assertThrows(IllegalArgumentException.class,
                () -> ChatTranscriptRetention.purgeTrash(root.toFile(), Duration.ZERO, true));
    }

    @Test void restoreRefusesToOverwriteNewSessionData() throws Exception {
        Path root = session("restore");
        retention().apply(root.toFile());
        Files.writeString(root.resolve("restore.txt"), "new");
        assertThrows(java.io.IOException.class, () -> ChatTranscriptRetention.restore(root.toFile(), "restore"));
        assertEquals("new", Files.readString(root.resolve("restore.txt")));
    }

    @Test void restoredSessionIsAutoPinnedSoSubsequentRetentionDoesNotReArchiveIt() throws Exception {
        Path root = session("restored-old");
        assertEquals(1, retention().apply(root.toFile()).totalRetired());
        assertFalse(Files.exists(root.resolve("restored-old.txt")));

        ChatTranscriptRetention.restore(root.toFile(), "restored-old");
        assertTrue(Files.exists(root.resolve("restored-old.txt")));
        assertTrue(Files.exists(root.resolve("restored-old.pinned")),
                "restored session must be auto-pinned so aged mtimes do not trigger immediate re-archival");

        var next = retention().apply(root.toFile());
        assertEquals(0, next.totalRetired(), "restored session must remain hot after subsequent retention pass");
        assertEquals(1, next.protectedSessions());
        assertTrue(Files.exists(root.resolve("restored-old.txt")));
    }

    @Test void protectedSessionAndScratchTmpDoNotEvictRecentIdleSessionsBySize() throws Exception {
        Path root = root();
        // A live session holding a large disposable tmp/ directory.
        Files.writeString(root.resolve("live-huge.txt"), "live");
        Path liveTmp = Files.createDirectories(root.resolve("live-huge/tmp"));
        Files.write(liveTmp.resolve("scratch.bin"), new byte[4096]);
        Files.createDirectories(home.resolve("sessions"));
        JsonUtils.standardMapper().writeValue(home.resolve("sessions/registry.json").toFile(),
                Map.of("sessions", List.of(Map.of("kompileSessionId", "live-huge", "pid", ProcessHandle.current().pid()))));

        // A recent idle session whose own transcript is tiny (< 1024 B) even if it has scratch tmp/.
        Files.writeString(root.resolve("idle-recent.txt"), "recent");
        Path idleTmp = Files.createDirectories(root.resolve("idle-recent/tmp"));
        Files.write(idleTmp.resolve("scratch.bin"), new byte[4096]);

        var sizeCap = new ChatTranscriptRetention(new ChatTranscriptRetention.Policy(Duration.ofDays(30), 1024, 0));
        var result = sizeCap.apply(root.toFile(), false);
        assertEquals(0, result.totalRetired(), "protected session and scratch tmp/ must not trigger size eviction");
        assertTrue(Files.exists(root.resolve("idle-recent.txt")));
    }

    @Test void unsafeIdsSymlinkRootAndCorruptRegistryFailClosed() throws Exception {
        Path root = session("safe");
        assertThrows(IllegalArgumentException.class,
                () -> ChatTranscriptRetention.setPinned(root.toFile(), "../outside", true));
        Path link = home.resolve("linked");
        Files.createSymbolicLink(link, root);
        assertEquals(0, retention().apply(link.toFile()).totalRetired());
        Files.createDirectories(home.resolve("sessions"));
        Files.writeString(home.resolve("sessions/registry.json"), "broken JSON");
        assertEquals(0, retention().apply(root.toFile()).totalRetired());
        assertTrue(Files.exists(root.resolve("safe.txt")));
        assertThrows(IllegalArgumentException.class, () -> ChatTranscriptRetention.Policy.of(-1, 1, 1));
    }

    @Test void sharedRetentionWritersCoexistWithPackTrashPurgeTrashPinAndNoOpApply() throws Exception {
        Path root = session("retirable");
        assertEquals(1, retention().apply(root.toFile()).totalRetired());
        Path archive = root.resolve(Files.readString(root.resolve(".retired/retirable")));
        Path manifestPath = archive.resolve("manifest.json");
        var manifest = (com.fasterxml.jackson.databind.node.ObjectNode) JsonUtils.standardMapper()
                .readTree(manifestPath.toFile());
        manifest.put("retiredAt", Instant.now().minus(Duration.ofDays(10)).toEpochMilli());
        JsonUtils.standardMapper().writeValue(manifestPath.toFile(), manifest);

        // Hold an active chat writer's shared retention lease across packTrash, pin, unpin,
        // no-op apply (only fresh sessions), and purgeTrash — none of them may contend with it.
        Files.writeString(root.resolve("active-chat.txt"), "fresh");
        ai.kompile.cli.common.metrics.ToolJournalFiles.sharedRetention(root, () -> {
            assertEquals(1, ChatTranscriptRetention.packTrash(root.toFile(), false).packed());
            ChatTranscriptRetention.setPinned(root.toFile(), "active-chat", true);
            ChatTranscriptRetention.setPinned(root.toFile(), "active-chat", false);
            assertEquals(0, retention().apply(root.toFile(), false).totalRetired());
            assertTrue(ChatTranscriptRetention.purgeTrash(root.toFile(), Duration.ofDays(7), false) > 0);
            return null;
        });
    }

    @Test void retentionApplyInterleavesCleanlyWithConcurrentSharedRetentionWriters() throws Exception {
        Path root = root();
        for (int i = 0; i < 12; i++) {
            session("old-" + i);
        }
        Files.writeString(root.resolve("active-chat.txt"), "live");
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var done = new java.util.concurrent.atomic.AtomicBoolean(false);
        var writerCount = new java.util.concurrent.atomic.AtomicInteger(0);
        try {
            var writer = pool.submit(() -> {
                while (!done.get()) {
                    ai.kompile.cli.common.metrics.ToolJournalFiles.sharedRetention(root, () -> {
                        writerCount.incrementAndGet();
                        try { Thread.sleep(2); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                        return null;
                    });
                }
                return null;
            });
            var result = retention().apply(root.toFile(), false);
            done.set(true);
            writer.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(12, result.totalRetired(), "failures: " + result.failures());
            assertTrue(result.failures().isEmpty(), "unexpected failures: " + result.failures());
            assertTrue(writerCount.get() > 0);
        } finally {
            done.set(true);
            pool.shutdownNow();
        }
    }

    @Test void exitedRegistrySessionWithReusedPidIsNotReportedAsLive() throws Exception {
        Path root = root();
        Files.createDirectories(home.resolve("sessions"));
        long alivePid = ProcessHandle.current().pid();
        JsonUtils.standardMapper().writeValue(home.resolve("sessions/registry.json").toFile(),
                Map.of("sessions", List.of(
                        Map.of("kompileSessionId", "exited-chat", "status", "exited", "pid", alivePid),
                        Map.of("kompileSessionId", "running-chat", "status", "running", "pid", alivePid,
                                "projectDirectory", home.toString(), "title", "Running CLI"))));
        var liveIds = ChatTranscriptRetention.liveCliSessionIds(root);
        assertFalse(liveIds.contains("exited-chat"), "Exited session must not be treated as live on PID reuse");
        assertTrue(liveIds.contains("running-chat"));
        var reg = ChatTranscriptRetention.liveRegistrySessions(root);
        assertTrue(reg.containsKey("running-chat"));
        assertFalse(reg.containsKey("exited-chat"));
    }

    @Test void activeProcessSessionScannerDetectsCoordinationAndHistoryProcessesWithoutDoubleCounting() throws Exception {
        Path projectDir = Files.createDirectories(home.resolve("project-a"));
        long alivePid = ProcessHandle.current().pid();
        String osStart = ProcessHandle.current().info().startInstant().map(Instant::toString).orElse("");

        // 1. Project coordination entry (child subagent with parentSessionId)
        Path coordDir = Files.createDirectories(projectDir.resolve(".kompile/coordination/processes"));
        JsonUtils.standardMapper().writeValue(coordDir.resolve("sub-1-p1.proc.json").toFile(), Map.of(
                "processId", "p1",
                "sessionId", "sub-1",
                "parentSessionId", "chat-parent",
                "pid", alivePid,
                "state", "RUNNING"));
        // Terminal coordination entry should be ignored even with live PID
        JsonUtils.standardMapper().writeValue(coordDir.resolve("done-p2.proc.json").toFile(), Map.of(
                "processId", "p2",
                "sessionId", "chat-done",
                "pid", alivePid,
                "state", "COMPLETED"));

        // 2. Per-session process-output history (same PID on chat-parent must deduplicate; different session detected)
        Path histDirParent = Files.createDirectories(projectDir.resolve(".kompile/process-output/chat-parent"));
        JsonUtils.standardMapper().writeValue(histDirParent.resolve("processes.json").toFile(), Map.of(
                "version", 1,
                "processes", List.of(Map.of(
                        "id", "proc-1",
                        "pid", alivePid,
                        "state", "BACKGROUNDED",
                        "osStart", osStart))));
        Path histDirHome = Files.createDirectories(home.resolve("process-output/chat-home"));
        JsonUtils.standardMapper().writeValue(histDirHome.resolve("processes.json").toFile(), Map.of(
                "version", 1,
                "processes", List.of(Map.of(
                        "id", "proc-2",
                        "pid", alivePid,
                        "state", "RUNNING",
                        "osStart", osStart))));

        var counts = ChatTranscriptRetention.activeProcessSessionCounts(home, List.of(projectDir));
        assertEquals(1, counts.get("chat-parent"), "Same PID across coordination and history must not double-count");
        assertEquals(1, counts.get("sub-1"));
        assertEquals(1, counts.get("chat-home"));
        assertFalse(counts.containsKey("chat-done"));
        assertEquals(1, ChatTranscriptRetention.runningProcessCountForSession(home, projectDir, "chat-parent"));
        assertEquals(1, ChatTranscriptRetention.runningProcessCountForSession(home, projectDir, "chat-home"));
        assertEquals(0, ChatTranscriptRetention.runningProcessCountForSession(home, projectDir, "chat-done"));
    }
}
