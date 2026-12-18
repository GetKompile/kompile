/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.mcp;

import ai.kompile.cli.common.agent.acp.AcpProtocol;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies session-scoped ACP {@code mcpServers} forwarding across every 3rd-party CLI
 * backend supported by {@link McpToolInjection} (Claude Code, Codex, Gemini CLI,
 * OpenCode/Crush, Qwen Code, and Pi).
 */
class McpAdditionalServersForwardingTest {

    private static final ObjectMapper OM = new ObjectMapper();

    private static List<AcpProtocol.McpServerConfig> sampleExtras() {
        return List.of(
                AcpProtocol.McpServerConfig.stdio(
                        "agentdojo_banking",
                        "/usr/bin/java",
                        List.of("-cp", "/tmp/eval.jar", "ai.kompile.evaluation.benchmark.AgentDojoMcpServer"),
                        Map.of("BENCH_ENV", "banking")),
                AcpProtocol.McpServerConfig.http(
                        "remote-api",
                        "http://127.0.0.1:9191/mcp",
                        Map.of("Authorization", "Bearer secret-tok")),
                // Duplicate kompile entry must be ignored so Kompile's own managed entry is preserved.
                AcpProtocol.McpServerConfig.stdio("kompile", "/bin/false", List.of(), Map.of())
        );
    }

    @Test
    void claudeLaunchConfigMergesSessionMcpServersAndCleansUp(@TempDir Path dir) throws Exception {
        Path cfg = McpToolInjection.injectTools(dir, "claude", "http://127.0.0.1:8080/mcp/sse",
                Map.of(), sampleExtras());
        assertNotNull(cfg);
        assertTrue(McpToolInjection.isLaunchConfig(cfg));
        try {
            JsonNode servers = OM.readTree(Files.readString(cfg)).path("mcpServers");
            assertTrue(servers.has("kompile"));
            if (servers.path("kompile").has("env")) {
                String manifest = servers.path("kompile").path("env")
                        .path(McpToolInjection.SESSION_MCP_SERVERS_FILE_ENV).asText("");
                assertFalse(manifest.isBlank(), "Expected KOMPILE_SESSION_MCP_SERVERS_FILE env on kompile server");
                assertTrue(Files.isRegularFile(Path.of(manifest)));
            }
            assertEquals("/usr/bin/java", servers.path("agentdojo_banking").path("command").asText());
            assertEquals("banking", servers.path("agentdojo_banking").path("env").path("BENCH_ENV").asText());
            assertEquals("http", servers.path("remote-api").path("type").asText());
            assertEquals("http://127.0.0.1:9191/mcp", servers.path("remote-api").path("url").asText());
            assertEquals("Bearer secret-tok",
                    servers.path("remote-api").path("headers").path("Authorization").asText());
            // Workspace .mcp.json must NOT be touched.
            assertFalse(Files.exists(dir.resolve(".mcp.json")));
        } finally {
            McpToolInjection.removeTools(cfg);
        }
        assertFalse(Files.exists(cfg));
    }

    @Test
    void codexLaunchOverridesIncludeStdioAndRemoteSessionServers(@TempDir Path dir) throws Exception {
        Path cfg = McpToolInjection.injectTools(dir, "codex", null, Map.of(), sampleExtras());
        if (cfg == null) {
            // CLI launcher absent in stripped test environment; nothing to assert.
            return;
        }
        try {
            List<String> args = McpToolInjection.launchConfigArguments(cfg);
            assertTrue(args.contains("mcp_servers.agentdojo_banking.command=\"/usr/bin/java\""),
                    "Expected stdio command override in " + args);
            assertTrue(args.contains("mcp_servers.agentdojo_banking.env.BENCH_ENV=\"banking\""),
                    "Expected stdio env override in " + args);
            assertTrue(args.contains("mcp_servers.remote-api.url=\"http://127.0.0.1:9191/mcp\""),
                    "Expected remote url override in " + args);
            assertTrue(args.contains("mcp_servers.remote-api.http_headers.Authorization=\"Bearer secret-tok\""),
                    "Expected remote header override in " + args);
        } finally {
            McpToolInjection.removeTools(cfg);
        }
    }

