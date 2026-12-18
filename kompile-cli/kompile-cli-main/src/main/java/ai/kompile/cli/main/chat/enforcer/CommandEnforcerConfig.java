/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * User-wide deterministic command-enforcer policy ({@code /build-enforcer} and
 * {@code /process-enforcer}), mirroring {@code SubagentConfig}'s atomic persistence and
 * immediate reload semantics.
 *
 * <p>Each entry in {@code bannedPatterns} is a case-insensitive Java regular expression
 * matched with {@link java.util.regex.Matcher#find()} so both plain substrings (e.g.
 * {@code mvn deploy}, {@code pkill -9}) and full regexes (e.g. {@code \bmvn\b.*-DskipTests},
 * {@code rm\s+-[rf]+}) work out of the box.</p>
 */
public record CommandEnforcerConfig(boolean enabled, List<String> bannedPatterns) {
    private static final ObjectMapper JSON = JsonUtils.standardMapper();
    public static final String BUILD_FILE = "config/build-enforcer-config.json";
    public static final String PROCESS_FILE = "config/process-enforcer-config.json";

    public CommandEnforcerConfig {
        if (bannedPatterns == null) {
            throw new IllegalArgumentException("bannedPatterns must be an array of regex patterns");
        }
        List<String> cleaned = new ArrayList<>();
        for (String raw : bannedPatterns) {
            String pattern = validatePattern(raw);
            if (!cleaned.contains(pattern)) {
                cleaned.add(pattern);
            }
        }
        bannedPatterns = List.copyOf(cleaned);
    }

    public static CommandEnforcerConfig defaults() {
        return new CommandEnforcerConfig(true, List.of());
    }

    public static Path buildPath() {
        return KompileHome.homeDirectory().toPath().resolve(BUILD_FILE);
    }

    public static Path buildPath(Path kompileHome) {
        return (kompileHome == null ? KompileHome.homeDirectory().toPath() : kompileHome.toAbsolutePath().normalize())
                .resolve(BUILD_FILE);
    }

    public static Path processPath() {
        return KompileHome.homeDirectory().toPath().resolve(PROCESS_FILE);
    }

    public static Path processPath(Path kompileHome) {
        return (kompileHome == null ? KompileHome.homeDirectory().toPath() : kompileHome.toAbsolutePath().normalize())
                .resolve(PROCESS_FILE);
    }

    public static CommandEnforcerConfig loadBuild() throws IOException {
        return load(buildPath());
    }

    public static CommandEnforcerConfig loadProcess() throws IOException {
        return load(processPath());
    }

    public static CommandEnforcerConfig load(Path path) throws IOException {
        return load(path, true);
    }

    /**
     * Load config from {@code path}, using {@code defaultEnabled} when the file does not exist
     * yet (or omits {@code enabled}).
     */
    public static CommandEnforcerConfig load(Path path, boolean defaultEnabled) throws IOException {
        if (path == null || Files.notExists(path)) {
            return new CommandEnforcerConfig(defaultEnabled, List.of());
        }
        try {
            JsonNode root = JSON.readTree(path.toFile());
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("Expected a JSON object");
            }
            boolean enabled = defaultEnabled;
            if (root.has("enabled")) {
                JsonNode node = root.get("enabled");
                if (!node.isBoolean()) {
                    throw new IllegalArgumentException("enabled must be a boolean");
                }
                enabled = node.booleanValue();
            }
            List<String> patterns = new ArrayList<>();
            if (root.has("bannedPatterns")) {
                JsonNode arr = root.get("bannedPatterns");
                if (!arr.isArray()) {
                    throw new IllegalArgumentException("bannedPatterns must be an array");
                }
                for (JsonNode item : arr) {
                    if (!item.isTextual()) {
                        throw new IllegalArgumentException("Ban patterns must be strings");
                    }
                    patterns.add(item.textValue());
                }
            }
            return new CommandEnforcerConfig(enabled, patterns);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid enforcer configuration at " + path + ": " + e.getMessage(), e);
        }
    }

    /**
     * Atomically save this config to {@code path}, preserving any unknown keys in the existing
     * file. Tree serialization avoids reflection registration in GraalVM native images.
     */
    public void save(Path path) throws IOException {
        Path target = path.toAbsolutePath();
        Files.createDirectories(target.getParent());
        ObjectNode root = null;
        if (Files.exists(target)) {
            try {
                JsonNode existing = JSON.readTree(target.toFile());
                if (existing != null && existing.isObject()) {
                    root = (ObjectNode) existing;
                }
            } catch (Exception ignored) {
                // An unreadable previous file is replaced below.
            }
        }
        if (root == null) {
            root = JSON.createObjectNode();
        }
        root.put("enabled", enabled);
        ArrayNode arr = root.withArray("bannedPatterns");
        arr.removeAll();
        for (String pattern : bannedPatterns) {
            arr.add(pattern);
        }
        Path temp = Files.createTempFile(target.getParent(), "enforcer-config-", ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), root);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** Compile all configured patterns once for cached hot-path matching. */
    public List<CompiledBan> compileAll() {
        if (bannedPatterns.isEmpty()) {
            return List.of();
        }
        List<CompiledBan> compiled = new ArrayList<>(bannedPatterns.size());
        for (String raw : bannedPatterns) {
            compiled.add(new CompiledBan(raw, compilePattern(raw)));
        }
        return List.copyOf(compiled);
    }

    /** Return the first matching configured pattern for {@code command}, or {@code null}. */
    public String matchingBan(String command) {
        return matchingBan(compileAll(), command);
    }

    static String matchingBan(List<CompiledBan> compiled, String command) {
        if (command == null || command.isBlank() || compiled == null || compiled.isEmpty()) {
            return null;
        }
        for (CompiledBan ban : compiled) {
            if (ban.compiled().matcher(command).find()) {
                return ban.raw();
            }
        }
        return null;
    }

    public static String validatePattern(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Ban patterns cannot be blank");
        }
        String trimmed = raw.strip();
        compilePattern(trimmed);
        return trimmed;
    }

    static Pattern compilePattern(String regex) {
        try {
            return Pattern.compile(regex, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException(
                    "Invalid regex pattern '" + regex + "': " + e.getDescription());
        }
    }

    public record CompiledBan(String raw, Pattern compiled) { }
}
