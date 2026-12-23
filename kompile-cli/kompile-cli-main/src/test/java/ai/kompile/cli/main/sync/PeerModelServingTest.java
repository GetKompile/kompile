/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.models.LocalModelManagerService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("java.lang.System.properties")
class PeerModelServingTest {

    @TempDir
    Path temp;

    @Test
    void parsesQualifiedAndBaseUrlPeerModelSpecs() {
        PeerModelClient.PeerModelSpec hfSpec =
                PeerModelClient.parseSpec(null, "gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF");
        assertNotNull(hfSpec);
        assertEquals("gpu-box", hfSpec.peerName());
        assertEquals("Qwen/Qwen2.5-0.5B-Instruct-GGUF", hfSpec.modelId());

        PeerModelClient.PeerModelSpec uriSpec =
                PeerModelClient.parseSpec("peer://gpu-box", "qwen2.5-0.5b");
        assertNotNull(uriSpec);
        assertEquals("gpu-box", uriSpec.peerName());
        assertEquals("qwen2.5-0.5b", uriSpec.modelId());

        PeerModelClient.PeerModelSpec dedupSpec =
                PeerModelClient.parseSpec("peer://gpu-box", "gpu-box/qwen2.5-0.5b");
        assertNotNull(dedupSpec);
        assertEquals("gpu-box", dedupSpec.peerName());
        assertEquals("qwen2.5-0.5b", dedupSpec.modelId());
    }

