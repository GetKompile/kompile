package ai.kompile.cli.common.gc;

import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.jupiter.api.Assertions.*;

class GcTargetsTest {
    private static final String RESULT = "full result line\n".repeat(20_000);

    @TempDir Path home;

    private GcOptions options() {
        return GcOptions.builder().kompileHome(home).build();
    }

    private Path conversations() throws IOException {
        return Files.createDirectories(home.resolve("conversations"));
    }

    private void age(Path path, int days) throws IOException {
        try (var files = Files.walk(path)) {
            for (Path file : files.toList()) Files.setAttribute(file, "basic:lastModifiedTime",
                    FileTime.from(Instant.now().minus(Duration.ofDays(days))), NOFOLLOW_LINKS);
        }
    }

    private void session(String id, int ageDays) throws IOException {
        Path root = conversations();
        Path transcript = Files.writeString(root.resolve(id + ".txt"), "user\nassistant\n");
        Path payload = Files.createDirectories(root.resolve(id).resolve("tool-results"));
        Files.writeString(payload.resolve("0001-read.txt"), RESULT);
        age(transcript, ageDays);
        age(root.resolve(id), ageDays);
    }

    private Path archive(String id) throws IOException {
        Path root = conversations();
        return root.resolve(Files.readString(root.resolve(".retired").resolve(id)).strip());
    }

    @Test void chatsArchivesAndPacksIdleSessionsAndLeavesRecentOnesAlone() throws Exception {
        session("idle", 45);
        session("recent", 2);

        GcResult preview = new ChatArchiveGcTarget().run(options(), true);
        assertEquals(1, preview.items());
        assertEquals(0, preview.reclaimedBytes());
        assertTrue(Files.exists(conversations().resolve("idle.txt")));
        assertFalse(Files.exists(conversations().resolve(".trash")));

        GcResult result = new ChatArchiveGcTarget().run(options(), false);

        assertEquals(List.of(), result.failures());
        assertEquals(2, result.items(), "one session archived and one archive packed");
        assertTrue(result.reclaimedBytes() > 0);
        assertTrue(result.scannedBytes() >= 2L * RESULT.length());
        assertFalse(Files.exists(conversations().resolve("idle.txt")));
        assertFalse(Files.exists(conversations().resolve("idle")));
        assertTrue(Files.isRegularFile(archive("idle").resolve("files.tar.gz")));
        assertFalse(Files.exists(archive("idle").resolve("files")));
        assertEquals("user\nassistant\n", Files.readString(conversations().resolve("recent.txt")));
        assertEquals(RESULT, Files.readString(conversations().resolve("recent/tool-results/0001-read.txt")));

        // Reversible: the archived session comes back intact.
        ChatTranscriptRetention.restore(conversations().toFile(), "idle");
        assertEquals(RESULT, Files.readString(conversations().resolve("idle/tool-results/0001-read.txt")));
    }

    @Test void chatsWithEveryRuleOffArchivesNothing() throws Exception {
        session("idle", 400);
        GcOptions off = options().toBuilder().chatMaxAgeDays(0).build();

        GcResult result = new ChatArchiveGcTarget().run(off, false);

        assertEquals(0, result.items());
        assertTrue(Files.exists(conversations().resolve("idle.txt")));
        assertFalse(Files.exists(conversations().resolve(".trash")));
    }

    @Test void chatsLeavesPinnedSessionsAlone() throws Exception {
        session("kept", 400);
        ChatTranscriptRetention.setPinned(conversations().toFile(), "kept", true);

        GcResult result = new ChatArchiveGcTarget().run(options(), false);

        assertEquals(0, result.items());
        assertTrue(Files.exists(conversations().resolve("kept.txt")));
        assertTrue(result.notes().stream().anyMatch(note -> note.contains("live or pinned")), result.notes().toString());
    }

