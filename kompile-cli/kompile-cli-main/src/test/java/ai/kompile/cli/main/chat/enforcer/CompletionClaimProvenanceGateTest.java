/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.enforcer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class CompletionClaimProvenanceGateTest {

    @TempDir
    Path workDir;

    @Test
    void editWithoutVerificationFlagsCompletionClaim() {
        CompletionClaimProvenanceGate.Tracker tracker = new CompletionClaimProvenanceGate.Tracker();
        tracker.observeToolOutcome("edit", "{\"file_path\":\"src/App.java\"}", true, workDir);

        CompletionClaimProvenanceGate.Assessment a =
                CompletionClaimProvenanceGate.evaluate("Done! All tests pass and the build is green.", tracker);

        assertTrue(a.needsEvidence());
        assertTrue(a.hasCompletionClaim());
        assertEquals(1L, a.currentEditGeneration());
        assertEquals(0, a.passingPostEditReceipts());
        assertTrue(a.modifiedFiles().stream().anyMatch(p -> p.endsWith("src/App.java")));
        String prompt = CompletionClaimProvenanceGate.turnEndCorrectionPrompt(a, 1, 2);
        assertTrue(prompt.contains(CompletionClaimProvenanceGate.MARKER));
        assertTrue(prompt.contains("edit generation #1"));
    }

    @Test
    void editFollowedByPassingVerificationAllowsCompletionClaim() {
        CompletionClaimProvenanceGate.Tracker tracker = new CompletionClaimProvenanceGate.Tracker();
        tracker.observeToolOutcome("edit", "{\"file_path\":\"src/App.java\"}", true, workDir);
        tracker.observeToolOutcome("bash", "{\"command\":\"mvn test -pl :kompile-cli-main\"}", true, workDir);

        CompletionClaimProvenanceGate.Assessment a =
                CompletionClaimProvenanceGate.evaluate("Fixed the bug and all tests pass.", tracker);

        assertFalse(a.needsEvidence());
        assertEquals(1, a.passingPostEditReceipts());
        assertTrue(tracker.hasPostEditPassingVerification());
    }

    @Test
    void editAfterVerificationMakesEarlierReceiptStale() {
        CompletionClaimProvenanceGate.Tracker tracker = new CompletionClaimProvenanceGate.Tracker();
        tracker.observeToolOutcome("edit", "{\"file_path\":\"src/App.java\"}", true, workDir);
        tracker.observeToolOutcome("bash", "{\"command\":\"mvn test\"}", true, workDir);
        // Subsequent edit invalidates earlier passing test receipt
        tracker.observeToolOutcome("edit", "{\"file_path\":\"src/App.java\"}", true, workDir);

        CompletionClaimProvenanceGate.Assessment a =
                CompletionClaimProvenanceGate.evaluate("Everything compiles cleanly and all checks passed.", tracker);

        assertTrue(a.needsEvidence());
        assertEquals(2L, a.currentEditGeneration());
        assertEquals(0, a.passingPostEditReceipts());
        assertEquals(1, a.stalePassingReceipts());
        String prompt = CompletionClaimProvenanceGate.turnEndCorrectionPrompt(a, 1, 2);
        assertTrue(prompt.contains("STALE"));
    }

    @Test
    void failingPostEditVerificationDoesNotSatisfyClaim() {
        CompletionClaimProvenanceGate.Tracker tracker = new CompletionClaimProvenanceGate.Tracker();
        tracker.observeToolOutcome("write", "{\"file_path\":\"src/New.java\"}", true, workDir);
        tracker.observeToolOutcome("bash", "{\"command\":\"pytest tests/\"}", false, workDir);

        CompletionClaimProvenanceGate.Assessment a =
                CompletionClaimProvenanceGate.evaluate("All unit tests passed with 0 failures.", tracker);

        assertTrue(a.needsEvidence());
        assertEquals(1, a.failingPostEditReceipts());
        assertEquals(0, a.passingPostEditReceipts());
    }

    @Test
    void lspCheckPassSatisfiesProvenanceGate() {
        CompletionClaimProvenanceGate.Tracker tracker = new CompletionClaimProvenanceGate.Tracker();
        tracker.observeToolOutcome("mcp_kompile_edit", "{\"file_path\":\"src/App.java\"}", true, workDir);
        tracker.observeToolOutcome("lsp", "{\"action\":\"check\",\"file_paths\":[\"src/App.java\"]}", true, workDir);

        CompletionClaimProvenanceGate.Assessment a =
                CompletionClaimProvenanceGate.evaluate("Verified and clean.", tracker);

        assertFalse(a.needsEvidence());
        assertEquals(1, a.passingPostEditReceipts());
    }

    @Test
    void nonVerificationBashCommandDoesNotCountAsVerification() {
        CompletionClaimProvenanceGate.Tracker tracker = new CompletionClaimProvenanceGate.Tracker();
        tracker.observeToolOutcome("edit", "{\"file_path\":\"src/App.java\"}", true, workDir);
        tracker.observeToolOutcome("bash", "{\"command\":\"git status --short\"}", true, workDir);

        CompletionClaimProvenanceGate.Assessment a =
                CompletionClaimProvenanceGate.evaluate("All tests pass.", tracker);

        assertTrue(a.needsEvidence());
        assertEquals(0, tracker.receipts().size());
    }

    @Test
    void hedgedOrCaveatedStatementsAreNotFlagged() {
        CompletionClaimProvenanceGate.Tracker tracker = new CompletionClaimProvenanceGate.Tracker();
        tracker.observeToolOutcome("edit", "{\"file_path\":\"src/App.java\"}", true, workDir);

        assertFalse(CompletionClaimProvenanceGate.evaluate(
                "Updated src/App.java. I have not verified that all tests pass yet.", tracker).needsEvidence());
        assertFalse(CompletionClaimProvenanceGate.evaluate(
                "Applied the patch; did not run tests so build succeeded is unverified.", tracker).needsEvidence());
        assertFalse(CompletionClaimProvenanceGate.evaluate(
                "Edited src/App.java as requested.", tracker).needsEvidence());
    }

    @Test
    void turnResetClearsPreviousEditsAndReceipts() {
        CompletionClaimProvenanceGate.Tracker tracker = new CompletionClaimProvenanceGate.Tracker();
        tracker.observeToolOutcome("edit", "{\"file_path\":\"src/App.java\"}", true, workDir);
        tracker.observeToolOutcome("bash", "{\"command\":\"mvn test\"}", true, workDir);
        assertTrue(tracker.hasEdits());

        tracker.resetForTurn();
        assertFalse(tracker.hasEdits());
        assertTrue(tracker.receipts().isEmpty());
        assertTrue(tracker.modifiedFiles().isEmpty());
    }
}
