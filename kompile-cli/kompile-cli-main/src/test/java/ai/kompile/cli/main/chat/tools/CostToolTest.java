/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.usage.UsageCostCommand;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code cost} MCP tool is a thin translation of structured params onto
 * {@link UsageCostCommand#reportFromArgs}. These tests pin that translation: each tool call must
 * produce the same report as the equivalent command-line arguments, reading the same (empty,
 * temp-home) journal. Equivalence is asserted against discrete args, so a wrong flag or a dropped
 * filter is caught precisely.
 */
@TemporaryUserHome
class CostToolTest {

    private static final String SID = "chat-session-abc";

    @TempDir
    Path projectDir;

    private ObjectMapper mapper;
    private CostTool tool;
    private ToolContext context;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        tool = new CostTool(mapper);
        AgentConfig agent = AgentConfig.builder("cost-test").enabledTools(Set.of("*")).build();
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        context = new ToolContext(SID, agent, permissions, projectDir, new ToolRegistry(mapper));
    }

    private ObjectNode params() {
        return mapper.createObjectNode();
    }

    private String run(ObjectNode params) throws Exception {
        return tool.execute(params, context).getOutput();
    }

    private String expected(List<String> args) {
        return UsageCostCommand.reportFromArgs(args, projectDir, UsageCostCommand.defaultConversations());
    }

    @Test
    void defaultsToTheCallingSessionAndItsSubagents() throws Exception {
        assertEquals(expected(List.of("--session", SID)), run(params()));
    }

    @Test
    void scopeAllDropsTheSessionFilter() throws Exception {
        assertEquals(expected(List.of()), run(params().put("scope", "all")));
    }

    @Test
    void explicitSessionIdOverridesTheCallingSession() throws Exception {
        assertEquals(expected(List.of("--session", "other-session")),
                run(params().put("session_id", "other-session")));
    }

    @Test
    void aDurationWindowMapsToSince() throws Exception {
        // Dollar text formats the range to the minute, so this is stable; the quota/JSON views below
        // embed full-nanosecond instants and are checked structurally instead.
        assertEquals(expected(List.of("--since", "7d")),
                run(params().put("scope", "all").put("window", "7d")));
    }

    @Test
    void quotaAndJsonSelectTheQuotaViewAndJsonOutput() throws Exception {
        ObjectNode p = params();
        p.put("scope", "all");
        p.put("window", "7d");
        p.put("quota", true);
        p.put("format", "json");
        String out = run(p).strip();
        assertTrue(out.startsWith("{"), "json format should produce a JSON object: " + out);
        // The quota view — not the dollar view — is the only one whose JSON carries the fitted-rates shape.
        assertTrue(out.contains("\"fitFrom\""), "quota=true should produce the quota report: " + out);
        assertTrue(out.contains("\"windows\""), out);
    }

    @Test
    void todayWindowBecomesAFromBound() throws Exception {
        assertEquals(expected(List.of("--from", "today", "--session", SID)),
                run(params().put("window", "today")));
    }

    @Test
    void anExplicitRangeIgnoresWindow() throws Exception {
        ObjectNode p = params();
        p.put("window", "7d");
        p.put("from", "2026-11-01");
        p.put("to", "2026-11-02");
        assertEquals(expected(List.of("--from", "2026-11-01", "--to", "2026-11-02", "--session", SID)), run(p));
    }

    @Test
    void roleGroupingAndValueFiltersMapInOrder() throws Exception {
        ObjectNode p = params();
        p.put("group_by", "agent");
        p.put("role", "subagents");
        p.put("agent", "claude");
        String out = run(p);
        assertEquals(expected(List.of("--session", SID, "--by", "agent", "--subagents", "--agent", "claude")), out);
        assertTrue(out.contains("subagents only"), out);
        assertTrue(out.contains("agent~claude"), out);
    }

    @Test
    void mainRoleExcludesSubagents() throws Exception {
        assertEquals(expected(List.of("--session", SID, "--main")),
                run(params().put("role", "main")));
    }

    @Test
    void anInvalidWindowReturnsTheUsageMessageNotAnException() throws Exception {
        String out = run(params().put("scope", "all").put("window", "nope"));
        assertTrue(out.contains("--since"), out);
        assertFalse(out.strip().startsWith("{"), out);
    }

    @Test
    void theToolIsReadOnly() {
        assertEquals("cost", tool.id());
        assertEquals("read", tool.permissionKey());
        assertEquals(McpToolAnnotations.READ_ONLY, tool.mcpAnnotations());
    }
}
