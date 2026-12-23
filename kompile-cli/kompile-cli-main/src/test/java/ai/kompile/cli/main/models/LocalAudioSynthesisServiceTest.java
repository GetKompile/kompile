/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.models;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class LocalAudioSynthesisServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void resolvesKokoroAndPiperModelsFromRegistryAndExposesThemInLocalModelList() throws Exception {
        Path home = Files.createDirectories(tempDir.resolve("home"));
        Path install = Files.createDirectories(tempDir.resolve("install"));
        Path modelsDir = Files.createDirectories(home.resolve("models"));

        Path kokoroDir = Files.createDirectories(modelsDir.resolve("kokoro-82m-v1.0-int8"));
        Files.writeString(kokoroDir.resolve("model_quantized.onnx"), "kokoro-bytes", StandardCharsets.UTF_8);
        Files.createDirectories(kokoroDir.resolve("voices"));

        Path piperDir = Files.createDirectories(modelsDir.resolve("piper-en-us-lessac-medium"));
        Files.writeString(piperDir.resolve("en_US-lessac-medium.onnx"), "piper-bytes", StandardCharsets.UTF_8);
        Files.writeString(piperDir.resolve("en_US-lessac-medium.onnx.json"), "{}", StandardCharsets.UTF_8);

        Files.writeString(modelsDir.resolve("registry.json"), """
                {
                  "models": {
                    "kokoro-82m-v1.0-int8": {
                      "type": "AUDIO_SYNTHESIS",
                      "status": "ACTIVE",
                      "path": "kokoro-82m-v1.0-int8",
                      "modelFile": "model_quantized.onnx",
                      "audioSynthesis": {
                        "backend": "kokoro_tts",
                        "sample_rate_hz": 24000,
                        "voice": "af_heart"
                      }
                    },
                    "piper-en-us-lessac-medium": {
                      "type": "AUDIO_SYNTHESIS",
                      "status": "STAGED",
                      "path": "piper-en-us-lessac-medium",
                      "modelFile": "en_US-lessac-medium.onnx",
                      "audioSynthesis": {
                        "backend": "piper_tts",
                        "sample_rate_hz": 22050
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        Optional<LocalAudioSynthesisService.ResolvedLocalAudioModel> kokoro =
                LocalAudioSynthesisService.resolveLocalAudioModel(home, install, "kokoro-82m-v1.0-int8");
        assertTrue(kokoro.isPresent());
        assertEquals("kokoro_tts", kokoro.get().backend());
        assertEquals(24_000, kokoro.get().sampleRateHz());
        assertEquals("af_heart", kokoro.get().defaultVoice());
        assertNotNull(kokoro.get().voicesPath());

        Optional<LocalAudioSynthesisService.ResolvedLocalAudioModel> piper =
                LocalAudioSynthesisService.resolveLocalAudioModel(home, install, "piper-en-us-lessac-medium");
        assertTrue(piper.isPresent());
        assertEquals("piper_tts", piper.get().backend());
        assertEquals(22_050, piper.get().sampleRateHz());
        assertNotNull(piper.get().configPath());

        // Blank model ID falls back to the ACTIVE audio_synthesis model
        Optional<LocalAudioSynthesisService.ResolvedLocalAudioModel> fallback =
                LocalAudioSynthesisService.resolveLocalAudioModel(home, install, "");
        assertTrue(fallback.isPresent());
        assertEquals("kokoro-82m-v1.0-int8", fallback.get().modelId());

        // LocalModelManagerService.list() surfaces both audio models with type=audio_synthesis
        String prevStaging = System.getProperty(LocalModelManagerService.STAGING_URL_PROP);
        System.setProperty(LocalModelManagerService.STAGING_URL_PROP, "http://127.0.0.1:1");
        try {
            ObjectNode list = LocalModelManagerService.list(home, install);
            boolean foundKokoro = false;
            boolean foundPiper = false;
            for (JsonNode m : list.path("models")) {
                if ("kokoro-82m-v1.0-int8".equals(m.path("id").asText())
                        && "audio_synthesis".equals(m.path("type").asText())) {
                    foundKokoro = true;
                }
                if ("piper-en-us-lessac-medium".equals(m.path("id").asText())
                        && "audio_synthesis".equals(m.path("type").asText())) {
                    foundPiper = true;
                }
            }
            assertTrue(foundKokoro, "Expected kokoro audio model in local-models list: " + list.toPrettyString());
            assertTrue(foundPiper, "Expected piper audio model in local-models list: " + list.toPrettyString());
        } finally {
            if (prevStaging == null) System.clearProperty(LocalModelManagerService.STAGING_URL_PROP);
            else System.setProperty(LocalModelManagerService.STAGING_URL_PROP, prevStaging);
        }
    }

    @Test
    void streamsPcmFromStagingEndpoint() throws Exception {
        byte[] pcm = new byte[]{10, 20, 30, 40, 50, 60};
        HttpServer stubStaging = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubStaging.createContext("/v1/audio/speech", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "audio/pcm; rate=22050; channels=1; format=s16le");
            exchange.getResponseHeaders().set("X-Audio-Sample-Rate", "22050");
            exchange.getResponseHeaders().set("X-Audio-Channels", "1");
            exchange.getResponseHeaders().set("X-Audio-Format", "pcm_s16le");
            exchange.getResponseHeaders().set("X-Model-Id", "piper-en-us-lessac-medium");
            exchange.sendResponseHeaders(200, pcm.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(pcm);
            }
        });
        stubStaging.start();
        try {
            String baseUrl = "http://127.0.0.1:" + stubStaging.getAddress().getPort();
            List<LocalAudioSynthesisService.AudioChunkFrame> chunks = new ArrayList<>();
            LocalAudioSynthesisService.AudioRequest req = new LocalAudioSynthesisService.AudioRequest(
                    "Hello staging", "piper-en-us-lessac-medium", "", "en-us", 1.0, null, null,
                    "staging", null, baseUrl);
            LocalAudioSynthesisService.SynthesizedAudio out =
                    LocalAudioSynthesisService.synthesizeViaStaging(baseUrl, req, Duration.ofSeconds(10), chunks::add);
            assertArrayEquals(pcm, out.pcmBytes());
            assertEquals(22_050, out.sampleRateHz());
            assertEquals("piper-en-us-lessac-medium", out.modelId());
            assertEquals("staging", out.via());
            assertFalse(chunks.isEmpty());
        } finally {
            stubStaging.stop(0);
        }
    }

    @Test
    void discoversZonos3AndPiperFromAudioSynthesisSubdir(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("home");
        Path install = tempDir.resolve("install");
        Path synthRoot = home.resolve("models").resolve("audio-synthesis");

        Path zonosDir = synthRoot.resolve("Zyphra_ZONOS3-Small").resolve("zonos3");
        Files.createDirectories(zonosDir);
        Files.write(zonosDir.resolve("lm_dense.safetensors"), new byte[]{1, 2});
        Files.write(zonosDir.resolve("codec_decoder.safetensors"), new byte[]{3, 4});

        Path piperDir = synthRoot.resolve("piper-en-us-lessac-medium");
        Files.createDirectories(piperDir);
        Files.write(piperDir.resolve("en_US-lessac-medium.onnx"), new byte[]{5, 6});
        Files.writeString(piperDir.resolve("en_US-lessac-medium.onnx.json"), "{}");

        List<LocalAudioSynthesisService.ResolvedLocalAudioModel> list =
                LocalAudioSynthesisService.listLocalAudioModels(home, install);
        assertEquals(2, list.size());

        Optional<LocalAudioSynthesisService.ResolvedLocalAudioModel> zonos =
                LocalAudioSynthesisService.resolveLocalAudioModel(home, install, "Zyphra/ZONOS3-Small");
        assertTrue(zonos.isPresent());
        assertEquals("zonos3_tts", zonos.get().backend());
        assertEquals(44_100, zonos.get().sampleRateHz());
        assertEquals(zonosDir.toAbsolutePath().normalize(), zonos.get().modelPath());

        Optional<LocalAudioSynthesisService.ResolvedLocalAudioModel> piper =
                LocalAudioSynthesisService.resolveLocalAudioModel(home, install, "piper-en-us-lessac-medium");
        assertTrue(piper.isPresent());
        assertEquals("piper_tts", piper.get().backend());
        assertEquals(22_050, piper.get().sampleRateHz());
    }
}
