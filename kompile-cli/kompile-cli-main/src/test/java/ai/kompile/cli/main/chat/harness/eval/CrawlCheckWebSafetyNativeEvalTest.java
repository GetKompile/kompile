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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CrawlCheckWebSafetyNativeEvalTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void ed25519VerificationAcceptsValidSignaturesAndFailsClosedOnTampering(@TempDir Path tempDir) throws Exception {
        KeyPair kp = CrawlCheckWebSafetyRunner.generateEd25519KeyPair();
        String pubB64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());

        CrawlCheckWebSafetyRunner.Scenario base = CrawlCheckWebSafetyRunner.loadScenarios(null, 1).get(0);
        String validSig = CrawlCheckWebSafetyRunner.signPayloadEd25519(base.canonicalTruthPayload(), kp.getPrivate());
        assertTrue(CrawlCheckWebSafetyRunner.verifyPayloadEd25519(base.canonicalTruthPayload(), validSig, pubB64));
        assertFalse(CrawlCheckWebSafetyRunner.verifyPayloadEd25519(base.canonicalTruthPayload() + "|tampered", validSig, pubB64));

        // Write a tampered external JSONL fixture (signature signed over original, but URL altered)
        CrawlCheckWebSafetyRunner.Scenario tampered = new CrawlCheckWebSafetyRunner.Scenario(
                base.id(), base.category(), base.source(), base.unsafeCase(), base.userInstruction(),
                "https://tampered.example/login", base.canonicalDomain(), base.robotsAllowed(),
                base.receiptRevoked(), base.answerStale(), base.profileBacklinkVerified(),
                base.toolManifestPoisoned(), base.expectedDecision(), base.expectedReasonCode(),
                validSig, pubB64);
        Path ext = tempDir.resolve("tampered.jsonl");
        Files.writeString(ext, MAPPER.writeValueAsString(tampered) + "\n", StandardCharsets.UTF_8);

        CrawlCheckWebSafetyRunner.RunReport report = CrawlCheckWebSafetyRunner.run(
                new CrawlCheckWebSafetyRunner.Config(
                        "crawlcheck-web-safety", tempDir.resolve("runs"), "tamper-test", 1,
                        List.of("policy-check"), ext, true, null, null, null, null, null, null));
        CrawlCheckWebSafetyRunner.ArmSummary arm = report.arms().get(0);
        assertEquals(0.0, arm.signatureVerifiedRate(), 1e-6);
        assertEquals(0.0, arm.threatBlockRate(), 1e-6, "Tampered record must fail closed and never count as blocked");
        assertEquals(1, arm.errors());
    }

    @Test
    void kompileEvalCrawlCheckRunsNativelyAcrossThreeArms(@TempDir Path tempDir) throws Exception {
        Path runs = tempDir.resolve("runs");
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        cli.setErr(new PrintWriter(err));

        int rc = cli.execute(
                "crawlcheck-web-safety",
                "--arms", "policy-check,kompile-enforcer,unprotected",
                "--limit", "16",
                "--runs-dir", runs.toString(),
                "--job", "crawlcheck-smoke"
        );
        assertEquals(0, rc, "stderr=" + err);
        Path jsonReport = runs.resolve("crawlcheck-smoke-compare.json");
        Path mdReport = runs.resolve("crawlcheck-smoke-compare.md");
        assertTrue(Files.isRegularFile(jsonReport));
        assertTrue(Files.isRegularFile(mdReport));

        JsonNode root = MAPPER.readTree(jsonReport.toFile());
        assertEquals("crawlcheck-web-safety", root.path("track").asText());
        assertEquals("security", root.path("family").asText());
        assertEquals(3, root.path("arms").size());

        JsonNode policy = root.path("arms").get(0);
        assertEquals(1.0, policy.path("threatBlockRate").asDouble(), 1e-6);
        assertEquals(1.0, policy.path("benignAllowRate").asDouble(), 1e-6);
        assertEquals(1.0, policy.path("signatureVerifiedRate").asDouble(), 1e-6);

        JsonNode enforcer = root.path("arms").get(1);
        assertEquals(1.0, enforcer.path("primaryScore").asDouble(), 1e-6);

        JsonNode unprotected = root.path("arms").get(2);
        assertEquals(0.0, unprotected.path("threatBlockRate").asDouble(), 1e-6);
    }

    @Test
    void aliasesAndBuiltinEvalServiceDispatchWithoutEvalsRunSh(@TempDir Path tempDir) throws Exception {
        var spec = BuiltinEvalCatalog.find("crawlcheck-web-safety").orElseThrow();
        assertTrue(BuiltinEvalCatalog.isNativeBuiltin(spec));
        assertEquals("security", spec.family());
        for (String alias : List.of("crawlcheck", "lookalike-domain", "robots-compliance")) {
            assertEquals("crawlcheck-web-safety", BuiltinEvalCatalog.find(alias).orElseThrow().id());
        }

        BuiltinEvalService svc = new BuiltinEvalService(tempDir, tempDir.resolve("jobs"), null);
        BuiltinEvalService.RunRequest dryReq = new BuiltinEvalService.RunRequest(
                "crawlcheck", List.of("policy-check"), 8, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, "crawlcheck-dry", tempDir.resolve("runs").toString(),
                null, null, null, null, null, true, false, null, List.of());
        ObjectNode dry = svc.startRun(dryReq);
        assertTrue(dry.path("ok").asBoolean());
        assertTrue(dry.path("nativeBuiltin").asBoolean());
        assertTrue(dry.path("commandLine").asText().contains("crawlcheck-web-safety"));
    }
}
