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

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.DirectLlmClient.StreamResult;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.McpToolAnnotations;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The loop's memory-before-response gate, for native and provider-run tool loops. */
@TemporaryUserHome
class AgenticChatLoopMemoryMandateTest {

    @TempDir
    Path workingDirectory;

    private final ObjectMapper mapper = JsonUtils.standardMapper();
    private final AtomicInteger memoryExecutions = new AtomicInteger();
    private final AtomicInteger otherExecutions = new AtomicInteger();

    private static final String RECALL_INPUT = "{\"action\":\"recall\",\"query\":\"topic\"}";
    private static final String NO_MATCHES = "No memory matches for query='topic' type=''";

    @Test
    void answerWithoutMemoryIsHeldUntilTheAgentCallsMemoryThenAnswersAgain() {
        ScriptedClient client = new ScriptedClient(call -> switch (call) {
            case 1 -> text("first answer");
            case 2 -> toolCall("memory");
            default -> text("final answer");
        });
        String output = newLoop(client, true).chat("what changed?",
                "memory-" + UUID.randomUUID(), "coder", "default", false);

        assertEquals(3, client.calls, "answer, correction -> memory call, final answer");
        assertTrue(client.userMessages.get(1).startsWith(MemoryResponseMandate.MARKER),
                "the correction is fed back in the same turn");
        assertEquals(1, memoryExecutions.get());
        assertTrue(output.contains("final answer"));
    }

    @Test
    void successfulRecallWithNoMatchesPassesWithoutCorrection() {
        ScriptedClient client = new ScriptedClient(call -> call == 1 ? toolCall("memory") : text("answer"));
        String output = newLoop(client, true).chat("hi", "memory-" + UUID.randomUUID(), "coder", "default", false);
        assertEquals(2, client.calls);
        assertEquals(NO_MATCHES, client.toolOutputs.get(1));
        assertTrue(client.userMessages.stream().noneMatch(m -> m.contains(MemoryResponseMandate.MARKER)));
        assertTrue(output.contains("answer"));
    }

    @Test
    void successfulSaveDoesNotSatisfyTheGate() {
        assertRecallStillRequired(mapper.createObjectNode().put("action", "save")
                .put("name", "test-note").put("memoryType", "project")
                .put("description", "Test note").put("content", "A test note"), "saved");
    }

    @Test
    void failedRecallDoesNotSatisfyTheGate() {
        assertRecallStillRequired(mapper.createObjectNode().put("action", "recall")
                .put("query", "unavailable topic"), "memory unavailable");
    }

    @Test
    void memoryRunByTheProvidersOwnToolLoopCounts() {
        // Claude Code / OpenCode run their tools themselves and report them through the
        // provider activity listener; the loop sees only the final text.
        ScriptedClient client = new ScriptedClient(call -> text("vendor answer"));
        client.providerToolName = "mcp__kompile__memory";
        newLoop(client, true).chat("hi", "memory-" + UUID.randomUUID(), "coder", "default", false);
        assertEquals(1, client.calls);
        assertEquals(0, memoryExecutions.get(), "the provider ran memory, not the loop");
    }

    @Test
    void correctionsAreBoundedSoTheTurnStillEnds() {
        ScriptedClient client = new ScriptedClient(call -> text("stubborn answer " + call));
        String output = newLoop(client, true).chat("hi",
                "memory-" + UUID.randomUUID(), "coder", "default", false);
        assertEquals(1 + MemoryResponseMandate.DEFAULT_MAX_CORRECTIONS, client.calls);
        assertTrue(output.contains("stubborn answer"));
    }

    @Test
    void projectOptOutDisablesTheGate() throws Exception {
        EnforcerConfig config = new EnforcerConfig();
        config.setMemoryBeforeResponse(false);
        config.save(workingDirectory);
        ScriptedClient client = new ScriptedClient(call -> text("answer"));
        newLoop(client, true).chat("hi", "memory-" + UUID.randomUUID(), "coder", "default", false);
        assertEquals(1, client.calls);
    }

    @Test
    void sessionsWithoutTheMemoryToolAreNotHeld() {
        ScriptedClient client = new ScriptedClient(call -> text("answer"));
        newLoop(client, false).chat("hi", "memory-" + UUID.randomUUID(), "coder", "default", false);
        assertEquals(1, client.calls);
    }

