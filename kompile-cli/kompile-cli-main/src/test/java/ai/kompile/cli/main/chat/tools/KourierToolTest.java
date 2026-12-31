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

import ai.kompile.cli.common.kourier.KourierScheduleRunner;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KourierToolTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void createsRecurringTaskWithDedicatedChatRunsNowAndManagesLifecycle(@TempDir Path tmp) throws Exception {
        List<String> executedPrompts = new ArrayList<>();
        try (KourierScheduleRunner runner = new KourierScheduleRunner(
                tmp, null, null, null,
                req -> {
                    executedPrompts.add(req.sessionId() + ":" + req.model() + ":" + req.prompt());
                    return new KourierScheduleRunner.HeadlessTurnResult(
                            true, 0, "Fetched morning market & repo metrics.", null);
                })) {
            KourierTool tool = new KourierTool(null, tmp, runner);
            PermissionService perms = new PermissionService();
            perms.setAutoApproveAll(true);
            ToolContext ctx = new ToolContext("agent-session-42", null, perms, tmp, null);

            // 1. Create recurring morning data-pull task without targetSessionId -> dedicated persistent chat
            ObjectNode createReq = MAPPER.createObjectNode()
                    .put("action", "create_recurring_task")
                    .put("title", "Morning Metrics Pull")
                    .put("schedule", "0 8 * * *")
                    .put("timezone", "UTC")
                    .put("provider", "anthropic")
                    .put("model", "claude-haiku-4-5")
                    .put("agent", "researcher")
                    .put("prompt", "Pull overnight GitHub issues and benchmark metrics");
            ToolResult createRes = tool.execute(createReq, ctx);
            assertFalse(createRes.isError(), createRes.getOutput());

            JsonNode createdJson = MAPPER.readTree(createRes.getOutput());
            assertTrue(createdJson.path("ok").asBoolean());
            assertTrue(createdJson.path("dedicatedChat").asBoolean());
            String taskId = createdJson.path("schedule").path("id").asText();
            String dedicatedSid = createdJson.path("schedule").path("targetSessionId").asText();
            assertFalse(taskId.isBlank());
            assertTrue(dedicatedSid.startsWith("kourier-"));
            assertEquals("RUN_PROMPT", createdJson.path("schedule").path("actionMode").asText());
            assertEquals("CRON", createdJson.path("schedule").path("scheduleType").asText());
            assertEquals("claude-haiku-4-5", createdJson.path("schedule").path("model").asText());
            assertEquals("anthropic", createdJson.path("schedule").path("provider").asText());

            // 2. Create reminder bound to current chat via targetSessionId='current'
            ObjectNode remReq = MAPPER.createObjectNode()
                    .put("action", "create_reminder")
                    .put("title", "Check PR comments")
                    .put("dueAt", "2026-12-30T10:00:00Z")
                    .put("targetSessionId", "current")
                    .put("prompt", "Review pending comments");
            ToolResult remRes = tool.execute(remReq, ctx);
            assertFalse(remRes.isError(), remRes.getOutput());
            JsonNode remJson = MAPPER.readTree(remRes.getOutput());
            assertEquals("agent-session-42", remJson.path("schedule").path("targetSessionId").asText());

            // 3. List schedules -> both present
            ToolResult listRes = tool.execute(MAPPER.createObjectNode().put("action", "list_schedules"), ctx);
            assertFalse(listRes.isError(), listRes.getOutput());
            assertEquals(2, MAPPER.readTree(listRes.getOutput()).path("count").asInt());

            // 4. Run recurring task now synchronously -> wakes dedicated chat & records outcome
            ToolResult runRes = tool.execute(MAPPER.createObjectNode()
                    .put("action", "run_now")
                    .put("id", taskId)
                    .put("wait", true), ctx);
            assertFalse(runRes.isError(), runRes.getOutput());
            JsonNode runJson = MAPPER.readTree(runRes.getOutput());
            assertEquals(1, runJson.path("schedule").path("fireCount").asInt());
            assertTrue(runJson.path("schedule").path("lastOutcomeSummary").asText().contains("Fetched morning market"));
            assertEquals(1, executedPrompts.size());
            assertTrue(executedPrompts.get(0).startsWith(dedicatedSid + ":"));

            // 5. List runs
            ToolResult runsRes = tool.execute(MAPPER.createObjectNode().put("action", "list_runs"), ctx);
            assertFalse(runsRes.isError(), runsRes.getOutput());
            assertEquals(1, MAPPER.readTree(runsRes.getOutput()).path("count").asInt());

            // 6. Pause, resume, delete
            assertEquals("PAUSED", MAPPER.readTree(tool.execute(
                    MAPPER.createObjectNode().put("action", "pause").put("id", taskId), ctx).getOutput())
                    .path("schedule").path("status").asText());
            assertEquals("ACTIVE", MAPPER.readTree(tool.execute(
                    MAPPER.createObjectNode().put("action", "resume").put("id", taskId), ctx).getOutput())
                    .path("schedule").path("status").asText());
            assertTrue(MAPPER.readTree(tool.execute(
                    MAPPER.createObjectNode().put("action", "delete").put("id", taskId), ctx).getOutput())
                    .path("deleted").asBoolean());
        }
    }

    @Test
    void peerToolExposesKourierActionsInSchema() {
        PeerTool peerTool = new PeerTool(null);
        JsonNode actionEnum = peerTool.parameterSchema().path("properties").path("action").path("enum");
        List<String> actions = new ArrayList<>();
        actionEnum.forEach(n -> actions.add(n.asText()));
        assertTrue(actions.contains("kourier_snapshot"));
        assertTrue(actions.contains("kourier_schedule_upsert"));
        assertTrue(actions.contains("kourier_schedule_action"));
        assertTrue(actions.contains("kourier_inbox_ack"));
        assertTrue(actions.contains("kourier_session_prompt"));
    }

    @Test
    void channelToolEnrichesKourierOutboundMessageWithTitlePeerAndReplyLink(@TempDir Path tmp) throws Exception {
        java.nio.file.Path convDir = tmp.resolve("conversations");
        java.nio.file.Files.createDirectories(convDir);
        java.nio.file.Files.writeString(convDir.resolve("kourier-ksc-abc12345.txt"),
                "Started: 2026-12-29T07:30:00Z\nAgent: kourier\nCWD: " + tmp + "\n"
                        + "[title] Morning Knowledge Graphs Watch\n\n");
        java.nio.file.Path certs = tmp.resolve("certs");
        java.nio.file.Files.createDirectories(certs);
        java.nio.file.Files.writeString(certs.resolve("kompile-web.p12"), "cert");

        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        ToolContext ctx = new ToolContext("kourier-ksc-abc12345", null, perms, tmp, null);

        ai.kompile.channel.api.ChannelTestRequest enriched = ChannelTool.enrichOutboundDelivery(
                "user@example.com",
                null,
                "# Daily Digest\n\nTop 3 updates today.",
                ctx,
                tmp);

        assertNotNull(enriched.subject());
        assertTrue(enriched.subject().contains("Morning Knowledge Graphs Watch"), enriched.subject());
        assertTrue(enriched.subject().contains("Kourier"), enriched.subject());
        assertTrue(enriched.message().contains("**Host:**"), enriched.message());
        assertTrue(enriched.message().contains("Morning Knowledge Graphs Watch (`kourier-ksc-abc12345`)"), enriched.message());
        assertTrue(enriched.message().contains("[Open in Kompile Web Harness]("), enriched.message());
        assertTrue(enriched.message().contains("/#/chat?autoConnect=1&peer=local&source=kompile&sessionId=kourier-ksc-abc12345"),
                enriched.message());
    }

    @Test
    void listChatsPreservesPeerAndSessionIdAndListRunsFiltersByScheduleId(@TempDir Path tmp) throws Exception {
        java.nio.file.Path convDir = tmp.resolve("conversations");
        java.nio.file.Files.createDirectories(convDir);
        java.nio.file.Files.writeString(convDir.resolve("sess-alpha-1.txt"),
                "Started: 2026-12-31T07:30:00Z\nAgent: coder\nCWD: " + tmp + "\n"
                        + "[title] Elthoria Bot Bridge\n\n> hello\n\nDone.\n");

        try (KourierScheduleRunner runner = new KourierScheduleRunner(
                tmp, null, null, null,
                req -> new KourierScheduleRunner.HeadlessTurnResult(true, 0, "ok " + req.scheduleId(), null))) {
            KourierTool tool = new KourierTool(null, tmp, runner);
            PermissionService perms = new PermissionService();
            perms.setAutoApproveAll(true);
            ToolContext ctx = new ToolContext("caller-1", null, perms, tmp, null);

            // list_chats must put peer="local" and sessionId="sess-alpha-1" (not swapped!)
            ToolResult chatsRes = tool.execute(MAPPER.createObjectNode()
                    .put("action", "list_chats")
                    .put("query", "sess-alpha-1"), ctx);
            assertFalse(chatsRes.isError(), chatsRes.getOutput());
            JsonNode chatsJson = MAPPER.readTree(chatsRes.getOutput());
            assertEquals("local", chatsJson.path("peer").asText());
            assertEquals(1, chatsJson.path("count").asInt(), chatsRes.getOutput());
            JsonNode chat = chatsJson.path("chats").get(0);
            assertEquals("local", chat.path("peer").asText());
            assertEquals("sess-alpha-1", chat.path("sessionId").asText());

            // Create and run two schedules, then verify list_runs filters by id
            String idA = MAPPER.readTree(tool.execute(MAPPER.createObjectNode()
                    .put("action", "create_reminder").put("title", "Job A")
                    .put("dueAt", "2026-12-31T10:00:00Z").put("prompt", "Run A"), ctx).getOutput())
                    .path("schedule").path("id").asText();
            String idB = MAPPER.readTree(tool.execute(MAPPER.createObjectNode()
                    .put("action", "create_reminder").put("title", "Job B")
                    .put("dueAt", "2026-12-31T10:05:00Z").put("prompt", "Run B"), ctx).getOutput())
                    .path("schedule").path("id").asText();
            assertFalse(tool.execute(MAPPER.createObjectNode().put("action", "run_now").put("id", idA).put("wait", true), ctx).isError());
            assertFalse(tool.execute(MAPPER.createObjectNode().put("action", "run_now").put("id", idB).put("wait", true), ctx).isError());

            JsonNode allRuns = MAPPER.readTree(tool.execute(MAPPER.createObjectNode().put("action", "list_runs"), ctx).getOutput());
            assertEquals(2, allRuns.path("count").asInt());

            JsonNode filteredRuns = MAPPER.readTree(tool.execute(MAPPER.createObjectNode()
                    .put("action", "list_runs").put("id", idA), ctx).getOutput());
            assertEquals(1, filteredRuns.path("count").asInt(), filteredRuns.toPrettyString());
            assertEquals(idA, filteredRuns.path("runs").get(0).path("scheduleId").asText());
        }
    }

    @Test
    void peerToolSurfacesPeerRejectedErrorInsteadOfGenericMessage(@TempDir Path tmp) throws Exception {
        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        ToolContext ctx = new ToolContext("caller-2", null, perms, tmp, null);

        PeerTool rejectedTool = new PeerTool(null, tmp, (svc, params) -> {
            throw new ai.kompile.cli.main.sync.SyncProtocol.PeerRejectedException(
                    "kourier_session_prompt", "Target session 'abc' has no live interactive inbox listener.");
        });
        ToolResult res = rejectedTool.execute(MAPPER.createObjectNode()
                .put("action", "kourier_session_prompt")
                .put("peer", "fedora")
                .put("sessionId", "abc")
                .put("prompt", "hi"), ctx);
        assertTrue(res.isError());
        assertTrue(res.getOutput().contains("Target session 'abc' has no live interactive inbox listener."), res.getOutput());
        assertFalse(res.getOutput().contains("check pairing, listener configuration"), res.getOutput());

        PeerTool genericIoTool = new PeerTool(null, tmp, (svc, params) -> {
            throw new java.io.IOException("raw socket error with secret=xyz");
        });
        ToolResult genericRes = genericIoTool.execute(MAPPER.createObjectNode()
                .put("action", "status").put("peer", "fedora"), ctx);
        assertTrue(genericRes.isError());
        assertTrue(genericRes.getOutput().contains("check pairing, listener configuration"), genericRes.getOutput());
        assertFalse(genericRes.getOutput().contains("secret=xyz"), genericRes.getOutput());
    }
}
