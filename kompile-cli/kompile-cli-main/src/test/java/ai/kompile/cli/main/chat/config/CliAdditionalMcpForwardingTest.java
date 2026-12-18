/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.agent.acp.AcpProtocol;
import ai.kompile.cli.common.agent.acp.AgyAcpSession;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies ACP {@code session/new} {@code mcpServers} conversion and merging for
 * {@link AgyCliClient} and {@link AcpCliClient}.
 */
class CliAdditionalMcpForwardingTest {

    @Test
    void agyClientConvertsStdioAndRemoteServersAndSkipsKompileDuplicate() {
        List<AcpProtocol.McpServerConfig> input = List.of(
                AcpProtocol.McpServerConfig.stdio("banking", "/usr/bin/java", List.of("-jar", "b.jar"), Map.of("K", "V")),
                AcpProtocol.McpServerConfig.http("docs", "http://127.0.0.1:9000/mcp", Map.of()),
                AcpProtocol.McpServerConfig.stdio("kompile", "/bin/false", List.of(), Map.of())
        );
        List<AgyAcpSession.McpServer> converted = AgyCliClient.toAgyMcpServers(input);
        assertEquals(2, converted.size());
        assertEquals("banking", converted.get(0).name());
        assertFalse(converted.get(0).isRemote());
        assertEquals("/usr/bin/java", converted.get(0).command());
        assertEquals(Map.of("K", "V"), converted.get(0).env());
        assertEquals("docs", converted.get(1).name());
        assertTrue(converted.get(1).isRemote());
        assertEquals("http://127.0.0.1:9000/mcp", converted.get(1).url());
    }

    @Test
    void acpClientMergesBaseAndAdditionalServersEvenWhenBaseIsEmpty() {
        AcpProtocol.McpServerConfig kompile = AcpProtocol.McpServerConfig.stdio(
                "kompile", "kompile", List.of("mcp-stdio"), Map.of());
        AcpProtocol.McpServerConfig retail = AcpProtocol.McpServerConfig.stdio(
                "tau2_retail", "/usr/bin/java", List.of("-cp", "x", "Main"), Map.of());
        AcpProtocol.McpServerConfig retailOverride = AcpProtocol.McpServerConfig.http(
                "tau2_retail", "http://127.0.0.1:8787/mcp", Map.of());

        // Self-kompile case: base is empty, session server still preserved.
        List<AcpProtocol.McpServerConfig> selfMerged = AcpCliClient.mergeMcpServers(List.of(), List.of(retail));
        assertEquals(1, selfMerged.size());
        assertEquals("tau2_retail", selfMerged.get(0).name());

        // Normal external ACP agent (Hermes/Codex-ACP/Gemini-ACP/OpenCode-ACP): base + session merged, later overrides same name.
        List<AcpProtocol.McpServerConfig> merged = AcpCliClient.mergeMcpServers(
                List.of(kompile, retail), List.of(retailOverride));
        assertEquals(2, merged.size());
        assertEquals("kompile", merged.get(0).name());
        assertEquals("tau2_retail", merged.get(1).name());
        assertTrue(merged.get(1).isRemote());
    }
}