    @Test void trashDefaultsToLosslessCompressionAndNeverDeletesConversations() throws Exception {
        session("idle", 45);
        // Archive without packing so TrashPurgeGcTarget has unpacked data to compress.
        new ChatTranscriptRetention(ChatTranscriptRetention.Policy.of(30, 0, 0))
                .apply(conversations().toFile(), false);
        Path archive = archive("idle");
        ObjectNode manifest = (ObjectNode) JsonUtils.standardMapper().readTree(archive.resolve("manifest.json").toFile());
        manifest.put("retiredAt", Instant.now().minus(Duration.ofDays(10)).toEpochMilli());
        JsonUtils.standardMapper().writeValue(archive.resolve("manifest.json").toFile(), manifest);

        GcResult result = new TrashPurgeGcTarget().run(options(), false);
        assertEquals(List.of(), result.failures());
        assertTrue(result.reclaimedBytes() > 0, "unpacked archive must be compressed");
        assertTrue(Files.isRegularFile(archive.resolve("files.tar.gz")), "archive must be gzip-packed");
        assertFalse(Files.exists(archive.resolve("files")), "unpacked tree should be replaced by verified pack");
        assertFalse(Files.exists(conversations().resolve(".purged/idle")), "conversation must NOT be deleted");
        assertTrue(result.notes().stream().anyMatch(n -> n.contains("conversation archives kept")),
                result.notes().toString());

        // Still fully restorable.
        ChatTranscriptRetention.restore(conversations().toFile(), "idle");
        assertEquals(RESULT, Files.readString(conversations().resolve("idle/tool-results/0001-read.txt")));
    }

    @Test void trashRefusesAGraceUnderOneDayAndPurgesOnlyPastTheGrace() throws Exception {
        session("idle", 45);
        new ChatArchiveGcTarget().run(options(), false);
        Path archive = archive("idle");
        GcService service = new GcService().register(new TrashPurgeGcTarget());
        GcOptions deleteOpts = options().toBuilder().allowConversationDeletion(true).build();

        GcReport refused = service.run(List.of("trash"), deleteOpts.toBuilder().trashGraceDays(0).build(), false);
        assertTrue(refused.hasFailures());
        assertTrue(refused.results().get(0).failures().get(0).contains("at least one day"),
                refused.results().get(0).failures().toString());
        assertTrue(Files.exists(archive));

        GcResult young = new TrashPurgeGcTarget().run(deleteOpts, false);
        assertEquals(0, young.reclaimedBytes());
        assertTrue(Files.exists(archive));

        ObjectNode manifest = (ObjectNode) JsonUtils.standardMapper().readTree(archive.resolve("manifest.json").toFile());
        manifest.put("retiredAt", Instant.now().minus(Duration.ofDays(10)).toEpochMilli());
        JsonUtils.standardMapper().writeValue(archive.resolve("manifest.json").toFile(), manifest);

        GcResult preview = new TrashPurgeGcTarget().run(deleteOpts, true);
        assertTrue(preview.reclaimedBytes() > 0);
        assertTrue(Files.exists(archive));

        GcResult purged = new TrashPurgeGcTarget().run(deleteOpts, false);
        assertEquals(preview.reclaimedBytes(), purged.reclaimedBytes());
        assertFalse(Files.exists(archive));
        assertTrue(Files.exists(conversations().resolve(".purged/idle")));
    }

    @Test void journalsRemovesOnlyRecordsOfPurgedSessions() throws Exception {
        Path root = conversations();
        Files.writeString(Files.createDirectories(root.resolve(".purged")).resolve("gone"), "receipt");
        String removed = "{\"sessionId\":\"gone\"}\n";
        String kept = "{\"sessionId\":\"live\"}\n";
        Path catalog = Files.writeString(Files.createDirectories(root.resolve("tool-calls"))
                .resolve("all-tool-calls.jsonl"), removed + kept);

        GcResult preview = new JournalGcTarget().run(options(), true);
        assertEquals(1, preview.items());
        assertEquals(removed.length(), preview.reclaimedBytes());
        assertEquals(removed + kept, Files.readString(catalog));

        GcResult result = new JournalGcTarget().run(options(), false);
        assertEquals(1, result.items());
        assertEquals(removed.length(), result.reclaimedBytes());
        assertEquals(kept, Files.readString(catalog));
    }

