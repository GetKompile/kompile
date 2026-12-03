package ai.kompile.cli.common.chat.aggregate;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.zip.GZIPOutputStream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.jupiter.api.Assertions.*;

class ChatTranscriptRetentionPackTest {
    private static final String RESULT = "full result line\n".repeat(20_000);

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

    /** Creates an old session and retires it; returns the conversations root. */
    private Path archived(String id) throws Exception {
        Path root = root();
        Files.writeString(root.resolve(id + ".txt"), "user\nassistant\n");
        Files.writeString(root.resolve(id + ".context.json"), "{\"events\":[]}");
        Path payload = Files.createDirectories(root.resolve(id).resolve("tool-results"));
        Files.writeString(payload.resolve("0001-read.txt"), RESULT);
        old(root);
        assertEquals(1, new ChatTranscriptRetention(ChatTranscriptRetention.Policy.DEFAULT).apply(root.toFile()).totalRetired());
        return root;
    }

    private Path archive(Path root, String id) throws Exception {
        return root.resolve(Files.readString(root.resolve(".retired").resolve(id)).strip());
    }

    private ObjectNode manifest(Path archive) throws Exception {
        return (ObjectNode) JsonUtils.standardMapper().readTree(archive.resolve("manifest.json").toFile());
    }

    private void deleteTree(Path tree) throws Exception {
        try (var entries = Files.walk(tree)) {
            for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) Files.delete(entry);
        }
    }

    private static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    @Test void packThenRestoreRoundTripsFilesLinksAndEmptyDirectories() throws Exception {
        Path root = root();
        Files.writeString(root.resolve("session-a.txt"), "user\nassistant\n");
        Files.writeString(root.resolve("session-a.context.json"), "{\"events\":[]}");
        Path payload = Files.createDirectories(root.resolve("session-a/tool-results"));
        Files.writeString(payload.resolve("0001-read.txt"), RESULT);
        byte[] binary = new byte[70_000];
        new Random(7).nextBytes(binary);
        Files.write(payload.resolve("blob.bin"), binary);
        Files.createDirectories(root.resolve("session-a/empty-dir"));
        Path external = Files.writeString(home.resolve("provider-original.jsonl"), "provider secret");
        Path nativeDir = Files.createDirectories(root.resolve("session-a/claude-code"));
        Files.createSymbolicLink(nativeDir.resolve("native.jsonl"), external);
        Files.createDirectories(root.resolve("tool-calls/details/session-a/inv-1"));
        Files.writeString(root.resolve("tool-calls/details/session-a/inv-1/output.txt"), "exact");
        Files.writeString(root.resolve("tool-calls/session-a.jsonl"), "{\"sessionId\":\"session-a\"}\n");
        old(root);
        assertEquals(1, new ChatTranscriptRetention(ChatTranscriptRetention.Policy.DEFAULT).apply(root.toFile()).totalRetired());
        Path archive = archive(root, "session-a");

        var result = ChatTranscriptRetention.packTrash(root.toFile(), false);

        assertEquals(1, result.packed());
        assertEquals(List.of(), result.failures());
        Path pack = archive.resolve("files.tar.gz");
        assertTrue(Files.isRegularFile(pack));
        assertFalse(Files.exists(archive.resolve("files")));
        assertFalse(Files.exists(archive.resolve("files.tar.gz.tmp")));
        ObjectNode packed = manifest(archive);
        assertTrue(packed.path("packed").asBoolean());
        assertEquals(sha256(pack), packed.path("packSha256").asText());
        assertEquals(Files.size(pack), result.packedBytes());
        assertEquals(Files.size(pack), packed.path("packedBytes").asLong());
        assertTrue(result.reclaimedBytes() > 0, "repeated text must compress");
        assertEquals("provider secret", Files.readString(external));

        ChatTranscriptRetention.restore(root.toFile(), "session-a");

        assertEquals("user\nassistant\n", Files.readString(root.resolve("session-a.txt")));
        assertEquals("{\"events\":[]}", Files.readString(root.resolve("session-a.context.json")));
        assertEquals(RESULT, Files.readString(root.resolve("session-a/tool-results/0001-read.txt")));
        assertArrayEquals(binary, Files.readAllBytes(root.resolve("session-a/tool-results/blob.bin")));
        assertTrue(Files.isDirectory(root.resolve("session-a/empty-dir")));
        Path link = root.resolve("session-a/claude-code/native.jsonl");
        assertTrue(Files.isSymbolicLink(link));
        assertEquals(external, Files.readSymbolicLink(link));
        assertEquals("exact", Files.readString(root.resolve("tool-calls/details/session-a/inv-1/output.txt")));
        assertEquals("{\"sessionId\":\"session-a\"}\n", Files.readString(root.resolve("tool-calls/session-a.jsonl")));
        // Age survives the round trip, so retention still sees the session as it was.
        assertTrue(Files.getLastModifiedTime(root.resolve("session-a.txt")).toInstant()
                .isBefore(Instant.now().minus(Duration.ofDays(99))));
        assertFalse(Files.exists(pack));
        assertFalse(manifest(archive).path("packed").asBoolean());
        assertFalse(manifest(archive).has("packSha256"));
        assertFalse(Files.exists(root.resolve(".retired/session-a")));
        assertEquals("provider secret", Files.readString(external));
    }

    @Test void dryRunWritesNothingAndPackingIsIdempotent() throws Exception {
        Path root = archived("idem");
        Path archive = archive(root, "idem");

        var preview = ChatTranscriptRetention.packTrash(root.toFile(), true);
        assertEquals(1, preview.packed());
        assertTrue(preview.originalBytes() >= RESULT.length());
        assertEquals(0, preview.reclaimedBytes());
        assertTrue(Files.isDirectory(archive.resolve("files")));
        assertFalse(Files.exists(archive.resolve("files.tar.gz")));
        assertFalse(manifest(archive).has("packed"));

        assertEquals(1, ChatTranscriptRetention.packTrash(root.toFile(), false).packed());
        String digest = manifest(archive).path("packSha256").asText();
        var again = ChatTranscriptRetention.packTrash(root.toFile(), false);
        assertEquals(0, again.packed());
        assertEquals(List.of(), again.failures());
        assertEquals(digest, manifest(archive).path("packSha256").asText());
        assertEquals(0, ChatTranscriptRetention.packTrash(root.toFile(), true).packed());
    }

    @Test void packInterruptedBeforeManifestCommitIsRedoneFromThePayloadTree() throws Exception {
        Path root = archived("crash-a");
        Path archive = archive(root, "crash-a");
        Files.writeString(archive.resolve("files.tar.gz"), "half written");
        Files.writeString(archive.resolve("files.tar.gz.tmp"), "junk");

        var result = ChatTranscriptRetention.packTrash(root.toFile(), false);

        assertEquals(1, result.packed());
        assertEquals(List.of(), result.failures());
        assertFalse(Files.exists(archive.resolve("files.tar.gz.tmp")));
        assertFalse(Files.exists(archive.resolve("files")));
        ChatTranscriptRetention.restore(root.toFile(), "crash-a");
        assertEquals(RESULT, Files.readString(root.resolve("crash-a/tool-results/0001-read.txt")));
    }

    @Test void staleUncommittedPackIsDiscardedWhenRestoringAnUnpackedArchive() throws Exception {
        Path root = archived("crash-c");
        Path archive = archive(root, "crash-c");
        Files.writeString(archive.resolve("files.tar.gz"), "half written");

        ChatTranscriptRetention.restore(root.toFile(), "crash-c");

        assertEquals(RESULT, Files.readString(root.resolve("crash-c/tool-results/0001-read.txt")));
        assertFalse(Files.exists(archive.resolve("files.tar.gz")));
    }

    @Test void packInterruptedAfterManifestCommitFinishesRemovingThePayloadTree() throws Exception {
        Path root = archived("crash-b");
        Path archive = archive(root, "crash-b");
        assertEquals(1, ChatTranscriptRetention.packTrash(root.toFile(), false).packed());
        Path leftover = Files.createDirectories(archive.resolve("files/crash-b/tool-results"));
        Files.writeString(leftover.resolve("0001-read.txt"), "partial");

        var result = ChatTranscriptRetention.packTrash(root.toFile(), false);

        assertEquals(0, result.packed());
        assertEquals(List.of(), result.failures());
        assertFalse(Files.exists(archive.resolve("files")));
        assertTrue(Files.isRegularFile(archive.resolve("files.tar.gz")));
        ChatTranscriptRetention.restore(root.toFile(), "crash-b");
        assertEquals(RESULT, Files.readString(root.resolve("crash-b/tool-results/0001-read.txt")));
    }

    @Test void restorePrefersTheVerifiedPackOverALeftoverPayloadTree() throws Exception {
        Path root = archived("crash-d");
        Path archive = archive(root, "crash-d");
        assertEquals(1, ChatTranscriptRetention.packTrash(root.toFile(), false).packed());
        Path leftover = Files.createDirectories(archive.resolve("files/crash-d/tool-results"));
        Files.writeString(leftover.resolve("0001-read.txt"), "partial");

        ChatTranscriptRetention.restore(root.toFile(), "crash-d");

        assertEquals(RESULT, Files.readString(root.resolve("crash-d/tool-results/0001-read.txt")));
        assertEquals("user\nassistant\n", Files.readString(root.resolve("crash-d.txt")));
    }

    @Test void corruptedPackFailsRestoreAndLeavesTheArchiveRecoverable() throws Exception {
        Path root = archived("corrupt");
        Path archive = archive(root, "corrupt");
        assertEquals(1, ChatTranscriptRetention.packTrash(root.toFile(), false).packed());
        Path pack = archive.resolve("files.tar.gz");
        byte[] good = Files.readAllBytes(pack);
        byte[] bad = good.clone();
        bad[bad.length / 2] ^= 0x5A;
        Files.write(pack, bad);

        assertThrows(IOException.class, () -> ChatTranscriptRetention.restore(root.toFile(), "corrupt"));

        assertArrayEquals(bad, Files.readAllBytes(pack));
        assertTrue(manifest(archive).path("packed").asBoolean());
        assertTrue(Files.exists(root.resolve(".retired/corrupt")));
        assertFalse(Files.exists(root.resolve("corrupt.txt")));
        assertFalse(Files.exists(archive.resolve("files")));
        assertFalse(Files.exists(archive.resolve("files.unpack.tmp")));
        // Nothing was thrown away: putting the good bytes back makes the same archive restorable.
        Files.write(pack, good);
        ChatTranscriptRetention.restore(root.toFile(), "corrupt");
        assertEquals(RESULT, Files.readString(root.resolve("corrupt/tool-results/0001-read.txt")));
    }

    private void replacePack(Path archive, PackWriter writer) throws Exception {
        deleteTree(archive.resolve("files"));
        Path pack = archive.resolve("files.tar.gz");
        try (OutputStream raw = Files.newOutputStream(pack);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(new GZIPOutputStream(raw))) {
            writer.write(tar);
            tar.finish();
        }
        ObjectNode manifest = manifest(archive);
        manifest.put("packed", true).put("packSha256", sha256(pack));
        JsonUtils.standardMapper().writeValue(archive.resolve("manifest.json").toFile(), manifest);
    }

    private interface PackWriter {
        void write(TarArchiveOutputStream tar) throws IOException;
    }

    private static void file(TarArchiveOutputStream tar, String name, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setSize(bytes.length);
        tar.putArchiveEntry(entry);
        tar.write(bytes);
        tar.closeArchiveEntry();
    }

    @Test void packEntryEscapingTheArchiveIsRejectedEvenWithAMatchingDigest() throws Exception {
        Path root = archived("escape");
        Path archive = archive(root, "escape");
        replacePack(archive, tar -> file(tar, "../evil.txt", "escaped"));

        assertThrows(IOException.class, () -> ChatTranscriptRetention.restore(root.toFile(), "escape"));

        assertFalse(Files.exists(archive.resolve("evil.txt")));
        assertFalse(Files.exists(archive.resolve("files")));
        assertFalse(Files.exists(archive.resolve("files.unpack.tmp")));
        assertTrue(Files.exists(archive.resolve("files.tar.gz")));
        assertFalse(Files.exists(root.resolve("escape.txt")));
    }

    @Test void packEntryWrittenThroughALinkIsRejected() throws Exception {
        Path root = archived("through-link");
        Path archive = archive(root, "through-link");
        Path outside = Files.createDirectories(home.resolve("outside"));
        replacePack(archive, tar -> {
            TarArchiveEntry link = new TarArchiveEntry("door", TarConstants.LF_SYMLINK);
            link.setLinkName(outside.toString());
            tar.putArchiveEntry(link);
            tar.closeArchiveEntry();
            file(tar, "door/evil.txt", "escaped");
        });

        assertThrows(IOException.class, () -> ChatTranscriptRetention.restore(root.toFile(), "through-link"));

        assertFalse(Files.exists(outside.resolve("evil.txt")));
        assertTrue(Files.isDirectory(outside));
        assertFalse(Files.exists(archive.resolve("files.unpack.tmp")));
        assertTrue(Files.exists(archive.resolve("files.tar.gz")));
    }

    @Test void purgeOfAPackedArchiveReclaimsItAndWritesTheReceipt() throws Exception {
        Path root = archived("purge");
        Path archive = archive(root, "purge");
        assertEquals(1, ChatTranscriptRetention.packTrash(root.toFile(), false).packed());
        assertEquals(0, ChatTranscriptRetention.purgeTrash(root.toFile(), Duration.ofDays(7), false));
        ObjectNode manifest = manifest(archive);
        manifest.put("retiredAt", Instant.now().minus(Duration.ofDays(10)).toEpochMilli());
        JsonUtils.standardMapper().writeValue(archive.resolve("manifest.json").toFile(), manifest);
        long expected = Files.size(archive.resolve("files.tar.gz")) + Files.size(archive.resolve("manifest.json"));

        assertEquals(expected, ChatTranscriptRetention.purgeTrash(root.toFile(), Duration.ofDays(7), true));
        assertTrue(Files.exists(archive));
        assertEquals(expected, ChatTranscriptRetention.purgeTrash(root.toFile(), Duration.ofDays(7), false));

        assertFalse(Files.exists(archive));
        assertTrue(Files.exists(root.resolve(".purged/purge")));
    }

    @Test void pinnedArchiveIsNotPacked() throws Exception {
        Path root = archived("pinned");
        Path archive = archive(root, "pinned");
        ChatTranscriptRetention.setPinned(root.toFile(), "pinned", true);

        var result = ChatTranscriptRetention.packTrash(root.toFile(), false);

        assertEquals(0, result.packed());
        assertEquals(1, result.skipped());
        assertTrue(Files.isDirectory(archive.resolve("files")));
        assertFalse(Files.exists(archive.resolve("files.tar.gz")));
    }

    @Test void restoreOfAPackedArchiveRefusesToOverwriteBeforeUnpacking() throws Exception {
        Path root = archived("occupied");
        Path archive = archive(root, "occupied");
        assertEquals(1, ChatTranscriptRetention.packTrash(root.toFile(), false).packed());
        Files.writeString(root.resolve("occupied.txt"), "new");

        assertThrows(IOException.class, () -> ChatTranscriptRetention.restore(root.toFile(), "occupied"));

        assertEquals("new", Files.readString(root.resolve("occupied.txt")));
        assertTrue(Files.isRegularFile(archive.resolve("files.tar.gz")));
        assertFalse(Files.exists(archive.resolve("files")));
        assertTrue(manifest(archive).path("packed").asBoolean());
    }

    @Test void missingConversationsOrTrashIsAnEmptyResult() throws Exception {
        assertEquals(0, ChatTranscriptRetention.packTrash(home.resolve("absent").toFile(), false).packed());
        assertEquals(0, ChatTranscriptRetention.packTrash(root().toFile(), false).packed());
        assertFalse(Files.exists(root().resolve(".retention.lock")));
    }
}
