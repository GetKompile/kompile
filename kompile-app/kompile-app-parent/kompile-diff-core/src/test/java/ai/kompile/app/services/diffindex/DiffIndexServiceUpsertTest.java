package ai.kompile.app.services.diffindex;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Directly produced entries (draft revisions/applies) and their cross-process visibility. */
class DiffIndexServiceUpsertTest {

    @TempDir Path directory;

    private static DiffIndexEntry entry(String id, String model) {
        return DiffIndexEntry.builder()
                .id(id).agent("worker").source("kompile-draft").sessionId("s1")
                .filePath("/p/a.txt").toolName("draft").diffType("draft")
                .oldString("a\n").newString("b\n").unifiedDiff("--- a/a.txt\n+++ b/a.txt\n-a\n+b\n")
                .timestamp("2026-11-18T05:00:00Z").linesAdded(1).linesRemoved(1)
                .model(model).draftId("d1").commitId("c1")
                .build();
    }

    @Test
    void upsertPersistsAndIsIdempotent() throws Exception {
        DiffIndexService service = new DiffIndexService(directory);
        service.init();

        assertEquals(1, service.upsertEntries(List.of(entry("e1", "sonnet"))));
        assertEquals(0, service.upsertEntries(List.of(entry("e1", "sonnet"))), "same entry again is a no-op");
        assertEquals(1, service.upsertEntries(List.of(entry("e1", "opus"))), "a changed entry is rewritten");

        assertEquals("opus", service.get("e1").getModel());
        try (Stream<Path> files = Files.list(directory)) {
            List<String> names = files.map(p -> p.getFileName().toString()).toList();
            assertEquals(List.of("e1.json"),
                    names.stream().filter(n -> !n.startsWith("_catalog.")).toList(),
                    "write-then-rename leaves no partial files");
            assertFalse(names.stream().anyMatch(n -> n.endsWith(".partial") || n.endsWith(".tmp")),
                    "no temporary or partial files remain in index directory");
        }
    }

    @Test
    void anotherInstanceSeesDirectEntriesAfterRescan() throws Exception {
        DiffIndexService reader = new DiffIndexService(directory);
        reader.init();
        DiffIndexService writer = new DiffIndexService(directory);
        writer.upsertEntries(List.of(entry("e2", "sonnet")));

        assertNull(reader.get("e2"), "not visible before the rescan");
        reader.loadNewFromDisk();
        DiffIndexEntry seen = reader.get("e2");
        assertNotNull(seen);
        assertEquals("sonnet", seen.getModel());
        assertEquals("d1", seen.getDraftId());
        assertEquals("c1", seen.getCommitId());
        @SuppressWarnings("unchecked")
        Map<String, Long> byModel = (Map<String, Long>) reader.getStats().get("byModel");
        assertEquals(1L, byModel.get("sonnet"));
    }

    @Test
    void entriesWithoutIdsAreRejected() {
        DiffIndexService service = new DiffIndexService(directory);
        assertThrows(IllegalArgumentException.class, () -> service.upsertEntries(List.of(entry(" ", "m"))));
        assertFalse(Files.exists(directory.resolve(" .json")));
    }

    @Test
    void diskBackedIndexRetainsOnlyMetadataInMemoryAndHydratesOnDemand() throws Exception {
        DiffIndexService writer = new DiffIndexService(directory);
        writer.init();
        DiffIndexEntry large = DiffIndexEntry.builder()
                .id("e-large").agent("codex").source("codex").sessionId("s-large")
                .projectDirectory("/p").filePath("/p/Big.java").toolName("edit").diffType("edit")
                .oldString("before needle token").newString("after needle token")
                .unifiedDiff("--- a/Big.java\n+++ b/Big.java\n-before needle token\n+after needle token\n")
                .timestamp("2026-11-28T05:00:00Z").linesAdded(1).linesRemoved(1)
                .build();
        assertEquals(1, writer.upsertEntries(List.of(large)));
        assertNull(writer.entries.get("e-large").getOldString(), "upsert must not retain payload in RAM map");
        assertNull(writer.entries.get("e-large").getNewString());
        assertNull(writer.entries.get("e-large").getUnifiedDiff());

        DiffIndexService reader = new DiffIndexService(directory);
        reader.init();
        DiffIndexEntry raw = reader.entries.get("e-large");
        assertNotNull(raw);
        assertNull(raw.getOldString(), "disk reload must keep metadata only in RAM map");
        assertNull(raw.getNewString());
        assertNull(raw.getUnifiedDiff());

        DiffIndexEntry hydrated = reader.get("e-large");
        assertEquals("before needle token", hydrated.getOldString());
        assertEquals("after needle token", hydrated.getNewString());
        assertEquals(large.getUnifiedDiff(), hydrated.getUnifiedDiff());

        List<DiffIndexEntry> found = reader.search(null, null, null, "needle token", null, null, null, 10);
        assertEquals(1, found.size());
        assertEquals("e-large", found.get(0).getId());
        assertEquals("after needle token", found.get(0).getNewString());

        List<DiffIndexEntry> session = reader.sessionEntries("s-large");
        assertEquals(1, session.size());
        assertEquals("before needle token", session.get(0).getOldString());
    }
}