    @Test void journalsWithNothingPurgedIsANoOp() throws Exception {
        Path catalog = Files.writeString(Files.createDirectories(conversations().resolve("tool-calls"))
                .resolve("all-tool-calls.jsonl"), "{\"sessionId\":\"live\"}\n");

        GcResult result = new JournalGcTarget().run(options(), false);

        assertEquals(0, result.items());
        assertEquals(0, result.reclaimedBytes());
        assertEquals("{\"sessionId\":\"live\"}\n", Files.readString(catalog));
    }

    @Test void logsDryRunOnlyMeasuresAndARealRunDelegatesToTheSweep() throws Exception {
        Path project = Files.createDirectories(home.resolve("project"));
        Path homeLog = Files.writeString(Files.createDirectories(home.resolve("logs/agents")).resolve("run.log"), "12345");
        Path projectLog = Files.writeString(Files.createDirectories(project.resolve(".kompile/logs")).resolve("sub.log"), "123");
        List<Path> sweptFor = new ArrayList<>();
        LogsGcTarget target = new LogsGcTarget(workingDirectory -> {
            sweptFor.add(workingDirectory);
            try {
                Files.delete(homeLog);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return 1;
        });
        GcOptions options = options().toBuilder().workingDirectory(project).build();

        GcResult preview = target.run(options, true);
        assertEquals(8, preview.scannedBytes());
        assertEquals(0, preview.reclaimedBytes());
        assertEquals(List.of(), sweptFor);
        assertTrue(Files.exists(homeLog));

        GcResult result = target.run(options, false);
        assertEquals(List.of(project), sweptFor);
        assertEquals(8, result.scannedBytes());
        assertEquals(5, result.reclaimedBytes());
        assertEquals(1, result.items());
        assertTrue(Files.exists(projectLog));
    }

    @Test void logsDoesNotCountTheHomeStoreTwiceWhenRunFromTheHomeDirectory() throws Exception {
        Files.writeString(Files.createDirectories(home.resolve(".kompile/logs")).resolve("run.log"), "12345");
        GcOptions options = GcOptions.builder().kompileHome(home.resolve(".kompile")).workingDirectory(home).build();

        assertEquals(5, new LogsGcTarget(workingDirectory -> 0).run(options, true).scannedBytes());
    }

    @Test void tempDeletesOnlyStaleUnprotectedEntries() throws Exception {
        Path root = conversations();
        Path tmp = Files.createDirectories(home.resolve("tmp"));
        Path staleMetrics = Files.writeString(root.resolve(".metrics-1.tmp"), "stale");
        Path freshMetrics = Files.writeString(root.resolve(".metrics-2.tmp"), "fresh");
        Path todoLock = Files.writeString(root.resolve(".abc.todos.json.lock"), "");
        Path transcript = Files.writeString(root.resolve("session.txt"), "keep");
        Path otherTmp = Files.writeString(root.resolve("notes.tmp"), "not ours");
        Path staleFile = Files.writeString(tmp.resolve("scratch.bin"), "stale!");
        Path staleDir = Files.createDirectories(tmp.resolve("work"));
        Files.writeString(staleDir.resolve("part"), "abc");
        Path credential = Files.writeString(tmp.resolve("auth.json.tmp-123"), "secret");
        Path lock = Files.writeString(tmp.resolve("daemon.lock"), "");
        Path fresh = Files.writeString(tmp.resolve("fresh.bin"), "fresh");
        Path outside = Files.writeString(home.resolve("outside.txt"), "target survives");
        Path link = Files.createSymbolicLink(tmp.resolve("link"), outside);
        for (Path stale : List.of(staleMetrics, todoLock, transcript, otherTmp, staleFile, staleDir, credential, lock, link))
            age(stale, 3);
        Files.setLastModifiedTime(outside, FileTime.from(Instant.now()));

        GcResult preview = new TempFilesGcTarget().run(options(), true);
        assertEquals(4, preview.items());
        assertEquals("stale".length() + "stale!".length() + "abc".length(), preview.reclaimedBytes());
        assertTrue(Files.exists(staleMetrics));
        assertTrue(Files.exists(staleDir));

        GcResult result = new TempFilesGcTarget().run(options(), false);

        assertEquals(List.of(), result.failures());
        assertEquals(4, result.items());
        assertEquals(preview.reclaimedBytes(), result.reclaimedBytes());
        for (Path gone : List.of(staleMetrics, staleFile, staleDir))
            assertFalse(Files.exists(gone, NOFOLLOW_LINKS), gone.toString());
        assertFalse(Files.exists(link, NOFOLLOW_LINKS));
        assertEquals("target survives", Files.readString(outside));
        for (Path kept : List.of(freshMetrics, todoLock, transcript, otherTmp, credential, lock, fresh))
            assertTrue(Files.exists(kept), kept.toString());
        assertEquals("secret", Files.readString(credential));
    }

    @Test void tempWithNoStoresIsANoOp() throws Exception {
        GcResult result = new TempFilesGcTarget().run(options(), false);
        assertEquals(0, result.items());
        assertEquals(List.of(), result.failures());
    }

    @Test void tempCleansOrphanedWebChatAttachmentDirsInRunAndKeepsSocketsAndFreshDirs() throws Exception {
        Path run = Files.createDirectories(home.resolve("run"));
        Path staleAttach = Files.createDirectories(run.resolve("web-chat-attachment-stale"));
        Files.writeString(staleAttach.resolve("image.png"), "0123456789");
        age(staleAttach, 3);

        Path freshAttach = Files.createDirectories(run.resolve("web-chat-attachment-fresh"));
        Files.writeString(freshAttach.resolve("active.png"), "active");

        Path sock = Files.writeString(run.resolve("kompile.sock"), "");
        Path lock = Files.writeString(run.resolve("kompile.lock"), "");
        age(sock, 3);
        age(lock, 3);

        GcResult preview = new TempFilesGcTarget().run(options(), true);
        assertEquals(1, preview.items());
        assertEquals(10L, preview.reclaimedBytes());
        assertTrue(Files.exists(staleAttach));

        GcResult applied = new TempFilesGcTarget().run(options(), false);
        assertEquals(List.of(), applied.failures());
        assertEquals(1, applied.items());
        assertEquals(10L, applied.reclaimedBytes());
        assertFalse(Files.exists(staleAttach));
        assertTrue(Files.exists(freshAttach));
        assertTrue(Files.exists(sock));
        assertTrue(Files.exists(lock));
    }

    @Test void directorySizeNeverDeletesInAnyMode() throws Exception {
        Path weights = Files.writeString(Files.createDirectories(home.resolve("models/a")).resolve("weights.bin"), "weights");
        Path outside = Files.writeString(home.resolve("big.bin"), "x".repeat(1000));
        Files.createSymbolicLink(home.resolve("models/linked.bin"), outside);
        DirectorySizeGcTarget target = new DirectorySizeGcTarget("models", "models", "Models");

        GcResult real = target.run(options(), false);

        assertEquals("weights".length(), real.scannedBytes(), "a link's target is not counted");
        assertEquals(0, real.reclaimedBytes());
        assertEquals(0, real.items());
        assertEquals("weights", Files.readString(weights));
        assertEquals(0, new DirectorySizeGcTarget("absent", "absent", "Absent").run(options(), false).scannedBytes());
    }
}
