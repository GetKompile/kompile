/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.metrics;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * User-editable retention settings for {@link ToolCallUsageJournal}, persisted at
 * {@code <kompile-home>/config/tool-usage.json} — the kompile JSON config pattern,
 * not system properties.
 *
 * <p>Every field is optional: a missing file (the unconfigured state) or a partial
 * file leaves the field {@code null}, and the journal applies its own default or
 * legacy fallback:
 * <ul>
 *   <li>{@code autoPruneBytes} / {@code autoPruneDays} — JSON value wins; when
 *       absent the legacy {@code kompile.toolusage.autoprune.bytes}/{@code .days}
 *       system properties still apply for existing deployments.</li>
 *   <li>{@code keepBytes} — JSON-only; {@code 0} (the default when absent) disables
 *       the newest-tail trim until it is explicitly configured.</li>
 * </ul>
 */
public final class ToolUsageJournalConfig {

    private static final Logger log = LoggerFactory.getLogger(ToolUsageJournalConfig.class);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    /** Auto-prune trigger bytes; {@code null} = not configured. */
    public Long autoPruneBytes;
    /** Auto-prune age cutoff in days; {@code null} = not configured. */
    public Long autoPruneDays;
    /** Newest-tail trim floor in bytes; {@code 0} or {@code null} = trim disabled. */
    public Long keepBytes;

    /** {@code <kompile-home>/config/tool-usage.json} */
    public static Path configFile() {
        return KompileHome.configDirectory().toPath().resolve("tool-usage.json");
    }

    public static ToolUsageJournalConfig load() {
        return load(configFile());
    }

    /** Tolerant load: missing file → all-null config; partial file → mixed; bad JSON → all-null + warning. */
    static ToolUsageJournalConfig load(Path path) {
        ToolUsageJournalConfig config = new ToolUsageJournalConfig();
        if (path == null || !Files.isRegularFile(path)) {
            return config;
        }
        try {
            ToolUsageJournalConfig parsed = MAPPER.readValue(path.toFile(), ToolUsageJournalConfig.class);
            if (parsed != null) {
                return parsed;
            }
        } catch (IOException e) {
            log.warn("Failed to read {}: {}", path, e.getMessage());
        }
        return config;
    }
}
