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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** GcTool behaviour over a temporary user home: never touches the real ~/.kompile. */
@TemporaryUserHome
class GcToolTest {

    private static final ObjectMapper OM = new ObjectMapper();

    private static ToolContext context(Path project) {
        AgentConfig agent = AgentConfig.builder("gc-test").enabledTools(Set.of("*")).build();
        PermissionService permissions = new PermissionService();
        permissions.setUserOverride("gc", PermissionService.PermissionLevel.ALLOW);
        return new ToolContext("gc-tool-test", agent, permissions, project, null);
    }

    private static ToolResult run(ToolContext context, ObjectNode params) {
        try {
            return new GcTool(OM).execute(params, context);
        } catch (ToolExecutionException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    @Test
    void reportIsDryRunAndSizesTheTempHome(@TempDir Path project) throws Exception {
        Path conversations = Path.of(System.getProperty("user.home"), ".kompile", "conversations");
        Files.createDirectories(conversations);
        Files.writeString(conversations.resolve("session-a.txt"), "hello");

        ToolResult result = run(context(project), OM.createObjectNode().put("action", "report"));
        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("Dry run"), result.getOutput());
        assertTrue(result.getOutput().contains("chats"), result.getOutput());
    }

    @Test
    void unknownTargetIsRejectedBeforeAnyRun(@TempDir Path project) {
        ObjectNode params = OM.createObjectNode().put("action", "run");
        params.putArray("targets").add("not-a-target");
        ToolResult result = run(context(project), params);
        assertTrue(result.isError(), "unknown target must fail fast: " + result.getOutput());
    }

    @Test
    void runWithoutApplyChangesNothing(@TempDir Path project) {
        ToolResult result = run(context(project), OM.createObjectNode().put("action", "run"));
        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("Dry run"), result.getOutput());
        assertTrue(result.getOutput().contains("apply=true"), result.getOutput());
    }

    @Test
    void pinAndUnpinWriteAndRemoveTheMarker(@TempDir Path project) throws Exception {
        ToolContext context = context(project);
        assertTrue(run(context, OM.createObjectNode()
                .put("action", "pin").put("session_id", "s1")).getOutput().contains("Pinned"));
        Path marker = Path.of(System.getProperty("user.home"), ".kompile", "conversations", "s1.pinned");
        assertTrue(Files.isRegularFile(marker), "pin must create the marker");

        assertTrue(run(context, OM.createObjectNode()
                .put("action", "unpin").put("session_id", "s1")).getOutput().contains("Unpinned"));
        assertFalse(Files.exists(marker), "unpin must remove the marker");
    }

    @Test
    void restoreWithoutSessionIdFails(@TempDir Path project) {
        ToolResult result = run(context(project), OM.createObjectNode().put("action", "restore"));
        assertTrue(result.isError(), result.getOutput());
    }

    @Test
    void subagentsAreRefused(@TempDir Path project) {
        AgentConfig agent = AgentConfig.builder("child").enabledTools(Set.of("*")).isSubagent(true).build();
        PermissionService permissions = new PermissionService();
        permissions.setUserOverride("gc", PermissionService.PermissionLevel.ALLOW);
        ToolContext subContext = new ToolContext("gc-sub-test", agent, permissions, project, null);
        ToolResult result = run(subContext, OM.createObjectNode().put("action", "report"));
        assertTrue(result.isError(), "subagent use must be refused: " + result.getOutput());
    }
}
