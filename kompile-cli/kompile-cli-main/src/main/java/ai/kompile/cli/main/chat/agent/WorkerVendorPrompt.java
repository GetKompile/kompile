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

import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Whether a worker keeps its agent runtime's own system prompt, per runtime.
 *
 * <p>{@value #REPLACE} (the default) gives the worker Kompile's prompt in place of the
 * runtime's. Measured 2026-11-21 on a trivial haiku turn: Claude Code's own prompt is
 * ≈4.3k tokens and its auto-memory (this project's MEMORY.md index, which Kompile's memory
 * brief already covers) ≈8.6k, so the first request fell from 16.9k to 4.0k. OpenCode's own
 * prompt is ≈8.4k characters; its agent {@code prompt} replaces it.</p>
 *
 * <p>{@value #INCLUDE} keeps the runtime's prompt (and Claude Code's auto-memory) for a role
 * that needs the vendor's own guidance. Set with
 * {@code /subagent-config vendor-prompt <runtime> replace|include}; stored as
 * {@value #CONFIG_KEY}. Antigravity's prompt is not replaceable (its custom agent adds to it),
 * and Kompile's own loop has no vendor prompt.</p>
 */
public final class WorkerVendorPrompt {

    public static final String CONFIG_KEY = "workerVendorPrompt";
    public static final String REPLACE = "replace";
    public static final String INCLUDE = "include";
    public static final List<String> MODES = List.of(REPLACE, INCLUDE);
    /** Runtimes whose own system prompt a worker launch can replace. */
    public static final List<String> REPLACEABLE = List.of(WorkerAgentsMd.CLAUDE_CODE, WorkerAgentsMd.OPENCODE);

    private WorkerVendorPrompt() {
    }

    /** Whether a worker on {@code runtime} gets Kompile's prompt in place of the runtime's own. */
    public static boolean replaces(String runtime) {
        return replaces(SubagentHarnessConfig.path(), runtime);
    }

    public static boolean replaces(Path path, String runtime) {
        return REPLACEABLE.contains(runtime) && REPLACE.equals(configuredMode(path, runtime));
    }

    public static String configuredMode(Path path, String runtime) {
        return configured(path).getOrDefault(runtime, REPLACE);
    }

    public static Map<String, String> configured(Path path) {
        return WorkerAgentsMd.modes(path, CONFIG_KEY, MODES);
    }

    /** Set one runtime's mode; {@value #REPLACE} removes the entry. Other keys are kept. */
    public static void save(Path path, String runtime, String mode) throws IOException {
        String r = WorkerAgentsMd.parseRuntime(runtime);
        if (!REPLACEABLE.contains(r)) {
            throw new IllegalArgumentException(WorkerAgentsMd.label(r) + " workers always keep "
                    + (WorkerAgentsMd.PROVIDER.equals(r) ? "Kompile's prompt alone: there is no vendor prompt"
                    : "its own prompt: it cannot be replaced")
                    + ". vendor-prompt applies to: " + String.join(", ", REPLACEABLE));
        }
        WorkerAgentsMd.saveMode(path, CONFIG_KEY, r, parseMode(mode), REPLACE);
    }

    public static String parseMode(String value) {
        String text = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        if (text.equals("keep")) text = INCLUDE;
        if (!MODES.contains(text)) {
            throw new IllegalArgumentException("Unknown vendor-prompt mode '" + value + "'. Use one of: "
                    + String.join(", ", MODES));
        }
        return text;
    }

    public static String statusLines(Map<String, String> modes) {
        StringBuilder out = new StringBuilder("\nVendor system prompt for workers (per agent runtime):");
        for (String runtime : REPLACEABLE) {
            String mode = modes.getOrDefault(runtime, REPLACE);
            out.append("\n  ").append(runtime).append(": ").append(mode).append(" — ")
                    .append(REPLACE.equals(mode)
                            ? "Kompile's prompt replaces " + WorkerAgentsMd.label(runtime) + "'s"
                            + (WorkerAgentsMd.CLAUDE_CODE.equals(runtime) ? "; its auto-memory is off" : "")
                            : WorkerAgentsMd.label(runtime) + "'s own prompt is kept, Kompile's added to it");
        }
        out.append("\n  agy: include — Antigravity's own prompt cannot be replaced");
        return out.toString();
    }
}
