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

package ai.kompile.cli.main.chat.config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The contract between a vendor runtime serving a Kompile worker and the Kompile MCP server
 * that runtime starts: which Kompile tools the worker has loaded from its first request, and
 * how the runtime loads the rest.
 *
 * <p>A worker gets Kompile's tools only. Each route removes the runtime's own tools and keeps
 * at most its tool loader:</p>
 * <ul>
 *   <li>Claude Code: {@code --tools ToolSearch} — every Kompile tool stays deferred behind
 *       ToolSearch; the preloaded ones carry {@code _meta "anthropic/alwaysLoad": true}
 *       ({@link Loader#DEFER}).</li>
 *   <li>OpenCode: a permission set that denies every tool but {@code kompile_*}; OpenCode has
 *       no deferral, so the server lists only the preloaded tools plus {@code activate_tools}
 *       and sends {@code notifications/tools/list_changed} when an activation adds tools,
 *       which OpenCode re-reads ({@link Loader#ACTIVATE}).</li>
 *   <li>HTTP routes: no runtime tools exist; the worker's own tool surface does the same
 *       pinning in-process.</li>
 * </ul>
 */
public final class WorkerToolSurface {

    /** Comma-separated bare tool ids the worker has loaded from its first request. */
    public static final String PRELOAD_ENV = "KOMPILE_WORKER_PRELOAD_TOOLS";
    /** How the host loads every other Kompile tool: {@code defer} or {@code activate}. */
    public static final String LOADER_ENV = "KOMPILE_WORKER_TOOL_LOADER";
    /** The one Claude Code tool a worker keeps: the loader for its deferred Kompile tools. */
    public static final String CLAUDE_LOADER_TOOL = "ToolSearch";
    /** Claude Code's per-tool MCP {@code _meta} key that loads a tool at turn 1. */
    public static final String ALWAYS_LOAD_META = "anthropic/alwaysLoad";

    public enum Loader {
        /** The host defers tools behind its own loader; preloaded tools are marked always-load. */
        DEFER,
        /** The host lists what it is given; the server lists the preload and grows it on activation. */
        ACTIVATE;

        static Loader parse(String value) {
            if (value == null) return null;
            return switch (value.strip().toLowerCase(Locale.ROOT)) {
                case "defer" -> DEFER;
                case "activate" -> ACTIVATE;
                default -> null;
            };
        }
    }

    /** A server's reading of its environment; {@link #NONE} when it serves no Kompile worker. */
    public record Spec(List<String> preloadTools, Loader loader) {
        public static final Spec NONE = new Spec(null, null);

        public boolean active() {
            return preloadTools != null && loader != null;
        }
    }

    private WorkerToolSurface() { }

    /** Put a worker's surface into a runtime's environment; a null preload leaves it untouched. */
    public static void applyEnvironment(Map<String, String> environment, List<String> preloadTools, Loader loader) {
        if (environment == null || preloadTools == null || loader == null) return;
        environment.put(PRELOAD_ENV, String.join(",", preloadTools));
        environment.put(LOADER_ENV, loader.name().toLowerCase(Locale.ROOT));
    }

    public static Spec fromEnvironment(Map<String, String> environment) {
        if (environment == null) return Spec.NONE;
        String preload = environment.get(PRELOAD_ENV);
        Loader loader = Loader.parse(environment.get(LOADER_ENV));
        if (preload == null || loader == null) return Spec.NONE;
        List<String> tools = new ArrayList<>();
        Arrays.stream(preload.split(","))
                .map(String::strip)
                .filter(name -> !name.isEmpty())
                .forEach(tools::add);
        return new Spec(List.copyOf(tools), loader);
    }
}
