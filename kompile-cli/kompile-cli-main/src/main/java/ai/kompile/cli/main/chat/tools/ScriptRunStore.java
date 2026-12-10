/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

/**
 * Durable store for script run provenance records, one JSON file per run under
 * {@code .kompile/script-runs/} in the project directory. Mirrors {@link BuildProvenanceStore}:
 * the {@code script} tool saves a record automatically for every sanctioned run (including
 * verification-ledger cache hits).
 */
final class ScriptRunStore {

    static final String STORE_DIR = ".kompile/script-runs";
    static final int OUTPUT_PREVIEW_MAX_CHARS = 16_000;

    private static final DateTimeFormatter ID_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private ScriptRunStore() {}

    /** Git HEAD metadata for the working tree (best effort, no subprocess). */
    static Map<String, Object> revision(Path directory) {
        return TestMilestoneStore.revision(directory);
    }

    /** Unique, time-sortable record id: sr-&lt;timestamp&gt;-&lt;random hex&gt;. */
    static String newId() {
        String suffix = Long.toHexString(ThreadLocalRandom.current().nextLong(0x10000L, 0x100000L));
        return "sr-" + LocalDateTime.now().format(ID_STAMP) + "-" + suffix;
    }

    /** Bounds captured output to head + tail so provenance records stay compact yet informative. */
    static String boundPreview(String output) {
        if (output == null || output.length() <= OUTPUT_PREVIEW_MAX_CHARS) {
            return output == null ? "" : output;
        }
        int headChars = OUTPUT_PREVIEW_MAX_CHARS / 2;
        int tailChars = OUTPUT_PREVIEW_MAX_CHARS - headChars;
        int omitted = output.length() - headChars - tailChars;
        return output.substring(0, headChars)
                + "\n… [" + omitted + " chars omitted] …\n"
                + output.substring(output.length() - tailChars);
    }

    /** Publish a fully written record file atomically. */
    static Path save(Path workDir, Map<String, Object> record) throws IOException {
        Path dir = workDir.resolve(STORE_DIR);
        Files.createDirectories(dir);
        String id = String.valueOf(record.get("id"));
        Path target = dir.resolve(id + ".json");
        Path temporary = Files.createTempFile(dir, ".script-run-", ".tmp");
        try {
            JsonUtils.standardMapper().writerWithDefaultPrettyPrinter()
                    .writeValue(temporary.toFile(), record);
            try {
                Files.createLink(target, temporary);
            } catch (UnsupportedOperationException unsupported) {
                Files.move(temporary, target);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
        return target;
    }

    /** All records, newest first (ids are time-sortable). */
    static List<Map<String, Object>> loadAll(Path workDir) throws IOException {
        Path dir = workDir.resolve(STORE_DIR);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<Path> files;
        try (Stream<Path> listing = Files.list(dir)) {
            files = listing
                    .filter(p -> p.getFileName().toString().startsWith("sr-")
                            && p.getFileName().toString().endsWith(".json"))
                    .sorted((a, b) -> b.getFileName().compareTo(a.getFileName()))
                    .toList();
        }
        List<Map<String, Object>> records = new ArrayList<>();
        for (Path file : files) {
            try {
                Map<String, Object> record = JsonUtils.standardMapper().readValue(file.toFile(), MAP_TYPE);
                if (record != null && record.get("id") != null) {
                    records.add(record);
                }
            } catch (IOException e) {
                System.err.println("Warning: Skipping unreadable script run record "
                        + file.getFileName() + ": " + e.getMessage());
            }
        }
        return records;
    }

    static Optional<Map<String, Object>> get(Path workDir, String id) throws IOException {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        Path target = workDir.resolve(STORE_DIR).resolve(id.trim() + ".json");
        if (!Files.isRegularFile(target)) {
            return Optional.empty();
        }
        return Optional.ofNullable(JsonUtils.standardMapper().readValue(target.toFile(), MAP_TYPE));
    }
}
