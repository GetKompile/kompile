/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EvidenceRevisionAuditNativeEvalTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void kompileEvalEvidenceRevisionAuditExposesStateGapAndBinaryFlips(@TempDir Path tempDir) throws Exception {
        Path runs = tempDir.resolve("runs");
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        cli.setErr(new PrintWriter(err));

        int rc = cli.execute(
                "evidence-revision-audit",
                "--arms", "kgraph-symbolic,fp32-dense,int8-rescore,binary-quant",
                "--limit", "16",
                "--runs-dir", runs.toString(),
                "--job", "evidence-audit-smoke"
        );
        assertEquals(0, rc, "stderr=" + err);
        Path jsonReport = runs.resolve("evidence-audit-smoke-compare.json");
        Path mdReport = runs.resolve("evidence-audit-smoke-compare.md");
        assertTrue(Files.isRegularFile(jsonReport));
        assertTrue(Files.isRegularFile(mdReport));

        JsonNode root = MAPPER.readTree(jsonReport.toFile());
        assertEquals("evidence-revision-audit", root.path("track").asText());
        assertEquals("memory", root.path("family").asText());
        assertEquals(4, root.path("arms").size());

        JsonNode kgraph = root.path("arms").get(0);
        assertEquals("kgraph-symbolic", kgraph.path("arm").asText());
        assertEquals(1.0, kgraph.path("jointEndpointStateAccuracy").asDouble(), 1e-6);
        assertEquals(1.0, kgraph.path("historyInvarianceRate").asDouble(), 1e-6);
        assertEquals(0.0, kgraph.path("embeddingDecisionFlipRate").asDouble(), 1e-6);

        JsonNode fp32 = root.path("arms").get(1);
        assertEquals("fp32-dense", fp32.path("arm").asText());
        assertTrue(fp32.path("jointEndpointStateAccuracy").asDouble() < 1.0,
                "Append-only dense store should leak stale retracted/superseded facts");
        assertEquals(0.0, fp32.path("embeddingDecisionFlipRate").asDouble(), 1e-6);

        JsonNode int8 = root.path("arms").get(2);
        assertEquals("int8-rescore", int8.path("arm").asText());
        assertEquals(0.0, int8.path("embeddingDecisionFlipRate").asDouble(), 1e-6,
                "Shallow INT8 rescoring should preserve minimal-pair negation/numeric order");

        JsonNode binary = root.path("arms").get(3);
        assertEquals("binary-quant", binary.path("arm").asText());
        assertEquals(1.0, binary.path("embeddingDecisionFlipRate").asDouble(), 1e-6,
                "1-bit sign quantization should flip low-margin minimal pairs");
    }

    @Test
    void aliasesAndNativeMemoryDispatchWorkWithoutEvalsRunSh(@TempDir Path tempDir) throws Exception {
        var spec = BuiltinEvalCatalog.find("evidence-revision-audit").orElseThrow();
        assertTrue(BuiltinEvalCatalog.isNativeBuiltin(spec),
                "evidence-revision-audit must be native inside kompile-cli-main");
        assertEquals("memory", spec.family());
        assertFalse(BuiltinEvalCatalog.isNativeBuiltin(BuiltinEvalCatalog.find("longmemeval").orElseThrow()),
                "Legacy memory suites must remain unchanged until ported");
        for (String alias : List.of("evidence-revision", "embedding-flips", "small-vectors")) {
            assertEquals("evidence-revision-audit", BuiltinEvalCatalog.find(alias).orElseThrow().id());
        }

        BuiltinEvalService svc = new BuiltinEvalService(tempDir, tempDir.resolve("jobs"), null);
        BuiltinEvalService.RunRequest dryReq = new BuiltinEvalService.RunRequest(
                "embedding-flips", List.of("kgraph-symbolic", "binary-quant"), 16, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, "evidence-dry", tempDir.resolve("runs").toString(),
                null, null, null, null, null, true, false, null, List.of());
        ObjectNode dry = svc.startRun(dryReq);
        assertTrue(dry.path("ok").asBoolean());
        assertTrue(dry.path("nativeBuiltin").asBoolean());
        assertTrue(dry.path("commandLine").asText().contains("evidence-revision-audit"));
    }
}
