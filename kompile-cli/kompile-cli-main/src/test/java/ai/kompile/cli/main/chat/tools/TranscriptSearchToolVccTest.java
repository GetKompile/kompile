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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.context.ConversationLedger;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.CompactionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class TranscriptSearchToolVccTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void vccUiFullAndGrepOperateOverMultiEpochLedger(@TempDir Path tempDir) throws Exception {
        Path corpus = KompileHome.homeDirectory().toPath().resolve("conversations");
        if (Files.exists(corpus)) {
            try (var files = Files.walk(corpus)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(file);
                }
            }
        }
        String sessionId = "vcc-ledger-session-01";
        ConversationLedger ledger = new ConversationLedger(MAPPER);
        ledger.configureSession(sessionId);

        // Epoch 1
        ledger.append(CompactionService.ConversationEntry.user("Investigate why WidgetFactory fails on alpha."));
        ledger.append(CompactionService.ConversationEntry.assistant("Reading WidgetFactory.java."));
        ledger.append(CompactionService.ConversationEntry.toolCall(
                "read", "call_w001", "{\"file_path\":\"src/WidgetFactory.java\"}"));
        ledger.append(CompactionService.ConversationEntry.toolResult(
                "read", "call_w001", "1→class WidgetFactory {\n2→  String mode = \"alpha\";\n3→}"));
        ConversationLedger.Snapshot snap = ledger.snapshot();
        assertTrue(ledger.commitCompaction(
                snap.version(), snap.coveredThroughForPrefix(snap.activeEntries().size()),
                "Epoch 1 summary", "generic", "test", "test-model", 500, 100));

        // Epoch 2
        ledger.append(CompactionService.ConversationEntry.user("Now switch alpha to beta."));
        ledger.append(CompactionService.ConversationEntry.assistant("Updated mode to beta."));

        TranscriptSearchTool tool = new TranscriptSearchTool();
        PermissionService permissions = new PermissionService();
        permissions.setUserOverride("transcript_search", PermissionService.PermissionLevel.ALLOW);
        ToolContext ctx = new ToolContext(sessionId,
                AgentConfig.builder("coder").enabledTools(Set.of("transcript_search")).build(),
                permissions, tempDir, new ToolRegistry(MAPPER));

        // 1. vcc_ui (defaults to active context session when session_id omitted!)
        ObjectNode uiParams = MAPPER.createObjectNode();
        uiParams.put("action", "vcc_ui");
        ToolResult uiRes = tool.execute(uiParams, ctx);
        assertFalse(uiRes.isError(), uiRes.getOutput());
        assertEquals(2, uiRes.getMetadata().get("chains"));
        assertTrue(uiRes.getOutput().contains("=== Chain 1/2"), uiRes.getOutput());
        assertTrue(uiRes.getOutput().contains("=== Chain 2/2"), uiRes.getOutput());
        assertTrue(uiRes.getOutput().contains("* read \"src/WidgetFactory.java\""), uiRes.getOutput());

        // 2. Follow exact line pointer from Chain 1 UI view into vcc_full
        Matcher ptr = Pattern.compile("\\* read \"src/WidgetFactory\\.java\" \\([^:]+:(\\d+)-(\\d+),(\\d+)-(\\d+)\\)")
                .matcher(uiRes.getOutput());
        assertTrue(ptr.find(), "Expected read pointer in UI view:\n" + uiRes.getOutput());
        int resStart = Integer.parseInt(ptr.group(3));
        int resEnd = Integer.parseInt(ptr.group(4));

        ObjectNode fullParams = MAPPER.createObjectNode();
        fullParams.put("action", "vcc_full");
        fullParams.put("session_id", sessionId);
        fullParams.put("chain", 1);
        fullParams.put("offset", resStart);
        fullParams.put("limit", resEnd - resStart + 1);
        ToolResult fullRes = tool.execute(fullParams, ctx);
        assertFalse(fullRes.isError(), fullRes.getOutput());
        assertTrue(fullRes.getOutput().contains("[tool] read:l_w001"), fullRes.getOutput());
        assertTrue(fullRes.getOutput().contains("String mode = \"alpha\";"), fullRes.getOutput());

        // 3. vcc_grep in index (transposed) modality
        ObjectNode grepIndexParams = MAPPER.createObjectNode();
        grepIndexParams.put("action", "vcc_grep");
        grepIndexParams.put("session_id", sessionId);
        grepIndexParams.put("pattern", "alpha");
        grepIndexParams.put("modality", "index");
        ToolResult grepIndexRes = tool.execute(grepIndexParams, ctx);
        assertFalse(grepIndexRes.isError(), grepIndexRes.getOutput());
        assertTrue(grepIndexRes.getOutput().contains("[user]"), grepIndexRes.getOutput());
        assertTrue(grepIndexRes.getOutput().contains("[tool_result]"), grepIndexRes.getOutput());

        // 4. vcc_grep in document (adaptive) modality
        ObjectNode grepDocParams = MAPPER.createObjectNode();
        grepDocParams.put("action", "vcc_grep");
        grepDocParams.put("session_id", sessionId);
        grepDocParams.put("pattern", "alpha");
        grepDocParams.put("modality", "document");
        ToolResult grepDocRes = tool.execute(grepDocParams, ctx);
        assertFalse(grepDocRes.isError(), grepDocRes.getOutput());
        assertTrue(grepDocRes.getOutput().contains("[tool] read:l_w001"), grepDocRes.getOutput());
        assertFalse(grepDocRes.getOutput().contains("class WidgetFactory"),
                "Non-matching lines inside matched block should be omitted in adaptive view");
    }
}
