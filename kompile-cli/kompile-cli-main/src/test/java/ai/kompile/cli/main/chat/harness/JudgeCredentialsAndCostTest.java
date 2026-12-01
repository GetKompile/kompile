/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness;

import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.exec.ChatSessionStateStore;
import ai.kompile.cli.main.chat.exec.WebChatInput;
import ai.kompile.cli.main.chat.exec.WebCommandResolver;
import ai.kompile.cli.main.chat.tools.CostTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.usage.UsageCostCommand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("java.lang.System.properties")
class JudgeCredentialsAndCostTest {

    private static final ObjectMapper OM = new ObjectMapper();

    @TempDir
    Path temp;

    private String originalHome;
    private String originalKompileHome;
    private String originalDir;

    @BeforeEach
    void isolateHome() throws Exception {
        originalHome = System.getProperty("user.home");
        originalKompileHome = System.getProperty("kompile.home");
        originalDir = System.getProperty("user.dir");
        Path home = Files.createDirectories(temp.resolve("home"));
        Path kompileHome = Files.createDirectories(home.resolve(".kompile"));
        System.setProperty("user.home", home.toString());
        System.setProperty("kompile.home", kompileHome.toString());
        System.setProperty("user.dir", temp.toString());
    }

    @AfterEach
    void restoreHome() {
        restoreProp("user.home", originalHome);
        restoreProp("kompile.home", originalKompileHome);
        restoreProp("user.dir", originalDir);
    }

