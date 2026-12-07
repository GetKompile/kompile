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
package ai.kompile.cli.main.chat.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Built-in launch presets and command-line parsing helpers for external ACP v1 agents.
 */
public final class AcpAgentPresets {

    public record Preset(String id, String displayName, String command, List<String> args, String description) {
        public Preset {
            args = args == null ? List.of() : List.copyOf(args);
        }
    }

    private static final Map<String, Preset> PRESETS;

    static {
        Map<String, Preset> map = new LinkedHashMap<>();
        register(map, new Preset("kompile", "Kompile ACP", "kompile", List.of("acp"),
                "Kompile CLI chat running as an ACP v1 agent"));
        register(map, new Preset("hermes", "Hermes Agent ACP", "hermes", List.of("acp"),
                "Nous Research Hermes Agent ACP server"));
        register(map, new Preset("agy", "Antigravity ACP", "agy", List.of("acp"),
                "Google Antigravity CLI ACP server"));
        register(map, new Preset("opencode", "OpenCode ACP", "opencode", List.of("acp"),
                "OpenCode ACP server"));
        register(map, new Preset("claude-acp", "Claude Code ACP", "claude-code-acp", List.of(),
                "Claude Code ACP adapter"));
        register(map, new Preset("codex-acp", "Codex ACP", "codex-acp", List.of(),
                "OpenAI Codex ACP adapter"));
        register(map, new Preset("gemini", "Gemini CLI ACP", "gemini", List.of("--experimental-acp"),
                "Gemini CLI ACP server"));
        PRESETS = Map.copyOf(map);
    }

    private static void register(Map<String, Preset> map, Preset preset) {
        map.put(preset.id(), preset);
    }

    private AcpAgentPresets() {}

    public static List<Preset> all() {
        return List.copyOf(PRESETS.values());
    }

    public static Preset find(String id) {
        if (id == null || id.isBlank()) return null;
        return PRESETS.get(id.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Split a shell-like ACP command string (e.g. {@code "kompile acp --agent coder"})
     * into executable + arguments, honoring single and double quotes.
     */
    public static List<String> splitCommand(String raw) {
        List<String> tokens = new ArrayList<>();
        if (raw == null || raw.isBlank()) return tokens;
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escape = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (escape) {
                current.append(c);
                escape = false;
                continue;
            }
            if (c == '\\' && !inSingle) {
                escape = true;
                continue;
            }
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                continue;
            }
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                continue;
            }
            if (Character.isWhitespace(c) && !inSingle && !inDouble) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(c);
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }
}
