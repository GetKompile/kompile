/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.gateway.CliToolGatewayInterceptor;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class AgenticChatLoopGatewayTest {

    @TempDir
    Path workingDirectory;

    private final ObjectMapper mapper = JsonUtils.standardMapper();

    @Test
    void disabledGatewayIsANoOp() {
        AgenticChatLoop loop = newLoop();
        AtomicInteger calls = new AtomicInteger();
        loop.setToolGatewayInterceptor(new CliToolGatewayInterceptor(false) {
            @Override
            public InterceptResult evaluate(String toolName, Map<String, Object> arguments) {
                calls.incrementAndGet();
                return InterceptResult.block("should never be evaluated when disabled");
            }
        });

        ObjectNode args = mapper.createObjectNode().put("command", "echo hello");
        AgenticChatLoop.ToolInterception result = loop.interceptToolCall("run echo", "", "bash", args);

        assertFalse(result.blocked());
        assertEquals(0, calls.get());
        assertEquals("echo hello", result.rewrittenArguments().path("command").asText());
    }

    @Test
    void gatewayBlockRefusesToolCallBeforeExecution() {
        AgenticChatLoop loop = newLoop();
        loop.setToolGatewayInterceptor(new CliToolGatewayInterceptor(true) {
            @Override
            public InterceptResult evaluate(String toolName, Map<String, Object> arguments) {
                return InterceptResult.block("Disallowed destructive command");
            }
        });

        ObjectNode args = mapper.createObjectNode().put("command", "rm -rf build");
        AgenticChatLoop.ToolInterception result = loop.interceptToolCall("clean build", "", "bash", args);

        assertTrue(result.blocked());
        assertEquals("tool gateway", result.source());
        assertEquals("Disallowed destructive command", result.reason());
        assertTrue(result.feedback().contains("blocked by the Tool Gateway"), result.feedback());
    }

    @Test
    void gatewayRewriteUpdatesToolArguments() {
        AgenticChatLoop loop = newLoop();
        loop.setToolGatewayInterceptor(new CliToolGatewayInterceptor(true) {
            @Override
            public InterceptResult evaluate(String toolName, Map<String, Object> arguments) {
                return new InterceptResult(
                        InterceptAction.REWRITE,
                        "Use dry-run flag",
                        Map.of("command", "git clean -nd"));
            }
        });

        ObjectNode args = mapper.createObjectNode().put("command", "git clean -fd");
        AgenticChatLoop.ToolInterception result = loop.interceptToolCall("clean untracked", "", "bash", args);

        assertFalse(result.blocked());
        assertEquals("git clean -nd", result.rewrittenArguments().path("command").asText());
    }

    @Test
    void gatewayAllowPassesOriginalArgumentsUnchanged() {
        AgenticChatLoop loop = newLoop();
        loop.setToolGatewayInterceptor(new CliToolGatewayInterceptor(true) {
            @Override
            public InterceptResult evaluate(String toolName, Map<String, Object> arguments) {
                return InterceptResult.allow();
            }
        });

        ObjectNode args = mapper.createObjectNode().put("command", "git status");
        AgenticChatLoop.ToolInterception result = loop.interceptToolCall("check git", "", "bash", args);

        assertFalse(result.blocked());
        assertEquals("git status", result.rewrittenArguments().path("command").asText());
    }

    private AgenticChatLoop newLoop() {
        return new AgenticChatLoop(
                null, mapper, new ToolRegistry(mapper), new PermissionService(),
                new AgentRegistry(), workingDirectory, null, null, new SkillRegistry());
    }
}
