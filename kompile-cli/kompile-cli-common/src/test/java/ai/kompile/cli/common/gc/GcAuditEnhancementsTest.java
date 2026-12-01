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
 *  limitations under the License.
 */

package ai.kompile.cli.common.gc;

import ai.kompile.cli.common.logs.LogArchiver;
import ai.kompile.cli.common.logs.LogRetentionPolicy;
import ai.kompile.cli.common.logs.RetentionSweeper;
import ai.kompile.cli.common.metrics.ToolInvocationContext;
import ai.kompile.cli.common.metrics.ToolInvocationDetails;
import ai.kompile.cli.common.metrics.ToolJournalCompactor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.jupiter.api.Assertions.*;

/** Verifies P0–P2 storage compression, GC target, and disk-maintenance fixes in kompile-cli-common. */
class GcAuditEnhancementsTest {

    @TempDir Path home;
    @TempDir Path project;

    private static void age(Path path, int days) throws IOException {
        FileTime time = FileTime.from(Instant.now().minus(Duration.ofDays(days)));
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            try (var walk = Files.walk(path)) {
                for (Path p : walk.toList()) Files.setAttribute(p, "basic:lastModifiedTime", time, NOFOLLOW_LINKS);
            }
        } else {
            Files.setAttribute(path, "basic:lastModifiedTime", time, NOFOLLOW_LINKS);
        }
    }

    @Test void processOutputGcCleansExitedIdleSessionsAndProtectsCurrentAndPinned() throws Exception {
        Path projectOut = Files.createDirectories(project.resolve(".kompile/process-output"));
        Path homeOut = Files.createDirectories(home.resolve("process-output"));
        Path conversations = Files.createDirectories(home.resolve("conversations"));

        Path idle = Files.createDirectories(projectOut.resolve("idle-session"));
        Files.writeString(idle.resolve("proc-001.log"), "big build output\n".repeat(100));
        age(idle, 10);

        Path fresh = Files.createDirectories(projectOut.resolve("fresh-session"));
        Files.writeString(fresh.resolve("proc-001.log"), "recent\n");

        Path current = Files.createDirectories(projectOut.resolve("current-session"));
        Files.writeString(current.resolve("proc-001.log"), "active\n");
        age(current, 15);

        Path pinned = Files.createDirectories(homeOut.resolve("pinned-session"));
        Files.writeString(pinned.resolve("proc-001.log"), "pinned\n");
        Files.writeString(conversations.resolve("pinned-session.pinned"), "1");
        age(pinned, 15);

        GcOptions opts = GcOptions.builder().kompileHome(home).workingDirectory(project)
                .currentSessionId("current-session").processOutputMaxIdleDays(7).build();
        ProcessOutputGcTarget target = new ProcessOutputGcTarget();

        GcResult dry = target.run(opts, true);
        assertEquals(1, dry.items());
        assertTrue(dry.reclaimedBytes() > 0);
        assertTrue(Files.isDirectory(idle));

        GcResult applied = target.run(opts, false);
        assertEquals(1, applied.items());
        assertFalse(Files.exists(idle));
        assertTrue(Files.isDirectory(fresh));
        assertTrue(Files.isDirectory(current));
        assertTrue(Files.isDirectory(pinned));
    }

    @Test void tempAndSessionTmpProtectLocksAndCheckRecursiveMtime() throws Exception {
        Path tmp = Files.createDirectories(home.resolve("tmp"));
        Path activeDir = Files.createDirectories(tmp.resolve("active-dir"));
        Path nestedFresh = Files.writeString(activeDir.resolve("fresh.txt"), "recent");
        // Age only parent directory, keep nested file fresh.
        Files.setLastModifiedTime(activeDir, FileTime.from(Instant.now().minus(Duration.ofDays(10))));

        Path lockFile = Files.writeString(tmp.resolve("shared.lock"), "");
        Path authTmp = Files.writeString(tmp.resolve("auth.json.tmp"), "{}");
        age(lockFile, 10);
        age(authTmp, 10);

        Path staleReg = Files.writeString(
                Files.createDirectories(home.resolve("sessions")).resolve("registry-12345.tmp"), "stale");
        age(staleReg, 3);

        Path staleTrunc = Files.writeString(
                Files.createDirectories(home.resolve("truncated-outputs")).resolve("bash-1.txt"), "truncated");
        age(staleTrunc, 10);

        GcOptions opts = GcOptions.builder().kompileHome(home).sessionTmpMaxIdleDays(7).build();
        GcResult tempRes = new TempFilesGcTarget().run(opts, false);
        GcResult sessionTmpRes = new SessionTmpGcTarget().run(opts, false);

        assertEquals(2, tempRes.items(), tempRes.notes().toString());
        assertEquals(0, sessionTmpRes.items());
        assertTrue(Files.exists(nestedFresh), "recursive mtime must protect active dir");
        assertTrue(Files.exists(lockFile), "lock file must never be deleted");
        assertTrue(Files.exists(authTmp), "auth temp must never be deleted");
        assertFalse(Files.exists(staleReg), "abandoned registry-*.tmp must be deleted");
        assertFalse(Files.exists(staleTrunc), "aged truncated-outputs must be deleted");
    }

    @Test void auxiliaryStoresGcCleansQueuesBreakdownsBackupsEnforcerAndOrphanTranscriptLogs() throws Exception {
        Path queues = Files.createDirectories(home.resolve("queues"));
        Path emptyOldQueue = Files.writeString(queues.resolve("queue-old.json"), "[]");
        age(emptyOldQueue, 2);

        Path breakdowns = Files.createDirectories(home.resolve("subagents/breakdowns"));
        Path oldBreakdown = Files.writeString(breakdowns.resolve("sub-1.json"), "{}");
        age(oldBreakdown, 40);

        Path backups = Files.createDirectories(home.resolve("memory-backups"));
        for (int i = 0; i < 7; i++) {
            Path snap = Files.createDirectories(backups.resolve("compaction-" + i));
            Files.writeString(snap.resolve("MEMORY.md"), "backup " + i);
            age(snap, 10 - i);
        }

        Path enforcerOld = Files.createDirectories(project.resolve(".kompile/enforcer-archive/old-sess"));
        Files.writeString(enforcerOld.resolve("manifest.json"), "{}");
        age(enforcerOld, 10);

        Path orphanLog = Files.createDirectories(home.resolve("logs/transcripts/11111111-1111-1111-1111-111111111111"));
        Files.writeString(orphanLog.resolve("cli.log"), "orphan\n");
        age(orphanLog, 10);

        GcOptions opts = GcOptions.builder().kompileHome(home).workingDirectory(project)
                .auxMaxAgeDays(30).memoryBackupsKeep(5).build();
        GcResult res = new AuxiliaryStoresGcTarget().run(opts, false);

        assertEquals(List.of(), res.failures());
        assertFalse(Files.exists(emptyOldQueue));
        assertFalse(Files.exists(oldBreakdown));
        assertFalse(Files.exists(enforcerOld));
        assertFalse(Files.exists(orphanLog));
        try (var remainingBackups = Files.list(backups)) {
            assertEquals(5, remainingBackups.count(), "newest 5 memory backups retained");
        }
    }

    @Test void trashPurgeCleansOrphanedSidecarsTranscriptLogsAndIndexProperties() throws Exception {
        Path conversations = Files.createDirectories(home.resolve("conversations"));
        Path purgedDir = Files.createDirectories(conversations.resolve(".purged"));
        Files.writeString(purgedDir.resolve("s-old"), Instant.now().toString());
        Path sidecar = Files.writeString(conversations.resolve("s-old.progress.jsonl"), "{}\n");
        Path reminders = Files.writeString(conversations.resolve("s-old.reminders.json"), "[]");
        Path retired = Files.writeString(Files.createDirectories(conversations.resolve(".retired")).resolve("s-old"),
                ".trash/s-old/u1");
        Path index = Files.writeString(conversations.resolve("index.properties"),
                "s-old.created=2025-01-01\ns-keep.created=2026-11-29\n");
        String seg = "~" + java.util.HexFormat.of().formatHex("s-old".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path txLog = Files.createDirectories(home.resolve("logs/transcripts").resolve(seg));
        Files.writeString(txLog.resolve("cli.log"), "old transcript log\n");

        GcOptions opts = GcOptions.builder().kompileHome(home).trashGraceDays(7).build();
        GcResult res = new TrashPurgeGcTarget().run(opts, false);

        assertTrue(res.reclaimedBytes() > 0);
        assertFalse(Files.exists(sidecar));
        assertFalse(Files.exists(reminders));
        assertFalse(Files.exists(retired));
        assertFalse(Files.exists(txLog));
        String updatedIndex = Files.readString(index);
        assertFalse(updatedIndex.contains("s-old.created"));
        assertTrue(updatedIndex.contains("s-keep.created"));
    }

    @Test void logsGcHonorsExplicitKompileHomeAndGzipsLspAndCliLogs() throws Exception {
        Path logsRoot = Files.createDirectories(home.resolve("logs"));
        Path lspLog = Files.writeString(Files.createDirectories(logsRoot.resolve("lsp")).resolve("jdtls.log"),
                "lsp line\n".repeat(200));
        Path cliLog = Files.writeString(Files.createDirectories(logsRoot.resolve("cli")).resolve("cli.log"),
                "cli line\n".repeat(200));
        age(lspLog, 60);
        age(cliLog, 60);

        LogRetentionPolicy policy = new LogRetentionPolicy(Duration.ofDays(30), 2L * 1024 * 1024 * 1024,
                100, true, Duration.ofDays(90));
        RetentionSweeper.SweepResult sweep = RetentionSweeper.runNow(logsRoot.toFile(), policy);

        assertEquals(2, sweep.totalRetired());
        assertFalse(Files.exists(lspLog));
        assertFalse(Files.exists(cliLog));
        LogArchiver archiver = new LogArchiver(logsRoot.toFile());
        try (var walk = Files.walk(archiver.archiveRoot().toPath())) {
            long gzCount = walk.filter(p -> p.getFileName().toString().endsWith(".log.gz")).count();
            assertEquals(2, gzCount, "archived logs must be gzipped");
        }
    }

    @Test void toolInvocationDetailsWritesSingleCompressedBundleAndDeduplicatesRawOutput() throws Exception {
        ToolInvocationDetails store = new ToolInvocationDetails(home.resolve("tool-calls"));
        var ctx = new ToolInvocationContext("inv-gz", "sess-gz", "transcript-resolved", null,
                "req-1", null, null, "read", "read", "agent", "cli", 1000L);
        String body = "repeated line for compression test\n".repeat(200);
        store.request(ctx, "{\"path\":\"foo.java\"}");
        store.result(ctx, body, body, null);

        Path bundle = home.resolve("tool-calls/details/sess-gz/inv-gz.json.gz");
        assertTrue(Files.isRegularFile(bundle), "invocation must be written as a single .json.gz bundle");
        assertTrue(Files.size(bundle) < body.length() / 4, "gzip + dedup should shrink significantly");
        assertFalse(Files.exists(home.resolve("tool-calls/details/sess-gz/inv-gz")),
                "legacy 5-file directory must not be created");

        var read = store.read("sess-gz", "inv-gz");
        assertTrue(read.path("available").asBoolean());
        assertEquals(body, read.path("output").path("text").asText());
        assertEquals(body, read.path("rawOutput").path("text").asText());
    }

    @Test void toolJournalCompactorTrimsOversizedCombinedCatalog() throws Exception {
        Path toolCalls = Files.createDirectories(home.resolve("conversations/tool-calls"));
        Path combined = toolCalls.resolve("all-tool-calls.jsonl");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 500; i++) {
            sb.append("{\"id\":\"id-").append(i).append("\",\"sessionId\":\"s1\",\"toolName\":\"read\"}\n");
        }
        Files.writeString(combined, sb.toString());
        long before = Files.size(combined);
        long trimmed = ToolJournalCompactor.trimToNewestWholeLines(combined, 4096);
        assertTrue(trimmed > 0);
        assertTrue(Files.size(combined) <= 4096);
        assertTrue(Files.size(combined) < before);
        assertTrue(Files.readString(combined).contains("id-499"));
    }

    @Test void compressArchivesTargetCompressesAllPreExistingLegacyStoresLosslessly() throws Exception {
        // 1. Legacy 5-file tool-calls/details/<session>/<invocation>/
        Path conversations = Files.createDirectories(home.resolve("conversations"));
        Path legacyInv = Files.createDirectories(conversations.resolve("tool-calls/details/s1/inv-old"));
        String payload = "verbose tool output line\n".repeat(120);
        Files.writeString(legacyInv.resolve("context.json"), "{\"invocationId\":\"inv-old\",\"sessionId\":\"s1\"}");
        Files.writeString(legacyInv.resolve("arguments.txt"), "{\"path\":\"a.java\"}");
        Files.writeString(legacyInv.resolve("output.txt"), payload);
        Files.writeString(legacyInv.resolve("rawOutput.txt"), payload);

        // 2. Pre-existing uncompressed logs/archive/subprocesses/2026-10/run.log
        Path archivedLog = Files.writeString(
                Files.createDirectories(home.resolve("logs/archive/subprocesses/2026-10")).resolve("run.log"),
                "old subprocess log line\n".repeat(120));

        // 3. Idle (>24h) exited process-output log
        Path idleProcDir = Files.createDirectories(project.resolve(".kompile/process-output/exited-sess"));
        Path idleProcLog = Files.writeString(idleProcDir.resolve("proc-001.log"), "maven output\n".repeat(120));
        age(idleProcDir, 3);

        // 4. Idle (>24h) inactive logs/transcripts/<seg>/cli.log
        Path txDir = Files.createDirectories(home.resolve("logs/transcripts/22222222-2222-2222-2222-222222222222"));
        Path cliLog = Files.writeString(txDir.resolve("cli.log"), "cli transcript log\n".repeat(120));
        age(txDir, 3);

        // 5. Snapshot dirs in memory-backups/, enforcer-archive/, and <home>/archive/
        Path memBackup = Files.createDirectories(home.resolve("memory-backups/compaction-20261001"));
        Files.writeString(memBackup.resolve("MEMORY.md"), "memory snapshot\n".repeat(100));
        age(memBackup, 3);

        Path enforcerDir = Files.createDirectories(project.resolve(".kompile/enforcer-archive/old-enforcer"));
        Files.writeString(enforcerDir.resolve("diff.patch"), "+added line\n".repeat(100));
        age(enforcerDir, 3);

        Path homeArchDir = Files.createDirectories(home.resolve("archive/2026-10-05"));
        Files.writeString(homeArchDir.resolve("notes.txt"), "archived note\n".repeat(100));
        age(homeArchDir, 3);

        GcOptions opts = GcOptions.builder().kompileHome(home).workingDirectory(project)
                .currentSessionId("active-now").build();
        CompressArchivesGcTarget target = new CompressArchivesGcTarget();

        GcResult dry = target.run(opts, true);
        assertEquals(List.of(), dry.failures());
        assertTrue(dry.items() >= 7, "dry run must detect all 7 pre-existing targets: " + dry.notes());
        assertTrue(Files.isDirectory(legacyInv), "dry run must not touch files");

        GcResult applied = target.run(opts, false);
        assertEquals(List.of(), applied.failures(), applied.failures().toString());
        assertTrue(applied.reclaimedBytes() > 0, "compression must reclaim bytes");

        // Verify legacy details migrated cleanly and still readable via ToolInvocationDetails API
        assertFalse(Files.exists(legacyInv), "legacy 5-file dir removed after verified bundle");
        Path bundle = conversations.resolve("tool-calls/details/s1/inv-old.json.gz");
        assertTrue(Files.isRegularFile(bundle));
        ToolInvocationDetails details = new ToolInvocationDetails(conversations.resolve("tool-calls"));
        var readBack = details.read("s1", "inv-old");
        assertTrue(readBack.path("available").asBoolean());
        assertEquals(payload, readBack.path("output").path("text").asText());
        assertEquals(payload, readBack.path("rawOutput").path("text").asText());

        // Verify logs/archive, process-output, transcript cli.log, and snapshot tar.gz
        assertFalse(Files.exists(archivedLog));
        assertTrue(Files.isRegularFile(archivedLog.resolveSibling("run.log.gz")));
        assertFalse(Files.exists(idleProcLog));
        assertTrue(Files.isRegularFile(idleProcLog.resolveSibling("proc-001.log.gz")));
        assertFalse(Files.exists(cliLog));
        try (var txFiles = Files.list(txDir)) {
            assertTrue(txFiles.anyMatch(p -> p.getFileName().toString().endsWith(".log.gz")),
                    "inactive cli.log must be rotated to .log.gz");
        }
        assertFalse(Files.exists(memBackup));
        assertTrue(Files.isRegularFile(home.resolve("memory-backups/compaction-20261001.tar.gz")));
        assertFalse(Files.exists(enforcerDir));
        assertTrue(Files.isRegularFile(project.resolve(".kompile/enforcer-archive/old-enforcer.tar.gz")));
        assertFalse(Files.exists(homeArchDir));
        assertTrue(Files.isRegularFile(home.resolve("archive/2026-10-05.tar.gz")));
    }

    @Test void auxiliaryStoresGcPrunesLibJarBackupsKeepingNewestNPerArtifact() throws Exception {
        Path libBackups = Files.createDirectories(home.resolve("backups/lib"));
        for (int i = 1; i <= 4; i++) {
            Path cliBak = Files.writeString(libBackups.resolve("kompile-cli.jar.bak-2026110" + i + "-000000"),
                    "jar-v" + i);
            age(cliBak, 10 - i);
        }
        Path chatBak = Files.writeString(libBackups.resolve("kompile-chat.jar.bak-20261101-000000"), "chat-v1");
        age(chatBak, 9);

        GcOptions opts = GcOptions.builder().kompileHome(home).libBackupsKeep(2).build();
        GcResult res = new AuxiliaryStoresGcTarget().run(opts, false);

        assertEquals(List.of(), res.failures());
        assertFalse(Files.exists(libBackups.resolve("kompile-cli.jar.bak-20261101-000000")));
        assertFalse(Files.exists(libBackups.resolve("kompile-cli.jar.bak-20261102-000000")));
        assertTrue(Files.isRegularFile(libBackups.resolve("kompile-cli.jar.bak-20261103-000000")));
        assertTrue(Files.isRegularFile(libBackups.resolve("kompile-cli.jar.bak-20261104-000000")));
        assertTrue(Files.isRegularFile(chatBak), "single backup for kompile-chat.jar must be kept");
    }
}
