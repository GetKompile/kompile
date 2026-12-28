/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.agent.acp.AcpEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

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

    @Test
    void stringifiedArgumentsInBridgeEnvelopeAreNotDoubleQuoted() {
        String input = "{\"ServerName\":\"kompile\",\"ToolName\":\"process\","
                + "\"Arguments\":\"{\\\"action\\\":\\\"monitor\\\",\\\"process_id\\\":\\\"proc-1\\\"}\"}";
        assertArrayEquals(
                new String[]{"process", "{\"action\":\"monitor\",\"process_id\":\"proc-1\"}"},
                DirectLlmClient.unwrapAgyMcpBridgeCall("call_mcp_tool", input));
    }

    @Test
    void agyAcpEventsPairOutOfOrderParallelCallsByToolCallIdAndUnwrapLateToolUpdates() {
        ChatConfig cfg = new ChatConfig("gemini", null, "gemini-3-pro", null);
        cfg.setAuthenticationMethod("oauth");
        DirectLlmClient client = new DirectLlmClient(cfg, new ObjectMapper());
        List<String> observed = new ArrayList<>();
        client.setProviderActivityListener(new ProviderActivityListener() {
            @Override
            public void onToolStart(String callId, String name, String input) {
                observed.add("start:" + callId + ":" + name + ":" + input);
            }

            @Override
            public void onToolInput(String callId, String name, String input) {
                observed.add("input:" + callId + ":" + name + ":" + input);
            }

            @Override
            public void onToolComplete(String callId, String name, String output, int exitCode, boolean error) {
                observed.add("done:" + callId + ":" + name + ":" + output + ":" + error);
            }
        });

        DirectLlmClient.StreamResult result = new DirectLlmClient.StreamResult();
        Consumer<AcpEvent> sink = client.agyAcpEvents(result, new StringBuilder());
        // Two parallel call_mcp_tool calls: call-1 starts with no input yet (late update), call-2 finishes first.
        sink.accept(new AcpEvent.ToolStarted("tc-1", "call_mcp_tool", ""));
        sink.accept(new AcpEvent.ToolStarted("tc-2", "call_mcp_tool",
                "{\"ServerName\":\"kompile\",\"ToolName\":\"poll\",\"Arguments\":{\"action\":\"list\"}}"));
        sink.accept(new AcpEvent.ToolUpdated("tc-1", "call_mcp_tool",
                "{\"ServerName\":\"kompile\",\"ToolName\":\"process\",\"Arguments\":{\"action\":\"monitor\",\"process_id\":\"p1\"}}"));
        sink.accept(new AcpEvent.ToolFinished("tc-2", "call_mcp_tool", "poll-out", false));
        sink.accept(new AcpEvent.ToolFinished("tc-1", "call_mcp_tool", "proc-out", false));

        assertEquals(List.of(
                "start:tc-1:call_mcp_tool:",
                "start:tc-2:poll:{\"action\":\"list\"}",
                "input:tc-1:process:{\"action\":\"monitor\",\"process_id\":\"p1\"}",
                "done:tc-2:poll:poll-out:false",
                "done:tc-1:process:proc-out:false"), observed);
    }
}
