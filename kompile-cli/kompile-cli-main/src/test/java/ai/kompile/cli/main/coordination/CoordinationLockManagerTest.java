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

package ai.kompile.cli.main.coordination;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationLockManager.Acquire;
import ai.kompile.cli.main.coordination.CoordinationLockManager.LockState;
import ai.kompile.cli.main.coordination.CoordinationLockManager.Outcome;
import ai.kompile.cli.main.coordination.CoordinationLockManager.Release;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Named coordinator locks: arrival-order handoff, replacement of a holder whose process is
 * gone, and who is told what. Each session is a manager of its own with its own process id,
 * over one shared directory, clock and mail log.
 */
class CoordinationLockManagerTest {

    private static final String LANE = "workflow-lane";
    private static final long A_PID = 101, B_PID = 202, C_PID = 303;
    /** The short-lived command that takes a lock for a script, the script, and a script it starts. */
    private static final long CLI_PID = 900, SCRIPT_PID = 5001, NESTED_PID = 5002;

    private record Mail(String owner, String text) { }

    @TempDir Path directory;
    private Instant now = Instant.parse("2026-11-14T00:00:00Z");
    private final Set<Long> gone = new HashSet<>();
    private final List<Mail> mail = new ArrayList<>();
    /** Sends still to fail, to stand in for a mailbox that cannot be written. */
    private final AtomicInteger failingSends = new AtomicInteger();

    private CoordinationLockManager session(long pid) {
        return new CoordinationLockManager(directory, JsonUtils.standardMapper(), (owner, text) -> {
            if (failingSends.getAndUpdate(left -> Math.max(0, left - 1)) > 0) throw new IOException("mailbox full");
            mail.add(new Mail(owner, text));
        }, () -> now, candidate -> !gone.contains(candidate), pid);
    }

    private void pass(Duration time) {
        now = now.plus(time);
    }

    private List<Mail> mailTo(String owner) {
        return mail.stream().filter(sent -> sent.owner().equals(owner)).toList();
    }

    private LockState lane(CoordinationLockManager session) throws IOException {
        return session.query().stream().filter(lock -> lock.getName().equals(LANE)).findFirst().orElse(null);
    }

    @Test
    void aFreeLockIsTakenAtOnceAndTheNextSessionQueuesBehindIt() throws IOException {
        CoordinationLockManager a = session(A_PID), b = session(B_PID);

        Acquire first = a.acquire(LANE, "session-a", "builder", "cpu build 70");
        Acquire second = b.acquire(LANE, "session-b", "tester", "cuda tests");

        assertEquals(Outcome.ACQUIRED, first.outcome());
        assertTrue(mailTo("session-a").size() == 1 && mail.size() == 1, "only the holder is told: " + mail);
        assertEquals(Outcome.QUEUED, second.outcome());
        assertEquals(1, second.position());
        assertEquals("session-a", second.lock().getHolder().getOwner());
        String told = mailTo("session-a").get(0).text();
        assertTrue(told.contains("tester (session-b) is waiting for lock `workflow-lane`"), told);
        assertTrue(told.contains("It wants it for: cuda tests") && told.contains("release_lock lock_name=workflow-lane"), told);
        assertTrue(a.holds(LANE, "session-a"));
        assertFalse(b.holds(LANE, "session-b"));
    }

