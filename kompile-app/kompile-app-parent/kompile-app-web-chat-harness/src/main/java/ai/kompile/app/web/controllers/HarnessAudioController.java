/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.app.web.controllers;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Slim real-time audio synthesis proxy for the Kompile Web Chat Harness.
 *
 * <p>Forwards browser TTS streaming requests ({@code POST /api/agents/chat/audio/stream})
 * directly to the configured Model Staging service's OpenAI-compatible real-time
 * {@code /v1/audio/speech} endpoint without pulling any ML/ND4J dependencies into the
 * slim web harness.</p>
 */
@RestController
@RequestMapping("/api/agents/chat/audio")
public class HarnessAudioController {

    private static final Logger LOG = LoggerFactory.getLogger(HarnessAudioController.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int STREAM_BUFFER_BYTES = 4096;

    private final String stagingBaseUrl;
    private final String bearerToken;
    private final HttpClient httpClient;

    public HarnessAudioController(
            @Value("${kompile.staging.url:${KOMPILE_STAGING_URL:http://localhost:8090}}") String stagingBaseUrl,
            @Value("${kompile.staging.artifact-transfer-token:}") String bearerToken) {
        this.stagingBaseUrl = normalizeBaseUrl(stagingBaseUrl);
        this.bearerToken = bearerToken == null ? "" : bearerToken.trim();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured", !stagingBaseUrl.isBlank());
        out.put("stagingUrl", stagingBaseUrl);
        out.put("streamPath", "/api/agents/chat/audio/stream");
        out.put("formats", List.of("pcm", "sse"));
        return out;
    }

    /**
     * Stream real-time synthesized audio from Model Staging to the browser.
     *
     * <p>Streams chunked raw 16-bit signed LE mono PCM ({@code format="pcm"}, default) or
     * Server-Sent Events ({@code format="sse"}), flushing every chunk immediately and closing
     * the upstream connection as soon as the browser disconnects.</p>
     */
    @PostMapping("/stream")
    public void stream(@RequestBody AudioStreamRequest request, HttpServletResponse response) throws IOException {
        if (request == null || request.text() == null || request.text().isBlank()) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, "text must not be blank");
            return;
        }
        String effectiveBase = (request.stagingUrl() != null && !request.stagingUrl().isBlank())
                ? normalizeBaseUrl(request.stagingUrl())
                : stagingBaseUrl;
        if (effectiveBase.isBlank()) {
            writeJsonError(response, HttpStatus.SERVICE_UNAVAILABLE,
                    "No Kompile Model Staging URL configured for real-time audio");
            return;
        }
        String format = (request.format() == null || request.format().isBlank())
                ? "pcm" : request.format().trim().toLowerCase(Locale.ROOT);
        if (!"pcm".equals(format) && !"sse".equals(format)) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, "format must be 'pcm' or 'sse'");
            return;
        }

        Map<String, Object> upstreamPayload = new LinkedHashMap<>();
        upstreamPayload.put("input", request.text());
        if (request.model() != null && !request.model().isBlank()) {
            upstreamPayload.put("model", request.model());
        }
        if (request.voice() != null && !request.voice().isBlank()) {
            upstreamPayload.put("voice", request.voice());
        }
        if (request.language() != null && !request.language().isBlank()) {
            upstreamPayload.put("language", request.language());
        }
        if (request.speed() != null) {
            upstreamPayload.put("speed", request.speed());
        }
        if (request.sampleRate() != null) {
            upstreamPayload.put("sample_rate", request.sampleRate());
        }
        if (request.isPhonemes() != null) {
            upstreamPayload.put("is_phonemes", request.isPhonemes());
        }
        if ("sse".equals(format)) {
            upstreamPayload.put("stream_format", "sse");
        } else {
            upstreamPayload.put("response_format", "pcm");
            upstreamPayload.put("stream", true);
        }

        URI targetUri;
        try {
            targetUri = URI.create(effectiveBase + "/v1/audio/speech");
            String scheme = targetUri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                writeJsonError(response, HttpStatus.BAD_REQUEST, "stagingUrl must use http or https");
                return;
            }
        } catch (IllegalArgumentException invalid) {
            writeJsonError(response, HttpStatus.BAD_REQUEST, "Invalid stagingUrl: " + effectiveBase);
            return;
        }

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(targetUri)
                .timeout(Duration.ofMinutes(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(upstreamPayload), StandardCharsets.UTF_8));
        if (!bearerToken.isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + bearerToken);
        }

        try {
            HttpResponse<InputStream> upstream = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = upstream.statusCode();
            try (InputStream in = upstream.body()) {
                if (status < 200 || status >= 300) {
                    byte[] errBody = in.readAllBytes();
                    response.setStatus(status);
                    response.setContentType(upstream.headers()
                            .firstValue("Content-Type").orElse(MediaType.APPLICATION_JSON_VALUE));
                    response.getOutputStream().write(errBody);
                    response.flushBuffer();
                    return;
                }

                response.setStatus(HttpStatus.OK.value());
                String contentType = upstream.headers().firstValue("Content-Type")
                        .orElse("sse".equals(format)
                                ? "text/event-stream; charset=UTF-8"
                                : "audio/pcm; rate=24000; channels=1; format=s16le");
                response.setContentType(contentType);
                response.setHeader("Cache-Control", "no-cache");
                response.setHeader("X-Accel-Buffering", "no");
                upstream.headers().firstValue("X-Audio-Sample-Rate")
                        .ifPresent(v -> response.setHeader("X-Audio-Sample-Rate", v));
                upstream.headers().firstValue("X-Audio-Channels")
                        .ifPresent(v -> response.setHeader("X-Audio-Channels", v));
                upstream.headers().firstValue("X-Audio-Format")
                        .ifPresent(v -> response.setHeader("X-Audio-Format", v));

                OutputStream out = response.getOutputStream();
                byte[] buf = new byte[STREAM_BUFFER_BYTES];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    out.flush();
                    response.flushBuffer();
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (!response.isCommitted()) {
                writeJsonError(response, HttpStatus.SERVICE_UNAVAILABLE, "Audio stream interrupted");
            }
        } catch (IOException io) {
            LOG.debug("Audio stream ended/failed against {}: {}", targetUri, io.getMessage());
            if (!response.isCommitted()) {
                writeJsonError(response, HttpStatus.BAD_GATEWAY,
                        "Could not connect to Model Staging audio endpoint at " + effectiveBase);
            }
        }
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static void writeJsonError(HttpServletResponse response, HttpStatus status, String message)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getOutputStream().write(JSON.writeValueAsBytes(Map.of(
                "status", status.value(),
                "error", message == null ? status.getReasonPhrase() : message)));
        response.flushBuffer();
    }

    public record AudioStreamRequest(
            String text,
            String voice,
            String language,
            Double speed,
            Integer sampleRate,
            String format,
            String model,
            Boolean isPhonemes,
            String stagingUrl
    ) { }
}
