/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.common.chat.vcc;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ViewOrientedConversationCompilerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void threeViewsShareOneLineNumberCoordinateSystem() {
        List<VccRecord> records = List.of(
                VccRecord.user("I have two pets.\nOne is a dog named Buddy and a cat named Whiskers."),
                VccRecord.thinking("msg-1", "The user wants a pet tracking module.\nThey have a dog (Buddy)."),
                VccRecord.assistant("msg-1", "Sure! Let me check if there's an existing file."),
                VccRecord.toolCall("msg-1", "Read", "toolu_0000tu01",
                        "{\"file_path\":\"src/pets.py\"}", null),
                VccRecord.toolResult("Read", "toolu_0000tu01",
                        "1→class Existing:\n2→    pass", false),
                VccRecord.thinking("msg-2", "The dog needs walk tracking."),
                VccRecord.assistant("msg-2", "I'll create a module with Dog and Cat classes."),
                VccRecord.toolCall("msg-2", "Write", "toolu_0000tu02",
                        "{\"file_path\":\"src/pets.py\",\"content\":\"class Dog:\\n    kind = 'dog'\\nclass Cat:\\n    kind = 'cat'\"}",
                        null),
                VccRecord.toolResult("Write", "toolu_0000tu02", "File written successfully.", false),
                VccRecord.assistant("msg-3", "Created src/pets.py.")
        );

        ViewOrientedConversationCompiler.CompiledConversation compiled =
                ViewOrientedConversationCompiler.compile(records, MAPPER);

        String full = compiled.fullView();
        List<String> fullLines = compiled.fullViewLines();
        assertEquals(fullLines.size(), compiled.totalLines());
        assertTrue(full.contains(">>>thinking"));
        assertTrue(full.contains(">>>tool_call Read:00tu01"));
        assertTrue(full.contains("file_path: src/pets.py"));
        // Read tool digits→ prefix stripped to recover original source
        assertTrue(full.contains("class Existing:\n    pass"), full);
        assertFalse(full.contains("1→class Existing:"));
        // Multi-line tool argument uses YAML-style block scalar
        assertTrue(full.contains("content: |\n  class Dog:"), full);

        // UI View merges consecutive assistant turns, elides thinking & tool bodies, emits exact pointers
        String ui = compiled.uiView("trace");
        assertTrue(ui.contains("[user]"), ui);
        assertTrue(ui.contains("[assistant]"), ui);
        assertFalse(ui.contains(">>>thinking"), ui);
        assertFalse(ui.contains("class Existing:"), ui);
        assertEquals(1, countOccurrences(ui, "[assistant]"),
                "Consecutive assistant sections must be merged into one UI turn:\n" + ui);

        // Verify Read pointer resolves directly into Full View
        Matcher readPtr = Pattern.compile("\\* Read \"src/pets\\.py\" \\(trace:(\\d+)-(\\d+),(\\d+)-(\\d+)\\)")
                .matcher(ui);
        assertTrue(readPtr.find(), "Expected Read summary with call and result line ranges:\n" + ui);
        int callStart = Integer.parseInt(readPtr.group(1));
        int callEnd = Integer.parseInt(readPtr.group(2));
        int resStart = Integer.parseInt(readPtr.group(3));
        int resEnd = Integer.parseInt(readPtr.group(4));
        assertTrue(fullLines.get(callStart - 1).startsWith(">>>tool_call Read:00tu01"));
        assertEquals("<<<tool_call", fullLines.get(callEnd - 1));
        assertTrue(fullLines.get(resStart - 1).startsWith("[tool] Read:00tu01"));
        assertEquals("    pass", fullLines.get(resEnd - 1));

        // Adaptive view (document modality) keeps skeleton & exact full-view line numbers
        Pattern dog = Pattern.compile("dog");
        String adaptive = compiled.adaptiveView(dog, "trace");
        assertTrue(adaptive.contains("[user]"), adaptive);
        assertTrue(adaptive.contains(">>>thinking"), adaptive);
        assertTrue(adaptive.contains(">>>tool_call Write:00tu02"), adaptive);
        assertFalse(adaptive.contains("class Cat"), adaptive);

        // Every matched line number in adaptive view resolves identically to fullViewLines
        for (ViewOrientedConversationCompiler.AdaptiveMatch m : compiled.adaptiveMatches(dog)) {
            assertTrue(m.startLine() >= 1 && m.endLine() <= fullLines.size());
            for (ViewOrientedConversationCompiler.MatchedLine ml : m.matchedLines()) {
                assertEquals(fullLines.get(ml.lineNumber() - 1), ml.lineText());
            }
        }

        // Transposed view (index modality) tags each matched block with its semantic role
        String transposed = compiled.transposedView(dog, "trace", false);
        assertTrue(transposed.contains("[user]"), transposed);
        assertTrue(transposed.contains("[thinking]"), transposed);
        assertTrue(transposed.contains("[tool_call]"), transposed);

        // sliceFullView resolves pointer ranges accurately
        String sliced = compiled.sliceFullView(callStart, callEnd);
        assertTrue(sliced.contains(">>>tool_call Read:00tu01"), sliced);
        assertTrue(sliced.contains("file_path: src/pets.py"), sliced);
    }

    @Test
    void filtersHarnessXmlInternalToolsAndAnsiNoiseInUiView() {
        List<VccRecord> records = List.of(
                VccRecord.user("<system-reminder>Internal reminder</system-reminder>"),
                VccRecord.user("<kompile_reminders>Rule 1</kompile_reminders>\nFix the \u001B[31mred\u001B[0m bug."),
                VccRecord.toolCall("m1", "TodoWrite", "tid-1", "{\"todos\":[]}", null),
                VccRecord.toolResult("TodoWrite", "tid-1", "ok", false),
                VccRecord.assistant("m1", "Fixed the bug.")
        );

        ViewOrientedConversationCompiler.CompiledConversation compiled =
                ViewOrientedConversationCompiler.compile(records, MAPPER);
        String ui = compiled.uiView("ref");

        assertFalse(ui.contains("Internal reminder"), ui);
        assertFalse(ui.contains("Rule 1"), ui);
        assertFalse(ui.contains("TodoWrite"), ui);
        assertFalse(ui.contains("\u001B"), ui);
        assertTrue(ui.contains("Fix the red bug."), ui);
        assertTrue(ui.contains("Fixed the bug."), ui);
    }

    @Test
    void lexClaudeJsonlDropsNoiseMergesAssistantChunksAndSplitsCompactBoundaries() {
        List<String> jsonl = List.of(
                "{\"type\":\"progress\",\"data\":{}}",
                "{\"type\":\"system\",\"subtype\":\"api_error\",\"content\":\"retry\"}",
                "{\"type\":\"user\",\"message\":{\"content\":\"First epoch question\"}}",
                "{\"type\":\"assistant\",\"message\":{\"id\":\"a1\",\"content\":[{\"type\":\"thinking\",\"thinking\":\"step 1\"}]}}",
                "{\"type\":\"assistant\",\"message\":{\"id\":\"a1\",\"content\":[{\"type\":\"text\",\"text\":\"First epoch answer\"}]}}",
                "{\"type\":\"system\",\"subtype\":\"compact_boundary\"}",
                "{\"type\":\"user\",\"isCompactSummary\":true,\"message\":{\"content\":\"line1\\nline2\"}}",
                "{\"type\":\"user\",\"message\":{\"content\":\"Second epoch question\"}}",
                "{\"type\":\"assistant\",\"message\":{\"id\":\"a2\",\"content\":[{\"type\":\"text\",\"text\":\"Second epoch answer\"}]}}"
        );

        List<VccRecord> records = VccRecord.lexClaudeJsonl(jsonl, MAPPER);
        List<ViewOrientedConversationCompiler.CompiledConversation> chains =
                ViewOrientedConversationCompiler.compileChains(records, MAPPER);

        assertEquals(2, chains.size());
        assertTrue(chains.get(0).fullView().contains("First epoch question"));
        assertTrue(chains.get(0).fullView().contains("step 1"));
        assertTrue(chains.get(0).fullView().contains("First epoch answer"));
        assertEquals(1, countOccurrences(chains.get(0).fullView(), "[assistant]"));

        assertTrue(chains.get(1).fullView().contains("[compact summary — 2 lines]"));
        assertTrue(chains.get(1).fullView().contains("Second epoch question"));
        assertTrue(chains.get(1).fullView().contains("Second epoch answer"));
    }

    @Test
    void truncatesLongTextInUiViewWithFullViewPointer() {
        StringBuilder longUser = new StringBuilder();
        for (int i = 1; i <= 40; i++) {
            longUser.append("word").append(i).append(' ');
        }
        ViewOrientedConversationCompiler.CompiledConversation compiled =
                ViewOrientedConversationCompiler.compile(List.of(
                        VccRecord.user(longUser.toString().trim()),
                        VccRecord.assistant("Done.")
                ), MAPPER);

        String ui = compiled.uiView("h1", 10, 12);
        assertTrue(ui.contains("...(truncated from h1:3-3)"), ui);
        // Full view retains the complete lossless text
        assertTrue(compiled.fullView().contains("word40"));
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
