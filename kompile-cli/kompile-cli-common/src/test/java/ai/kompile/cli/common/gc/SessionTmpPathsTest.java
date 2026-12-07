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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.common.gc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionTmpPathsTest {

    @TempDir Path home;

    private Path conversations() {
        return home.resolve("conversations");
    }

    @Test void osTmpPathsAreDetectedAndRedirected() {
        assertEquals(home.resolve("conversations/s1/tmp/foo.txt"),
                SessionTmpPaths.redirect("s1", Path.of("/tmp/foo.txt"), conversations()));
        assertEquals(home.resolve("conversations/s1/tmp/a/b"),
                SessionTmpPaths.redirect("s1", Path.of("/tmp/a/b"), conversations()));
        assertNull(SessionTmpPaths.redirect("s1", Path.of("/var/tmp/x"), conversations()));
        assertNull(SessionTmpPaths.redirect("s1", Path.of("/tmp"), conversations()),
                "the root itself has nothing to redirect");
        assertNull(SessionTmpPaths.redirect("s1", Path.of("/tmpx/y"), conversations()),
                "a larger word must not match");
    }

    @Test void unusableSessionIdsAreRefused() {
        assertNull(SessionTmpPaths.redirect(null, Path.of("/tmp/x"), conversations()));
        assertNull(SessionTmpPaths.redirect("", Path.of("/tmp/x"), conversations()));
        assertNull(SessionTmpPaths.redirect("../escape", Path.of("/tmp/x"), conversations()));
        assertNull(SessionTmpPaths.redirect("with/slash", Path.of("/tmp/x"), conversations()));
    }

    @Test void notesExplainTheRedirect() {
        Path from = Path.of("/tmp/scratch/note.md");
        Path to = SessionTmpPaths.redirect("s1", from, conversations());
        assertEquals(from + " is banned for writes; redirected to " + to,
                SessionTmpPaths.redirectNote(from, to));
    }

    @Test void shellCommandsAreRewrittenIntoTheSessionScratch() {
        String rewritten = SessionTmpPaths.rewriteCommand("s1",
                "cp src.bin /tmp/build/out.bin && ls /tmp/build");
        String root = SessionTmpPaths.sessionTmpRoot("s1").toString();
        assertTrue(rewritten.startsWith("cp src.bin " + root + "/build/out.bin"), rewritten);
        assertTrue(rewritten.endsWith("ls " + root + "/build"), rewritten);
    }

    @Test void shellRewriteLeavesNonTmpCommandsAlone() {
        assertEquals("ls /var/tmp", SessionTmpPaths.rewriteCommand("s1", "ls /var/tmp"));
        assertEquals("cat my/tmp/x", SessionTmpPaths.rewriteCommand("s1", "cat my/tmp/x"));
        assertEquals("echo /tmpfs", SessionTmpPaths.rewriteCommand("s1", "echo /tmpfs"));
    }

    @Test void shellRewriteWithoutSessionIsANoOp() {
        assertEquals("cp a /tmp/b", SessionTmpPaths.rewriteCommand(null, "cp a /tmp/b"));
    }

    @Test void childEnvironmentsGetTheKompileScratchAsTheirTempDirectory() {
        String previousHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            Map<String, String> env = new HashMap<>(Map.of("TMPDIR", "/tmp", "PATH", "/usr/bin"));
            Path session = SessionTmpPaths.applyTmpEnvironment(env, "s1");
            Path expected = home.resolve(".kompile/conversations/s1/tmp");
            assertEquals(expected, session);
            assertTrue(Files.isDirectory(expected), "created before any child can use it");
            for (String key : SessionTmpPaths.TMP_ENV_VARS) {
                assertEquals(expected.toString(), env.get(key), key);
            }
            assertEquals("/usr/bin", env.get("PATH"));

            // No usable session: Kompile's shared tmp, never the system one.
            Map<String, String> sessionless = SessionTmpPaths.tmpEnvironment("../escape");
            assertEquals(home.resolve(".kompile/tmp").toString(), sessionless.get("TMPDIR"));
        } finally {
            System.setProperty("user.home", previousHome);
        }
    }

    @Test void kompileTempFilesLandInTheKompileTmpNotTheSystemOne() throws Exception {
        String previousHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            Path root = home.resolve(".kompile/tmp");
            Path file = SessionTmpPaths.createTempFile("kompile-patch-", ".diff");
            Path dir = SessionTmpPaths.createTempDirectory("kompile-local-source-");
            assertEquals(root, file.getParent());
            assertTrue(file.getFileName().toString().startsWith("kompile-patch-"));
            assertTrue(Files.isRegularFile(file));
            assertEquals(root, dir.getParent());
            assertTrue(Files.isDirectory(dir));
        } finally {
            System.setProperty("user.home", previousHome);
        }
    }

    @Test void osTmpPathsIncludeTheRootItself() {
        assertTrue(SessionTmpPaths.isOsTmpPath(Path.of("/tmp")));
        assertTrue(SessionTmpPaths.isOsTmpPath(Path.of("/tmp/a/b")));
        assertFalse(SessionTmpPaths.isOsTmpPath(Path.of("/var/tmp/a")));
        assertFalse(SessionTmpPaths.isOsTmpPath(Path.of("/tmpfs/a")));
    }

    @Test void projectPathsInsideAWorkdirUnderOsTmpStayUntouched() {
        Path project = Path.of("/tmp/junit-session-tmp-proj");
        String rewritten = SessionTmpPaths.rewriteCommand("s1",
                "cp /tmp/junit-session-tmp-proj/a /tmp/other/b", project);
        String root = SessionTmpPaths.sessionTmpRoot("s1").toString();
        assertTrue(rewritten.startsWith("cp /tmp/junit-session-tmp-proj/a " + root + "/other/b"),
                rewritten);
    }

    @Test void kompileTmpAsJavaIoTmpDirIsNotClassifiedAsBannedOsTmp() {
        String previousHome = System.getProperty("user.home");
        String previousTmp = System.getProperty("java.io.tmpdir");
        Path fakeHome = Path.of("/var/tmp/kompile-fake-home-test");
        Path kompileTmp = fakeHome.resolve(".kompile/tmp");
        System.setProperty("user.home", fakeHome.toString());
        System.setProperty("java.io.tmpdir", kompileTmp.toString());
        try {
            assertFalse(SessionTmpPaths.isOsTmpPath(kompileTmp),
                    "Kompile's own tmp dir must never be treated as a banned OS tmp dir");
            assertFalse(SessionTmpPaths.isOsTmpPath(kompileTmp.resolve("tomcat/app-pid1-1")),
                    "Subpaths of Kompile's own tmp dir must not be redirected or banned");
            assertFalse(SessionTmpPaths.isOsTmpRoot(kompileTmp));
            assertTrue(SessionTmpPaths.isOsTmpPath(Path.of("/tmp/leak.txt")),
                    "/tmp itself must remain banned even when java.io.tmpdir points at Kompile tmp");
            assertTrue(SessionTmpPaths.isOsTmpRoot(Path.of("/tmp")));
        } finally {
            System.setProperty("user.home", previousHome);
            System.setProperty("java.io.tmpdir", previousTmp);
        }
    }
}