    @Test
    void releaseHandsTheLockToTheFirstWaiterAndWakesOnlyThatSession() throws IOException {
        CoordinationLockManager a = session(A_PID), b = session(B_PID), c = session(C_PID);
        a.acquire(LANE, "session-a", null, null);
        b.acquire(LANE, "session-b", null, "cuda tests");
        pass(Duration.ofSeconds(5));
        c.acquire(LANE, "session-c", null, null);
        mail.clear();

        Release released = a.release(LANE, "session-a");

        assertTrue(released.changed());
        assertTrue(released.detail().contains("now held by session-b"), released.detail());
        assertEquals(List.of("session-b"), mail.stream().map(Mail::owner).toList());
        String grant = mail.get(0).text();
        assertTrue(grant.contains("Lock `workflow-lane` is now yours: session-a released it"), grant);
        assertTrue(grant.contains("You asked for it for: cuda tests"), grant);
        assertTrue(grant.contains("1 session(s) are waiting behind you"), grant);
        assertTrue(lane(a).isHolderNotified());
        assertEquals(1, c.acquire(LANE, "session-c", null, null).position(), "the queue moved up");

        // A session that never waited cannot jump the queue of a lock that is being handed over.
        b.release(LANE, "session-b");
        assertEquals("session-c", lane(a).getHolder().getOwner());
        assertEquals(Outcome.QUEUED, a.acquire(LANE, "session-a", null, null).outcome());
    }

    @Test
    void askingAgainKeepsThePlaceInLineAndTellsTheHolderOnce() throws IOException {
        CoordinationLockManager a = session(A_PID), b = session(B_PID), c = session(C_PID);
        a.acquire(LANE, "session-a", null, null);
        b.acquire(LANE, "session-b", null, null);
        c.acquire(LANE, "session-c", null, null);

        assertEquals(1, b.acquire(LANE, "session-b", null, null).position());
        assertEquals(2, c.acquire(LANE, "session-c", null, null).position());
        assertEquals(Outcome.ALREADY_HELD, a.acquire(LANE, "session-a", null, null).outcome());
        assertEquals(2, mailTo("session-a").size(), "one notice per session that started waiting");
    }

    @Test
    void aHolderWhoseProcessIsGoneIsReplacedOnlyAfterTheGrace() throws IOException {
        CoordinationLockManager a = session(A_PID), b = session(B_PID);
        a.acquire(LANE, "session-a", "builder", null);
        b.acquire(LANE, "session-b", null, null);
        mail.clear();
        gone.add(A_PID);

        b.maintain("session-b");
        assertEquals("session-a", lane(b).getHolder().getOwner(), "a restart is not an exit");
        pass(CoordinationLockManager.MISSING_GRACE.minusSeconds(1));
        b.maintain("session-b");
        assertEquals("session-a", lane(b).getHolder().getOwner());

        pass(Duration.ofSeconds(1));
        b.maintain("session-b");

        assertEquals("session-b", lane(b).getHolder().getOwner());
        assertEquals(1, mailTo("session-b").size());
        assertTrue(mailTo("session-b").get(0).text().contains("builder (session-a) ended without releasing it"),
                mailTo("session-b").get(0).text());
    }

    @Test
    void aSessionWhoseToolHostRestartedKeepsItsLock() throws IOException {
        CoordinationLockManager firstHost = session(A_PID), b = session(B_PID);
        firstHost.acquire(LANE, "session-a", null, null);
        b.acquire(LANE, "session-b", null, null);
        gone.add(A_PID);
        b.maintain("session-b");
        pass(Duration.ofSeconds(30));

        session(404).maintain("session-a");
        pass(CoordinationLockManager.MISSING_GRACE.multipliedBy(2));
        b.maintain("session-b");

        assertEquals("session-a", lane(b).getHolder().getOwner());
        assertEquals(404, lane(b).getHolder().getPid());
        assertNull(lane(b).getHolder().getMissingSince());
    }

    @Test
    void aWaiterThatIsGoneIsPassedOverAndLaterDropped() throws IOException {
        CoordinationLockManager a = session(A_PID), b = session(B_PID), c = session(C_PID);
        a.acquire(LANE, "session-a", null, null);
        b.acquire(LANE, "session-b", null, null);
        c.acquire(LANE, "session-c", null, null);
        gone.add(B_PID);

        a.release(LANE, "session-a");

        assertEquals("session-c", lane(c).getHolder().getOwner());
        assertEquals(1, lane(c).getWaiters().size(), "kept through the grace in case its host is restarting");
        pass(CoordinationLockManager.MISSING_GRACE);
        c.maintain("session-c");
        assertTrue(lane(c).getWaiters().isEmpty());
    }

