package ai.kompile.app.llm.pipeline;

import ai.kompile.core.llm.StructuredChatLanguageModel;
import org.eclipse.deeplearning4j.llm.generation.batch.BatchRequestOptions;
import org.eclipse.deeplearning4j.llm.generation.batch.ContinuousBatchScheduler;
import org.eclipse.deeplearning4j.llm.generation.constraint.JsonObjectConstraint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link LlmGenerateController}.
 *
 * <p>These are plain Mockito tests (no Spring context) that verify the wire
 * contract: HTTP 200 always, {@code finishReason="completed"} on success,
 * {@code finishReason="error: ..."} on failure, and all required JSON fields
 * present in the response body.</p>
 */
@ExtendWith(MockitoExtension.class)
class LlmGenerateControllerTest {

    @Mock
    private SameDiffLanguageModelImpl languageModel;

    private LlmGenerateController controller;

    @BeforeEach
    void setUp() {
        controller = new LlmGenerateController(languageModel);
    }

    // ── Input validation ──────────────────────────────────────────────────────

    @Test
    void nullBodyReturnsError() {
        ResponseEntity<Map<String, Object>> resp = controller.generate(null);
        assertOkWithErrorFinishReason(resp);
        verify(languageModel, never()).generateResponse(any(), any());
    }

    @Test
    void emptyBodyMissingPromptReturnsError() {
        ResponseEntity<Map<String, Object>> resp = controller.generate(Map.of());
        assertOkWithErrorFinishReason(resp);
        verify(languageModel, never()).generateResponse(any(), any());
    }

    @Test
    void blankPromptReturnsError() {
        // blank-prompt guard fires before isLoaded() is consulted — no stub needed
        ResponseEntity<Map<String, Object>> resp = controller.generate(Map.of("prompt", "   "));
        assertOkWithErrorFinishReason(resp);
        verify(languageModel, never()).isLoaded();
        verify(languageModel, never()).generateResponse(any(), any());
    }

    // ── No model loaded ───────────────────────────────────────────────────────

    @Test
    void noModelLoadedReturnsErrorFinishReason() {
        when(languageModel.isLoaded()).thenReturn(false);
        ResponseEntity<Map<String, Object>> resp = controller.generate(Map.of("prompt", "hello"));
        assertOkWithErrorFinishReason(resp);
        // Verify no attempt to generate
        verify(languageModel, never()).generateResponse(any(), any());
    }

    @Test
    void noModelLoadedErrorMessageContainsHint() {
        when(languageModel.isLoaded()).thenReturn(false);
        ResponseEntity<Map<String, Object>> resp = controller.generate(Map.of("prompt", "hello"));
        String fr = (String) resp.getBody().get("finishReason");
        assertTrue(fr.contains("no model loaded"), "error message should hint at load; got: " + fr);
    }

    // ── Successful generation ─────────────────────────────────────────────────

