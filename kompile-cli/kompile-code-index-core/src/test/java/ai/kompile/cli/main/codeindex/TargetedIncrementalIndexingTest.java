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
 * limitations under the License.
 */

package ai.kompile.cli.main.codeindex;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the memory/storage optimizations in {@code kompile-code-index-core}:
 * <ul>
 *   <li>Dead per-file {@code files/*.json} shards are not written by default.</li>
 *   <li>{@link LocalCodeIndexer#indexChangedFiles} updates/deletes only touched paths using
 *       SQLite {@code file_status} without rewriting {@code fingerprints.json}.</li>
 *   <li>Parallel parsing uses a bounded in-flight window and emits progress callbacks.</li>
 * </ul>
 */
class TargetedIncrementalIndexingTest {

    @TempDir Path repo;
    @TempDir Path fakeHome;

    private String previousHome;
    private String projectId;

    @BeforeEach
    void setUp() {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", fakeHome.toAbsolutePath().toString());
        projectId = "targeted-inc-" + UUID.randomUUID();
    }

    @AfterEach
    void tearDown() throws IOException {
        Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
        IndexMaintenance.invalidate(indexDir);
        if (Files.exists(indexDir)) {
            try (var walk = Files.walk(indexDir)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
        if (previousHome != null) System.setProperty("user.home", previousHome);
    }

    private static PrintStream silent() {
        return new PrintStream(OutputStream.nullOutputStream());
    }

    @Test
    void defaultIndexSkipsDeadJsonShardsAndReportsProgress() throws Exception {
        for (int i = 0; i < 15; i++) {
            Files.writeString(repo.resolve("Class" + i + ".java"),
                    "public class Class" + i + " { public void run" + i + "() {} }\n");
        }

        List<int[]> progressEvents = new ArrayList<>();
        LocalCodeIndexer indexer = new LocalCodeIndexer();
        LocalCodeIndexer.IndexResult result = indexer.index(
                repo, projectId, null, null, false, silent(),
                (done, total) -> progressEvents.add(new int[] { done, total }));

        assertEquals(15, result.filesProcessed());
        assertFalse(Files.exists(LocalCodeIndexer.getIndexDir(projectId).resolve("files")),
                "files/*.json shards should not be created by default");
        assertFalse(progressEvents.isEmpty(), "progress listener should be invoked");
        assertEquals(15, progressEvents.get(progressEvents.size() - 1)[0]);
        assertEquals(15, progressEvents.get(progressEvents.size() - 1)[1]);
        assertTrue(LocalCodeIndexer.maxInFlightParseFiles(16) <= 32);
    }

    @Test
    void indexChangedFilesUpdatesCreatesAndDeletesWithoutRewritingFingerprintsJson() throws Exception {
        Path alpha = repo.resolve("Alpha.java");
        Path beta = repo.resolve("Beta.java");
        Files.writeString(alpha, "public class Alpha { public void oldMethod() {} }\n");
        Files.writeString(beta, "public class Beta { public void keepMe() {} }\n");

        LocalCodeIndexer indexer = new LocalCodeIndexer();
        indexer.index(repo, projectId, null, null, silent());

        Path fpFile = LocalCodeIndexer.getIndexDir(projectId).resolve(IndexFileStore.FINGERPRINTS_FILE);
        long fpMtimeBefore = Files.getLastModifiedTime(fpFile).toMillis();

        // Modify Alpha, create Gamma, delete Beta
        Thread.sleep(20);
        Files.writeString(alpha, "public class Alpha { public void renamedMethod() {} }\n");
        Path gamma = repo.resolve("Gamma.java");
        Files.writeString(gamma, "public class Gamma { public void freshMethod() {} }\n");
        Files.delete(beta);

        LocalCodeIndexer.IndexResult updated = indexer.indexChangedFiles(
                repo, projectId, List.of(alpha, gamma, beta), silent());

        assertEquals(2, updated.filesProcessed());
        assertEquals(1, updated.filesDeleted());
        assertEquals(fpMtimeBefore, Files.getLastModifiedTime(fpFile).toMillis(),
                "targeted incremental update must not rewrite fingerprints.json");

        assertFalse(indexer.search(projectId, "renamedMethod", null, 10).isEmpty());
        assertFalse(indexer.search(projectId, "freshMethod", null, 10).isEmpty());
        assertTrue(indexer.search(projectId, "oldMethod", null, 10).isEmpty());
        assertTrue(indexer.search(projectId, "keepMe", null, 10).isEmpty());

        // Subsequent peer call for the same unchanged files is a <1ms no-op via SQLite file_status.
        LocalCodeIndexer.IndexResult noop = indexer.indexChangedFiles(
                repo, projectId, List.of(alpha, gamma), silent());
        assertEquals(2, noop.filesSkipped());
        assertEquals(0, noop.filesDeleted());

        // Full refreshRecordedScope sees SQLite file_status as authoritative and skips all unchanged files.
        LocalCodeIndexer.IndexResult fullCheck = indexer.refreshRecordedScope(repo, projectId, silent());
        assertEquals(2, fullCheck.filesSkipped());
        assertEquals(0, fullCheck.filesDeleted());

        try (IndexDatabase db = IndexDatabase.openReadOnly(LocalCodeIndexer.getIndexDir(projectId))) {
            Map<String, IndexFileStore.FileFingerprint> fps = db.getFileFingerprints(List.of("Alpha.java", "Gamma.java"));
            assertEquals(2, fps.size());
        }
    }
}