    @Test
    void aGrantThatCouldNotBeDeliveredIsSentAgainUntilItIs() throws IOException {
        CoordinationLockManager a = session(A_PID), b = session(B_PID);
        a.acquire(LANE, "session-a", null, null);
        b.acquire(LANE, "session-b", null, null);
        mail.clear();
        failingSends.set(1);

        a.release(LANE, "session-a");

        assertEquals("session-b", lane(a).getHolder().getOwner());
        assertFalse(lane(a).isHolderNotified());
        assertTrue(mail.isEmpty());
        a.maintain("session-a");
        assertTrue(mail.isEmpty(), "not resent before the retry interval");

        pass(CoordinationLockManager.NOTICE_RETRY);
        a.maintain("session-a");

        assertEquals(1, mailTo("session-b").size());
        assertTrue(lane(a).isHolderNotified());
        pass(CoordinationLockManager.NOTICE_RETRY);
        a.maintain("session-a");
        assertEquals(1, mailTo("session-b").size(), "told once");
    }

    @Test
    void aHolderThatLearnsOfItsLockByAskingIsNotAlsoMailed() throws IOException {
        CoordinationLockManager a = session(A_PID), b = session(B_PID);
        a.acquire(LANE, "session-a", null, null);
        b.acquire(LANE, "session-b", null, null);
        gone.add(A_PID);
        b.maintain("session-b");
        pass(CoordinationLockManager.MISSING_GRACE);
        mail.clear();

        Acquire asked = b.acquire(LANE, "session-b", null, null);

        assertEquals(Outcome.ALREADY_HELD, asked.outcome());
        assertTrue(mail.isEmpty(), mail.toString());
        assertTrue(lane(b).isHolderNotified());
    }

    @Test
    void theHolderIsRemindedWhileSessionsStillWait() throws IOException {
        CoordinationLockManager a = session(A_PID), b = session(B_PID);
        a.acquire(LANE, "session-a", null, "long build");
        b.acquire(LANE, "session-b", null, null);
        mail.clear();

        pass(CoordinationLockManager.REMINDER_INTERVAL.minusSeconds(1));
        b.maintain("session-b");
        assertTrue(mail.isEmpty());
        pass(Duration.ofSeconds(1));
        b.maintain("session-b");
        a.maintain("session-a");

        assertEquals(1, mailTo("session-a").size(), "one reminder per interval, whoever runs the pass");
        String reminder = mailTo("session-a").get(0).text();
        assertTrue(reminder.contains("session-b is still waiting") && reminder.contains("(15 min) for: long build"), reminder);

        b.release(LANE, "session-b");
        pass(CoordinationLockManager.REMINDER_INTERVAL);
        a.maintain("session-a");
        assertEquals(1, mailTo("session-a").size(), "nobody waits any more");
    }

    @Test
    void aWaiterCanLeaveAndOnlyTheHolderReleases() throws IOException {
        CoordinationLockManager a = session(A_PID), b = session(B_PID), c = session(C_PID);
        a.acquire(LANE, "session-a", null, null);
        b.acquire(LANE, "session-b", null, null);

        Release stranger = c.release(LANE, "session-c");
        assertFalse(stranger.changed());
        assertTrue(stranger.detail().contains("held by session-a"), stranger.detail());
        assertEquals("session-a", lane(a).getHolder().getOwner());

        assertEquals("left the queue", b.release(LANE, "session-b").detail());
        assertTrue(lane(a).getWaiters().isEmpty());

        assertEquals("released; nobody was waiting", a.release(LANE, "session-a").detail());
        assertNull(lane(a), "a lock nobody holds or waits for leaves no record");
        assertFalse(Files.exists(directory.resolve(LANE + ".lock.json")));
        assertFalse(a.release(LANE, "session-a").changed());
    }

