package ai.kompile.cli.main.coordination;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** E10: memoized green runs of pure verification scripts. */
class VerificationLedgerTest {

    @TempDir
    Path workDir;

    @Test
    void greenRunIsServedUntilAnInputChanges() throws Exception {
        Path checked = workDir.resolve("Kernels.cu");
        Files.writeString(checked, "int main() {}");
        Map<String, String> inputs = Map.of(checked.toString(), fingerprint(checked));

        VerificationLedger.record(workDir, "syntax-check", "content-hash",
                List.of(checked.toString()), inputs, 0, "OK", 1024);

        VerificationLedger.Cached hit = VerificationLedger.lookup(workDir, "syntax-check",
                "content-hash", List.of(checked.toString()), inputs, 3600);
        assertTrue(hit.hit());
        assertEquals(0, hit.exitCode());
        assertEquals("OK", hit.output());
        assertEquals(1, hit.priorRuns());
        assertTrue(VerificationLedger.marker(hit).contains("[cached]"));

        // The checked file changed: the verdict is stale and must be a miss.
        // lookup() compares the caller's CURRENT fingerprints (as ScriptTool does
        // with a fresh fileInputFingerprints scan) — a stale map proves nothing.
        Files.writeString(checked, "int main() { return 1; }");
        assertFalse(VerificationLedger.lookup(workDir, "syntax-check", "content-hash",
                List.of(checked.toString()), Map.of(checked.toString(), fingerprint(checked)),
                3600).hit());
    }

    @Test
    void failedRunsAreNeverMemoized() {
        VerificationLedger.record(workDir, "gate", "content-hash", List.of(),
                Map.of(), 3, "boom", 1024);
        assertFalse(VerificationLedger.lookup(workDir, "gate", "content-hash",
                List.of(), Map.of(), 3600).hit());
    }

    @Test
    void editedScriptSourceInvalidatesEntries() {
        VerificationLedger.record(workDir, "gate", "old-script-hash", List.of(),
                Map.of(), 0, "OK", 1024);
        assertFalse(VerificationLedger.lookup(workDir, "gate", "new-script-hash",
                List.of(), Map.of(), 3600).hit());
    }

    @Test
    void differentArgsAreDifferentCacheEntries() {
        VerificationLedger.record(workDir, "gate", "hash", List.of("a.cu"),
                Map.of(), 0, "OK-a", 1024);
        assertFalse(VerificationLedger.lookup(workDir, "gate", "hash",
                List.of("b.cu"), Map.of(), 3600).hit());
        assertTrue(VerificationLedger.lookup(workDir, "gate", "hash",
                List.of("a.cu"), Map.of(), 3600).hit());
    }

    @Test
    void entriesExpireAfterTheTtl() {
        VerificationLedger.record(workDir, "gate", "hash", List.of(), Map.of(), 0, "OK", 1024);
        // TTL 0 seconds: already expired unless the clock stopped.
        try {
            Thread.sleep(1100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertFalse(VerificationLedger.lookup(workDir, "gate", "hash",
                List.of(), Map.of(), 0).hit());
    }

    @Test
    void priorRunCountGrowsOnReRecord() {
        VerificationLedger.record(workDir, "gate", "hash", List.of(), Map.of(), 0, "OK", 1024);
        VerificationLedger.record(workDir, "gate", "hash", List.of(), Map.of(), 0, "OK", 1024);
        assertEquals(2, VerificationLedger.lookup(workDir, "gate", "hash",
                List.of(), Map.of(), 3600).priorRuns());
    }

    @Test
    void outputIsCappedToProtectTheStore() {
        VerificationLedger.record(workDir, "gate", "hash", List.of(), Map.of(), 0,
                "x".repeat(100_000), 8 * 1024);
        assertEquals(8 * 1024, VerificationLedger.lookup(workDir, "gate", "hash",
                List.of(), Map.of(), 3600).output().length());
    }

    @Test
    void brokenStoreDegradesToMiss() throws Exception {
        Path store = VerificationLedger.path(workDir);
        Files.createDirectories(store.getParent());
        Files.writeString(store, "not json {{{");
        assertFalse(VerificationLedger.lookup(workDir, "gate", "hash",
                List.of(), Map.of(), 3600).hit());
    }

    @Test
    void contentHashDistinguishesSources() {
        assertNotEquals(VerificationLedger.hashScriptContent("a"), VerificationLedger.hashScriptContent("b"));
        assertEquals(VerificationLedger.hashScriptContent("a"), VerificationLedger.hashScriptContent("a"));
    }

    @Test
    void cacheKeyIsOrderInsensitiveOverFileInputs() {
        String one = VerificationLedgerHelper.key("gate", "hash", List.of("x"),
                Map.of("a", "1", "b", "2"));
        String two = VerificationLedgerHelper.key("gate", "hash", List.of("x"),
                Map.of("b", "2", "a", "1"));
        assertEquals(one, two);
    }

    private static String fingerprint(Path file) throws Exception {
        return Files.size(file) + ":" + Files.getLastModifiedTime(file).toMillis();
    }

    /** Package bridge so the test can exercise the stable key derivation. */
    private static final class VerificationLedgerHelper {
        static String key(String script, String hash, List<String> args, Map<String, String> inputs) {
            return VerificationLedger.key(script, hash, args, inputs);
        }
    }
}
