/*
 *   Copyright 2026 Kompile Inc.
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
 *  limitations under the License.
 */

package ai.kompile.cli.common.blob;

import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArchiveBlobSyncServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void pushSearchReadRestoreAndEvictAcrossTwoHosts() throws IOException {
        Path remoteRoot = tempDir.resolve("remote-blob-store");
        FilesystemArchiveBlobStore remote = new FilesystemArchiveBlobStore(remoteRoot, false);

        // Host A creates an old conversation (with extra sidecars), retires & packs it, and creates a gzipped log archive.
        Path homeA = tempDir.resolve("home-a");
        Path convA = homeA.resolve("conversations");
        Files.createDirectories(convA);
        String sessionId = "sess-vulkan-rope";
        Path txt = convA.resolve(sessionId + ".txt");
        Files.writeString(txt, """
                # Kompile Conversation Transcript
                # Agent: claude
                # Working Directory: /workspace/deeplearning4j
                # Started: 2026-10-01 10:00:00
                > Investigate Vulkan RopeToSpirv rotary embedding mismatch
                < Found rotary pair stride bug in RopeToSpirv kernel emitter.
                """, StandardCharsets.UTF_8);
        Path ledger = convA.resolve(sessionId + ".ledger.jsonl");
        Files.writeString(ledger, "{\"turn\":1,\"note\":\"kept-sidecar\"}\n", StandardCharsets.UTF_8);
        FileTime oldTime = FileTime.from(Instant.now().minus(45, ChronoUnit.DAYS));
        Files.setLastModifiedTime(txt, oldTime);
        Files.setLastModifiedTime(ledger, oldTime);

        ChatTranscriptRetention retention = new ChatTranscriptRetention(ChatTranscriptRetention.Policy.of(30, 0, 0));
        ChatTranscriptRetention.Result retired = retention.apply(convA.toFile(), false);
        assertEquals(1, retired.totalRetired());
        ChatTranscriptRetention.PackResult packed = ChatTranscriptRetention.packTrash(convA.toFile(), false);
        assertEquals(1, packed.packed());

        // Also add a gzipped log archive on Host A.
        Path logGz = homeA.resolve("logs/archive/agents/2026-10/agent-42.log.gz");
        Files.createDirectories(logGz.getParent());
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(logGz))) {
            out.write("2026-10-01 INFO compiled TritonFlashAttention kernel cleanly\n".getBytes(StandardCharsets.UTF_8));
        }

        BlobStoreConfig cfgA = new BlobStoreConfig();
        cfgA.hostId = "host-a";
        BlobStoreConfig.StoreEntry entry = new BlobStoreConfig.StoreEntry();
        entry.provider = BlobStoreConfig.PROVIDER_FILESYSTEM;
        entry.localPath = remoteRoot.toString();

        ArchiveBlobSyncService syncA = new ArchiveBlobSyncService(homeA, null);

        // Dry run uploads nothing.
        ArchiveBlobSyncService.SyncSummary dry = syncA.sync("shared", remote, cfgA, entry,
                List.of("chats", "logs"), "push", false, true);
        assertEquals(2, dry.uploaded());
        assertTrue(remote.list("").isEmpty());

        // Real push with eviction uploads archives + companion transcript + index shard and evicts local files.tar.gz.
        ArchiveBlobSyncService.SyncSummary pushed = syncA.sync("shared", remote, cfgA, entry,
                List.of("chats", "logs"), "push", true, false);
        assertEquals(2, pushed.uploaded());
        assertEquals(1, pushed.evictedLocally());
        assertTrue(pushed.failures().isEmpty(), () -> "Unexpected failures: " + pushed.failures());
        assertTrue(remote.head("manifests/host-a/archive-index.sqlite.gz").isPresent());

        // Host B pulls index shard, searches archived chats + logs, reads transcript, and restores session.
        Path homeB = tempDir.resolve("home-b");
        BlobStoreConfig cfgB = new BlobStoreConfig();
        cfgB.hostId = "host-b";
        ArchiveBlobSyncService syncB = new ArchiveBlobSyncService(homeB, null);

        int firstPull = syncB.pullRemoteIndexes("shared", remote, false);
        assertEquals(1, firstPull);
        // Second pull with identical ETag is a no-op.
        assertEquals(0, syncB.pullRemoteIndexes("shared", remote, false));

        ArchiveIndexStore.Page chatHits = syncB.search(
                Map.of("shared", remote), cfgB,
                new ArchiveIndexStore.Query("RopeToSpirv", "shared", "", "chats", "archived", "", "claude", "", 0, 10),
                false);
        assertEquals(1, chatHits.shardsSearched());
        assertFalse(chatHits.hits().isEmpty());
        assertEquals(sessionId, chatHits.hits().get(0).sessionId());
        assertEquals("host-a", chatHits.hits().get(0).host());

        ArchiveIndexStore.Page logHits = syncB.search(
                Map.of("shared", remote), cfgB,
                new ArchiveIndexStore.Query("TritonFlashAttention", "shared", "", "logs", "archived", "", "", "", 0, 10),
                false);
        assertFalse(logHits.hits().isEmpty());

        ArchiveBlobSyncService.ReadPage page = syncB.readRemote("shared", remote, sessionId, 1, 20);
        assertTrue(page.lines().stream().anyMatch(l -> l.contains("RopeToSpirv")));

        // Full restore onto Host B brings back both transcript and the .ledger.jsonl sidecar.
        ArchiveBlobSyncService.RestoreSummary restored = syncB.restoreSession("shared", remote, sessionId, false);
        assertFalse(restored.dryRun());
        assertTrue(Files.isRegularFile(homeB.resolve("conversations").resolve(sessionId + ".txt")));
        assertTrue(Files.isRegularFile(homeB.resolve("conversations").resolve(sessionId + ".ledger.jsonl")));
    }
}