    @Test
    void takingALockByForceTellsTheHolderAndPassesItOn() throws IOException {
        CoordinationLockManager a = session(A_PID), b = session(B_PID), c = session(C_PID);
        a.acquire(LANE, "session-a", null, null);
        b.acquire(LANE, "session-b", null, null);
        mail.clear();

        assertThrows(IllegalArgumentException.class, () -> c.forceRelease(LANE, "the user", " "));
        Release forced = c.forceRelease(LANE, "the user", "session-a is stuck on a prompt");

        assertTrue(forced.changed());
        assertEquals("session-b", lane(a).getHolder().getOwner());
        String lost = mailTo("session-a").get(0).text();
        assertTrue(lost.contains("was taken from you by the user: session-a is stuck on a prompt"), lost);
        assertTrue(mailTo("session-b").get(0).text().contains("it was taken from session-a by the user"),
                mailTo("session-b").get(0).text());
        assertFalse(c.forceRelease("free-lock", "the user", "cleanup").changed());
    }

    @Test
    void aScriptHoldsTheLockExactlyAsLongAsItsProcessLives() throws IOException {
        CoordinationLockManager cli = session(CLI_PID), b = session(B_PID);

        Acquire held = cli.acquireFor(LANE, "cli-5001", List.of(SCRIPT_PID, 1L), "script (pid 5001)", "native build");
        gone.add(CLI_PID); // the command that took the lock for the script has already exited

        assertEquals(Outcome.ACQUIRED, held.outcome());
        assertEquals(SCRIPT_PID, held.lock().getHolder().getPid());
        assertFalse(Files.readString(directory.resolve(LANE + ".lock.json")).contains("bound"),
                "nothing in the file marks a script's lock, so a host of an older build cannot drop the mark");
        assertEquals(Outcome.QUEUED, b.acquire(LANE, "session-b", null, null).outcome());
        pass(CoordinationLockManager.MISSING_GRACE.multipliedBy(3));
        b.maintain("session-b");
        assertEquals("cli-5001", lane(b).getHolder().getOwner(), "a running script is never timed out");

        mail.clear();
        gone.add(SCRIPT_PID);
        b.maintain("session-b");

        assertEquals("session-b", lane(b).getHolder().getOwner(), "a script that exited gets no grace");
        assertThrows(IllegalArgumentException.class,
                () -> cli.acquireFor(LANE, "session-x", List.of(SCRIPT_PID), null, null),
                "what is a process is read from the owner id, so a process must have a process's id");
        String grant = mailTo("session-b").get(0).text();
        assertTrue(grant.contains("script (pid 5001) (cli-5001) finished"), grant);
    }

    @Test
    void aScriptWaitsInLineLikeASessionAndTheHolderIsTold() throws IOException {
        CoordinationLockManager a = session(A_PID), cli = session(CLI_PID), b = session(B_PID);
        a.acquire(LANE, "session-a", null, null);

        Acquire queued = cli.acquireFor(LANE, "cli-5001", List.of(SCRIPT_PID, 1L), "script (pid 5001)", "cuda tests");
        b.acquire(LANE, "session-b", null, null);

        assertEquals(Outcome.QUEUED, queued.outcome());
        assertEquals(1, queued.position());
        String told = mailTo("session-a").get(0).text();
        assertTrue(told.contains("script (pid 5001) (cli-5001) is waiting for lock `workflow-lane`"), told);

        a.release(LANE, "session-a");
        Acquire polled = cli.acquireFor(LANE, "cli-5001", List.of(SCRIPT_PID, 1L), null, null);

        assertEquals(Outcome.ALREADY_HELD, polled.outcome());
        assertEquals(SCRIPT_PID, polled.lock().getHolder().getPid(), "the lock follows the script, not the command");
        gone.add(SCRIPT_PID);
        assertEquals(Outcome.ALREADY_HELD, b.acquire(LANE, "session-b", null, null).outcome(),
                "the next in line has it as soon as the script is gone");
    }

