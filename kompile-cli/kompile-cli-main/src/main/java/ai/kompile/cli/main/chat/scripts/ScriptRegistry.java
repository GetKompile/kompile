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

package ai.kompile.cli.main.chat.scripts;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Registry of reusable script components. Scripts are managed as kompile configuration
 * (like skills) so agents never author loose one-off files in source repositories:
 * every script has a declared interpreter, description, and timeout, and is run through
 * the {@code script} tool.
 *
 * <h3>Storage</h3>
 * <ul>
 *   <li>User scope — {@code ~/.kompile/scripts/<name>/} (portable across projects).</li>
 *   <li>Project scope — {@code <project>/.kompile/scripts/<name/>}.</li>
 * </ul>
 * Each directory contains {@code manifest.json} and the executable source {@code script.<ext>}.
 * Resolution prefers the project scope over the user scope.
 */
public final class ScriptRegistry {

    public static final String VALID_NAME_PATTERN = "[A-Za-z][A-Za-z0-9_-]*";

    /**
     * Interpreters a registered script may declare. Bare command names only — the
     * {@code script} tool executes {@code <interpreter> <file> <args…>} without a shell,
     * so a manifest can never smuggle shell syntax into the interpreter slot.
     */
    public static final List<String> SUPPORTED_INTERPRETERS = List.of(
            "bash", "sh", "python", "python3", "node", "perl", "ruby", "php",
            "lua", "Rscript", "julia", "java");

    private static final Map<String, String> EXTENSION_BY_INTERPRETER = Map.ofEntries(
            Map.entry("bash", "sh"),
            Map.entry("sh", "sh"),
            Map.entry("python", "py"),
            Map.entry("python3", "py"),
            Map.entry("node", "js"),
            Map.entry("perl", "pl"),
            Map.entry("ruby", "rb"),
            Map.entry("php", "php"),
            Map.entry("lua", "lua"),
            Map.entry("Rscript", "r"),
            Map.entry("julia", "jl"),
            Map.entry("java", "java"));

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final Path workingDirectory;
    private final Path explicitUserRoot; // test seam; null = the real ~/.kompile/scripts

    public ScriptRegistry(Path workingDirectory) {
        this(workingDirectory, null);
    }

    /** Test seam: pin the user-scope root instead of the real {@code ~/.kompile/scripts}. */
    public ScriptRegistry(Path workingDirectory, Path explicitUserRoot) {
        this.workingDirectory = workingDirectory == null
                ? Path.of(System.getProperty("user.dir")) : workingDirectory;
        this.explicitUserRoot = explicitUserRoot;
    }

    /** A script on disk: its manifest, backing directory, and owning scope. */
    public record ScriptRef(ScriptConfig config, Path directory, Path scriptFile, boolean projectScope) {}

    public Path userRoot() {
        return explicitUserRoot != null
                ? explicitUserRoot : KompileHome.homeDirectory().toPath().resolve("scripts");
    }

    public Path projectRoot() {
        return workingDirectory.toAbsolutePath().normalize().resolve(".kompile").resolve("scripts");
    }

    /** All registered scripts, project scope first, then user scope. */
    public List<ScriptRef> list() {
        List<ScriptRef> refs = new ArrayList<>();
        collect(projectRoot(), true, refs);
        collect(userRoot(), false, refs);
        return refs;
    }

    /** Resolve a script by name; the project scope wins over the user scope. */
    public Optional<ScriptRef> resolve(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        ScriptRef project = load(projectRoot(), name.trim(), true);
        if (project != null) {
            return Optional.of(project);
        }
        return Optional.ofNullable(load(userRoot(), name.trim(), false));
    }

    /** Create (or overwrite) a script in the requested scope and return it. */
    public ScriptRef create(ScriptConfig config, String content, boolean projectScope) throws IOException {
        validate(config);
        Path root = projectScope ? projectRoot() : userRoot();
        return write(root, config, content, projectScope);
    }

