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

package ai.kompile.cli.main.chat.context;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.render.CompactionService;
import ai.kompile.cli.main.chat.render.ConversationSummarizer;
import ai.kompile.cli.main.chat.tools.DurableToolResultStore;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VccCompactionSupportTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void compileAndArchiveProducesLiveFetchResultPointersAndCompactUiView(@TempDir Path tempDir) throws Exception {
        DurableToolResultStore archive = new DurableToolResultStore(tempDir);
        String bigFile = "1→public class AuthService {\n"
                + "2→    // " + "padding ".repeat(300) + "\n"
                + "3→    static final String TOKEN_HEADER = \"X-Auth-Token\";\n"
                + "4→}\n";

        List<CompactionService.ConversationEntry> entries = List.of(
                CompactionService.ConversationEntry.system(
                        ConversationLedger.SUMMARY_MARKER + "Earlier summary: keep JWT expiry at 15m."),
                CompactionService.ConversationEntry.user("Inspect AuthService and check the header name."),
                CompactionService.ConversationEntry.assistant("Checking AuthService.java."),
                CompactionService.ConversationEntry.toolCall(
                        "read", "call_abc001", "{\"file_path\":\"src/AuthService.java\"}"),
                CompactionService.ConversationEntry.toolResult(
                        "read", "call_abc001", bigFile),
                CompactionService.ConversationEntry.assistant("Header is X-Auth-Token.")
        );

        VccCompactionSupport.CompiledBundle bundle = VccCompactionSupport.compileAndArchive(
                entries, archive, "sess-vcc-1", MAPPER);

        assertTrue(bundle.hasArchiveHandle());
        assertNotNull(bundle.fullViewHandle());
        assertTrue(bundle.fullViewLines() > 5);
        assertEquals("Earlier summary: keep JWT expiry at 15m.", bundle.priorSummary());

        String ui = bundle.uiView();
        assertTrue(ui.contains("* read \"src/AuthService.java\""), ui);
        assertFalse(ui.contains("padding padding"), "Raw tool body must be elided from UI view");

        // Extract exact (handle:callStart-callEnd,resStart-resEnd) pointer and resolve via DurableToolResultStore
        String quotedHandle = Pattern.quote(bundle.fullViewHandle());
        Matcher m = Pattern.compile("\\(" + quotedHandle + ":(\\d+)-(\\d+),(\\d+)-(\\d+)\\)").matcher(ui);
        assertTrue(m.find(), "Expected live handle pointers in UI view:\n" + ui);
        int callStart = Integer.parseInt(m.group(1));
        int callEnd = Integer.parseInt(m.group(2));
        int resStart = Integer.parseInt(m.group(3));
        int resEnd = Integer.parseInt(m.group(4));

        // DurableToolResultStore.getSlice takes 0-based line offset (FetchResultTool converts 1-based offset -> offset - 1)
        ToolResult callSlice = archive.getSlice(
                bundle.fullViewHandle(), callStart - 1, callEnd - callStart + 1, null, 0, 64_000);
        assertFalse(callSlice.isError(), callSlice.getOutput());
        assertTrue(callSlice.getOutput().contains(">>>tool_call read:abc001"), callSlice.getOutput());
        assertTrue(callSlice.getOutput().contains("file_path: src/AuthService.java"), callSlice.getOutput());

        ToolResult resSlice = archive.getSlice(
                bundle.fullViewHandle(), resStart - 1, resEnd - resStart + 1, null, 0, 64_000);
        assertFalse(resSlice.isError(), resSlice.getOutput());
        assertTrue(resSlice.getOutput().contains("TOKEN_HEADER"), resSlice.getOutput());
        assertFalse(resSlice.getOutput().contains("3→"), "Read line-number prefix must be stripped in full view");

        // Summarizer transcript preserves prior summary and is far smaller than raw input
        String summarizerInput = bundle.summarizerTranscript();
        assertTrue(summarizerInput.contains("[PRIOR CONTINUATION SUMMARY]"));
        assertTrue(summarizerInput.contains("keep JWT expiry at 15m."));
        assertTrue(summarizerInput.contains("[VCC UI VIEW"));
        assertTrue(summarizerInput.length() < bigFile.length());

        // Recovery block carries handle + recovery commands
        String recovery = bundle.recoveryBlock("sess-vcc-1");
        assertNotNull(recovery);
        assertTrue(recovery.contains("<kompile_vcc_trace handle=\"" + bundle.fullViewHandle() + "\""));
        assertTrue(recovery.contains("fetch_result(result_id=\"" + bundle.fullViewHandle() + "\""));
        assertTrue(recovery.contains("transcript_search(action=\"vcc_grep\", session_id=\"sess-vcc-1\""));
    }

    @Test
    void conversationSummarizerCompiledPromptInstructsPointerPreservation(@TempDir Path tempDir) {
        DurableToolResultStore archive = new DurableToolResultStore(tempDir);
        VccCompactionSupport.CompiledBundle bundle = VccCompactionSupport.compileAndArchive(
                List.of(
                        CompactionService.ConversationEntry.user("Find the bug in Parser.java"),
                        CompactionService.ConversationEntry.toolCall("read", "call_999111", "{\"file_path\":\"Parser.java\"}"),
                        CompactionService.ConversationEntry.toolResult("read", "call_999111", "1→class Parser {}\n"),
                        CompactionService.ConversationEntry.assistant("Found the bug in Parser.java.")
                ),
                archive, "sess-sum-1", MAPPER);

        try (CapturingClient client = new CapturingClient()) {
            ConversationSummarizer.SummaryResult result =
                    new ConversationSummarizer(client).summarizeCompiled(bundle, "keep file paths", "test-model");
            assertTrue(result.isSuccessful());
            assertTrue(client.capturedPrompt.contains("Trace format (VCC UI View):"), client.capturedPrompt);
            assertTrue(client.capturedPrompt.contains(bundle.fullViewHandle()), client.capturedPrompt);
            assertTrue(client.capturedPrompt.contains("* read \"Parser.java\""), client.capturedPrompt);
            assertTrue(client.capturedPrompt.contains("keep file paths"), client.capturedPrompt);
        }
    }

    private static final class CapturingClient extends DirectLlmClient {
        String capturedPrompt;

        CapturingClient() {
            super(new ChatConfig(), MAPPER);
        }

        @Override
        public StreamResult streamOneShot(String prompt, String systemPrompt, String modelOverride,
                                          int maxOutputTokens) {
            this.capturedPrompt = prompt;
            StreamResult res = new StreamResult();
            res.text = "## Goal and Latest User Direction\nFix Parser.java (" + "ref:1-5" + ")";
            res.inputTokens = 120;
            res.outputTokens = 25;
            return res;
        }
    }
}
