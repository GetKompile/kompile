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

package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.main.chat.harness.HarnessConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Static build enforcer: a blanket, deterministic ban on build tools running through raw
 * shell tools (bash/process) instead of the tracked {@code build} tool.
 *
 * <p>Raw {@code mvn …} / {@code gradle …} invocations leave no record of what was built,
 * against which commit, in which session, or where the output went — and builds are the
 * work agents most often need to answer for later. Like {@link ScriptEnforcerPolicy}, this
 * layer is hard and probabilistic-free: it is evaluated per shell segment inside
 * {@code ShellMandatePolicy.analyzeSegment}, so every enforcement lane (bash/process tool
 * gates, the MCP tool-call guard, the inline judge/keyword lanes, and provider hooks)
 * blocks the same command list with no LLM and no fail-open.</p>
 *
 * <h3>What is banned</h3>
 * <p>Any shell segment whose head names a build tool (see {@link #BUILD_TOOL_HEADS}),
 * including behind wrappers ({@code env mvn …}, {@code sudo make …},
 * {@code /usr/bin/gradle …}) and inside chains ({@code git status && mvn install}).
 * Tests run by a build tool count too ({@code mvn test}): the sanctioned {@code build}
 * tool accepts the same command.</p>
 *
 * <h3>What stays allowed</h3>
 * <ul>
 *   <li><b>The {@code build} tool</b> — the sanctioned path: it validates the command
 *       against {@link #BUILD_TOOL_HEADS} and records provenance (commit hash, session id,
 *       outputs, description) automatically. Not a shell tool; never evaluated here.</li>
 *   <li><b>Shell wrappers</b> — {@code bash build.sh}. As with the script enforcer, a
 *       shell wrapper is not by itself a build-tool invocation; the mandate already
 *       governs shell bodies.</li>
 *   <li><b>Other system commands</b> — git, ls-family, package installers ({@code pip},
 *       {@code apt}), compilers run directly, and everything else remains governed only
 *       by the existing mandate layers.</li>
 * </ul>
 *
 * <h3>Toggle</h3>
 * <p>Default on. Disable persistently with {@code buildEnforcerEnabled: false} in
 * {@code ~/.kompile/harness-config.json}, or per-process with the environment variable
 * {@code KOMPILE_BUILD_ENFORCER} ({@code off|false|0} disables, {@code on|true|1} forces).
 * The config read is cached briefly so per-segment evaluation stays allocation-free.</p>
 */
public final class BuildEnforcerPolicy {

    private BuildEnforcerPolicy() {}

    /**
     * Build-tool head commands banned through raw shell tools. Deliberately excludes
     * package installers that do not build project artifacts (pip/apt/brew), compilers
     * run directly (gcc/clang/javac — javac is already an interpreter-head ban in
     * {@link ScriptEnforcerPolicy}), and shell wrappers ({@code bash build.sh}).
     */
    public static final Set<String> BUILD_TOOL_HEADS = Set.of(
            // JVM build tools (mvnw/gradlew wrappers resolve to these basenames too)
            "mvn", "mvnw", "gradle", "gradlew", "ant", "sbt", "mill", "lein",
            // Make family
            "make", "gmake", "bmake", "cmake", "ninja", "meson",
            // Multi-language build graphs
            "bazel", "bazelisk", "buck", "buck2", "pants", "please",
            // Rust / Go
            "cargo", "go",
            // JavaScript / TypeScript package managers and runners
            "npm", "yarn", "pnpm",
            // Python project builders
            "hatch", "pdm", "poetry",
            // Other language ecosystems
            "mix", "stack", "cabal", "composer", "swift");

    /** Environment override parsed once per check: off|false|0 disable, on|true|1 force. */
    private static final String ENV_OVERRIDE = "KOMPILE_BUILD_ENFORCER";

    private static final long CACHE_TTL_MS = 2_000;

    /** Test seam: when non-null, wins over config and environment. */
    static volatile Boolean testOverride;

    private record Snapshot(Path configPath, Path harnessPath, long readAt, boolean enabled,
                            List<CommandEnforcerConfig.CompiledBan> bans) { }

    private static volatile Snapshot cache;

    /**
     * Violation message for a segment head command, or {@code null} when the head is
     * compliant (or the enforcer is disabled). {@code head} is already basename'd and
     * lowercased by the caller.
     */
    public static String headViolation(String head) {
        if (head == null || head.isBlank() || !isEnabled()) {
            return null;
        }
        String normalized = head.toLowerCase(Locale.ROOT);
        if (BUILD_TOOL_HEADS.contains(normalized)) {
            return "Build tools are banned in shell commands by the build enforcer"
                    + " (`" + normalized + "`) — raw builds leave no record of the commit,"
                    + " session, or output. Run it with the `build` tool, which validates the"
                    + " command and records build provenance automatically; git and other"
                    + " system commands remain available through bash";
        }
        return null;
    }

    /**
     * Violation message when a command matches a user-configured build ban regex
     * ({@code ~/.kompile/config/build-enforcer-config.json}), or {@code null} when compliant
     * (or the enforcer is disabled). Enforced on both the {@code build} tool and raw shell tools.
     */
    public static String patternViolation(String command) {
        if (command == null || command.isBlank() || !isEnabled()) {
            return null;
        }
        String matched = CommandEnforcerConfig.matchingBan(snapshot().bans(), command);
        if (matched != null) {
            return "Build command blocked by the build enforcer (matched ban pattern `"
                    + matched + "`). Ask the user or adjust patterns with `/build-enforcer`";
        }
        return null;
    }

    /**
     * Load the persisted build enforcer config, falling back to {@link HarnessConfig#isBuildEnforcerEnabled()}
     * for {@code enabled} when {@code ~/.kompile/config/build-enforcer-config.json} does not exist yet.
     */
    public static CommandEnforcerConfig loadConfig() throws IOException {
        Path path = CommandEnforcerConfig.buildPath();
        if (Files.exists(path)) {
            return CommandEnforcerConfig.load(path, true);
        }
        boolean legacyEnabled = true;
        try {
            legacyEnabled = HarnessConfig.load().isBuildEnforcerEnabled();
        } catch (RuntimeException ignored) {
            // fail closed to default-on
        }
        return new CommandEnforcerConfig(legacyEnabled, List.of());
    }

    /** True when the build enforcer is active (default on; env/config can disable). */
    public static boolean isEnabled() {
        Boolean override = testOverride;
        if (override != null) {
            return override;
        }
        String env = System.getenv(ENV_OVERRIDE);
        if (env != null && !env.isBlank()) {
            String value = env.trim().toLowerCase(Locale.ROOT);
            if (Set.of("off", "false", "0", "no", "disabled").contains(value)) {
                return false;
            }
            if (Set.of("on", "true", "1", "yes", "enabled").contains(value)) {
                return true;
            }
        }
        return snapshot().enabled();
    }

    private static Snapshot snapshot() {
        Path configPath = CommandEnforcerConfig.buildPath();
        Path harnessPath = HarnessConfig.getConfigFilePath();
        long now = System.currentTimeMillis();
        Snapshot current = cache;
        if (current != null
                && Objects.equals(current.configPath(), configPath)
                && Objects.equals(current.harnessPath(), harnessPath)
                && (now - current.readAt()) < CACHE_TTL_MS) {
            return current;
        }
        Snapshot loaded;
        try {
            CommandEnforcerConfig cfg = loadConfig();
            loaded = new Snapshot(configPath, harnessPath, now, cfg.enabled(), cfg.compileAll());
        } catch (IOException | RuntimeException e) {
            // fail closed to the default-on posture on config read failure
            loaded = new Snapshot(configPath, harnessPath, now, true, List.of());
        }
        cache = loaded;
        return loaded;
    }

    /** Drop the config cache so a config edit is observed on the next call. */
    public static void resetCache() {
        cache = null;
    }
}
