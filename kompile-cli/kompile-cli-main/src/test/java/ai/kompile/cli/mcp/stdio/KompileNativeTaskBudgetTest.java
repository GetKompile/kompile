package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.DirectSubagentRunner;
import ai.kompile.cli.main.chat.agent.SubagentBreakdown;
import ai.kompile.cli.main.chat.agent.SubagentBudget;
import ai.kompile.cli.main.chat.agent.SubagentOverheadFloor;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.FakeClaudeCode;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MCP {@code task} lane (agent=kompile) on the Claude Code transport, against a fake
 * Claude Code: a limit crossed inside a provider-run turn interrupts that turn instead of
 * waiting for it to finish, the child gets a report-only turn whose provider-side progress
 * post is recognised, and the next dispatch on a route whose measured startup overhead
 * reaches the budget is refused before any process starts.
 */
@ai.kompile.cli.main.chat.testing.TemporaryUserHome
class KompileNativeTaskBudgetTest {
    @TempDir Path workDir;
    final ObjectMapper mapper = JsonUtils.standardMapper();

    private static final String MODEL = "claude-haiku-4-5";

    /**
     * Turn 1 reports the reported run's startup context (98.6k written to cache) against a
     * 10k budget, starts a long tool and leaves the turn open: only an interrupt ends it.
     * Turn 2, the report-only turn, posts through Claude Code's own MCP tool.
     */
    private static final String OVERRIDES = """
            turn() {
              say_init
              if [ "$1" = 1 ]; then
                emit '{"type":"assistant","parent_tool_use_id":null,"message":{"id":"msg-1","type":"message","role":"assistant","model":"claude-haiku-4-5","content":[{"type":"text","text":"reading files"}],"usage":{"input_tokens":16,"output_tokens":1,"cache_read_input_tokens":0,"cache_creation_input_tokens":98600}}}'
                start_tool
                return
              fi
              emit '{"type":"assistant","parent_tool_use_id":null,"message":{"id":"msg-2","type":"message","role":"assistant","model":"claude-haiku-4-5","content":[{"type":"tool_use","id":"toolu_report","name":"mcp__kompile__progress","input":{"action":"post","summary":"stopped at the limit"}}],"usage":{"input_tokens":2,"output_tokens":20,"cache_read_input_tokens":98600,"cache_creation_input_tokens":100}}}'
              emit '{"type":"user","parent_tool_use_id":null,"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"toolu_report","content":"posted"}]}}'
              say_text "report posted"
              say_result
            }
            """;

    private KompileNativeTaskRunner runner(FakeClaudeCode fake, BackgroundProcessManager processes) {
        ChatConfig parent = new ChatConfig("openai-codex", "must-not-reach-anthropic-api", "configured", null);
        return new KompileNativeTaskRunner(workDir, null, processes, null, new TerminalRenderer(false)) {
            @Override ChatConfig loadConfiguration() { return parent; }
            @Override ToolRegistry createRegistry(ChatConfig child, AgentRegistry agents, PermissionService permissions) {
                ToolRegistry tools = super.createRegistry(child, agents, permissions);
                tools.setSubagentRunner(new DirectSubagentRunner(child, mapper, tools, permissions,
                        new TerminalRenderer(false)) {
                    @Override protected DirectLlmClient createClient(ChatConfig route, ToolContext context) {
                        assertTrue(route.isClaudeCliNative());
                        DirectLlmClient client = super.createClient(route, context);
                        fake.installBinary(client);
                        return client;
                    }
                });
                return tools;
            }
        };
    }

    private static AgentConfig request(long tokenBudget) {
        return AgentConfig.builder("kompile").modelOverride(MODEL).tokenBudget(tokenBudget).build();
    }

