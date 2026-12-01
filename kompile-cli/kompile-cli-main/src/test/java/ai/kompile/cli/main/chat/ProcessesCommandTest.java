/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.ProcessCoordEntry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProcessesCommandTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    private record CliOut(int exitCode, String stdout, String stderr) { }

    private CliOut exec(String... args) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        try {
            System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
            int code = new CommandLine(new ProcessesCommand()).execute(args);
            return new CliOut(code, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
    }

    @Test
    void listsProcessesReadsBoundedOutputAndKillsManagedProcess() throws Exception {
        Path workDir = temp.resolve("proj");
        Path homeDir = temp.resolve("kompile-home");
        Files.createDirectories(workDir);
        Files.createDirectories(homeDir);

        // Spawn a real harmless sleep process so kill + alive checks are exercised end-to-end.
        Process sleeper = new ProcessBuilder("sleep", "60").start();
        try {
            Path logFile = workDir.resolve(".kompile/process-output/test-session/proc-001.log");
            Files.createDirectories(logFile.getParent());
            Files.writeString(logFile, "line 1\nline 2\nline 3\n", StandardCharsets.UTF_8);

            Path procDir = workDir.resolve(".kompile/coordination/processes");
            Files.createDirectories(procDir);
            ProcessCoordEntry entry = new ProcessCoordEntry(
                    "proc-001", "test-session", "tester",
                    "sleep 60", "Test sleeper subagent", sleeper.pid(),
                    "RUNNING", Instant.now(), logFile.toString(), 600);
            entry.setKind("command");
            entry.setMetadata(Map.of("kind", "subagent", "vendor", "anthropic", "model", "claude-sonnet"));
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(
                    procDir.resolve("test-session-proc-001.proc.json").toFile(), entry);

            // 1. list --json
            CliOut listRes = exec("list", "--working-dir", workDir.toString(), "--json");
            assertEquals(0, listRes.exitCode(), listRes.stderr());
            JsonNode listJson = MAPPER.readTree(listRes.stdout());
            assertTrue(listJson.path("ok").asBoolean());
            assertEquals(1, listJson.path("summary").path("runningProcesses").asInt());
            assertEquals(1, listJson.path("summary").path("activeSubagents").asInt());
            assertEquals("subagent", listJson.path("processes").get(0).path("kind").asText());
            assertTrue(listJson.path("processes").get(0).path("alive").asBoolean());

            // 2. output --json
            CliOut outRes = exec("output", "proc-001", "--working-dir", workDir.toString(),
                    "--home", homeDir.toString(), "--tail", "50", "--json");
            assertEquals(0, outRes.exitCode(), outRes.stderr());
            JsonNode outJson = MAPPER.readTree(outRes.stdout());
            assertTrue(outJson.path("ok").asBoolean());
            assertTrue(outJson.path("output").asText().contains("line 3"));

            // 3. subagents --json
            CliOut subRes = exec("subagents", "--working-dir", workDir.toString(),
                    "--home", homeDir.toString(), "--json");
            assertEquals(0, subRes.exitCode(), subRes.stderr());
            JsonNode subJson = MAPPER.readTree(subRes.stdout());
            assertTrue(subJson.path("ok").asBoolean());
            assertTrue(subJson.path("types").size() >= 2);
            assertEquals(1, subJson.path("activeProcesses").size());

            // 4. kill --json
            CliOut killRes = exec("kill", "proc-001", "--session-id", "test-session",
                    "--working-dir", workDir.toString(), "--json");
            assertEquals(0, killRes.exitCode(), killRes.stderr());
            JsonNode killJson = MAPPER.readTree(killRes.stdout());
            assertTrue(killJson.path("ok").asBoolean());
            assertTrue(killJson.path("killed").asBoolean());
            assertEquals("KILLED", killJson.path("state").asText());
            assertFalse(sleeper.isAlive());
        } finally {
            sleeper.destroyForcibly();
        }
    }

    @Test
    void configAndConfigSetRoundTripAndValidate() throws Exception {
        Path homeDir = temp.resolve("kompile-home-cfg");
        Files.createDirectories(homeDir);

        CliOut readRes = exec("config", "--home", homeDir.toString(), "--json");
        assertEquals(0, readRes.exitCode(), readRes.stderr());
        JsonNode initial = MAPPER.readTree(readRes.stdout());
        assertTrue(initial.path("ok").asBoolean());
        assertTrue(initial.path("enabled").asBoolean());
        assertEquals(0, initial.path("maxConcurrent").asInt());

        String payload = "{\"enabled\":true,\"maxRuntimeMinutes\":45,\"testTimeoutMinutes\":15,\"idleTimeoutMinutes\":10,\"maxConcurrent\":6,\"testPatterns\":[\"mvn test\"],\"excludePatterns\":[\"server\"]}";
        CliOut saveRes = exec("config-set", "--home", homeDir.toString(), "--json-body", payload, "--json");
        assertEquals(0, saveRes.exitCode(), saveRes.stderr());
        JsonNode saved = MAPPER.readTree(saveRes.stdout());
        assertTrue(saved.path("ok").asBoolean());
        assertEquals(45, saved.path("maxRuntimeMinutes").asInt());
        assertEquals(15, saved.path("testTimeoutMinutes").asInt());
        assertEquals(10, saved.path("idleTimeoutMinutes").asInt());
        assertEquals(6, saved.path("maxConcurrent").asInt());
        assertEquals("mvn test", saved.path("testPatterns").get(0).asText());

        // Reject invalid unknown key.
        CliOut badRes = exec("config-set", "--home", homeDir.toString(), "--json-body", "{\"bogus\":1}", "--json");
        assertEquals(1, badRes.exitCode());
        assertFalse(MAPPER.readTree(badRes.stdout()).path("ok").asBoolean());
    }

    @Test
    void rejectsOutputOutsideManagedDirectories() throws Exception {
        Path workDir = temp.resolve("proj-sec");
        Path homeDir = temp.resolve("home-sec");
        Files.createDirectories(workDir);
        Files.createDirectories(homeDir);
        Path outside = temp.resolve("secret.txt");
        Files.writeString(outside, "top-secret", StandardCharsets.UTF_8);

        assertFalse(ProcessesCommand.isAllowedLogPath(outside, workDir, homeDir));
        assertTrue(ProcessesCommand.isAllowedLogPath(
                workDir.resolve(".kompile/process-output/s/p.log"), workDir, homeDir));
        assertTrue(ProcessesCommand.isAllowedLogPath(
                homeDir.resolve("logs/subprocesses/s.log"), workDir, homeDir));
    }
}