    @Test
    void eachTurnNeedsItsOwnMemoryCall() {
        ScriptedClient client = new ScriptedClient(call -> switch (call) {
            case 1 -> toolCall("memory");
            case 2 -> text("turn one");
            case 3 -> text("turn two without memory");
            case 4 -> toolCall("memory");
            default -> text("turn two final");
        });
        AgenticChatLoop loop = newLoop(client, true);
        String session = "memory-" + UUID.randomUUID();
        loop.chat("one", session, "coder", "default", false);
        loop.chat("two", session, "coder", "default", false);
        assertEquals(5, client.calls);
        assertTrue(client.userMessages.get(3).startsWith(MemoryResponseMandate.MARKER));
        assertFalse(client.userMessages.get(2).contains(MemoryResponseMandate.MARKER));
    }

    @Test
    void anAnswerTheGateSendsBackIsNeverShown() {
        ScriptedClient client = new ScriptedClient(call -> switch (call) {
            case 1 -> text("premature answer");
            case 2 -> toolCall("memory");
            default -> text("final answer");
        });
        AgenticChatLoop loop = newLoop(client, true);
        StringBuilder shown = new StringBuilder();
        loop.backgroundActiveTurn(shown::append);
        loop.chat("what changed?", "memory-" + UUID.randomUUID(), "coder", "default", false);

        assertTrue(shown.toString().contains("final answer"), shown.toString());
        assertFalse(shown.toString().contains("premature answer"),
                "the answer no memory call preceded must not reach the screen: " + shown);
    }

    @Test
    void providerTurnEndAStopHookRejectedIsDroppedForTheAnswerAfterMemory() {
        // Claude Code: the model ends its response, the Stop hook blocks, the model then
        // calls memory and answers again - all inside one provider call.
        ScriptedClient client = new ScriptedClient(call -> text(""));
        client.inCall = (listener, output) -> {
            output.accept("early answer");
            listener.onModelEndedTurn();
            output.accept("\n");
            listener.onToolStart("m1", "mcp__kompile__memory", RECALL_INPUT);
            listener.onToolComplete("m1", "mcp__kompile__memory", "recalled", 0, false);
            output.accept("restated answer");
            listener.onModelEndedTurn();
        };
        AgenticChatLoop loop = newLoop(client, true);
        StringBuilder shown = new StringBuilder();
        loop.backgroundActiveTurn(shown::append);
        loop.chat("hi", "memory-" + UUID.randomUUID(), "coder", "default", false);

        assertEquals(1, client.calls, "the provider's own memory call satisfies the gate");
        assertTrue(shown.toString().contains("restated answer"), shown.toString());
        assertFalse(shown.toString().contains("early answer"), shown.toString());
    }

    @Test
    void narrationBeforeTheTurnsMemoryCallIsNeverShown() {
        // Claude Code: the agent narrates, its tool is refused by the PreToolUse gate, it
        // calls memory, then narrates again and answers.
        ScriptedClient client = new ScriptedClient(call -> text(""));
        client.inCall = (listener, output) -> {
            output.accept("Checking the build log first.");
            listener.onToolStart("b1", "mcp__kompile__grep", "{}");
            listener.onToolComplete("b1", "mcp__kompile__grep", MemoryResponseMandate.toolGateRefusal("grep"), 2, true);
            listener.onToolStart("m1", "mcp__kompile__memory", RECALL_INPUT);
            listener.onToolComplete("m1", "mcp__kompile__memory", "recalled", 0, false);
            output.accept("Now checking the build log.");
            output.accept("done");
        };
        AgenticChatLoop loop = newLoop(client, true);
        StringBuilder shown = new StringBuilder();
        loop.backgroundActiveTurn(shown::append);
        loop.chat("hi", "memory-" + UUID.randomUUID(), "coder", "default", false);

        assertFalse(shown.toString().contains("Checking the build log first."), shown.toString());
        assertTrue(shown.toString().contains("Now checking the build log."), shown.toString());
        assertTrue(shown.toString().contains("done"), shown.toString());
    }

    @Test
    void exhaustedCorrectionsStillShowTheLastAnswer() {
        ScriptedClient client = new ScriptedClient(call -> text("stubborn answer " + call));
        AgenticChatLoop loop = newLoop(client, true);
        StringBuilder shown = new StringBuilder();
        loop.backgroundActiveTurn(shown::append);
        loop.chat("hi", "memory-" + UUID.randomUUID(), "coder", "default", false);

        int last = 1 + MemoryResponseMandate.DEFAULT_MAX_CORRECTIONS;
        assertTrue(shown.toString().contains("stubborn answer " + last), shown.toString());
        assertFalse(shown.toString().contains("stubborn answer 1"), shown.toString());
    }

