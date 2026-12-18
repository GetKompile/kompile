/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.cli.mobile;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Real-time audio synthesis streaming bridge for the embedded AOT Kompile mobile harness.
 *
 * <p>Connects to a Kompile Model Staging service's OpenAI-compatible real-time
 * {@code /v1/audio/speech} ({@code response_format="pcm", stream=true}) endpoint on a background
 * thread and buffers decoded PCM16LE chunks for low-latency polling by Android ({@code AudioTrack})
 * and iOS ({@code AVAudioEngine}) without requiring direct HTTP clients in Swift/Kotlin UI code.</p>
 */
final class MobileAudioBridge implements AutoCloseable {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int READ_CHUNK_BYTES = 4096;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final Map<String, AudioStreamSession> sessions = new ConcurrentHashMap<>();

    ObjectNode startStream(JsonNode params) {
        String baseUrl = normalizeBaseUrl(params.path("baseUrl").asText(""));
        String text = params.path("text").asText("");
        if (baseUrl.isEmpty()) {
            return error("baseUrl is required (e.g. http://workstation:8090)");
        }
        if (text.isBlank()) {
            return error("text must not be blank");
        }
        URI targetUri;
        try {
            targetUri = URI.create(baseUrl + "/v1/audio/speech");
            String scheme = targetUri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return error("baseUrl must use http or https");
            }
        } catch (IllegalArgumentException invalid) {
            return error("Invalid baseUrl: " + baseUrl);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("input", text);
        body.put("response_format", "pcm");
        body.put("stream", true);
        if (!params.path("model").asText("").isBlank()) {
            body.put("model", params.path("model").asText());
        }
        if (!params.path("voice").asText("").isBlank()) {
            body.put("voice", params.path("voice").asText());
        }
        if (!params.path("language").asText("").isBlank()) {
            body.put("language", params.path("language").asText());
        }
        if (params.has("speed") && params.get("speed").isNumber()) {
            body.put("speed", params.get("speed").asDouble());
        }
        if (params.has("sampleRate") && params.get("sampleRate").isIntegralNumber()) {
            body.put("sample_rate", params.get("sampleRate").asInt());
        }
        if (params.has("isPhonemes") && params.get("isPhonemes").isBoolean()) {
            body.put("is_phonemes", params.get("isPhonemes").asBoolean());
        }
        if (params.has("lengthScale") && params.get("lengthScale").isNumber()) {
            body.put("length_scale", params.get("lengthScale").asDouble());
        }
        if (params.has("noiseScale") && params.get("noiseScale").isNumber()) {
            body.put("noise_scale", params.get("noiseScale").asDouble());
        }
        if (params.has("noiseW") && params.get("noiseW").isNumber()) {
            body.put("noise_w", params.get("noiseW").asDouble());
        }

        String bearer = params.path("bearerToken").asText("").trim();
        String streamId = "aud-" + UUID.randomUUID();
        AudioStreamSession session = new AudioStreamSession(streamId);
        sessions.put(streamId, session);

        Thread worker = new Thread(() -> runStream(session, targetUri, body, bearer), "mobile-audio-" + streamId);
        worker.setDaemon(true);
        session.workerThread = worker;
        worker.start();

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("streamId", streamId);
        return out;
    }

