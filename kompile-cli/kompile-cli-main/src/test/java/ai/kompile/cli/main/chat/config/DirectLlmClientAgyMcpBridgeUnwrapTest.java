/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/**
 * Agy bridges every MCP server tool through one {@code call_mcp_tool} step; the
 * harness must render and track the inner tool call, not the bridge envelope.
 */
class DirectLlmClientAgyMcpBridgeUnwrapTest {

    @Test
    void bridgeCallUnwrapsToTheInnerToolAndArguments() {
        String input = "{\"Arguments\":{\"action\":\"add\",\"subject\":\"Investigate\"},"
                + "\"ServerName\":\"kompile\",\"ToolName\":\"todowrite\"}";
        assertArrayEquals(
                new String[]{"todowrite", "{\"action\":\"add\",\"subject\":\"Investigate\"}"},
                DirectLlmClient.unwrapAgyMcpBridgeCall("call_mcp_tool", input));
    }

    @Test
    void bridgeCallWithoutArgumentsYieldsAnEmptyInput() {
        String input = "{\"ServerName\":\"kompile\",\"ToolName\":\"todoread\"}";
        assertArrayEquals(
                new String[]{"todoread", ""},
                DirectLlmClient.unwrapAgyMcpBridgeCall("call_mcp_tool", input));
    }

    @Test
    void bridgeCallAcceptsLowerCasedEnvelopeKeys() {
        String input = "{\"arguments\":{\"pattern\":\"*cli*\"},\"toolName\":\"glob\"}";
        assertArrayEquals(
                new String[]{"glob", "{\"pattern\":\"*cli*\"}"},
                DirectLlmClient.unwrapAgyMcpBridgeCall("call_mcp_tool", input));
    }

    @Test
    void bridgeCallWithANestedArgumentsObjectKeepsThemIntact() {
        String input = "{\"Arguments\":{\"args\":{\"toolArguments\":{\"action\":\"set\"}},"
                + "\"other\":\"value\"},\"ServerName\":\"kompile\",\"ToolName\":\"todo_apply_batch\"}";
        String[] unwrapped = DirectLlmClient.unwrapAgyMcpBridgeCall("call_mcp_tool", input);
        assertArrayEquals(new String[]{"todo_apply_batch",
                "{\"args\":{\"toolArguments\":{\"action\":\"set\"}},\"other\":\"value\"}"}, unwrapped);
    }

    @Test
    void bridgeCallWithNoToolNameStaysTheBridge() {
        assertArrayEquals(
                new String[]{"call_mcp_tool", "{\"ServerName\":\"kompile\"}"},
                DirectLlmClient.unwrapAgyMcpBridgeCall("call_mcp_tool", "{\"ServerName\":\"kompile\"}"));
    }

    @Test
    void nonBridgeToolIsPassedThroughUnchanged() {
        assertArrayEquals(
                new String[]{"search_web", "{\"query\":\"mcp\"}"},
                DirectLlmClient.unwrapAgyMcpBridgeCall("search_web", "{\"query\":\"mcp\"}"));
    }

    @Test
    void unparsableBridgeInputFallsBackToTheRawCall() {
        assertArrayEquals(
                new String[]{"call_mcp_tool", "{not json"},
                DirectLlmClient.unwrapAgyMcpBridgeCall("call_mcp_tool", "{not json"));
    }

    @Test
    void missingInputFallsBackToTheRawCall() {
        assertArrayEquals(
                new String[]{"call_mcp_tool", null},
                DirectLlmClient.unwrapAgyMcpBridgeCall("call_mcp_tool", null));
    }
}
