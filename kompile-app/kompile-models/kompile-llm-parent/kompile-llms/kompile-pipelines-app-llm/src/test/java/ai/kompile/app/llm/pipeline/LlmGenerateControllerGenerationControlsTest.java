/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.app.llm.pipeline;

import ai.kompile.core.llm.StructuredChatLanguageModel;
import org.eclipse.deeplearning4j.llm.generation.batch.BatchRequestOptions;
import org.eclipse.deeplearning4j.llm.generation.constraint.JsonSchemaConstraint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class LlmGenerateControllerGenerationControlsTest {

    @Mock
    private SameDiffLanguageModelImpl languageModel;

    private LlmGenerateController controller;

    @BeforeEach
    void setUp() {
        controller = new LlmGenerateController(languageModel);
    }

    @Test
    @SuppressWarnings("unchecked")
    void chatStreamAcceptsMaxOutputTokensAndUnwrapsOpenAiResponseFormatSchema() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.getMaxOutputTokens()).thenReturn(4096);
        ArgumentCaptor<SameDiffLanguageModelImpl.SamplingOverrides> overridesCaptor =
                ArgumentCaptor.forClass(SameDiffLanguageModelImpl.SamplingOverrides.class);
        ArgumentCaptor<BatchRequestOptions> batchCaptor =
                ArgumentCaptor.forClass(BatchRequestOptions.class);
        when(languageModel.generateChatStreaming(
                any(StructuredChatLanguageModel.Request.class),
                eq(256),
                overridesCaptor.capture(),
                isNull(),
                batchCaptor.capture(),
                any(Consumer.class)))
                .thenReturn(new StructuredChatLanguageModel.Response(
                        "{\"ok\":true}", "{\"ok\":true}", "", List.of(), List.of(), List.of()));

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("request", Map.of("messages", List.of(Map.of("role", "user", "content", "hi"))));
        req.put("maxOutputTokens", 256);
        req.put("temperature", 0.15);
        req.put("top_p", 0.9);
        req.put("response_format", Map.of(
                "type", "json_schema",
                "json_schema", Map.of(
                        "name", "pipeline_output",
                        "strict", true,
                        "schema", Map.of(
                                "type", "object",
                                "properties", Map.of("ok", Map.of("type", "boolean")),
                                "required", List.of("ok")))));

        ResponseEntity<Map<String, Object>> resp = controller.chatStream(req, delta -> { });

        assertEquals(200, resp.getStatusCode().value());
        assertEquals("completed", resp.getBody().get("finishReason"));
        assertEquals(0.15, overridesCaptor.getValue().temperature(), 1e-6);
        assertEquals(0.9, overridesCaptor.getValue().topP(), 1e-6);
        assertInstanceOf(JsonSchemaConstraint.class, batchCaptor.getValue().getTextConstraint());
    }

    @Test
    void chatStreamAcceptsSnakeCaseMaxTokensAlias() {
        when(languageModel.isLoaded()).thenReturn(true);
        when(languageModel.getMaxOutputTokens()).thenReturn(4096);
        when(languageModel.generateChatStreaming(
                any(StructuredChatLanguageModel.Request.class),
                eq(128),
                isNull(),
                any(Consumer.class)))
                .thenReturn(new StructuredChatLanguageModel.Response(
                        "ok", "ok", "", List.of(), List.of(), List.of()));

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("request", Map.of("messages", List.of(Map.of("role", "user", "content", "hi"))));
        req.put("max_tokens", 128);

        ResponseEntity<Map<String, Object>> resp = controller.chatStream(req, delta -> { });

        assertEquals(200, resp.getStatusCode().value());
        assertEquals("completed", resp.getBody().get("finishReason"));
    }
}
