/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.chat.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryCompactorTest {

    @TempDir
    Path tempDir;

    @Test
    void seriesKeyDropsDatesAndAttemptNumbersButNeedsTwoWords() {
        assertEquals("build_kompile_mobile_vulkan",
                MemoryCompactor.seriesKey("build_2026_07_18_kompile_mobile_vulkan_attempt_1"));
        assertEquals("build_kompile_mobile_vulkan",
                MemoryCompactor.seriesKey("build-2026-07-18-kompile-mobile-vulkan-attempt-3"));
        assertEquals("gemma_e2b", MemoryCompactor.seriesKey("gemma-e2b-attempt-2026-08-30"));
        assertNull(MemoryCompactor.seriesKey("fix_2"));
        assertNull(MemoryCompactor.seriesKey(null));
    }

    @Test
    void planGroupsSeriesAndNearDuplicatesWithinATypeAndWritesNothing() throws Exception {
        Path dir = memoryDir();
        write(dir, "build_2026_07_18_vulkan_apk_attempt_1.md", "feedback", "vulkan apk attempt 1",
                "Vulkan APK build blocked by tokenizers FFI library for the aarch64 target.", 1);
        write(dir, "build_2026_07_18_vulkan_apk_attempt_2.md", "feedback", "vulkan apk attempt 2",
                "Vulkan APK build exposed Kotlin AAR API mismatch after the tokenizers FFI fix for aarch64.", 2);
        write(dir, "never_guess.md", "feedback", "never guess",
                "Never guess what the user meant; ask a clarifying question and search the files first.", 3);
        write(dir, "dont_guess_ask.md", "feedback", "dont guess ask",
                "Never guess what the user meant: ask a clarifying question and search the files first.", 4);
        // Same words, different type: a project fact is not a feedback rule.
        write(dir, "guessing_fact.md", "project", "guessing fact",
                "Never guess what the user meant; ask a clarifying question and search the files first.", 5);
        write(dir, "unrelated.md", "feedback", "unrelated", "Heavy builds run in the foreground.", 6);
        String indexBefore = Files.readString(dir.resolve("MEMORY.md"));

        MemoryCompactor.Plan plan = MemoryCompactor.plan(dir);

        assertEquals(6, plan.scanned());
        assertEquals(2, plan.groups().size(), plan.render(false));
        assertEquals(2, plan.filesRemoved());
        MemoryCompactor.Group series = group(plan, "build_2026_07_18_vulkan_apk_attempt_2.md");
        assertEquals(List.of("build_2026_07_18_vulkan_apk_attempt_1.md"), fileNames(series.merged()));
        assertTrue(series.reason().startsWith("same series"), series.reason());
        MemoryCompactor.Group rule = group(plan, "dont_guess_ask.md");
        assertEquals(List.of("never_guess.md"), fileNames(rule.merged()));
        assertTrue(plan.render(false).contains("Dry run"));
        assertEquals(7, countFiles(dir));
        assertEquals(indexBefore, Files.readString(dir.resolve("MEMORY.md")));
    }

    @Test
    void applyKeepsNewestFileAddsOnlyNovelParagraphsBacksUpAndRepairsTheIndex() throws Exception {
        Path dir = memoryDir();
        write(dir, "deploy_check_2026_09_01.md", "project", "deploy check",
                "Redeploy with ./redeploy.sh from the repo root.\n\nThe cuda variant needs the backend flag.", 1);
        write(dir, "deploy_check_2026_10_01.md", "project", "deploy check",
                "Redeploy with ./redeploy.sh from the repo root.\n\nDelete .boot-inf-extracted after swapping jars.", 2);
        Files.writeString(dir.resolve("MEMORY.md"), String.join("\n",
                "# Index",
                "- [deploy check](deploy_check_2026_09_01.md) — [project] old",
                "- [deploy check](deploy_check_2026_10_01.md) — [project] new",
                "- [deploy check](deploy_check_2026_10_01.md) — [project] new again",
                "- [gone](missing_file.md) — [project] dangling",
                "- Deploy: [old](deploy_check_2026_09_01.md) · [new](deploy_check_2026_10_01.md)",
                ""));

        MemoryCompactor.Plan plan = MemoryCompactor.apply(dir);

        assertEquals(1, plan.filesRemoved());
        assertFalse(Files.exists(dir.resolve("deploy_check_2026_09_01.md")));
        String survivor = Files.readString(dir.resolve("deploy_check_2026_10_01.md"));
        assertTrue(survivor.startsWith("---\nname: deploy check\n"), survivor);
        assertTrue(survivor.contains("Delete .boot-inf-extracted after swapping jars."));
        assertTrue(survivor.contains("The cuda variant needs the backend flag."));
        assertEquals(1, occurrences(survivor, "Redeploy with ./redeploy.sh"), survivor);
        assertTrue(survivor.contains("## Merged from: deploy check (deploy_check_2026_09_01.md"), survivor);

        assertNotNull(plan.backup());
        assertTrue(Files.exists(plan.backup().resolve("deploy_check_2026_09_01.md")));
        assertTrue(Files.exists(plan.backup().resolve("MEMORY.md")));
        assertFalse(plan.backup().startsWith(dir), "backups must live outside the memory directory");

        String index = Files.readString(dir.resolve("MEMORY.md"));
        assertFalse(index.contains("](deploy_check_2026_09_01.md)"), index);
        assertFalse(index.contains("missing_file.md"), index);
        assertEquals(1, occurrences(index, "- [deploy check](deploy_check_2026_10_01.md)"), index);
        assertTrue(index.contains("- Deploy: [old](deploy_check_2026_10_01.md) · [new](deploy_check_2026_10_01.md)"),
                index);

        assertTrue(MemoryCompactor.plan(dir).isEmpty(), "a second compaction finds nothing left to merge");
    }

    @Test
    void repeatedMergesNeverNestMergeHeadings() throws Exception {
        Path dir = memoryDir();
        String shared = "Release artifacts and installers live on getkompile.com behind the download page.";
        write(dir, "release_notes_v1.md", "reference", "release notes", shared + "\n\nOld mirror is retired.", 1);
        write(dir, "release_notes_v2.md", "reference", "release notes", shared + "\n\nR2 bucket holds the dist.", 2);
        MemoryCompactor.apply(dir);
        // The merge rewrote v2 just now; keep it older than the memory saved next.
        Files.setLastModifiedTime(dir.resolve("release_notes_v2.md"),
                FileTime.fromMillis(1_700_000_000_000L + 2 * 60_000L));
        write(dir, "release_notes_v3.md", "reference", "release notes",
                shared + "\n\nCDN purge after each upload.", 3);

        MemoryCompactor.apply(dir);

        String survivor = Files.readString(dir.resolve("release_notes_v3.md"));
        assertEquals(1, occurrences(survivor, "## Merged from:"), survivor);
        assertTrue(survivor.contains("Old mirror is retired."));
        assertTrue(survivor.contains("R2 bucket holds the dist."));
    }

    private Path memoryDir() throws Exception {
        Path dir = tempDir.resolve(".kompile").resolve("memory");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("MEMORY.md"), "# Index\n");
        return dir;
    }

    private static void write(Path dir, String file, String type, String name, String body, int minute)
            throws Exception {
        Path path = dir.resolve(file);
        Files.writeString(path, "---\nname: " + name + "\ndescription: " + name + "\ntype: " + type
                + "\n---\n\n" + body + "\n");
        Files.setLastModifiedTime(path, FileTime.fromMillis(1_700_000_000_000L + minute * 60_000L));
    }

    private static MemoryCompactor.Group group(MemoryCompactor.Plan plan, String survivor) {
        return plan.groups().stream().filter(g -> g.survivor().fileName().equals(survivor)).findFirst()
                .orElseThrow(() -> new AssertionError("no group kept " + survivor + ":\n" + plan.render(false)));
    }

    private static List<String> fileNames(List<MemoryCompactor.Entry> entries) {
        return entries.stream().map(MemoryCompactor.Entry::fileName).toList();
    }

    private static long countFiles(Path dir) throws Exception {
        try (Stream<Path> files = Files.list(dir)) {
            return files.count();
        }
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) count++;
        return count;
    }
}