    @Test
    @Timeout(60)
    void limitCrossedMidTurnInterruptsAndTheReportTurnCounts() throws Exception {
        FakeClaudeCode fake = new FakeClaudeCode(workDir.resolve("fake-claude"), OVERRIDES);
        // A resolvable Kompile binary, so the child gets its Kompile MCP server as in a deployment.
        Path kompile = Files.createFile(workDir.resolve("kompile-worker")).toAbsolutePath();
        assertTrue(kompile.toFile().setExecutable(true));
        String previousBinary = System.getProperty("kompile.cli.binary");
        System.setProperty("kompile.cli.binary", kompile.toString());
        try (var processes = new BackgroundProcessManager("budget-task", workDir)) {
            KompileNativeTaskRunner nativeRunner = runner(fake, processes);

            String result = nativeRunner.run(request(10_000), "Diagnose the failure", new AtomicBoolean());

            assertFalse(fake.controls("interrupt").isEmpty(),
                    "the open turn must be interrupted at the limit, not awaited: " + result);
            fake.assertToolStopped();
            List<JsonNode> messages = fake.inputs().stream()
                    .filter(input -> "user".equals(input.path("type").asText())).toList();
            assertEquals(2, messages.size(), "the task, then one report-only turn: " + messages);
            assertTrue(messages.get(1).toString().contains("BUDGET:"),
                    "the child is told it hit its limit: " + messages.get(1));
            assertTrue(messages.get(1).toString().contains("ToolSearch"),
                    "a Claude Code child is told how to reach its deferred progress tool: " + messages.get(1));
            assertTrue(result.contains(SubagentBudget.RESULT_BUDGET_EXHAUSTED), result);
            assertFalse(result.contains(SubagentBudget.RESULT_BUDGET_EXCEEDED_NO_REPORT),
                    "the provider-side progress post must count as the report: " + result);
            assertTrue(result.contains("\nUsed: ") && result.contains("of 10.0k billed-equivalent tokens"), result);
            assertTrue(result.contains("\nLast event before ending: tool progress returned"), result);
            assertTrue(fake.argv().get(0).contains("--mcp-config") && fake.argv().get(0).contains("--tools ToolSearch"),
                    "a Kompile worker keeps no Claude Code tool but the loader: " + fake.argv().get(0));
            // vendor-prompt replace (the default): Kompile's instructions replace Claude Code's own
            // system prompt, and Claude Code's auto-memory is off.
            assertTrue(fake.argv().get(0).contains("--system-prompt-file "), fake.argv().get(0));
            assertFalse(fake.argv().get(0).contains("--append-system-prompt-file"), fake.argv().get(0));
            assertEquals("1", fake.autoMemoryDisabled().get(0));
            assertEquals("1", fake.advisorDisabled().get(0), "a worker never gets Claude Code's advisor tool");

            List<String> breakdowns = SubagentBreakdown.savedIds();
            assertEquals(1, breakdowns.size(), "one breakdown per worker run: " + breakdowns);
            String breakdown = SubagentBreakdown.command(breakdowns.get(0));
            assertTrue(breakdown.contains("Route: anthropic|claude-code|" + MODEL), breakdown);
            assertTrue(breakdown.contains("task message"), breakdown);
            assertFalse(breakdown.contains("tool definitions"), "Claude Code sends the tool schemas itself: " + breakdown);
            assertTrue(breakdown.contains("First request (measured): 98.6k"), breakdown);
            assertTrue(breakdown.contains("Stopped: "), breakdown);
            assertTrue(breakdown.contains("Claude Code's own prompt and auto-memory were replaced"), breakdown);

            SubagentOverheadFloor.Sample floor = SubagentOverheadFloor.shared()
                    .lookup("anthropic|claude-code|" + MODEL);
            assertNotNull(floor, "the first request's usage is the route's startup overhead");
            assertEquals(98_600, floor.cacheCreation());

            int launches = fake.argv().size();
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> nativeRunner.run(request(10_000), "Diagnose it again", new AtomicBoolean()));
            assertTrue(refused.getMessage().contains("Refused before launch"), refused.getMessage());
            assertEquals(launches, fake.argv().size(), "a refused run starts no Claude Code process");
        } finally {
            if (previousBinary == null) {
                System.clearProperty("kompile.cli.binary");
            } else {
                System.setProperty("kompile.cli.binary", previousBinary);
            }
        }
    }
}
