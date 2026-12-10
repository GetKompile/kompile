/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.app.services.diffindex.ConversationTitleResolver;
import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DiffIndexToolConversationSearchTest {

    @TempDir
    Path workDir;

    @Test
    void localDiffIndexToolSearchesByTitleAndPartialUuidAndShowsTitle() throws Exception {
        String uuid = "c0ffee12-3456-4789-abcd-ef0123456789";
        ChatSourceAdapter adapter = new ChatSourceAdapter() {
            @Override public String id() { return "kompile"; }
            @Override public String displayName() { return "Kompile"; }
            @Override public SourceInfo discover() { return new SourceInfo("kompile", "Kompile", "/tmp", 1, true, null); }
            @Override public List<ChatSessionSummary> list() {
                return List.of(new ChatSessionSummary(uuid, "kompile", "Add Graph Reasoning Cache", "claude", 5, 1000L));
            }
            @Override public List<ChatTurn> readTurns(String sessionId) { return List.of(); }
            @Override public String resolveTitle(String sessionId) {
                return uuid.equals(sessionId) ? "Add Graph Reasoning Cache" : sessionId;
            }
        };

        DiffIndexService service = new DiffIndexService(workDir.resolve("idx"));
        service.setTitleResolver(new ConversationTitleResolver(() -> ChatSourceRegistry.of(List.of(adapter))));
        service.init();
        service.upsertEntries(List.of(
                DiffIndexEntry.builder()
                        .id("ed-1").agent("claude").source("kompile").sessionId(uuid)
                        .projectDirectory(workDir.toString()).filePath("src/Cache.java")
                        .toolName("edit").diffType("edit").oldString("a").newString("b")
                        .timestamp("2026-12-08T12:00:00Z").linesAdded(3).linesRemoved(1)
                        .build()
        ));

        ObjectMapper om = new ObjectMapper();
        DiffIndexTool tool = new DiffIndexTool(om, new DiffIndexTool.LocalBackendGateway(om, service));
        AgentConfig agent = AgentConfig.builder("coder").enabledTools(Set.of("*")).build();
        ToolContext ctx = new ToolContext("test", agent, new PermissionService(), workDir, new ToolRegistry(om));

        // Search by conversation title
        ObjectNode byTitle = om.createObjectNode();
        byTitle.put("action", "search");
        byTitle.put("conversation", "Graph Reasoning");
        ToolResult resTitle = tool.execute(byTitle, ctx);
        assertFalse(resTitle.isError(), resTitle.getOutput());
        assertTrue(resTitle.getOutput().contains("conversation title: Add Graph Reasoning Cache"), resTitle.getOutput());
        assertTrue(resTitle.getOutput().contains("session: " + uuid), resTitle.getOutput());

        // Search by partial UUID
        ObjectNode byUuid = om.createObjectNode();
        byUuid.put("action", "search");
        byUuid.put("conversation", "c0ffee12");
        ToolResult resUuid = tool.execute(byUuid, ctx);
        assertFalse(resUuid.isError(), resUuid.getOutput());
        assertTrue(resUuid.getOutput().contains("Add Graph Reasoning Cache"), resUuid.getOutput());

        // Sessions action filtered by title
        ObjectNode sessionsReq = om.createObjectNode();
        sessionsReq.put("action", "sessions");
        sessionsReq.put("conversation", "Reasoning Cache");
        ToolResult resSessions = tool.execute(sessionsReq, ctx);
        assertFalse(resSessions.isError(), resSessions.getOutput());
        assertTrue(resSessions.getOutput().contains("Add Graph Reasoning Cache"), resSessions.getOutput());
        assertTrue(resSessions.getOutput().contains(uuid), resSessions.getOutput());
    }
}