    @Test
    void theTurnAsksForMemoryUpFrontUnlessTheProjectOptsOut() throws Exception {
        ScriptedClient client = new ScriptedClient(call -> call == 1 ? toolCall("memory") : text("answer"));
        newLoop(client, true).chat("hi", "memory-" + UUID.randomUUID(), "coder", "default", false);
        assertTrue(client.userMessages.get(0).contains(MemoryResponseMandate.TURN_DIRECTIVE_HEADER));
        assertTrue(client.userMessages.get(0).endsWith("hi"));

        EnforcerConfig config = new EnforcerConfig();
        config.setMemoryBeforeResponse(false);
        config.save(workingDirectory);
        ScriptedClient optedOut = new ScriptedClient(call -> text("answer"));
        newLoop(optedOut, true).chat("hi", "memory-" + UUID.randomUUID(), "coder", "default", false);
        assertFalse(optedOut.userMessages.get(0).contains(MemoryResponseMandate.TURN_DIRECTIVE_HEADER));
    }

    @Test
    void toolsTheLoopRunsAreRefusedUntilMemoryRuns() {
        ScriptedClient client = new ScriptedClient(call -> switch (call) {
            case 1 -> toolCall("other");
            case 2 -> toolCall("memory");
            case 3 -> toolCall("other");
            default -> text("answer");
        });
        newLoop(client, true).chat("hi", "memory-" + UUID.randomUUID(), "coder", "default", false);

        assertEquals(4, client.calls);
        assertEquals(1, otherExecutions.get(), "only the call after memory ran");
        assertTrue(client.toolOutputs.get(1).startsWith(MemoryResponseMandate.MARKER),
                "the refusal is the tool's result: " + client.toolOutputs);
        assertEquals(1, memoryExecutions.get());
    }

    @Test
    void smartModeSkipsRedundantRecallOnContinuationOrHostTaskMemoryMatch() throws Exception {
        // Turn 1 recalls; Turn 2 is a short continuation ("Proceed") -> no second recall forced.
        ScriptedClient client = new ScriptedClient(call -> switch (call) {
            case 1 -> toolCall("memory");
            case 2 -> text("turn one");
            default -> text("continued cleanly");
        });
        AgenticChatLoop loop = newLoop(client, true);
        String session = "memory-" + UUID.randomUUID();
        loop.chat("audit memory", session, "coder", "default", false);
        String turnTwo = loop.chat("Proceed", session, "coder", "default", false);

        assertEquals(3, client.calls, "short continuation after prior recall should not hold turn 2");
        assertEquals(1, memoryExecutions.get());
        assertTrue(turnTwo.contains("continued cleanly"));
        assertFalse(client.userMessages.get(2).contains(MemoryResponseMandate.TURN_DIRECTIVE_HEADER));

        // Turn with host-delivered [Task-relevant memories] also skips redundant tool recall in smart mode.
        ScriptedClient hostClient = new ScriptedClient(call -> text("answered from host memory"));
        String hostMatched = "<memory_context>\n"
                + ai.kompile.cli.main.chat.tools.MemoryTool.TASK_MEMORY_HEADER
                + "Historical context; verify before relying on it.\n"
                + "  ## cli-memory (project, project/cli_memory.md)\n"
                + "</memory_context>\n\ncheck memory settings";
        String hostReply = newLoop(hostClient, true).chat(hostMatched, "memory-" + UUID.randomUUID(),
                "coder", "default", false);
        assertEquals(1, hostClient.calls);
        assertTrue(hostReply.contains("answered from host memory"));
        assertFalse(hostClient.userMessages.get(0).contains(MemoryResponseMandate.TURN_DIRECTIVE_HEADER));

        // Explicit every_turn mode still requires recall even on "Proceed".
        EnforcerConfig strict = new EnforcerConfig();
        strict.setMemoryBeforeResponseMode("every_turn");
        strict.save(workingDirectory);
        ScriptedClient strictClient = new ScriptedClient(call -> switch (call) {
            case 1 -> toolCall("memory");
            case 2 -> text("turn one");
            case 3 -> text("turn two without recall");
            case 4 -> toolCall("memory");
            default -> text("turn two after recall");
        });
        AgenticChatLoop strictLoop = newLoop(strictClient, true);
        String strictSession = "memory-" + UUID.randomUUID();
        strictLoop.chat("audit memory", strictSession, "coder", "default", false);
        strictLoop.chat("Proceed", strictSession, "coder", "default", false);
        assertEquals(5, strictClient.calls, "every_turn mode must still gate continuation turns");
    }

