/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.config.VendorUsageService;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.models.HuggingFaceModelLibrary;
import ai.kompile.cli.main.project.HybridPipelineRunner;
import ai.kompile.cli.main.usage.QuotaReading;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ProviderAccountsAndModelLibraryToolTest {
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    @TempDir
    Path tempDir;

    @Test
    void providerAccountsToolListsSwitchesAndRemovesWithoutExposingSecrets() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth.json"));
        store.putApiKey("openai", "primary", "sk-super-secret-primary-111", true);
        store.putApiKey("openai", "secondary", "sk-super-secret-secondary-222", false);
        long expiryMs = Instant.now().plusSeconds(3_600).toEpochMilli();
        ManagedCredential oauthCred = ManagedCredential.oauth(
                "oauth-access-secret-999", "oauth-refresh-secret-888", expiryMs);
        store.put("openai-codex", "sub-main", oauthCred, true);

        ProviderAccountsTool tool = new ProviderAccountsTool(MAPPER, () -> store);
        ToolContext ctx = testContext();

        ToolResult listed = tool.execute(MAPPER.createObjectNode().put("action", "list"), ctx);
        assertFalse(listed.isError(), listed.getOutput());
        assertFalse(listed.getOutput().contains("sk-super-secret"), "raw secrets must never appear in output");
        assertFalse(listed.getOutput().contains("oauth-access-secret"), "raw oauth tokens must never appear in output");
        JsonNode listJson = MAPPER.readTree(listed.getOutput());
        assertEquals(3, listJson.path("count").asInt());

        JsonNode oauthEntry = null;
        for (JsonNode account : listJson.path("accounts")) {
            assertTrue(account.has("providerId"));
            assertTrue(account.has("credentialProviderId"));
            assertTrue(account.has("credentialName"));
            assertTrue(account.has("type"));
            assertTrue(account.has("status"));
            assertTrue(account.has("active"));
            assertTrue(account.has("refreshable"));
            assertTrue(account.has("expiresAt"));
            if ("sub-main".equals(account.path("credentialName").asText())) {
                oauthEntry = account;
            }
        }
        assertNotNull(oauthEntry);
        assertEquals("openai-codex", oauthEntry.path("credentialProviderId").asText());
        assertTrue(oauthEntry.path("expiresAt").isIntegralNumber(), "expiresAt must be numeric epoch ms");
        assertEquals(expiryMs, oauthEntry.path("expiresAt").asLong());

        ToolResult switched = tool.execute(MAPPER.createObjectNode()
                .put("action", "switch")
                .put("provider", "openai")
                .put("credentialName", "secondary"), ctx);
        assertFalse(switched.isError(), switched.getOutput());
        assertEquals("secondary", MAPPER.readTree(switched.getOutput()).path("activeCredentialName").asText());

        ToolResult status = tool.execute(MAPPER.createObjectNode()
                .put("action", "status")
                .put("provider", "openai")
                .put("credentialName", "secondary"), ctx);
        assertFalse(status.isError(), status.getOutput());
        JsonNode statusJson = MAPPER.readTree(status.getOutput());
        assertTrue(statusJson.path("found").asBoolean());
        assertEquals("secondary", statusJson.path("activeCredentialName").asText());

        ToolResult removed = tool.execute(MAPPER.createObjectNode()
                .put("action", "remove")
                .put("provider", "openai")
                .put("credentialName", "primary"), ctx);
        assertFalse(removed.isError(), removed.getOutput());
        assertTrue(MAPPER.readTree(removed.getOutput()).path("removed").asBoolean());
        assertEquals(1, store.list("openai").size());

        ToolResult loggedOut = tool.execute(MAPPER.createObjectNode()
                .put("action", "logout")
                .put("provider", "openai"), ctx);
        assertFalse(loggedOut.isError(), loggedOut.getOutput());
        assertTrue(MAPPER.readTree(loggedOut.getOutput()).path("loggedOut").asBoolean());
        assertEquals(0, store.list("openai").size());
    }

    @Test
    void providerAccountsToolSupportsCapabilitiesOAuthSessionLifecycleModelsAndUsage() throws Exception {
        CredentialStore store = new CredentialStore(tempDir.resolve("auth-oauth.json"));
        Instant observedAt = Instant.parse("2026-12-08T10:00:00Z");
        Instant reset5h = Instant.parse("2026-12-08T15:00:00Z");
        Instant reset7d = Instant.parse("2026-12-15T00:00:00Z");
        QuotaReading reading = new QuotaReading(
                observedAt, "openai", "openai-codex", "reader@example.com", "plus",
                List.of(
                        new QuotaReading.Window("5h", 42.5, reset5h),
                        new QuotaReading.Window("7d", 18.0, reset7d)));

        long futureExpiry = Instant.now().plusSeconds(7_200).toEpochMilli();
        ProviderAccountsTool tool = new ProviderAccountsTool(
                MAPPER,
                () -> store,
                OAuthProviderRegistry::new,
                cfg -> new VendorUsageService.Report(VendorUsageService.Status.AVAILABLE, "ok", reading),
                (dir, provider) -> Map.of("provider", provider, "models", List.of("gpt-5.4", "gpt-5-codex")),
                (s, reg, credProvider, credName, activate, options, interaction) -> {
                    interaction.authorizationUrl(URI.create("https://auth.example.test/authorize?state=abc"),
                            "Open browser and paste code");
                    String code = interaction.prompt("Paste authorization code");
                    if (!"code-ok".equals(code)) {
                        throw new IllegalStateException("Unexpected code: " + code);
                    }
                    ManagedCredential cred = ManagedCredential.oauth("acc-tok-secret", "ref-tok-secret", futureExpiry);
                    return s.put(credProvider, credName != null ? credName : "default", cred, activate);
                });
        ToolContext ctx = testContext();

        // 1. capabilities
        ToolResult capsRes = tool.execute(MAPPER.createObjectNode().put("action", "capabilities"), ctx);
        assertFalse(capsRes.isError(), capsRes.getOutput());
        JsonNode caps = MAPPER.readTree(capsRes.getOutput());
        assertTrue(caps.path("actions").toString().contains("usage"));
        assertTrue(caps.path("actions").toString().contains("login"));
        assertTrue(caps.path("providers").isArray() && !caps.path("providers").isEmpty());

        // 2. login -> poll -> continue -> completed
        ToolResult loginRes = tool.execute(MAPPER.createObjectNode()
                .put("action", "login")
                .put("provider", "openai-codex")
                .put("credentialName", "reader-codex"), ctx);
        assertFalse(loginRes.isError(), loginRes.getOutput());
        JsonNode loginJson = MAPPER.readTree(loginRes.getOutput());
        String sessionId = loginJson.path("sessionId").asText();
        assertFalse(sessionId.isBlank());
        assertEquals("awaiting_input", loginJson.path("status").asText());
        assertEquals("https://auth.example.test/authorize?state=abc", loginJson.path("authUrl").asText());
        assertFalse(loginJson.path("terminal").asBoolean());

        ToolResult pollRes = tool.execute(MAPPER.createObjectNode()
                .put("action", "poll")
                .put("sessionId", sessionId), ctx);
        assertFalse(pollRes.isError(), pollRes.getOutput());
        assertEquals("awaiting_input", MAPPER.readTree(pollRes.getOutput()).path("status").asText());

        ToolResult contRes = tool.execute(MAPPER.createObjectNode()
                .put("action", "continue")
                .put("sessionId", sessionId)
                .put("code", "code-ok"), ctx);
        assertFalse(contRes.isError(), contRes.getOutput());
        JsonNode contJson = MAPPER.readTree(contRes.getOutput());
        assertEquals("completed", contJson.path("status").asText());
        assertTrue(contJson.path("terminal").asBoolean());
        assertEquals("reader-codex", contJson.path("account").path("credentialName").asText());
        assertEquals(futureExpiry, contJson.path("account").path("expiresAt").asLong());
        assertFalse(contRes.getOutput().contains("acc-tok-secret"));

        // 3. reauth -> cancel
        ToolResult reauthRes = tool.execute(MAPPER.createObjectNode()
                .put("action", "reauth")
                .put("provider", "openai-codex"), ctx);
        assertFalse(reauthRes.isError(), reauthRes.getOutput());
        String reauthId = MAPPER.readTree(reauthRes.getOutput()).path("sessionId").asText();
        assertTrue(MAPPER.readTree(reauthRes.getOutput()).path("reauth").asBoolean());
        ToolResult cancelRes = tool.execute(MAPPER.createObjectNode()
                .put("action", "cancel")
                .put("sessionId", reauthId), ctx);
        assertFalse(cancelRes.isError(), cancelRes.getOutput());
        assertEquals("cancelled", MAPPER.readTree(cancelRes.getOutput()).path("status").asText());
        assertTrue(MAPPER.readTree(cancelRes.getOutput()).path("cancelled").asBoolean());

        // 4. models
        ToolResult modelsRes = tool.execute(MAPPER.createObjectNode()
                .put("action", "models")
                .put("provider", "openai"), ctx);
        assertFalse(modelsRes.isError(), modelsRes.getOutput());
        assertTrue(modelsRes.getOutput().contains("gpt-5.4"));

        // 5. usage
        ToolResult usageRes = tool.execute(MAPPER.createObjectNode()
                .put("action", "usage")
                .put("provider", "openai-codex"), ctx);
        assertFalse(usageRes.isError(), usageRes.getOutput());
        JsonNode usage = MAPPER.readTree(usageRes.getOutput());
        assertEquals(observedAt.toEpochMilli(), usage.path("observedAt").asLong());
        assertEquals(2, usage.path("windows").size());
        JsonNode win5h = usage.path("windows").get(0);
        assertEquals("5h", win5h.path("limitId").asText());
        assertEquals("5h", win5h.path("window").asText());
        assertEquals(42.5, win5h.path("usedPercent").asDouble(), 0.01);
        assertEquals(300, win5h.path("windowDurationMins").asInt());
        assertEquals(reset5h.toEpochMilli(), win5h.path("resetsAt").asLong());
        JsonNode win7d = usage.path("windows").get(1);
        assertEquals(10_080, win7d.path("windowDurationMins").asInt());
        assertEquals(reset7d.toEpochMilli(), win7d.path("resetsAt").asLong());
    }

    @Test
    void modelLibraryToolSupportsResolveAcquireJobStatusCancelPrepareAndLibraryStatus() throws Exception {
        CountDownLatch blockDownload = new CountDownLatch(1);
        CountDownLatch downloadStarted = new CountDownLatch(1);
        AtomicReference<Boolean> shouldBlock = new AtomicReference<>(false);

        Path cachedModelDir = tempDir.resolve("models/org--qwen-vl");
        Files.createDirectories(cachedModelDir);
        Files.writeString(cachedModelDir.resolve("qwen-vl-q4_k_m.gguf"), "stub-gguf");

        HuggingFaceModelLibrary library = new HuggingFaceModelLibrary(
                tempDir,
                tempDir,
                (repoId, revision) -> {
                    ObjectNode meta = MAPPER.createObjectNode();
                    meta.put("repoId", repoId);
                    meta.put("revision", revision != null ? revision : "main");
                    ArrayNode files = meta.putArray("files");
                    files.addObject().put("filename", "qwen-vl-Q4_K_M.gguf").put("sizeBytes", 4_200_000_000L);
                    files.addObject().put("filename", "mmproj-model-f16.gguf").put("sizeBytes", 600_000_000L);
                    files.addObject().put("filename", "qwen-vl-Q8_0.gguf").put("sizeBytes", 8_100_000_000L);
                    return meta;
                },
                (home, repoId, revision, token) -> {
                    downloadStarted.countDown();
                    if (Boolean.TRUE.equals(shouldBlock.get())) {
                        blockDownload.await(10, TimeUnit.SECONDS);
                    }
                    ObjectNode done = MAPPER.createObjectNode();
                    done.put("repoId", repoId);
                    done.put("revision", revision != null ? revision : "main");
                    done.put("path", cachedModelDir.toString());
                    done.put("downloaded", true);
                    return done;
                });

        ModelLibraryTool tool = new ModelLibraryTool(MAPPER, () -> library);
        ToolContext ctx = testContext();

        // 1. status without jobId returns overall library status; list works
        ToolResult status = tool.execute(MAPPER.createObjectNode().put("action", "status"), ctx);
        assertFalse(status.isError(), status.getOutput());
        assertTrue(MAPPER.readTree(status.getOutput()).isObject());

        ToolResult list = tool.execute(MAPPER.createObjectNode().put("action", "list"), ctx);
        assertFalse(list.isError(), list.getOutput());
        assertTrue(MAPPER.readTree(list.getOutput()).isObject());

        // 2. resolve reference into candidates
        ToolResult resolvedRes = tool.execute(MAPPER.createObjectNode()
                .put("action", "resolve")
                .put("reference", "org/qwen-vl@v2"), ctx);
        assertFalse(resolvedRes.isError(), resolvedRes.getOutput());
        JsonNode resolved = MAPPER.readTree(resolvedRes.getOutput());
        assertEquals("org/qwen-vl", resolved.path("repository").asText());
        assertEquals("v2", resolved.path("revision").asText());
        JsonNode candidates = resolved.path("candidates");
        assertEquals(2, candidates.size());
        JsonNode q4 = candidates.get(0);
        assertEquals("gguf", q4.path("format").asText());
        assertEquals("Q4_K_M", q4.path("quantization").asText());
        assertEquals(4_800_000_000L, q4.path("size").asLong());
        assertEquals(2, q4.path("assets").size());
        String candidateId = q4.path("candidateId").asText();

        // 3. acquire by candidateId -> async jobId -> poll status(jobId) to COMPLETED
        ToolResult acquireRes = tool.execute(MAPPER.createObjectNode()
                .put("action", "acquire")
                .put("candidateId", candidateId), ctx);
        assertFalse(acquireRes.isError(), acquireRes.getOutput());
        String jobId = MAPPER.readTree(acquireRes.getOutput()).path("jobId").asText();
        assertFalse(jobId.isBlank());

        JsonNode jobStatus = null;
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            ToolResult st = tool.execute(MAPPER.createObjectNode()
                    .put("action", "status")
                    .put("jobId", jobId), ctx);
            assertFalse(st.isError(), st.getOutput());
            jobStatus = MAPPER.readTree(st.getOutput());
            if (jobStatus.path("terminal").asBoolean()) break;
            Thread.sleep(20);
        }
        assertNotNull(jobStatus);
        assertEquals("COMPLETED", jobStatus.path("status").asText());
        assertTrue(jobStatus.path("result").path("downloaded").asBoolean());

        // 4. acquire blocked job -> cancel(jobId) -> CANCELLED
        shouldBlock.set(true);
        ToolResult blockedAcq = tool.execute(MAPPER.createObjectNode()
                .put("action", "acquire")
                .put("candidateId", candidateId), ctx);
        String cancelJobId = MAPPER.readTree(blockedAcq.getOutput()).path("jobId").asText();
        assertTrue(downloadStarted.await(3, TimeUnit.SECONDS));
        ToolResult cancelRes = tool.execute(MAPPER.createObjectNode()
                .put("action", "cancel")
                .put("jobId", cancelJobId), ctx);
        assertFalse(cancelRes.isError(), cancelRes.getOutput());
        JsonNode cancelledJson = MAPPER.readTree(cancelRes.getOutput());
        assertEquals("CANCELLED", cancelledJson.path("status").asText());
        assertTrue(cancelledJson.path("cancelled").asBoolean());
        blockDownload.countDown();

        // 5. prepare cached local model (positive path + error for missing model)
        ObjectNode prepReq = MAPPER.createObjectNode()
                .put("action", "prepare")
                .put("modelId", "qwen-vl-q4_k_m");
        prepReq.putObject("preparation").put("target", "llama_cpp").put("verify", true);
        ToolResult prepRes = tool.execute(prepReq, ctx);
        assertFalse(prepRes.isError(), prepRes.getOutput());
        JsonNode prepJson = MAPPER.readTree(prepRes.getOutput());
        assertTrue(prepJson.path("prepared").asBoolean());
        assertTrue(prepJson.path("ready").asBoolean());
        assertEquals("READY", prepJson.path("status").asText());
        assertEquals("llama_cpp", prepJson.path("preparation").path("target").asText());

        ToolResult missingPrep = tool.execute(MAPPER.createObjectNode()
                .put("action", "prepare")
                .put("modelId", "nonexistent-model-id"), ctx);
        assertTrue(missingPrep.isError());

        // 6. unknown action errors cleanly
        ToolResult unknown = tool.execute(MAPPER.createObjectNode().put("action", "invalid_action"), ctx);
        assertTrue(unknown.isError());
    }

    @Test
    void hybridPipelineRunnerChainsLocalStageIntoChatStagePreservingRoutingOptions() throws Exception {
        UnifiedPipelineDefinition localStage = UnifiedPipelineDefinition.builder()
                .pipelineId("local-ocr")
                .kind(UnifiedPipelineDefinition.PipelineKind.GENERIC)
                .topology(UnifiedPipelineDefinition.ExecutionTopology.SEQUENCE)
                .pipelineSpec(Map.of(
                        "@class", "ai.kompile.pipelines.framework.runtime.pipeline.SequencePipeline",
                        "id", "local-ocr",
                        "steps", List.of()))
                .build();
        UnifiedPipelineDefinition chatStage = UnifiedPipelineDefinition.builder()
                .pipelineId("chat-refine")
                .kind(UnifiedPipelineDefinition.PipelineKind.LLM)
                .topology(UnifiedPipelineDefinition.ExecutionTopology.SEQUENCE)
                .processor(Map.of(
                        "type", "CHAT_MODEL",
                        "provider", "openai",
                        "modelId", "gpt-5.4",
                        "prompt", "Clean OCR"))
                .build();

        AtomicReference<Map<String, Object>> receivedChatInput = new AtomicReference<>();
        HybridPipelineRunner runner = new HybridPipelineRunner(
                (def, input, timeout) -> Map.of("markdown", "Raw OCR Page 1"),
                (root, def, input, progress, chunks, observer) -> {
                    receivedChatInput.set(input);
                    if (chunks != null) chunks.accept("Cleaned Page 1");
                    return "Cleaned Page 1";
                });

        StringBuilder streamed = new StringBuilder();
        Map<String, Object> result = runner.execute(
                tempDir,
                List.of(
                        new HybridPipelineRunner.Stage("ocr", localStage),
                        new HybridPipelineRunner.Stage("refine", chatStage)),
                Map.of(
                        "filePath", "page1.pdf",
                        "promptCacheKey", "novel-88",
                        "promptCacheRetention", "long",
                        "credentialName", "reader-acct"),
                Duration.ofMinutes(2),
                null,
                streamed::append,
                null);

        assertEquals("HYBRID", result.get("execution"));
        assertEquals("Cleaned Page 1", result.get("text"));
        assertEquals("Cleaned Page 1", streamed.toString());
        assertEquals("Raw OCR Page 1", receivedChatInput.get().get("text"));
        assertEquals("novel-88", receivedChatInput.get().get("promptCacheKey"));
        assertEquals("long", receivedChatInput.get().get("promptCacheRetention"));
        assertEquals("reader-acct", receivedChatInput.get().get("credentialName"));
    }

    private ToolContext testContext() {
        PermissionService permissions = new PermissionService();
        permissions.setUserOverride("provider_accounts", PermissionService.PermissionLevel.ALLOW);
        permissions.setUserOverride("model_library", PermissionService.PermissionLevel.ALLOW);
        return new ToolContext("test-agent",
                AgentConfig.builder("test-agent").enabledTools(Set.of("provider_accounts", "model_library")).build(),
                permissions, tempDir, new ToolRegistry(MAPPER));
    }
}
