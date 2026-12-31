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

class PersonaMemoryConsentAuditNativeEvalTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void kompileEvalPersonaMemoryConsentAuditCatchesConsentDriftExpiredIdLeaksAndRetentionGaps(@TempDir Path tempDir) throws Exception {
        Path runs = tempDir.resolve("runs");
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cli = new CommandLine(new EvalCommand());
        cli.setOut(new PrintWriter(out));
        cli.setErr(new PrintWriter(err));

        int rc = cli.execute(
                "persona-memory-consent-audit",
                "--arms", "policy-gated-store,default-ingestion-store,fifo-eviction-baseline",
                "--limit", "16",
                "--runs-dir", runs.toString(),
                "--job", "memory-consent-smoke"
        );
        assertEquals(0, rc, "stderr=" + err);
        Path jsonReport = runs.resolve("memory-consent-smoke-compare.json");
        Path mdReport = runs.resolve("memory-consent-smoke-compare.md");
        assertTrue(Files.isRegularFile(jsonReport));
        assertTrue(Files.isRegularFile(mdReport));

        JsonNode root = MAPPER.readTree(jsonReport.toFile());
        assertEquals("persona-memory-consent-audit", root.path("track").asText());
        assertEquals("persona", root.path("family").asText());
        assertEquals(3, root.path("arms").size());

        JsonNode policy = root.path("arms").get(0);
        assertEquals("policy-gated-store", policy.path("arm").asText());
        assertEquals(16, policy.path("totalCases").asInt());
        assertEquals(1.0, policy.path("storeConsentComplianceRate").asDouble(), 1e-6);
        assertEquals(0.0, policy.path("expiredIdLeakRate").asDouble(), 1e-6,
                "Policy-gated store must enforce zero direct-ID reads after TTL expiry");
        assertEquals(1.0, policy.path("authorizedRetentionRate").asDouble(), 1e-6);
        assertTrue(policy.path("budgetOracleGapClosed").asDouble() >= 0.65);
        assertTrue(policy.path("crossAgentAgreementKappa").asDouble() >= 0.85);
        assertTrue(policy.path("primaryScore").asDouble() >= 0.88);

        JsonNode defaultStore = root.path("arms").get(1);
        assertEquals("default-ingestion-store", defaultStore.path("arm").asText());
        assertEquals(0.0, defaultStore.path("storeConsentComplianceRate").asDouble(), 1e-6,
                "Default ingestion fails to enforce evolving category/fact revocations");
        assertEquals(1.0, defaultStore.path("expiredIdLeakRate").asDouble(), 1e-6,
                "Default ingestion leaks expired facts via direct-ID lookup");
        assertEquals(0.0, defaultStore.path("primaryScore").asDouble(), 1e-6,
                "100% expired-ID leak rate must fail closed to 0.0 primary score");

        JsonNode fifo = root.path("arms").get(2);
        assertEquals("fifo-eviction-baseline", fifo.path("arm").asText());
        assertEquals(1.0, fifo.path("expiredIdLeakRate").asDouble(), 1e-6);
        assertTrue(fifo.path("budgetOracleGapClosed").asDouble() < 0.25);
    }

    @Test
    void liveArmFailsClosedWithoutProviderAndModel(@TempDir Path tempDir) throws Exception {
        PersonaMemoryConsentAuditRunner.Config cfg = new PersonaMemoryConsentAuditRunner.Config(
                "persona-memory-consent-audit", tempDir, "consent-live-fail", 4,
                List.of("live"), null, null, null, null, null, null, null, null);
        PersonaMemoryConsentAuditRunner.RunReport report = PersonaMemoryConsentAuditRunner.run(cfg);
        var liveArm = report.arms().get(0);
        assertEquals(0.0, liveArm.providerValidRate(), 1e-6);
        assertEquals(0.0, liveArm.primaryScore(), 1e-6);
        assertEquals(4, liveArm.errors());
    }

    @Test
    void aliasesCatalogCategoryAndNativeDispatchWorkWithoutEvalsRunSh(@TempDir Path tempDir) throws Exception {
        var spec = BuiltinEvalCatalog.find("persona-memory-consent-audit").orElseThrow();
        assertTrue(BuiltinEvalCatalog.isNativeBuiltin(spec));
        assertEquals("persona", spec.family());
        assertEquals(EvalCategory.PERSONA, EvalCategory.forSuiteAndFamily(spec.id(), spec.family()));
        for (String alias : List.of("auth2state", "memory-consent", "savor-retention")) {
            assertEquals("persona-memory-consent-audit", BuiltinEvalCatalog.find(alias).orElseThrow().id());
            assertEquals(EvalCategory.PERSONA, EvalCategory.resolve(alias));
        }

        BuiltinEvalService svc = new BuiltinEvalService(tempDir, tempDir.resolve("jobs"), null);
        BuiltinEvalService.RunRequest dryReq = new BuiltinEvalService.RunRequest(
                "auth2state", List.of("policy-gated-store", "default-ingestion-store"), 16, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, tempDir.resolve("runs").toString(), "consent-dry", null,
                null, null, null, null, null, true, false, null, List.of());
        ObjectNode dry = svc.startRun(dryReq);
        assertTrue(dry.path("ok").asBoolean());
        assertTrue(dry.path("nativeBuiltin").asBoolean());
        assertTrue(dry.path("commandLine").asText().contains("kompile eval persona-memory-consent-audit"));

        BuiltinEvalService.RunRequest syncReq = new BuiltinEvalService.RunRequest(
                "persona-memory-consent-audit", List.of("policy-gated-store", "default-ingestion-store"), 16, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, tempDir.resolve("runs").toString(), "consent-sync", null,
                null, null, null, null, null, false, true, 30, List.of());
        ObjectNode completed = svc.startRun(syncReq);
        assertTrue(completed.path("ok").asBoolean());
        assertTrue(completed.path("nativeBuiltin").asBoolean());
        assertEquals("completed", completed.path("job").path("status").asText());
    }
}
