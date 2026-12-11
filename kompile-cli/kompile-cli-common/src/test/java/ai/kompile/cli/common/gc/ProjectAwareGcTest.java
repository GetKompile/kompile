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

package ai.kompile.cli.common.gc;

import ai.kompile.cli.common.ChatWorkspaceStore;
import org.junit.jupiter.api.BeforeEach;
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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Disk reporting and gc cover every known project's {@code .kompile}, not only the Kompile home. */
class ProjectAwareGcTest {

    @TempDir Path root;

    private Path home;
    private Path projectA;
    private Path projectB;

    @BeforeEach
    void setUp() throws IOException {
        home = Files.createDirectories(root.resolve("user/.kompile"));
        projectA = Files.createDirectories(root.resolve("work/a/.kompile")).getParent().toRealPath();
        projectB = Files.createDirectories(root.resolve("work/b/.kompile")).getParent().toRealPath();
    }

    private void register(Path... projects) throws IOException {
        ChatWorkspaceStore store = new ChatWorkspaceStore(home.resolve(KnownProjects.WORKSPACE_FILE));
        for (Path project : projects) store.register(project);
    }

    private static void age(Path path, int days) throws IOException {
        FileTime time = FileTime.from(Instant.now().minus(Duration.ofDays(days)));
        try (var walk = Files.walk(path)) {
            for (Path p : walk.toList()) Files.setAttribute(p, "basic:lastModifiedTime", time, NOFOLLOW_LINKS);
        }
    }

    @Test
    void knownProjectsListsTheCurrentThenRegisteredProjectsOnceAndSkipsUnqualifiedOnes() throws IOException {
        Path noStore = Files.createDirectories(root.resolve("work/plain"));
        Path vanished = Files.createDirectories(root.resolve("work/gone/.kompile")).getParent();
        register(projectB, projectA, noStore, vanished);
        Files.delete(vanished.resolve(".kompile"));
        Files.delete(vanished);

        assertEquals(List.of(projectA, projectB), KnownProjects.roots(home, projectA));
        assertEquals(List.of(projectB, projectA), KnownProjects.roots(home, null));
    }

    @Test
    void aProjectWhoseKompileDirIsTheHomeIsNotAProjectStore() throws IOException {
        Path userDir = home.getParent();
        assertEquals(List.of(), KnownProjects.roots(home, userDir));
    }

    @Test
    void aSymlinkedWorkingDirectoryAndItsRealPathAreOneProjectRoot() throws IOException {
        register(projectB);
        Path link = Files.createSymbolicLink(root.resolve("link-a"), projectA);
        GcOptions options = GcOptions.builder()
                .kompileHome(home)
                .workingDirectory(link)
                .projectDirectories(KnownProjects.roots(home, link))
                .build();
        assertEquals(List.of(link, projectB), options.projectRoots(),
                "the working directory keeps its spelling; its real path from KnownProjects is not added again");
    }

    @Test
    void readingWithoutAWorkspaceFileCreatesNothing() throws IOException {
        assertEquals(List.of(projectA), KnownProjects.roots(home, projectA));
        try (var children = Files.list(home)) {
            assertEquals(0, children.count(), "no workspace file or lock may be created");
        }
    }

    @Test
    void projectsTargetReportsEveryKnownProjectAndDeletesNothing() throws IOException {
        register(projectB);
        Path draft = Files.writeString(Files.createDirectories(projectA.resolve(".kompile/drafts.git")).resolve("HEAD"),
                "d".repeat(100));
        Path review = Files.writeString(Files.createDirectories(projectA.resolve(".kompile/code-reviews")).resolve("r.json"),
                "r".repeat(10));
        Path cached = Files.writeString(Files.createDirectories(projectB.resolve(".kompile/cache/github")).resolve("blob"),
                "c".repeat(50));
        GcOptions options = GcOptions.builder().kompileHome(home).workingDirectory(projectA).build();

        GcResult result = new ProjectStoresGcTarget().run(options, false);

        assertEquals(160, result.scannedBytes());
        assertEquals(0, result.reclaimedBytes());
        String notes = String.join("\n", result.notes());
        assertTrue(notes.contains(projectA + "/.kompile"), notes);
        assertTrue(notes.contains(projectB + "/.kompile"), notes);
        assertTrue(notes.contains("drafts.git"), notes);
        assertTrue(notes.contains("cache"), notes);
        assertTrue(Files.exists(draft) && Files.exists(review) && Files.exists(cached));
    }

    @Test
    void runsCleanOnlyTheCurrentProjectUnlessEveryKnownProjectIsOptedIn() throws IOException {
        register(projectB);
        Files.createDirectories(home.resolve("conversations"));
        Path idleA = Files.createDirectories(projectA.resolve(".kompile/process-output/idle-a"));
        Files.writeString(idleA.resolve("proc-001.log"), "a".repeat(40));
        age(idleA, 10);
        Path idleB = Files.createDirectories(projectB.resolve(".kompile/process-output/idle-b"));
        Files.writeString(idleB.resolve("proc-001.log"), "b".repeat(40));
        age(idleB, 10);
        ProcessOutputGcTarget target = new ProcessOutputGcTarget();

        GcOptions current = GcOptions.builder().kompileHome(home).workingDirectory(projectA)
                .processOutputMaxIdleDays(7).build();
        assertEquals(1, target.run(current, false).items());
        assertFalse(Files.exists(idleA));
        assertTrue(Files.isDirectory(idleB), "another project is untouched without the opt-in");

        GcOptions all = current.toBuilder().projectDirectories(KnownProjects.roots(home, projectA)).build();
        assertEquals(List.of(projectA, projectB), all.projectRoots());
        assertEquals(1, target.run(all, false).items());
        assertFalse(Files.exists(idleB));
    }

    @Test
    void cacheTargetClearsProjectGithubAndDraftStatCachesButNeverCodeReviewsOrDrafts() throws IOException {
        Path cached = Files.writeString(Files.createDirectories(projectA.resolve(".kompile/cache/github/blobs")).resolve("abc"),
                "c".repeat(64));
        Path draftStats = Files.writeString(Files.createDirectories(projectA.resolve(".kompile/cache/drafts"))
                .resolve("diff-stats.json"), "s".repeat(16));
        Path review = Files.writeString(Files.createDirectories(projectA.resolve(".kompile/code-reviews")).resolve("r.json"), "{}");
        Path draft = Files.writeString(Files.createDirectories(projectA.resolve(".kompile/drafts.git")).resolve("HEAD"), "ref");
        GcOptions options = GcOptions.builder().kompileHome(home).workingDirectory(projectA).build();
        ManagedCachesGcTarget target = new ManagedCachesGcTarget();

        GcResult preview = target.run(options, true);
        assertEquals(80, preview.reclaimedBytes());
        assertTrue(Files.exists(cached), "a dry run deletes nothing");
        assertTrue(Files.exists(draftStats), "a dry run deletes nothing");

        GcResult applied = target.run(options, false);
        assertEquals(80, applied.reclaimedBytes());
        assertFalse(Files.exists(projectA.resolve(".kompile/cache/github")));
        assertFalse(Files.exists(projectA.resolve(".kompile/cache/drafts")), "draft line stats are rebuilt on demand");
        assertTrue(Files.exists(review));
        assertTrue(Files.exists(draft), "drafts.git itself is never a cache");
    }
}
