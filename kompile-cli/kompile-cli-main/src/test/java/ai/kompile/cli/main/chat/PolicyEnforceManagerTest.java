/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.enforcer.JudgementRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicyEnforceManagerTest {

    private static final ReminderManager.Scope SESSION = ReminderManager.Scope.SESSION;
    private static final ReminderManager.Scope PROJECT = ReminderManager.Scope.PROJECT;
    private static final String PASS = "{\"compliant\": true, \"reasoning\": \"checked the last turns\"}";
    private static final String VIOLATION = "{\"compliant\": false, \"severity\": \"error\", "
            + "\"violations\": [\"[#1] Plan before editing — edited Foo.java with no plan\"], "
            + "\"correction_prompt\": \"Stop editing and present a plan first.\", "
            + "\"reasoning\": \"edit without plan\"}";

    @TempDir
    Path dir;

    private final List<String> prompts = new ArrayList<>();
    private final List<PolicyEnforceManager.Auditor> auditors = new ArrayList<>();
    private final List<String> delivered = new ArrayList<>();
    private final List<String> notices = new ArrayList<>();
    private final List<JudgementRecord> judgements = new ArrayList<>();
    private final List<Runnable> heldAudits = new ArrayList<>();
    private String verdict = PASS;
    private RuntimeException runnerFailure;
    private PolicyEnforceManager manager;

    @AfterEach
    void close() {
        if (manager != null) manager.close();
    }

    private PolicyEnforceManager.Builder builder() {
        return PolicyEnforceManager.builder(new ObjectMapper(), "session-1",
                dir.resolve("session.policies.json"), dir.resolve("project/chat-policies.json"),
                dir.resolve("session.policy-enforce.json"), dir.resolve("project/chat-policy-enforce.json"));
    }

    private PolicyEnforceManager live() {
        manager = builder()
                .runner((auditor, prompt) -> {
                    if (runnerFailure != null) throw runnerFailure;
                    auditors.add(auditor);
                    prompts.add(prompt);
                    return verdict;
                })
                .enforcer(message -> delivered.add(message))
                .notices(notices::add)
                .judgements(judgements::add)
                .transcript(() -> dir.resolve("transcript.txt"))
                .build();
        manager.start();
        return manager;
    }

    @Test
    void triggersUseTurnCountsOrTheLoopDurationGrammar() {
        assertEquals(new PolicyEnforceManager.Trigger(10, 0), PolicyEnforceManager.Trigger.parse("10"));
        assertEquals(new PolicyEnforceManager.Trigger(10, 0), PolicyEnforceManager.Trigger.parse("every 10 turns"));
        assertEquals(new PolicyEnforceManager.Trigger(1, 0), PolicyEnforceManager.Trigger.parse("1 turn"));
        assertEquals(new PolicyEnforceManager.Trigger(0, 1_800_000), PolicyEnforceManager.Trigger.parse("every 30m"));
        assertEquals(new PolicyEnforceManager.Trigger(0, 9_000_000), PolicyEnforceManager.Trigger.parse("2h30m"));
        assertEquals(PolicyEnforceManager.Trigger.OFF, PolicyEnforceManager.Trigger.parse("off"));
        assertEquals(PolicyEnforceManager.Trigger.OFF, PolicyEnforceManager.Trigger.parse("0"));
        assertNull(PolicyEnforceManager.Trigger.parse("30s"), "below the one-minute minimum");
        assertNull(PolicyEnforceManager.Trigger.parse("sometimes"));
        assertNull(PolicyEnforceManager.Trigger.parse("every"));
        assertEquals("every 3 turns", PolicyEnforceManager.Trigger.parse("3").describe());
        assertEquals("every 30m", PolicyEnforceManager.Trigger.parse("30m").describe());
    }

    @Test
    void itemsUseReminderStorageNumberedProjectFirstAndPersist() {
        PolicyEnforceManager first = live();
        assertEquals("Added project-global policy item.", first.handleCommand(PROJECT, "Never run git reset"));
        assertEquals("Added session policy item.", first.handleCommand(SESSION, "add Plan before editing"));
        assertEquals("That session policy item is already configured.",
                first.handleCommand(SESSION, "Plan before editing"));

        PolicyEnforceManager reopened = builder().build();
        assertEquals(List.of("#1 [project] Never run git reset", "#2 [session] Plan before editing"),
                reopened.numberedItems());
        assertTrue(reopened.handleCommand(SESSION, "list").contains("1. Plan before editing"));
        assertEquals("Cleared 1 session policy item.", reopened.handleCommand(SESSION, "clear"));
        assertEquals(List.of("#1 [project] Never run git reset"), reopened.numberedItems());
    }

    @Test
    void auditsEveryNTurnsAndAPassOnlyReports() {
        PolicyEnforceManager policy = live();
        policy.handleCommand(SESSION, "Plan before editing");
        assertTrue(policy.handleCommand(SESSION, "every 2").contains("every 2 turns"));

        policy.onTurnCompleted();
        assertTrue(prompts.isEmpty());
        policy.onTurnCompleted();
        assertEquals(1, prompts.size());
        assertTrue(delivered.isEmpty(), "a compliant audit never interrupts the agent");
        assertTrue(notices.stream().anyMatch(n -> n.contains("audit #1 · 1/1 items OK")), notices.toString());

        policy.onTurnCompleted();
        assertEquals(1, prompts.size(), "the count restarts after each audit");
        policy.onTurnCompleted();
        assertEquals(2, prompts.size());
    }

    @Test
    void aViolationInterruptsTheAgentWithTheFixAndReportsIt() {
        PolicyEnforceManager policy = live();
        policy.handleCommand(PROJECT, "Plan before editing");
        policy.handleCommand(SESSION, "Never run git reset");
        verdict = VIOLATION;

        assertTrue(policy.handleCommand(SESSION, "run").startsWith("Policy audit #1 started"));

        assertEquals(1, delivered.size());
        String message = delivered.get(0);
        assertTrue(message.startsWith(PolicyEnforceManager.OPEN_TAG));
        assertTrue(message.endsWith(PolicyEnforceManager.CLOSE_TAG));
        assertTrue(message.contains("1. [#1] Plan before editing — edited Foo.java with no plan"));
        assertTrue(message.contains("Required fixes:\nStop editing and present a plan first."));
        assertTrue(message.contains("#2 [session] Never run git reset"), "every item is restated");

        String report = notices.get(notices.size() - 1);
        assertTrue(report.contains("Policy enforcement · audit #1 · 1 violation"), report);
        assertTrue(report.contains("✗ [#1] Plan before editing"), report);
        assertTrue(report.contains("✓ 1 other item OK"), report);
        assertTrue(report.contains("Fix: Stop editing and present a plan first."), report);
        assertTrue(report.contains("Interrupting the agent"), report);

        assertEquals(1, judgements.size());
        assertEquals("POLICY_AUDIT", judgements.get(0).getPhase());
        assertFalse(judgements.get(0).isCompliant());
        assertEquals("1 violation", judgements.get(0).getStatus());
        assertTrue(policy.handleCommand(SESSION, "status").contains("Last audit: #1 1 violation"));
    }

    @Test
    void anUndeliverableFixIsReportedAsSuch() {
        manager = builder().runner((auditor, prompt) -> VIOLATION).enforcer(message -> false)
                .notices(notices::add).build();
        manager.handleCommand(SESSION, "Plan before editing");
        manager.handleCommand(SESSION, "run");
        assertTrue(notices.get(notices.size() - 1).contains("Could not deliver to the agent"));
    }

    @Test
    void aVerdictWithoutJsonIsInconclusiveNotAPass() {
        PolicyEnforceManager policy = live();
        policy.handleCommand(SESSION, "Plan before editing");
        verdict = "Everything looks fine to me.";

        policy.handleCommand(SESSION, "run");

        assertTrue(delivered.isEmpty());
        String notice = notices.get(notices.size() - 1);
        assertTrue(notice.contains("audit #1 inconclusive"), notice);
        assertTrue(notice.contains("nothing enforced"), notice);
        assertEquals("inconclusive", judgements.get(0).getStatus());
    }

    @Test
    void aFailedAuditorRunIsReportedAndEnforcesNothing() {
        PolicyEnforceManager policy = live();
        policy.handleCommand(SESSION, "Plan before editing");
        runnerFailure = new IllegalStateException("Unknown subagent type: nope");

        policy.handleCommand(SESSION, "run");

        assertTrue(delivered.isEmpty());
        assertTrue(notices.get(notices.size() - 1).contains("audit #1 failed (code-reviewer): Unknown subagent type: nope"));
        assertEquals("failed", judgements.get(0).getStatus());
    }

    @Test
    void oneAuditAtATimeAndTurnsDuringItDoNotCount() {
        manager = builder().runner((auditor, prompt) -> PASS).enforcer(delivered::add)
                .notices(notices::add).auditExecutor(heldAudits::add).build();
        manager.handleCommand(SESSION, "Plan before editing");
        manager.handleCommand(SESSION, "every 2");

        manager.onTurnCompleted();
        manager.onTurnCompleted();
        assertEquals(1, heldAudits.size());
        assertEquals("A policy audit is already running.", manager.handleCommand(SESSION, "run"));
        manager.onTurnCompleted();
        manager.onTurnCompleted();
        assertEquals(1, heldAudits.size(), "turns finished while the audit runs are not counted");

        heldAudits.get(0).run();
        manager.onTurnCompleted();
        assertEquals(1, heldAudits.size());
        manager.onTurnCompleted();
        assertEquals(2, heldAudits.size());
    }

    @Test
    void theAuditPromptCarriesItemsTranscriptPathAndItsTail() throws Exception {
        Path transcript = dir.resolve("transcript.txt");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 8_000; i++) text.append("line ").append(i).append(" of the chat\n");
        Files.writeString(transcript, text);
        PolicyEnforceManager policy = live();
        policy.handleCommand(PROJECT, "Never run git reset");

        policy.handleCommand(SESSION, "run");

        String prompt = prompts.get(0);
        assertTrue(prompt.contains("#1 [project] Never run git reset"));
        assertTrue(prompt.contains("never compacted): " + transcript));
        assertTrue(prompt.contains("line 7999 of the chat"), "the newest turns are included");
        assertFalse(prompt.contains("line 0 of the chat"), "the tail is bounded");
        assertTrue(prompt.contains("\"correction_prompt\""), "asks for the EnforcerDecision shape");

        String tail = PolicyEnforceManager.transcriptTail(transcript);
        assertTrue(tail.length() <= PolicyEnforceManager.TRANSCRIPT_TAIL_CHARS);
        assertTrue(tail.startsWith("line "), "the tail starts on a line boundary");
        assertEquals("", PolicyEnforceManager.transcriptTail(dir.resolve("missing.txt")));
    }

    @Test
    void sessionTriggerAndAuditorOverrideTheProjectAndResetFallsBack() {
        PolicyEnforceManager policy = live();
        policy.handleCommand(SESSION, "Plan before editing");
        policy.handleCommand(PROJECT, "every 5");
        policy.handleCommand(PROJECT, "agent explore-deep model sonnet");
        assertEquals(new PolicyEnforceManager.Trigger(5, 0), policy.effectiveTrigger());
        assertEquals(auditor("explore-deep", null, "sonnet"), policy.effectiveAuditor());

        policy.handleCommand(SESSION, "off");
        policy.handleCommand(SESSION, "agent role:policy-reviewer");
        assertEquals(PolicyEnforceManager.Trigger.OFF, policy.effectiveTrigger());
        assertEquals(auditor(null, "policy-reviewer", null), policy.effectiveAuditor());
        for (int i = 0; i < 6; i++) policy.onTurnCompleted();
        assertTrue(prompts.isEmpty(), "off in the session overrides the project trigger");

        policy.handleCommand(SESSION, "run");
        assertEquals(auditor(null, "policy-reviewer", null), auditors.get(0));

        policy.handleCommand(SESSION, "reset");
        policy.handleCommand(SESSION, "agent reset");
        assertEquals(new PolicyEnforceManager.Trigger(5, 0), policy.effectiveTrigger());
        assertEquals(auditor("explore-deep", null, "sonnet"), policy.effectiveAuditor());
    }

    @Test
    void theDefaultAuditorIsTheCodeReviewer() {
        assertEquals(auditor("code-reviewer", null, null), live().effectiveAuditor());
        assertEquals(java.util.Map.of("agent_type", "code-reviewer"), PolicyEnforceManager.Auditor.DEFAULT.taskArguments());
    }

    @Test
    void theAuditorCarriesEveryTaskRoutingArgument() throws Exception {
        PolicyEnforceManager policy = live();
        assertEquals("Policy auditor set to code-reviewer (anthropic/claude-sonnet-4-5, auth oauth, thinking high, "
                        + "purpose review) for session scope.",
                policy.handleCommand(SESSION, "agent model claude-sonnet-4-5 thinking high provider anthropic "
                        + "auth oauth purpose review"));
        policy.handleCommand(SESSION, "Plan before editing");
        policy.handleCommand(SESSION, "run");
        assertEquals(java.util.Map.of("agent_type", "code-reviewer", "model", "claude-sonnet-4-5", "thinking", "high",
                "provider", "anthropic", "authentication_method", "oauth", "purpose", "review"),
                auditors.get(0).taskArguments());

        // Persisted under the task tool's own argument names, and read back intact.
        var saved = new ObjectMapper().readTree(dir.resolve("session.policy-enforce.json").toFile());
        assertEquals("oauth", saved.path("authentication_method").asText());
        assertEquals(auditors.get(0), builder().build().effectiveAuditor());

        // A role replaces the agent type; the two never reach the task tool together.
        policy.handleCommand(SESSION, "agent role:auditor model gpt-5");
        assertEquals(java.util.Map.of("role", "auditor", "model", "gpt-5"), policy.effectiveAuditor().taskArguments());
    }

    @Test
    void invalidAuditorRoutesAreRejectedAndChangeNothing() {
        PolicyEnforceManager policy = live();
        assertTrue(policy.handleCommand(SESSION, "agent auth password").startsWith("Invalid auditor: authentication_method"));
        assertTrue(policy.handleCommand(SESSION, "agent provider no-such-provider").contains("Unknown provider 'no-such-provider'"));
        assertTrue(policy.handleCommand(SESSION, "agent model").startsWith("Unexpected 'model'"));
        assertEquals(PolicyEnforceManager.Auditor.DEFAULT, policy.effectiveAuditor());
    }

    @Test
    void schemaOneAuditorFilesStillLoad() throws Exception {
        Files.writeString(dir.resolve("session.policy-enforce.json"),
                "{\"schemaVersion\":1,\"every\":\"5\",\"agent\":\"\",\"role\":\"policy-reviewer\",\"model\":\"sonnet\"}");
        assertEquals(auditor(null, "policy-reviewer", "sonnet"), builder().build().effectiveAuditor());
    }

    @Test
    void itemsCanBeRemovedByNumber() {
        PolicyEnforceManager policy = live();
        policy.handleCommand(SESSION, "First");
        policy.handleCommand(SESSION, "Second");
        assertEquals("Removed session policy item #1: First", policy.handleCommand(SESSION, "remove 1"));
        assertTrue(policy.handleCommand(SESSION, "remove 5").startsWith("No session policy item #5"));
        assertTrue(policy.handleCommand(SESSION, "remove x").startsWith("Give the item number"));
        assertEquals(List.of("#1 [session] Second"), policy.numberedItems());
    }

    @Test
    void saveScopeValidatesEverythingBeforeWriting() throws Exception {
        PolicyEnforceManager policy = live();
        var invalid = new PolicyEnforceManager.ScopeConfig(List.of("Plan first"), "10s", null);
        try {
            policy.saveScope(PROJECT, invalid);
            throw new AssertionError("an invalid trigger must not save");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().startsWith("Invalid trigger"));
        }
        assertTrue(policy.scopeConfig(PROJECT).items().isEmpty(), "nothing was written");

        String saved = policy.saveScope(PROJECT, new PolicyEnforceManager.ScopeConfig(List.of("Plan first", "No resets"),
                "every 3", auditor(null, "reviewer", null)));
        assertTrue(saved.startsWith("Saved project-global policy enforcement: 2 policy items, trigger every 3 turns"), saved);
        assertEquals("3", policy.scopeConfig(PROJECT).every());
        assertEquals(auditor(null, "reviewer", null), policy.scopeConfig(PROJECT).auditor());
    }

    @Test
    void aLiveManagerIsReachableByItsSessionUntilClosed() {
        PolicyEnforceManager policy = live();
        assertTrue(PolicyEnforceManager.live("session-1") == policy);
        assertNull(PolicyEnforceManager.live("other-session"));
        policy.close();
        assertNull(PolicyEnforceManager.live("session-1"));
        assertNull(PolicyEnforceManager.live(null));
    }

    static PolicyEnforceManager.Auditor auditor(String agentType, String role, String model) {
        return new PolicyEnforceManager.Auditor(agentType, role, model, null, null, null, null);
    }

    @Test
    void anIntervalTriggerArmsTheTimerAndFiresAudits() {
        PolicyEnforceManager policy = live();
        policy.handleCommand(SESSION, "Plan before editing");
        policy.handleCommand(SESSION, "every 1m");

        String status = policy.handleCommand(SESSION, "");
        assertTrue(status.contains("Trigger: every 1m (next in"), status);
        assertTrue(status.contains("Auditor: task code-reviewer"), status);
        assertTrue(status.contains("#1 [session] Plan before editing"), status);

        policy.onTimer();
        assertEquals(1, prompts.size());
        assertTrue(notices.get(0).contains("audit #1 started (every 1m)"), notices.toString());

        policy.handleCommand(SESSION, "off");
        assertFalse(policy.handleCommand(SESSION, "status").contains("next in"));
    }

    @Test
    void invalidInputIsExplainedAndChangesNothing() {
        PolicyEnforceManager policy = live();
        assertTrue(policy.handleCommand(SESSION, "every 10s").startsWith("Invalid trigger: '10s'"));
        assertEquals(PolicyEnforceManager.Trigger.OFF, policy.effectiveTrigger());
        assertTrue(policy.handleCommand(SESSION, "agent code-reviewer quickly").startsWith("Unexpected 'quickly'"));
        assertEquals("No policy items configured; add one with /policy-enforce <item>.",
                policy.handleCommand(SESSION, "run"));
        assertTrue(policy.handleCommand(SESSION, "every 3").contains("No policy items yet"));
    }

    @Test
    void withoutPolicyItemsATurnTriggerNeverAuditsOrCounts() {
        PolicyEnforceManager policy = live();
        policy.handleCommand(SESSION, "every 2");
        for (int i = 0; i < 5; i++) policy.onTurnCompleted();

        assertTrue(prompts.isEmpty(), "no auditor is launched without items");
        assertTrue(notices.isEmpty(), "nothing is announced either");
        assertTrue(judgements.isEmpty());
        assertTrue(policy.handleCommand(SESSION, "status").contains("every 2 turns (inactive: no policy items"));

        policy.handleCommand(SESSION, "Plan before editing");
        policy.onTurnCompleted();
        assertTrue(prompts.isEmpty(), "turns before the first item existed do not count");
        policy.onTurnCompleted();
        assertEquals(1, prompts.size());
    }

    @Test
    void withoutPolicyItemsAnIntervalTimerIsNotArmedAndATickDoesNothing() {
        PolicyEnforceManager policy = live();
        policy.handleCommand(SESSION, "every 1m");
        String status = policy.handleCommand(SESSION, "status");
        assertTrue(status.contains("every 1m (inactive: no policy items"), status);
        assertFalse(status.contains("next in"), status);
        policy.onTimer();
        assertTrue(prompts.isEmpty());
        assertTrue(notices.isEmpty());

        policy.handleCommand(SESSION, "Plan before editing");
        assertTrue(policy.handleCommand(SESSION, "status").contains("(next in"), "the first item arms the timer");

        policy.handleCommand(SESSION, "clear");
        assertFalse(policy.handleCommand(SESSION, "status").contains("next in"), "clearing the last item disarms it");
        policy.onTimer();
        assertTrue(prompts.isEmpty());
        assertTrue(notices.isEmpty());
    }

    @Test
    void itemsAddedElsewhereArmTheTimerAtTheNextTurn() {
        PolicyEnforceManager policy = live();
        policy.handleCommand(PROJECT, "every 1m");
        assertFalse(policy.handleCommand(SESSION, "status").contains("next in"));

        // Another chat (or web input) adds a project item through the same files.
        builder().build().handleCommand(PROJECT, "Never run git reset");
        policy.onTurnCompleted();
        assertTrue(policy.handleCommand(SESSION, "status").contains("(next in"));

        builder().build().handleCommand(PROJECT, "clear");
        policy.onTurnCompleted();
        assertFalse(policy.handleCommand(SESSION, "status").contains("next in"));
    }

    @Test
    void aConfigurationOnlyManagerNeverAudits() {
        PolicyEnforceManager config = builder().build();
        config.handleCommand(SESSION, "Plan before editing");
        config.handleCommand(SESSION, "every 1");
        config.onTurnCompleted();
        assertEquals("Policy audits run inside a live chat process; nothing was started.",
                config.handleCommand(SESSION, "run"));
        assertTrue(config.handleCommand(SESSION, "status").contains("edits configuration only"));
    }
}
