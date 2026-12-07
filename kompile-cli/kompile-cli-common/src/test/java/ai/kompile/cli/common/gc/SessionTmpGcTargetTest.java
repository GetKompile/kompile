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

class SessionTmpGcTargetTest {

    @TempDir Path home;

    private final SessionTmpGcTarget target = new SessionTmpGcTarget();

    private Path conversations() throws IOException {
        return Files.createDirectories(home.resolve("conversations"));
    }

    private Path scratch(String id) throws IOException {
        Path dir = Files.createDirectories(conversations().resolve(id).resolve("tmp").resolve("nested"));
        Files.writeString(dir.resolve("scratch.txt"), "scratch");
        return conversations().resolve(id).resolve("tmp");
    }

    private void age(Path path, int days) throws IOException {
        try (var files = Files.walk(path)) {
            for (Path file : files.toList()) Files.setAttribute(file, "basic:lastModifiedTime",
                    FileTime.from(Instant.now().minus(Duration.ofDays(days))), NOFOLLOW_LINKS);
        }
    }

    @Test void explicitSessionScratchIsDeletedRegardlessOfAge() throws Exception {
        Path idle = scratch("old");
        age(idle, 90);

        GcResult preview = target.run(GcOptions.builder().kompileHome(home)
                .explicitSessionTmpId("old").build(), true);
        assertEquals(1, preview.items());
        assertTrue(Files.isDirectory(idle, NOFOLLOW_LINKS), "dry run must not delete");

        GcResult result = target.run(GcOptions.builder().kompileHome(home)
                .explicitSessionTmpId("old").build(), false);

        assertEquals(List.of(), result.failures());
        assertEquals(1, result.items());
        assertFalse(Files.exists(idle), "scratch subtree must be gone");
        assertTrue(Files.isDirectory(conversations().resolve("old"), NOFOLLOW_LINKS),
                "the conversation itself stays");
    }

    @Test void ageRuleSweepsIdleScratchButProtectsCurrentAndPinned() throws Exception {
        Path idle = scratch("idle");
        age(idle, 10);
        scratch("fresh");
        Path current = scratch("current");
        age(current, 10);
        Path pinned = scratch("pinned");
        age(pinned, 10);
        Files.writeString(conversations().resolve("pinned.pinned"), "protected");

        GcOptions options = GcOptions.builder().kompileHome(home)
                .sessionTmpMaxIdleDays(7).currentSessionId("current").build();

        GcResult preview = target.run(options, true);
        assertEquals(1, preview.items());

        GcResult result = target.run(options, false);

        assertEquals(List.of(), result.failures());
        assertEquals(1, result.items());
        assertFalse(Files.exists(idle));
        assertTrue(Files.isDirectory(conversations().resolve("fresh/tmp"), NOFOLLOW_LINKS));
        assertTrue(Files.isDirectory(conversations().resolve("current/tmp"), NOFOLLOW_LINKS),
                "the running session's scratch is never swept");
        assertTrue(Files.isDirectory(conversations().resolve("pinned/tmp"), NOFOLLOW_LINKS),
                "pinned conversations are protected");
    }

    @Test void disabledAgeRuleDoesNothing() throws Exception {
        Path idle = scratch("idle");
        age(idle, 30);

        GcResult result = target.run(GcOptions.builder().kompileHome(home)
                .sessionTmpMaxIdleDays(0).build(), false);

        assertEquals(0, result.items());
        assertTrue(Files.isDirectory(idle, NOFOLLOW_LINKS));
    }

    @Test void toolResultsAndTranscriptsAreNeverTouched() throws Exception {
        scratch("session");
        Path transcript = Files.writeString(conversations().resolve("session.txt"), "user\nassistant\n");
        Path payload = Files.createDirectories(
                conversations().resolve("session").resolve("tool-results"));
        Files.writeString(payload.resolve("0001-read.txt"), "result");
        age(conversations().resolve("session"), 10);

        GcResult result = target.run(GcOptions.builder().kompileHome(home)
                .sessionTmpMaxIdleDays(7).build(), false);

        assertEquals(1, result.items());
        assertTrue(Files.isRegularFile(payload.resolve("0001-read.txt")),
                "only tmp/ subtrees are garbage-collected");
        assertTrue(Files.isRegularFile(transcript), "transcripts are the chats target's business");
    }