    ObjectNode pollStream(JsonNode params) {
        String streamId = params.path("streamId").asText("");
        long timeoutMs = Math.max(0L, Math.min(5000L, params.path("timeoutMs").asLong(150L)));
        AudioStreamSession session = sessions.get(streamId);
        if (session == null) {
            return error("Unknown audio streamId: " + streamId);
        }

        ArrayNode events = MAPPER.createArrayNode();
        try {
            ObjectNode first = session.queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
            if (first != null) {
                events.add(first);
                while (events.size() < 32) {
                    ObjectNode next = session.queue.poll();
                    if (next == null) {
                        break;
                    }
                    events.add(next);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }

        boolean done = session.finished.get() && session.queue.isEmpty();
        if (done) {
            sessions.remove(streamId);
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("streamId", streamId);
        out.put("sampleRateHz", session.sampleRateHz.get());
        out.put("done", done);
        out.set("events", events);
        return out;
    }

    ObjectNode cancelStream(JsonNode params) {
        String streamId = params.path("streamId").asText("");
        AudioStreamSession session = sessions.remove(streamId);
        if (session != null) {
            session.cancel();
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("streamId", streamId);
        out.put("cancelled", session != null);
        return out;
    }

    @Override
    public void close() {
        for (AudioStreamSession session : sessions.values()) {
            session.cancel();
        }
        sessions.clear();
    }

    private void runStream(AudioStreamSession session,
                           URI targetUri,
                           Map<String, Object> body,
                           String bearer) {
        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(targetUri)
                    .timeout(Duration.ofMinutes(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body), StandardCharsets.UTF_8));
            if (!bearer.isEmpty()) {
                reqBuilder.header("Authorization", "Bearer " + bearer);
            }
            HttpResponse<InputStream> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            try (InputStream in = response.body()) {
                session.activeStream = in;
                if (status < 200 || status >= 300) {
                    String errMsg = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    session.emitError("Audio endpoint returned HTTP " + status + ": " + errMsg);
                    return;
                }
                int sr = parseSampleRate(response.headers().firstValue("X-Audio-Sample-Rate").orElse("24000"));
                session.sampleRateHz.set(sr);

                byte[] buf = new byte[READ_CHUNK_BYTES];
                byte[] carry = new byte[1];
                boolean hasCarry = false;
                int chunkIdx = 0;
                int read;
                while (!session.cancelled.get() && (read = in.read(buf)) != -1) {
                    if (read == 0) {
                        continue;
                    }
                    int total = read + (hasCarry ? 1 : 0);
                    int evenBytes = total & ~1;
                    byte[] pcm = new byte[evenBytes];
                    int offset = 0;
                    if (hasCarry) {
                        pcm[0] = carry[0];
                        offset = 1;
                    }
                    int fromBuf = evenBytes - offset;
                    if (fromBuf > 0) {
                        System.arraycopy(buf, 0, pcm, offset, fromBuf);
                    }
                    hasCarry = (total & 1) != 0;
                    if (hasCarry) {
                        carry[0] = buf[read - 1];
                    }
                    if (evenBytes > 0) {
                        ObjectNode ev = MAPPER.createObjectNode();
                        ev.put("type", "audio.chunk");
                        ev.put("audio", Base64.getEncoder().encodeToString(pcm));
                        ev.put("sampleRateHz", sr);
                        ev.put("chunkIndex", chunkIdx++);
                        session.queue.offer(ev);
                    }
                }
                if (!session.cancelled.get()) {
                    ObjectNode done = MAPPER.createObjectNode();
                    done.put("type", "audio.done");
                    done.put("sampleRateHz", sr);
                    done.put("chunks", chunkIdx);
                    session.queue.offer(done);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (!session.cancelled.get()) {
                session.emitError("Audio stream interrupted");
            }
        } catch (Exception ex) {
            if (!session.cancelled.get()) {
                session.emitError(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
            }
        } finally {
            session.finished.set(true);
        }
    }

    private static int parseSampleRate(String value) {
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed > 0 ? parsed : 24_000;
        } catch (NumberFormatException e) {
            return 24_000;
        }
    }

    private static String normalizeBaseUrl(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static ObjectNode error(String message) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", false);
        out.put("error", message);
        return out;
    }

    private static final class AudioStreamSession {
        final String id;
        final BlockingQueue<ObjectNode> queue = new LinkedBlockingQueue<>();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean finished = new AtomicBoolean(false);
        final AtomicInteger sampleRateHz = new AtomicInteger(24_000);
        volatile Thread workerThread;
        volatile InputStream activeStream;

        AudioStreamSession(String id) {
            this.id = id;
        }

        void emitError(String message) {
            ObjectNode ev = MAPPER.createObjectNode();
            ev.put("type", "audio.error");
            ev.put("error", message);
            queue.offer(ev);
        }

        void cancel() {
            cancelled.set(true);
            finished.set(true);
            InputStream in = activeStream;
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // best-effort cancel
                }
            }
            Thread t = workerThread;
            if (t != null) {
                t.interrupt();
            }
        }
    }
}
