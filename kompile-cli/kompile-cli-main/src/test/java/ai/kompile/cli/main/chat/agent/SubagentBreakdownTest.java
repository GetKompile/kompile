package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class SubagentBreakdownTest {

    private static SubagentBreakdown sample(String id) {
        SubagentBreakdown b = new SubagentBreakdown(id);
        b.describe("audit docs", "anthropic|claude-code|claude-haiku-4-5", "claude-haiku-4-5", List.of("read", "progress"));
        b.parentSession("kompile-task-parent-1");
        b.addSection("AGENTS.md", "/repo/AGENTS.md", "x".repeat(4_000));
        b.addSection("task message", "", "y".repeat(400));
        return b;
    }

    @Test
    void toolLoadsSkillLoadsAndResultsAreToldApart() {
        SubagentBreakdown b = sample("sa-classify");
        b.recordRequest(16_000, 200, 0, 16_000, 20_000);
        b.recordTool("ToolSearch", "{\"query\":\"select:build\"}",
                "[{\"type\":\"tool_reference\",\"tool_name\":\"mcp__kompile__build\"}]", false);
        b.recordTool("mcp__kompile__skill_manager", "{\"action\":\"get_skill\",\"name\":\"dl4j-build\"}",
                "s".repeat(8_000), false);
        b.recordTool("kompile_activate_tools", "{\"action\":\"activate\",\"group\":\"web\"}", "ok", false);
        b.recordTool("mcp__kompile__grep", "{\"pattern\":\"x\"}", "g".repeat(2_000), true);

        String text = b.render();
        assertTrue(text.contains("ToolSearch build"), text);
        assertTrue(text.contains("dl4j-build"), text);
        assertTrue(text.contains("activate_tools activate web"), text);
        assertTrue(text.contains("grep"), text);
        assertTrue(text.contains("AGENTS.md") && text.contains("/repo/AGENTS.md"), text);
        assertTrue(text.contains("First request (measured): 32.0k"), text);

        assertEquals("tool grep returned (2.0k chars ≈ 500 tokens) [error]", b.lastEvent());
    }

    @Test
    void anOutputOnlyReportIsTheRestOfThePreviousRequestNotAnotherOne() {
        // The live Claude Code worker of 2026-11-21: three requests, each reported as its start
        // (input + cache) and then its final output.
        SubagentBreakdown b = sample("sa-split");
        b.recordRequest(2, 6, 0, 33_354, 33_362);
        b.recordRequest(0, 277, 0, 0, 277);
        b.recordTool("mcp__kompile__read", "{}", "r".repeat(935), false);
        b.recordRequest(2, 8, 33_354, 664, 4_009.4);
        b.recordRequest(0, 228, 0, 0, 228);
        b.recordTool("mcp__kompile__progress", "{}", "p".repeat(102), false);
        b.recordRequest(2, 8, 34_018, 302, 3_713.8);
        b.recordRequest(0, 42, 0, 0, 42);

        String text = b.render();
        assertTrue(text.contains("\n  #3 "), text);
        assertTrue(!text.contains("\n  #4 "), "three requests, not six: " + text);
        assertTrue(text.contains("output 283"), "request 1's output is merged: " + text);
        assertTrue(text.contains("total billed-equivalent 41.6k"), text);
        assertTrue(b.lastEvent().contains("request 3 charged 3.8k"), b.lastEvent());
    }

    @Test
    void theLastEventNamesARequestThatFollowedTheLastToolCall() {
        SubagentBreakdown b = sample("sa-last");
        assertNull(b.lastEvent());
        b.recordRequest(16_000, 100, 0, 0, 16_100);
        b.recordTool("mcp__kompile__skill_manager", "{\"action\":\"get_skill\",\"name\":\"workflow\"}", "w".repeat(40_000), false);
        assertTrue(b.lastEvent().startsWith("skill \"workflow\" loaded (40.0k chars ≈ 10.0k tokens)"), b.lastEvent());
        b.recordRequest(26_000, 100, 16_000, 10_000, 22_000);
        assertTrue(b.lastEvent().contains("; then request 2 charged 22.0k"), b.lastEvent());
    }

    @Test
    void aSavedBreakdownLoadsBackAndTheCommandFindsItByIdPrefixLatestOrParentSession() throws Exception {
        SubagentBreakdown b = sample("sa-saved-1234");
        b.recordRequest(16_000, 200, 0, 16_000, 20_000);
        b.recordTool("read", "{}", "r".repeat(400), false);
        b.stopped("Token budget reached");
        b.save();
        assertTrue(Files.isRegularFile(SubagentBreakdown.fileFor("sa-saved-1234")));

        SubagentBreakdown loaded = SubagentBreakdown.load("sa-saved-1234");
        assertNotNull(loaded);
        assertEquals(b.render(), loaded.render());

        assertTrue(SubagentBreakdown.command("").contains("sa-saved-1234"));
        assertTrue(SubagentBreakdown.command("").contains("[stopped]"));
        for (String query : List.of("sa-saved-1234", "sa-saved", "latest", "kompile-task-parent-1")) {
            String text = SubagentBreakdown.command(query);
            assertTrue(text.startsWith("Subagent sa-saved-1234"), query + " -> " + text);
            assertTrue(text.contains("Stopped: Token budget reached"), text);
        }
        assertTrue(SubagentBreakdown.command("nope").startsWith("No breakdown for subagent nope"));
    }
}