    @Test void ageRuleAlsoSweepsIdleEntriesOfTheSharedKompileTmp() throws Exception {
        // <home>/tmp holds Kompile's own temp files; unlike /tmp nothing clears it on reboot.
        conversations();
        Path shared = Files.createDirectories(home.resolve("tmp"));
        Path staleFile = Files.writeString(shared.resolve("kompile-patch-1.diff"), "old");
        Path staleDir = Files.createDirectories(shared.resolve("kompile-local-source-1/inner"));
        Files.writeString(staleDir.resolve("doc.md"), "old");
        age(staleFile, 10);
        age(shared.resolve("kompile-local-source-1"), 10);
        Path fresh = Files.writeString(shared.resolve("system-prompt-1-x.md"), "in use");
        // A directory whose own mtime is old but that holds a fresh file is still in use.
        Path busy = Files.createDirectories(shared.resolve("kompile-capture-dir"));
        Files.writeString(busy.resolve("live.log"), "writing");
        Files.setAttribute(busy, "basic:lastModifiedTime",
                FileTime.from(Instant.now().minus(Duration.ofDays(10))), NOFOLLOW_LINKS);

        GcResult result = target.run(GcOptions.builder().kompileHome(home)
                .sessionTmpMaxIdleDays(7).build(), false);

        assertEquals(List.of(), result.failures());
        assertEquals(2, result.items());
        assertFalse(Files.exists(staleFile));
        assertFalse(Files.exists(shared.resolve("kompile-local-source-1")));
        assertTrue(Files.isRegularFile(fresh));
        assertTrue(Files.isRegularFile(busy.resolve("live.log")));
        assertTrue(Files.isDirectory(shared, NOFOLLOW_LINKS), "the shared tmp root itself stays");
    }

    @Test void gcProtectsAgedLiveTomcatDirsAndReapsDeadTomcatDirsImmediately() throws Exception {
        conversations();
        Path tomcat = Files.createDirectories(home.resolve("tmp").resolve(SessionTmpPaths.TOMCAT_DIR_NAME));
        long currentPid = ProcessHandle.current().pid();
        long deadPid = 999_999_999L;
        while (ProcessHandle.of(deadPid).isPresent()) deadPid--;

        Path liveDir = Files.createDirectories(tomcat.resolve("kompile-app-chat-pid" + currentPid + "-1/work"));
        Files.writeString(liveDir.resolve("active.tmp"), "live");
        age(tomcat.resolve("kompile-app-chat-pid" + currentPid + "-1"), 30);

        Path deadDir = Files.createDirectories(tomcat.resolve("kompile-app-main-pid" + deadPid + "-1/work"));
        Files.writeString(deadDir.resolve("stale.tmp"), "dead");

        GcOptions options = GcOptions.builder().kompileHome(home).sessionTmpMaxIdleDays(7).build();
        GcResult sessionRes = target.run(options, false);
        assertEquals(List.of(), sessionRes.failures());
        assertFalse(Files.exists(tomcat.resolve("kompile-app-main-pid" + deadPid + "-1")),
                "Dead-PID Tomcat dir must be reaped immediately even if fresh");
        assertTrue(Files.isDirectory(liveDir, NOFOLLOW_LINKS),
                "Live-PID Tomcat dir must never be deleted even when older than retention cutoff");

        Path deadDir2 = Files.createDirectories(tomcat.resolve("kompile-staging-pid" + deadPid + "-2/work"));
        Files.writeString(deadDir2.resolve("stale2.tmp"), "dead2");
        GcResult tempRes = new TempFilesGcTarget().run(options, false);
        assertEquals(List.of(), tempRes.failures());
        assertFalse(Files.exists(tomcat.resolve("kompile-staging-pid" + deadPid + "-2")),
                "TempFilesGcTarget must reap dead-PID Tomcat dir immediately");
        assertTrue(Files.isDirectory(liveDir, NOFOLLOW_LINKS),
                "TempFilesGcTarget must never delete an aged live-PID Tomcat dir");
    }

    @Test void invalidExplicitSessionIdIsRefused() {
        assertInvalidId("../escape");
        assertInvalidId("with/slash");
    }

    private void assertInvalidId(String id) {
        try {
            target.run(GcOptions.builder().kompileHome(home).explicitSessionTmpId(id).build(), false);
            throw new AssertionError("expected refusal for " + id);
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Invalid session id"), expected::getMessage);
        }
    }
}
