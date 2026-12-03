/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryToolContextSelectionTest {

    @Test
    void anIndexWithinBudgetIsInjectedVerbatim() {
        String index = "# Kompile Memory Index\n\nFree-form note kept as written.\n- [a](a.md) — [project] a\n";
        assertEquals(index.strip(), MemoryTool.selectIndexForContext(index, 6_000));
    }

    @Test
    void aLargeIndexKeepsStandingRulesAndTheNewestEntriesNotTheOldest() {
        StringBuilder index = new StringBuilder("# Kompile Memory Index\n\n## Standing guidance\n");
        index.append("- [plan-first](plan.md) — [reference] plan before changes\n");
        index.append("\n## Current entries (new saves append below)\n");
        for (int i = 0; i < 400; i++) {
            index.append("- [entry-").append(i).append("](entry_").append(i).append(".md) — [project] note ")
                    .append(i).append('\n');
        }
        index.append("- [late-feedback](late.md) — [feedback] never guess\n");
        index.append("- [newest](newest.md) — [project] the memory saved last\n");

        String selected = MemoryTool.selectIndexForContext(index.toString(), 3_000);
        assertTrue(selected.length() <= 3_000, "length " + selected.length());
        assertTrue(selected.startsWith("(403 entries, selected"), selected);
        assertTrue(selected.contains("plan before changes"), "standing section is pinned");
        assertTrue(selected.contains("never guess"), "feedback entries are pinned wherever they sit");
        assertTrue(selected.contains("the memory saved last"), "the newest save is visible");
        assertTrue(selected.contains("note 399"), selected);
        assertFalse(selected.contains("note 0\n"), "the oldest entries give way first");
        // Emitted newest first: the last save leads the unpinned entries, and each
        // subsequent one is older than the last. The wire used to iterate the chosen
        // lines in index order, which put the newest next to the cut.
        assertTrue(selected.indexOf("the memory saved last") < selected.indexOf("note 399"),
                "the newest save is listed before older entries:\n" + selected);
        assertTrue(selected.indexOf("note 399") < selected.indexOf("note 398"), selected);
        assertTrue(selected.indexOf("note 398") < selected.indexOf("note 397"), selected);
        // Pinned rules stay ahead of every unpinned entry, themselves newest first:
        // late-feedback sits lower in the index than plan-first, so it leads the pinned group.
        assertTrue(selected.indexOf("never guess") < selected.indexOf("the memory saved last"),
                "pinned feedback precedes unpinned entries");
        assertTrue(selected.indexOf("never guess") < selected.indexOf("plan before changes"),
                "pinned rules are emitted newest first");
    }

    @Test
    void anOversizedFreeFormFileIsCutWithANotice() {
        String text = "word ".repeat(2_000);
        String selected = MemoryTool.selectIndexForContext(text, 500);
        assertTrue(selected.endsWith("... (index truncated)"), selected);
        assertTrue(selected.length() <= 500 + "\n... (index truncated)".length());
    }

    @Test
    void longEntriesAreClipped() {
        StringBuilder index = new StringBuilder();
        for (int i = 0; i < 50; i++) index.append("- [e").append(i).append("](e.md) — ").append("z".repeat(500)).append('\n');
        String selected = MemoryTool.selectIndexForContext(index.toString(), 2_000);
        for (String line : selected.split("\n")) assertTrue(line.length() <= 240, line);
    }

    @Test
    void oneEntryThatNoLongerFitsDoesNotStarveTheOlderOnes() {
        // Walked newest first: newest (57 chars) fits, bulky (clipped to 240) does not,
        // entry-11 (44) and entry-10 (44) fit, entry-9 would not. Room is 150, i.e. budget
        // 274 after the 124-char notice. The walk used to stop at the first misfit, so
        // only `newest` survived and every older entry was starved by one oversized line.
        StringBuilder index = new StringBuilder("# Index\n\n## Entries\n");
        for (int i = 0; i < 12; i++) {
            index.append("- [entry-").append(i).append("](entry_").append(i).append(".md) — [project] note ")
                    .append(i).append('\n');
        }
        index.append("- [bulky](bulky.md) — [project] ").append("x".repeat(230)).append('\n');
        index.append("- [newest](newest.md) — [project] the memory saved last\n");

        String selected = MemoryTool.selectIndexForContext(index.toString(), 274);
        assertTrue(selected.length() <= 274, "length " + selected.length());
        assertTrue(selected.contains("the memory saved last"), selected);
        assertTrue(selected.contains("note 11"), "the walk continues past the oversized entry:\n" + selected);
        assertTrue(selected.contains("note 10"), selected);
        assertFalse(selected.contains("note 9"), "budget still bounds the selection:\n" + selected);
        assertFalse(selected.contains("bulky"), "oversized entry is skipped, not forced in");
        assertTrue(selected.indexOf("the memory saved last") < selected.indexOf("note 11"), selected);
        assertTrue(selected.indexOf("note 11") < selected.indexOf("note 10"), selected);
    }
}