    @Test
    void aProcessStartedByTheHolderRunsUnderItsLock() throws IOException {
        CoordinationLockManager host = session(A_PID), cli = session(CLI_PID);
        host.acquire(LANE, "session-a", null, null);

        Acquire wrapper = cli.acquireFor(LANE, "cli-5001", List.of(SCRIPT_PID, A_PID, 1L), null, null);
        Acquire nested = cli.acquireFor(LANE, "cli-5002", List.of(NESTED_PID, SCRIPT_PID, A_PID, 1L), null, null);
        Acquire stranger = cli.acquireFor(LANE, "cli-7001", List.of(7001L, B_PID, 1L), "script (pid 7001)", null);

        assertEquals(Outcome.COVERED, wrapper.outcome());
        assertTrue(wrapper.held());
        assertEquals(Outcome.COVERED, nested.outcome());
        assertEquals(Outcome.QUEUED, stranger.outcome(), "a script nobody under the lock started waits its turn");
        LockState lane = lane(host);
        assertEquals("session-a", lane.getHolder().getOwner(), "running under a lock does not take it");
        assertEquals(List.of(SCRIPT_PID, NESTED_PID), lane.getWorkers());
        String listing = CoordinationLockManager.describe(List.of(lane));
        assertTrue(listing.contains("[2 process(es) running under it]"), listing);
        assertThrows(IllegalArgumentException.class, () -> cli.acquireFor(LANE, "cli-1", List.of(), null, null));
    }

    @Test
    void theLockIsKeptWhileWorkStartedUnderItStillRuns() throws IOException {
        CoordinationLockManager host = session(A_PID), cli = session(CLI_PID), b = session(B_PID);
        host.acquire(LANE, "session-a", null, null);
        cli.acquireFor(LANE, "cli-5001", List.of(SCRIPT_PID, A_PID), null, null);
        b.acquire(LANE, "session-b", null, null);

        gone.add(A_PID); // the holder's tool host is gone and nothing re-stamps the lock
        b.maintain("session-b");
        pass(CoordinationLockManager.MISSING_GRACE.plusSeconds(1));
        b.maintain("session-b");

        assertEquals("session-a", lane(b).getHolder().getOwner(), "its build is still running");
        assertEquals(Outcome.COVERED,
                cli.acquireFor(LANE, "cli-5002", List.of(NESTED_PID, SCRIPT_PID), null, null).outcome(),
                "a later step of that build still runs under the lock");

        gone.add(SCRIPT_PID);
        gone.add(NESTED_PID);
        b.maintain("session-b");

        assertEquals("session-b", lane(b).getHolder().getOwner());
        assertTrue(lane(b).getWorkers().isEmpty());
    }

    @Test
    void locksAreIndependentAndNamesAreChecked() throws IOException {
        CoordinationLockManager a = session(A_PID), b = session(B_PID);
        assertEquals(Outcome.ACQUIRED, a.acquire("cuda-device-0", "session-a", null, null).outcome());
        assertEquals(Outcome.ACQUIRED, b.acquire("cuda-device-1", "session-b", null, null).outcome());
        assertEquals(2, a.query().size());
        String listing = CoordinationLockManager.describe(a.query());
        assertTrue(listing.contains("cuda-device-0: held by session-a") && listing.contains("cuda-device-1: held by session-b"), listing);
        assertEquals("No coordinator locks are held or waited for.", CoordinationLockManager.describe(List.of()));

        for (String bad : new String[]{"", "../escape", "has space", ".hidden", "a".repeat(65)}) {
            assertThrows(IllegalArgumentException.class, () -> a.acquire(bad, "session-a", null, null), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> a.acquire(LANE, " ", null, null));
    }
}
