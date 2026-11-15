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

package ai.kompile.cli.main.chat.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Git applies a nested .gitignore to its own subtree; the tree filter must too. */
class GitignoreTreeTest {

    @TempDir Path repo;

    @Test
    void nestedRulesPruneOnlyTheirOwnSubtree() throws Exception {
        Files.createDirectories(repo.resolve(".git"));
        Files.writeString(repo.resolve(".gitignore"), "target/\n");
        Files.createDirectories(repo.resolve("libnd4j"));
        Files.writeString(repo.resolve("libnd4j/.gitignore"), "blasbuild\n/preprocessed/\n*.so\n");
        SearchExclusions.GitignoreTree tree = new SearchExclusions.GitignoreTree(repo);

        assertTrue(tree.isIgnoredDir(repo.resolve("libnd4j/blasbuild")));
        assertTrue(tree.isIgnoredDir(repo.resolve("libnd4j/a/b/blasbuild")), "bare names match at any depth below");
        assertFalse(tree.isIgnoredDir(repo.resolve("other/blasbuild")), "a sibling subtree keeps it");
        assertTrue(tree.isIgnoredDir(repo.resolve("libnd4j/preprocessed")));
        assertFalse(tree.isIgnoredDir(repo.resolve("libnd4j/a/preprocessed")), "anchored to libnd4j/");
        assertTrue(tree.isIgnoredDir(repo.resolve("x/target")), "the repository's own rules still apply");
        assertFalse(tree.isIgnoredDir(repo.resolve("libnd4j/include")));
    }

    @Test
    void rootAndPathsOutsideItAreNeverIgnored() throws Exception {
        Files.writeString(repo.resolve(".gitignore"), "*\n");
        Path project = Files.createDirectories(repo.resolve("project"));
        Files.writeString(project.resolve(".gitignore"), "project\n");
        SearchExclusions.GitignoreTree tree = new SearchExclusions.GitignoreTree(project);

        assertFalse(tree.isIgnoredDir(project));
        assertFalse(tree.isIgnoredDir(repo.resolve("elsewhere")));
    }
}