    @Test
    void rejectsPeerModelOpsWhenAllowModelsIsFalse() throws Exception {
        Path serverHome = Files.createDirectories(temp.resolve("srv-disabled"));
        Path clientHome = Files.createDirectories(temp.resolve("cli-disabled"));
        Path project = Files.createDirectories(temp.resolve("proj-disabled"));

        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager coord = new CoordinationStateManager(project, "srv", SyncProtocol.mapper());

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        false, true, List.of("skills"), new ReentrantLock(), null, null))) {
            registerPeer(clientHome, "gpu-disabled", "127.0.0.1", server.port(), fingerprint, token);

            IOException ex = assertThrows(IOException.class, () ->
                    PeerModelClient.listPeerModels(clientHome, "gpu-disabled"));
            assertTrue(ex.getMessage().contains("--allow-models"), ex.getMessage());
        }
    }

    @Test
    void endToEndPeerModelDiscoveryAndDirectLlmClientChatOverMtls() throws Exception {
        Path serverHome = Files.createDirectories(temp.resolve("srv-home"));
        Path clientUser = Files.createDirectories(temp.resolve("cli-user"));
        Path clientHome = Files.createDirectories(clientUser.resolve(".kompile"));
        Path project = Files.createDirectories(temp.resolve("proj"));
        Path cacheDir = Files.createDirectories(temp.resolve("hf-cache"));

        // Seed one cached GGUF model on the server side
        Path cachedModelDir = Files.createDirectories(cacheDir.resolve("Qwen_Qwen2.5-0.5B-Instruct-GGUF"));
        Files.writeString(cachedModelDir.resolve("qwen2.5-0.5b-q4_k_m.gguf"), "GGUF-DATA", StandardCharsets.UTF_8);

        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager coord = new CoordinationStateManager(project, "gpu-box", SyncProtocol.mapper());

        AtomicReference<String> seenModel = new AtomicReference<>();
        AtomicReference<ObjectNode> seenPayload = new AtomicReference<>();
        PeerModelHandler.ChatExecutor stubExecutor = (modelId, requestPayload) -> {
            seenModel.set(modelId);
            seenPayload.set(requestPayload);
            String json = """
                    {
                      "content": "Hello from gpu-box local model!",
                      "finishReason": "stop",
                      "promptTokens": 24,
                      "completionTokens": 9
                    }
                    """;
            return new PeerModelHandler.ChatResult(200, json, "stub-local-serving");
        };

        String prevCache = System.getProperty(LocalModelManagerService.CACHE_DIR_PROP);
        String prevStaging = System.getProperty(LocalModelManagerService.STAGING_URL_PROP);
        String prevUserHome = System.getProperty("user.home");
        System.setProperty(LocalModelManagerService.CACHE_DIR_PROP, cacheDir.toString());
        System.setProperty(LocalModelManagerService.STAGING_URL_PROP, "http://127.0.0.1:1");
        System.setProperty("user.home", clientUser.toString());

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        true, true, List.of("skills"), new ReentrantLock(), null, stubExecutor))) {

            registerPeer(clientHome, "gpu-box", "127.0.0.1", server.port(), fingerprint, token);

            // 1. Discover models via PeerModelClient and ModelDiscovery
            ObjectNode discovered = PeerModelClient.discoverAllPeerModels(clientHome);
            assertTrue(discovered.path("ok").asBoolean());
            assertTrue(discovered.path("count").asInt() >= 1, discovered.toPrettyString());
            boolean foundQualified = false;
            for (JsonNode m : discovered.path("models")) {
                if ("gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF".equals(m.path("qualifiedId").asText())) {
                    foundQualified = true;
                }
            }
            assertTrue(foundQualified, discovered.toPrettyString());

            ChatConfig peerCfg = new ChatConfig("kompile-peer", null,
                    "gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF", null);
            assertTrue(peerCfg.isKompilePeerServing());
            assertTrue(peerCfg.isValid());

            ModelDiscovery.Result mdRes = ChatProviderRegistry.find("kompile-peer")
                    .modelDiscoveryStrategy()
                    .discover(new ModelDiscovery.Context("kompile-peer", null, null, null, null, null));
            assertTrue(mdRes.isUsable(), mdRes.message());
            assertTrue(mdRes.models().stream().anyMatch(m -> "gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF".equals(m.id())));

            // 2. Run a full chat turn via DirectLlmClient over mTLS PeerServer
            DirectLlmClient client = new DirectLlmClient(peerCfg, SyncProtocol.mapper());
            assertEquals(DirectLlmClient.WireProtocol.KOMPILE_PEER, client.resolveRoute(null).protocol());
            DirectLlmClient.StreamResult turn = client.streamChat(
                    "Say hi from the GPU peer", "You are helpful.", null, List.of());
            assertFalse(turn.failed, "Unexpected failure: " + turn.failureMessage + " / " + turn.text);
            assertEquals("Hello from gpu-box local model!", turn.text);
            assertEquals("Qwen/Qwen2.5-0.5B-Instruct-GGUF", seenModel.get());
            assertNotNull(seenPayload.get());

            // 3. New Chat (WebChatSetup) exposes kompile-peer as a first-class runtime and creates a valid session
            Path chatWorkDir = Files.createDirectories(temp.resolve("chat-work"));
            ObjectNode catalogReq = SyncProtocol.mapper().createObjectNode()
                    .put("action", "catalog");
            catalogReq.putObject("selection")
                    .put("mode", "standard")
                    .put("runtime", "kompile-peer");
            ObjectNode catalogResp = ai.kompile.cli.main.chat.config.WebChatSetup.handle(chatWorkDir, catalogReq);
            assertTrue(catalogResp.path("available").asBoolean(), catalogResp.toPrettyString());
            assertTrue(catalogResp.path("webSupported").asBoolean(), catalogResp.toPrettyString());
            assertEquals("kompile-peer", catalogResp.path("defaults").path("runtime").asText());
            assertEquals("kompile-peer", catalogResp.path("defaults").path("vendor").asText());
            boolean catalogHasModel = false;
            for (JsonNode m : catalogResp.path("models")) {
                if ("gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF".equals(m.path("id").asText())) {
                    catalogHasModel = true;
                }
            }
            assertTrue(catalogHasModel, "New Chat catalog must list peer model: " + catalogResp.toPrettyString());

            String newChatSessionId = "peer-new-chat-" + java.util.UUID.randomUUID();
            ObjectNode createReq = SyncProtocol.mapper().createObjectNode()
                    .put("action", "create")
                    .put("sessionId", newChatSessionId);
            createReq.putObject("selection")
                    .put("mode", "standard")
                    .put("runtime", "kompile-peer")
                    .put("vendor", "kompile-peer")
                    .put("model", "gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF");
            ObjectNode createResp = ai.kompile.cli.main.chat.config.WebChatSetup.handle(chatWorkDir, createReq);
            assertTrue(createResp.path("ok").asBoolean(), createResp.toPrettyString());
            ChatConfig boundNewChat = ChatConfig.loadSession(newChatSessionId);
            assertNotNull(boundNewChat);
            assertTrue(boundNewChat.isKompilePeerServing());
            assertEquals("gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF", boundNewChat.getModel());

            // 4. Continuing an existing non-peer chat exposes kompile-peer in vendors and allows /model switch
            ChatConfig existingOpenAiChat = new ChatConfig("openai", "sk-test-key", "gpt-5.6", null);
            existingOpenAiChat.setAuthenticationMethod("api-key");
            List<ai.kompile.cli.main.chat.exec.WebModelCatalog.VendorEntry> vendors =
                    ai.kompile.cli.main.chat.exec.WebModelCatalog.vendors(existingOpenAiChat);
            assertTrue(vendors.stream().anyMatch(v -> "kompile-peer".equals(v.vendor())),
                    "Continuing chat vendor list must include kompile-peer when TLS peers are paired: " + vendors);

            String continuedSessionId = "peer-continue-chat-" + java.util.UUID.randomUUID();
            existingOpenAiChat.bindSession(continuedSessionId);
            var sessionStore = new ai.kompile.cli.main.chat.exec.ChatSessionStateStore();
            ai.kompile.cli.main.chat.exec.WebCommandResolver.Resolution browsePeer =
                    ai.kompile.cli.main.chat.exec.WebCommandResolver.resolve(
                            new ai.kompile.cli.main.chat.exec.WebChatInput(
                                    ai.kompile.cli.main.chat.exec.WebChatInput.VERSION,
                                    "/model kompile-peer", null, continuedSessionId),
                            chatWorkDir, sessionStore);
            assertNotEquals(ai.kompile.cli.main.chat.exec.WebCommandResolver.Status.INVALID,
                    browsePeer.status(), browsePeer.text());
            boolean menuHasPeerModel = false;
            for (JsonNode m : browsePeer.data().path("models")) {
                if ("gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF".equals(m.path("id").asText())) {
                    menuHasPeerModel = true;
                }
            }
            assertTrue(menuHasPeerModel, "Expected peer model in /model kompile-peer menu: " + browsePeer.data());

            ai.kompile.cli.main.chat.exec.WebCommandResolver.Resolution switched =
                    ai.kompile.cli.main.chat.exec.WebCommandResolver.resolve(
                            new ai.kompile.cli.main.chat.exec.WebChatInput(
                                    ai.kompile.cli.main.chat.exec.WebChatInput.VERSION,
                                    "/model kompile-peer:gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF", null, continuedSessionId),
                            chatWorkDir, sessionStore);
            assertNotEquals(ai.kompile.cli.main.chat.exec.WebCommandResolver.Status.INVALID,
                    switched.status(), switched.text());
            ChatConfig effectiveAfterSwitch = ai.kompile.cli.main.chat.exec.WebCommandResolver
                    .effectiveSessionConfig(continuedSessionId, chatWorkDir);
            assertNotNull(effectiveAfterSwitch);
            assertTrue(effectiveAfterSwitch.isKompilePeerServing(), effectiveAfterSwitch.toString());
            assertEquals("gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF", effectiveAfterSwitch.getModel());
            assertTrue(effectiveAfterSwitch.isValid(), "Switched peer route must be valid without API key");
        } finally {
            restoreProp(LocalModelManagerService.CACHE_DIR_PROP, prevCache);
            restoreProp(LocalModelManagerService.STAGING_URL_PROP, prevStaging);
            restoreProp("user.home", prevUserHome);
        }
    }

    @Test
    void endToEndPeerAudioSynthesisOverMtlsAndAllowModelsEnforcement() throws Exception {
        Path serverHome = Files.createDirectories(temp.resolve("srv-audio"));
        Path clientHome = Files.createDirectories(temp.resolve("cli-audio"));
        Path project = Files.createDirectories(temp.resolve("proj-audio"));

        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager coord = new CoordinationStateManager(project, "voice-peer", SyncProtocol.mapper());

        byte[] expectedPcm = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        AtomicReference<String> seenAudioModel = new AtomicReference<>();
        AtomicReference<String> seenAudioText = new AtomicReference<>();
        PeerModelHandler.AudioExecutor stubAudio = (modelId, payload) -> {
            seenAudioModel.set(modelId);
            seenAudioText.set(payload.path("input").asText(""));
            int sr = modelId.contains("piper") ? 22_050 : 24_000;
            return new PeerModelHandler.AudioResult(
                    200, expectedPcm, sr, 1, "pcm_s16le", modelId, "local-runtime", null);
        };

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        true, true, false, false, List.of("skills"), new ReentrantLock(),
                        null, null, stubAudio, project))) {
            registerPeer(clientHome, "voice-peer", "127.0.0.1", server.port(), fingerprint, token);

            // Execute Piper via peer over mTLS (using LocalAudioSynthesisService mode=peer)
            ai.kompile.cli.main.models.LocalAudioSynthesisService.AudioRequest piperReq =
                    new ai.kompile.cli.main.models.LocalAudioSynthesisService.AudioRequest(
                            "Hello from peer Piper", "piper-en-us-lessac-medium", "", "en-us", 1.0, null, null,
                            "peer", "voice-peer", null);
            ai.kompile.cli.main.models.LocalAudioSynthesisService.SynthesizedAudio res =
                    ai.kompile.cli.main.models.LocalAudioSynthesisService.synthesizeStreaming(
                            clientHome, temp, piperReq, java.time.Duration.ofSeconds(15), null);
            assertArrayEquals(expectedPcm, res.pcmBytes());
            assertEquals(22_050, res.sampleRateHz());
            assertEquals("piper-en-us-lessac-medium", res.modelId());
            assertTrue(res.via().startsWith("peer:voice-peer"), res.via());
            assertEquals("piper-en-us-lessac-medium", seenAudioModel.get());
            assertEquals("Hello from peer Piper", seenAudioText.get());

            // Auto mode also routes <peer>/<model> to the peer automatically
            ai.kompile.cli.main.models.LocalAudioSynthesisService.AudioRequest autoPeerReq =
                    new ai.kompile.cli.main.models.LocalAudioSynthesisService.AudioRequest(
                            "Hello Kokoro peer", "voice-peer/kokoro-82m-v1.0-int8", "af_heart", "en-us", 1.0, null, null,
                            "auto", null, null);
            ai.kompile.cli.main.models.LocalAudioSynthesisService.SynthesizedAudio autoRes =
                    ai.kompile.cli.main.models.LocalAudioSynthesisService.synthesizeStreaming(
                            clientHome, temp, autoPeerReq, java.time.Duration.ofSeconds(15), null);
            assertEquals(24_000, autoRes.sampleRateHz());
            assertEquals("kokoro-82m-v1.0-int8", autoRes.modelId());
            assertEquals("kokoro-82m-v1.0-int8", seenAudioModel.get());
        }

        // Disabled peer rejects model_audio
        try (PeerServer disabledServer = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        false, true, false, false, List.of("skills"), new ReentrantLock(),
                        null, null, stubAudio, project))) {
            registerPeer(clientHome, "voice-disabled", "127.0.0.1", disabledServer.port(), fingerprint, token);
            ObjectNode reqPayload = SyncProtocol.mapper().createObjectNode().put("input", "Hello");
            IOException ex = assertThrows(IOException.class, () ->
                    PeerModelClient.synthesizeAudio(clientHome, "voice-disabled", "kokoro-82m-v1.0-int8",
                            reqPayload, java.time.Duration.ofSeconds(10)));
            assertTrue(ex.getMessage().contains("--allow-models"), ex.getMessage());
        }
    }

    @Test
    void streamsMuseGlimmerThinkingAndAnswerDeltasLiveOverMtlsPeer() throws Exception {
        Path serverHome = Files.createDirectories(temp.resolve("srv-stream"));
        Path clientUser = Files.createDirectories(temp.resolve("cli-stream-user"));
        Path clientHome = Files.createDirectories(clientUser.resolve(".kompile"));
        Path project = Files.createDirectories(temp.resolve("proj-stream"));

        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager coord = new CoordinationStateManager(project, "spark", SyncProtocol.mapper());

        PeerModelHandler.ChatExecutor streamingExecutor = new PeerModelHandler.ChatExecutor() {
            @Override
            public PeerModelHandler.ChatResult execute(String modelId, ObjectNode requestPayload) {
                throw new AssertionError("Expected streaming execution, not blocking execute()");
            }

            @Override
            public PeerModelHandler.ChatResult executeStreaming(
                    String modelId, ObjectNode requestPayload, java.util.function.Consumer<String> deltaConsumer) {
                deltaConsumer.accept("assistant to=self<|message|>");
                deltaConsumer.accept("Live peer thought.");
                deltaConsumer.accept("<|eom|>assistant to=user<|message|>");
                deltaConsumer.accept("Live peer answer.");
                deltaConsumer.accept("<|eot|>");
                String doneJson = """
                        {
                          "rawText": "assistant to=self<|message|>Live peer thought.<|eom|>assistant to=user<|message|>Live peer answer.<|eot|>",
                          "content": "Live peer answer.",
                          "reasoningContent": "Live peer thought.",
                          "toolCalls": [],
                          "parseErrors": [],
                          "finishReason": "completed",
                          "promptTokens": 120,
                          "completionTokens": 14
                        }
                        """;
                return new PeerModelHandler.ChatResult(200, doneJson, "stub-stream", true);
            }
        };

        String prevUserHome = System.getProperty("user.home");
        System.setProperty("user.home", clientUser.toString());
        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        true, true, List.of("skills"), new ReentrantLock(), null, streamingExecutor))) {

            registerPeer(clientHome, "spark", "127.0.0.1", server.port(), fingerprint, token);

            List<String> thinkingChunks = new java.util.concurrent.CopyOnWriteArrayList<>();
            List<String> contentChunks = new java.util.concurrent.CopyOnWriteArrayList<>();
            ChatConfig cfg = new ChatConfig("kompile-peer", null, "spark/meta-models/Muse-Glimmer-1.5-30B", "peer://spark");
            DirectLlmClient client = new DirectLlmClient(cfg, SyncProtocol.mapper());
            client.setThinkingConsumer(thinkingChunks::add);
            client.setOutputConsumer(contentChunks::add);

            DirectLlmClient.StreamResult turn = client.streamChat(
                    "Hi", "You are helpful.", null, List.of());
            assertFalse(turn.failed, "Unexpected failure: " + turn.failureMessage + " / " + turn.text);
            assertEquals("Live peer answer.", turn.text);
            assertEquals("Live peer thought.", String.join("", thinkingChunks));
            assertEquals("Live peer answer.", String.join("", contentChunks));
        } finally {
            restoreProp("user.home", prevUserHome);
        }
    }

    private static void registerPeer(Path clientHome, String name, String host, int port,
                                     String fingerprint, String token) throws IOException {
        Path tok = clientHome.resolve("peer/tokens/" + name + ".token");
        Files.createDirectories(tok.getParent());
        Files.writeString(tok, token + "\n", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(tok, PosixFilePermissions.fromString("rw-------"));
        SyncPeerStore store = new SyncPeerStore(clientHome);
        ObjectNode peer = SyncProtocol.mapper().createObjectNode()
                .put("transport", "tls")
                .put("address", "tls://" + host + ":" + port)
                .put("fingerprint", fingerprint)
                .put("tokenFile", tok.toString());
        store.savePeer(name, peer);
    }

    private static void restoreProp(String key, String prev) {
        if (prev == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, prev);
        }
    }
}
