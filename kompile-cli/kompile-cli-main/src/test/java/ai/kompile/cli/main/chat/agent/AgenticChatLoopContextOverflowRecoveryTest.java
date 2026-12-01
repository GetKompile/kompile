/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatCompleter;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.config.ChatConfig;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.context.ConversationLedger;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.CompactionService;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class AgenticChatLoopContextOverflowRecoveryTest {

    @TempDir
    Path workingDirectory;
    private String previousUserHome;

    @BeforeEach
    void isolateKompileHome() {
        previousUserHome = System.getProperty("user.home");
        System.setProperty("user.home", workingDirectory.toString());
    }

    @AfterEach
    void restoreUserHome() {
        ChatCompleter.setTranscriptBlockOutput(null);
        if (previousUserHome == null) System.clearProperty("user.home");
        else System.setProperty("user.home", previousUserHome);
    }

    @Test
    void replaySafeOverflowCompactsAndRetriesTheExactLogicalRequestOnce() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = new ScriptedClient(mapper, Scenario.FIRST_OVERFLOW);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "overflow-user-" + UUID.randomUUID();
        seedOldHistory(loop, session);
        client.replayedMessages.clear();
        List<String> notices = captureNotices(loop);

        loop.setReminderManager(ReminderManager.inMemory(
                List.of("keep this reminder on the retry"), List.of()));
        AttachmentInput attachment =
                new AttachmentInput("evidence.txt", "text/plain");
        loop.setPendingAttachments(List.of(attachment));

        String output = loop.chat(
                "continue the implementation", session, "coder", "default", false);

        assertEquals("recovered", output);
        assertEquals(2, client.chatCalls);
        assertEquals(1, client.summaryCalls);
        assertEquals(client.prompts.get(0), client.prompts.get(1),
                "reminders must be decorated once and reused verbatim");
        assertTrue(client.prompts.get(0).contains("keep this reminder on the retry"));
        assertEquals(List.of(attachment), client.attachments.get(0));
        assertEquals(List.of(attachment), client.attachments.get(1),
                "one-shot attachments must survive the transparent retry");
        assertFalse(client.replayedMessages.stream().anyMatch(
                        message -> message.endsWith("continue the implementation")),
                "the pending user message must not be replayed and then sent twice");

        long activeUsers = ledgerOf(loop).snapshot().activeEntries().stream()
                .filter(entry -> entry.type == CompactionService.EntryType.USER)
                .filter(entry -> "continue the implementation".equals(entry.content))
                .count();
        assertEquals(1, activeUsers,
                "context recovery must not append a second durable user event");
        assertOneCompactionNotice(notices);
    }

    @Test
    void overflowCheckpointCarriesTheMemoryFilesAndSkillsItSummarizes() throws Exception {
        Path memory = workingDirectory.resolve(".kompile").resolve("memory");
        Files.createDirectories(memory);
        Files.writeString(memory.resolve("workflow_rule.md"), "Always batch fixes per build.\n");
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = new ScriptedClient(mapper, Scenario.FIRST_OVERFLOW);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "overflow-reload-" + UUID.randomUUID();
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        ledger.append(CompactionService.ConversationEntry.user(
                "<skill name=\"fix\">\nFix build or test failures\n</skill>\n" + "u".repeat(4_000)));
        ledger.append(CompactionService.ConversationEntry.toolCall(
                "memory", "memory-1", "{\"action\":\"read\",\"file\":\"workflow_rule.md\"}"));
        ledger.append(CompactionService.ConversationEntry.toolResult(
                "memory", "memory-1", "Always batch fixes per build."));
        ledger.append(CompactionService.ConversationEntry.assistant("a".repeat(4_000)));
        for (int i = 0; i < 2; i++) {
            ledger.append(CompactionService.ConversationEntry.user("old request " + i + " " + "u".repeat(4_000)));
            ledger.append(CompactionService.ConversationEntry.assistant("old response " + i + " " + "a".repeat(4_000)));
        }
        loop.rebuildDirectHistoryForProviderSwitch();

        assertEquals("recovered", loop.chat(
                "continue the implementation", session, "coder", "default", false));

        String summary = ledger.snapshot().checkpoint().summary();
        assertTrue(summary.contains("<kompile_compaction_reload>"), summary);
        // user.home is the project here, so the file resolves under either scope label.
        assertTrue(summary.contains("workflow_rule.md\nAlways batch fixes per build."), summary);
        assertTrue(summary.contains("<skill name=\"fix\">\nFix build or test failures\n</skill>"), summary);
    }

    @Test
    void pendingToolResultIsResentOnceWithoutReexecutingTheTool() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        AtomicInteger executions = new AtomicInteger();
        ToolRegistry tools = new ToolRegistry(mapper);
        tools.register(countingTool(mapper, executions));
        ScriptedClient client = new ScriptedClient(mapper, Scenario.TOOL_FOLLOWUP_OVERFLOW);
        AgenticChatLoop loop = newLoop(mapper, client, tools);
        String session = "overflow-tool-" + UUID.randomUUID();
        seedOldHistory(loop, session);
        client.replayedMessages.clear();
        client.replayedToolCalls.clear();
        client.replayedToolResults.clear();

        String output = loop.chat("run the tool", session, "coder", "default", false);

        assertEquals("done", output);
        assertEquals(3, client.chatCalls);
        assertEquals(1, client.summaryCalls);
        assertEquals(1, executions.get(), "recovery must never execute the tool twice");
        assertEquals(1, client.toolResultsByRequest.get(1).size());
        assertEquals(1, client.toolResultsByRequest.get(2).size());
        assertEquals("call-1", client.toolResultsByRequest.get(1).get(0).callId);
        assertEquals("call-1", client.toolResultsByRequest.get(2).get(0).callId);
        assertTrue(client.replayedToolCalls.contains("call-1"),
                "the accepted assistant tool-call envelope must be restored");
        assertFalse(client.replayedToolResults.contains("call-1"),
                "the pending result must be supplied on the retry, not replayed too");
    }

    @Test
    void irreducibleFirstTurnDoesNotLoopOrRetryUnchanged() {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = new ScriptedClient(mapper, Scenario.ALWAYS_OVERFLOW);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));

        RuntimeException failure = assertThrows(RuntimeException.class, () -> loop.chat(
                "x".repeat(20_000), "overflow-irreducible-" + UUID.randomUUID(),
                "coder", "default", false));

        assertTrue(failure.getMessage().toLowerCase().contains("context"));
        assertEquals(1, client.chatCalls,
                "an irreducible request must be reported instead of resent unchanged");
        assertEquals(0, client.summaryCalls);
    }

    @Test
    void secondOverflowStopsAfterOneRetryAndRestoresCanonicalHistory() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = new ScriptedClient(mapper, Scenario.ALWAYS_OVERFLOW);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "overflow-twice-" + UUID.randomUUID();
        seedOldHistory(loop, session);
        client.replayedMessages.clear();

        assertThrows(RuntimeException.class, () -> loop.chat(
                "retry me once", session, "coder", "default", false));

        assertEquals(2, client.chatCalls);
        assertEquals(1, client.summaryCalls);
        assertEquals(1, client.replayedMessages.stream()
                        .filter(message -> message.endsWith("retry me once")).count(),
                "a failed retry must restore the canonical pending user turn");
    }

    @Test
    void noProgressSummaryAndDigestDoNotCommitOrRetry() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = new ScriptedClient(mapper, Scenario.FIRST_OVERFLOW);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "overflow-no-progress-" + UUID.randomUUID();
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        ledger.append(CompactionService.ConversationEntry.user("a"));
        ledger.append(CompactionService.ConversationEntry.assistant("b"));
        loop.rebuildDirectHistoryForProviderSwitch();

        assertThrows(RuntimeException.class, () -> loop.chat(
                "x".repeat(20_000), session, "coder", "default", false));

        assertEquals(1, client.chatCalls);
        assertEquals(1, client.summaryCalls);
        assertTrue(ledger.snapshot().checkpoint() == null,
                "a non-reducing candidate must leave the ledger checkpoint unchanged");
    }

    @Test
    void rejectedAppliedNativeCompactionRestoresCanonicalProviderHistory() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = new ScriptedClient(mapper, Scenario.FIRST_OVERFLOW);
        client.nativeCompaction = new DirectLlmClient.NativeCompactionResult(
                true, true, "oversized native summary " + "z".repeat(2_000),
                null, null);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "native-no-progress-" + UUID.randomUUID();
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        ledger.append(CompactionService.ConversationEntry.user("a"));
        ledger.append(CompactionService.ConversationEntry.assistant("b"));
        client.replayedMessages.clear();

        AgenticChatLoop.ForceCompactResult result = loop.forceCompact(null);

        assertEquals(AgenticChatLoop.ForceCompactResult.Status.FAILED, result.getStatus());
        assertTrue(client.replayedMessages.contains("user:a"));
        assertTrue(client.replayedMessages.contains("assistant:b"));
        assertTrue(ledger.snapshot().checkpoint() == null);
    }

    @Test
    void opaqueInlineCheckpointSurvivesNonReducingPortableDigest() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = new ScriptedClient(mapper, Scenario.NATIVE_COMPACTION);
        client.nativeStreamPayload = mapper.createObjectNode()
                .put("type", "compaction").put("encrypted_content", "opaque-checkpoint");
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "native-opaque-inline-" + UUID.randomUUID();
        ConversationLedger ledger = seedShortHistory(loop, session);
        client.replayedMessages.clear();

        loop.chat("x", session, "coder", "default", false);

        assertEquals(client.nativeStreamPayload, ledger.snapshot().checkpoint().nativePayload());
        assertTrue(ledger.snapshot().checkpoint().tokensAfter()
                >= ledger.snapshot().checkpoint().tokensBefore(), "fixture must not shrink the portable digest");
        assertTrue(client.replayedMessages.isEmpty(), "must not restore the pre-compaction history");
        Field usage = AgenticChatLoop.class.getDeclaredField("lastReportedInputTokens");
        usage.setAccessible(true);
        assertEquals(0L, usage.getLong(loop));
        loop.chat("continue", session, "coder", "default", false);
        assertEquals(0, client.summaryCalls);
    }

    @Test
    void opaqueManualCheckpointDoesNotRequirePortableDigestReduction() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS);
        JsonNode payload = mapper.createArrayNode().add(mapper.createObjectNode()
                .put("type", "compaction").put("encrypted_content", "opaque-checkpoint"));
        client.nativeCompaction = new DirectLlmClient.NativeCompactionResult(
                true, true, null, payload, null);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        ConversationLedger ledger = seedShortHistory(loop, "native-opaque-manual-" + UUID.randomUUID());

        AgenticChatLoop.ForceCompactResult result = loop.forceCompact(null);

        assertEquals(AgenticChatLoop.ForceCompactResult.Status.OK, result.getStatus());
        assertEquals(payload, ledger.snapshot().checkpoint().nativePayload());
        assertTrue(ledger.snapshot().checkpoint().tokensAfter()
                >= ledger.snapshot().checkpoint().tokensBefore(), "fixture must not shrink the portable digest");
        assertEquals(0, client.summaryCalls);
    }

    @Test
    void disablingAutoCompactionClearsProviderNativeTrigger() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig("openai", null, "gpt-4o", "https://api.openai.com/v1");
        config.setAutoCompactEnabled(false);
        DirectLlmClient client = new DirectLlmClient(config, mapper);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        Field trigger = DirectLlmClient.class.getDeclaredField("nativeCompactionTriggerTokens");
        trigger.setAccessible(true);

        loop.refreshCompactionPolicy();
        assertEquals(0, trigger.getInt(client));
        config.setAutoCompactEnabled(true);
        loop.refreshCompactionPolicy();
        assertEquals(0, trigger.getInt(client), "Empty history must not enable native compaction");
        loop.configureConversationSession("native-policy-" + UUID.randomUUID());
        ConversationLedger ledger = ledgerOf(loop);
        ledger.append(CompactionService.ConversationEntry.assistant("Small checkpoint summary"));
        loop.refreshCompactionPolicy();
        assertEquals(0, trigger.getInt(client), "A tiny summary must not enable native compaction");
        for (int i = 0; i < 3; i++) {
            ledger.append(CompactionService.ConversationEntry.user("u".repeat(80_000)));
            ledger.append(CompactionService.ConversationEntry.assistant("a".repeat(80_000)));
        }
        loop.refreshCompactionPolicy();
        assertTrue(trigger.getInt(client) > 0);
        config.setAutoCompactEnabled(false);
        loop.refreshCompactionPolicy();
        assertEquals(0, trigger.getInt(client));
    }

    @Test
    void tinyHistorySkipsFullRequestCompactionProbe() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS);
        client.exactInputTokens = 200_000L;
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "tiny-history-" + UUID.randomUUID();
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        ledger.append(CompactionService.ConversationEntry.user("old request"));
        ledger.append(CompactionService.ConversationEntry.assistant("old response"));
        ConversationLedger.Snapshot beforeCheckpoint = ledger.snapshot();
        assertTrue(ledger.commitCompaction(
                beforeCheckpoint.version(),
                beforeCheckpoint.coveredThroughForPrefix(beforeCheckpoint.activeEntries().size()),
                "s".repeat(1_024), "test", "custom", "overflow-test", 512, 256));
        loop.rebuildDirectHistoryForProviderSwitch();

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));
        assertEquals(0, client.tokenCountCalls,
                "irreducible request overhead must not trigger a tiny-history compaction probe");
        assertEquals(List.of(0), client.nativeTriggersByRequest,
                "a tiny checkpoint must not arm provider-native compaction");
        assertEquals(0, client.summaryCalls);
        assertTrue(ledger.snapshot().checkpoint() != null);
    }

    @Test
    void nativeCheckpointClearsPreCompactionUsageAndTrigger() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = new ScriptedClient(mapper, Scenario.NATIVE_COMPACTION);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "native-usage-" + UUID.randomUUID();
        seedNativeThresholdHistory(loop, session);
        loop.refreshCompactionPolicy();
        Field trigger = DirectLlmClient.class.getDeclaredField("nativeCompactionTriggerTokens");
        trigger.setAccessible(true);
        assertTrue(trigger.getInt(client) > 0,
                "the test must begin with native compaction enabled for the large history");

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));
        assertTrue(ledgerOf(loop).snapshot().checkpoint() != null);
        for (String name : List.of("lastReportedInputTokens", "lastReportedHistoryTokens")) {
            Field field = AgenticChatLoop.class.getDeclaredField(name);
            field.setAccessible(true);
            assertEquals(0, ((Number) field.get(loop)).intValue(), name);
        }
        assertTrue(client.nativeTriggersByRequest.get(0) > 0,
                "the first provider request must carry the native compaction policy");
        assertEquals("done", loop.chat("thanks", session, "coder", "default", false));
        assertEquals(List.of(client.nativeTriggersByRequest.get(0), 0),
                client.nativeTriggersByRequest,
                "the next provider request must not inherit the pre-checkpoint trigger");
        assertEquals(0, client.summaryCalls,
                "A small turn after a native checkpoint must not recompact stale usage");
    }

    @Test
    void millionTokenBudgetKeepsTheNativeThresholdHighAcrossOrdinaryTurns() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = millionTokenClient(mapper);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "million-context-" + UUID.randomUUID();
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        ledger.append(CompactionService.ConversationEntry.user("u".repeat(2_000)));
        ledger.append(CompactionService.ConversationEntry.assistant("a".repeat(2_000)));
        // Leave a 1K prefix outside the four recent exchanges retained by the 40K floor.
        for (int i = 0; i < 4; i++) {
            ledger.append(CompactionService.ConversationEntry.user("u".repeat(20_500)));
            ledger.append(CompactionService.ConversationEntry.assistant("a".repeat(20_500)));
        }
        loop.rebuildDirectHistoryForProviderSwitch();
        assertEquals(42_000, loop.estimateConversationTokens());

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));
        assertEquals("done", loop.chat("continue again", session, "coder", "default", false));

        assertEquals(1_050_000, loop.contextWindowTokens());
        assertEquals(892_500, loop.compactionTriggerTokens());
        assertEquals(List.of(892_500, 892_500), client.nativeTriggersByRequest,
                "passing the 40K preservation span is not a 40K compaction trigger");
        assertEquals(0, client.summaryCalls);
        assertEquals(0, client.toolCompactionCalls);
        assertTrue(ledgerOf(loop).snapshot().checkpoint() == null);
    }

    @Test
    void reportedAnchorSkipsThePerTurnCountProbe() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = millionTokenClient(mapper);
        client.exactInputTokens = 100_000;
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "anchor-skips-count-" + UUID.randomUUID();
        seedHistoryOfTokens(loop, session, 90_000);
        setUsageAnchor(loop, 100_000, 90_000);

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(0, client.tokenCountCalls,
                "a provider-reported anchor recorded after every send must not pay a "
                + "count_tokens round trip over the full request");
        assertEquals(0, client.summaryCalls);
        assertEquals(0, client.toolCompactionCalls);
        assertEquals(100_000, loop.lastReportedInputTokens());
        assertTrue(ledgerOf(loop).snapshot().checkpoint() == null);
    }

    @Test
    void missingAnchorStillCountsTheFullRequestOnce() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = millionTokenClient(mapper);
        client.exactInputTokens = 100_000;
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "missing-anchor-count-" + UUID.randomUUID();
        seedHistoryOfTokens(loop, session, 90_000);
        loop.setReminderManager(ReminderManager.inMemory(List.of("preserve this reminder"), List.of()));

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(1, client.tokenCountCalls,
                "without a usage anchor the turn must measure the full request");
        assertEquals(client.prompts, client.countedPrompts,
                "the exact count must use the same reminder-decorated request");
        assertTrue(client.countedPrompts.get(0).contains("preserve this reminder"));
        assertEquals(0, client.summaryCalls);
        assertEquals(0, client.toolCompactionCalls, "mid-loop pruning must not reuse the stale anchor");
        assertEquals(100_000, loop.lastReportedInputTokens());
        var projection = AgenticChatLoop.class.getDeclaredMethod("projectedInputTokens", String.class);
        projection.setAccessible(true);
        assertEquals(100_001L, ((Number) projection.invoke(loop, (Object) null)).longValue(),
                "only the new assistant reply adds growth, not the already-counted pending user turn");
        assertTrue(ledgerOf(loop).snapshot().checkpoint() == null);
    }

    @Test
    void reportedAnchorTriggersCompactionWithoutACountProbe() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = millionTokenClient(mapper);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "anchor-compacts-" + UUID.randomUUID();
        seedHistoryOfTokens(loop, session, 90_000);
        setUsageAnchor(loop, 900_000, 90_000);
        List<String> notices = captureNotices(loop);

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(0, client.tokenCountCalls,
                "provider-reported occupancy above the trigger compacts without counting");
        assertEquals(1, client.summaryCalls);
        assertEquals(0, client.toolCompactionCalls);
        assertEquals(0, loop.lastReportedInputTokens(), "pre-checkpoint counts must be invalidated");
        assertTrue(ledgerOf(loop).snapshot().checkpoint() != null);
        assertOneCompactionNotice(notices);
    }

    @Test
    void reportedAnchorCompactsViaUsageGrowthWithoutACount() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = millionTokenClient(mapper);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "count-fallback-" + UUID.randomUUID();
        seedHistoryOfTokens(loop, session, 90_000);
        setUsageAnchor(loop, 900_000, 90_000);

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(0, client.tokenCountCalls);
        assertEquals(1, client.summaryCalls);
        assertTrue(ledgerOf(loop).snapshot().checkpoint() != null);
    }

    @Test
    void claudeCodeRouteLeavesAutoCompactionToClaudeCode() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = claudeCodeClient(mapper);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "claude-code-compaction-" + UUID.randomUUID();
        seedHistoryOfTokens(loop, session, 90_000);
        setUsageAnchor(loop, 900_000, 90_000);

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertTrue(loop.autoCompactEnabled());
        assertTrue(loop.compactionTriggerTokens() < 900_000,
                "the same usage compacts on routes Kompile owns");
        assertEquals(0, client.summaryCalls,
                "Kompile's summary would replace the Claude Code session");
        assertTrue(ledgerOf(loop).snapshot().checkpoint() == null);
        assertEquals(1, client.chatCalls);
    }

    @Test
    void kompileCompactsOnceAfterClaudeCodeReportsItCouldNotCompact() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = claudeCodeClient(mapper);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "claude-code-compaction-failed-" + UUID.randomUUID();
        seedHistoryOfTokens(loop, session, 90_000);
        reportClaudeCompactionFailure(client);
        List<String> notices = captureNotices(loop);

        assertTrue(loop.estimateConversationTokens() < loop.compactionTriggerTokens(),
                "Kompile's measure of the session is not what triggers the fallback");
        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(1, client.summaryCalls);
        assertTrue(ledgerOf(loop).snapshot().checkpoint() != null);
        assertTrue(notices.stream().anyMatch(line -> line.contains(
                "Claude Code could not compact its session")), notices.toString());
        assertFalse(client.claudeCompactionFailed(),
                "the compaction replaced the session that could not compact");

        assertEquals("done", loop.chat("next", session, "coder", "default", false));
        assertEquals(1, client.summaryCalls, "the new session compacts on its own");
        assertEquals(2, client.chatCalls);
    }

    @Test
    void contextUsageComesFromClaudeCodeOnlyOnItsRoute() {
        ObjectMapper mapper = JsonUtils.standardMapper();
        assertTrue(newLoop(mapper, claudeCodeClient(mapper), new ToolRegistry(mapper))
                .claudeCodeCompactsSession());
        assertFalse(newLoop(mapper, millionTokenClient(mapper), new ToolRegistry(mapper))
                .claudeCodeCompactsSession());
    }

    @Test
    void claudeCodeSessionThatCannotCompactContinuesFromKompilesHistory() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = claudeCodeClient(mapper);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "claude-code-restore-" + UUID.randomUUID();
        ConversationLedger ledger = seedShortHistory(loop, session);
        // The session holds the conversation plus tool output Kompile never saw.
        ledger.recordNativeSession("claude-cli", "full-session", "digest");
        client.resumeClaudeNativeSession("full-session", "digest");
        reportClaudeCompactionFailure(client);
        List<String> notices = captureNotices(loop);
        client.replayedMessages.clear();

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(0, client.summaryCalls, "the history is too short to summarize");
        assertTrue(ledger.snapshot().checkpoint() == null);
        assertTrue(notices.stream().anyMatch(line -> line.contains(
                "continues in a new Claude Code session restored from Kompile's history")),
                notices.toString());
        assertFalse(client.claudeCompactionFailed());
        assertTrue(client.claudeNativeSession() == null,
                "the session that could not compact is not resumed");
        assertFalse(client.claudeSessionHoldsConversation());
        assertTrue(client.replayedMessages.containsAll(
                List.of("user:old request", "assistant:old response")),
                client.replayedMessages.toString());
        assertEquals(1, client.chatCalls);
    }

    @Test
    void rejectedClaudeCodeSessionRetriesInOneRestoredFromKompilesHistory() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = claudeCodeClient(mapper, Scenario.FIRST_OVERFLOW);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "claude-code-rejected-" + UUID.randomUUID();
        ConversationLedger ledger = seedShortHistory(loop, session);
        client.resumeClaudeNativeSession("rejected-session", "digest");
        List<String> notices = captureNotices(loop);
        client.replayedMessages.clear();

        assertEquals("recovered", loop.chat("next", session, "coder", "default", false));

        assertEquals(1, client.summaryCalls, "Kompile tries to compact its history first");
        assertTrue(ledger.snapshot().checkpoint() == null);
        assertTrue(notices.stream().anyMatch(line -> line.contains(
                "Retrying in a new Claude Code session")), notices.toString());
        assertEquals(2, client.chatCalls);
        assertTrue(client.claudeNativeSession() == null, "the rejected session is not reused");
        assertTrue(client.replayedMessages.containsAll(
                List.of("user:old request", "assistant:old response")),
                client.replayedMessages.toString());
        assertFalse(client.replayedMessages.contains("user:next"),
                "the retry sends the request once, not also as restored history");
    }

    @Test
    void restoredClaudeCodeSessionIsNotSentTheRejectedRequestAgain() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = claudeCodeClient(mapper, Scenario.FIRST_OVERFLOW);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "claude-code-restored-rejected-" + UUID.randomUUID();
        seedShortHistory(loop, session);
        List<String> notices = captureNotices(loop);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> loop.chat("next", session, "coder", "default", false));

        assertTrue(failure.getMessage().contains("Context window exceeded"),
                failure.getMessage());
        assertEquals(1, client.chatCalls,
                "a new session restored from the same history would receive the same request");
        assertFalse(notices.stream().anyMatch(line -> line.contains(
                "Retrying in a new Claude Code session")), notices.toString());
    }

    @Test
    void interruptedOpenAiTurnsDoNotCompactRepeatedMemoryOnTheNextTurn() throws Exception {
        for (String provider : List.of("openai", "openai-codex")) {
            assertInterruptedMemoryAccounting(provider, false, false);
        }
        assertInterruptedMemoryAccounting("openai", true, false);
        assertInterruptedMemoryAccounting("openai-codex", false, true);
    }

    private void assertInterruptedMemoryAccounting(
            String provider, boolean responsesModel, boolean cancelledCheckpoint) throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig(provider, "test-key",
                responsesModel ? "gpt-6-astra" : "gpt-test", "http://unused.invalid");
        config.setContextWindowTokens(128_000);
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "interrupted-memory-" + UUID.randomUUID();
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        String memory = "<memory_context>\n[Persistent memory]\n" + "m".repeat(55_000)
                + "</memory_context>\n\n";
        for (int i = 0; i < 8; i++) {
            ledger.append(CompactionService.ConversationEntry.user(memory + "request " + i));
            ledger.append(CompactionService.ConversationEntry.assistant(i == 0
                    ? "older answer " + "a".repeat(3_000) + " retained-assistant-tail" : "answer " + i));
        }
        loop.rebuildDirectHistoryForProviderSwitch();
        long rawHistory = new CompactionService(mapper).estimateTokens(ledger.snapshot().activeEntries());
        assertTrue(rawHistory > 108_800, "raw history must exceed the 85% trigger");
        setUsageAnchor(loop, 20_000, rawHistory);
        AtomicBoolean cancelled = new AtomicBoolean();
        loop.setCancelSignal(cancelled);
        client.interruptNextRequest = cancelled;
        if (cancelledCheckpoint) {
            client.nativeStreamPayload = mapper.createObjectNode()
                    .put("type", "compaction").put("encrypted_content", "uncommitted");
        }

        loop.chat("interrupted request", session, "coder", "default", false);

        assertTrue(cancelled.get());
        assertEquals(0, client.summaryCalls);
        assertEquals(0, loop.lastReportedInputTokens(), "history repair still invalidates stale usage");
        assertTrue(client.replayedMessages.contains("user:interrupted request"),
                "repair must preserve accepted input even without pending tool calls");
        assertTrue(ledger.snapshot().checkpoint() == null,
                "a cancelled Responses checkpoint must not be committed");
        cancelled.set(false);
        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(0, client.summaryCalls,
                "the projected request fits even though the raw durable memory snapshots do not");
        Field wireHistory = DirectLlmClient.class.getDeclaredField("conversationHistory");
        wireHistory.setAccessible(true);
        assertTrue(wireHistory.get(client).toString().contains("retained-assistant-tail"),
                "a fitting request must not silently truncate older assistant text");
        assertEquals(0, client.toolCompactionCalls, "mid-loop pruning must use the same projected fallback");
        assertTrue(ledger.snapshot().checkpoint() == null);
        assertEquals(2, client.chatCalls);
    }

    @Test
    void interruptedNativeCheckpointDoesNotRecompactItsPortableDigest() throws Exception {
        for (String provider : List.of("openai", "openai-codex")) {
            ObjectMapper mapper = JsonUtils.standardMapper();
            ChatConfig config = new ChatConfig(provider, "test-key", "gpt-6-astra", "http://unused.invalid");
            config.setContextWindowTokens(128_000);
            ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS, config);
            AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
            String session = "interrupted-native-" + UUID.randomUUID();
            ConversationLedger.CompactionCheckpoint checkpoint = seedOpaqueCheckpoint(loop, client, session);
            client.reportedInputTokens = 20_000;
            AtomicBoolean cancelled = new AtomicBoolean();
            loop.setCancelSignal(cancelled);
            client.interruptNextRequest = cancelled;

            loop.chat("interrupted request", session, "coder", "default", false);

            assertTrue(cancelled.get());
            assertEquals(20_000, loop.lastReportedInputTokens(),
                    "repair of the same native checkpoint must retain its measured occupancy");
            assertSame(checkpoint, ledgerOf(loop).snapshot().checkpoint());
            cancelled.set(false);
            client.reportedInputTokens = 0;
            assertEquals("done", loop.chat("continue", session, "coder", "default", false));
            assertEquals("done", loop.chat("continue again", session, "coder", "default", false));
            assertEquals(0, client.summaryCalls);
            assertEquals(0, client.nativeCompactionCalls);
            assertEquals(0, client.toolCompactionCalls);
            assertSame(checkpoint, ledgerOf(loop).snapshot().checkpoint(),
                    "the portable digest is not the context sent alongside the native checkpoint");
        }
    }

    @Test
    void restoredOpaqueCheckpointWithoutUsageWaitsForProviderMeasurement() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig("openai-codex", "test-key", "gpt-6-astra", "http://unused.invalid");
        config.setContextWindowTokens(128_000);
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "restored-native-" + UUID.randomUUID();
        seedOpaqueCheckpoint(loop, client, session);
        ScriptedClient resumedClient = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop resumed = newLoop(mapper, resumedClient, new ToolRegistry(mapper));
        resumed.configureConversationSession(session);
        var checkpoint = ledgerOf(resumed).snapshot().checkpoint();

        assertEquals("done", resumed.chat("continue", session, "coder", "default", false));
        assertEquals("done", resumed.chat("continue again", session, "coder", "default", false));

        assertEquals(0, resumed.lastReportedInputTokens(), "unknown native occupancy is not an exact zero count");
        assertEquals(0, resumedClient.summaryCalls);
        assertEquals(0, resumedClient.nativeCompactionCalls);
        assertEquals(0, resumedClient.toolCompactionCalls);
        assertSame(checkpoint, ledgerOf(resumed).snapshot().checkpoint());
    }

    @Test
    void restoredOpenCodeSessionWaitsForUsageInsteadOfCompactingThePortableLedger() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig("opencode", null, "test/model", null);
        config.setContextWindowTokens(128_000);
        config.setDefaultMemory(false);
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "restored-opencode-" + UUID.randomUUID();
        seedHistoryOfTokens(loop, session, 160_000);
        ScriptedClient resumedClient = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop resumed = newLoop(mapper, resumedClient, new ToolRegistry(mapper));
        resumed.configureConversationSession(session);

        assertEquals("done", resumed.chat("continue", session, "coder", "default", false));
        assertEquals("done", resumed.chat("continue again", session, "coder", "default", false));

        assertEquals(0, resumed.lastReportedInputTokens(), "native occupancy remains unknown, not full");
        assertEquals(0, resumedClient.summaryCalls, "the portable ledger is not the native context");
        assertEquals(0, resumedClient.nativeCompactionCalls);
        assertTrue(ledgerOf(resumed).snapshot().checkpoint() == null);
    }

    @Test
    void openCodeSessionStillCompactsMeasuredPressure() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig("opencode", null, "test/model", null);
        config.setContextWindowTokens(128_000);
        config.setDefaultMemory(false);
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "measured-opencode-" + UUID.randomUUID();
        seedHistoryOfTokens(loop, session, 160_000);
        setUsageAnchor(loop, 120_000, 160_000);

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(1, client.nativeCompactionCalls, "measured pressure still uses native compaction");
        assertEquals(1, client.summaryCalls, "unsupported native compaction still falls back to summary");
        assertTrue(ledgerOf(loop).snapshot().checkpoint() != null);
    }

    @Test
    void nativeCheckpointRepairStillCompactsMeasuredPressure() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig("openai-codex", "test-key", "gpt-6-astra", "http://unused.invalid");
        config.setContextWindowTokens(128_000);
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "measured-native-pressure-" + UUID.randomUUID();
        seedOpaqueCheckpoint(loop, client, session);
        client.reportedInputTokens = 120_000;
        assertEquals("done", loop.chat("measure", session, "coder", "default", false));
        loop.rebuildDirectHistoryForProviderSwitch();
        assertEquals(120_000, loop.lastReportedInputTokens());
        client.nativeCompaction = new DirectLlmClient.NativeCompactionResult(true, true, null,
                mapper.createArrayNode().addObject().put("type", "compaction")
                        .put("encrypted_content", "replacement-checkpoint"), null);
        client.reportedInputTokens = 0;

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(1, client.nativeCompactionCalls, "real measured native pressure must still compact");
        assertEquals(0, loop.lastReportedInputTokens(), "the replacement checkpoint invalidates the old count");
    }

    @Test
    void nativeCheckpointWithoutUsageStillCompactsLargeVisibleTail() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig("openai-codex", "test-key", "gpt-6-astra", "http://unused.invalid");
        config.setContextWindowTokens(128_000);
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "visible-native-pressure-" + UUID.randomUUID();
        seedOpaqueCheckpoint(loop, client, session);
        ConversationLedger ledger = ledgerOf(loop);
        for (int i = 0; i < 4; i++) {
            ledger.append(CompactionService.ConversationEntry.user("u".repeat(60_000)));
            ledger.append(CompactionService.ConversationEntry.assistant("a".repeat(60_000)));
        }
        loop.rebuildDirectHistoryForProviderSwitch();
        client.nativeCompaction = new DirectLlmClient.NativeCompactionResult(true, true, null,
                mapper.createArrayNode().addObject().put("type", "compaction")
                        .put("encrypted_content", "replacement-checkpoint"), null);

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(1, client.nativeCompactionCalls, "visible post-checkpoint growth is still counted");
    }

    @Test
    void opaqueCheckpointWithUnknownOccupancyStillRecoversFromProviderOverflow() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig("openai-codex", "test-key", "gpt-6-astra", "http://unused.invalid");
        config.setContextWindowTokens(128_000);
        ScriptedClient client = new ScriptedClient(mapper, Scenario.FIRST_OVERFLOW, config);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "unknown-native-overflow-" + UUID.randomUUID();
        seedOpaqueCheckpoint(loop, client, session);

        assertEquals("recovered", loop.chat("continue", session, "coder", "default", false));

        assertEquals(2, client.chatCalls, "provider overflow still allows exactly one safe retry");
        assertEquals(0, client.nativeCompactionCalls,
                "emergency recovery preserves the pending request via portable summarization");
        assertEquals(1, client.summaryCalls);
        assertEquals("overflow-recovery", ledgerOf(loop).snapshot().checkpoint().strategy());
        assertEquals(client.prompts.get(0), client.prompts.get(1));
    }

    @Test
    void changedNativeCheckpointOrModelInvalidatesItsUsageAnchor() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig("openai-codex", "test-key", "gpt-6-astra", "http://unused.invalid");
        config.setContextWindowTokens(128_000);
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "changed-native-anchor-" + UUID.randomUUID();
        seedOpaqueCheckpoint(loop, client, session);
        client.reportedInputTokens = 20_000;
        assertEquals("done", loop.chat("measure", session, "coder", "default", false));
        ConversationLedger ledger = ledgerOf(loop);
        var snapshot = ledger.snapshot();
        var checkpoint = snapshot.checkpoint();
        assertTrue(ledger.commitNativeCompaction(snapshot.version(),
                snapshot.coveredThroughForPrefix(snapshot.activeEntries().size()), checkpoint.summary(),
                checkpoint.strategy(), checkpoint.provider(), checkpoint.model(), 150_000, 150_000,
                checkpoint.nativePayload()));
        loop.rebuildDirectHistoryForProviderSwitch();
        assertEquals(0, loop.lastReportedInputTokens(), "a different checkpoint has unknown occupancy");
        client.reportedInputTokens = 30_000;
        assertEquals("done", loop.chat("measure replacement", session, "coder", "default", false));
        config.setModel("different-model");
        loop.rebuildDirectHistoryForProviderSwitch();

        assertEquals(0, loop.lastReportedInputTokens(), "model switches must invalidate the measurement");
        var estimate = client.estimateInputTokens("continue", "system", null, null, null, List.of());
        assertTrue(estimate.supported(), "the incompatible native checkpoint must replay its portable summary");
        assertTrue(estimate.inputTokens() > loop.compactionTriggerTokens(),
                "a portable summary actually replayed on the wire still occupies context");
    }

    @Test
    void missingUsageStillCompactsGenuinelyLargeProjectedOpenAiHistory() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig("openai", "test-key", "gpt-test", "http://unused.invalid");
        config.setContextWindowTokens(128_000);
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "large-projected-history-" + UUID.randomUUID();
        seedHistoryOfTokens(loop, session, 120_000);

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(1, client.summaryCalls, "request estimation must not disable real compaction");
        assertTrue(ledgerOf(loop).snapshot().checkpoint() != null);
    }

    @Test
    void textOnlyCountCannotReplaceUsageForAPendingAttachmentRequest() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = millionTokenClient(mapper);
        client.exactInputTokens = 100_000;
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "attachment-count-" + UUID.randomUUID();
        seedHistoryOfTokens(loop, session, 90_000);
        setUsageAnchor(loop, 900_000, 90_000);
        AttachmentInput attachment =
                new AttachmentInput("evidence.pdf", "application/pdf");
        loop.setPendingAttachments(List.of(attachment));

        assertEquals("done", loop.chat("continue", session, "coder", "default", false));

        assertEquals(0, client.tokenCountCalls, "the counting API does not receive attachments");
        assertEquals(1, client.summaryCalls, "retain the usage-based fallback rather than undercounting");
        assertEquals(List.of(attachment), client.attachments.get(0));
    }

    @Test
    void oldToolBodiesArePrunedBeforeSummaryWithoutChangingTheLedger() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig("custom", null, "pruning-test", "http://unused.invalid");
        config.setContextWindowTokens(128_000);
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "pruning-" + UUID.randomUUID();
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        seedToolHeavyHistory(ledger, "old request");
        loop.rebuildDirectHistoryForProviderSwitch();
        var original = ledger.snapshot();
        var compact = AgenticChatLoop.class.getDeclaredMethod("compactHistoryBeforeTurn",
                String.class, String.class, ArrayNode.class, String.class);
        compact.setAccessible(true);
        compact.invoke(loop, "continue", "instructions", null, null);

        assertEquals(0, client.summaryCalls, "tool-only projection creates enough headroom");
        assertTrue(loop.lastReportedInputTokens() < loop.compactionTriggerTokens());
        assertEquals(original.version(), ledger.snapshot().version());
        assertEquals(original.allEvents(), ledger.snapshot().allEvents());
        assertTrue(ledger.snapshot().checkpoint() == null);
        Field wire = DirectLlmClient.class.getDeclaredField("conversationHistory");
        wire.setAccessible(true);
        String projected = wire.get(client).toString();
        assertTrue(projected.contains("old-call"), "tool call/result link survives");
        assertTrue(projected.contains("/archive/output.txt"), "evidence is recoverable");
        assertTrue(projected.contains("retained-assistant-tail"), "recent exchange remains verbatim");
        assertFalse(projected.contains("x".repeat(10_000)));

        compact.invoke(loop, "continue", "instructions", null, null);
        assertEquals(0, client.summaryCalls, "raw archived bodies must not refill projected occupancy");
        assertEquals(original.version(), ledger.snapshot().version());

        client.reportedInputTokens = 50_000;
        assertEquals("done", loop.chat("continue", session, "coder", "default", false));
        assertEquals(50_000, loop.lastReportedInputTokens());
        assertEquals("done", loop.chat("next", session, "coder", "default", false));
        assertEquals(0, client.summaryCalls, "settled usage must stay anchored to the raw ledger");
        assertEquals(original.allEvents(), ledger.snapshot().allEvents().subList(0, original.allEvents().size()));
        assertTrue(ledger.snapshot().checkpoint() == null);
        assertTrue(wire.get(client).toString().contains("old-call"));
    }

    @Test
    void pruningStillOverBudgetFallsThroughToSummary() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ChatConfig config = new ChatConfig("custom", null, "pruning-test", "http://unused.invalid");
        config.setContextWindowTokens(128_000);
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS, config);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        loop.configureConversationSession("pruning-summary-" + UUID.randomUUID());
        ConversationLedger ledger = ledgerOf(loop);
        seedToolHeavyHistory(ledger, "u".repeat(400_000));
        loop.rebuildDirectHistoryForProviderSwitch();
        var compact = AgenticChatLoop.class.getDeclaredMethod("compactHistoryBeforeTurn",
                String.class, String.class, ArrayNode.class, String.class);
        compact.setAccessible(true);
        compact.invoke(loop, "continue", "instructions", null, null);
        assertEquals(1, client.summaryCalls);
        assertTrue(ledger.snapshot().checkpoint() != null);
        assertEquals(6, ledger.snapshot().allEvents().size(), "raw events still survive summarization");
    }

    private void seedToolHeavyHistory(ConversationLedger ledger, String oldRequest) {
        ledger.append(CompactionService.ConversationEntry.user(oldRequest));
        ledger.append(CompactionService.ConversationEntry.toolCall("read", "old-call", "{\"path\":\"old.txt\"}"));
        ledger.append(CompactionService.ConversationEntry.toolResult("read", "old-call",
                "x".repeat(480_000) + "\n[saved to: /archive/output.txt]"));
        ledger.append(CompactionService.ConversationEntry.assistant("old answer"));
        ledger.append(CompactionService.ConversationEntry.user("recent " + "u".repeat(80_000)));
        ledger.append(CompactionService.ConversationEntry.assistant("a".repeat(80_000)
                + " retained-assistant-tail"));
    }

    @Test
    void manualSingleExchangeCompactionCommitsTheEntireSummarizedRange() throws Exception {
        ObjectMapper mapper = JsonUtils.standardMapper();
        ScriptedClient client = millionTokenClient(mapper);
        AgenticChatLoop loop = newLoop(mapper, client, new ToolRegistry(mapper));
        String session = "compact-single-" + UUID.randomUUID();
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        ledger.append(CompactionService.ConversationEntry.user("u".repeat(84_000)));
        ledger.append(CompactionService.ConversationEntry.assistant("a".repeat(84_000)));
        loop.rebuildDirectHistoryForProviderSwitch();

        AgenticChatLoop.ForceCompactResult result = loop.forceCompact(null);

        assertTrue(result.isSuccess(), result.getMessage());
        assertEquals(42_000, result.getTokensBefore());
        assertEquals(0, result.getPreservedTurns());
        assertEquals(2, ledger.snapshot().checkpoint().coveredThroughSequence());
        assertTrue(ledger.snapshot().activeEvents().isEmpty(), "covered events must leave active history");
        assertEquals(2, ledger.snapshot().allEvents().size(), "raw audit events must survive");
        assertEquals(result.getTokensAfter(), loop.estimateConversationTokens(),
                "reported after-count must match the committed projection, not an uncommitted candidate");

        // Resume must use the same compacted projection, not resurrect the 42K exchange.
        ConversationLedger restored = new ConversationLedger(mapper);
        restored.configureSession(session);
        // Jackson restores a nullable JsonNode payload as NullNode; compare persisted data.
        assertEquals(mapper.valueToTree(ledger.snapshot().checkpoint()),
                mapper.valueToTree(restored.snapshot().checkpoint()));
        assertTrue(restored.snapshot().activeEvents().isEmpty());
        assertEquals(1, restored.snapshot().activeEntries().size());

        // Cover a provider-only tail after an existing checkpoint (summary offsets matter).
        ledger.append(CompactionService.ConversationEntry.assistant("b".repeat(84_000)));
        AgenticChatLoop.ForceCompactResult second = loop.forceCompact(null);
        assertTrue(second.isSuccess(), second.getMessage());
        assertEquals(3, ledger.snapshot().checkpoint().coveredThroughSequence());
        assertTrue(ledger.snapshot().activeEvents().isEmpty());
        assertEquals(3, ledger.snapshot().allEvents().size());
        assertEquals(second.getTokensAfter(), loop.estimateConversationTokens());
    }

    private ConversationLedger.CompactionCheckpoint seedOpaqueCheckpoint(
            AgenticChatLoop loop, ScriptedClient client, String session) throws Exception {
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        ledger.append(CompactionService.ConversationEntry.user("old request"));
        ledger.append(CompactionService.ConversationEntry.assistant("old answer"));
        var snapshot = ledger.snapshot();
        ArrayNode nativePayload = client.mapper.createArrayNode();
        nativePayload.addObject().put("type", "compaction").put("encrypted_content", "opaque-checkpoint");
        assertTrue(ledger.commitNativeCompaction(snapshot.version(), 2,
                "portable-only ".repeat(45_000), "native-openai_responses",
                client.getConfiguredProvider(), client.getConfiguredModel(), 180_000, 150_000, nativePayload));
        loop.rebuildDirectHistoryForProviderSwitch();
        assertTrue(loop.estimateConversationTokens() > loop.compactionTriggerTokens());
        assertFalse(client.estimateInputTokens("continue", "system", null, null, null, List.of()).supported(),
                "the real local estimator must decline the opaque native context");
        return ledger.snapshot().checkpoint();
    }

    private ScriptedClient millionTokenClient(ObjectMapper mapper) {
        ScriptedClient client = new ScriptedClient(mapper, Scenario.SUCCESS);
        client.getChatConfig().setContextWindowTokens(1_050_000);
        client.getChatConfig().setMaxOutputTokens(128_000);
        return client;
    }

    private ScriptedClient claudeCodeClient(ObjectMapper mapper) {
        return claudeCodeClient(mapper, Scenario.SUCCESS);
    }

    private ScriptedClient claudeCodeClient(ObjectMapper mapper, Scenario scenario) {
        ChatConfig config = new ChatConfig("anthropic", null, "claude-test", null);
        config.setAuthenticationMethod("oauth");
        config.setContextWindowTokens(1_050_000);
        config.setMaxOutputTokens(128_000);
        // Scripted turns and summaries: nothing here reaches the claude binary.
        return new ScriptedClient(mapper, scenario, config);
    }

    /** What a Claude Code stream reporting {@code compact_result: failed} leaves set. */
    private static void reportClaudeCompactionFailure(DirectLlmClient client) throws Exception {
        Field failed = DirectLlmClient.class.getDeclaredField("claudeCompactionFailed");
        failed.setAccessible(true);
        failed.setBoolean(client, true);
    }

    private static void setUsageAnchor(AgenticChatLoop loop, long input, long history) throws Exception {
        Field usage = AgenticChatLoop.class.getDeclaredField("lastReportedInputTokens");
        usage.setAccessible(true);
        usage.setLong(loop, input);
        Field baseline = AgenticChatLoop.class.getDeclaredField("lastReportedHistoryTokens");
        baseline.setAccessible(true);
        baseline.setLong(loop, history);
    }

    private static List<String> captureNotices(AgenticChatLoop loop) {
        List<String> notices = new ArrayList<>();
        ChatCompleter.setTranscriptBlockOutput((key, content) -> false);
        loop.backgroundActiveTurn(notices::add);
        return notices;
    }

    private static void assertOneCompactionNotice(List<String> notices) {
        assertEquals(1, notices.stream().filter(
                line -> line.toLowerCase(java.util.Locale.ROOT).contains("context compacted")).count(),
                "compaction progress completion must not be followed by a duplicate divider: " + notices);
        assertTrue(notices.stream().anyMatch(line -> line.contains("portable history estimate")));
    }

    private AgenticChatLoop newLoop(
            ObjectMapper mapper, DirectLlmClient client, ToolRegistry tools) {
        return new AgenticChatLoop(
                null, mapper, tools, new PermissionService(), new AgentRegistry(),
                workingDirectory, client, null);
    }

    private void seedOldHistory(AgenticChatLoop loop, String session) throws Exception {
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        for (int i = 0; i < 3; i++) {
            ledger.append(CompactionService.ConversationEntry.user(
                    "old request " + i + " " + "u".repeat(4_000)));
            ledger.append(CompactionService.ConversationEntry.assistant(
                    "old response " + i + " " + "a".repeat(4_000)));
        }
        loop.rebuildDirectHistoryForProviderSwitch();
    }

    private void seedNativeThresholdHistory(
            AgenticChatLoop loop, String session) throws Exception {
        seedHistoryOfTokens(loop, session, 60_000);
    }

    /** One exchange: too short for Kompile to compact. */
    private ConversationLedger seedShortHistory(
            AgenticChatLoop loop, String session) throws Exception {
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        ledger.append(CompactionService.ConversationEntry.user("old request"));
        ledger.append(CompactionService.ConversationEntry.assistant("old response"));
        loop.rebuildDirectHistoryForProviderSwitch();
        return ledger;
    }

    private void seedHistoryOfTokens(
            AgenticChatLoop loop, String session, int tokens) throws Exception {
        loop.configureConversationSession(session);
        ConversationLedger ledger = ledgerOf(loop);
        for (int i = 0; i < 4; i++) {
            ledger.append(CompactionService.ConversationEntry.user("u".repeat(tokens / 2)));
            ledger.append(CompactionService.ConversationEntry.assistant("a".repeat(tokens / 2)));
        }
        loop.rebuildDirectHistoryForProviderSwitch();
    }

    private ConversationLedger ledgerOf(AgenticChatLoop loop) throws Exception {
        Field field = AgenticChatLoop.class.getDeclaredField("conversationLedger");
        field.setAccessible(true);
        return (ConversationLedger) field.get(loop);
    }

    private static CliTool countingTool(ObjectMapper mapper, AtomicInteger executions) {
        return new CliTool() {
            @Override public String id() { return "counting_tool"; }
            @Override public String description() { return "counts executions"; }
            @Override public JsonNode parameterSchema() {
                return mapper.createObjectNode().put("type", "object");
            }
            @Override public String permissionKey() { return "read"; }
            @Override public ToolResult execute(JsonNode params, ToolContext context) {
                executions.incrementAndGet();
                return ToolResult.success("tool output");
            }
        };
    }

    private enum Scenario {
        SUCCESS,
        NATIVE_COMPACTION,
        FIRST_OVERFLOW,
        TOOL_FOLLOWUP_OVERFLOW,
        ALWAYS_OVERFLOW
    }

    private static final class ScriptedClient extends DirectLlmClient {
        private final ObjectMapper mapper;
        private final Scenario scenario;
        private int chatCalls;
        private int summaryCalls;
        private int nativeCompactionCalls;
        private int tokenCountCalls;
        private int toolCompactionCalls;
        private final List<String> countedPrompts = new ArrayList<>();
        private long exactInputTokens;
        private long reportedInputTokens;
        private int configuredNativeTrigger;
        private final List<Integer> nativeTriggersByRequest = new ArrayList<>();
        private final List<String> prompts = new ArrayList<>();
        private final List<List<AttachmentInput>> attachments = new ArrayList<>();
        private final List<List<ToolCallResultInput>> toolResultsByRequest = new ArrayList<>();
        private final List<String> replayedMessages = new ArrayList<>();
        private final List<String> replayedToolCalls = new ArrayList<>();
        private final List<String> replayedToolResults = new ArrayList<>();
        private NativeCompactionResult nativeCompaction = NativeCompactionResult.unsupported();
        private JsonNode nativeStreamPayload;
        private AtomicBoolean interruptNextRequest;

        private ScriptedClient(ObjectMapper mapper, Scenario scenario) {
            this(mapper, scenario, new ChatConfig(
                    "custom", null, "overflow-test", "http://unused.invalid"));
        }

        private ScriptedClient(ObjectMapper mapper, Scenario scenario, ChatConfig config) {
            super(config, mapper);
            this.mapper = mapper;
            this.scenario = scenario;
        }

        @Override
        public void setNativeCompactionTriggerTokens(int tokens) {
            configuredNativeTrigger = Math.max(0, tokens);
            super.setNativeCompactionTriggerTokens(tokens);
        }

        @Override
        public StreamResult streamChat(
                String userMessage,
                String systemPrompt,
                ArrayNode toolDefs,
                List<ToolCallResultInput> toolResults,
                String modelOverride,
                List<AttachmentInput> requestAttachments) {
            chatCalls++;
            nativeTriggersByRequest.add(configuredNativeTrigger);
            prompts.add(userMessage);
            attachments.add(requestAttachments == null
                    ? List.of() : List.copyOf(requestAttachments));
            toolResultsByRequest.add(copyResults(toolResults));

            if (scenario == Scenario.TOOL_FOLLOWUP_OVERFLOW && chatCalls == 1) {
                StreamResult result = new StreamResult();
                ToolCallOutput call = new ToolCallOutput();
                call.id = "call-1";
                call.name = "counting_tool";
                call.arguments = mapper.createObjectNode();
                result.toolCalls.add(call);
                return result;
            }
            if (scenario == Scenario.ALWAYS_OVERFLOW
                    || scenario == Scenario.FIRST_OVERFLOW && chatCalls == 1
                    || scenario == Scenario.TOOL_FOLLOWUP_OVERFLOW && chatCalls == 2) {
                return overflow();
            }

            StreamResult result = new StreamResult();
            result.text = scenario == Scenario.FIRST_OVERFLOW ? "recovered" : "done";
            result.inputTokens = reportedInputTokens;
            if (scenario == Scenario.NATIVE_COMPACTION && chatCalls == 1) {
                result.nativeCompactionSummary = nativeStreamPayload == null
                        ? "Earlier requests completed successfully." : null;
                result.nativeCompactionPayload = nativeStreamPayload;
                result.nativeCompactionStrategy = "test";
                result.inputTokens = 120_000;
            }
            if (interruptNextRequest != null) {
                interruptNextRequest.set(true);
                interruptNextRequest = null;
                result.cancelled = true;
                result.nativeCompactionPayload = nativeStreamPayload;
            }
            if (getOutputConsumer() != null) getOutputConsumer().accept(result.text);
            return result;
        }

        @Override
        public StreamResult streamOneShot(
                String prompt, String systemPrompt, String modelOverride) {
            summaryCalls++;
            StreamResult result = new StreamResult();
            result.text = "## Compacted context\nOlder exchanges were summarized safely.";
            result.inputTokens = 2_000;
            result.outputTokens = 20;
            return result;
        }

        @Override
        public TokenCountResult countInputTokens(
                String userMessage, String systemPrompt, ArrayNode toolDefs,
                List<ToolCallResultInput> toolResults, String modelOverride) {
            tokenCountCalls++;
            countedPrompts.add(userMessage);
            return exactInputTokens > 0L
                    ? new TokenCountResult(true, true, exactInputTokens, "test", null)
                    : TokenCountResult.unsupported();
        }

        @Override
        public int compactToolHistory(int preserveRecentMessages,
                                      java.util.function.BinaryOperator<String> summarizer) {
            toolCompactionCalls++;
            return super.compactToolHistory(preserveRecentMessages, summarizer);
        }

        @Override
        public NativeCompactionResult tryNativeCompact(String modelOverride) {
            nativeCompactionCalls++;
            return nativeCompaction;
        }

        @Override
        public void addToHistory(String role, String content) {
            replayedMessages.add(role + ":" + content);
            super.addToHistory(role, content);
        }

        @Override
        public void addReplayedToolCalls(
                List<ReplayedToolCallInput> calls, String modelOverride) {
            for (ReplayedToolCallInput call : calls) {
                replayedToolCalls.add(call.callId());
            }
            super.addReplayedToolCalls(calls, modelOverride);
        }

        @Override
        public void addReplayedToolResults(
                List<ToolCallResultInput> results, String modelOverride) {
            for (ToolCallResultInput result : results) {
                replayedToolResults.add(result.callId);
            }
            super.addReplayedToolResults(results, modelOverride);
        }

        private StreamResult overflow() {
            StreamResult result = new StreamResult();
            result.failed = true;
            result.failureKind = FailureKind.CONTEXT_OVERFLOW;
            result.failureStatusCode = 400;
            result.failureMessage = "[LLM API error 400: Context window exceeded]";
            result.text = result.failureMessage;
            return result;
        }

        private static List<ToolCallResultInput> copyResults(
                List<ToolCallResultInput> results) {
            if (results == null) return List.of();
            List<ToolCallResultInput> copy = new ArrayList<>();
            for (ToolCallResultInput result : results) {
                copy.add(new ToolCallResultInput(
                        result.callId, result.name, result.output, result.isError));
            }
            return copy;
        }
    }
}
