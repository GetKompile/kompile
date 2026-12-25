/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class ProcessEnforcerPolicyTest {

    @TempDir
    Path workDir;

    @BeforeEach
    void resetBefore() throws Exception {
        ProcessEnforcerPolicy.testOverride = null;
        Files.deleteIfExists(CommandEnforcerConfig.processPath());
        ProcessEnforcerPolicy.resetCache();
    }

    @AfterEach
    void resetAfter() throws Exception {
        ProcessEnforcerPolicy.testOverride = null;
        Files.deleteIfExists(CommandEnforcerConfig.processPath());
        ProcessEnforcerPolicy.resetCache();
    }

    @Test
    void emptyBanListAllowsProcessAndBashCommands() {
        assertNull(ProcessEnforcerPolicy.commandViolation("git status"));
        assertNull(ShellMandatePolicy.evaluateCommand("process", "git status"));
        assertNull(ShellMandatePolicy.evaluateCommand("bash", "git status"));
    }

    @Test
    void configuredRegexBansBlockProcessAndBashCommandsAndSegments() throws Exception {
        new CommandEnforcerConfig(true, List.of("pkill\\s+-9", "^docker\\s+system\\s+prune"))
                .save(CommandEnforcerConfig.processPath());
        ProcessEnforcerPolicy.resetCache();

        // Direct match in process tool
        EnforcerToolCallDecision procDecision = ShellMandatePolicy.evaluateCommand("process", "pkill -9 java");
        assertNotNull(procDecision);
        assertFalse(procDecision.isAllowed());
        assertTrue(procDecision.getCorrectionPrompt().contains("pkill\\s+-9"), procDecision.getCorrectionPrompt());

        // Direct match in bash tool (case-insensitive)
        EnforcerToolCallDecision bashDecision = ShellMandatePolicy.evaluateCommand("bash", "PKILL -9 node");
        assertNotNull(bashDecision);
        assertFalse(bashDecision.isAllowed());

        // Anchored regex matches inside chained command segments
        EnforcerToolCallDecision chained = ShellMandatePolicy.evaluateCommand("bash", "echo hi && docker system prune -af");
        assertNotNull(chained);
        assertFalse(chained.isAllowed());
        assertTrue(chained.getCorrectionPrompt().contains("^docker\\s+system\\s+prune"), chained.getCorrectionPrompt());

        // Unmatched commands remain allowed
        assertNull(ShellMandatePolicy.evaluateCommand("process", "git status"));
        assertNull(ShellMandatePolicy.evaluateCommand("bash", "docker ps"));
    }

    @Test
    void disablingProcessEnforcerSuspendsBansWithoutDeletingThem() throws Exception {
        new CommandEnforcerConfig(false, List.of("pkill\\s+-9"))
                .save(CommandEnforcerConfig.processPath());
        ProcessEnforcerPolicy.resetCache();

        assertFalse(ProcessEnforcerPolicy.isEnabled());
        assertNull(ProcessEnforcerPolicy.commandViolation("pkill -9 java"));
        assertNull(ShellMandatePolicy.evaluateCommand("process", "pkill -9 java"));
        assertEquals(List.of("pkill\\s+-9"), CommandEnforcerConfig.loadProcess().bannedPatterns());
    }

    @Test
    void backgroundProcessManagerEnforcesBannedPatternsOnDirectLaunch() throws Exception {
        new CommandEnforcerConfig(true, List.of("forbidden-daemon"))
                .save(CommandEnforcerConfig.processPath());
        ProcessEnforcerPolicy.resetCache();

        BackgroundProcessManager manager = new BackgroundProcessManager("proc-enforcer-test");
        try {
            IOException ex = assertThrows(IOException.class,
                    () -> manager.launch("forbidden-daemon --port 9999", "test", workDir));
            assertTrue(ex.getMessage().contains("forbidden-daemon"), ex.getMessage());
        } finally {
            manager.close();
        }
    }

    @Test
    void invalidRegexPatternIsRejected() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new CommandEnforcerConfig(true, List.of("[unclosed")));
        assertTrue(ex.getMessage().contains("Invalid regex pattern"), ex.getMessage());
    }
}
