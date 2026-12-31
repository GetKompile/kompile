/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class AgyToolPermissionsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void ensureAddsKompileRulePreservingExistingSettingsAndIsIdempotent() throws Exception {
        Path gemini = tempDir.resolve(".gemini");
        Path settings = AgyToolPermissions.settingsFile(gemini, null);
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, """
                {
                  "colorScheme": "dark",
                  "model": "Claude Opus 4.6 (Thinking)",
                  "permissions": {
                    "allow": [
                      "command(git ls-files)"
                    ]
                  }
                }
                """);

        AgyToolPermissions.EnsureResult first = AgyToolPermissions.ensureKompileMcpAllowed(gemini, null);
        assertTrue(first.ok(), "conflicts=" + first.conflicts() + " err=" + first.error());
        assertTrue(first.changed());

        JsonNode updated = JSON.readTree(Files.readString(settings));
        assertEquals("dark", updated.path("colorScheme").asText());
        assertEquals("Claude Opus 4.6 (Thinking)", updated.path("model").asText());
        assertEquals(2, updated.path("permissions").path("allow").size());
        assertEquals("command(git ls-files)", updated.path("permissions").path("allow").get(0).asText());
        assertEquals(AgyToolPermissions.KOMPILE_MCP_ALLOW_RULE,
                updated.path("permissions").path("allow").get(1).asText());

        AgyToolPermissions.EnsureResult second = AgyToolPermissions.ensureKompileMcpAllowed(gemini, null);
        assertTrue(second.ok());
        assertFalse(second.changed(), "second call must be idempotent");
    }

    @Test
    void ensureDetectsConflictingDenyAndAskRules() throws Exception {
        Path gemini = tempDir.resolve(".gemini");
        Path settings = AgyToolPermissions.settingsFile(gemini, null);
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, """
                {
                  "permissions": {
                    "allow": ["mcp(kompile/*)"],
                    "ask": ["mcp(kompile/bash)"],
                    "deny": ["mcp(*)"]
                  }
                }
                """);

        AgyToolPermissions.EnsureResult res = AgyToolPermissions.ensureKompileMcpAllowed(gemini, null);
        assertFalse(res.ok());
        assertFalse(res.changed());
        assertEquals(2, res.conflicts().size(), res.conflicts().toString());
        assertTrue(res.conflicts().stream().anyMatch(c -> c.contains("permissions.ask") && c.contains("mcp(kompile/bash)")));
        assertTrue(res.conflicts().stream().anyMatch(c -> c.contains("permissions.deny") && c.contains("mcp(*)")));
    }

    @Test
    void ensureDoesNotClobberMalformedSettingsJson() throws Exception {
        Path gemini = tempDir.resolve(".gemini");
        Path settings = AgyToolPermissions.settingsFile(gemini, null);
        Files.createDirectories(settings.getParent());
        Files.writeString(settings, "{ not valid json");

        AgyToolPermissions.EnsureResult res = AgyToolPermissions.ensureKompileMcpAllowed(gemini, null);
        assertFalse(res.ok());
        assertNotNull(res.error());
        assertEquals("{ not valid json", Files.readString(settings));
    }

    @Test
    void ensureForLaunchUpdatesDesktopSettingsWhenDesktopDirExists() throws Exception {
        Path gemini = tempDir.resolve(".gemini");
        Files.createDirectories(gemini.resolve("antigravity-cli"));
        Files.createDirectories(gemini.resolve("antigravity"));

        List<AgyToolPermissions.EnsureResult> results = AgyToolPermissions.ensureForLaunch(gemini, null);
        assertEquals(2, results.size());
        assertTrue(Files.isRegularFile(gemini.resolve("antigravity-cli").resolve("settings.json")));
        assertTrue(Files.isRegularFile(gemini.resolve("antigravity").resolve("settings.json")));
        assertTrue(Files.readString(gemini.resolve("antigravity").resolve("settings.json"))
                .contains(AgyToolPermissions.KOMPILE_MCP_ALLOW_RULE));
    }

    @Test
    void verifyAndRepairCatchesStaleMcpLauncherAndUngatedGuard() throws Exception {
        Path gemini = tempDir.resolve(".gemini");
        Files.createDirectories(gemini.resolve("antigravity-cli"));
        Files.createDirectories(gemini.resolve("config"));
        Path mcpConfig = gemini.resolve("config").resolve("mcp_config.json");
        Path deletedLauncher = tempDir.resolve("deleted-old-kompile");
        Files.writeString(mcpConfig, """
                {
                  "mcpServers": {
                    "kompile": {
                      "command": "%s",
                      "args": ["mcp-stdio"]
                    }
                  }
                }
                """.formatted(deletedLauncher.toString().replace("\\", "\\\\")));

        Path guard = tempDir.resolve("guard");
        Path agents = guard.resolve(".agents");
        Files.createDirectories(agents);
        Files.writeString(agents.resolve("hooks.json"), "{}\n");
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        Path script = agents.resolve(windows ? "native-tool-guard.cmd" : "native-tool-guard.sh");
        Files.writeString(script, windows ? "@echo off\r\ntype \"%~1\"\r\n" : "#!/bin/sh\ncat \"$1\"\n");

        Path installDir = tempDir.resolve("install");
        Path bin = installDir.resolve("bin");
        Files.createDirectories(bin);
        Path currentLauncher = bin.resolve(windows ? "kompile.cmd" : "kompile");
        Files.writeString(currentLauncher, "echo ok\n");
        currentLauncher.toFile().setExecutable(true);

        AgyToolPermissions.VerificationReport before = AgyToolPermissions.verify(gemini, guard, installDir);
        assertTrue(before.agyPresent());
        assertFalse(before.ok());
        assertTrue(before.issues().stream().anyMatch(i -> i.contains("does not exist")), before.issues().toString());
        assertTrue(before.warnings().stream().anyMatch(w -> w.contains("settings.json missing")), before.warnings().toString());
        assertTrue(before.warnings().stream().anyMatch(w -> w.contains("ungated")), before.warnings().toString());

        // Repair stale launcher + add settings.json allow rule, and upgrade guard script.
        Files.writeString(script, windows
                ? "@echo off\r\nif \"%" + McpToolsReady.ENV + "%\"==\"\" exit /b 0\r\ntype \"%~1\"\r\n"
                : "#!/bin/sh\n[ -f \"$" + McpToolsReady.ENV + "\" ] || exit 0\ncat \"$1\"\n");
        AgyToolPermissions.VerificationReport after =
                AgyToolPermissions.ensureAndVerifyForInstallOrUpdate(gemini, guard, installDir, false);
        assertTrue(after.ok(), "issues=" + after.issues() + " warnings=" + after.warnings());
        JsonNode repairedMcp = JSON.readTree(Files.readString(mcpConfig));
        assertEquals(currentLauncher.toAbsolutePath().normalize().toString(),
                repairedMcp.path("mcpServers").path("kompile").path("command").asText());
    }

    @Test
    void isKompileMcpToolRecognizesDirectAndCallMcpToolInvocations() throws Exception {
        assertTrue(AgyToolPermissions.isKompileMcpTool(JSON.readTree("{\"name\":\"mcp_kompile_bash\"}")));
        assertTrue(AgyToolPermissions.isKompileMcpTool(JSON.readTree("{\"name\":\"mcp_kompile_49b6e6e9_read\"}")));
        assertTrue(AgyToolPermissions.isKompileMcpTool(JSON.readTree(
                "{\"name\":\"call_mcp_tool\",\"args\":{\"ServerName\":\"kompile\",\"ToolName\":\"build\"}}")));
        assertTrue(AgyToolPermissions.isKompileMcpTool(JSON.readTree(
                "{\"name\":\"call_mcp_tool\",\"rawInput\":{\"server_name\":\"kompile_49b6e6e9\",\"tool_name\":\"bash\"}}")));
        assertFalse(AgyToolPermissions.isKompileMcpTool(JSON.readTree("{\"name\":\"run_command\"}")));
        assertFalse(AgyToolPermissions.isKompileMcpTool(JSON.readTree("{\"name\":\"mcp_github_list_issues\"}")));
        assertFalse(AgyToolPermissions.isKompileMcpTool(JSON.readTree(
                "{\"name\":\"call_mcp_tool\",\"args\":{\"ServerName\":\"github\",\"ToolName\":\"list\"}}")));
    }
}
