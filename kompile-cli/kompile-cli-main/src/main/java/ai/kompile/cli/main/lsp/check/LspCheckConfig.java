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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.lsp.check;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A project's check configuration, {@code <root>/.kompile/lsp-check.json}:
 *
 * <pre>{@code
 * {
 *   "compileDatabases": { "cpu": "build/cpu", "cuda": "build/cuda", "vulkan": "build/vulkan/linux-x86_64" },
 *   "defaultBackends":  ["cpu", "cuda"]
 * }
 * }</pre>
 *
 * <p>{@code compileDatabases} maps a backend name to a build directory or a
 * {@code compile_commands.json}, relative to the project root. {@code defaultBackends} are the
 * databases checked when a call names none (those missing on disk are skipped and reported);
 * the rest are checked only when named. Without {@code defaultBackends} every listed database
 * is a default.</p>
 */
public record LspCheckConfig(Path root, Map<String, Path> compileDatabases, List<String> defaultBackends) {

    public static final String RELATIVE_PATH = ".kompile/lsp-check.json";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public LspCheckConfig {
        compileDatabases = Collections.unmodifiableMap(new LinkedHashMap<>(compileDatabases));
        defaultBackends = List.copyOf(defaultBackends);
    }

    /** The nearest ancestor of {@code start} (inclusive) holding {@value #RELATIVE_PATH}. */
    public static Optional<Path> findRoot(Path start) {
        Path dir = start == null ? null : start.toAbsolutePath().normalize();
        if (dir != null && !Files.isDirectory(dir)) {
            dir = dir.getParent();
        }
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve(RELATIVE_PATH))) {
                return Optional.of(dir);
            }
            dir = dir.getParent();
        }
        return Optional.empty();
    }

    /** Parse {@code <root>/.kompile/lsp-check.json}. Malformed configuration is an error, never ignored. */
    public static LspCheckConfig load(Path root) throws IOException {
        Path file = root.resolve(RELATIVE_PATH);
        JsonNode node;
        try {
            node = MAPPER.readTree(file.toFile());
        } catch (IOException e) {
            throw new IOException("unreadable " + file + ": " + e.getMessage(), e);
        }
        if (node == null || !node.isObject()) {
            throw new IOException(file + " must be a JSON object");
        }
        Map<String, Path> dbs = new LinkedHashMap<>();
        JsonNode dbNode = node.path("compileDatabases");
        if (!dbNode.isMissingNode() && !dbNode.isObject()) {
            throw new IOException(file + ": compileDatabases must be an object of name → path");
        }
        dbNode.fields().forEachRemaining(e -> dbs.put(e.getKey(), root.resolve(e.getValue().asText()).normalize()));
        List<String> defaults = new ArrayList<>();
        JsonNode defNode = node.path("defaultBackends");
        if (defNode.isArray()) {
            defNode.forEach(n -> defaults.add(n.asText()));
            for (String name : defaults) {
                if (!dbs.containsKey(name)) {
                    throw new IOException(file + ": defaultBackends names unknown database '" + name + "'");
                }
            }
        } else if (!defNode.isMissingNode()) {
            throw new IOException(file + ": defaultBackends must be an array");
        } else {
            defaults.addAll(dbs.keySet());
        }
        return new LspCheckConfig(root, new LinkedHashMap<>(dbs), defaults);
    }
}
