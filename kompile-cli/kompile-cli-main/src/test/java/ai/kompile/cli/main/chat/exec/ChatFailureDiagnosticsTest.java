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
package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.tools.ProcessLogBrowser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.*;

class ChatFailureDiagnosticsTest {

    private final ObjectMapper mapper = JsonUtils.standardMapper();

    @Test
    void buildsStructuredDiagnosticsWithServingTranscriptAndRuntimeLogs(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("home");
        Path work = tempDir.resolve("work");
        Path subDir = home.resolve("logs/subprocesses");
        Path transcriptDir = home.resolve("logs/transcripts/sess-42");
        Files.createDirectories(subDir);
        Files.createDirectories(transcriptDir);
        Files.createDirectories(work);

        Path servingLog = subDir.resolve("model-serving-run1.log");
        Files.writeString(servingLog,
                "INFO starting model server\n"
                        + "ERROR COMPOSITE_CAPTURE_FAILED slot=184 op=dot_product_attention_v2 KERNEL_FAILURE (50)\n");
        Path cliLog = transcriptDir.resolve("cli.log");
        Files.writeString(cliLog, "WARN provider request failed with HTTP 500\n");
        Path harnessLog = home.resolve("logs/kompile-web.log");
        Files.writeString(harnessLog, "INFO web harness started\n");
        // Newer unrelated companion log must not displace the actual harness log.
        Path companionLog = home.resolve("logs/contextual-intelligence-launch.log");
        Files.writeString(companionLog, "INFO contextual intelligence\n");
        Files.setLastModifiedTime(companionLog, FileTime.fromMillis(System.currentTimeMillis() + 60_000L));

        ChatConfig config = new ChatConfig("kompile-local", null, "qwen3.5-4b", "http://127.0.0.1:8091");
        String rawMsg = "ai.kompile.cli.main.chat.agent.AgenticChatLoop$ProviderChatFailure: "
                + "[Error: error: DSP execution failed. detail=captured gap slot=184]";

        ObjectNode diag = ChatFailureDiagnostics.build(
                mapper, new RuntimeException(rawMsg), rawMsg, "sess-42", work, config, home);

        assertEquals("DSP execution failed. detail=captured gap slot=184", diag.path("summary").asText());
        assertEquals("kompile-local", diag.path("provider").asText());
        assertEquals("qwen3.5-4b", diag.path("model").asText());
        assertEquals("http://127.0.0.1:8091", diag.path("baseUrl").asText());
        assertEquals("sess-42", diag.path("sessionId").asText());

        JsonNode logs = diag.path("logs");
        assertTrue(logs.isArray());
        assertEquals(3, logs.size());

        JsonNode servingEntry = logs.get(0);
        assertEquals("subprocess:model-serving-run1.log", servingEntry.path("logId").asText());
        assertEquals("subprocess", servingEntry.path("scope").asText());
        assertTrue(servingEntry.path("tail").asText().contains("COMPOSITE_CAPTURE_FAILED"));

        JsonNode transcriptEntry = logs.get(1);
        assertEquals("transcript:sess-42/cli.log", transcriptEntry.path("logId").asText());
        assertTrue(transcriptEntry.path("tail").asText().contains("HTTP 500"));

        JsonNode harnessEntry = logs.get(2);
        assertEquals("runtime:kompile-web.log", harnessEntry.path("logId").asText());

        // ExecJsonEvents includes the diagnostics object on RUN_FAILED.
        String jsonLine = ExecJsonEvents.event(
                mapper, HeadlessRunEvent.failed("sess-42", rawMsg, 1, diag).withSequence(7));
        JsonNode parsed = mapper.readTree(jsonLine);
        assertEquals("error", parsed.path("type").asText());
        assertEquals(7, parsed.path("seq").asInt());
        assertEquals("subprocess:model-serving-run1.log",
                parsed.path("diagnostics").path("logs").get(0).path("logId").asText());

        // ProcessLogBrowser can read both subprocess: and transcript: logIds on demand.
        ObjectNode readSub = ProcessLogBrowser.readLog(
                work, home, "subprocess:model-serving-run1.log", "tail", 1L, 100, 50,
                null, null, false, 0, 50, null, null);
        assertTrue(readSub.path("ok").asBoolean());
        assertTrue(readSub.path("output").asText().contains("KERNEL_FAILURE"));

        ObjectNode readTranscript = ProcessLogBrowser.readLog(
                work, home, "transcript:sess-42/cli.log", "tail", 1L, 100, 50,
                null, null, false, 0, 50, null, null);
        assertTrue(readTranscript.path("ok").asBoolean());
        assertTrue(readTranscript.path("output").asText().contains("HTTP 500"));
    }

    @Test
    void surfacesNewerConversionLogAheadOfEvictedServingLog(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("home");
        Path work = tempDir.resolve("work");
        Path subDir = home.resolve("logs/subprocesses");
        Path convertDir = subDir.resolve("model-convert");
        Files.createDirectories(convertDir);
        Files.createDirectories(work);

        long now = System.currentTimeMillis();
        Path evictedServingLog = subDir.resolve("model-serving-old-lfm.log");
        Files.writeString(evictedServingLog, "INFO Unloaded model 'lfm2.5-1.2b-instruct'\n");
        Files.setLastModifiedTime(evictedServingLog, FileTime.fromMillis(now - 10_000L));

        Path convertLog = convertDir.resolve("convert-qwen.log");
        Files.writeString(convertLog, "[stage] conversion failed: unsupported architecture qwen3_next\n");
        Files.setLastModifiedTime(convertLog, FileTime.fromMillis(now));

        ChatConfig config = new ChatConfig("kompile-local", null, "qwen3.8-flash-next", null);
        String rawMsg = "GGUF staging conversion failed (exit 1)";

        ObjectNode diag = ChatFailureDiagnostics.build(
                mapper, new RuntimeException(rawMsg), rawMsg, null, work, config, home);

        JsonNode logs = diag.path("logs");
        assertTrue(logs.isArray());
        assertTrue(logs.size() >= 2, "Expected conversion + serving logs: " + logs);
        assertEquals("subprocess:model-convert/convert-qwen.log", logs.get(0).path("logId").asText());
        assertTrue(logs.get(0).path("tail").asText().contains("unsupported architecture qwen3_next"));
        assertEquals("subprocess:model-serving-old-lfm.log", logs.get(1).path("logId").asText());
    }
}
