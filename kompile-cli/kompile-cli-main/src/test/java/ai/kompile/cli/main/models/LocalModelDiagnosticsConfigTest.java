/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.LocalServingRuntimePool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LocalModelDiagnosticsConfigTest {

    @Test
    void mergesIntoSharedNd4jConfigWithoutClobberingUnrelatedFields(@TempDir Path home) throws Exception {
        Path configFile = LocalModelDiagnosticsConfig.configFile(home);
        Files.createDirectories(configFile.getParent());
        ObjectNode existing = JsonUtils.standardMapper().createObjectNode();
        existing.put("maxThreads", 12);
        existing.put("optimizerFp16", false);
        existing.put("maxDeviceMemory", 4294967296L);
        JsonUtils.standardMapper().writerWithDefaultPrettyPrinter().writeValue(configFile.toFile(), existing);

        String sigBefore = LocalServingRuntimePool.runtimeSizingSignature(home, "qwen/test");

        LocalModelDiagnosticsConfig updated = LocalModelDiagnosticsConfig.update(
                home,
                "graph_replay, segment", true,
                "full", true,
                true, true, false, true, true);

        assertEquals("GRAPH_REPLAY,SEGMENT", updated.dspDiagnostics());
        assertEquals("full", updated.dspDiagnosticsLevel());
        assertTrue(updated.opTiming());
        assertTrue(updated.tritonVerbose());
        assertFalse(updated.debug());
        assertTrue(updated.verbose());
        assertTrue(updated.javacppLoggerDebug());
        assertTrue(updated.anyEnabled());

        Map<String, String> jvmProps = updated.toJvmProperties();
        assertEquals("GRAPH_REPLAY,SEGMENT", jvmProps.get(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_PROP));
        assertEquals("full", jvmProps.get(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_LEVEL_PROP));
        assertEquals("true", jvmProps.get(LocalModelDiagnosticsConfig.OP_TIMING_PROP));
        assertEquals("true", jvmProps.get(LocalModelDiagnosticsConfig.JAVACPP_DEBUG_PROP));

        // Signature must change so warm local servers recycle automatically.
        String sigAfter = LocalServingRuntimePool.runtimeSizingSignature(home, "qwen/test");
        assertNotEquals(sigBefore, sigAfter);

        // Unrelated ND4J fields written by kompile-app-main must survive untouched.
        JsonNode persisted = JsonUtils.standardMapper().readTree(configFile.toFile());
        assertEquals(12, persisted.path("maxThreads").asInt());
        assertFalse(persisted.path("optimizerFp16").asBoolean());
        assertEquals(4294967296L, persisted.path("maxDeviceMemory").asLong());
        assertEquals("GRAPH_REPLAY,SEGMENT", persisted.path("dspDiagnostics").asText());
        assertEquals("full", persisted.path("dspDiagnosticsLevel").asText());

        // Reset clears only diagnostic keys, leaving other ND4J fields intact.
        LocalModelDiagnosticsConfig reset = LocalModelDiagnosticsConfig.reset(home);
        assertFalse(reset.anyEnabled());
        assertEquals("", reset.dspDiagnostics());
        assertTrue(reset.toJvmProperties().isEmpty());

        JsonNode afterReset = JsonUtils.standardMapper().readTree(configFile.toFile());
        assertEquals(12, afterReset.path("maxThreads").asInt());
        assertEquals(4294967296L, afterReset.path("maxDeviceMemory").asLong());
        assertTrue(afterReset.path("dspDiagnostics").isNull());
        assertFalse(afterReset.path("tritonVerbose").asBoolean());
    }

    @Test
    void discoversNewestServingAndRuntimeLogReferences(@TempDir Path home) throws Exception {
        Path subDir = home.resolve("logs").resolve("subprocesses");
        Files.createDirectories(subDir);
        Path older = subDir.resolve("model-serving-8091.log");
        Path newer = subDir.resolve("model-serving-8095.log");
        Files.writeString(older, "old\n");
        Files.writeString(newer, "DSP_DIAG failure\n");
        Files.setLastModifiedTime(older, FileTime.fromMillis(1_000_000L));
        Files.setLastModifiedTime(newer, FileTime.fromMillis(2_000_000L));

        Path runtimeLog = home.resolve("logs").resolve("kompile-harness.log");
        Files.writeString(runtimeLog, "harness\n");

        ArrayNode refs = LocalModelDiagnosticsConfig.recentLogReferences(home);
        assertEquals(2, refs.size());
        assertEquals("subprocess:model-serving-8095.log", refs.get(0).path("logId").asText());
        assertEquals("runtime:kompile-harness.log", refs.get(1).path("logId").asText());
    }

    @Test
    void rejectsInvalidCategoriesOrLevels(@TempDir Path home) {
        assertThrows(IllegalArgumentException.class, () ->
                LocalModelDiagnosticsConfig.update(home, "ALL;rm -rf /", true, null, false, null, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () ->
                LocalModelDiagnosticsConfig.update(home, "ALL", true, "bogus", true, null, null, null, null, null));
    }
}
