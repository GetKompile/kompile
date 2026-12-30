/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.render.CompactionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies epistemic-honesty interrupted tool-call recovery (arXiv:2612.46686) in
 * {@link InterruptedToolOutcomeFormatter} and {@link ConversationReplay}.
 */
class ConversationReplayTest {

    private static final class RecordingClient extends DirectLlmClient {
        final List<List<ToolCallResultInput>> replayedResults = new ArrayList<>();
        final List<List<ReplayedToolCallInput>> replayedCalls = new ArrayList<>();

        RecordingClient() {
            super(new ChatConfig("anthropic", "sk-test", "claude-sonnet-4.6", "http://127.0.0.1:1"),
                    new ObjectMapper());
        }

        @Override
        public void addReplayedToolCalls(List<ReplayedToolCallInput> calls, String modelOverride) {
            replayedCalls.add(List.copyOf(calls));
        }

        @Override
        public void addReplayedToolResults(List<ToolCallResultInput> results, String modelOverride) {
            replayedResults.add(List.copyOf(results));
        }

        @Override
        public void clearHistory() { }

        @Override
        public void clearHistoryForProviderSwitch() { }

        @Override
        public void addToHistory(String role, String content) { }
    }

    @Test
    void sideEffectingDanglingToolReportsUnknownOutcomeAndAdvisesStateInspection() {
        RecordingClient client = new RecordingClient();
        List<CompactionService.ConversationEntry> entries = List.of(
                CompactionService.ConversationEntry.user("Send the release email and run deploy"),
                CompactionService.ConversationEntry.toolCall("channel", "call-email-1", "{\"action\":\"send\"}"),
                CompactionService.ConversationEntry.toolCall("bash", "call-sh-2", "{\"command\":\"./deploy.sh\"}")
        );

        ConversationReplay.replay(client, null, entries);

        assertEquals(1, client.replayedCalls.size());
        assertEquals(1, client.replayedResults.size());
        List<ToolCallResultInput> results = client.replayedResults.get(0);
        assertEquals(2, results.size());

        for (ToolCallResultInput r : results) {
            assertTrue(r.isError);
            assertTrue(r.output.contains("[interrupted: outcome=unknown]"), r.output);
            assertTrue(r.output.contains("inspect current"), r.output);
            assertTrue(r.output.contains("Do NOT assume it failed or was cancelled before execution"),
                    r.output);
            assertFalse(r.output.contains("Tool call was cancelled before execution; no result was recorded."),
                    "Must never falsely claim pre-execution cancellation");
        }
    }

    @Test
    void readOnlyDanglingToolReportsUnknownOutcomeAndAllowsSafeRerun() {
        RecordingClient client = new RecordingClient();
        List<CompactionService.ConversationEntry> entries = List.of(
                CompactionService.ConversationEntry.toolCall("mcp_kompile_read", "call-read-1", "{\"file_path\":\"a.java\"}"),
                CompactionService.ConversationEntry.toolCall("grep", "call-grep-2", "{\"pattern\":\"foo\"}")
        );

        ConversationReplay.replay(client, null, entries);

        assertEquals(1, client.replayedResults.size());
        List<ToolCallResultInput> results = client.replayedResults.get(0);
        assertEquals(2, results.size());
        for (ToolCallResultInput r : results) {
            assertTrue(r.output.contains("[interrupted: outcome=unknown]"), r.output);
            assertTrue(r.output.contains("Read-only tool call"), r.output);
            assertTrue(r.output.contains("safe to re-run"), r.output);
        }
    }

    @Test
    void completedToolCallDoesNotEmitInterruptedPlaceholder() {
        RecordingClient client = new RecordingClient();
        List<CompactionService.ConversationEntry> entries = List.of(
                CompactionService.ConversationEntry.toolCall("edit", "call-edit-1", "{\"file_path\":\"x.java\"}"),
                CompactionService.ConversationEntry.toolResult("edit", "call-edit-1", "Applied edit")
        );

        ConversationReplay.replay(client, null, entries);

        assertEquals(1, client.replayedResults.size());
        assertEquals(1, client.replayedResults.get(0).size());
        assertEquals("Applied edit", client.replayedResults.get(0).get(0).output);
        assertFalse(client.replayedResults.get(0).get(0).isError);
    }

    @Test
    void unknownCustomToolDefaultsToSideEffectingWarning() {
        assertFalse(InterruptedToolOutcomeFormatter.isKnownReadOnlyTool("custom_billing_charge"));
        assertTrue(InterruptedToolOutcomeFormatter.isKnownReadOnlyTool("mcp__kompile__ask_graph_verify"));
        assertTrue(InterruptedToolOutcomeFormatter.isKnownReadOnlyTool("mcp_kompile_grep"));

        String msg = InterruptedToolOutcomeFormatter.formatInterruptedUnknownOutcome(
                "custom_billing_charge", "call-99", "ledger recovery");
        assertTrue(msg.contains("outcome=unknown"));
        assertTrue(msg.contains("call-99"));
        assertTrue(msg.contains("may have already executed side effects"));
        assertTrue(msg.contains("inspect current"));
    }

    @Test
    void confirmedPreDispatchCancellationExplicitlyStatesProof() {
        String msg = InterruptedToolOutcomeFormatter.formatConfirmedPreDispatchCancellation(
                "crawl_source", "user cancelled before worker entry");
        assertTrue(msg.contains("[cancelled: pre-dispatch]"));
        assertTrue(msg.contains("confirmed cancelled before execution started"));
        assertTrue(msg.contains("user cancelled before worker entry"));
    }
}
