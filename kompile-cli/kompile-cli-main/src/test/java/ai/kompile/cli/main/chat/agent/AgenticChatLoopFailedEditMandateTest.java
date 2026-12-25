/*
 *   Copyright 2026 Kompile Inc.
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
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.EditTool;
import ai.kompile.cli.main.chat.tools.ReadTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@TemporaryUserHome
class AgenticChatLoopFailedEditMandateTest {

    @TempDir
    Path workingDirectory;

    @Test
    void blocksSubsequentCallsAndTurnEndForEachFailedEdit() throws Exception {
        Path fileA = workingDirectory.resolve("A.java");
        Path fileB = workingDirectory.resolve("B.java");
        Files.writeString(fileA, "class A { int a = 1; }\n");
        Files.writeString(fileB, "class B { int b = 1; }\n");

        // Isolate from memory mandate so this test exercises the failed-edit mandate cleanly
        EnforcerConfig config = new EnforcerConfig();
        config.setMemoryBeforeResponse(false);
        config.setBlockOnFailedEdit(true);
        config.save(workingDirectory);

        ObjectMapper mapper = JsonUtils.standardMapper();
        ToolRegistry tools = new ToolRegistry(mapper);
        tools.register(new ReadTool());
        tools.register(new EditTool());
        AtomicInteger shellExecutions = new AtomicInteger();
        tools.register(stubTool(mapper, "custom_check", shellExecutions));

        ScriptedClient client = new ScriptedClient(mapper);
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);

        AgenticChatLoop loop = new AgenticChatLoop(
                null, mapper, tools, permissions, new AgentRegistry(),
                workingDirectory, client, null);

        String finalOutput = loop.chat("update A.java and B.java",
                "failed-edit-" + UUID.randomUUID(), "coder", "default", false);

        // custom_check was attempted twice while edits were failed (blocked both times),
        // and once after both edits succeeded (executed once!).
        assertEquals(1, shellExecutions.get(),
                "custom_check must only execute after all failed edits are applied cleanly");
        assertTrue(Files.readString(fileA).contains("int a = 2;"));
        assertTrue(Files.readString(fileB).contains("int b = 2;"));
        assertTrue(finalOutput.contains("All edits applied cleanly."));

        // Step 2 received blocked results for both custom_check and edit(B.java) after edit(A.java) failed
        List<ToolCallResultInput> step2Results = client.receivedToolResults.get(1);
        assertEquals(3, step2Results.size());
        assertTrue(step2Results.get(0).isError, "first edit on A.java should fail");
        assertTrue(step2Results.get(1).isError && step2Results.get(1).output.contains("FAILED EDIT MANDATE"),
                "custom_check in same batch must be blocked: " + step2Results.get(1).output);
        assertTrue(step2Results.get(2).isError && step2Results.get(2).output.contains("FAILED EDIT MANDATE"),
                "edit(B.java) in same batch must be blocked: " + step2Results.get(2).output);

        // Step 3 received the turn-end correction prompt after model tried to quit without fixing A.java
        assertTrue(client.receivedUserMessages.get(2).contains("FAILED EDIT MANDATE"),
                "turn-end attempt must be held with failed-edit correction: "
                        + client.receivedUserMessages.get(2));

        // Step 5 (after B.java failed) received blocked result for custom_check too ("for each failed edit")
        List<ToolCallResultInput> step5Results = client.receivedToolResults.get(4);
        assertEquals(2, step5Results.size());
        assertTrue(step5Results.get(0).isError, "first edit on B.java should fail");
        assertTrue(step5Results.get(1).isError && step5Results.get(1).output.contains("FAILED EDIT MANDATE"),
                "custom_check after second failed edit must ALSO be blocked: " + step5Results.get(1).output);
    }

    private static CliTool stubTool(ObjectMapper mapper, String id, AtomicInteger executions) {
        return new CliTool() {
            @Override public String id() { return id; }
            @Override public String description() { return "test stub"; }
            @Override public JsonNode parameterSchema() {
                return mapper.createObjectNode().put("type", "object");
            }
            @Override public String permissionKey() { return "read"; }
            @Override public ToolResult execute(JsonNode params, ToolContext context) {
                executions.incrementAndGet();
                return ToolResult.success("checked ok");
            }
        };
    }

    private static final class ScriptedClient extends DirectLlmClient {
        private final ObjectMapper mapper;
        private final List<String> receivedUserMessages = new ArrayList<>();
        private final List<List<ToolCallResultInput>> receivedToolResults = new ArrayList<>();
        private int step = 0;

        private ScriptedClient(ObjectMapper mapper) {
            super(new ChatConfig("custom", null, "failed-edit-test", "http://unused.invalid"), mapper);
            this.mapper = mapper;
        }

        @Override
        public StreamResult streamChat(
                String userMessage,
                String systemPrompt,
                ArrayNode toolDefs,
                List<ToolCallResultInput> toolResults,
                String modelOverride,
                List<AttachmentInput> attachments) {
            step++;
            receivedUserMessages.add(userMessage == null ? "" : userMessage);
            receivedToolResults.add(toolResults == null ? List.of() : List.copyOf(toolResults));
            StreamResult res = new StreamResult();

            switch (step) {
                case 1 -> {
                    // Fail edit on A.java (not read yet / wrong string), then try custom_check and edit B.java in same batch
                    res.toolCalls.add(call("c1", "edit",
                            obj("file_path", "A.java", "old_string", "wrong", "new_string", "right")));
                    res.toolCalls.add(call("c2", "custom_check", mapper.createObjectNode()));
                    res.toolCalls.add(call("c3", "edit",
                            obj("file_path", "B.java", "old_string", "int b = 1;", "new_string", "int b = 2;")));
                }
                case 2 -> {
                    // Try to end turn without fixing A.java — must be held and corrected!
                    res.text = "Giving up early.";
                }
                case 3 -> {
                    // Recover A.java: read A.java then apply valid edit to A.java
                    res.toolCalls.add(call("c4", "read", obj("file_path", "A.java")));
                    res.toolCalls.add(call("c5", "edit",
                            obj("file_path", "A.java", "old_string", "int a = 1;", "new_string", "int a = 2;")));
                }
                case 4 -> {
                    // Now fail edit on B.java (second failed edit) and try custom_check in same batch
                    res.toolCalls.add(call("c6", "edit",
                            obj("file_path", "B.java", "old_string", "wrong", "new_string", "right")));
                    res.toolCalls.add(call("c7", "custom_check", mapper.createObjectNode()));
                }
                case 5 -> {
                    // Recover B.java: read B.java, fix B.java, then run custom_check
                    res.toolCalls.add(call("c8", "read", obj("file_path", "B.java")));
                    res.toolCalls.add(call("c9", "edit",
                            obj("file_path", "B.java", "old_string", "int b = 1;", "new_string", "int b = 2;")));
                    res.toolCalls.add(call("c10", "custom_check", mapper.createObjectNode()));
                }
                default -> {
                    res.text = "All edits applied cleanly.";
                }
            }
            return res;
        }

        private ToolCallOutput call(String id, String name, ObjectNode args) {
            ToolCallOutput out = new ToolCallOutput();
            out.id = id;
            out.name = name;
            out.arguments = args;
            return out;
        }

        private ObjectNode obj(String... kv) {
            ObjectNode n = mapper.createObjectNode();
            for (int i = 0; i < kv.length; i += 2) {
                n.put(kv[i], kv[i + 1]);
            }
            return n;
        }
    }
}
