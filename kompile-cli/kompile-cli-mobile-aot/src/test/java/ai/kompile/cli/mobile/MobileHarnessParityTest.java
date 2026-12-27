/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.mobile;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end JVM parity test suite verifying every Web Harness feature family wired into
 * {@link MobileHarnessEngine}.
 */
class MobileHarnessParityTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    private JsonNode call(MobileHarnessEngine engine, String method, String paramsJson) throws Exception {
        return MAPPER.readTree(engine.callJson(method, paramsJson));
    }

    @Test
    void supportsSlashCommandsCapabilitiesCompactionAndSessionState() throws Exception {
        Path home = Files.createDirectories(temp.resolve("home-cmd"));
        Path work = Files.createDirectories(temp.resolve("work-cmd"));
        try (MobileHarnessEngine engine = new MobileHarnessEngine(home, work, "")) {
            JsonNode caps = call(engine, "chat.capabilities", "{}");
            assertTrue(caps.path("ok").asBoolean());
            assertTrue(caps.path("slashCommands").asBoolean());
            assertTrue(caps.path("commands").size() > 15);

            JsonNode stateSet = call(engine, "sessions.state_set",
                    "{\"sessionId\":\"sess-1\",\"planMode\":true,\"thinking\":\"high\"}");
            assertTrue(stateSet.path("ok").asBoolean());
            assertTrue(stateSet.path("planMode").asBoolean());
            assertEquals("high", stateSet.path("thinking").asText());

            JsonNode budget = call(engine, "chat.context_budget", "{\"sessionId\":\"sess-1\"}");
            assertTrue(budget.path("ok").asBoolean());
            assertTrue(budget.path("contextWindowTokens").asInt() > 0);

            JsonNode compact = call(engine, "chat.compact", "{\"sessionId\":\"sess-1\"}");
            assertTrue(compact.path("ok").asBoolean());
            assertTrue(compact.path("compacted").asBoolean());

            JsonNode cmd = call(engine, "command.execute",
                    "{\"sessionId\":\"sess-1\",\"command\":\"/todos\"}");
            assertTrue(cmd.path("ok").asBoolean());
        }
    }

    @Test
    void supportsSettingsFailoverSafetyEnforcersRemindersLoopsAndQueue() throws Exception {
        Path home = Files.createDirectories(temp.resolve("home-cfg"));
        Path work = Files.createDirectories(temp.resolve("work-cfg"));
        try (MobileHarnessEngine engine = new MobileHarnessEngine(home, work, "")) {
            // Subagent policy & failover
            JsonNode sub = call(engine, "settings.subagents_get", "{}");
            assertTrue(sub.path("ok").asBoolean());
            assertTrue(sub.path("subagents").has("maxConcurrent"));

            ObjectNode failoverReq = MAPPER.createObjectNode()
                    .put("target", "lead")
                    .put("sessionId", "sess-2")
                    .put("enabled", true);
            ArrayNode rungs = failoverReq.putArray("rungs");
            rungs.addObject().put("provider", "openai").put("model", "gpt-4o-mini");
            JsonNode failoverRes = call(engine, "settings.failover_set", MAPPER.writeValueAsString(failoverReq));
            assertTrue(failoverRes.path("ok").asBoolean(), failoverRes.toString());

            // Permissions & Hooks
            JsonNode perms = call(engine, "settings.permissions_get", "{\"sessionId\":\"sess-2\"}");
            assertTrue(perms.path("ok").asBoolean(), perms.toString());

            JsonNode hooks = call(engine, "settings.hooks_get", "{\"sessionId\":\"sess-2\"}");
            assertTrue(hooks.path("ok").asBoolean(), hooks.toString());

            // Process/Build Enforcers & AutoCompact
            JsonNode enfSave = call(engine, "settings.enforcers_set",
                    "{\"kind\":\"build\",\"enabled\":true,\"bannedPatterns\":[\"mvn deploy\"]}");
            assertTrue(enfSave.path("ok").asBoolean());
            assertEquals("mvn deploy", enfSave.path("build").path("bannedPatterns").get(0).asText());

            JsonNode acSet = call(engine, "settings.autocompact_set",
                    "{\"enabled\":true,\"threshold\":\"80%\",\"localMode\":\"tiered\"}");
            assertTrue(acSet.path("ok").asBoolean());
            assertEquals(0.80, acSet.path("autoCompact").path("threshold").asDouble(), 0.001);

            // Reminders
            JsonNode remAdd = call(engine, "reminders.add",
                    "{\"sessionId\":\"sess-2\",\"scope\":\"session\",\"text\":\"Always cite sources\"}");
            assertTrue(remAdd.path("ok").asBoolean());
            assertEquals(1, remAdd.path("sessionReminders").size());
            JsonNode remClear = call(engine, "reminders.clear",
                    "{\"sessionId\":\"sess-2\",\"scope\":\"session\"}");
            assertEquals(0, remClear.path("sessionReminders").size());

            // Scheduled loops
            JsonNode loopAdd = call(engine, "loops.add",
                    "{\"sessionId\":\"sess-2\",\"schedule\":\"15m\",\"prompt\":\"/status\"}");
            assertTrue(loopAdd.path("ok").asBoolean());
            String loopId = loopAdd.path("createdId").asText();
            assertFalse(loopId.isBlank());
            JsonNode loopPause = call(engine, "loops.pause",
                    "{\"sessionId\":\"sess-2\",\"id\":\"" + loopId + "\"}");
            assertTrue(loopPause.path("changed").asBoolean());
            JsonNode loopRm = call(engine, "loops.remove",
                    "{\"sessionId\":\"sess-2\",\"id\":\"" + loopId + "\"}");
            assertTrue(loopRm.path("changed").asBoolean());

            // Message queue
            JsonNode qAdd = call(engine, "queue.add",
                    "{\"sessionId\":\"sess-2\",\"content\":\"Follow up on metrics\"}");
            assertTrue(qAdd.path("ok").asBoolean());
            assertEquals(1, qAdd.path("items").size());
            JsonNode qClear = call(engine, "queue.clear", "{\"sessionId\":\"sess-2\"}");
            assertEquals(0, qClear.path("items").size());
        }
    }

    @Test
    void supportsInsightsTasksLogsIntegrationsChannelsAndStorageGc() throws Exception {
        Path home = Files.createDirectories(temp.resolve("home-ops"));
        Path work = Files.createDirectories(temp.resolve("work-ops"));
        try (MobileHarnessEngine engine = new MobileHarnessEngine(home, work, "")) {
            // Seed a mobile log file and a tmp artifact
            Path logsDir = Files.createDirectories(engine.kompileHome().resolve("logs/cli"));
            Files.writeString(logsDir.resolve("mobile-run.log"), "boot ok\nready\n", StandardCharsets.UTF_8);
            Path tmpDir = Files.createDirectories(engine.kompileHome().resolve("tmp"));
            Files.writeString(tmpDir.resolve("scratch.txt"), "temporary data", StandardCharsets.UTF_8);

            // Insights, Cost, Dashboard, Metrics
            JsonNode insights = call(engine, "insights.query", "{\"topic\":\"overview\",\"days\":7}");
            assertTrue(insights.path("ok").asBoolean(), insights.toString());
            JsonNode cost = call(engine, "insights.cost", "{\"period\":\"7d\"}");
            assertTrue(cost.path("ok").asBoolean());
            JsonNode dash = call(engine, "insights.dashboard", "{\"topic\":\"summary\"}");
            assertTrue(dash.path("ok").asBoolean());
            JsonNode metrics = call(engine, "metrics.summary", "{}");
            assertTrue(metrics.path("ok").asBoolean());

            // Tasks, Subagents & Logs
            JsonNode todos = call(engine, "tasks.todos", "{\"sessionId\":\"sess-3\"}");
            assertTrue(todos.path("ok").asBoolean());
            JsonNode progress = call(engine, "tasks.progress", "{\"sessionId\":\"sess-3\"}");
            assertTrue(progress.path("ok").asBoolean());
            JsonNode logs = call(engine, "logs.list", "{\"scope\":\"all\"}");
            assertTrue(logs.path("ok").asBoolean());
            assertTrue(logs.path("logs").size() >= 1);

            // Integrations & Channels (local fallback mode)
            JsonNode integ = call(engine, "integrations.status", "{}");
            assertTrue(integ.path("ok").asBoolean());
            JsonNode chProviders = call(engine, "channels.providers", "{}");
            assertTrue(chProviders.path("ok").asBoolean());
            assertTrue(chProviders.path("providers").size() >= 5);

            JsonNode chSave = call(engine, "channels.save",
                    "{\"name\":\"ops-tg\",\"provider\":\"telegram\",\"enabled\":true,\"defaultTarget\":\"@ops\"}");
            assertTrue(chSave.path("ok").asBoolean());
            assertEquals(1, chSave.path("connections").size());
            JsonNode chDisable = call(engine, "channels.disable", "{\"name\":\"ops-tg\"}");
            assertFalse(chDisable.path("connection").path("enabled").asBoolean());
            JsonNode chDel = call(engine, "channels.delete", "{\"name\":\"ops-tg\"}");
            assertTrue(chDel.path("removed").asBoolean());

            // Storage & GC
            JsonNode overview = call(engine, "storage.overview", "{}");
            assertTrue(overview.path("ok").asBoolean());
            assertTrue(overview.path("totalBytes").asLong() > 0);
            JsonNode browse = call(engine, "storage.browse", "{\"path\":\"\"}");
            assertTrue(browse.path("ok").asBoolean());
            assertTrue(browse.path("entries").size() >= 1);
            JsonNode gcReport = call(engine, "storage.gc", "{\"action\":\"report\",\"apply\":false}");
            assertTrue(gcReport.path("ok").asBoolean());
            JsonNode tmpClear = call(engine, "storage.tmp_clear", "{}");
            assertTrue(tmpClear.path("ok").asBoolean());
            assertTrue(tmpClear.path("reclaimedBytes").asLong() > 0);

            // Role CRUD + Skill expand
            JsonNode roleSave = call(engine, "roles.save",
                    "{\"name\":\"reviewer\",\"displayName\":\"Reviewer\",\"systemPrompt\":\"Be thorough.\"}");
            assertTrue(roleSave.path("ok").asBoolean());
            JsonNode roleDel = call(engine, "roles.delete", "{\"name\":\"reviewer\"}");
            assertTrue(roleDel.path("deleted").asBoolean());
        }
    }

    @Test
    void contextBudgetValidatesModelCeilingAndCompactionSummarizesWithDivider() throws Exception {
        Path home = Files.createDirectories(temp.resolve("home-compact"));
        Path work = Files.createDirectories(temp.resolve("work-compact"));
        try (MobileHarnessEngine engine = new MobileHarnessEngine(home, work, "")) {
            // Configure a known model so ModelContextResolver resolves its real ceiling (gpt-4o-mini = 128k).
            JsonNode cfgSet = call(engine, "config.set",
                    "{\"provider\":\"openai\",\"model\":\"gpt-4o-mini\"}");
            assertTrue(cfgSet.path("ok").asBoolean(), cfgSet.toString());

            JsonNode acGet = call(engine, "settings.autocompact_get", "{}");
            assertTrue(acGet.path("ok").asBoolean(), acGet.toString());
            int modelMax = acGet.path("autoCompact").path("modelMaxContextWindow").asInt();
            assertEquals(128_000, modelMax);

            // Reject below minimum, above model maximum, and maxOutput >= contextWindow
            JsonNode tooSmall = call(engine, "settings.autocompact_set", "{\"contextWindowTokens\":\"256\"}");
            assertFalse(tooSmall.path("ok").asBoolean());
            JsonNode tooLarge = call(engine, "settings.autocompact_set", "{\"contextWindowTokens\":\"500000\"}");
            assertFalse(tooLarge.path("ok").asBoolean());
            JsonNode outputTooBig = call(engine, "settings.autocompact_set",
                    "{\"contextWindowTokens\":\"32768\",\"maxOutputTokens\":\"32768\"}");
            assertFalse(outputTooBig.path("ok").asBoolean());

            // Accept valid custom context window & max output
            JsonNode valid = call(engine, "settings.autocompact_set",
                    "{\"contextWindowTokens\":\"32768\",\"maxOutputTokens\":\"4096\",\"threshold\":\"75%\"}");
            assertTrue(valid.path("ok").asBoolean(), valid.toString());
            assertEquals(32_768, valid.path("autoCompact").path("effectiveContextWindow").asInt());
            assertEquals(4_096, valid.path("autoCompact").path("effectiveMaxOutputTokens").asInt());

            // Seed a multi-turn transcript and verify budget + summarization compaction + persistent divider
            ai.kompile.cli.main.chat.ChatHistory hist = new ai.kompile.cli.main.chat.ChatHistory("sess-compact");
            hist.open("", "openai", false, work);
            String bigBlock = "Detailed architectural discussion about distributed consensus and storage. ".repeat(180);
            for (int i = 0; i < 6; i++) {
                hist.logUserMessage("Question #" + i + ": " + bigBlock);
                hist.logAssistantMessage("Answer #" + i + ": " + bigBlock, 0, 120L);
            }
            hist.close();

            JsonNode budgetBefore = call(engine, "chat.context_budget", "{\"sessionId\":\"sess-compact\"}");
            assertTrue(budgetBefore.path("ok").asBoolean());
            assertEquals(32_768, budgetBefore.path("contextWindowTokens").asInt());
            assertEquals(32_768, budgetBefore.path("maxTokens").asInt());
            assertEquals(128_000, budgetBefore.path("modelMaxContextWindow").asInt());
            assertTrue(budgetBefore.path("inputBudgetTokens").asInt() > 0);
            long usedBefore = budgetBefore.path("estimatedTokens").asLong();
            assertEquals(usedBefore, budgetBefore.path("usedTokens").asLong());
            assertTrue(usedBefore > 10_000L, "Expected sizable pre-compaction window, got " + usedBefore);

            JsonNode compacted = call(engine, "chat.compact", "{\"sessionId\":\"sess-compact\"}");
            assertTrue(compacted.path("ok").asBoolean(), compacted.toString());
            assertEquals("summary", compacted.path("strategy").asText());
            assertTrue(compacted.path("tokensAfter").asInt() < compacted.path("tokensBefore").asInt(),
                    "Expected compaction to shrink token count: " + compacted);
            assertFalse(compacted.path("summary").asText("").isBlank());

            // Budget after compaction reflects the smaller post-compaction window, not full pre-compaction file
            JsonNode budgetAfter = call(engine, "chat.context_budget", "{\"sessionId\":\"sess-compact\"}");
            assertTrue(budgetAfter.path("estimatedTokens").asLong() < usedBefore,
                    "Expected post-compaction budget to drop: before=" + usedBefore + " after=" + budgetAfter);

            // sessions.read preserves the persisted [compaction] divider
            JsonNode sessionRead = call(engine, "sessions.read", "{\"sessionId\":\"sess-compact\"}");
            assertTrue(sessionRead.path("ok").asBoolean());
            boolean foundDivider = false;
            for (JsonNode turn : sessionRead.path("turns")) {
                if ("compaction".equals(turn.path("role").asText())) {
                    foundDivider = true;
                    break;
                }
            }
            assertTrue(foundDivider, "Expected persisted compaction divider in sessions.read");
        }
    }
}
