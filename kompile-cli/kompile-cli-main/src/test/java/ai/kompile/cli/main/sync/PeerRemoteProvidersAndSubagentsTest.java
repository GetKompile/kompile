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

import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ChatProvider;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelRouteCatalog;
import ai.kompile.cli.main.chat.config.SubagentChatConfig;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.mcp.stdio.DirectSubagentRunnerStdio;
import ai.kompile.cli.mcp.stdio.ResolveModelTool;
import ai.kompile.cli.mcp.stdio.StdioMultiTaskTool;
import ai.kompile.cli.mcp.stdio.StdioTaskTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("java.lang.System.properties")
class PeerRemoteProvidersAndSubagentsTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    @Test
    void parsesLocalRemoteProviderAndSubagentSpecsWithoutHfCollision() {
        // HuggingFace repo ids remain LOCAL
        PeerModelClient.PeerModelSpec hf = PeerModelClient.parseSpec(null, "gpu-box/Qwen/Qwen2.5-0.5B-Instruct-GGUF");
        assertNotNull(hf);
        assertEquals(PeerModelClient.Kind.LOCAL, hf.kind());
        assertEquals("gpu-box", hf.peerName());
        assertEquals("Qwen/Qwen2.5-0.5B-Instruct-GGUF", hf.modelId());

        // Qualified remote subscription provider model
        PeerModelClient.PeerModelSpec remote = PeerModelClient.parseSpec(null, "macbook/anthropic:oauth/claude-sonnet-4-6");
        assertNotNull(remote);
        assertEquals(PeerModelClient.Kind.PROVIDER, remote.kind());
        assertEquals("macbook", remote.peerName());
        assertEquals("anthropic", remote.remoteProvider());
        assertEquals("oauth", remote.remoteAuthMethod());
        assertEquals("claude-sonnet-4-6", remote.modelId());
        assertEquals("macbook/anthropic:oauth/claude-sonnet-4-6", remote.qualifiedId());

        // Peer-scoped vendor id ("peer:<peer>/<provider>[:<auth>]")
        PeerModelClient.PeerModelSpec scoped = PeerModelClient.parseProviderSpec(
                "peer:macbook/openai:oauth", null, "gpt-5.4", null);
        assertNotNull(scoped);
        assertEquals(PeerModelClient.Kind.PROVIDER, scoped.kind());
        assertEquals("macbook", scoped.peerName());
        assertEquals("openai", scoped.remoteProvider());
        assertEquals("oauth", scoped.remoteAuthMethod());
        assertEquals("gpt-5.4", scoped.modelId());

        // Peer subagent target (both kompile-peer and peer:<peer>/subagent forms)
        PeerModelClient.PeerModelSpec sub1 = PeerModelClient.parseSpec(null, "macbook/subagent/claude");
        assertNotNull(sub1);
        assertEquals(PeerModelClient.Kind.SUBAGENT, sub1.kind());
        assertEquals("macbook", sub1.peerName());
        assertEquals("claude", sub1.subagentAgent());

        PeerModelClient.PeerModelSpec sub2 = PeerModelClient.parseProviderSpec(
                "peer:macbook/subagent", null, "kompile", null);
        assertNotNull(sub2);
        assertEquals(PeerModelClient.Kind.SUBAGENT, sub2.kind());
        assertEquals("macbook", sub2.peerName());
        assertEquals("kompile", sub2.subagentAgent());

        // ChatProviderRegistry dynamically resolves peer-scoped providers and SubagentChatConfig preserves them
        ChatProvider p = ChatProviderRegistry.find("peer:macbook/anthropic:oauth");
        assertNotNull(p);
        assertEquals("peer:macbook/anthropic:oauth", p.id());
        assertTrue(p.displayName().contains("macbook"));

        ChatConfig cfg = SubagentChatConfig.configure(
                new ChatConfig("openai", null, "gpt-5.4", null),
                "peer:macbook/anthropic:oauth", "claude-sonnet-4-6", null, null);
        assertTrue(cfg.isKompilePeerServing());
        assertEquals("peer:macbook/anthropic:oauth", cfg.getProvider());
        assertEquals("claude-sonnet-4-6", cfg.getModel());
        assertTrue(cfg.isValid());
    }

    @Test
    void gatesRemoteProvidersByAllowProvidersAndExposedProvidersAllowlist() throws Exception {
        Path serverHome = Files.createDirectories(temp.resolve("srv-gate"));
        Path clientHome = Files.createDirectories(temp.resolve("cli-gate"));
        Path project = Files.createDirectories(temp.resolve("proj-gate"));

        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager coord = new CoordinationStateManager(project, "srv-gate", SyncProtocol.mapper());

        PeerModelHandler.RemoteProviderChatExecutor stubRemote =
                (remoteProvider, remoteAuth, remoteModel, payload, streaming, delta, thinking) ->
                        new PeerModelHandler.ChatResult(200, "{\"content\":\"ok\",\"finishReason\":\"stop\"}",
                                "stub-remote:" + remoteProvider, false);

        // 1. allowModels=true, allowProviders=false -> remote provider chat must be refused
        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        true, false, List.of(), true, true, true, false, List.of("skills"),
                        new ReentrantLock(), null, null, null, null, stubRemote, null, project))) {
            registerPeer(clientHome, "models-only", "127.0.0.1", server.port(), fingerprint, token);
            ObjectNode req = MAPPER.createObjectNode();
            req.putObject("request").putArray("messages").addObject().put("role", "user").put("content", "hi");
            IOException ex = assertThrows(IOException.class, () ->
                    PeerModelClient.chatStreaming(clientHome, "models-only", "claude-sonnet-4-6",
                            "anthropic", "oauth", req, java.time.Duration.ofSeconds(10), null, null));
            assertTrue(ex.getMessage().contains("--allow-providers"), ex.getMessage());
        }

        // 2. allowProviders=true with exposedProviders=["anthropic"] -> allows anthropic, blocks openai
        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        false, true, List.of("anthropic"), true, true, true, false, List.of("skills"),
                        new ReentrantLock(), null, null, null, null, stubRemote, null, project))) {
            registerPeer(clientHome, "anth-only", "127.0.0.1", server.port(), fingerprint, token);
            ObjectNode req = MAPPER.createObjectNode();
            req.putObject("request").putArray("messages").addObject().put("role", "user").put("content", "hi");

            PeerModelClient.ChatProxyResponse allowed = PeerModelClient.chatStreaming(
                    clientHome, "anth-only", "claude-sonnet-4-6",
                    "anthropic", "oauth", req, java.time.Duration.ofSeconds(10), null, null);
            assertEquals(200, allowed.statusCode());
            assertTrue(allowed.via().contains("anthropic"), allowed.via());

            IOException denied = assertThrows(IOException.class, () ->
                    PeerModelClient.chatStreaming(clientHome, "anth-only", "gpt-5.4",
                            "openai", "oauth", req, java.time.Duration.ofSeconds(10), null, null));
            assertTrue(denied.getMessage().contains("exposed-providers"), denied.getMessage());
        }
    }

    @Test
    void endToEndPeerRemoteProviderDiscoveryStreamingChatResolveModelAndSubagentTranscriptCopy() throws Exception {
        Path serverHome = Files.createDirectories(temp.resolve("srv-e2e"));
        Path clientUser = Files.createDirectories(temp.resolve("cli-e2e-user"));
        Path clientHome = Files.createDirectories(clientUser.resolve(".kompile"));
        Path project = Files.createDirectories(temp.resolve("proj-e2e"));

        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager coord = new CoordinationStateManager(project, "macbook", SyncProtocol.mapper());

        // Stub discovered catalog on peer: Anthropic OAuth subscription + kompile/claude subagents
        PeerModelHandler.ProviderCatalogSupplier stubCatalog = (home, workDir, exposed) -> {
            ArrayNode models = MAPPER.createArrayNode();
            ObjectNode m = models.addObject();
            m.put("id", "anthropic:oauth/claude-sonnet-4-6");
            m.put("modelId", "claude-sonnet-4-6");
            m.put("kind", "provider");
            m.put("remoteProvider", "anthropic");
            m.put("vendor", "anthropic");
            m.put("authMethod", "oauth");
            m.put("transport", "claude-code");
            m.put("contextWindow", 200_000);
            m.put("local", false);
            m.put("serving", true);

            ArrayNode providers = MAPPER.createArrayNode();
            ObjectNode p = providers.addObject();
            p.put("provider", "anthropic");
            p.put("vendor", "anthropic");
            p.put("label", "Anthropic");
            p.put("authMethod", "oauth");
            p.put("routePrefix", "anthropic:oauth");
            p.put("modelCount", 1);

            ArrayNode subagents = MAPPER.createArrayNode();
            ObjectNode s = subagents.addObject();
            s.put("id", "subagent/kompile");
            s.put("modelId", "kompile");
            s.put("agent", "kompile");
            s.put("kind", "subagent");
            s.put("remoteProvider", "subagent");
            s.put("vendor", "subagent");
            s.put("authMethod", "native");
            s.put("local", false);
            s.put("serving", true);

            return new PeerRemoteProviderSupport.DiscoveredCatalog(models, providers, subagents);
        };

        AtomicReference<String> seenRemoteProvider = new AtomicReference<>();
        AtomicReference<String> seenRemoteAuth = new AtomicReference<>();
        AtomicReference<String> seenRemoteModel = new AtomicReference<>();
        PeerModelHandler.RemoteProviderChatExecutor stubRemoteChat =
                (remoteProvider, remoteAuth, remoteModel, payload, streaming, deltaConsumer, thinkingConsumer) -> {
                    seenRemoteProvider.set(remoteProvider);
                    seenRemoteAuth.set(remoteAuth);
                    seenRemoteModel.set(remoteModel);
                    if (streaming) {
                        if (thinkingConsumer != null) thinkingConsumer.accept("Reasoning on macbook. ");
                        if (deltaConsumer != null) {
                            deltaConsumer.accept("Hello ");
                            deltaConsumer.accept("from macbook Anthropic!");
                        }
                    }
                    String body = """
                            {
                              "content": "Hello from macbook Anthropic!",
                              "reasoningContent": "Reasoning on macbook. ",
                              "finishReason": "stop",
                              "promptTokens": 42,
                              "completionTokens": 11,
                              "cacheReadTokens": 100,
                              "vendorCostUsd": 0.0025
                            }
                            """;
                    return new PeerModelHandler.ChatResult(200, body, "peer-provider:anthropic:oauth", streaming);
                };

        AtomicReference<String> seenSubagentPrompt = new AtomicReference<>();
        AtomicReference<String> seenSubagentAgent = new AtomicReference<>();
        AtomicReference<String> seenSubagentProjectDir = new AtomicReference<>();
        PeerModelHandler.SubagentExecutor stubSubagent = (req, deltaConsumer, statusConsumer) -> {
            seenSubagentPrompt.set(req.path("prompt").asText(""));
            seenSubagentAgent.set(req.path("agent").asText(""));
            seenSubagentProjectDir.set(req.path("projectDir").asText(""));
            if (statusConsumer != null) statusConsumer.accept("Running remote task");
            if (deltaConsumer != null) {
                deltaConsumer.accept("Step 1 done. ");
                deltaConsumer.accept("Final peer subagent output.");
            }
            ArrayNode turns = MAPPER.createArrayNode();
            turns.addObject().put("role", "user").put("content", req.path("prompt").asText(""));
            turns.addObject().put("role", "assistant").put("content", "Step 1 done. Final peer subagent output.");
            return new PeerRemoteProviderSupport.SubagentRunResult(
                    "Step 1 done. Final peer subagent output.",
                    "remote-sess-42",
                    req.path("agent").asText("kompile"),
                    req.path("provider").asText("anthropic"),
                    req.path("model").asText("claude-sonnet-4-6"),
                    turns,
                    "",
                    true,
                    "peer-subagent:kompile");
        };

        String prevUserHome = System.getProperty("user.home");
        System.setProperty("user.home", clientUser.toString());
        PeerModelClient.clearDiscoveryCache();

        try (PeerServer server = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), coord, false, false, false,
                        false, true, List.of(), true, true, true, false, List.of("skills"),
                        new ReentrantLock(), null, null, null,
                        stubCatalog, stubRemoteChat, stubSubagent, project))) {

            registerPeer(clientHome, "macbook", "127.0.0.1", server.port(), fingerprint, token);

            // 1. Discover remote provider + subagent via PeerModelClient & ModelRouteCatalog / ResolveModelTool
            ObjectNode discovered = PeerModelClient.discoverAllPeerModels(clientHome);
            assertTrue(discovered.path("ok").asBoolean());
            assertEquals(1, discovered.path("providers").size(), discovered.toPrettyString());
            assertEquals("peer:macbook/anthropic:oauth",
                    discovered.path("providers").get(0).path("peerVendorId").asText());
            assertEquals(1, discovered.path("subagents").size());

            ModelRouteCatalog routeCatalog = new ModelRouteCatalog(() -> new ChatConfig("kompile-peer", null, "macbook/anthropic:oauth/claude-sonnet-4-6", null));
            List<ModelRouteCatalog.ProviderRoute> providerRoutes = routeCatalog.providers();
            assertTrue(providerRoutes.stream().anyMatch(r -> "kompile-peer".equals(r.id())));
            assertTrue(providerRoutes.stream().anyMatch(r -> "peer:macbook/anthropic:oauth".equals(r.id())));
            assertTrue(providerRoutes.stream().anyMatch(r -> "peer:macbook/subagent".equals(r.id())));

            ResolveModelTool resolveTool = new ResolveModelTool(MAPPER, project);
            ToolResult resolvedModels = resolveTool.execute(Map.of(
                    "action", "models",
                    "provider", "peer:macbook/anthropic:oauth"));
            assertFalse(resolvedModels.isError(), resolvedModels.getOutput());
            JsonNode resolvedJson = MAPPER.readTree(resolvedModels.getOutput());
            assertEquals(1, resolvedJson.path("models").size(), resolvedModels.getOutput());
            assertEquals("claude-sonnet-4-6", resolvedJson.path("models").get(0).path("id").asText());
            assertEquals("peer:macbook/anthropic:oauth",
                    resolvedJson.path("models").get(0).path("taskArguments").path("provider").asText());

            // 2. Live streaming chat via DirectLlmClient using peer-scoped vendor id
            ChatConfig peerScopedCfg = new ChatConfig("peer:macbook/anthropic:oauth", null, "claude-sonnet-4-6", null);
            DirectLlmClient llm = new DirectLlmClient(peerScopedCfg, MAPPER, project);
            List<String> streamedText = new ArrayList<>();
            List<String> streamedThinking = new ArrayList<>();
            llm.setOutputConsumer(streamedText::add);
            llm.setThinkingConsumer(streamedThinking::add);
            DirectLlmClient.StreamResult sr = llm.streamChat("Say hello", "Be helpful", null, null);
            assertFalse(sr.failed, sr.failureMessage);
            assertEquals("Hello from macbook Anthropic!", sr.text);
            assertEquals("anthropic", seenRemoteProvider.get());
            assertEquals("oauth", seenRemoteAuth.get());
            assertEquals("claude-sonnet-4-6", seenRemoteModel.get());
            assertEquals(42L, sr.inputTokens);
            assertEquals(11L, sr.outputTokens);
            assertEquals(100L, sr.cacheReadTokens);
            assertEquals(0.0025, sr.vendorCostUsd, 1e-6);
            assertEquals("Hello from macbook Anthropic!", String.join("", streamedText));
            assertEquals("Reasoning on macbook. ", String.join("", streamedThinking));

            // 3. Peer-hosted subagent execution via StdioTaskTool (explicit peer=) + live stream + local transcript copy
            StdioTaskTool taskTool = new StdioTaskTool(
                    new ai.kompile.cli.main.chat.agent.AgentRegistry(),
                    new DirectSubagentRunnerStdio(project), MAPPER, null, project);
            ToolResult taskRes = taskTool.execute(Map.of(
                    "description", "Check remote subscription subagent",
                    "prompt", "Analyze architecture from macbook",
                    "peer", "macbook",
                    "project_dir", "/remote/repo/elthoria-harness",
                    "agent", "kompile",
                    "provider", "anthropic",
                    "model", "claude-sonnet-4-6"));
            assertFalse(taskRes.isError(), taskRes.getOutput());
            assertEquals("Step 1 done. Final peer subagent output.", taskRes.getOutput());
            assertEquals("Analyze architecture from macbook", seenSubagentPrompt.get());
            assertEquals("kompile", seenSubagentAgent.get());
            assertEquals("/remote/repo/elthoria-harness", seenSubagentProjectDir.get());
            assertEquals("peer-subagent", taskRes.getMetadata().get("mode"));
            assertEquals("macbook", taskRes.getMetadata().get("peer"));
            assertEquals("remote-sess-42", taskRes.getMetadata().get("remoteSessionId"));
            String localCopiedSessionId = String.valueOf(taskRes.getMetadata().get("sessionId"));
            assertNotNull(localCopiedSessionId);
            assertTrue(Files.isRegularFile(clientHome.resolve("conversations").resolve(localCopiedSessionId + ".txt")),
                    "Remote subagent transcript must be copied to calling peer's conversations dir");
            ChatWorkspaceStore ws = new ChatWorkspaceStore(clientHome.resolve("chat-workspace.json"));
            assertNotNull(ws.findChat(project, localCopiedSessionId),
                    "Copied remote subagent chat must be registered in local ChatWorkspaceStore");

            // 4. Peer-hosted multi_task batch execution
            StdioMultiTaskTool multiTool = new StdioMultiTaskTool(
                    new ai.kompile.cli.main.chat.agent.AgentRegistry(),
                    new DirectSubagentRunnerStdio(project), MAPPER, project, null);
            ToolResult multiRes = multiTool.execute(Map.of(
                    "description", "Parallel peer batch",
                    "peer", "macbook",
                    "project_dir", "/remote/repo/multi",
                    "subtasks", List.of(
                            Map.of("name", "sub-a", "prompt", "Audit A", "agent", "kompile"),
                            Map.of("name", "sub-b", "prompt", "Audit B", "agent", "kompile"))));
            assertFalse(multiRes.isError(), multiRes.getOutput());
            assertTrue(multiRes.getOutput().contains("2/2 subtasks completed successfully"), multiRes.getOutput());
            assertEquals("/remote/repo/multi", seenSubagentProjectDir.get());
        } finally {
            PeerModelClient.clearDiscoveryCache();
            if (prevUserHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", prevUserHome);
        }
    }

    @Test
    void peerAgentsAndSendDiscoverActiveAgentsAcrossWorkspaceProjects(@TempDir Path tmp) throws Exception {
        Path serverHome = Files.createDirectories(tmp.resolve("server-home"));

        // Register workspaceProject in serverHome/chat-workspace.json so KnownProjects discovers it
        ChatWorkspaceStore ws = new ChatWorkspaceStore(serverHome.resolve("chat-workspace.json"));
        ws.createProject(tmp, "elthoria-harness");
        Path workspaceProject = tmp.resolve("elthoria-harness");
        Files.createDirectories(workspaceProject.resolve(".kompile/coordination/agents"));

        // Register a live agent in workspaceProject (NOT in serverHome!)
        CoordinationStateManager projectCoord = CoordinationStateManager.forCli(
                workspaceProject, "elthoria-live-1", MAPPER);
        CoordinationStateManager listenerCoord = CoordinationStateManager.forCli(
                serverHome, "listener-home", MAPPER);
        try {
            projectCoord.registerAgent("coder", "Implement wow bot bridge", "kompile", 0, ProcessHandle.current().pid());

            SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, tmp);
            var handler = PeerService.handler(mounts, List.of("skills"), listenerCoord,
                    false, false, false, false, false, List.of(),
                    true, true, true, false, List.of("skills"),
                    new ReentrantLock(), null, null, null, serverHome);

            // 1. agents op on global listener discovers the agent in workspaceProject with projectDir
            ObjectNode agentsResp = handler.apply(SyncProtocol.request(1, "agents"));
            assertTrue(agentsResp.path("ok").asBoolean(), agentsResp.toPrettyString());
            assertEquals(1, agentsResp.path("agents").size(), agentsResp.toPrettyString());
            assertEquals("elthoria-live-1", agentsResp.path("agents").get(0).path("sessionId").asText());
            assertEquals(workspaceProject.toRealPath().toString(),
                    agentsResp.path("agents").get(0).path("projectDir").asText());

            // 2. send op routes directly into workspaceProject's coordination mailbox
            ObjectNode sendReq = SyncProtocol.request(2, "send")
                    .put("targetSessionId", "elthoria-live-1")
                    .put("senderSessionId", "bazzite-session-9")
                    .put("senderHostname", "bazzite")
                    .put("message", "Please add batch observe endpoint");
            ObjectNode sendResp = handler.apply(sendReq);
            assertTrue(sendResp.path("ok").asBoolean(), sendResp.toPrettyString());
            assertEquals("elthoria-live-1", sendResp.path("targetSessionId").asText());
            assertEquals(workspaceProject.toRealPath().toString(), sendResp.path("projectDir").asText());

            var inbox = projectCoord.readMessages("elthoria-live-1", 10);
            assertTrue(inbox.stream().anyMatch(m -> m.getMessage().contains("Please add batch observe endpoint")),
                    "Expected delivered message in workspaceProject coordination mailbox");
        } finally {
            projectCoord.closeLocalResources();
            listenerCoord.closeLocalResources();
        }
    }

    @Test
    void executePeerSubagentRejectsMissingProjectDir(@TempDir Path tmp) {
        ObjectNode req = MAPPER.createObjectNode()
                .put("agent", "kompile")
                .put("prompt", "Check repo")
                .put("projectDir", tmp.resolve("does-not-exist").toString());
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                PeerRemoteProviderSupport.executePeerSubagent(
                        tmp, tmp, req, true, true, java.util.Set.of(), null, null));
        assertTrue(ex.getMessage().contains("does not exist on peer"), ex.getMessage());
    }

    private static void registerPeer(Path clientHome, String name, String host, int port,
                                     String fingerprint, String token) throws IOException {
        Path tokensDir = Files.createDirectories(clientHome.resolve("peer/tokens"));
        Path tokenFile = tokensDir.resolve(name + ".token");
        Files.writeString(tokenFile, token + "\n", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(tokenFile, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) { }

        SyncPeerStore store = new SyncPeerStore(clientHome);
        ObjectNode rec = SyncProtocol.mapper().createObjectNode()
                .put("name", name)
                .put("transport", "tls")
                .put("address", "tls://" + host + ":" + port)
                .put("fingerprint", fingerprint)
                .put("tokenFile", tokenFile.toAbsolutePath().normalize().toString());
        store.savePeer(name, rec);
    }
}