    private void assertRecallStillRequired(JsonNode arguments, String initialToolOutput) {
        ScriptedClient client = new ScriptedClient(call -> switch (call) {
            case 1 -> toolCall("memory", arguments);
            case 2 -> text("premature answer");
            case 3 -> toolCall("memory");
            default -> text("final answer");
        });
        String output = newLoop(client, true).chat("hi", "memory-" + UUID.randomUUID(), "coder", "default", false);

        assertEquals(4, client.calls);
        assertEquals(initialToolOutput, client.toolOutputs.get(1));
        assertTrue(client.userMessages.get(2).startsWith(MemoryResponseMandate.MARKER));
        assertEquals(NO_MATCHES, client.toolOutputs.get(3));
        assertTrue(output.contains("final answer"));
    }

    private AgenticChatLoop newLoop(ScriptedClient client, boolean withMemoryTool) {
        ToolRegistry tools = new ToolRegistry(mapper);
        if (withMemoryTool) tools.register(memoryFixture());
        tools.register(otherFixture());
        return new AgenticChatLoop(null, mapper, tools, new PermissionService(), new AgentRegistry(),
                workingDirectory, client, null, new SkillRegistry());
    }

    private CliTool memoryFixture() {
        return new CliTool() {
            @Override public String id() { return "memory"; }
            @Override public String description() { return "memory fixture"; }
            @Override public JsonNode parameterSchema() {
                return mapper.createObjectNode().put("type", "object");
            }
            @Override public String permissionKey() { return "read"; }
            @Override public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.READ_ONLY; }
            @Override public ToolResult execute(JsonNode params, ToolContext context) {
                memoryExecutions.incrementAndGet();
                if ("save".equals(params.path("action").asText())) return ToolResult.success("saved");
                if ("unavailable topic".equals(params.path("query").asText())) {
                    return ToolResult.error("memory unavailable");
                }
                return ToolResult.success(NO_MATCHES);
            }
        };
    }

    private CliTool otherFixture() {
        return new CliTool() {
            @Override public String id() { return "other"; }
            @Override public String description() { return "non-memory fixture"; }
            @Override public JsonNode parameterSchema() {
                return mapper.createObjectNode().put("type", "object");
            }
            @Override public String permissionKey() { return "read"; }
            @Override public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.READ_ONLY; }
            @Override public ToolResult execute(JsonNode params, ToolContext context) {
                otherExecutions.incrementAndGet();
                return ToolResult.success("other ran");
            }
        };
    }

    private StreamResult text(String text) {
        StreamResult result = new StreamResult();
        result.text = text;
        return result;
    }

    private StreamResult toolCall(String name) {
        return toolCall(name, mapper.createObjectNode().put("action", "recall").put("query", "topic"));
    }

    private StreamResult toolCall(String name, JsonNode arguments) {
        StreamResult result = new StreamResult();
        ToolCallOutput call = new ToolCallOutput();
        call.id = name + "-" + UUID.randomUUID();
        call.name = name;
        call.arguments = arguments;
        result.toolCalls.add(call);
        return result;
    }

    private final class ScriptedClient extends DirectLlmClient {
        private final IntFunction<StreamResult> script;
        private final List<String> userMessages = new ArrayList<>();
        /** Output of each tool result the loop sent back, per call. */
        private final List<String> toolOutputs = new ArrayList<>();
        private int calls;
        private String providerToolName;
        /** Provider-run events inside one call (Claude Code's own tool loop). */
        private BiConsumer<ProviderActivityListener, Consumer<String>> inCall;

        private ScriptedClient(IntFunction<StreamResult> script) {
            super(new ChatConfig("custom", null, "memory-test", "http://unused.invalid"), mapper);
            this.script = script;
        }

        @Override
        public StreamResult streamChat(String userMessage, String systemPrompt, ArrayNode toolDefs,
                                       List<ToolCallResultInput> toolResults, String modelOverride,
                                       List<AttachmentInput> attachments) {
            calls++;
            userMessages.add(userMessage == null ? "" : userMessage);
            toolOutputs.add(toolResults == null || toolResults.isEmpty() ? "" : toolResults.get(0).output);
            ProviderActivityListener listener = getProviderActivityListener();
            if (providerToolName != null && listener != null) {
                listener.onToolStart("p-" + calls, providerToolName, RECALL_INPUT);
                listener.onToolComplete("p-" + calls, providerToolName, "recalled", 0, false);
            }
            if (inCall != null && listener != null) inCall.accept(listener, getOutputConsumer());
            StreamResult result = script.apply(calls);
            if (result.text != null && !result.text.isEmpty() && getOutputConsumer() != null) {
                getOutputConsumer().accept(result.text);
            }
            return result;
        }
    }
}
