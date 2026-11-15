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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_DELETE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Build output under watched directories must not start index passes: the watcher used to
 * run a full-scope refresh every few seconds for the whole duration of a native build.
 */
class IndexFileWatcherRefreshTriggerTest {

    @TempDir Path root;

    @Test
    void onlyFilesTheIndexReadsStartARefresh() throws Exception {
        Path source = Files.writeString(root.resolve("A.java"), "final class A {}\n");
        Path object = Files.writeString(root.resolve("A.o"), "");
        Path log = Files.writeString(root.resolve("build.log"), "");
        Path descriptor = Files.writeString(root.resolve("kompile.project.json"), "{}");

        assertTrue(IndexFileWatcher.startsRefresh(ENTRY_MODIFY, source));
        assertTrue(IndexFileWatcher.startsRefresh(ENTRY_CREATE, source));
        assertFalse(IndexFileWatcher.startsRefresh(ENTRY_MODIFY, object));
        assertFalse(IndexFileWatcher.startsRefresh(ENTRY_MODIFY, log));
        assertFalse(IndexFileWatcher.startsRefresh(ENTRY_MODIFY, descriptor));
    }

    @Test
    void deletionsCountForSourcesAndPossibleDirectories() {
        assertTrue(IndexFileWatcher.startsRefresh(ENTRY_DELETE, root.resolve("Gone.java")));
        assertTrue(IndexFileWatcher.startsRefresh(ENTRY_DELETE, root.resolve("src")), "may have held sources");
        assertFalse(IndexFileWatcher.startsRefresh(ENTRY_DELETE, root.resolve("gone.o")));
    }

    @Test
    void theWatcherSharesTheIndexWalksDirectoryPruning() throws Exception {
        Files.createDirectories(root.resolve(".git"));
        Files.createDirectories(root.resolve("libnd4j/blasbuild/cpu"));
        Files.writeString(root.resolve("libnd4j/.gitignore"), "blasbuild\n");
        SourceTreeFilter tree = new SourceTreeFilter(root);

        assertTrue(tree.skipsDirectory(root.resolve("libnd4j/blasbuild")));
        assertTrue(tree.skipsDirectory(root.resolve("x/target")));
        assertTrue(tree.skipsDirectory(root.resolve("data/graph")));
        assertFalse(tree.skipsDirectory(root.resolve("libnd4j")));
        assertFalse(tree.skipsDirectory(root));
    }
}
