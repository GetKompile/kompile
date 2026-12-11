/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.kclaw.gateway.integration;

import ai.kompile.channel.api.ChannelType;
import ai.kompile.gateway.core.model.AgentRequest;
import ai.kompile.gateway.core.service.SessionService;
import ai.kompile.kclaw.task.KompileCliRunner;
import ai.kompile.react.model.ReActMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KompileCliChannelExecutorTest {

    @TempDir
    Path tempDir;

    @Test
    void rendersPersistedHistoryAndPassesModelAgentAndSessionOptions() {
        KompileCliRunner runner = mock(KompileCliRunner.class);
        SessionService sessions = mock(SessionService.class);
        when(sessions.loadSession("slack:U1")).thenReturn(List.of(
                ReActMessage.user("first question"),
                ReActMessage.assistant("first answer")));
        when(runner.runWithOptions(any(), any(KompileCliRunner.RunOptions.class)))
                .thenReturn(new KompileCliRunner.Result(true, "second answer", null));
        KompileCliChannelExecutor executor = new KompileCliChannelExecutor(runner, sessions);

        var response = executor.execute(AgentRequest.builder()
                .agentId("jarvis")
                .sessionKey("slack:U1")
                .message("second question")
                .metadata(Map.of("model", "claude-sonnet"))
                .build());

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<KompileCliRunner.RunOptions> options =
                ArgumentCaptor.forClass(KompileCliRunner.RunOptions.class);
        verify(runner).runWithOptions(prompt.capture(), options.capture());
        assertTrue(prompt.getValue().contains("User: first question"));
        assertTrue(prompt.getValue().contains("Assistant: first answer"));
        assertTrue(prompt.getValue().endsWith("User: second question"));
        assertEquals("claude-sonnet", options.getValue().model());
        assertEquals("jarvis", options.getValue().agentName());
        assertNotNull(options.getValue().sessionId());
        assertTrue(options.getValue().sessionId().matches("channel-[0-9a-f]{24}"));
        assertTrue(options.getValue().resume());
        assertTrue(response.isSuccess());
        verify(sessions, times(2)).appendMessage(eq("slack:U1"), any(ReActMessage.class));
    }

    @Test
    void userSessionsChannelCreatesAndReusesNamedHarnessSession() throws Exception {
        KompileCliRunner runner = mock(KompileCliRunner.class);
        SessionService sessions = mock(SessionService.class);
        when(sessions.loadSession("slack-team:user:alice")).thenReturn(List.of());
        when(runner.runWithOptions(any(), any(KompileCliRunner.RunOptions.class)))
                .thenReturn(new KompileCliRunner.Result(true, "hello alice", null));

        KompileCliChannelExecutor executor = new KompileCliChannelExecutor(runner, sessions, tempDir);
        var response = executor.execute(AgentRequest.builder()
                .agentId("coder")
                .sessionKey("slack-team:user:alice")
                .message("check build")
                .metadata(Map.of(
                        "connectionName", "slack-team",
                        "channelType", ChannelType.USER_SESSIONS.name(),
                        "userId", "U42",
                        "userName", "alice"))
                .build());

        assertTrue(response.isSuccess());
        ArgumentCaptor<KompileCliRunner.RunOptions> options =
                ArgumentCaptor.forClass(KompileCliRunner.RunOptions.class);
        verify(runner).runWithOptions(eq("[slack-team:alice] check build"), options.capture());
        assertEquals("channel-slack-team-alice", options.getValue().sessionId());
        assertFalse(options.getValue().resume());
        Path titleFile = tempDir.resolve("channel-slack-team-alice.txt.title");
        assertTrue(Files.isRegularFile(titleFile));
        assertEquals("alice (slack-team)", Files.readString(titleFile, StandardCharsets.UTF_8).trim());
    }
}
