/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.LocalServingRuntimePool;
import ai.kompile.cli.main.chat.agent.AgenticChatLoop;
import ai.kompile.cli.main.chat.config.AutoCompactSettings;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ModelContextResolver;
import ai.kompile.cli.main.chat.render.ConversationSummarizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for persisted local runtime sizing config, {@code /local-runtime} command handling,
 * serving-truth context window resolution, rejection ceiling learning, local compaction modes,
 * bounded-chunk transcript partitioning, and adaptive tight-window tool trimming.
 */
class LocalRuntimeSizingAndCompactionTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void runtimeConfigPersistsGlobalAndPerModelOverridesWithPrecedence(@TempDir Path tempDir) throws Exception {
        Path home = tempDir.resolve("kompile-home");

        assertTrue(LocalModelRuntimeConfig.load(home).defaults().isAllAuto());
        assertNull(LocalModelRuntimeConfig.parseTokenSetting("auto"));
        assertEquals(0, LocalModelRuntimeConfig.parseTokenSetting("0"));
        assertEquals(16384, LocalModelRuntimeConfig.parseTokenSetting("16k"));
        assertEquals(12288, LocalModelRuntimeConfig.parseTokenSetting("12288"));
        assertThrows(IllegalArgumentException.class, () -> LocalModelRuntimeConfig.parseTokenSetting("-5"));

        LocalModelRuntimeConfig.updateGlobal(home, 8192, true, 16384, true, 2048, true);
        LocalModelRuntimeConfig.updateModel(home, "Qwen/Qwen3.5-9B", 24576, true, null, false, null, false);

        LocalModelRuntimeConfig loaded = LocalModelRuntimeConfig.load(home);
        var modelEff = loaded.resolveForModel("Qwen/Qwen3.5-9B");
        assertEquals(24576, modelEff.maxPrefillLength(), "per-model prefill wins over global");
        assertEquals(16384, modelEff.maxKvCacheLength(), "unset per-model kv inherits global");
        assertEquals(2048, modelEff.prefillChunkSize(), "unset per-model chunk inherits global");

        var otherEff = loaded.resolveForModel("other-model");
        assertEquals(8192, otherEff.maxPrefillLength());
        assertEquals(16384, otherEff.maxKvCacheLength());

