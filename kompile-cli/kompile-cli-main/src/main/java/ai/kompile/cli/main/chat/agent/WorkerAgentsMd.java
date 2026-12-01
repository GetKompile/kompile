/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Whether Kompile sends a worker the project's AGENTS.md, per agent runtime.
 *
 * <p>Some runtimes load AGENTS.md on their own. OpenCode and agy both read every AGENTS.md
 * from the working directory up to the project root (verified 2026-11-21: OpenCode's request
 * carries {@code Instructions from: <repo>/AGENTS.md}, from the root and from a subdirectory;
 * agy's first turn is ~10.6k tokens in the repo or a subdirectory, 3.9k in an empty one).
 * Sending Kompile's copy as well would put the same file in the context twice. Claude Code
 * reads CLAUDE.md, not AGENTS.md, unless a CLAUDE.md imports it with {@code @AGENTS.md}.
 * Kompile's own global {@code ~/.kompile/AGENTS.md} is loaded by no runtime.</p>
 *
 * <p>Modes, per runtime, stored as {@value #CONFIG_KEY} in the subagent config and set with
 * {@code /subagent-config agents-md <runtime> <mode>}:</p>
 * <ul>
 *   <li>{@value #AUTO} (the default): send what the runtime does not load itself;</li>
 *   <li>{@value #INCLUDE}: always send every file;</li>
 *   <li>{@value #SKIP}: send none (the runtime's own loading, if any, still applies).</li>
 * </ul>
 */
public final class WorkerAgentsMd {

    public static final String CONFIG_KEY = "workerAgentsMd";

    public static final String AUTO = "auto";
    public static final String INCLUDE = "include";
    public static final String SKIP = "skip";
    public static final List<String> MODES = List.of(AUTO, INCLUDE, SKIP);

    public static final String CLAUDE_CODE = "claude-code";
    public static final String OPENCODE = "opencode";
    public static final String AGY = "agy";
    /** Kompile's own agent loop talking to a provider API: no runtime of its own loads anything. */
    public static final String PROVIDER = "provider";
    public static final List<String> RUNTIMES = List.of(CLAUDE_CODE, OPENCODE, AGY, PROVIDER);

    private static final ObjectMapper JSON = new ObjectMapper();

    private WorkerAgentsMd() {
    }

    /** The agent runtime a worker on this config runs inside. */
    public static String runtime(ChatConfig config) {
        if (config == null) return PROVIDER;
        if (config.isClaudeCliNative()) return CLAUDE_CODE;
        if (config.isOpenCodeNative()) return OPENCODE;
        if (config.isAgyCliNative()) return AGY;
        return PROVIDER;
    }

    /** Whether the runtime itself reads the AGENTS.md files from the working directory up to the project root. */
    static boolean loadsProjectAgentsMd(String runtime) {
        return OPENCODE.equals(runtime) || AGY.equals(runtime);
    }

    public static String label(String runtime) {
        return switch (runtime) {
            case CLAUDE_CODE -> "Claude Code";
            case OPENCODE -> "OpenCode";
            case AGY -> "Antigravity";
            default -> "the provider";
        };
    }

    public static String configuredMode(String runtime) {
        return configuredMode(SubagentHarnessConfig.path(), runtime);
    }

    public static String configuredMode(Path path, String runtime) {
        return configured(path).getOrDefault(runtime, AUTO);
    }

    /** The modes set per runtime; a runtime absent here is {@value #AUTO}. */
    public static Map<String, String> configured(Path path) {
        return modes(path, CONFIG_KEY, MODES);
    }

    /** Set one runtime's mode; {@value #AUTO} removes the entry. Other keys are kept. */
    public static void save(Path path, String runtime, String mode) throws IOException {
        saveMode(path, CONFIG_KEY, parseRuntime(runtime), parseMode(mode), AUTO);
    }

    /** A per-runtime setting stored as {@code key: {runtime: mode}}; unknown runtimes and modes are ignored. */
    static Map<String, String> modes(Path path, String key, List<String> allowed) {
        Map<String, String> modes = new LinkedHashMap<>();
        if (path == null || Files.notExists(path)) return modes;
        try {
            JsonNode node = JSON.readTree(path.toFile());
            JsonNode set = node == null ? null : node.get(key);
            if (set == null || !set.isObject()) return modes;
            set.fields().forEachRemaining(e -> {
                String runtime = e.getKey().toLowerCase(Locale.ROOT);
                String mode = e.getValue().asText("").toLowerCase(Locale.ROOT);
                if (RUNTIMES.contains(runtime) && allowed.contains(mode)) modes.put(runtime, mode);
            });
        } catch (IOException | RuntimeException unreadable) {
            // An unreadable file means nothing is set.
        }
        return modes;
    }

    /** Set one runtime's mode under {@code key}; the default mode removes the entry. Other keys are kept. */
    static void saveMode(Path path, String key, String runtime, String mode, String defaultMode) throws IOException {
        SubagentToolPreload.updateConfig(path, root -> {
            JsonNode existing = root.get(key);
            ObjectNode set = existing != null && existing.isObject() ? (ObjectNode) existing : root.putObject(key);
            if (defaultMode.equals(mode)) set.remove(runtime); else set.put(runtime, mode);
            if (set.isEmpty()) root.remove(key);
        });
    }

    public static String parseRuntime(String value) {
        String text = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        if (text.equals("claude") || text.equals("claudecode")) text = CLAUDE_CODE;
        if (text.equals("antigravity")) text = AGY;
        if (!RUNTIMES.contains(text)) {
            throw new IllegalArgumentException("Unknown agent runtime '" + value + "'. Use one of: "
                    + String.join(", ", RUNTIMES));
        }
        return text;
    }

    public static String parseMode(String value) {
        String text = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        if (!MODES.contains(text)) {
            throw new IllegalArgumentException("Unknown AGENTS.md mode '" + value + "'. Use one of: "
                    + String.join(", ", MODES));
        }
        return text;
    }

    /** One status line per runtime: its mode and what that means for it. */
    public static String statusLines(Map<String, String> modes) {
        StringBuilder out = new StringBuilder("\nAGENTS.md for workers (per agent runtime):");
        for (String runtime : RUNTIMES) {
            String mode = modes.getOrDefault(runtime, AUTO);
            out.append("\n  ").append(runtime).append(": ").append(mode).append(" — ").append(switch (mode) {
                case INCLUDE -> "Kompile always sends it";
                case SKIP -> "Kompile never sends it";
                default -> loadsProjectAgentsMd(runtime)
                        ? label(runtime) + " loads the project's AGENTS.md itself; Kompile sends only ~/.kompile/AGENTS.md"
                        : CLAUDE_CODE.equals(runtime)
                        ? "Kompile sends it unless a CLAUDE.md imports it (@AGENTS.md)"
                        : "Kompile sends it";
            });
        }
        return out.toString();
    }
}
