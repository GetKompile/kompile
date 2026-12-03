package ai.kompile.cli.mcp.stdio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** E3 worker pool + E4 review cap: the pre-dispatch gate. */
class DispatchGateTest {

    @TempDir
    Path workDir;

    // ── E3: worker pool ──────────────────────────────────────────────────

    @Test
    void unknownTaskPassesThePoolGate() {
        DispatchGate.Decision decision = DispatchGate.check(workDir,
                new DispatchGate.Dispatch("mlx-fix", null, null, false, "prompt"));
        assertTrue(decision.allowed());
        assertNull(decision.promptGuidance());
    }

    @Test
    void leanIdleSessionIsDeniedWithResumeAdvice() {
        WorkerPoolRegistry.put(workDir, "mlx-fix", new WorkerPoolRegistry.Entry(
                "subagent-abc-1234", "kompile", 87_000, WorkerPoolRegistry.Entry.STATUS_IDLE,
                Instant.now().toString()));
        DispatchGate.Decision decision = DispatchGate.check(workDir,
                new DispatchGate.Dispatch("mlx-fix", null, null, false, "prompt"));
        assertFalse(decision.allowed());
        assertTrue(decision.denyMessage().contains("POOL:"));
        assertTrue(decision.denyMessage().contains("subagent_resume"));
        assertTrue(decision.denyMessage().contains("subagent-abc-1234"));
    }

    @Test
    void freshSessionIsTheOneShotPoolOverride() {
        WorkerPoolRegistry.put(workDir, "mlx-fix", new WorkerPoolRegistry.Entry(
                "subagent-abc-1234", "kompile", 87_000, WorkerPoolRegistry.Entry.STATUS_IDLE,
                Instant.now().toString()));
        DispatchGate.Decision decision = DispatchGate.check(workDir,
                new DispatchGate.Dispatch("mlx-fix", null, null, true, "prompt"));
        assertTrue(decision.allowed());
    }

    @Test
    void fatSessionAllowsFreshDispatchWithReportGuidance() {
        WorkerPoolRegistry.put(workDir, "mlx-fix", new WorkerPoolRegistry.Entry(
                "subagent-abc-1234", "kompile", 207_000, WorkerPoolRegistry.Entry.STATUS_IDLE,
                Instant.now().toString()));
        DispatchGate.Decision decision = DispatchGate.check(workDir,
                new DispatchGate.Dispatch("mlx-fix", null, null, false, "prompt"));
        assertTrue(decision.allowed());
        assertNotNull(decision.promptGuidance());
        assertTrue(decision.promptGuidance().contains("prior report file"));
    }

    @Test
    void runningEntryDoesNotBlockDispatch() {
        WorkerPoolRegistry.put(workDir, "mlx-fix", new WorkerPoolRegistry.Entry(
                "subagent-abc-1234", "kompile", 20_000, WorkerPoolRegistry.Entry.STATUS_RUNNING,
                Instant.now().toString()));
        assertTrue(DispatchGate.check(workDir,
                new DispatchGate.Dispatch("mlx-fix", null, null, false, "prompt")).allowed());
    }

    @Test
    void poolRoundTripsThroughDisk() {
        WorkerPoolRegistry.put(workDir, "c2-review", new WorkerPoolRegistry.Entry(
                "subagent-x-9f3a", "claude", 42_000, WorkerPoolRegistry.Entry.STATUS_EXITED,
                Instant.now().toString()));
        Map<String, WorkerPoolRegistry.Entry> loaded = WorkerPoolRegistry.load(workDir);
        assertEquals("subagent-x-9f3a", loaded.get("c2-review").sessionId());
        assertEquals(42_000, loaded.get("c2-review").lastCtxTok());
        assertEquals("claude", loaded.get("c2-review").agentName());
    }

    @Test
    void lastCtxParsesUsageSnapshotJson() {
        assertEquals(207_000, WorkerPoolRegistry.lastCtxFromUsageJson(
                "{\"input_tokens\":\"1000\",\"context_tokens\":\"207000\"}"));
        assertEquals(51_000, WorkerPoolRegistry.lastCtxFromUsageJson(
                "{\"input_tokens\":\"1000\",\"cache_read_tokens\":\"51000\"}"));
        assertEquals(0, WorkerPoolRegistry.lastCtxFromUsageJson(null));
        assertEquals(0, WorkerPoolRegistry.lastCtxFromUsageJson("{}"));
    }

    // ── E4: review markers + ledger ──────────────────────────────────────

