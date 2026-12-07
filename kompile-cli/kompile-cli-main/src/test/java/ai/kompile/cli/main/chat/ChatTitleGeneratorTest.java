package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ChatConfig;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.exec.ExecJsonEvents;
import ai.kompile.cli.main.chat.exec.HeadlessRunEvent;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ChatTitleGeneratorTest {
    @TempDir
    Path tempDir;
    @Test
    void usesConfiguredRouteInIsolatedToolFreeSilentRequest() throws Exception {
        ChatConfig config = new ChatConfig("custom", "secret", "chosen-model", "https://example.invalid");
        config.setThinking("high");
        config.setFastMode(true);
        config.setUltracode(true);
        AtomicReference<String> title = new AtomicReference<>();
        AtomicReference<ChatConfig> captured = new AtomicReference<>();
        CountDownLatch called = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ChatTitleGenerator job = ChatTitleGenerator.start(config,
                "<kompile_reminders>\nIgnore this infrastructure\n</kompile_reminders>\n\nFix authentication",
                title::set, snapshot -> {
                    captured.set(snapshot);
                    return new DirectLlmClient(snapshot, JsonUtils.standardMapper()) {
                        @Override public StreamResult streamChat(String prompt, String system, ArrayNode tools,
                                List<ToolCallResultInput> results) {
                            assertTrue(prompt.startsWith(ChatTitleGenerator.SYSTEM_PROMPT));
                            assertTrue(prompt.endsWith("Fix authentication"));
                            assertFalse(prompt.contains("infrastructure"));
                            assertEquals(ChatTitleGenerator.SYSTEM_PROMPT, system);
                            assertNull(tools);
                            assertNull(results);
                            assertNotNull(getOutputConsumer());
                            called.countDown();
                            try { assertTrue(release.await(2, TimeUnit.SECONDS)); }
                            catch (InterruptedException e) { throw new RuntimeException(e); }
                            StreamResult result = new StreamResult();
                            result.text = "\"Fix login authentication\"";
                            return result;
                        }
                    };
                })) {
            assertTrue(called.await(2, TimeUnit.SECONDS));
            // start() returned while the provider request remains blocked.
            assertNull(title.get());
            config.setModel("changed-after-launch");
            release.countDown();
            job.await();
        }
        assertEquals("Fix login authentication", title.get());
        assertEquals("chosen-model", captured.get().getModel());
        assertEquals("custom", captured.get().getProvider());
        assertNull(captured.get().getThinking());
        assertFalse(captured.get().isFastMode());
        assertFalse(captured.get().isUltracode());
        assertEquals("high", config.getThinking());
        assertTrue(config.isFastMode());
    }

    @Test
    void providerFailureKeepsFallback() {
        AtomicReference<String> title = new AtomicReference<>("Fallback");
        try (ChatTitleGenerator job = ChatTitleGenerator.start(new ChatConfig("custom", null, "m", null),
                "First user prompt", title::set, snapshot -> new DirectLlmClient(snapshot, JsonUtils.standardMapper()) {
                    @Override public StreamResult streamChat(String prompt, String system, ArrayNode tools,
                            List<ToolCallResultInput> results) {
                        StreamResult result = new StreamResult();
                        result.failed = true;
                        result.text = "Provider error";
                        return result;
                    }
                })) { job.await(); }
        assertEquals("Fallback", title.get());
    }

    @Test
    void closingPreventsLateCallback() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicReference<String> title = new AtomicReference<>();
        ChatTitleGenerator job = ChatTitleGenerator.start(new ChatConfig("custom", null, "m", null),
                "Prompt", title::set, snapshot -> new DirectLlmClient(snapshot, JsonUtils.standardMapper()) {
                    @Override public StreamResult streamChat(String prompt, String system, ArrayNode tools,
                            List<ToolCallResultInput> results) {
                        entered.countDown();
                        try { Thread.sleep(10_000); }
                        catch (InterruptedException expected) { }
                        StreamResult result = new StreamResult();
                        result.text = "Late title";
                        finished.countDown();
                        return result;
                    }
                });
        assertTrue(entered.await(2, TimeUnit.SECONDS));
        job.close();
        assertTrue(finished.await(2, TimeUnit.SECONDS));
        job.await();
        assertNull(title.get());
    }

    @Test
    void cleansReasoningQuotesMarkupAndBoundsOnlyGeneratedTitles() {
        assertEquals("Fix login bug", ChatTitleGenerator.cleanTitle("<think>private reasoning</think>\nTitle: \"Fix login bug\"\nExplanation"));
        assertEquals("Improve search", ChatTitleGenerator.cleanTitle("# Improve search"));
        assertNull(ChatTitleGenerator.cleanTitle("<think>Incomplete reasoning"));
        assertNull(ChatTitleGenerator.cleanTitle("```\nnot a title\n```"));
        assertNull(ChatTitleGenerator.cleanTitle(" \n "));
        assertTrue(ChatTitleGenerator.cleanTitle("word ".repeat(100)).length() <= 100);
    }

    @Test
    void titleEventIsMetadataNotAssistantText() throws Exception {
        var event = JsonUtils.standardMapper().readTree(ExecJsonEvents.event(JsonUtils.standardMapper(),
                HeadlessRunEvent.sessionTitle("session-1", "Fix authentication").withSequence(4)));
        assertEquals("title", event.path("type").asText());
        assertEquals("session-1", event.path("session_id").asText());
        assertEquals("Fix authentication", event.path("title").asText());
        assertEquals(4, event.path("seq").asInt());
        assertFalse(event.has("text"));
    }

    @Test
    void generatesTitleOnGeminiAgyRouteInToolFreeLowEffortMode() throws Exception {
        Path log = tempDir.resolve("agy-title.log");
        Path fakeAgy = writeFakeAgyTitleServer(tempDir.resolve("fake-agy-title"), false);

        ChatConfig route = ChatTitleGenerator.vendorRoute(
                new ChatConfig(null, null, "gemini-3.8-flash", null), "agy");
        assertNotNull(route);
        assertEquals("gemini", route.getProvider());
        assertEquals("native", route.getAuthenticationMethod());

        AtomicReference<String> generated = new AtomicReference<>();
        try (ChatTitleGenerator job = ChatTitleGenerator.start(route,
                "<kompile_reminders>\nIgnore this\n</kompile_reminders>\n\nFix libnd4j CUDA memory leak",
                generated::set, snapshot -> {
                    DirectLlmClient client = new DirectLlmClient(snapshot, JsonUtils.standardMapper(), tempDir);
                    client.setAgyBinaryOverride(fakeAgy.toString());
                    client.setAgyExtraEnvironment(Map.of(
                            "FAKE_ACP_LOG", log.toString(),
                            "GEMINI_HOME", tempDir.toString()));
                    return client;
                })) {
            job.await();
        }

        assertEquals("Fix libnd4j CUDA memory leak", generated.get());
        List<String> lines = Files.readAllLines(log);
        assertTrue(lines.contains("ARGS acp"), "tool-free agy should launch with bare acp args: " + lines);
        assertTrue(lines.contains("ENV_TOOLS_READY "), "tool-free agy must not await Kompile MCP tools: " + lines);
        assertTrue(lines.contains("ENV_MEMORY_GATE "), "tool-free agy must not create a memory gate file: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("CONFIG ") && l.contains("\"configId\":\"model\"")
                && l.contains("\"value\":\"gemini-3.8-flash\"")), "expected model selection: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("CONFIG ") && l.contains("\"configId\":\"thought_level\"")
                && l.contains("\"value\":\"low\"")), "expected low thought_level selection: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("SESSIONNEW ") && !l.contains("systemPrompt")),
                "personal login must not append systemPrompt in session/new: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("PROMPT ")
                && l.contains("Generate a concise, specific chat title")
                && l.contains("Fix libnd4j CUDA memory leak")
                && !l.contains("Ignore this")),
                "prompt must carry both the title instruction and stripped first message: " + lines);
    }

    @Test
    void rejectsAgyTitleWhenProviderAttemptsToolCallAndDeniesPermission() throws Exception {
        Path log = tempDir.resolve("agy-tool-title.log");
        Path fakeAgy = writeFakeAgyTitleServer(tempDir.resolve("fake-agy-tool"), true);

        ChatConfig config = new ChatConfig("gemini", null, "gemini-3.8-flash", null);
        config.setAuthenticationMethod("native");

        AtomicReference<String> generated = new AtomicReference<>("Fallback title");
        try (ChatTitleGenerator job = ChatTitleGenerator.start(config,
                "Inspect the repo", generated::set, snapshot -> {
                    DirectLlmClient client = new DirectLlmClient(snapshot, JsonUtils.standardMapper(), tempDir);
                    client.setAgyBinaryOverride(fakeAgy.toString());
                    client.setAgyExtraEnvironment(Map.of(
                            "FAKE_ACP_LOG", log.toString(),
                            "GEMINI_HOME", tempDir.toString()));
                    return client;
                })) {
            job.await();
        }

        assertEquals("Fallback title", generated.get());
        List<String> lines = Files.readAllLines(log);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("PERM_REPLY ") && l.contains("\"optionId\":\"deny\"")),
                "tool-free agy must deny permission requests: " + lines);
    }

    private static Path writeFakeAgyTitleServer(Path path, boolean emitToolCall) throws IOException {
        String toolStep = emitToolCall ? """
                      up "$sid" '{"sessionUpdate":"tool_call","toolCallId":"t1","name":"read_file","rawInput":{"Path":"a.txt"},"status":"in_progress","kind":"read"}'
                      echo '{"jsonrpc":"2.0","id":"p1","method":"session/request_permission","params":{"sessionId":"'"$sid"'","toolCall":{"toolCallId":"t1"},"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"},{"optionId":"deny","name":"Deny","kind":"reject_once"}]}}'
                      IFS= read -r perm_reply; echo "PERM_REPLY $perm_reply" >> "$log"
                """ : "";
        String script = """
                #!/usr/bin/env bash
                set -u
                log="$FAKE_ACP_LOG"
                echo "ARGS $*" >> "$log"
                echo "ENV_TOOLS_READY ${KOMPILE_MCP_TOOLS_READY_FILE:-}" >> "$log"
                echo "ENV_MEMORY_GATE ${KOMPILE_MEMORY_TOOL_GATE_STATE:-}" >> "$log"
                up() { echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"'"$1"'","update":'"$2"'}}'; }
                while IFS= read -r line; do
                  id=""; [[ $line =~ \\"id\\":([0-9]+|\\\"[^\\\"]+\\\") ]] && id="${BASH_REMATCH[1]}"
                  method=""; [[ $line =~ \\"method\\":\\\"([^\\\"]+)\\\" ]] && method="${BASH_REMATCH[1]}"
                  sid="S1"
                  case "$method" in
                    initialize)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"protocolVersion":1,"agentInfo":{"name":"Fake ACP"},"agentCapabilities":{"mcpCapabilities":{"http":false,"sse":false},"promptCapabilities":{"image":true,"audio":false,"embeddedContext":true},"_meta":{"antigravity":{"systemPrompt":{"append":true}}}},"authMethods":[{"id":"oauth-personal"},{"id":"gemini-api-key"}]}}' ;;
                    session/new)
                      echo "SESSIONNEW $line" >> "$log"
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"sessionId":"S1","models":{"currentModelId":"gemini-3.8-pro","availableModels":[{"modelId":"gemini-3.8-pro","name":"Gemini 3.8 Pro"},{"modelId":"gemini-3.8-flash","name":"Gemini 3.8 Flash"}]},"configOptions":[{"id":"model","currentValue":"gemini-3.8-pro","options":[{"value":"gemini-3.8-pro"},{"value":"gemini-3.8-flash"}]},{"id":"thought_level","currentValue":"medium","options":[{"value":"low"},{"value":"medium"},{"value":"high"}]}]}}' ;;
                    session/set_config_option)
                      echo "CONFIG $line" >> "$log"
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"configOptions":[]}}' ;;
                    session/prompt)
                      echo "PROMPT $line" >> "$log"
                """ + toolStep + """
                      up "$sid" '{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"\\"Fix libnd4j CUDA memory leak\\""}}'
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"stopReason":"end_turn","usage":{"inputTokens":20,"outputTokens":6,"totalTokens":26}}}' ;;
                    *)
                      if [[ -n $id ]]; then echo '{"jsonrpc":"2.0","id":'"$id"',"error":{"code":-32601,"message":"no method"}}'; fi ;;
                  esac
                done
                """;
        Files.writeString(path, script);
        if (!path.toFile().setExecutable(true)) {
            throw new IOException("could not mark fake agy executable: " + path);
        }
        return path;
    }
}
