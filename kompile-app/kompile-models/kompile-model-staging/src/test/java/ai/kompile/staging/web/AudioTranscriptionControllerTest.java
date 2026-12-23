/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.staging.web;

import ai.kompile.staging.execution.audio.AudioTranscriptionService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AudioTranscriptionControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void transcribesVerboseJsonJsonAndPlainText() throws Exception {
        AudioTranscriptionService svc = mock(AudioTranscriptionService.class);
        when(svc.transcribe(any())).thenReturn(new AudioTranscriptionService.TranscribeResponse(
                "hello from parakeet",
                "en",
                1.5,
                "parakeet-tdt-0.6b-v2",
                "parakeet-tdt",
                List.of(new AudioTranscriptionService.SegmentDto(0.0, 1.5, "hello from parakeet"))));

        AudioTranscriptionController controller = new AudioTranscriptionController(svc, "secret-token");
        MockMultipartFile wav = new MockMultipartFile("file", "sample.wav", "audio/wav", new byte[]{1, 2, 3, 4});

        // Unauthorized rejected
        ResponseEntity<?> unauth = controller.transcribe(null, wav, null, "en", "transcribe", null, "verbose_json", 1);
        assertEquals(HttpStatus.UNAUTHORIZED, unauth.getStatusCode());

        // Verbose JSON
        ResponseEntity<?> verbose = controller.transcribe(
                "Bearer secret-token", wav, "parakeet-tdt-0.6b-v2", "en", "transcribe", null, "verbose_json", 1);
        assertEquals(HttpStatus.OK, verbose.getStatusCode());
        Map<String, Object> body = (Map<String, Object>) verbose.getBody();
        assertNotNull(body);
        assertEquals("hello from parakeet", body.get("text"));
        assertEquals("parakeet-tdt", body.get("architecture"));
        assertEquals(1.5, body.get("duration"));

        // Plain JSON (OpenAI default)
        ResponseEntity<?> json = controller.transcribe(
                "Bearer secret-token", wav, null, null, "transcribe", null, "json", 1);
        assertEquals(HttpStatus.OK, json.getStatusCode());
        assertEquals(Map.of("text", "hello from parakeet"), json.getBody());

        // Plain text
        ResponseEntity<?> text = controller.transcribe(
                "Bearer secret-token", wav, null, null, "transcribe", null, "text", 1);
        assertEquals(HttpStatus.OK, text.getStatusCode());
        assertEquals("hello from parakeet", text.getBody());
    }

    @Test
    void returns503WhenNoModelInstalled() throws Exception {
        AudioTranscriptionService svc = mock(AudioTranscriptionService.class);
        when(svc.transcribe(any())).thenThrow(new AudioTranscriptionService.ModelUnavailableException("no model"));
        AudioTranscriptionController controller = new AudioTranscriptionController(svc, "");
        MockMultipartFile wav = new MockMultipartFile("file", "sample.wav", "audio/wav", new byte[]{1, 2});

        ResponseEntity<?> res = controller.transcribe(null, wav, null, null, "transcribe", null, "verbose_json", 1);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, res.getStatusCode());
    }
}
