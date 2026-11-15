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

package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.common.util.JsonUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests the static lane enforcer: lock utilities in a shell tool call, and private scripts
 * that take a lock, are banned (default on) and routed to the harness lane, while the
 * project's own scripts and commands that merely name a lock utility stay allowed.
 */
class LaneEnforcerPolicyTest {

    /** The chain script three sessions ran: take the lane's lock file, wait, then build. */
    private static final String CHAIN_SCRIPT = """
            #!/usr/bin/env bash
            # Takes the workflow lane first, then runs the gate. flock is only named here.
            set -uo pipefail
            ROOT=/srv/checkout
            exec 9>>"$ROOT/.agent-workflow.lock"
            flock -w 14400 9 || { echo "lane wait timed out"; exit 4; }
            bash tools/gate.sh nd4j-native
            """;

    @TempDir Path temp;
    private Path project;
    private Path scratch;

    @BeforeEach
    void layOutAProjectAndAPrivateDirectory() throws IOException {
        project = Files.createDirectories(temp.resolve("checkout"));
        Files.createDirectories(project.resolve(".git"));
        scratch = Files.createDirectories(temp.resolve("session-scripts"));
    }

    @AfterEach
    void restoreToggle() {
        LaneEnforcerPolicy.testOverride = null;
        LaneEnforcerPolicy.resetCache();
    }

    private Path script(Path directory, String name, String body) throws IOException {
        Files.createDirectories(directory);
        return Files.writeString(directory.resolve(name), body);
    }

    private EnforcerToolCallDecision decide(String command) {
        return ShellMandatePolicy.evaluateCommand("bash", command, project);
    }

    private void assertLaneBlocked(String command) {
        EnforcerToolCallDecision decision = decide(command);
        assertNotNull(decision, "expected BLOCK for: " + command);
        assertFalse(decision.isAllowed(), "expected BLOCK for: " + command);
        assertTrue(decision.getViolations().get(0).contains("lane enforcer"),
                "violation should name the lane enforcer: " + decision.getViolations().get(0));
        assertTrue(decision.getViolations().get(0).contains("`process action=launch`"),
                "violation should point at the harness lane: " + decision.getViolations().get(0));
        assertTrue(decision.getViolations().get(0).contains("action=query_activities"),
                "violation should say where the queue is visible: " + decision.getViolations().get(0));
    }

    private void assertAllowed(String command) {
        assertNull(decide(command), "expected ALLOW for: " + command);
    }

    @Test
    void lockUtilitiesAreBannedInAToolCall() {
        for (String command : new String[]{
                "flock -n /var/lock/build.lock true",
                "flock -w 600 -E 3 /srv/checkout/.agent-workflow.lock bash chain.sh",
                "timeout 60 flock 9",
                "git status && flock -u 9",
                "bash -c 'date; flock -w 30 9'",
                "/usr/bin/flock -x 9",
                "lockfile -r 5 /var/lock/build.lock",
                "dotlockfile -l build.lock",
                "setlock -n build.lock true"}) {
            assertLaneBlocked(command);
        }
    }

    @Test
    void namingALockUtilityIsNotRunningOne() {
        for (String command : new String[]{
                "command -v flock", "which flock", "echo flock -w 30 9",
                "git log --grep=flock", "git show HEAD:tools/flock.md"}) {
            assertAllowed(command);
        }
    }

    @Test
    void aPrivateScriptThatTakesALockIsBlockedHoweverItIsRun() throws IOException {
        Path chain = script(scratch, "b69_chain.sh", CHAIN_SCRIPT);
        for (String command : new String[]{
                "bash " + chain,
                "bash -x " + chain + " nd4j-native",
                "bash -o pipefail " + chain,
                "git status && bash " + chain,
                "source " + chain,
                ". " + chain,
                chain.toString(),
                "nohup " + chain + " nd4j-native"}) {
            assertLaneBlocked(command);
        }
        String violation = decide("bash " + chain).getViolations().get(0);
        assertTrue(violation.contains("line 6") && violation.contains("`flock`"),
                "the violation should name the line that takes the lock: " + violation);
    }

    @Test
    void locksInsideFunctionsAndConditionsAreSeen() throws IOException {
        assertLaneBlocked("bash " + script(scratch, "function.sh", """
                lane_drop() { flock -u 9; exec 9>&-; }
                """));
        assertLaneBlocked("bash " + script(scratch, "condition.sh", """
                if ! flock -n 9; then
                  exit 3
                fi
                """));
        assertLaneBlocked("bash " + script(scratch, "subshell.sh", """
                (flock -x 200
                 date) 200>build.lock
                """));
        assertLaneBlocked("bash " + script(scratch, "keyword.sh", """
                function lane_take {
                  flock -w 30 9
                }
                """));
    }