    /**
     * Update an existing script in the scope where it currently lives (project first,
     * then user), or {@code null} when no script with that name exists.
     */
    public ScriptRef update(String name, ScriptConfig newConfig, String content) throws IOException {
        ScriptRef existing = resolve(name).orElse(null);
        if (existing == null) {
            return null;
        }
        ScriptConfig config = new ScriptConfig(
                existing.config().name(),
                newConfig != null && newConfig.description() != null ? newConfig.description() : existing.config().description(),
                newConfig != null && newConfig.interpreter() != null ? newConfig.interpreter() : existing.config().interpreter(),
                newConfig != null ? newConfig.timeoutSeconds() : existing.config().timeoutSeconds(),
                newConfig != null && newConfig.cacheResults() != null ? newConfig.cacheResults() : existing.config().cacheResults());
        validate(config);
        if (content == null) {
            content = Files.readString(existing.scriptFile());
        }
        return write(existing.directory().getParent(), config, content, existing.projectScope());
    }

    /** Delete a script from the scope where it lives; false when no script has that name. */
    public boolean delete(String name) throws IOException {
        ScriptRef existing = resolve(name).orElse(null);
        if (existing == null) {
            return false;
        }
        deleteRecursively(existing.directory());
        return true;
    }

    /** Throws {@link IllegalArgumentException} when the config is not registrable. */
    public void validate(ScriptConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("Script config is required");
        }
        if (config.name() == null || !config.name().matches(VALID_NAME_PATTERN)) {
            throw new IllegalArgumentException("Script name must match " + VALID_NAME_PATTERN + ": " + config.name());
        }
        if (config.description() == null || config.description().isBlank()) {
            throw new IllegalArgumentException("A description is required so other agents can discover the script");
        }
        if (config.interpreter() == null
                || !SUPPORTED_INTERPRETERS.contains(config.interpreter())) {
            throw new IllegalArgumentException("Unsupported interpreter: " + config.interpreter()
                    + ". Supported: " + SUPPORTED_INTERPRETERS);
        }
    }

    private ScriptRef write(Path root, ScriptConfig config, String content, boolean projectScope) throws IOException {
        Path directory = root.resolve(config.name());
        Files.createDirectories(directory);
        MAPPER.writerWithDefaultPrettyPrinter()
                .writeValue(directory.resolve("manifest.json").toFile(), config);
        Files.writeString(directory.resolve(scriptFileName(config.interpreter())), content);
        return load(root, config.name(), projectScope);
    }

    public static String scriptFileName(String interpreter) {
        return "script." + EXTENSION_BY_INTERPRETER.getOrDefault(interpreter, "sh");
    }

    private static ScriptRef load(Path root, String name, boolean projectScope) {
        if (name == null || !name.matches(VALID_NAME_PATTERN)) {
            return null;
        }
        Path directory = root.resolve(name);
        Path manifest = directory.resolve("manifest.json");
        if (!Files.isRegularFile(manifest)) {
            return null;
        }
        try {
            ScriptConfig config = MAPPER.readValue(manifest.toFile(), ScriptConfig.class);
            Path scriptFile = directory.resolve(scriptFileName(config.interpreter()));
            if (!Files.isRegularFile(scriptFile)) {
                return null;
            }
            return new ScriptRef(config, directory, scriptFile, projectScope);
        } catch (IOException e) {
            return null;
        }
    }

    private static void collect(Path root, boolean projectScope, List<ScriptRef> refs) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> entries = Files.list(root)) {
            entries.filter(Files::isDirectory)
                    .map(dir -> dir.getFileName().toString())
                    .filter(name -> name.matches(VALID_NAME_PATTERN))
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .forEach(name -> {
                        ScriptRef ref = load(root, name, projectScope);
                        if (ref != null) {
                            refs.add(ref);
                        }
                    });
        } catch (IOException ignored) {
            // unreadable scope simply contributes nothing
        }
    }

    private static void deleteRecursively(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> entries = Files.walk(directory)) {
            entries.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best-effort cleanup
                }
            });
        }
    }

    /** Lowercase display helper for lists. */
    public static String normalizeInterpreter(String interpreter) {
        return interpreter == null ? "" : interpreter.trim().toLowerCase(Locale.ROOT);
    }
}
