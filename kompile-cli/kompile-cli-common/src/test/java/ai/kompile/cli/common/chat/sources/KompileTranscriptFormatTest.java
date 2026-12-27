/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.common.chat.sources;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KompileTranscriptFormatTest {

    @TempDir
    Path tempDir;

    @Test
    void missingTranscriptHasNoTitleOverride() throws Exception {
        assertEquals("(untitled)", KompileTranscriptFormat.readHeader(null).title());
        org.junit.jupiter.api.Assertions.assertNull(KompileTranscriptFormat.readTitleOverride(null));
    }

    @Test
    void roundTripsMultilineAndMultiParagraphTurns() throws Exception {
        Path transcript = tempDir.resolve("session.txt");
        try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(
                transcript, StandardCharsets.UTF_8))) {
            writer.println("──── Conversation: session ────");
            writer.println("Started: 2026-08-11 10:00:00");
            writer.println("Agent:   kompile");
            writer.println("CWD:     " + tempDir);
            writer.println();
            writer.println("──────────────────────────────────");
            writer.println();
            KompileTranscriptFormat.writeTurn(writer, "user", "first line\n\nthird line");
            KompileTranscriptFormat.writeTurn(writer, "assistant", "first paragraph\n\nsecond paragraph");
        }

        List<ChatTurn> turns = KompileTranscriptFormat.readTurns(transcript);

        assertEquals(2, turns.size());
        assertEquals("first line\n\nthird line", turns.get(0).content());
        assertEquals("first paragraph\n\nsecond paragraph", turns.get(1).content());
        assertEquals(2, KompileTranscriptFormat.countTurns(transcript));
        assertEquals(tempDir.toAbsolutePath().normalize(),
                KompileTranscriptFormat.resolveWorkingDirectory(transcript).orElseThrow());
    }

    @Test
    void parsesLegacyMultilineTurnsAndAssistantParagraphs() throws Exception {
        Path transcript = tempDir.resolve("legacy.txt");
        Files.writeString(transcript, """
                ──── Conversation: legacy ────
                Started: 2026-08-11 10:00:00
                Agent:   kompile

                ──────────────────────────────────

                > first user line
                second user line

                first assistant paragraph

                second assistant paragraph

                > next question

                final answer

                """, StandardCharsets.UTF_8);

        List<ChatTurn> turns = KompileTranscriptFormat.readTurns(transcript);

        assertEquals(4, turns.size());
        assertEquals("first user line\nsecond user line", turns.get(0).content());
        assertEquals("first assistant paragraph\n\nsecond assistant paragraph", turns.get(1).content());
        assertEquals("next question", turns.get(2).content());
        assertEquals("final answer", turns.get(3).content());
    }

    @Test
    void ignoresOperationalMetadataBetweenTurns() throws Exception {
        Path transcript = tempDir.resolve("metadata.txt");
        Files.writeString(transcript, """
                ──── Conversation: metadata ────
                Started: 2026-08-11 10:00:00
                Agent:   claude
                CWD:     /tmp/project

                ──────────────────────────────────

                > hello

                [agent:claude]
                < hi there

                  [completed in 15ms]
                [tool:read] ok (2ms)
                [harvested:native-session]

                """, StandardCharsets.UTF_8);

        List<ChatTurn> turns = KompileTranscriptFormat.readTurns(transcript);

        assertEquals(List.of(
                new ChatTurn("user", "hello"),
                new ChatTurn("assistant", "hi there")), turns);
    }

    @Test
    void explicitTitleOverrideKeepsFullTitleWithoutRewritingLiveTranscript() throws Exception {
        Path transcript = tempDir.resolve("renamed.txt");
        String content = "> Original prompt\n[title] Older title\n";
        Files.writeString(transcript, content);
        String title = "Long title ".repeat(30) + "important ending";
        assertEquals(title, KompileTranscriptFormat.writeTitleOverride(transcript, title));
        assertEquals(title, KompileTranscriptFormat.readHeader(transcript).title());
        assertEquals(content, Files.readString(transcript));
        Files.writeString(transcript, "[title] Later automatic title\n", java.nio.file.StandardOpenOption.APPEND);
        assertEquals(title, KompileTranscriptFormat.readHeader(transcript).title());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> KompileTranscriptFormat.writeTitleOverride(transcript, "  \n\t "));
        Path pending = tempDir.resolve("before-first-turn.txt");
        KompileTranscriptFormat.writeTitleOverride(pending, "Before first turn");
        assertEquals("Before first turn", KompileTranscriptFormat.readHeader(pending).title());
    }

    @Test
    void titlesUseThePromptAndLatestExplicitRenameNotTheTimestamp() throws Exception {
        Path transcript = tempDir.resolve("titles.txt");
        Files.writeString(transcript, "Started: 2026-10-06 10:00:00\n> <kompile_reminders>\n> rule\n> </kompile_reminders>\n> <command-name>/status</command-name>\n> Fix the sidebar\n\n< Done\n");
        assertEquals("Fix the sidebar", KompileTranscriptFormat.readHeader(transcript).title());
        Files.writeString(transcript, "[title] First title\n[title] Renamed sidebar\n", java.nio.file.StandardOpenOption.APPEND);
        assertEquals("Renamed sidebar", KompileTranscriptFormat.readHeader(transcript).title());
        assertEquals("Done", KompileTranscriptFormat.readTurns(transcript).get(1).content());
        Files.writeString(transcript, "Started: 2026-10-06 10:00:00\n");
        assertEquals("(untitled)", KompileTranscriptFormat.readHeader(transcript).title());
    }

    @Test
    void extractsEnforcerUserPromptFromLegacyAndPrefixedTranscripts() throws Exception {
        Path transcript = tempDir.resolve("enforcer.txt");
        for (String prefix : List.of("", "> ")) {
            Files.writeString(transcript, "> # Enforcer-Controlled Task\n" + prefix + "## Policy\n"
                    + prefix + "policy text\n" + prefix + "## User Prompt\n" + prefix + "Investigate titles\n");
            assertEquals("Investigate titles", KompileTranscriptFormat.readHeader(transcript).title());
        }
    }

    @Test
    void usesWorkingDirectoryRecordedWhenLegacyTranscriptIsResumed() throws Exception {
        Path resumedProject = tempDir.resolve("resumed-project");
        Path transcript = tempDir.resolve("resumed.txt");
        Files.writeString(transcript, """
                ──── Conversation: resumed ────
                Started: 2026-08-11 10:00:00
                Agent:   kompile

                ──────────────────────────────────

                > original question

                CWD: this is assistant content, not metadata

                [resumed 2026-08-11 11:00:00]
                CWD:     %s

                > follow-up

                answer

                """.formatted(resumedProject), StandardCharsets.UTF_8);

        assertEquals(resumedProject.toAbsolutePath().normalize(),
                KompileTranscriptFormat.resolveWorkingDirectory(transcript).orElseThrow());
    }

    @Test
    void readHeaderAndHarvestedCollectsMarkersInOnePassWithoutDisturbingTheHeader() throws Exception {
        Path transcript = tempDir.resolve("markers.txt");
        Files.writeString(transcript, """
                ──── Conversation: markers ────
                Started: 2026-11-14 10:00:00
                Agent:   kompile
                CWD:     /tmp/project

                ──────────────────────────────────

                > fix the thing

                [harvested:native-a]

                answer

                [harvested:native-b]
                [harvested-not-a-marker]
                """, StandardCharsets.UTF_8);

        var merged = KompileTranscriptFormat.readHeaderAndHarvested(transcript);

        assertEquals("fix the thing", merged.header().title());
        assertEquals("kompile", merged.header().agent());
        assertEquals("/tmp/project", merged.header().workingDirectory());
        assertEquals(List.of("native-a", "native-b"), merged.harvested());
        // readHeader stays consistent with the merged pass.
        assertEquals(merged.header().title(), KompileTranscriptFormat.readHeader(transcript).title());
    }

    @Test
    void readHeaderAndHarvestedOnMissingFileReturnsUntitledAndEmptyMarkers() throws Exception {
        var merged = KompileTranscriptFormat.readHeaderAndHarvested(null);
        assertEquals("(untitled)", merged.header().title());
        assertEquals(List.of(), merged.harvested());
    }

    @Test
    void roundTripsPerTurnTimestampsWithoutAffectingTitleExtraction() throws Exception {
        Path transcript = tempDir.resolve("timestamps.txt");
        java.time.Instant userTime = java.time.Instant.parse("2026-12-01T08:15:30Z");
        java.time.Instant assistantTime = java.time.Instant.parse("2026-12-01T08:15:45Z");
        try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(
                transcript, StandardCharsets.UTF_8))) {
            writer.println("──── Conversation: timestamps ────");
            writer.println("Started: 2026-12-01 08:15:00");
            writer.println("Agent:   kompile");
            writer.println();
            writer.println("──────────────────────────────────");
            writer.println();
            KompileTranscriptFormat.writeTurn(writer, "user", "Check the build", userTime);
            KompileTranscriptFormat.writeTurn(writer, "assistant", "Build is green", assistantTime);
        }

        List<ChatTurn> turns = KompileTranscriptFormat.readTurns(transcript);

        assertEquals(2, turns.size());
        assertEquals("user", turns.get(0).role());
        assertEquals("Check the build", turns.get(0).content());
        assertEquals(userTime, turns.get(0).timestamp());
        assertEquals("assistant", turns.get(1).role());
        assertEquals("Build is green", turns.get(1).content());
        assertEquals(assistantTime, turns.get(1).timestamp());
        assertEquals("Check the build", KompileTranscriptFormat.readHeader(transcript).title());
    }

    @Test
    void roundTripsPerTurnThinkingWithoutPollutingModelFacingReadTurnsOrSummary() throws Exception {
        Path transcript = tempDir.resolve("thinking.txt");
        java.time.Instant t1 = java.time.Instant.parse("2026-12-20T09:00:00Z");
        java.time.Instant t2 = java.time.Instant.parse("2026-12-20T09:01:00Z");
        java.time.Instant t3 = java.time.Instant.parse("2026-12-20T09:02:00Z");
        java.time.Instant t4 = java.time.Instant.parse("2026-12-20T09:03:00Z");
        try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(
                transcript, StandardCharsets.UTF_8))) {
            writer.println("──── Conversation: thinking ────");
            writer.println("Started: 2026-12-20 09:00:00");
            writer.println("Agent:   coder");
            writer.println("CWD:     /tmp/repo");
            writer.println();
            writer.println("──────────────────────────────────");
            writer.println();
            KompileTranscriptFormat.writeTurn(writer, "user", "Explain local serving", t1);
            writer.println("[agent:coder]");
            KompileTranscriptFormat.writeTurn(writer, "assistant", "Local serving runs in-process.",
                    "Step 1: check config\n\nStep 2: verify transport", t2);
            KompileTranscriptFormat.writeTurn(writer, "user", "Second question", t3);
            writer.println("[agent:coder]");
            KompileTranscriptFormat.writeTurn(writer, "assistant", "Second answer", "Second reasoning", t4);
        }

        // Model-facing readTurns must NOT include thinking text.
        List<ChatTurn> plainTurns = KompileTranscriptFormat.readTurns(transcript);
        assertEquals(4, plainTurns.size());
        assertEquals("Local serving runs in-process.", plainTurns.get(1).content());
        assertEquals("Second answer", plainTurns.get(3).content());

        // Rich turns retain per-turn thinking on every assistant turn.
        List<ChatSourceAdapter.RichTurn> richTurns = KompileTranscriptFormat.readRichTurns(transcript);
        assertEquals(4, richTurns.size());
        assertEquals(null, richTurns.get(0).thinking());
        assertEquals("Local serving runs in-process.", richTurns.get(1).content());
        assertEquals("Step 1: check config\n\nStep 2: verify transport", richTurns.get(1).thinking());
        assertEquals(t2, richTurns.get(1).timestamp());
        assertEquals("Second answer", richTurns.get(3).content());
        assertEquals("Second reasoning", richTurns.get(3).thinking());
        assertEquals(t4, richTurns.get(3).timestamp());

        // Summary metadata and header stay accurate and unaffected by [thinking] lines.
        KompileTranscriptFormat.SummaryMetadata summary = KompileTranscriptFormat.readSummaryMetadata(transcript);
        assertEquals("Explain local serving", summary.header().title());
        assertEquals(4, summary.turnCount());
    }

    @Test
    void roundTripsThinkingOnlyAssistantTurnInRichTurnsOnly() throws Exception {
        Path transcript = tempDir.resolve("thinking-only.txt");
        try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(
                transcript, StandardCharsets.UTF_8))) {
            KompileTranscriptFormat.writeTurn(writer, "user", "Inspect", java.time.Instant.parse("2026-12-20T09:00:00Z"));
            KompileTranscriptFormat.writeTurn(writer, "assistant", "", "Only thought before stop",
                    java.time.Instant.parse("2026-12-20T09:00:05Z"));
        }

        assertEquals(1, KompileTranscriptFormat.readTurns(transcript).size());
        List<ChatSourceAdapter.RichTurn> rich = KompileTranscriptFormat.readRichTurns(transcript);
        assertEquals(2, rich.size());
        assertEquals("", rich.get(1).content());
        assertEquals("Only thought before stop", rich.get(1).thinking());
    }

    @Test
    void roundTripsCompactionDividersInRichTurnsWithoutEnteringModelHistory() throws Exception {
        Path transcript = tempDir.resolve("compaction.txt");
        java.time.Instant t1 = java.time.Instant.parse("2026-12-27T09:00:00Z");
        java.time.Instant t2 = java.time.Instant.parse("2026-12-27T09:01:00Z");
        java.time.Instant t3 = java.time.Instant.parse("2026-12-27T09:02:00Z");
        String compactionJson = "{\"tokensBefore\":24000,\"tokensAfter\":5200,\"contextWindow\":32768,\"model\":\"EXAONE-3.5-32B\",\"usedFallback\":false,\"summary\":\"Summary\"}";
        try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(
                transcript, StandardCharsets.UTF_8))) {
            writer.println("──── Conversation: compaction ────");
            writer.println("Started: 2026-12-27 09:00:00");
            writer.println("Agent:   coder");
            writer.println("CWD:     /tmp/repo");
            writer.println();
            writer.println("──────────────────────────────────");
            writer.println();
            KompileTranscriptFormat.writeTurn(writer, "user", "Translate chapter 6", t1);
            KompileTranscriptFormat.writeCompaction(writer, compactionJson, t2);
            KompileTranscriptFormat.writeTurn(writer, "assistant", "Chapter 6 translation", t3);
        }

        // Model-facing readTurns must exclude compaction dividers.
        List<ChatTurn> plain = KompileTranscriptFormat.readTurns(transcript);
        assertEquals(2, plain.size());
        assertEquals("user", plain.get(0).role());
        assertEquals("assistant", plain.get(1).role());
        assertEquals("Translate chapter 6", KompileTranscriptFormat.readHeader(transcript).title());

        // Rich UI turns preserve the compaction divider in order.
        List<ChatSourceAdapter.RichTurn> rich = KompileTranscriptFormat.readRichTurns(transcript);
        assertEquals(3, rich.size());
        assertEquals("compaction", rich.get(1).role());
        assertEquals(compactionJson, rich.get(1).content());
        assertEquals(t2, rich.get(1).timestamp());
    }
}
