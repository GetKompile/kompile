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

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HarnessAudioControllerTest {

    @TempDir
    Path tempDir;

    @Test
    void proxiesRealTimePcmStreamFromModelStaging() throws Exception {
        byte[] expectedPcm = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        AtomicReference<String> capturedBody = new AtomicReference<>("");
        HttpServer stubStaging = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubStaging.createContext("/api/staging/models", exchange -> {
            byte[] json = "[{\"modelId\":\"kokoro-82m-v1.0-int8\",\"type\":\"AUDIO_SYNTHESIS\"},{\"modelId\":\"my-custom-piper\",\"type\":\"AUDIO_SYNTHESIS\"}]".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(json);
            }
        });
        stubStaging.createContext("/v1/audio/speech", exchange -> {
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Content-Type", "audio/pcm; rate=24000; channels=1; format=s16le");
            exchange.getResponseHeaders().set("X-Audio-Sample-Rate", "24000");
            exchange.getResponseHeaders().set("X-Audio-Channels", "1");
            exchange.getResponseHeaders().set("X-Audio-Format", "pcm_s16le");
            exchange.getResponseHeaders().set("X-Model-Id", "piper-en-us-lessac-medium");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(expectedPcm, 0, 4);
                os.flush();
                os.write(expectedPcm, 4, 4);
                os.flush();
            }
        });
        stubStaging.start();
        try {
            String baseUrl = "http://127.0.0.1:" + stubStaging.getAddress().getPort();
            HarnessAudioController controller = new HarnessAudioController(
                    baseUrl, "", () -> true, tempDir.resolve("missing-registry.json"));
            MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

            mvc.perform(get("/api/agents/chat/audio/status"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.configured").value(true))
                    .andExpect(jsonPath("$.stagingUrl").value(baseUrl))
                    .andExpect(jsonPath("$.requiresLocalRuntime").value(true))
                    .andExpect(jsonPath("$.localRuntimeInstalled").value(true))
                    .andExpect(jsonPath("$.stagingReachable").value(true))
                    .andExpect(jsonPath("$.ready").value(true))
                    .andExpect(jsonPath("$.installCommand").value("kompile install local-runtime"))
                    .andExpect(jsonPath("$.models[*].id", hasItem("kokoro-82m-v1.0-int8")))
                    .andExpect(jsonPath("$.models[*].id", hasItem("piper-en-us-lessac-medium")))
                    .andExpect(jsonPath("$.models[*].id", hasItem("my-custom-piper")));

            mvc.perform(post("/api/agents/chat/audio/stream")
                            .contentType("application/json")
                            .content("{\"text\":\"   \"}"))
                    .andExpect(status().isBadRequest());

            MvcResult result = mvc.perform(post("/api/agents/chat/audio/stream")
                            .contentType("application/json")
                            .content("{\"text\":\"Hello real time audio\",\"model\":\"piper-en-us-lessac-medium\",\"voice\":\"af_heart\",\"format\":\"pcm\"}"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-Audio-Sample-Rate", "24000"))
                    .andExpect(header().string("X-Audio-Format", "pcm_s16le"))
                    .andExpect(header().string("X-Model-Id", "piper-en-us-lessac-medium"))
                    .andReturn();
            assertArrayEquals(expectedPcm, result.getResponse().getContentAsByteArray());
            assertTrue(capturedBody.get().contains("\"model\":\"piper-en-us-lessac-medium\""));
        } finally {
            stubStaging.stop(0);
        }
    }

    @Test
    void reportsMissingLocalRuntimeClearlyInStatusAndStream() throws Exception {
        Path registry = tempDir.resolve("registry.json");
        Files.writeString(registry, "{\"models\":{\"piper-en-us-amy-low\":{\"type\":\"audio_synthesis\",\"audioSynthesis\":{\"backend\":\"piper_tts\",\"sample_rate_hz\":16000}}}}");
        // Unreachable loopback port
        HarnessAudioController controller = new HarnessAudioController(
                "http://127.0.0.1:1", "", () -> false, registry);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(get("/api/agents/chat/audio/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requiresLocalRuntime").value(true))
                .andExpect(jsonPath("$.localRuntimeInstalled").value(false))
                .andExpect(jsonPath("$.stagingReachable").value(false))
                .andExpect(jsonPath("$.ready").value(false))
                .andExpect(jsonPath("$.setupMessage", containsString("local-runtime")))
                .andExpect(jsonPath("$.models[?(@.id=='piper-en-us-amy-low')].installed", hasItem(true)));

        mvc.perform(post("/api/agents/chat/audio/stream")
                        .contentType("application/json")
                        .content("{\"text\":\"Hello\",\"model\":\"kokoro-82m-v1.0-int8\",\"format\":\"pcm\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(containsString("local-runtime")));
    }

    @Test
    void streamsViaLocalRuntimeAndPairedPeerModesAndAutoFallback() throws Exception {
        Path peersDir = Files.createDirectories(tempDir.resolve("peers"));
        Files.writeString(peersDir.resolve("gpu-box.json"),
                "{\"transport\":\"tls\",\"address\":\"tls://10.0.0.5:7443\",\"remoteAllowModels\":true}");

        byte[] localPcm = new byte[]{9, 8, 7, 6};
        byte[] peerPcm = new byte[]{4, 3, 2, 1};
        AtomicReference<List<String>> capturedArgs = new AtomicReference<>();
        AtomicReference<String> capturedStdin = new AtomicReference<>();

        HarnessAudioController.CliAudioRunner stubRunner = (args, stdin, lineConsumer) -> {
            capturedArgs.set(List.copyOf(args));
            capturedStdin.set(stdin);
            boolean isPeer = args.contains("peer");
            byte[] bytes = isPeer ? peerPcm : localPcm;
            int sr = isPeer ? 22_050 : 24_000;
            String via = isPeer ? "peer:gpu-box" : "local-runtime";
            String model = isPeer ? "piper-en-us-lessac-medium" : "kokoro-82m-v1.0-int8";
            lineConsumer.accept("{\"type\":\"chunk\",\"sampleRateHz\":" + sr
                    + ",\"channels\":1,\"format\":\"pcm_s16le\",\"modelId\":\"" + model
                    + "\",\"via\":\"" + via + "\",\"chunkIndex\":0,\"totalChunks\":1,\"finalChunk\":true"
                    + ",\"audioBase64\":\"" + Base64.getEncoder().encodeToString(bytes) + "\"}");
            lineConsumer.accept("{\"type\":\"done\",\"ok\":true,\"sampleRateHz\":" + sr + "}");
        };

        // Staging unreachable, local-runtime installed, and gpu-box peer configured
        HarnessAudioController controller = new HarnessAudioController(
                "http://127.0.0.1:1", "", () -> true, tempDir.resolve("missing.json"), peersDir, stubRunner);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(get("/api/agents/chat/audio/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.localRuntimeInstalled").value(true))
                .andExpect(jsonPath("$.stagingReachable").value(false))
                .andExpect(jsonPath("$.peerAvailable").value(true))
                .andExpect(jsonPath("$.ready").value(true))
                .andExpect(jsonPath("$.executionModes", hasItem("local")))
                .andExpect(jsonPath("$.executionModes", hasItem("peer")))
                .andExpect(jsonPath("$.peers[0].name").value("gpu-box"));

        // Auto mode falls back to local-runtime when staging is offline
        MvcResult autoLocalRes = mvc.perform(post("/api/agents/chat/audio/stream")
                        .contentType("application/json")
                        .content("{\"text\":\"Hello local\",\"model\":\"kokoro-82m-v1.0-int8\",\"executionMode\":\"auto\",\"format\":\"pcm\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Audio-Via", "local-runtime"))
                .andExpect(header().string("X-Audio-Sample-Rate", "24000"))
                .andExpect(header().string("X-Model-Id", "kokoro-82m-v1.0-int8"))
                .andReturn();
        assertArrayEquals(localPcm, autoLocalRes.getResponse().getContentAsByteArray());
        assertEquals("Hello local", capturedStdin.get());
        assertTrue(capturedArgs.get().contains("local"));

        // Explicit peer mode routes to gpu-box
        MvcResult peerRes = mvc.perform(post("/api/agents/chat/audio/stream")
                        .contentType("application/json")
                        .content("{\"text\":\"Hello peer\",\"model\":\"piper-en-us-lessac-medium\",\"executionMode\":\"peer\",\"peer\":\"gpu-box\",\"format\":\"pcm\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Audio-Via", "peer:gpu-box"))
                .andExpect(header().string("X-Audio-Sample-Rate", "22050"))
                .andExpect(header().string("X-Model-Id", "piper-en-us-lessac-medium"))
                .andReturn();
        assertArrayEquals(peerPcm, peerRes.getResponse().getContentAsByteArray());
        assertTrue(capturedArgs.get().contains("--peer"));
        assertTrue(capturedArgs.get().contains("gpu-box"));

        // Auto mode also detects <knownPeer>/<model> syntax without local-runtime
        HarnessAudioController bareController = new HarnessAudioController(
                "http://127.0.0.1:1", "", () -> false, tempDir.resolve("missing.json"), peersDir, stubRunner);
        MockMvc bareMvc = MockMvcBuilders.standaloneSetup(bareController).build();
        MvcResult qualifiedPeerRes = bareMvc.perform(post("/api/agents/chat/audio/stream")
                        .contentType("application/json")
                        .content("{\"text\":\"Hello qualified peer\",\"model\":\"gpu-box/piper-en-us-lessac-medium\",\"format\":\"pcm\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Audio-Via", "peer:gpu-box"))
                .andReturn();
        assertArrayEquals(peerPcm, qualifiedPeerRes.getResponse().getContentAsByteArray());
    }

    @Test
    void statusDiscoversZonos3AndSttModelsAndTranscribeDelegatesToCli(@TempDir Path tempDir) throws Exception {
        Path modelsRoot = tempDir.resolve("models");
        Path zonosDir = modelsRoot.resolve("audio-synthesis").resolve("Zyphra_ZONOS3-Small").resolve("zonos3");
        Files.createDirectories(zonosDir);
        Files.write(zonosDir.resolve("lm_dense.safetensors"), new byte[]{1, 2});

        Path whisperDir = modelsRoot.resolve("audio-transcription").resolve("whisper-tiny-en");
        Files.createDirectories(whisperDir);
        Files.write(whisperDir.resolve("encoder_model.onnx"), new byte[]{3, 4});

        Path parakeetDir = modelsRoot.resolve("audio-transcription").resolve("parakeet-tdt-0.6b-v2");
        Files.createDirectories(parakeetDir);
        Files.write(parakeetDir.resolve("encoder-model.int8.onnx"), new byte[]{5, 6});

        AtomicReference<List<String>> capturedArgs = new AtomicReference<>();
        HarnessAudioController.CliAudioRunner stubRunner = (args, stdinText, lineConsumer) -> {
            capturedArgs.set(List.copyOf(args));
            lineConsumer.accept("[INFO] ND4J backend init");
            lineConsumer.accept("{\"ok\":true,\"text\":\"Hello from Kompile web\",\"model\":\"parakeet-tdt-0.6b-v2\",\"backend\":\"samediff-audio\",\"segments\":[]}");
        };

        HarnessAudioController controller = new HarnessAudioController(
                "http://127.0.0.1:1", "", () -> true, modelsRoot.resolve("registry.json"), null, stubRunner);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(get("/api/agents/chat/audio/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transcriptionPath").value("/api/agents/chat/audio/transcribe"))
                .andExpect(jsonPath("$.engines", hasItem("zonos3")))
                .andExpect(jsonPath("$.sttEngines", hasItem("parakeet")))
                .andExpect(jsonPath("$.models[?(@.id=='Zyphra_ZONOS3-Small')].installed", hasItem(true)))
                .andExpect(jsonPath("$.transcriptionModels[?(@.id=='whisper-tiny-en')].engine", hasItem("whisper")))
                .andExpect(jsonPath("$.transcriptionModels[?(@.id=='parakeet-tdt-0.6b-v2')].engine", hasItem("parakeet")))
                .andExpect(jsonPath("$.transcriptionModels[?(@.id=='Zyphra_ZONOS3-Small')].engine", hasItem("zonos3")));

        MockMultipartFile wavFile = new MockMultipartFile(
                "file", "sample.wav", "audio/wav", "RIFF0000WAVE".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/agents/chat/audio/transcribe")
                        .file(wavFile)
                        .param("model", "parakeet-tdt-0.6b-v2")
                        .param("executionMode", "local"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.text").value("Hello from Kompile web"))
                .andExpect(jsonPath("$.model").value("parakeet-tdt-0.6b-v2"));
        assertTrue(capturedArgs.get().contains("audio"));
        assertTrue(capturedArgs.get().contains("transcribe"));
        assertTrue(capturedArgs.get().contains("--json"));
        assertTrue(capturedArgs.get().contains("parakeet-tdt-0.6b-v2"));

        String b64 = Base64.getEncoder().encodeToString("RIFF0000WAVE".getBytes(StandardCharsets.UTF_8));
        mvc.perform(post("/api/agents/chat/audio/transcribe")
                        .contentType("application/json")
                        .content("{\"audioBase64\":\"" + b64 + "\",\"filename\":\"test.wav\",\"model\":\"Zyphra_ZONOS3-Small\",\"executionMode\":\"local\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.text").value("Hello from Kompile web"));
        assertTrue(capturedArgs.get().contains("Zyphra_ZONOS3-Small"));
    }
}