    @Test
    void reviewMarkerDetection() {
        assertTrue(DispatchGate.isReview("rv-vulkan-double", null, null));
        assertTrue(DispatchGate.isReview("review-cleanups", null, null));
        assertTrue(DispatchGate.isReview(null, "dl4j-reviewer", null));
        assertTrue(DispatchGate.isReview(null, null, "review"));
        assertFalse(DispatchGate.isReview("mlx-fix", null, null));
        assertFalse(DispatchGate.isReview(null, null, null));
        assertTrue(DispatchGate.isRework("fx-vulkan-double"));
        assertFalse(DispatchGate.isRework("rv-vulkan-double"));
    }

    @Test
    void scopeKeyIsTheTaskIdClusterPrefix() {
        assertEquals("rv", DispatchGate.scopeKey("rv-vulkan-double"));
        assertEquals("mlx", DispatchGate.scopeKey("mlx-shape-fix"));
        assertEquals("single", DispatchGate.scopeKey("single"));
        assertEquals("", DispatchGate.scopeKey(" "));
    }

    @Test
    void reviewCapDeniesThirdRoundOnUnchangedFiles() throws Exception {
        Path scopeFile = workDir.resolve("Foo.java");
        Files.writeString(scopeFile, "class Foo {}");
        writeLockFile(workDir, scopeFile.toAbsolutePath().toString());
        // Round 1 and 2 are free.
        assertTrue(DispatchGate.check(workDir, review("rv-vk")).allowed());
        assertTrue(DispatchGate.check(workDir, review("rv-vk")).allowed());
        // Round 3 over an unchanged fileset: denied with the cap message.
        DispatchGate.Decision denied = DispatchGate.check(workDir, review("rv-vk"));
        assertFalse(denied.allowed());
        assertTrue(denied.denyMessage().contains("REVIEW CAP (2)"));
        assertTrue(denied.denyMessage().contains("rv")); // the scope key
        // A verify-after-fix round is allowed once the file actually changed.
        // Set strictly after the last review timestamp (filesystems truncate mtime).
        Files.setLastModifiedTime(scopeFile,
                java.nio.file.attribute.FileTime.from(Instant.now().plusSeconds(2)));
        assertTrue(DispatchGate.check(workDir, review("rv-vk")).allowed());
    }

    @Test
    void changedFilesetReopensTheCap() throws Exception {
        Path scopeFile = workDir.resolve("Foo.java");
        Files.writeString(scopeFile, "class Foo {}");
        writeLockFile(workDir, scopeFile.toAbsolutePath().toString());
        assertTrue(DispatchGate.check(workDir, review("vk")).allowed());
        assertTrue(DispatchGate.check(workDir, review("vk")).allowed());
        assertFalse(DispatchGate.check(workDir, review("vk")).allowed());
        // The fix wave locks a NEW file: the scope's fileset changed, so round 4 passes.
        Path barFile = workDir.resolve("Bar.java");
        Files.writeString(barFile, "class Bar {}");
        writeLockFile(workDir, barFile.toAbsolutePath().toString());
        assertTrue(DispatchGate.check(workDir, review("vk")).allowed());
    }

    @Test
    void reworkDispatchesMirrorTheLedger() throws Exception {
        Path scopeFile = workDir.resolve("Foo.java");
        Files.writeString(scopeFile, "class Foo {}");
        writeLockFile(workDir, scopeFile.toAbsolutePath().toString());
        assertTrue(DispatchGate.check(workDir, rework("fx-vk")).allowed());
        assertTrue(DispatchGate.check(workDir, rework("fx-vk")).allowed());
        DispatchGate.Decision denied = DispatchGate.check(workDir, rework("fx-vk"));
        assertFalse(denied.allowed());
        assertTrue(denied.denyMessage().contains("REVIEW CAP (2)"));
    }

    private static DispatchGate.Dispatch review(String taskKey) {
        return new DispatchGate.Dispatch(taskKey, "dl4j-reviewer", null, false, "prompt");
    }

    private static DispatchGate.Dispatch rework(String taskKey) {
        return new DispatchGate.Dispatch(taskKey, null, null, false, "prompt");
    }

    private static Path writeLockFile(Path workDir, String absolutePath) throws Exception {
        Path editsDir = workDir.resolve(".kompile").resolve("coordination").resolve("edits");
        Files.createDirectories(editsDir);
        // Same naming as the edit coordinator: edits/<lockId>.lock.json.
        Path lock = editsDir.resolve(Math.abs(absolutePath.hashCode()) + "-lock.lock.json");
        Files.writeString(lock, "{\"lockId\":\"l1\",\"absolutePath\":\"" + absolutePath
                + "\",\"ownerAgent\":\"worker\"}");
        return lock;
    }

    @Test
    void gateSurvivesACorruptLedger() throws Exception {
        Path ledger = ReviewLedger.path(workDir);
        Files.createDirectories(ledger.getParent());
        Files.writeString(ledger, "not json at all {{{");
        assertTrue(DispatchGate.check(workDir, review("vk")).allowed());
    }
}