    @Test
    void aSiblingRepositorysOwnScriptsAreNotPrivateScripts() throws IOException {
        Path sibling = Files.createDirectories(temp.resolve("sibling-checkout"));
        Files.createDirectories(sibling.resolve(".git"));
        Path wrapper = script(sibling.resolve("tools/agent-workflow"), "native_build.sh", CHAIN_SCRIPT);

        // Called from this project by absolute path, as a session working across two checkouts does.
        assertAllowed("bash " + wrapper + " cuda tag");
        assertAllowed(wrapper + " cuda tag");
        assertAllowed("cd " + sibling + " && bash " + wrapper + " cpu tag");
        // The same script outside any repository is still a private one.
        assertLaneBlocked("bash " + script(scratch, "native_build.sh", CHAIN_SCRIPT) + " cuda tag");
    }

    @Test
    void theProjectsOwnScriptsMayGuardThemselvesWithALock() throws IOException {
        script(project.resolve("tools"), "native_build.sh", CHAIN_SCRIPT);
        assertAllowed("bash tools/native_build.sh cpu");
        assertAllowed("bash " + project.resolve("tools/native_build.sh") + " cpu");
        assertAllowed("tools/native_build.sh cpu");
        assertNull(ShellMandatePolicy.evaluateCommand("bash", "bash ../tools/native_build.sh cpu",
                Files.createDirectories(project.resolve("platform-tests"))),
                "a subdirectory of the project still resolves to the same project");
    }

    @Test
    void aPrivateScriptThatTakesNoLockIsAllowed() throws IOException {
        assertAllowed("bash " + script(scratch, "probe.sh", """
                #!/usr/bin/env bash
                # Run under: flock -w 600 lane.lock bash probe.sh
                command -v flock >/dev/null 2>&1 || echo 'flock is required'
                echo "flock -n 9 would go here"
                git status
                """));
    }

    @Test
    void whatCannotBeReadIsNotGuessedAt() throws IOException {
        assertAllowed("bash \"$SCRIPTS/chain.sh\"");
        assertAllowed("bash " + scratch.resolve("missing.sh"));
        assertAllowed("bash -c 'git status'");
        // Executed directly without a shell shebang: not a shell script, so not read as one.
        assertAllowed(script(scratch, "notes.txt", "flock -w 30 9\n").toString());
    }

    @Test
    void theProviderHookResolvesScriptsAgainstTheEventDirectory() throws IOException {
        Path chain = script(scratch, "chain.sh", CHAIN_SCRIPT);
        script(project.resolve("tools"), "native_build.sh", CHAIN_SCRIPT);
        String blocked = JsonUtils.standardMapper().createObjectNode()
                .put("command", "bash " + chain).toString();
        String allowed = JsonUtils.standardMapper().createObjectNode()
                .put("command", "bash tools/native_build.sh cpu").toString();
        for (String tool : new String[]{"Bash", "mcp__kompile__bash"}) {
            assertNotNull(ShellMandatePolicy.evaluateFromSerializedArgs(tool, blocked, project));
            assertNull(ShellMandatePolicy.evaluateFromSerializedArgs(tool, allowed, project));
        }
        String launch = JsonUtils.standardMapper().createObjectNode()
                .put("action", "launch").put("command", "bash " + chain).toString();
        assertNotNull(ShellMandatePolicy.evaluateFromSerializedArgs("mcp__kompile__process", launch, project));
    }

    @Test
    void disablingTheToggleRestoresHandRolledLocks() throws IOException {
        Path chain = script(scratch, "chain.sh", CHAIN_SCRIPT);
        LaneEnforcerPolicy.testOverride = false;
        assertAllowed("flock -n /var/lock/build.lock true");
        assertAllowed("bash " + chain);
        assertNull(LaneEnforcerPolicy.headViolation("flock"));
        LaneEnforcerPolicy.testOverride = true;
        assertNotNull(LaneEnforcerPolicy.headViolation("flock"));
        assertNull(LaneEnforcerPolicy.headViolation("git"));
    }

    @Test
    void theEnforcerOnlyAppliesToShellTools() {
        assertNull(ShellMandatePolicy.evaluateCommand("grep", "flock"));
        assertNull(ShellMandatePolicy.evaluateCommand("edit_coordinator", "flock -n 9"));
    }
}
