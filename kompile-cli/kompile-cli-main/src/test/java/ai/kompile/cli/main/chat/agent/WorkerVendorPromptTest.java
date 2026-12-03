package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.SubagentConfigCommands;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class WorkerVendorPromptTest {

    @TempDir
    Path tempDir;

    @Test
    void byDefaultAReplaceableRuntimesWorkerGetsKompilesPromptInsteadOfItsOwn() {
        Path file = tempDir.resolve("subagent-config.json");
        assertTrue(WorkerVendorPrompt.replaces(file, WorkerAgentsMd.CLAUDE_CODE));
        assertTrue(WorkerVendorPrompt.replaces(file, WorkerAgentsMd.OPENCODE));
        // Antigravity's prompt cannot be replaced; Kompile's own loop has no vendor prompt.
        assertFalse(WorkerVendorPrompt.replaces(file, WorkerAgentsMd.AGY));
        assertFalse(WorkerVendorPrompt.replaces(file, WorkerAgentsMd.PROVIDER));
    }

    @Test
    void includeKeepsOneRuntimesOwnPromptAndReplaceRestoresTheDefault() throws Exception {
        Path file = tempDir.resolve("subagent-config.json");
        SubagentConfigCommands.command(file, "agents-md agy skip");
        String status = SubagentConfigCommands.command(file, "vendor-prompt claude include");

        assertFalse(WorkerVendorPrompt.replaces(file, WorkerAgentsMd.CLAUDE_CODE));
        assertTrue(WorkerVendorPrompt.replaces(file, WorkerAgentsMd.OPENCODE));
        assertTrue(status.contains("claude-code: include — Claude Code's own prompt is kept"), status);
        assertTrue(status.contains("opencode: replace — Kompile's prompt replaces OpenCode's"), status);
        assertTrue(status.contains("agy: include — Antigravity's own prompt cannot be replaced"), status);
        // Settings of the other per-runtime key survive.
        assertEquals(WorkerAgentsMd.SKIP, WorkerAgentsMd.configuredMode(file, WorkerAgentsMd.AGY));

        SubagentConfigCommands.command(file, "vendor-prompt claude-code replace");
        assertEquals(Map.of(), WorkerVendorPrompt.configured(file));
        assertTrue(SubagentConfigCommands.command(file, "status")
                .contains("claude-code: replace — Kompile's prompt replaces Claude Code's; its auto-memory is off"));
    }

    @Test
    void aRuntimeWhosePromptCannotBeReplacedOrAnUnknownModeIsRefused() {
        Path file = tempDir.resolve("subagent-config.json");
        for (String args : List.of("vendor-prompt agy include", "vendor-prompt provider replace",
                "vendor-prompt claude-code sometimes", "vendor-prompt claude-code")) {
            assertThrows(IllegalArgumentException.class, () -> SubagentConfigCommands.command(file, args), args);
        }
        assertEquals(Map.of(), WorkerVendorPrompt.configured(file));
    }
}
