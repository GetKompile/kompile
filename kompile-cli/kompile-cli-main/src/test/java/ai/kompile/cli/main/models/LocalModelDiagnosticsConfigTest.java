/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.LocalServingRuntimePool;
import ai.kompile.cli.main.chat.tools.ProcessLogBrowser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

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
        Path nestedServingDir = subDir.resolve("model-serving");
        Files.createDirectories(nestedServingDir);
        Path flatOlder = subDir.resolve("model-serving-8091.log");
        Path nestedNewer = nestedServingDir.resolve("run-abc123.log");
        Files.writeString(flatOlder, "old\n");
        Files.writeString(nestedNewer, "DSP_DIAG pooled failure\n");
        Files.setLastModifiedTime(flatOlder, FileTime.fromMillis(1_000_000L));
        Files.setLastModifiedTime(nestedNewer, FileTime.fromMillis(2_000_000L));

        Path runtimeLog = home.resolve("logs").resolve("kompile-harness.log");
        Files.writeString(runtimeLog, "harness\n");
        Files.setLastModifiedTime(runtimeLog, FileTime.fromMillis(1_500_000L));
        // Newer unrelated companion/background logs must NOT be mislabeled as "Harness log".
        Path companionLog = home.resolve("logs").resolve("contextual-intelligence-launch.log");
        Files.writeString(companionLog, "contextual intelligence\n");
        Files.setLastModifiedTime(companionLog, FileTime.fromMillis(9_000_000L));
        Path emptyErrLog = home.resolve("logs").resolve("kompile-chat-web-8081.err.log");
        Files.writeString(emptyErrLog, "");
        Files.setLastModifiedTime(emptyErrLog, FileTime.fromMillis(8_000_000L));
        Path cliDir = home.resolve("logs").resolve("cli");
        Files.createDirectories(cliDir);
        Path cliLog = cliDir.resolve("kompile-agent-2026-12-13.log");
        Files.writeString(cliLog, "cli\n");

        ArrayNode refs = LocalModelDiagnosticsConfig.recentLogReferences(home);
        assertEquals(4, refs.size());
        assertEquals("subprocess:model-serving/run-abc123.log", refs.get(0).path("logId").asText());
        assertEquals("subprocess:model-serving-8091.log", refs.get(1).path("logId").asText());
        assertEquals("runtime:kompile-harness.log", refs.get(2).path("logId").asText());
        assertEquals("runtime:cli/kompile-agent-2026-12-13.log", refs.get(3).path("logId").asText());

        // Verify ProcessLogBrowser can BOTH list AND read the nested subprocess and cli log IDs.
        var listed = ProcessLogBrowser.listLogs(home, home, "all", "", 0, 50, null);
        assertTrue(listed.path("ok").asBoolean());
        Set<String> ids = new HashSet<>();
        listed.path("logs").forEach(n -> ids.add(n.path("logId").asText()));
        assertTrue(ids.contains("subprocess:model-serving/run-abc123.log"), "Expected nested subprocess log in " + ids);
        assertTrue(ids.contains("runtime:cli/kompile-agent-2026-12-13.log"), "Expected cli log in " + ids);

        var readNested = ProcessLogBrowser.readLog(
                home, home, "subprocess:model-serving/run-abc123.log", "tail", 0L, 0, 50, null, null, null, 0, 0, null, null);
        assertTrue(readNested.path("ok").asBoolean());
        assertTrue(readNested.path("output").asText().contains("DSP_DIAG pooled failure"));

        var readCli = ProcessLogBrowser.readLog(
                home, home, "runtime:cli/kompile-agent-2026-12-13.log", "tail", 0L, 0, 50, null, null, null, 0, 0, null, null);
        assertTrue(readCli.path("ok").asBoolean());
        assertTrue(readCli.path("output").asText().contains("cli"));

        // When an inline model-convert subprocess log exists, recentLogReferences surfaces it too.
        Path convertDir = subDir.resolve("model-convert");
        Files.createDirectories(convertDir);
        Path convertLog = convertDir.resolve("convert-xyz.log");
        Files.writeString(convertLog, "[stage] conversion failed: OOM\n");
        ArrayNode refsWithConvert = LocalModelDiagnosticsConfig.recentLogReferences(home);
        assertEquals(5, refsWithConvert.size());
        assertEquals("subprocess:model-convert/convert-xyz.log", refsWithConvert.get(2).path("logId").asText());
        assertTrue(refsWithConvert.get(2).path("label").asText().contains("Model conversion"));
    }

    @Test
    void rejectsInvalidCategoriesOrLevels(@TempDir Path home) {
        assertThrows(IllegalArgumentException.class, () ->
                LocalModelDiagnosticsConfig.update(home, "ALL;rm -rf /", true, null, false, null, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () ->
                LocalModelDiagnosticsConfig.update(home, "ALL", true, "bogus", true, null, null, null, null, null));
        assertThrows(IllegalArgumentException.class, () ->
                LocalModelDiagnosticsConfig.update(home, null, false, null, false, null, null, null, null, null, "TRACE", true));
    }

    @Test
    void persistsServingLogLevelAndExportsNativeDspEnvironmentVariables(@TempDir Path home) throws Exception {
        String sigBefore = LocalServingRuntimePool.runtimeSizingSignature(home, "lfm/test");

        LocalModelDiagnosticsConfig updated = LocalModelDiagnosticsConfig.update(
                home,
                "compile, timing, phase", true,
                "full", true,
                true, false, false, false, false,
                "info", true);

        assertEquals("COMPILE,TIMING,PHASE", updated.dspDiagnostics());
        assertEquals("full", updated.dspDiagnosticsLevel());
        assertEquals("INFO", updated.servingLogLevel());
        assertTrue(updated.anyEnabled());

        Map<String, String> jvmProps = updated.toJvmProperties();
        assertEquals("INFO", jvmProps.get(LocalModelDiagnosticsConfig.SERVING_LOG_LEVEL_PROP));
        assertEquals("COMPILE,TIMING,PHASE", jvmProps.get(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_PROP));
        assertEquals("full", jvmProps.get(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_LEVEL_PROP));

        Map<String, String> envVars = updated.toEnvironmentVariables();
        assertEquals("COMPILE,TIMING,PHASE", envVars.get(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_ENV));
        assertEquals("full", envVars.get(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_LEVEL_ENV));
        assertEquals("true", envVars.get(LocalModelDiagnosticsConfig.OP_TIMING_ENV));

        String sigAfter = LocalServingRuntimePool.runtimeSizingSignature(home, "lfm/test");
        assertNotEquals(sigBefore, sigAfter);
        assertTrue(updated.signature().contains("logLevel=INFO"));

        // Verify KompileLocalServingBootstrap exports native DSP env vars without overriding explicit ones.
        Map<String, String> childEnv = new java.util.LinkedHashMap<>();
        childEnv.put(LocalModelDiagnosticsConfig.OP_TIMING_ENV, "false");
        String rawJson = Files.readString(LocalModelDiagnosticsConfig.configFile(home));
        ai.kompile.cli.main.chat.KompileLocalServingBootstrap.applyManagedDiagnosticsEnvironment(
                childEnv, Map.of("nd4jConfigJson", rawJson));
        assertEquals("COMPILE,TIMING,PHASE", childEnv.get(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_ENV));
        assertEquals("full", childEnv.get(LocalModelDiagnosticsConfig.DSP_DIAGNOSTICS_LEVEL_ENV));
        assertEquals("false", childEnv.get(LocalModelDiagnosticsConfig.OP_TIMING_ENV));

        LocalModelDiagnosticsConfig reset = LocalModelDiagnosticsConfig.reset(home);
        assertEquals("WARN", reset.servingLogLevel());
        assertFalse(reset.anyEnabled());
        assertTrue(reset.toEnvironmentVariables().isEmpty());
    }
}
