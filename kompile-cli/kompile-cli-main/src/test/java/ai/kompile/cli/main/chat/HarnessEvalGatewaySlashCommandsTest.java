/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.gateway.CliToolGatewayInterceptor;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.EvalTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class HarnessEvalGatewaySlashCommandsTest {

    @TempDir
    Path workingDirectory;

    @Test
    void evalToolHasExpectedMcpId() {
        assertEquals("eval", new EvalTool().id());
    }

    @Test
    void evalSlashCommandSupportsHelpCreateInspectListAndRunGuidance() {
        String help = capture(out -> HarnessEvalGatewaySlashCommands.handleEval("help", workingDirectory, out));
        assertTrue(help.contains("/eval [list|report"), help);

        String unknown = capture(out -> HarnessEvalGatewaySlashCommands.handleEval("bogus", workingDirectory, out));
        assertTrue(unknown.contains("Unknown /eval subcommand 'bogus'"), unknown);

        Path suiteFile = workingDirectory.resolve("smoke-suite.yaml");
        String created = capture(out -> HarnessEvalGatewaySlashCommands.handleEval(
                "create " + suiteFile + " SmokeSuite", workingDirectory, out));
        assertTrue(Files.exists(suiteFile), "Expected suite file to be created: " + created);

        String inspected = capture(out -> HarnessEvalGatewaySlashCommands.handleEval(
                "inspect " + suiteFile, workingDirectory, out));
        assertTrue(inspected.contains("SmokeSuite"), inspected);

        String runHint = capture(out -> HarnessEvalGatewaySlashCommands.handleEval(
                "run " + suiteFile, workingDirectory, out));
        assertTrue(runHint.contains("kompile eval run " + suiteFile), runHint);
    }

    @Test
    void perfSlashCommandSupportsHelpConfigReportAndDryRunReset() {
        String help = capture(out -> HarnessEvalGatewaySlashCommands.handlePerf("help", out));
        assertTrue(help.contains("/perf [report"), help);

        String config = capture(out -> HarnessEvalGatewaySlashCommands.handlePerf("config", out));
        assertTrue(!config.isBlank(), "Expected non-empty perf config output");

        String dryRun = capture(out -> HarnessEvalGatewaySlashCommands.handlePerf("reset", out));
        assertTrue(dryRun.contains("Dry run"), dryRun);
        assertTrue(dryRun.contains("/perf reset --yes"), dryRun);
    }

    @Test
    void gatewaySlashCommandShowsStatusRulesReloadAndWizardCallbacks() {
        CliToolGatewayInterceptor enabledStub = new CliToolGatewayInterceptor(true) { };
        AtomicInteger reloadCalls = new AtomicInteger();

        String status = capture(out -> HarnessEvalGatewaySlashCommands.handleGateway(
                "status", workingDirectory, () -> enabledStub,
                () -> {
                    reloadCalls.incrementAndGet();
                    return enabledStub;
                },
                () -> false, out));
        assertTrue(status.contains("LLM Tool Gateway:   ENABLED"), status);
        assertTrue(status.contains("Command guardrails:"), status);

        String rules = capture(out -> HarnessEvalGatewaySlashCommands.handleGateway(
                "rules", workingDirectory, () -> enabledStub, null, null, out));
        assertTrue(rules.contains("Tool Gateway rules"), rules);
        assertTrue(rules.contains("Command Guardrail rules"), rules);

        String reloaded = capture(out -> HarnessEvalGatewaySlashCommands.handleGateway(
                "reload", workingDirectory, () -> enabledStub,
                () -> {
                    reloadCalls.incrementAndGet();
                    return enabledStub;
                },
                null, out));
        assertEquals(1, reloadCalls.get());
        assertTrue(reloaded.contains("Tool Gateway reloaded (enabled)"), reloaded);

        String setup = capture(out -> HarnessEvalGatewaySlashCommands.handleGateway(
                "setup", workingDirectory, () -> enabledStub,
                () -> {
                    reloadCalls.incrementAndGet();
                    return enabledStub;
                },
                () -> true, out));
        assertEquals(2, reloadCalls.get());
        assertTrue(setup.contains("Tool Gateway configuration saved and reloaded."), setup);
    }

    private static String capture(Consumer<PrintStream> action) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (PrintStream ps = new PrintStream(baos, true, StandardCharsets.UTF_8)) {
            action.accept(ps);
        }
        return baos.toString(StandardCharsets.UTF_8);
    }
}