    @Test
    void successReturnsCompletedFinishReason() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateResponse(eq("hello"), eq(List.of()))).thenReturn("world");

        ResponseEntity<Map<String, Object>> resp = controller.generate(Map.of("prompt", "hello"));

        assertEquals(200, resp.getStatusCode().value());
        assertEquals("completed", resp.getBody().get("finishReason"));
        assertEquals("world", resp.getBody().get("generatedText"));
    }

    @Test
    void successResponseIncludesAllWireContractFields() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateResponse(any(), any())).thenReturn("ok");

        Map<String, Object> body = controller.generate(Map.of("prompt", "test")).getBody();
        assertNotNull(body);
        assertTrue(body.containsKey("generatedText"),     "missing generatedText");
        assertTrue(body.containsKey("finishReason"),      "missing finishReason");
        assertTrue(body.containsKey("totalTimeMs"),       "missing totalTimeMs");
        assertTrue(body.containsKey("tokensPerSecond"),   "missing tokensPerSecond");
        assertTrue(body.containsKey("firstTokenLatencyMs"), "missing firstTokenLatencyMs");
        assertTrue(body.containsKey("totalTokens"),       "missing totalTokens");
    }

    @Test
    void promptIsPassedToLanguageModelWithEmptyContext() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateResponse(any(), any())).thenReturn("response");

        controller.generate(Map.of("prompt", "my prompt"));

        verify(languageModel).generateResponse(eq("my prompt"), eq(List.of()));
    }

    @Test
    void requestTokenBudgetIsHonoredWhileOtherExtraFieldsRemainCompatible() {
        when(languageModel.isLoaded()).thenReturn(true);
        SameDiffLanguageModelImpl.SamplingOverrides expectedOverrides =
                new SameDiffLanguageModelImpl.SamplingOverrides(
                        0.0, 1, null, null, null, null, null, null, false, List.of());
        when(languageModel.generateResponse(eq("p"), eq(List.of()), eq(512), eq(expectedOverrides)))
                .thenReturn("r");

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("prompt", "p");
        req.put("maxTokens", 512);
        req.put("temperature", 0.0);
        req.put("topK", 1);
        req.put("doSample", false);

        ResponseEntity<Map<String, Object>> resp = controller.generate(req);

        assertEquals("completed", resp.getBody().get("finishReason"));
        verify(languageModel).generateResponse("p", List.of(), 512, expectedOverrides);
        verify(languageModel, never()).generateResponse("p", List.of());
    }

    @Test
    void requestTokenBudgetIsCappedAtServingSafetyLimit() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateResponse(
                eq("p"), eq(List.of()), eq(LlmGenerateController.MAX_REQUEST_MAX_TOKENS)))
                .thenReturn("r");

        ResponseEntity<Map<String, Object>> resp =
                controller.generate(Map.of("prompt", "p", "maxTokens", 50_000));

        assertEquals("completed", resp.getBody().get("finishReason"));
        verify(languageModel).generateResponse(
                "p", List.of(), LlmGenerateController.MAX_REQUEST_MAX_TOKENS);
    }

    @Test
    void oversizedBigIntegerTokenBudgetIsCappedWithoutNarrowingOverflow() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateResponse(
                eq("p"), eq(List.of()), eq(LlmGenerateController.MAX_REQUEST_MAX_TOKENS)))
                .thenReturn("r");

        ResponseEntity<Map<String, Object>> resp = controller.generate(Map.of(
                "prompt", "p",
                "maxTokens", new java.math.BigInteger("18446744073709551617")));

        assertEquals("completed", resp.getBody().get("finishReason"));
        verify(languageModel).generateResponse(
                "p", List.of(), LlmGenerateController.MAX_REQUEST_MAX_TOKENS);
    }

    @Test
    void invalidRequestTokenBudgetReturnsGenerationErrorWithoutCallingModel() {
        ResponseEntity<Map<String, Object>> resp =
                controller.generate(Map.of("prompt", "p", "maxTokens", 0));

        assertOkWithErrorFinishReason(resp);
        verify(languageModel, never()).isLoaded();
        verify(languageModel, never()).generateResponse(any(), any(), anyInt());
    }

    @Test
    void structuredChatPreservesRolesToolsFormatsAndParsedCalls() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateChat(
                any(ai.kompile.core.llm.StructuredChatLanguageModel.Request.class), eq(128)))
                .thenReturn(new ai.kompile.core.llm.StructuredChatLanguageModel.Response(
                        "<think>inspect source</think><|tool_call_start|>"
                                + "[submit_graph_delta(entities=[], relations=[])]<|tool_call_end|>",
                        "",
                        "inspect source",
                        List.of(new ai.kompile.core.llm.StructuredChatLanguageModel.ToolCall(
                                "call-1", "submit_graph_delta",
                                Map.of("entities", List.of(), "relations", List.of()))),
                        List.of()));

        Map<String, Object> request = Map.of(
                "request", Map.of(
                        "messages", List.of(
                                Map.of("role", "system", "content", "extract"),
                                Map.of("role", "user", "content", "source")),
                        "tools", List.of(Map.of(
                                "name", "submit_graph_delta",
                                "description", "submit",
                                "parameters", Map.of("type", "object"))),
                        "addGenerationPrompt", true,
                        "toolDefinitionFormat", "FLAT",
                        "toolCallFormat", "NATIVE"),
                "maxTokens", 128,
                "correlation", Map.of(
                        "crawlJobId", "local-11111111-1111-4111-8111-111111111111",
                        "subprocessRunId", "runtime-1",
                        "transportRequestId", "request-1"));

        ResponseEntity<Map<String, Object>> response = controller.chat(request);

        assertEquals("completed", response.getBody().get("finishReason"));
        assertEquals("", response.getBody().get("content"));
        assertEquals("inspect source", response.getBody().get("reasoningContent"));
        assertEquals(1, ((List<?>) response.getBody().get("toolCalls")).size());
        assertEquals(request.get("correlation"), response.getBody().get("correlation"));
        var captor = org.mockito.ArgumentCaptor.forClass(
                ai.kompile.core.llm.StructuredChatLanguageModel.Request.class);
        verify(languageModel).generateChat(captor.capture(), eq(128));
        assertEquals(List.of("system", "user"),
                captor.getValue().messages().stream().map(
                        ai.kompile.core.llm.StructuredChatLanguageModel.Message::role).toList());
        assertEquals(ai.kompile.core.llm.StructuredChatLanguageModel.ToolDefinitionFormat.FLAT,
                captor.getValue().toolDefinitionFormat());
        assertEquals(ai.kompile.core.llm.StructuredChatLanguageModel.ToolCallFormat.NATIVE,
                captor.getValue().toolCallFormat());
    }

    @Test
    void structuredChatNeverFallsBackToRawGeneration() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateChat(
                any(ai.kompile.core.llm.StructuredChatLanguageModel.Request.class), eq(64)))
                .thenThrow(new IllegalStateException("native parser failed"));

        ResponseEntity<Map<String, Object>> response = controller.chat(Map.of(
                "request", Map.of(
                        "messages", List.of(Map.of("role", "user", "content", "source")),
                        "tools", List.of(),
                        "addGenerationPrompt", true,
                        "toolDefinitionFormat", "FLAT",
                        "toolCallFormat", "NATIVE"),
                "maxTokens", 64));

        assertOkWithErrorFinishReason(response);
        verify(languageModel, never()).generateResponse(any(), any());
        verify(languageModel, never()).generateResponse(any(), any(), anyInt());
    }

    // ── Inline images ─────────────────────────────────────────────────────────

    @Test
    void structuredChatKeepsEachImageOnTheMessageThatSentIt() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateChat(any(StructuredChatLanguageModel.Request.class), eq(256)))
                .thenReturn(new StructuredChatLanguageModel.Response(
                        "an invoice", "an invoice", "", List.of(), List.of(), List.of()));

        // The CLI's local-serving wire shape: images ride on their message, no data: prefix.
        ResponseEntity<Map<String, Object>> response = controller.chat(Map.of(
                "request", Map.of(
                        "messages", List.of(
                                Map.of("role", "system", "content", "read documents"),
                                Map.of("role", "user", "content", "what is this?",
                                        "images", List.of(Map.of(
                                                "mimeType", "image/jpeg",
                                                "base64Data", "/9j/4AAQ")))),
                        "tools", List.of(),
                        "addGenerationPrompt", true,
                        "toolDefinitionFormat", "STANDARD",
                        "toolCallFormat", "NATIVE",
                        "toolChoice", "NONE"),
                "maxTokens", 256));

        assertEquals("completed", response.getBody().get("finishReason"));
        assertEquals("an invoice", response.getBody().get("content"));
        ArgumentCaptor<StructuredChatLanguageModel.Request> captor =
                ArgumentCaptor.forClass(StructuredChatLanguageModel.Request.class);
        verify(languageModel).generateChat(captor.capture(), eq(256));
        StructuredChatLanguageModel.Request parsed = captor.getValue();
        assertEquals(1, parsed.imageCount());
        assertTrue(parsed.images().isEmpty(), "no request-level images on this wire shape");
        assertTrue(parsed.messages().get(0).images().isEmpty());
        StructuredChatLanguageModel.InlineImage image = parsed.messages().get(1).images().get(0);
        assertEquals("image/jpeg", image.mimeType());
        assertEquals("/9j/4AAQ", image.base64Data());
        assertEquals(StructuredChatLanguageModel.ToolChoice.NONE, parsed.toolChoice());
    }

    @Test
    void textOnlyModelImageRefusalSurfacesAsImageInputUnsupported() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateChat(any(StructuredChatLanguageModel.Request.class), eq(64)))
                .thenThrow(new StructuredChatLanguageModel.ImageInputUnsupportedException(
                        "Loaded local model 'lfm' is text-only"));
        Map<String, Object> correlation = Map.of("transportRequestId", "request-7");

        ResponseEntity<Map<String, Object>> response = controller.chat(Map.of(
                "request", Map.of("messages", List.of(Map.of(
                        "role", "user", "content", "what is this?",
                        "images", List.of(Map.of("mimeType", "image/png", "base64Data", "iVBORw0K"))))),
                "maxTokens", 64,
                "correlation", correlation));

        assertOkWithErrorFinishReason(response);
        assertEquals("IMAGE_INPUT_UNSUPPORTED", response.getBody().get("errorKind"));
        assertTrue(((String) response.getBody().get("finishReason")).contains("text-only"));
        assertEquals(correlation, response.getBody().get("correlation"));
    }

    @Test
    void otherUnsupportedOperationsStayGenericBackendFailures() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateChat(any(StructuredChatLanguageModel.Request.class), eq(64)))
                .thenThrow(new UnsupportedOperationException("tool choice REQUIRED not supported"));

        ResponseEntity<Map<String, Object>> response = controller.chat(Map.of(
                "request", Map.of("messages", List.of(Map.of("role", "user", "content", "hi"))),
                "maxTokens", 64));

        assertOkWithErrorFinishReason(response);
        assertFalse(response.getBody().containsKey("errorKind"));
    }

    // ── Generation failure ────────────────────────────────────────────────────

    @Test
    void generationExceptionReturnsErrorFinishReason() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateResponse(any(), any()))
                .thenThrow(new RuntimeException("runner exploded"));

        ResponseEntity<Map<String, Object>> resp = controller.generate(Map.of("prompt", "hello"));
        assertOkWithErrorFinishReason(resp);
        String fr = (String) resp.getBody().get("finishReason");
        assertTrue(fr.contains("runner exploded"), "error message should contain cause; got: " + fr);
    }

    @Test
    void generationExceptionResponseIncludesEmptyGeneratedText() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateResponse(any(), any()))
                .thenThrow(new RuntimeException("boom"));

        Map<String, Object> body = controller.generate(Map.of("prompt", "hi")).getBody();
        assertEquals("", body.get("generatedText"));
    }

    @Test
    void generateAndChatPropagateLastGenerationMetricsAndLengthFinishReason() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateResponse(eq("hi"), eq(List.of()))).thenReturn("truncated");
        when(languageModel.getLastGenerationMetrics()).thenReturn(
                new SameDiffLanguageModelImpl.LastGenerationMetrics(42, 128, 170, 31.5, 85L, "length"));

        Map<String, Object> genBody = controller.generate(Map.of("prompt", "hi")).getBody();
        assertEquals("length", genBody.get("finishReason"));
        assertEquals(42, genBody.get("promptTokens"));
        assertEquals(128, genBody.get("completionTokens"));
        assertEquals(170, genBody.get("totalTokens"));
        assertEquals(31.5, genBody.get("tokensPerSecond"));
        assertEquals(85L, genBody.get("firstTokenLatencyMs"));

        when(languageModel.generateChat(any(StructuredChatLanguageModel.Request.class), eq(128)))
                .thenReturn(new StructuredChatLanguageModel.Response(
                        "partial", "partial", "", List.of(), List.of(), List.of()));
        Map<String, Object> chatBody = controller.chat(Map.of(
                "request", Map.of("messages", List.of(Map.of("role", "user", "content", "hi"))),
                "maxTokens", 128)).getBody();
        assertEquals("length", chatBody.get("finishReason"));
        assertEquals(42, chatBody.get("promptTokens"));
        assertEquals(128, chatBody.get("completionTokens"));
        assertEquals(170, chatBody.get("totalTokens"));
        assertEquals(31.5, chatBody.get("tokensPerSecond"));
        assertEquals(85L, chatBody.get("firstTokenLatencyMs"));
    }

    @Test
    void chatForwardsSamplingOverridesAndRespectsDynamicModelMaxOutputCeiling() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.getMaxOutputTokens()).thenReturn(8192);
        ArgumentCaptor<SameDiffLanguageModelImpl.SamplingOverrides> overridesCaptor =
                ArgumentCaptor.forClass(SameDiffLanguageModelImpl.SamplingOverrides.class);
        when(languageModel.generateChat(
                any(StructuredChatLanguageModel.Request.class), eq(6000), overridesCaptor.capture()))
                .thenReturn(new StructuredChatLanguageModel.Response(
                        "done", "done", "", List.of(), List.of(), List.of()));

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("request", Map.of("messages", List.of(Map.of("role", "user", "content", "hi"))));
        req.put("maxTokens", 6000);
        req.put("temperature", 0.25);
        req.put("topP", 0.85);
        req.put("stop", List.of("END"));

        ResponseEntity<Map<String, Object>> resp = controller.chat(req);

        assertEquals("completed", resp.getBody().get("finishReason"));
        SameDiffLanguageModelImpl.SamplingOverrides captured = overridesCaptor.getValue();
        assertEquals(0.25, captured.temperature());
        assertEquals(0.85, captured.topP());
        assertEquals(List.of("END"), captured.stopSequences());
    }

    @Test
    void chatStreamForwardsDeltasAndCancelSignalsLanguageModel() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateChatStreaming(
                any(StructuredChatLanguageModel.Request.class),
                eq(64),
                any(),
                any()))
                .thenAnswer(inv -> {
                    Consumer<String> cb = inv.getArgument(3);
                    cb.accept("hel");
                    cb.accept("lo");
                    return new StructuredChatLanguageModel.Response(
                            "hello", "hello", "", List.of(), List.of(), List.of());
                });

        List<String> deltas = new ArrayList<>();
        ResponseEntity<Map<String, Object>> resp = controller.chatStream(
                Map.of("request", Map.of("messages", List.of(Map.of("role", "user", "content", "hi"))),
                        "maxTokens", 64),
                deltas::add);

        assertEquals("completed", resp.getBody().get("finishReason"));
        assertEquals(List.of("hel", "lo"), deltas);

        when(languageModel.cancelActiveGeneration()).thenReturn(true);
        ResponseEntity<Map<String, Object>> cancelResp = controller.cancel();
        assertEquals(200, cancelResp.getStatusCode().value());
        assertEquals(true, cancelResp.getBody().get("success"));
        assertEquals(true, cancelResp.getBody().get("cancelled"));
        verify(languageModel).cancelActiveGeneration();
    }

    @Test
    void chatForwardsBatchRequestOptionsAndMapsQueueFullToHttp429() {
        when(languageModel.isLoaded()).thenReturn(true);
        ArgumentCaptor<BatchRequestOptions> optsCaptor = ArgumentCaptor.forClass(BatchRequestOptions.class);
        when(languageModel.generateChat(
                any(StructuredChatLanguageModel.Request.class),
                eq(64),
                isNull(),
                eq("req-rt-1"),
                optsCaptor.capture()))
                .thenReturn(new StructuredChatLanguageModel.Response(
                        "{\"ok\":true}", "{\"ok\":true}", "", List.of(), List.of(), List.of()));

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("request", Map.of("messages", List.of(Map.of("role", "user", "content", "hi"))));
        req.put("maxTokens", 64);
        req.put("requestId", "req-rt-1");
        req.put("priority", 7);
        req.put("timeoutMs", 5000L);
        req.put("adapterId", "lora-sql-v2");
        req.put("responseFormat", "json_object");

        ResponseEntity<Map<String, Object>> okResp = controller.chat(req);
        assertEquals(200, okResp.getStatusCode().value());
        BatchRequestOptions captured = optsCaptor.getValue();
        assertEquals(7, captured.getPriority());
        assertTrue(captured.getDeadlineEpochMs() > System.currentTimeMillis());
        assertEquals("lora-sql-v2", captured.getAdapterId());
        assertInstanceOf(JsonObjectConstraint.class, captured.getTextConstraint());

        when(languageModel.generateChat(
                any(StructuredChatLanguageModel.Request.class),
                eq(64),
                isNull(),
                eq("req-rt-2"),
                any(BatchRequestOptions.class)))
                .thenThrow(new ContinuousBatchScheduler.QueueFullException(8, 8, 1));

        req.put("requestId", "req-rt-2");
        ResponseEntity<Map<String, Object>> fullResp = controller.chat(req);
        assertEquals(429, fullResp.getStatusCode().value());
        assertEquals("1", fullResp.getHeaders().getFirst("Retry-After"));
        assertEquals("error: queue full", fullResp.getBody().get("finishReason"));
        assertEquals(8, fullResp.getBody().get("queueDepth"));
        assertEquals(8, fullResp.getBody().get("maxQueueDepth"));
    }

    @Test
    void contextLengthExceededReturnsStructuredErrorKindAndTokenCounts() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateChat(any(StructuredChatLanguageModel.Request.class), eq(128)))
                .thenThrow(new StructuredChatLanguageModel.ContextLengthExceededException(
                        "qwen3-4b", 5200, 4096));

        ResponseEntity<Map<String, Object>> chatResp = controller.chat(Map.of(
                "request", Map.of("messages", List.of(Map.of("role", "user", "content", "huge input"))),
                "maxTokens", 128));
        assertOkWithErrorFinishReason(chatResp);
        assertEquals("CONTEXT_LENGTH_EXCEEDED", chatResp.getBody().get("errorKind"));
        assertEquals(5200, chatResp.getBody().get("promptTokens"));
        assertEquals(4096, chatResp.getBody().get("maxContextLength"));
        assertTrue(((String) chatResp.getBody().get("finishReason")).contains("context_length_exceeded"));

        when(languageModel.generateResponse(eq("huge prompt"), eq(List.of())))
                .thenThrow(new StructuredChatLanguageModel.ContextLengthExceededException(
                        "qwen3-4b", 4500, 4096));
        ResponseEntity<Map<String, Object>> genResp = controller.generate(Map.of("prompt", "huge prompt"));
        assertOkWithErrorFinishReason(genResp);
        assertEquals("CONTEXT_LENGTH_EXCEEDED", genResp.getBody().get("errorKind"));
        assertEquals(4500, genResp.getBody().get("promptTokens"));
        assertEquals(4096, genResp.getBody().get("maxContextLength"));
    }

    @Test
    void enforceContextBudgetRejectsOverflowAndClampsOutputToRemainingWindow() {
        assertEquals(256, SameDiffLanguageModelImpl.GenerationPipelineBackend
                .enforceContextBudget(1000, 4096, 256));
        assertEquals(96, SameDiffLanguageModelImpl.GenerationPipelineBackend
                .enforceContextBudget(4000, 4096, 256));
        StructuredChatLanguageModel.ContextLengthExceededException ex = assertThrows(
                StructuredChatLanguageModel.ContextLengthExceededException.class,
                () -> SameDiffLanguageModelImpl.GenerationPipelineBackend
                        .enforceContextBudget(4096, 4096, 128));
        assertEquals(4096, ex.promptTokens());
        assertEquals(4096, ex.maxContextLength());
        assertTrue(ex.getMessage().contains("context_length_exceeded"));
    }

    @Test
    void chatRequestDefaultsOmittedAddGenerationPromptToTrueAndRespectsExplicitFalse() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.generateChat(any(StructuredChatLanguageModel.Request.class), eq(64)))
                .thenReturn(new StructuredChatLanguageModel.Response(
                        "391", "391", "", List.of(), List.of(), List.of()));

        controller.chat(Map.of(
                "request", Map.of("messages", List.of(Map.of("role", "user", "content", "17*23"))),
                "maxTokens", 64));
        controller.chat(Map.of(
                "request", Map.of(
                        "messages", List.of(Map.of("role", "user", "content", "17*23")),
                        "addGenerationPrompt", false),
                "maxTokens", 64));

        ArgumentCaptor<StructuredChatLanguageModel.Request> captor =
                ArgumentCaptor.forClass(StructuredChatLanguageModel.Request.class);
        verify(languageModel, times(2)).generateChat(captor.capture(), eq(64));
        List<StructuredChatLanguageModel.Request> captured = captor.getAllValues();
        assertTrue(captured.get(0).addGenerationPrompt(),
                "omitted addGenerationPrompt must default to true");
        assertFalse(captured.get(1).addGenerationPrompt(),
                "explicit addGenerationPrompt=false must be preserved");
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static void assertOkWithErrorFinishReason(ResponseEntity<Map<String, Object>> resp) {
        assertNotNull(resp);
        assertNotNull(resp.getBody());
        assertEquals(200, resp.getStatusCode().value(),
                "always HTTP 200 (error encoded in finishReason)");
        String fr = (String) resp.getBody().get("finishReason");
        assertNotNull(fr, "finishReason must be present");
        assertTrue(fr.toLowerCase().startsWith("error"),
                "finishReason should start with 'error', got: " + fr);
    }
}
