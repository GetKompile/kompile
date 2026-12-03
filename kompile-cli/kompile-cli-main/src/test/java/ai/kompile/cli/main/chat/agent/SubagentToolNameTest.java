package ai.kompile.cli.main.chat.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ctrl+B's native Claude background offer covers Kompile's blocking task and shell tools. */
class SubagentToolNameTest {

    @Test
    void blockingTaskAndShellCallsOfferClaudeBackground() {
        for (String name : new String[]{"Agent", "Task", "Bash", "mcp__kompile__task",
                "mcp__kompile__multi_task", "mcp__kompile__quorum_task", "mcp__kompile__bash"}) {
            assertTrue(AgenticChatLoop.isClaudeBackgroundableName(name), name);
        }
    }

    @Test
    void otherToolsAreNotOfferedClaudeBackground() {
        for (String name : new String[]{"mcp__kompile__process", "mcp__kompile__crawl_source",
                "mcp__other__task", "", null}) {
            assertFalse(AgenticChatLoop.isClaudeBackgroundableName(name), String.valueOf(name));
        }
    }
}