    private static void restoreProp(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    @Test
    void judgeInheritsLiveCredentialPinWithoutFreezingSecrets() throws Exception {
        CredentialStore store = CredentialStore.create();
        store.putApiKey("openai", "stale-default", "sk-old-default", true);
        store.putApiKey("openai", "work-acct", "sk-work-v1", false);

        ChatConfig main = new ChatConfig("openai", null, "gpt-5.4-mini", null);
        main.setAuthenticationScope("session");
        main.setAuthenticationMethod("api-key");
        main.setCredentialName("work-acct");

        try (DirectLlmClient judge = JudgeBackendFactory.createDirectJudgeClient(
                main, null, null, "gpt-5.4-mini", null, "low", OM, temp)) {
            assertNotNull(judge);
            ChatConfig judgeCfg = judge.getChatConfig();
            assertEquals("work-acct", judgeCfg.getCredentialName(),
                    "Judge must keep the session's pinned credential name rather than falling back to stale default");
            assertNull(judgeCfg.getInlineApiKey(),
                    "Judge must not freeze a CredentialStore secret inline");
            assertEquals("sk-work-v1", judgeCfg.resolveRequestAuth().token());
            assertTrue(judgeCfg.describeAuthRoute().contains("work-acct"), judgeCfg.describeAuthRoute());

            // Rotate credential in auth.json; judge must see the new token live without rebuilding.
            store.putApiKey("openai", "work-acct", "sk-work-v2", false);
            assertEquals("sk-work-v2", judgeCfg.resolveRequestAuth().token());
        }

        // Verify raised default deadlines prevent premature 15s cutoffs.
        HarnessConfig defaults = new HarnessConfig();
        assertEquals(45_000, defaults.getJudgeDeadlineMs());
        assertEquals(60_000, defaults.getJudgeProcessDeadlineMs());
    }

    @Test
    void resilientJudgeRefreshesOnceOnAuthErrorAndTracksHealthCounters() throws Exception {
        AtomicBoolean refreshed = new AtomicBoolean(false);
        AtomicInteger attempts = new AtomicInteger(0);
        JudgeBackend flakyAuth = new JudgeBackend() {
            @Override
            public String generate(String userPrompt, String systemPrompt) {
                attempts.incrementAndGet();
                return refreshed.get()
                        ? "{\"compliant\":true}"
                        : "[Anthropic API error 401: invalid_api_key — token has expired]";
            }

            @Override public boolean isAvailable() { return true; }
            @Override public String describe() { return "stub-auth"; }
        };

        ResilientJudgeBackend resilient = new ResilientJudgeBackend(flakyAuth, List.of(), 5_000, 30_000);
        resilient.setAuthRefreshHook(() -> refreshed.set(true));
        try {
            String out = resilient.generate("u", "s");
            assertEquals("{\"compliant\":true}", out);
            assertEquals(2, attempts.get(), "Should retry once after refreshing credentials");
            ResilientJudgeBackend.HealthSnapshot h = resilient.healthSnapshot();
            assertEquals(1, h.calls());
            assertEquals(1, h.successes());
            assertEquals(0, h.authFailures());
        } finally {
            resilient.close();
        }

        // Unrecoverable auth failure is classified distinctly as AUTH (not silent timeout).
        JudgeBackend permanentlyExpired = new JudgeBackend() {
            @Override
            public String generate(String userPrompt, String systemPrompt) {
                return "[OpenAI API error 401: Unauthorized — expired token]";
            }
            @Override public boolean isAvailable() { return true; }
            @Override public String describe() { return "stub-expired"; }
        };
        ResilientJudgeBackend failedAuth = new ResilientJudgeBackend(permanentlyExpired, List.of(), 5_000, 30_000);
        try {
            String err = failedAuth.generate("u", "s");
            assertTrue(ResilientJudgeBackend.isAuthError(err));
            ResilientJudgeBackend.HealthSnapshot h = failedAuth.healthSnapshot();
            assertEquals(1, h.authFailures());
            assertEquals("AUTH", h.lastErrorKind());
        } finally {
            failedAuth.close();
        }
    }

    @Test
    void judgeUsageJournalsSeparatelyAndRendersDedicatedCostBreakdown() throws Exception {
        Path conversations = Files.createDirectories(
                Path.of(System.getProperty("kompile.home")).resolve("conversations"));
        String parentId = "sess-judge-cost-1";
        Instant now = Instant.now();

        // 1. Main chat usage entry
        ChatSessionMetrics mainMetrics = new ChatSessionMetrics(parentId);
        mainMetrics.setAgentName("coder");
        mainMetrics.setProvider("openai");
        mainMetrics.setModel("gpt-5.4");
        mainMetrics.enableUsageJournal(TokenUsageJournal.pathFor(conversations, parentId), temp);
        mainMetrics.beginUsageTurn("Fix the judge credentials");
        mainMetrics.recordTokenUsage(10_000, 2_000, 0, 0);

        // 2. Subagent usage entry
        TokenUsageJournal.append(
                TokenUsageJournal.pathFor(conversations, "sub-worker-1"),
                new TokenUsageJournal.Entry(
                        now, "sub-worker-1", temp.toString(), "researcher",
                        "openai", "gpt-5.4-mini", 5_000, 1_000, 0, 0,
                        parentId, 1200,
                        TokenUsageJournal.Detail.of(0, 0, TokenUsageJournal.Detail.SOURCE_KOMPILE)));

        // 3. Two judge lane usage entries (enforcer + direction)
        ChatSessionMetrics enforcerMetrics = new ChatSessionMetrics("enforcer-lane-1");
        enforcerMetrics.setAgentName("Judge (enforcer)");
        enforcerMetrics.setProvider("openai");
        enforcerMetrics.setModel("gpt-5.4-mini");
        enforcerMetrics.enableChildUsageJournal(
                TokenUsageJournal.judgePathFor(conversations, parentId),
                temp, parentId, TokenUsageJournal.Detail.QUERY_SOURCE_JUDGE + ":enforcer",
                mainMetrics::currentUsageTurn);
        enforcerMetrics.recordTokenUsage(3_000, 400, 1_000, 0);
        enforcerMetrics.recordJudgeCall();

        ChatSessionMetrics directionMetrics = new ChatSessionMetrics("direction-lane-1");
        directionMetrics.setAgentName("Judge (direction)");
        directionMetrics.setProvider("openai");
        directionMetrics.setModel("gpt-5.4-mini");
        directionMetrics.enableChildUsageJournal(
                TokenUsageJournal.judgePathFor(conversations, parentId),
                temp, parentId, TokenUsageJournal.Detail.QUERY_SOURCE_JUDGE + ":direction",
                mainMetrics::currentUsageTurn);
        directionMetrics.recordTokenUsage(2_000, 300, 0, 0);
        directionMetrics.recordJudgeCall();

        // Verify TokenUsageJournal cleanly separates judge vs subagent vs main.
        TokenUsageJournal.Scan scan = TokenUsageJournal.read(
                conversations, temp.toString(), now.minusSeconds(60), now.plusSeconds(60));
        assertEquals(4, scan.entries().size());
        assertEquals(2, scan.entries().stream().filter(TokenUsageJournal.Entry::judge).count());
        assertEquals(1, scan.entries().stream().filter(TokenUsageJournal.Entry::subagent).count());
        assertEquals(1, scan.entries().stream().filter(e -> !e.judge() && !e.subagent()).count());

        // Full /cost report shows both Subagent requests and Judge requests + └ judge roll-up.
        String fullReport = UsageCostCommand.chatReport("session", temp, parentId);
        assertTrue(fullReport.contains("Subagent requests"), fullReport);
        assertTrue(fullReport.contains("Judge requests"), fullReport);
        assertTrue(fullReport.contains("└ judge (2 calls)"), fullReport);

        // /judge cost isolates judge-only requests with JSON breakdown.
        String judgeJsonText = UsageCostCommand.judgeChatReport("agents --json", temp, parentId);
        JsonNode judgeJson = OM.readTree(judgeJsonText);
        assertEquals(2, judgeJson.path("totals").path("requests").asInt());
        assertEquals(2, judgeJson.path("judge").path("requests").asInt());
        assertEquals(2, judgeJson.path("rows").size(), "Should split Judge (enforcer) and Judge (direction)");

        // CostTool role=judge returns judge-only breakdown.
        CostTool costTool = new CostTool(OM);
        ObjectNode toolParams = OM.createObjectNode()
                .put("role", "judge")
                .put("session_id", parentId)
                .put("format", "json");
        ToolResult toolRes = costTool.execute(toolParams, new ToolContext(parentId, null, null, temp, null));
        assertFalse(toolRes.isError(), toolRes.getOutput());
        JsonNode toolJson = OM.readTree(toolRes.getOutput());
        assertEquals(2, toolJson.path("totals").path("requests").asInt());

        // WebCommandResolver resolves /judge cost directly as COMPLETED.
        WebCommandResolver.Resolution webRes = WebCommandResolver.resolve(
                new WebChatInput(WebChatInput.VERSION, "/judge cost", "", parentId),
                temp, (ChatSessionStateStore) null);
        assertEquals(WebCommandResolver.Status.COMPLETED, webRes.status());
        assertTrue(webRes.text().contains("Filter: judge only"), webRes.text());
        assertTrue(webRes.text().contains("Judge requests"), webRes.text());
    }
}
