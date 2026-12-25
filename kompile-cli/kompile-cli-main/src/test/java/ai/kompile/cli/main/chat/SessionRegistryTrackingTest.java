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

package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the crash-recovery session tracking core: the persisted resume
 * config and the session registry that backs {@code resume-all} and the
 * {@code resume} tool's {@code recent}/{@code resume_all} actions.
 */
class SessionRegistryTrackingTest {

    @TempDir
    Path tempDir;

    private String originalUserHome;
    private String originalKompileDataDir;

    @BeforeEach
    void useIsolatedHome() {
        originalUserHome = System.getProperty("user.home");
        originalKompileDataDir = System.getProperty("kompile.data.dir");
        System.setProperty("user.home", tempDir.toString());
        System.setProperty("kompile.data.dir", tempDir.resolve(".kompile").toString());
    }

    @AfterEach
    void restoreUserHome() {
        if (originalUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", originalUserHome);
        }
        if (originalKompileDataDir == null) {
            System.clearProperty("kompile.data.dir");
        } else {
            System.setProperty("kompile.data.dir", originalKompileDataDir);
        }
    }

    // ── ResumeConfig ─────────────────────────────────────────────────────────

    @Test
    void resumeConfigDefaultsToTenWithoutFile() {
        ResumeConfig config = ResumeConfig.load();
        assertEquals(ResumeConfig.DEFAULT_RECENT_SESSIONS, config.getRecentSessions());
        assertEquals(10, config.getRecentSessions());
    }

    @Test
    void resumeConfigRoundTripsAndRejectsNonPositive() {
        ResumeConfig config = ResumeConfig.load();
        config.setRecentSessions(25);
        assertTrue(config.save());

        assertTrue(Files.exists(ResumeConfig.configFile()),
                "resume.json should be written under the isolated home");

        ResumeConfig reloaded = ResumeConfig.load();
        assertEquals(25, reloaded.getRecentSessions());

        reloaded.setRecentSessions(0);
        assertEquals(10, reloaded.getRecentSessions(),
                "non-positive values must fall back to the default");
    }

    @Test
    void setRecentReportsPersistenceFailure() throws Exception {
        Path configDirectory = ResumeConfig.configFile().getParent();
        Files.createDirectories(configDirectory.getParent());
        Files.writeString(configDirectory, "not a directory");

        assertEquals(1, ResumeAllCommand.executeInline("--set-recent 20"));
        assertFalse(Files.exists(ResumeConfig.configFile()));
    }

    @Test
    void resumePickerConfirmsAllOrSelectsByNumberAndFullUuid() {
        List<SessionEntry> entries = pickerEntries();
        assertEquals(entries, ResumeAllCommand.selectSessions(entries, (lines, prompt) -> "YES"));
        var replies = new java.util.ArrayDeque<>(List.of("no", "2, " + entries.get(0).getKompileSessionId() + ", 2"));
        var screens = new java.util.ArrayList<String>();
        assertEquals(entries, ResumeAllCommand.selectSessions(entries, (lines, prompt) -> {
            screens.addAll(lines);
            return replies.remove();
        }));
        String menu = String.join("\n", screens);
        assertTrue(menu.contains(entries.get(0).getKompileSessionId()));
        assertTrue(menu.contains("First session title"));
        assertTrue(menu.contains("2026-09-01T12:30:00Z"));
        assertTrue(menu.contains("2026-08-31T10:00:00Z"), "second entry displays its last chat message timestamp");
        assertTrue(menu.contains("(untitled)"));
    }

    @Test
    void resumePickerRejectsInvalidInputWithoutAcceptingPartialSelection() {
        List<SessionEntry> entries = pickerEntries();
        var replies = new java.util.ArrayDeque<>(List.of("maybe", "", "1,99", "0", "bad-uuid", "2"));
        var screens = new java.util.ArrayList<String>();
        assertEquals(List.of(entries.get(1)), ResumeAllCommand.selectSessions(entries, (lines, prompt) -> {
            screens.addAll(lines);
            return replies.remove();
        }));
        assertTrue(screens.stream().anyMatch(line -> line.contains("Please answer")));
        assertTrue(screens.stream().anyMatch(line -> line.contains("Invalid selection")));
        assertTrue(replies.isEmpty());
    }

    @Test
    void resumePickerCancelsAndHandlesLegacyMissingMetadata() {
        assertTrue(ResumeAllCommand.selectSessions(List.of(), (lines, prompt) -> {
            throw new AssertionError("Empty candidates must not prompt");
        }).isEmpty());
        assertTrue(ResumeAllCommand.selectSessions(pickerEntries(), (lines, prompt) -> null).isEmpty());
        assertTrue(ResumeAllCommand.selectSessions(pickerEntries(), (lines, prompt) -> "q").isEmpty());
        var replies = new java.util.ArrayDeque<>(List.of("n", ""));
        assertTrue(ResumeAllCommand.selectSessions(pickerEntries(), (lines, prompt) -> replies.remove()).isEmpty());
        SessionEntry legacy = SessionEntry.builder().conversationId("native-id").startedAt("invalid").build();
        var legacyReplies = new java.util.ArrayDeque<>(List.of("n", "native-id"));
        var screens = new java.util.ArrayList<String>();
        assertEquals(List.of(legacy), ResumeAllCommand.selectSessions(List.of(legacy), (lines, prompt) -> {
            screens.addAll(lines);
            return legacyReplies.remove();
        }));
        assertTrue(String.join("\n", screens).contains("native-id | (untitled) | unknown"));
    }

    @Test
    void resumeAllClaimsOnlySelectedSessionsAfterPrompt() throws Exception {
        registerPickerEntries();
        var replies = new java.util.ArrayDeque<>(List.of("n", "2"));
        try (var launchers = org.mockito.Mockito.mockConstruction(TerminalLauncher.class)) {
            assertEquals(0, ResumeAllCommand.executeInline("--recent 2", (lines, prompt) -> {
                assertEquals(2, SessionRegistry.load().getResumable().size(), "no claims before selection");
                return replies.remove();
            }));
            assertEquals(1, launchers.constructed().size());
            org.mockito.Mockito.verify(launchers.constructed().get(0)).launch(
                    org.mockito.ArgumentMatchers.argThat(command -> command.contains(pickerEntries().get(1).getKompileSessionId())),
                    org.mockito.ArgumentMatchers.eq(tempDir), org.mockito.ArgumentMatchers.anyString());
        }
        assertEquals("exited", SessionRegistry.load().get(pickerEntries().get(0).getKompileSessionId()).orElseThrow().getStatus());
        assertEquals("resuming", SessionRegistry.load().get(pickerEntries().get(1).getKompileSessionId()).orElseThrow().getStatus());
    }

