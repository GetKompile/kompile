/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.llm.pipeline;

import ai.kompile.utils.LocalModelMetadata;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.deeplearning4j.llm.generation.GenerationPipeline;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.ResponseEntity;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LlmModelControllerPrefillProgressTest {

    @Test
    void statusReportsLiveChunkedPrefillProgressAndOverridesSteadyDspPhase(@TempDir Path tmp) {
        SameDiffLanguageModelImpl lm = mock(SameDiffLanguageModelImpl.class);
        when(lm.isLoaded()).thenReturn(true);
        when(lm.getLoadedModelId()).thenReturn("ego-ai/Gemma-4-31B-Persona-Voice-GGUF");
        when(lm.getThinkingControls()).thenReturn(LocalModelMetadata.ThinkingControls.NONE);
        when(lm.getInflightGenerationCount()).thenReturn(1);
        when(lm.getDspPlanPhase()).thenReturn("GRAPH_REPLAY");
        when(lm.getActivePrefillProgress()).thenReturn(new GenerationPipeline.PrefillProgress(
                3, 8, 3072, 8192, 1024, System.currentTimeMillis() - 1200L));

        LlmModelController controller = new LlmModelController(
                lm, new RestTemplateBuilder(), new ObjectMapper(), "http://127.0.0.1:8090", tmp.toString());

        ResponseEntity<Map<String, Object>> resp = controller.status();
        Map<String, Object> body = resp.getBody();
        assertNotNull(body);
        assertEquals(true, body.get("prefillActive"));
        assertEquals(3, body.get("prefillChunkIndex"));
        assertEquals(8, body.get("prefillTotalChunks"));
        assertEquals(3072, body.get("prefillProcessedTokens"));
        assertEquals(8192, body.get("prefillTotalTokens"));
        assertEquals(1024, body.get("prefillReusedTokens"));
        String phase = String.valueOf(body.get("dspPlanPhase"));
        assertTrue(phase.contains("Prefilling prompt (3/8 chunks"), "Expected prefill summary in dspPlanPhase: " + phase);
    }

    @Test
    void statusPreservesDspWarmupPhaseAndReportsInactiveWhenIdle(@TempDir Path tmp) {
        SameDiffLanguageModelImpl lm = mock(SameDiffLanguageModelImpl.class);
        when(lm.isLoaded()).thenReturn(true);
        when(lm.getThinkingControls()).thenReturn(LocalModelMetadata.ThinkingControls.NONE);
        when(lm.getInflightGenerationCount()).thenReturn(1);
        when(lm.getDspPlanPhase()).thenReturn("COMPILING_TRITON");
        when(lm.getActivePrefillProgress()).thenReturn(new GenerationPipeline.PrefillProgress(
                1, 8, 0, 8192, 0, System.currentTimeMillis()));

        LlmModelController controller = new LlmModelController(
                lm, new RestTemplateBuilder(), new ObjectMapper(), "http://127.0.0.1:8090", tmp.toString());

        Map<String, Object> warmingBody = controller.status().getBody();
        assertNotNull(warmingBody);
        assertEquals(true, warmingBody.get("prefillActive"));
        assertEquals("COMPILING_TRITON", warmingBody.get("dspPlanPhase"));

        when(lm.getActivePrefillProgress()).thenReturn(null);
        Map<String, Object> idleBody = controller.status().getBody();
        assertNotNull(idleBody);
        assertFalse((Boolean) idleBody.get("prefillActive"));
    }
}
