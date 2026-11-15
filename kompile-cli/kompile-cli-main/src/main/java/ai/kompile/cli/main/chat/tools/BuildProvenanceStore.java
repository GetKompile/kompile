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
 * limitations under the License.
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
 * Durable store for build provenance records, one JSON file per record under
 * {@code .kompile/build-provenance/} in the project directory. The {@code build} tool
 * saves a record automatically for every sanctioned run; the {@code build_provenance}
 * tool lists, reads, and records manually.
 */
final class BuildProvenanceStore {

    static final String STORE_DIR = ".kompile/build-provenance";

    private static final DateTimeFormatter ID_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private BuildProvenanceStore() {}

    /** Git HEAD metadata for the working tree (best effort, no subprocess). */
    static Map<String, Object> revision(Path directory) {
        return TestMilestoneStore.revision(directory);
    }

    /** Unique, time-sortable record id: bp-&lt;timestamp&gt;-&lt;random hex&gt;. */
    static String newId() {
        String suffix = Long.toHexString(ThreadLocalRandom.current().nextLong(0x10000L, 0x100000L));
        return "bp-" + LocalDateTime.now().format(ID_STAMP) + "-" + suffix;
    }

    /** Publish a fully written record file atomically. */
    static Path save(Path workDir, Map<String, Object> record) throws IOException {
        Path dir = workDir.resolve(STORE_DIR);
        Files.createDirectories(dir);
        String id = String.valueOf(record.get("id"));
        Path target = dir.resolve(id + ".json");
        Path temporary = Files.createTempFile(dir, ".provenance-", ".tmp");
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

    /**
     * All records, newest first (ids are time-sortable). Unreadable files are skipped
     * with a warning rather than failing the listing.
     */
    static List<Map<String, Object>> loadAll(Path workDir) throws IOException {
        Path dir = workDir.resolve(STORE_DIR);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<Path> files;
        try (Stream<Path> listing = Files.list(dir)) {
            files = listing
                    .filter(p -> p.getFileName().toString().startsWith("bp-")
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
                System.err.println("Warning: Skipping unreadable build provenance record "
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