    @Test
    void cancelledInterruptedAndPreviewResumeNeverClaimOrLaunch() {
        registerPickerEntries();
        try (var launchers = org.mockito.Mockito.mockConstruction(TerminalLauncher.class)) {
            assertEquals(0, ResumeAllCommand.executeInline("", (lines, prompt) -> "cancel"));
            assertEquals(0, ResumeAllCommand.executeInline("", (lines, prompt) -> {
                throw new org.jline.reader.UserInterruptException("");
            }));
            assertEquals(0, ResumeAllCommand.executeInline("", (lines, prompt) -> {
                throw new org.jline.reader.EndOfFileException();
            }));
            assertEquals(0, ResumeAllCommand.executeInline("--list", (lines, prompt) -> {
                throw new AssertionError("Listing must not prompt");
            }));
            assertTrue(launchers.constructed().isEmpty());
            assertEquals(0, ResumeAllCommand.executeInline("--dry-run", (lines, prompt) -> {
                throw new AssertionError("Dry run must not prompt");
            }));
            org.mockito.Mockito.verify(launchers.constructed().get(0), org.mockito.Mockito.never())
                    .launch(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString());
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        assertEquals(2, SessionRegistry.load().getResumable().size());
    }

    @Test
    void explicitYesSkipsPromptAndConcurrentClaimDoesNotSubstituteOtherSessions() throws Exception {
        registerPickerEntries();
        try (var launchers = org.mockito.Mockito.mockConstruction(TerminalLauncher.class)) {
            assertEquals(0, ResumeAllCommand.executeInline("--yes --recent 1", (lines, prompt) -> {
                throw new AssertionError("Explicit yes must not prompt");
            }));
            org.mockito.Mockito.verify(launchers.constructed().get(0)).launch(
                    org.mockito.ArgumentMatchers.argThat(command -> command.contains(pickerEntries().get(0).getKompileSessionId())),
                    org.mockito.ArgumentMatchers.eq(tempDir), org.mockito.ArgumentMatchers.anyString());
        }
        registerPickerEntries();
        try (var launchers = org.mockito.Mockito.mockConstruction(TerminalLauncher.class)) {
            assertEquals(0, ResumeAllCommand.executeInline("--recent 1", (lines, prompt) -> {
                SessionRegistry.load().claimResumable(
                        entry -> entry.getKompileSessionId().equals(pickerEntries().get(0).getKompileSessionId()),
                        null, 1, "other-invocation");
                return "yes";
            }));
            assertTrue(launchers.constructed().isEmpty(), "must not launch the unshown second session");
        }
    }

    private List<SessionEntry> pickerEntries() {
        return List.of(
                SessionEntry.builder().kompileSessionId("aaaaaaaa-aaaa-4aaa-aaaa-aaaaaaaaaaaa")
                        .title("First session title").status("exited").projectDirectory(tempDir.toString())
                        .startedAt("2026-09-01T10:00:00Z").lastActiveAt("2026-09-01T12:30:00Z")
                        .endedAt("2026-09-01T12:30:00Z").build(),
                SessionEntry.builder().kompileSessionId("bbbbbbbb-bbbb-4bbb-bbbb-bbbbbbbbbbbb")
                        .status("exited").projectDirectory(tempDir.toString())
                        .startedAt("2026-08-31T10:00:00Z").lastActiveAt("2026-08-31T10:00:00Z").build());
    }

    private void registerPickerEntries() {
        // Chat-message timestamps sit inside the default 30-minute activity window
        // that a plain `resume-all` invocation uses; the first entry sorts above the second.
        Instant now = Instant.now();
        SessionRegistry registry = SessionRegistry.load();
        List<SessionEntry> entries = pickerEntries();
        for (int i = 0; i < entries.size(); i++) {
            SessionEntry entry = entries.get(i);
            registry.register(entry.getKompileSessionId(), "kompile", tempDir.toString(), "local", 0L);
            registry.markExited(entry.getKompileSessionId());
            SessionEntry stored = registry.get(entry.getKompileSessionId()).orElseThrow();
            stored.setStartedAt(now.minus(Duration.ofMinutes(20)).toString());
            stored.setLastActiveAt(now.minus(Duration.ofMinutes(i == 0 ? 5 : 10)).toString());
            stored.setEndedAt(entry.getEndedAt() == null || entry.getEndedAt().isBlank()
                    ? "" : now.minus(Duration.ofMinutes(5)).toString());
            stored.setTitle(entry.getTitle());
            registry.save();
        }
    }

    // ── SessionRegistry ──────────────────────────────────────────────────────

    @Test
    void registerPersistsEntryWithRunningStatus() {
        SessionRegistry registry = SessionRegistry.load();
        registry.register("session-a", "kompile", "/work/project", "local", 12345L);

        SessionRegistry reloaded = SessionRegistry.load();
        assertEquals(1, reloaded.size());
        SessionEntry entry = reloaded.get("session-a").orElseThrow();
        assertEquals("running", entry.getStatus());
        assertEquals("kompile", entry.getAgent());
        assertEquals("/work/project", entry.getProjectDirectory());
        assertEquals(12345L, entry.getPid());
        assertTrue(entry.getPid() > 0);
    }

    @Test
    void managedPassthroughRegistersItsModeAndExitsItsOwnRow() {
        EmulatedPassthroughCommand command = new EmulatedPassthroughCommand();
        command.agent = "codex";
        command.workingDir = tempDir.toString();

        command.registerManagedSession("managed-session");

        SessionEntry running = SessionRegistry.load().get("managed-session").orElseThrow();
        assertEquals("running", running.getStatus());
        assertEquals("passthrough", running.getLaunchMode());
        assertEquals("codex", running.getAgent());
        assertEquals(ProcessHandle.current().pid(), running.getPid());

        command.markManagedSessionExited("managed-session");
        assertEquals("exited", SessionRegistry.load().get("managed-session")
                .orElseThrow().getStatus());
    }

    @Test
    void registerIsUpsertSafeForResumedSessions() {
        SessionRegistry registry = SessionRegistry.load();
        registry.register("session-a", "kompile", "/work/project", "local", 1L);
        registry.setConversationId("session-a", "native-uuid-1");
        registry.setTitle("session-a", "Fix the parser");

        // Re-register the same transcript (a resumed session)
        SessionEntry updated = SessionRegistry.load().register(
                "session-a", "kompile", "/work/project", "local", 2L);

        assertEquals("native-uuid-1", updated.getConversationId(),
                "re-registration must keep the harvested conversation ID");
        assertEquals("Fix the parser", updated.getTitle(),
                "re-registration must keep the title");

        SessionRegistry reloaded = SessionRegistry.load();
        assertEquals(1, reloaded.size(), "no duplicate rows");
        assertEquals("running", reloaded.get("session-a").orElseThrow().getStatus());
    }

    @Test
    void markExitedAndRecentOrdering() throws Exception {
        SessionRegistry registry = SessionRegistry.load();
        long deadPid = spawnDeadProcess();
        registry.register("old-session", "kompile", "/work", "local", deadPid);
        Thread.sleep(5); // startedAt is millisecond-precision ISO instants
        registry.register("new-session", "kompile", "/work", "local",
                ProcessHandle.current().pid());
        registry.markExited("old-session");

        SessionRegistry reloaded = SessionRegistry.load();
        assertEquals("exited", reloaded.get("old-session").orElseThrow().getStatus());
        assertEquals("running", reloaded.get("new-session").orElseThrow().getStatus(),
                "own live PID stays running");

        List<SessionEntry> recent = reloaded.getRecent(1);
        assertEquals(1, recent.size());
        assertEquals("new-session", recent.get(0).getKompileSessionId(),
                "getRecent orders newest first");

        // getResumable() returns EXITED sessions (finished or crash-flipped);
        // the live-PID entry stays "running" and is correctly not resumable yet.
        reloaded.refreshStatuses(); // no-op: old-session already exited, new-session alive
        assertEquals(1, reloaded.getResumable().size());
        assertEquals("old-session", reloaded.getResumable().get(0).getKompileSessionId());
    }

    @Test
    void unparsableStartedAtSortsLastInRecent() {
        SessionRegistry registry = SessionRegistry.load();
        registry.register("bad-ts", "kompile", "/work", "local", 0L);
        registry.register("good-ts", "kompile", "/work", "local", 0L);
        registry.get("bad-ts").orElseThrow().setStartedAt("not-a-timestamp");
        registry.save();

        SessionRegistry reloaded = SessionRegistry.load();
        List<SessionEntry> recent = reloaded.getRecent(10);
        assertEquals("good-ts", recent.get(0).getKompileSessionId());
        assertEquals("bad-ts", recent.get(recent.size() - 1).getKompileSessionId());
    }

    @Test
    void deadProcessIsDetectedAsExitedViaRefresh() {
        SessionRegistry registry = SessionRegistry.load();
        long deadPid = spawnDeadProcess();
        // Simulate crash: entry stays "running" while its process is gone
        registry.register("crashed-session", "kompile", "/work", "local", deadPid);
        registry.refreshStatuses();

        SessionEntry crashed = registry.get("crashed-session").orElseThrow();
        assertEquals("exited", crashed.getStatus(),
                "dead-PID refresh must flip crashed sessions to exited (resumable)");
        assertTrue(crashed.getEndedAt() == null || crashed.getEndedAt().isBlank(),
                "detecting a dead PID must not invent a last-activity timestamp");
    }

    @Test
    void staleRegistryInstancesDoNotDropEachOthersSessions() {
        SessionRegistry first = SessionRegistry.load();
        SessionRegistry second = SessionRegistry.load();

        first.register("first-session", "kompile", "/work", "local", 0L);
        second.register("second-session", "kompile", "/work", "local", 0L);

        SessionRegistry reloaded = SessionRegistry.load();
        assertTrue(reloaded.get("first-session").isPresent());
        assertTrue(reloaded.get("second-session").isPresent());
        assertEquals(2, reloaded.size());
    }

    @Test
    void corruptRegistryFailsClosedWithoutOverwritingOriginalBytes() throws Exception {
        SessionRegistry registry = SessionRegistry.load();
        registry.register("preserved-session", "kompile", "/work", "local", 0L);
        String corrupt = "{not valid json";
        Files.writeString(SessionRegistry.registryFile(), corrupt);

        SessionRegistry tolerantRead = SessionRegistry.load();
        assertTrue(tolerantRead.getAll().isEmpty());
        assertThrows(IllegalStateException.class, () -> tolerantRead.register(
                "must-not-overwrite", "kompile", "/work", "local", 0L));
        assertEquals(corrupt, Files.readString(SessionRegistry.registryFile()));
    }

    @Test
    void conversationOnlyRowsHaveDistinctResumeIdentities() {
        SessionEntry first = SessionEntry.builder()
                .kompileSessionId("").conversationId("native-a").agent("codex").build();
        SessionEntry second = SessionEntry.builder()
                .kompileSessionId("").conversationId("native-b").agent("codex").build();

        assertNotEquals(SessionRegistry.resumeIdentity(first),
                SessionRegistry.resumeIdentity(second));
    }

    @Test
    void resumeClaimPreventsDuplicateSelectionAndCanBeReleased() {
        SessionRegistry registry = SessionRegistry.load();
        registry.register("claim-session", "kompile", "/work", "local", 0L);
        registry.markExited("claim-session");

        List<SessionEntry> first = registry.claimResumable(
                ignored -> true, (left, right) -> 0, 1, "claim-a");
        List<SessionEntry> second = SessionRegistry.load().claimResumable(
                ignored -> true, (left, right) -> 0, 1, "claim-b");

        assertEquals(1, first.size());
        assertTrue(second.isEmpty(), "a claimed row must not be selected twice");
        registry.releaseResumeClaim(SessionRegistry.resumeIdentity(first.get(0)), "claim-a");
        assertEquals(1, SessionRegistry.load().getResumable().size());
    }

    @Test
    void staleProcessCannotExitReplacementOwner() {
        SessionRegistry registry = SessionRegistry.load();
        registry.register("shared-transcript", "kompile", "/work", "local", 111L);
        registry.register("shared-transcript", "kompile", "/work", "local", 222L);

        assertFalse(registry.markExited("shared-transcript", 111L));
        SessionEntry replacement = SessionRegistry.load().get("shared-transcript").orElseThrow();
        assertEquals("running", replacement.getStatus());
        assertEquals(222L, replacement.getPid());
        assertTrue(registry.markExited("shared-transcript", 222L));
        assertEquals("exited", SessionRegistry.load().get("shared-transcript")
                .orElseThrow().getStatus());
    }

    @Test
    void newerTranscriptOnSamePidSupersedesOlderConversation() throws Exception {
        long pid = ProcessHandle.current().pid();
        SessionRegistry registry = SessionRegistry.load();
        registry.register("old-transcript", "kompile", "/work", "local", pid);
        Thread.sleep(5);
        registry.register("new-transcript", "kompile", "/work", "local", pid);

        SessionRegistry reloaded = SessionRegistry.load();
        assertEquals("exited", reloaded.get("old-transcript").orElseThrow().getStatus());
        assertEquals("running", reloaded.get("new-transcript").orElseThrow().getStatus());

        // Simulate a registry written by the pre-fix /clear lifecycle and ensure
        // refresh repairs it without waiting for the still-live JVM to exit.
        reloaded.get("old-transcript").orElseThrow().setStatus("running");
        reloaded.get("old-transcript").orElseThrow().setEndedAt(null);
        reloaded.save();
        reloaded.refreshStatuses();
        assertEquals("exited", reloaded.get("old-transcript").orElseThrow().getStatus());
        assertEquals("running", reloaded.get("new-transcript").orElseThrow().getStatus());
    }

    @Test
    void resumeAllListMatchesDryRunAndLegacyBlankAgentUsesAutoTarget() throws Exception {
        long deadPid = spawnDeadProcess();
        SessionRegistry registry = SessionRegistry.load();
        registry.register("oldest-exited-session", "", tempDir.toString(), "local", deadPid);
        registry.markExited("oldest-exited-session");
        Thread.sleep(5);
        registry.register("older-exited-session", "", tempDir.toString(), "local", deadPid);
        registry.markExited("older-exited-session");
        Thread.sleep(5);
        registry.register("running-session", "", tempDir.toString(), "local",
                ProcessHandle.current().pid());
        Thread.sleep(5);
        registry.register("newer-exited-session", "", tempDir.toString(), "local", deadPid);
        registry.setConversationId("newer-exited-session", "native-provider-session");
        registry.markExited("newer-exited-session");
        registry.get("oldest-exited-session").orElseThrow()
                .setStartedAt("not-a-timestamp");
        registry.save();

        String listing = captureStdout(() -> assertEquals(
                0, ResumeAllCommand.executeInline("--list --recent 2 --agent kompile")));
        String dryRun = captureStdout(() -> assertEquals(
                0, ResumeAllCommand.executeInline("--dry-run --recent 2")));

        assertTrue(listing.contains("newer-exited"));
        assertTrue(listing.contains("older-exited"));
        assertFalse(listing.contains("running-sess"),
                "--list must show the same resumable set as the launch path");
        assertFalse(listing.contains("oldest-exit"),
                "recent limiting must happen after resumable filtering and sorting");
        assertTrue(dryRun.contains("newer-exited-session"));
        assertTrue(dryRun.contains("older-exited-session"));
        assertFalse(dryRun.contains("native-provider-session"),
                "the wrapper ID must preserve provider auto-resolution metadata");
        assertFalse(dryRun.contains("--agent"),
                "legacy blank agent metadata must not produce an invalid option");
    }

    @Test
    void activeWithinUsesLastActivityAndDoesNotApplyTheDefaultCountCap() throws Exception {
        SessionRegistry registry = SessionRegistry.load();
        ResumeConfig config = ResumeConfig.load();
        config.setRecentSessions(1);
        assertTrue(config.save());

        for (int i = 0; i < 12; i++) {
            String sessionId = String.format("recent-session-%02d", i);
            registry.register(sessionId, "kompile", tempDir.toString(), "local", 0L);
            registry.markExited(sessionId);
        }
        registry.register("empty-recent-start", "kompile", tempDir.toString(), "local", 0L);
        registry.markExited("empty-recent-start");
        registry.register("stale-session", "kompile", tempDir.toString(), "local", 0L);
        registry.markExited("stale-session");
        registry.register("recent-crashed-session", "kompile", tempDir.toString(), "local", 0L);
        registry.register("old-crashed-session", "kompile", tempDir.toString(), "local", 0L);

        Instant now = Instant.now();
        for (int i = 0; i < 12; i++) {
            SessionEntry recent = registry.get(String.format("recent-session-%02d", i)).orElseThrow();
            recent.setStartedAt(now.minus(Duration.ofHours(2)).toString());
            recent.setLastActiveAt(now.minus(Duration.ofMinutes(5)).plusSeconds(i).toString());
            recent.setEndedAt(now.minus(Duration.ofMinutes(1)).toString());
        }
        // Opened and exited recently with NO chat messages — must NOT qualify.
        SessionEntry emptyRecent = registry.get("empty-recent-start").orElseThrow();
        emptyRecent.setStartedAt(now.minus(Duration.ofMinutes(2)).toString());
        emptyRecent.setEndedAt(now.minus(Duration.ofMinutes(1)).toString());
        // Last chat message was 31 minutes ago, even though it exited 1 minute ago.
        SessionEntry stale = registry.get("stale-session").orElseThrow();
        stale.setStartedAt(now.minus(Duration.ofHours(2)).toString());
        stale.setLastActiveAt(now.minus(Duration.ofMinutes(31)).toString());
        stale.setEndedAt(now.minus(Duration.ofMinutes(1)).toString());
        // Crashed after receiving a chat message 3 minutes ago.
        SessionEntry recentCrash = registry.get("recent-crashed-session").orElseThrow();
        recentCrash.setStartedAt(now.minus(Duration.ofHours(4)).toString());
        recentCrash.setLastActiveAt(now.minus(Duration.ofMinutes(3)).toString());
        recentCrash.setEndedAt("");
        SessionEntry oldCrash = registry.get("old-crashed-session").orElseThrow();
        oldCrash.setStartedAt(now.minus(Duration.ofHours(3)).toString());
        oldCrash.setLastActiveAt(now.minus(Duration.ofHours(2)).toString());
        oldCrash.setEndedAt("");
        registry.save();

        String dryRun = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run --active-within 30")));

        for (int i = 0; i < 12; i++) {
            assertTrue(dryRun.contains(String.format("recent-session-%02d", i)));
        }
        assertFalse(dryRun.contains("empty-recent-start"),
                "a session opened and closed with no chat messages must not qualify");
        assertTrue(dryRun.contains("recent-crashed-session"),
                "a crashed session with a recent chat message should become resumable inside the window");
        assertFalse(dryRun.contains("stale-session"),
                "closing a stale session recently must not make it appear active");
        assertFalse(dryRun.contains("old-crashed-session"),
                "status refresh must not make an old crash look recently active");
        assertTrue(dryRun.contains("Dry run — 13 sessions would be resumed"),
                "the configured count must not cap an activity window: " + dryRun);

        String repeated = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run --active-within 30")));
        assertFalse(repeated.contains("old-crashed-session"),
                "an old crash must remain outside the window on repeated invocations");
        assertTrue(repeated.contains("Dry run — 13 sessions would be resumed"));

        String capped = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run --active-within 30 --recent 2")));
        assertTrue(capped.contains("Dry run — 2 sessions would be resumed"),
                "an explicit recent count may cap activity-window matches");
    }

    /**
     * A plain `kompile resume-all` invocation means "everything recently
     * active": the default 30-minute chat-message activity window applies, the
     * configured recent-session count does not cap it, idle/empty sessions with
     * no chat messages are excluded, and the batch orders by last chat message
     * rather than start or exit time.
     */
    @Test
    void defaultInvocationResumesOnlyRecentlyActiveSessionsOrderedByLastActivity() throws Exception {
        SessionRegistry registry = SessionRegistry.load();
        ResumeConfig config = ResumeConfig.load();
        config.setRecentSessions(1);
        assertTrue(config.save(), "precondition: a tiny configured count must not cap the default window");

        Instant now = Instant.now();
        // register/markExited persist through the locked update path, so all
        // rows must exist before any timestamp mutation — otherwise each new
        // registration reloads disk and discards the in-memory edits. IDs stay
        // ≤12 chars so --list shows them without column truncation.
        registry.register("msg-newest", "kompile", tempDir.toString(), "local", 0L);
        registry.markExited("msg-newest");
        registry.register("msg-earlier", "kompile", tempDir.toString(), "local", 0L);
        registry.markExited("msg-earlier");
        registry.register("idle-recent", "kompile", tempDir.toString(), "local", 0L);
        registry.markExited("idle-recent");
        registry.register("stale-old", "kompile", tempDir.toString(), "local", 0L);
        registry.markExited("stale-old");

        // Started long ago, last chat message 5 minutes ago.
        SessionEntry newestMsg = registry.get("msg-newest").orElseThrow();
        newestMsg.setStartedAt(now.minus(Duration.ofHours(20)).toString());
        newestMsg.setLastActiveAt(now.minus(Duration.ofMinutes(5)).toString());
        newestMsg.setEndedAt(now.minus(Duration.ofMinutes(4)).toString());
        // Started more recently, chat message 12 minutes ago, exited 1 minute ago.
        SessionEntry earlierMsg = registry.get("msg-earlier").orElseThrow();
        earlierMsg.setStartedAt(now.minus(Duration.ofMinutes(15)).toString());
        earlierMsg.setLastActiveAt(now.minus(Duration.ofMinutes(12)).toString());
        earlierMsg.setEndedAt(now.minus(Duration.ofMinutes(1)).toString());
        // Started and exited recently with NO chat messages — must be excluded.
        SessionEntry idleRecent = registry.get("idle-recent").orElseThrow();
        idleRecent.setStartedAt(now.minus(Duration.ofMinutes(10)).toString());
        idleRecent.setEndedAt(now.minus(Duration.ofMinutes(9)).toString());
        // Last chat message two hours ago — outside the default window even if exited 1m ago.
        SessionEntry stale = registry.get("stale-old").orElseThrow();
        stale.setStartedAt(now.minus(Duration.ofHours(3)).toString());
        stale.setLastActiveAt(now.minus(Duration.ofHours(2)).toString());
        stale.setEndedAt(now.minus(Duration.ofMinutes(1)).toString());
        registry.save();

        String dryRun = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run")));

        assertTrue(dryRun.contains("msg-newest"),
                "recent chat message must qualify even when the session started long ago");
        assertTrue(dryRun.contains("msg-earlier"));
        assertFalse(dryRun.contains("idle-recent"),
                "a session with no chat messages must not qualify");
        assertFalse(dryRun.contains("stale-old"),
                "the default window must exclude sessions whose last chat message is beyond 30 minutes");
        assertTrue(dryRun.contains("Dry run — 2 sessions would be resumed"),
                "the configured recent count must not cap the default activity window");
        int newestIndex = dryRun.indexOf("msg-newest");
        int earlierIndex = dryRun.indexOf("msg-earlier");
        assertTrue(newestIndex >= 0 && newestIndex < earlierIndex,
                "the batch must order by last chat message, not by start or exit time");

        String listing = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--list")));
        assertTrue(listing.contains("msg-newest"));
        assertTrue(listing.contains("msg-earlier"));
        assertFalse(listing.contains("idle-recent"));
        assertFalse(listing.contains("stale-old"),
                "--list must preview the same default-window batch");

        // A tiny explicit window excludes every planted row, printing the empty
        // message with that window's label; the default window must name 30
        // minutes, not print null.
        String emptyTiny = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run --active-within 1")));
        String emptyDefaultWindow = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--agent no-such-agent --dry-run")));
        assertTrue(emptyDefaultWindow.contains("active in the last 30 minutes"),
                "the default-window empty message must name the window, not print null: "
                        + emptyDefaultWindow);
        assertTrue(emptyTiny.contains("active in the last 1 minutes"));
    }

    @Test
    void activeWithinIncludesTheExactCutoffBoundary() {
        Instant cutoff = Instant.parse("2026-09-04T00:00:00Z");
        SessionEntry withMessage = SessionEntry.builder()
                .startedAt(cutoff.minus(Duration.ofHours(1)).toString())
                .lastActiveAt(cutoff.toString())
                .endedAt(cutoff.plus(Duration.ofMinutes(5)).toString())
                .build();
        SessionEntry exitOnly = SessionEntry.builder()
                .startedAt(cutoff.minus(Duration.ofHours(1)).toString())
                .endedAt(cutoff.toString())
                .build();

        assertTrue(ResumeAllCommand.wasActiveAtOrAfter(withMessage, cutoff));
        assertFalse(ResumeAllCommand.wasActiveAtOrAfter(exitOnly, cutoff),
                "endedAt alone without chat-message activity must not qualify");
    }

    @Test
    void activeWithinUsesChatMessageActivityOnSupersededTranscript() throws Exception {
        long livePid = ProcessHandle.current().pid();
        Instant now = Instant.now();
        SessionRegistry registry = SessionRegistry.load();
        registry.register("legacy-old-transcript", "kompile", tempDir.toString(), "local", livePid);
        registry.register("current-transcript", "kompile", tempDir.toString(), "local", livePid);

        // Simulate the pre-fix /clear shape: two rows still claim the same live
        // process. Refresh marks the older transcript exited, and its chat message
        // timestamp determines whether it sits inside the active window.
        SessionEntry older = registry.get("legacy-old-transcript").orElseThrow();
        older.setStartedAt(now.minus(Duration.ofHours(2)).toString());
        older.setLastActiveAt(now.minus(Duration.ofMinutes(5)).toString());
        older.setEndedAt("");
        older.setStatus("running");
        SessionEntry current = registry.get("current-transcript").orElseThrow();
        current.setStartedAt(now.minus(Duration.ofMinutes(5)).toString());
        registry.save();

        String firstRun = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run --active-within 30")));

        assertTrue(firstRun.contains("legacy-old-transcript"),
                "the superseded transcript with recent chat message activity should qualify");
        assertFalse(firstRun.contains("current-transcript"),
                "the current live transcript is not resumable");
        assertTrue(firstRun.contains("Dry run — 1 sessions would be resumed"));
    }

    @Test
    void inlineOptionsSupportQuotedPathsAndRejectInvalidLimits() throws Exception {
        Path projectWithSpaces = tempDir.resolve("project with spaces");
        Files.createDirectories(projectWithSpaces);
        long deadPid = spawnDeadProcess();
        SessionRegistry registry = SessionRegistry.load();
        registry.register("quoted-project-session", "kompile",
                projectWithSpaces.toString(), "local", deadPid);
        registry.touchActivity("quoted-project-session", deadPid);
        registry.markExited("quoted-project-session");

        String listing = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline(
                        "--list --project \"" + projectWithSpaces + "\"")));
        assertTrue(listing.contains("quoted-proje"));
        assertEquals(1, ResumeAllCommand.executeInline("--dry-run --recent 0"));
        assertEquals(1, ResumeAllCommand.executeInline("--dry-run --recent -2"));
        assertEquals(1, ResumeAllCommand.executeInline("--dry-run --active-within 0"));
        assertEquals(1, ResumeAllCommand.executeInline("--dry-run --all --recent 2"));
        assertThrows(IllegalArgumentException.class,
                () -> ResumeAllCommand.tokenizeInlineArgs("--project \"unterminated"));
    }

    @Test
    void clearResumeLockForcesStuckClaimedRowBackToResumable() {
        SessionRegistry registry = SessionRegistry.load();
        registry.register("stuck-claim", "kompile", "/work", "local", 0L);
        registry.markExited("stuck-claim");
        // Simulate a crashed resume-all: the row was claimed and never released
        registry.claimResumable(ignored -> true, (left, right) -> 0, 10, "crashed-claim");

        assertFalse(SessionRegistry.load().getResumable().stream()
                        .anyMatch(e -> "stuck-claim".equals(e.getKompileSessionId())),
                "precondition: a claimed row is not resumable");

        assertTrue(registry.clearResumeLock("stuck-claim"));
        SessionEntry repaired = SessionRegistry.load().get("stuck-claim").orElseThrow();
        assertEquals("exited", repaired.getStatus());
        assertEquals(1, SessionRegistry.load().getResumable().size(),
                "the forced row must be selectable by resume-all again");
        assertFalse(registry.clearResumeLock("no-such-session"),
                "clearing an unknown ID must report failure");
    }

    @Test
    void clearResumeLockMatchesNativeConversationId() {
        SessionRegistry registry = SessionRegistry.load();
        registry.register("wrapper-row", "codex", "/work", "passthrough", 0L);
        registry.setConversationId("wrapper-row", "native-abc");
        registry.markExited("wrapper-row");
        registry.claimResumable(ignored -> true, (left, right) -> 0, 10, "crashed-claim");

        assertTrue(registry.clearResumeLock("native-abc"),
                "the native conversation ID must address the same row");
        assertEquals("exited", SessionRegistry.load().get("wrapper-row").orElseThrow().getStatus());
    }

    @Test
    void clearAllResumeLocksRepairsDeadRowsAndSparesLiveSessions() {
        long deadPid = spawnDeadProcess();
        SessionRegistry registry = SessionRegistry.load();
        registry.register("crashed-row", "kompile", "/work", "local", deadPid);
        registry.register("claimed-row", "kompile", "/work", "local", 0L);
        registry.markExited("claimed-row");
        registry.claimResumable(ignored -> true, (left, right) -> 0, 10, "crashed-claim");
        registry.register("live-row", "kompile", "/work", "local", ProcessHandle.current().pid());

        int repaired = registry.clearAllResumeLocks();
        assertEquals(2, repaired,
                "the dead-PID row and the abandoned claim are repaired; the live row is not");

        SessionRegistry reloaded = SessionRegistry.load();
        assertEquals("exited", reloaded.get("crashed-row").orElseThrow().getStatus());
        assertEquals("exited", reloaded.get("claimed-row").orElseThrow().getStatus());
        assertEquals("running", reloaded.get("live-row").orElseThrow().getStatus(),
                "a genuinely live session must never be force-stamped resumable");
        assertEquals(2, reloaded.getResumable().size());
    }

    @Test
    void activeWithin24HoursFindsLongRunningCrashedSessionsViaTranscriptMtime() throws Exception {
        long deadPid = spawnDeadProcess();
        SessionRegistry registry = SessionRegistry.load();
        registry.register("crashed-txt", "kompile", tempDir.toString(), "local", deadPid);
        registry.register("crashed-live", "kompile", tempDir.toString(), "local", deadPid);
        registry.register("crashed-old", "kompile", tempDir.toString(), "local", deadPid);

        Instant now = Instant.now();
        registry.get("crashed-txt").orElseThrow().setStartedAt(now.minus(Duration.ofHours(72)).toString());
        registry.get("crashed-live").orElseThrow().setStartedAt(now.minus(Duration.ofHours(96)).toString());
        registry.get("crashed-old").orElseThrow().setStartedAt(now.minus(Duration.ofHours(72)).toString());
        registry.save();

        Path convDir = tempDir.resolve(".kompile").resolve("conversations");
        Files.createDirectories(convDir.resolve("crashed-live"));

        Path activeTxt = convDir.resolve("crashed-txt.txt");
        Files.writeString(activeTxt, "> hello\n");
        Files.setLastModifiedTime(activeTxt, FileTime.from(now.minus(Duration.ofHours(2))));

        Path activeLive = convDir.resolve("crashed-live").resolve("live-events.jsonl");
        Files.writeString(activeLive, "{\"type\":\"turn_start\"}\n");
        Files.setLastModifiedTime(activeLive, FileTime.from(now.minus(Duration.ofHours(1))));

        Path staleTxt = convDir.resolve("crashed-old.txt");
        Files.writeString(staleTxt, "> old\n");
        Files.setLastModifiedTime(staleTxt, FileTime.from(now.minus(Duration.ofHours(30))));

        String dryRun = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run --active-within 1440")));

        assertTrue(dryRun.contains("crashed-live"),
                "crashed long-running session with recent live-events.jsonl must match 24h window: " + dryRun);
        assertTrue(dryRun.contains("crashed-txt"),
                "crashed long-running session with recent transcript .txt must match 24h window: " + dryRun);
        assertFalse(dryRun.contains("crashed-old"),
                "crashed session whose transcript is older than 24h must stay excluded: " + dryRun);
        assertTrue(dryRun.contains("Dry run — 2 sessions would be resumed"), dryRun);
        assertTrue(dryRun.indexOf("crashed-live") < dryRun.indexOf("crashed-txt"),
                "sessions must sort newest-touched first using resolved activity: " + dryRun);

        String listing = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--list --active-within 1440")));
        assertTrue(listing.contains("LAST ACTIVE"), listing);
        assertTrue(listing.contains("crashed-live"), listing);
        assertTrue(listing.contains("crashed-txt"), listing);
        assertFalse(listing.contains("crashed-old"), listing);
    }

    @Test
    void touchActivityPersistsLastActiveAtAndQualifiesCrashedSession() {
        long deadPid = spawnDeadProcess();
        SessionRegistry registry = SessionRegistry.load();
        registry.register("touched-chat", "kompile", tempDir.toString(), "local", deadPid);
        SessionEntry stored = registry.get("touched-chat").orElseThrow();
        stored.setStartedAt(Instant.now().minus(Duration.ofHours(48)).toString());
        registry.save();

        assertFalse(registry.touchActivity("touched-chat", deadPid + 999999L),
                "mismatched PID must not mutate another owner's activity timestamp");
        assertTrue(registry.touchActivity("touched-chat", deadPid));

        SessionEntry reloaded = SessionRegistry.load().get("touched-chat").orElseThrow();
        assertNotNull(reloaded.getLastActiveAt());
        assertFalse(reloaded.getLastActiveAt().isBlank());

        String dryRun = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run --active-within 1440")));
        assertTrue(dryRun.contains("touched-chat"),
                "touched session with old startedAt and blank endedAt must qualify: " + dryRun);
        assertTrue(dryRun.contains("Dry run — 1 sessions would be resumed"), dryRun);
    }

    @Test
    void refreshStatusesDetectsRecycledPidFromProcessStartInstant() {
        SessionRegistry registry = SessionRegistry.load();
        long currentPid = ProcessHandle.current().pid();
        registry.register("recycled-pid-row", "kompile", tempDir.toString(), "local", currentPid);

        SessionEntry stored = registry.get("recycled-pid-row").orElseThrow();
        Instant tenDaysAgo = Instant.now().minus(Duration.ofDays(10));
        stored.setStartedAt(tenDaysAgo.toString());
        stored.getExtra().put(SessionEntry.PROCESS_STARTED_AT_KEY, tenDaysAgo.toString());
        registry.save();

        SessionRegistry reloaded = SessionRegistry.load();
        assertFalse(reloaded.get("recycled-pid-row").orElseThrow().isProcessAlive(),
                "a live PID whose OS process started later than the recorded processStartedAt is recycled");
        List<SessionEntry> resumable = reloaded.getResumable();
        assertEquals(1, resumable.size());
        assertEquals("recycled-pid-row", resumable.get(0).getKompileSessionId());
        assertEquals("exited", reloaded.get("recycled-pid-row").orElseThrow().getStatus());
    }

    @Test
    void restoredConversationWithoutNewChatMessagesIsNotMarkedActive() throws Exception {
        long deadPid = spawnDeadProcess();
        Instant now = Instant.now();
        Instant threeDaysAgo = now.minus(Duration.ofDays(3)).truncatedTo(ChronoUnit.SECONDS);

        Path convDir = tempDir.resolve(".kompile").resolve("conversations");
        Files.createDirectories(convDir);
        Path transcript = convDir.resolve("restored-untouched.txt");
        Files.writeString(transcript,
                "──── Conversation: restored-untouched ────\n"
                        + "Started: 2026-12-18 10:00:00\n\n"
                        + "[time:" + threeDaysAgo + "]\n"
                        + "> original question\n\n"
                        + "[agent:coder]\n"
                        + "[time:" + threeDaysAgo.plusSeconds(30) + "]\n"
                        + "< original answer\n\n"
                        + "[resumed 2026-12-21 11:00:00]\n"
                        + "CWD:     " + tempDir + "\n\n"
                        + "[system] Session ended — 1m 0s, 0 turns, ~0 est. tokens\n");
        // File mtime is NOW (just written by restore/exit).
        Files.setLastModifiedTime(transcript, FileTime.from(now));

        SessionRegistry registry = SessionRegistry.load();
        registry.register("restored-untouched", "kompile", tempDir.toString(), "local", deadPid);
        registry.touchActivity("restored-untouched", deadPid, threeDaysAgo.plusSeconds(30));
        registry.markExited("restored-untouched");

        // Re-register (restore) the existing session, then exit without adding any chat messages.
        registry.register("restored-untouched", "kompile", tempDir.toString(), "local", deadPid);
        SessionEntry restored = SessionRegistry.load().get("restored-untouched").orElseThrow();
        assertEquals(threeDaysAgo.plusSeconds(30).toString(), restored.getLastActiveAt(),
                "restoring a conversation must preserve its previous chat-message lastActiveAt");
        assertNotNull(restored.getExtra().get(SessionEntry.RESUMED_AT_KEY));
        registry.markExited("restored-untouched");

        SessionEntry afterExit = SessionRegistry.load().get("restored-untouched").orElseThrow();
        assertEquals(threeDaysAgo.plusSeconds(30), SessionRegistry.resolveLastActive(afterExit),
                "resolveLastActive must report the last chat message timestamp, not restore/exit/mtime");

        String dryRun24h = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run --active-within 1440")));
        assertFalse(dryRun24h.contains("restored-untouched"),
                "a restored conversation with no new chat messages must not qualify as active: " + dryRun24h);
    }

    @Test
    void restoredConversationBecomesActiveOnlyWhenNewChatMessageIsAdded() throws Exception {
        long deadPid = spawnDeadProcess();
        Instant now = Instant.now();
        Instant threeDaysAgo = now.minus(Duration.ofDays(3)).truncatedTo(ChronoUnit.SECONDS);

        Path convDir = tempDir.resolve(".kompile").resolve("conversations");
        Files.createDirectories(convDir);
        Path transcript = convDir.resolve("restored-messaged.txt");
        Files.writeString(transcript,
                "──── Conversation: restored-messaged ────\n"
                        + "Started: 2026-12-18 10:00:00\n\n"
                        + "[time:" + threeDaysAgo + "]\n"
                        + "> old question\n\n"
                        + "[agent:coder]\n"
                        + "[time:" + threeDaysAgo.plusSeconds(15) + "]\n"
                        + "< old answer\n\n");

        SessionRegistry registry = SessionRegistry.load();
        registry.register("restored-messaged", "kompile", tempDir.toString(), "local", deadPid);
        registry.markExited("restored-messaged");

        // Restore the conversation and add a real chat message through ChatHistory.
        registry.register("restored-messaged", "kompile", tempDir.toString(), "local", deadPid);
        ChatHistory history = new ChatHistory("restored-messaged");
        history.setOnChatMessageAdded(() -> SessionRegistry.load().touchActivity("restored-messaged", deadPid));
        history.open("(local)", "coder", false, tempDir);
        history.logUserMessage("follow-up message after restore");
        history.logAgentResponse("coder", "new answer after restore", 250L);
        history.logSystem("Session ended — 2h 0m, 1 turns");
        history.close();
        registry.markExited("restored-messaged");

        // Simulate the session sitting idle and closing two hours after the message.
        SessionEntry stored = SessionRegistry.load().get("restored-messaged").orElseThrow();
        Instant lastMessage = SessionRegistry.resolveLastActive(stored);
        assertNotNull(lastMessage);
        assertFalse(lastMessage.isBefore(now.minusSeconds(5)),
                "adding a chat message after restore must advance active time: " + lastMessage);

        String dryRun = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run --active-within 30")));
        assertTrue(dryRun.contains("restored-messaged"),
                "a restored conversation with a newly added chat message must qualify: " + dryRun);
    }

    @Test
    void closingOrInterruptingIdleSessionDoesNotAdvanceLastActivePastLastChatMessage() throws Exception {
        long deadPid = spawnDeadProcess();
        Instant now = Instant.now();
        Instant twoHoursAgo = now.minus(Duration.ofHours(2)).truncatedTo(ChronoUnit.SECONDS);

        Path convDir = tempDir.resolve(".kompile").resolve("conversations");
        Files.createDirectories(convDir);
        Path interruptedTxt = convDir.resolve("idle-interrupted.txt");
        Files.writeString(interruptedTxt,
                "──── Conversation: idle-interrupted ────\n"
                        + "Started: 2026-12-20 05:00:00\n\n"
                        + "[time:" + twoHoursAgo + "]\n"
                        + "> last real prompt\n\n"
                        + "[system] Session interrupted unexpectedly; the transcript was preserved for resume.\n");
        Files.setLastModifiedTime(interruptedTxt, FileTime.from(now));

        Path emptyTxt = convDir.resolve("zero-messages.txt");
        Files.writeString(emptyTxt,
                "──── Conversation: zero-messages ────\n"
                        + "Started: 2026-12-21 11:50:00\n\n"
                        + "[system] Session ended — 56s, 0 turns, ~0 est. tokens\n");
        Files.setLastModifiedTime(emptyTxt, FileTime.from(now));

        SessionRegistry registry = SessionRegistry.load();
        registry.register("idle-interrupted", "kompile", tempDir.toString(), "local", deadPid);
        registry.touchActivity("idle-interrupted", deadPid, twoHoursAgo);
        registry.markExited("idle-interrupted");

        registry.register("zero-messages", "kompile", tempDir.toString(), "local", deadPid);
        registry.markExited("zero-messages");

        SessionEntry interrupted = SessionRegistry.load().get("idle-interrupted").orElseThrow();
        assertEquals(twoHoursAgo, SessionRegistry.resolveLastActive(interrupted),
                "unexpected-interrupt system log must not bump lastActive past last chat message");

        SessionEntry zeroMsg = SessionRegistry.load().get("zero-messages").orElseThrow();
        assertNull(SessionRegistry.resolveLastActive(zeroMsg),
                "a conversation with zero chat messages must have null lastActive");

        String dryRun30m = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run --active-within 30")));
        assertFalse(dryRun30m.contains("idle-interrupted"),
                "session whose last chat message was 2h ago must be excluded from 30m window");
        assertFalse(dryRun30m.contains("zero-messages"),
                "session with zero chat messages must be excluded");

        String dryRun3h = captureStdout(() -> assertEquals(0,
                ResumeAllCommand.executeInline("--dry-run --active-within 180")));
        assertTrue(dryRun3h.contains("idle-interrupted"),
                "session whose last chat message was 2h ago must qualify inside 3h window");
        assertFalse(dryRun3h.contains("zero-messages"),
                "zero-message session must still be excluded inside 3h window");
    }

    @Test
    void legacyUntimestampedTranscriptRestoredWithoutNewMessageDoesNotQualify() throws Exception {
        long deadPid = spawnDeadProcess();
        Instant now = Instant.now();

        Path convDir = tempDir.resolve(".kompile").resolve("conversations");
        Files.createDirectories(convDir);
        Path restoredLegacy = convDir.resolve("legacy-restored.txt");
        Files.writeString(restoredLegacy,
                "> old legacy prompt without time marker\n\n"
                        + "< old legacy reply\n\n"
                        + "[resumed 2026-12-21 11:55:00]\n"
                        + "[system] Session ended — 10s, 0 turns\n");
        Files.setLastModifiedTime(restoredLegacy, FileTime.from(now));

        SessionRegistry registry = SessionRegistry.load();
        registry.register("legacy-restored", "kompile", tempDir.toString(), "local", deadPid);
        registry.markExited("legacy-restored");

        KompileTranscriptFormat.ChatMessageActivity activity =
                KompileTranscriptFormat.readChatMessageActivity(restoredLegacy);
        assertEquals(2, activity.messageCount());
        assertNull(activity.latestMessageTimestamp());
        assertTrue(activity.hasUntimestampedTrailingMessage());
        assertTrue(activity.hasTrailingNonMessageActivity());

        assertNull(SessionRegistry.resolveLastActive(
                SessionRegistry.load().get("legacy-restored").orElseThrow()),
                "legacy untimestamped transcript with trailing [resumed]/[system] must not use restore mtime");
    }

    @Test
    void chatHistoryCallbackFiresOnlyForLiveChatMessagesNotSystemOrHistoricalReplay() throws Exception {
        AtomicInteger notifications = new AtomicInteger();
        Instant historicalTime = Instant.parse("2026-12-10T08:00:00Z");

        ChatHistory history = new ChatHistory("callback-check");
        history.setOnChatMessageAdded(notifications::incrementAndGet);
        history.open("(local)", "coder", false, tempDir);
        history.logSystem("Login from test");
        history.logSessionTitle("Sample title");
        history.logToolCall("read", false, 5L);
        history.logHistoricalUserMessage("old imported prompt", historicalTime);
        history.logHistoricalAssistantMessage("old imported answer", historicalTime.plusSeconds(10));
        history.logHistoricalAgentResponse("claude", "old agent answer", historicalTime.plusSeconds(20));
        assertEquals(0, notifications.get(),
                "system, metadata, and historical replay writes must not fire live chat-message activity");

        KompileTranscriptFormat.ChatMessageActivity beforeLive =
                KompileTranscriptFormat.readChatMessageActivity(history.getTranscriptFile());
        assertEquals(3, beforeLive.messageCount());
        assertEquals(historicalTime.plusSeconds(20), beforeLive.latestMessageTimestamp(),
                "historical replay must preserve original turn timestamps rather than Instant.now()");

        history.logUserMessage("live user question");
        assertEquals(1, notifications.get());
        history.logAgentResponse("coder", "live assistant answer", 100L);
        assertEquals(2, notifications.get());
        history.logSystem("Session ended — 1m, 1 turns");
        assertEquals(2, notifications.get(),
                "closing system log must not fire live chat-message activity");
        history.close();
    }

    @Test
    void pruneOlderThanStillPrunesOldZeroMessageSessionsUsingLifecycleFallback() {
        SessionRegistry registry = SessionRegistry.load();
        registry.register("ancient-empty", "kompile", tempDir.toString(), "local", 0L);
        registry.markExited("ancient-empty");
        SessionEntry entry = registry.get("ancient-empty").orElseThrow();
        Instant sixtyDaysAgo = Instant.now().minus(Duration.ofDays(60));
        entry.setStartedAt(sixtyDaysAgo.toString());
        entry.setEndedAt(sixtyDaysAgo.toString());
        registry.save();

        assertEquals(1, SessionRegistry.load().pruneOlderThan(30),
                "stale zero-message entries must still be prunable by lifecycle age");
    }

    private static String captureStdout(Runnable action) {
        java.io.PrintStream original = System.out;
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        try (java.io.PrintStream capture = new java.io.PrintStream(
                output, true, java.nio.charset.StandardCharsets.UTF_8)) {
            System.setOut(capture);
            action.run();
        } finally {
            System.setOut(original);
        }
        return output.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Spawn a short-lived process and return its PID after it has exited, so
     * ProcessHandle.of(pid) reports not-alive deterministically.
     */
    private static long spawnDeadProcess() {
        try {
            String java = ProcessHandle.current().info().command()
                    .orElseThrow(() -> new IllegalStateException("Current Java command unavailable"));
            Process process = new ProcessBuilder(java, "-version").start();
            process.waitFor();
            return process.pid();
        } catch (Exception e) {
            throw new IllegalStateException("Could not spawn a dead process", e);
        }
    }
}