        LocalModelRuntimeConfig.reset(home, "Qwen/Qwen3.5-9B");
        assertEquals(8192, LocalModelRuntimeConfig.load(home).resolveForModel("Qwen/Qwen3.5-9B").maxPrefillLength());
    }

    @Test
    void localRuntimeSettingsCommandHandlesStatusMutationsResetAndPermissions(@TempDir Path tempDir) {
        Path home = tempDir.resolve("kompile-home");
        ChatConfig cfg = new ChatConfig("kompile-local", null, "Qwen3.5-9B", null);

        var status = LocalRuntimeSettings.execute(home, cfg, "", false);
        assertTrue(status.ok());
        assertFalse(status.changed());
        assertTrue(status.message().contains("prefill=auto"));

        var denied = LocalRuntimeSettings.execute(home, cfg, "prefill 16k", false);
        assertFalse(denied.ok());
        assertFalse(denied.changed());

        var updated = LocalRuntimeSettings.execute(home, cfg, "prefill 16k", true);
        assertTrue(updated.ok());
        assertTrue(updated.changed());
        assertEquals(16384, LocalModelRuntimeConfig.load(home).resolveForModel("Qwen3.5-9B").maxPrefillLength());

        var chunked = LocalRuntimeSettings.execute(home, cfg, "chunk 2048", true);
        assertTrue(chunked.ok());
        assertEquals(2048, LocalModelRuntimeConfig.load(home).resolveForModel("Qwen3.5-9B").prefillChunkSize());

        var reset = LocalRuntimeSettings.execute(home, cfg, "reset", true);
        assertTrue(reset.ok());
        assertTrue(LocalModelRuntimeConfig.load(home).resolveForModel("Qwen3.5-9B").isAllAuto());
    }

    @Test
    void modelContextResolverEnforcesMaxPrefillCeilingOverDeclaredContext() {
        ObjectNode statusJson = MAPPER.createObjectNode()
                .put("loaded", true)
                .put("modelId", "Qwen3.5-9B")
                .put("declaredContextLength", 262144)
                .put("maxContextLength", 32768)
                .put("maxPrefillLength", 28672)
                .put("maxKvCacheLength", 32768)
                .put("prefillChunkSize", 2048)
                .put("sizingMode", "auto");
        ModelContextResolver resolver = new ModelContextResolver(uri -> Optional.of(statusJson));
        ChatConfig cfg = new ChatConfig("kompile-local", null, "Qwen3.5-9B", "http://127.0.0.1:18091");

        int resolved = resolver.resolveContextWindow(cfg, null);
        assertEquals(28672, resolved,
                "Compaction must budget against enforced maxPrefillLength, never raw 262K declared context");
    }

    @Test
    void directLlmClientParsesReportedRejectionCeilings() {
        assertEquals(4096L, DirectLlmClient.parseReportedContextCeiling(
                "[Error: error: Prompt length 7952 exceeds maxPrefillLength=4096; fixed-buffer prefill cannot truncate input]"));
        assertEquals(8192L, DirectLlmClient.parseReportedContextCeiling(
                "Prompt length 9001 exhausts the model context window 8192"));
        assertEquals(16383L, DirectLlmClient.parseReportedContextCeiling(
                "Prompt token count 16500 leaves no room for generation within maxKvCacheLength=16384"));
        assertEquals(0L, DirectLlmClient.parseReportedContextCeiling("connection refused"));
    }

    @Test
    void autoCompactSettingsSupportsLocalCompactionModes() {
        ChatConfig cfg = new ChatConfig("kompile-local", null, "Qwen3.5-9B", null);
        assertEquals(ChatConfig.LOCAL_COMPACTION_MODE_TIERED, cfg.getLocalCompactionMode());

        assertTrue(AutoCompactSettings.apply(cfg, "local-mode fast"));
        assertEquals(ChatConfig.LOCAL_COMPACTION_MODE_FAST, cfg.getLocalCompactionMode());

        assertTrue(AutoCompactSettings.apply(cfg, "local-mode tiered"));
        assertEquals(ChatConfig.LOCAL_COMPACTION_MODE_TIERED, cfg.getLocalCompactionMode());

        assertThrows(IllegalArgumentException.class, () -> AutoCompactSettings.apply(cfg, "local-mode bogus"));
    }

    @Test
    void conversationSummarizerPartitionsOversizedTranscriptWithinBudget() {
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            big.append("[USER]\nMessage #").append(i).append(" ").append("x".repeat(250)).append("\n\n");
        }
        List<String> chunks = ConversationSummarizer.partitionTranscript(big.toString(), 2000, 4);
        assertFalse(chunks.isEmpty());
        assertTrue(chunks.size() <= 4, "Chunk count must stay bounded");
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 2000, "Every chunk must fit within maxChunkChars, got " + chunk.length());
        }
        assertTrue(chunks.get(chunks.size() - 1).contains("Message #59"),
                "Final chunk must retain the most recent transcript tail");
    }

    @Test
    void tightLocalWindowCompactsVerboseToolDescriptionsWhilePreservingSchema() {
        ArrayNode tools = MAPPER.createArrayNode();
        ObjectNode tool = tools.addObject();
        tool.put("name", "read_file");
        tool.put("description", "Read file contents from disk with full line numbers and byte limits. "
                + "This extra verbose documentation sentence explains many secondary details that bloat small local prompts.");
        ObjectNode schema = tool.putObject("input_schema");
        schema.put("type", "object");
        schema.putArray("required").add("file_path");
        ObjectNode props = schema.putObject("properties");
        ObjectNode fp = props.putObject("file_path");
        fp.put("type", "string");
        fp.put("description", "Absolute path to the file to read from disk, including all parent directories and extension.");

        ArrayNode compacted = AgenticChatLoop.compactToolDefinitionsForTightWindow(tools, 100, 50);
        assertEquals("read_file", compacted.get(0).path("name").asText());
        assertTrue(compacted.get(0).path("description").asText().length() <= 100);
        assertEquals("string", compacted.get(0).path("input_schema").path("properties").path("file_path").path("type").asText());
        assertEquals("file_path", compacted.get(0).path("input_schema").path("required").get(0).asText());
        assertTrue(compacted.get(0).path("input_schema").path("properties").path("file_path").path("description").asText().length() <= 50);
    }

    @Test
    void localRuntimeSlashCommandPersistsContinuousBatchingAndAdmissionKnobs(@TempDir Path home) {
        ChatConfig cfg = new ChatConfig("kompile-local", null, "qwen3-8b", null);
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "streams 4", true).ok());
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "paged-block 64", true).ok());
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "fail-closed on", true).ok());
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "decode-depth 2", true).ok());
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "paged-kv on", true).ok());

        LocalModelRuntimeConfig.RuntimeOverrides resolved =
                LocalModelRuntimeConfig.resolveForModel(home, "qwen3-8b");
        assertEquals(4, resolved.maxStreams());
        assertEquals(64, resolved.pagedKvBlockSize());
        assertEquals(Boolean.TRUE, resolved.failClosedMemoryAdmission());
        assertEquals(2, resolved.decodePipelineDepth());
        assertEquals(Boolean.TRUE, resolved.pagedKvAttention());

        Map<String, Object> opts = new LinkedHashMap<>();
        LocalServingRuntimePool.applyStandardFixedBufferOptions(opts, "qwen3-8b", home);
        assertEquals(4, opts.get("maxStreams"));
        assertEquals(64, opts.get("pagedKvBlockSize"));
        assertEquals(Boolean.TRUE, opts.get("failClosedMemoryAdmission"));
        assertEquals(2, opts.get("decodePipelineDepth"));
        assertEquals(Boolean.TRUE, opts.get("pagedKvAttention"));

        LocalRuntimeSettings.Outcome status = LocalRuntimeSettings.execute(home, cfg, "status", true);
        assertTrue(status.ok());
        assertTrue(status.message().contains("streams=4"));
        assertTrue(status.message().contains("pagedBlock=64"));
        assertTrue(status.message().contains("failClosed=on"));
        assertTrue(status.message().contains("decodeDepth=2"));
        assertTrue(status.message().contains("pagedKv=on"));
    }

    @Test
    void localRuntimeSlashCommandPersistsTier4QuantAndLoraHooksKnobs(@TempDir Path home) {
        ChatConfig cfg = new ChatConfig("kompile-local", null, "qwen3-8b", null);
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "kv-quant int8", true).ok());
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "active-kv-quant fp8", true).ok());
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "async-detok off", true).ok());
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "lora-hooks on", true).ok());

        LocalModelRuntimeConfig.RuntimeOverrides resolved =
                LocalModelRuntimeConfig.resolveForModel(home, "qwen3-8b");
        assertEquals("INT8", resolved.kvCacheQuantFormat());
        assertEquals("FP8", resolved.activeKvQuantFormat());
        assertEquals(Boolean.FALSE, resolved.enableAsyncDetokenization());
        assertEquals(Boolean.TRUE, resolved.enableRuntimeLoraHooks());

        Map<String, Object> opts = new LinkedHashMap<>();
        LocalServingRuntimePool.applyStandardFixedBufferOptions(opts, "qwen3-8b", home);
        assertEquals("INT8", opts.get("kvCacheQuantFormat"));
        assertEquals("FP8", opts.get("activeKvQuantFormat"));
        assertEquals(Boolean.FALSE, opts.get("enableAsyncDetokenization"));
        assertEquals(Boolean.TRUE, opts.get("enableRuntimeLoraHooks"));

        LocalRuntimeSettings.Outcome status = LocalRuntimeSettings.execute(home, cfg, "status", true);
        assertTrue(status.ok());
        assertTrue(status.message().contains("coldKvQuant=INT8"));
        assertTrue(status.message().contains("activeKvQuant=FP8"));
        assertTrue(status.message().contains("asyncDetok=off"));
        assertTrue(status.message().contains("loraHooks=on"));

        assertFalse(LocalRuntimeSettings.execute(home, cfg, "active-kv-quant bogus", true).ok());
    }

    @Test
    void localRuntimeSlashCommandPersistsMtpHeadAndSpeculativeKnobs(@TempDir Path home) {
        ChatConfig cfg = new ChatConfig("kompile-local", null, "qwen4-35b", null);
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "spec-drafter MTP", true).ok());
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "spec-tokens 4", true).ok());
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "mtp-head yuhuili/EAGLE3-Qwen", true).ok());

        LocalModelRuntimeConfig.RuntimeOverrides resolved =
                LocalModelRuntimeConfig.resolveForModel(home, "qwen4-35b");
        assertEquals("MTP", resolved.speculativeDrafter());
        assertEquals(4, resolved.maxSpeculativeTokens());
        assertEquals("yuhuili/EAGLE3-Qwen", resolved.mtpHeadPath());

        Map<String, Object> opts = new LinkedHashMap<>();
        LocalServingRuntimePool.applyStandardFixedBufferOptions(opts, "qwen4-35b", home);
        assertEquals("MTP", opts.get("speculativeDrafter"));
        assertEquals(4, opts.get("maxSpeculativeTokens"));
        assertEquals("yuhuili/EAGLE3-Qwen", opts.get("mtpHeadPath"));

        LocalRuntimeSettings.Outcome status = LocalRuntimeSettings.execute(home, cfg, "status", true);
        assertTrue(status.ok());
        assertTrue(status.message().contains("mtpHead=yuhuili/EAGLE3-Qwen"));

        // Clearing back to none unsets mtpHeadPath
        assertTrue(LocalRuntimeSettings.execute(home, cfg, "mtp-head none", true).ok());
        assertNull(LocalModelRuntimeConfig.resolveForModel(home, "qwen4-35b").mtpHeadPath());
    }
}