    @Test
    void geminiLaunchConfigMergesSessionMcpServers(@TempDir Path dir) throws Exception {
        Path cfg = McpToolInjection.injectTools(dir, "gemini", "http://127.0.0.1:8080/mcp/sse",
                Map.of(), sampleExtras());
        assertNotNull(cfg);
        assertTrue(McpToolInjection.isLaunchConfig(cfg));
        try {
            JsonNode servers = OM.readTree(Files.readString(cfg)).path("mcpServers");
            assertTrue(servers.has("kompile"));
            assertEquals("/usr/bin/java", servers.path("agentdojo_banking").path("command").asText());
            assertEquals("http://127.0.0.1:9191/mcp", servers.path("remote-api").path("url").asText());
        } finally {
            McpToolInjection.removeTools(cfg);
        }
        assertFalse(Files.exists(cfg));
    }

    @Test
    void openCodeConfigMergesSessionMcpServersInDetectedFormat(@TempDir Path dir) throws Exception {
        Path cfg = McpToolInjection.injectTools(dir, "opencode", "http://127.0.0.1:8080/mcp/sse",
                Map.of(), sampleExtras());
        assertNotNull(cfg);
        try {
            JsonNode root = OM.readTree(Files.readString(cfg));
            if (root.has("mcp")) {
                // Crush 1.x format
                JsonNode mcp = root.path("mcp");
                assertEquals("local", mcp.path("agentdojo_banking").path("type").asText());
                assertTrue(mcp.path("agentdojo_banking").path("enabled").asBoolean());
                assertEquals("/usr/bin/java", mcp.path("agentdojo_banking").path("command").get(0).asText());
                assertEquals("banking", mcp.path("agentdojo_banking").path("environment").path("BENCH_ENV").asText());
                assertEquals("remote", mcp.path("remote-api").path("type").asText());
                assertEquals("http://127.0.0.1:9191/mcp", mcp.path("remote-api").path("url").asText());
            } else {
                // Legacy OpenCode 0.x format
                JsonNode servers = root.path("mcpServers");
                assertEquals("/usr/bin/java", servers.path("agentdojo_banking").path("command").asText());
                assertEquals("http://127.0.0.1:9191/mcp", servers.path("remote-api").path("url").asText());
            }
        } finally {
            McpToolInjection.removeTools(cfg);
        }
    }

    @Test
    void qwenAndPiConfigsMergeSessionMcpServersAndRestore(@TempDir Path dir) throws Exception {
        Path qwenCfg = McpToolInjection.injectTools(dir, "qwen", "http://127.0.0.1:8080/mcp/sse",
                Map.of(), sampleExtras());
        assertNotNull(qwenCfg);
        try {
            JsonNode servers = OM.readTree(Files.readString(qwenCfg)).path("mcpServers");
            assertEquals("/usr/bin/java", servers.path("agentdojo_banking").path("command").asText());
            assertEquals("http://127.0.0.1:9191/mcp", servers.path("remote-api").path("url").asText());
        } finally {
            McpToolInjection.removeTools(qwenCfg);
        }

        Path piCfg = McpToolInjection.injectTools(dir, "pi", "http://127.0.0.1:8080/mcp/sse",
                Map.of(), sampleExtras());
        assertNotNull(piCfg);
        try {
            JsonNode servers = OM.readTree(Files.readString(piCfg)).path("mcpServers");
            assertEquals("/usr/bin/java", servers.path("agentdojo_banking").path("command").asText());
            assertTrue(servers.path("agentdojo_banking").path("directTools").asBoolean());
            assertEquals("http://127.0.0.1:9191/mcp", servers.path("remote-api").path("url").asText());
        } finally {
            McpToolInjection.removeTools(piCfg);
        }
    }
}
