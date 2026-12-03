/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.metrics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** tool-usage.json config load: absent/partial/full/malformed files. */
class ToolUsageJournalConfigTest {

    @Test
    @DisplayName("missing file is the unconfigured state: every field null")
    void missingFile(@TempDir Path dir) {
        ToolUsageJournalConfig config = ToolUsageJournalConfig.load(dir.resolve("tool-usage.json"));
        assertNull(config.autoPruneBytes);
        assertNull(config.autoPruneDays);
        assertNull(config.keepBytes);
    }

    @Test
    @DisplayName("full file parses all knobs")
    void fullFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("tool-usage.json");
        Files.writeString(file, """
                {
                  "autoPruneBytes": 134217728,
                  "autoPruneDays": 14,
                  "keepBytes": 67108864
                }
                """, StandardCharsets.UTF_8);
        ToolUsageJournalConfig config = ToolUsageJournalConfig.load(file);
        assertEquals(134217728L, config.autoPruneBytes);
        assertEquals(14L, config.autoPruneDays);
        assertEquals(67108864L, config.keepBytes);
    }

    @Test
    @DisplayName("partial file leaves absent fields null (legacy fallbacks apply)")
    void partialFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("tool-usage.json");
        Files.writeString(file, "{ \"keepBytes\": 8388608 }", StandardCharsets.UTF_8);
        ToolUsageJournalConfig config = ToolUsageJournalConfig.load(file);
        assertNull(config.autoPruneBytes);
        assertNull(config.autoPruneDays);
        assertEquals(8388608L, config.keepBytes);
    }

    @Test
    @DisplayName("malformed file degrades to the unconfigured state instead of throwing")
    void malformedFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("tool-usage.json");
        Files.writeString(file, "{ not json", StandardCharsets.UTF_8);
        ToolUsageJournalConfig config = ToolUsageJournalConfig.load(file);
        assertNull(config.autoPruneBytes);
        assertNull(config.autoPruneDays);
        assertNull(config.keepBytes);
    }

    @Test
    @DisplayName("resolveSettings: json wins, absent fields fall back to sysprop/default, keepBytes defaults to 0")
    void resolveSettingsPrecedence(@TempDir Path dir) throws Exception {
        // Absent config + absent sysprops → defaults with trim disabled.
        ToolCallUsageJournal.Settings settings =
                ToolCallUsageJournal.resolveSettings(dir);
        assertEquals(ToolCallUsageJournal.DEFAULT_AUTO_PRUNE_BYTES, settings.autoPruneBytes());
        assertEquals(ToolCallUsageJournal.DEFAULT_AUTO_PRUNE_DAYS, settings.autoPruneDays());
        assertEquals(0L, settings.keepBytes());

        // Config file values win over everything.
        Path configFile = dir.resolve("tool-usage.json");
        Files.writeString(configFile,
                "{ \"autoPruneBytes\": 1024, \"autoPruneDays\": 7, \"keepBytes\": 512 }",
                StandardCharsets.UTF_8);
        ToolCallUsageJournal.Settings configured =
                ToolCallUsageJournal.resolveSettings(configFile);
        assertEquals(1024L, configured.autoPruneBytes());
        assertEquals(7, configured.autoPruneDays());
        assertEquals(512L, configured.keepBytes());
    }
}
