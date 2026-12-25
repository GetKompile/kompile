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

import java.util.Locale;
import java.util.Set;

/**
 * Static script enforcer: a blanket, deterministic ban on programming-language execution
 * through shell tools unless the work runs as a registered kompile script.
 *
 * <p>LLMs routinely poll builds, scrape output, and glue workflows with one-off
 * {@code python3 -c …} / {@code node -e …} invocations that bypass every dedicated
 * harness path. Like {@link ShellMandatePolicy}, this layer is hard and probabilistic-free:
 * it is evaluated per shell segment inside {@code ShellMandatePolicy.analyzeSegment}, so
 * every enforcement lane (bash/process tool gates, the MCP tool-call guard, the inline
 * judge/keyword lanes, and provider hooks) blocks the same command list with no LLM and
 * no fail-open.</p>
 *
 * <h3>What is banned</h3>
 * <ul>
 *   <li><b>Interpreter heads</b> — {@code python3}, {@code node}, {@code java}, {@code perl},
 *       {@code ruby}, {@code Rscript}, and siblings (see {@link #BANNED_INTERPRETER_HEADS}),
 *       including behind wrappers ({@code env python3 …}, {@code timeout 5 node …}).</li>
 *   <li><b>Direct script execution</b> — {@code ./tool.py}, {@code script.mjs}, and any head
 *       naming a registered-script-language file extension (shebang execution).</li>
 * </ul>
 *
 * <h3>What stays allowed</h3>
 * <ul>
 *   <li><b>Build/test tooling</b> — {@code mvn}, {@code gradle}, {@code npm test},
 *       {@code cargo build}, {@code go build} are not interpreter heads. They are governed
 *       separately by the {@link BuildEnforcerPolicy}: build tools run through the
 *       {@code build} tool, never through raw shell.</li>
 *   <li><b>Shell scripts</b> — {@code bash build.sh}. The mandate already governs shell
 *       bodies (loops, sleeps, redirects); a shell wrapper is not by itself a one-off
 *       language script.</li>
 *   <li><b>Registered scripts</b> — the sanctioned path: {@code script_manager} registers a
 *       reusable script under kompile configuration ({@code ~/.kompile/scripts} or
 *       {@code <project>/.kompile/scripts}); the {@code script} tool runs it. The {@code script}
 *       tool is not a shell tool and is never evaluated by this policy.</li>
 * </ul>
 *
 * <h3>Toggle</h3>
 * <p>Default on. Disable persistently with {@code scriptEnforcerEnabled: false} in
 * {@code ~/.kompile/harness-config.json}, or per-process with the environment variable
 * {@code KOMPILE_SCRIPT_ENFORCER} ({@code off|false|0} disables, {@code on|true|1} forces).
 * The config read is cached briefly so per-segment evaluation stays allocation-free.</p>
 */
public final class ScriptEnforcerPolicy {

    private ScriptEnforcerPolicy() {}

    /**
     * Interpreter/REPL/script-runner heads banned outright. Deliberately excludes build
     * systems (mvn/gradle/cargo/go), package managers that only install or run project
     * targets (npm/yarn/pnpm/pip), and awk/sed (the shell mandate governs their
     * file-bypassing forms specifically).
     */
    public static final Set<String> BANNED_INTERPRETER_HEADS = Set.of(
            // Python family
            "python", "python2", "python3", "pypy", "pypy3", "ipython", "ipython3", "jython",
            // JavaScript/TypeScript family (npx is a one-off package runner)
            "node", "nodejs", "deno", "bun", "bunx", "tsx", "ts-node", "npx",
            // JVM languages
            "java", "javac", "jshell", "kotlin", "kotlinc", "scala", "scalac", "sbt", "groovy",
            // Other common one-liner targets
            "perl", "ruby", "irb", "pry", "php", "lua", "luajit",
            "r", "rscript", "julia", "octave", "tclsh",
            "ghc", "runghc", "erl", "escript", "elixir", "iex",
            "dart", "swift", "swiftc", "zig", "crystal", "nim", "dotnet");

    /**
     * File extensions whose direct execution ({@code ./report.py}) runs an interpreter via
     * shebang. Covers the same language families as {@link #BANNED_INTERPRETER_HEADS}.
     */
    public static final Set<String> BANNED_SCRIPT_EXTENSIONS = Set.of(
            "py", "pyw", "pyi", "js", "mjs", "cjs", "ts", "mts", "cts", "tsx", "jsx",
            "php", "rb", "pl", "pm", "lua", "tcl", "jl", "r", "java", "kt", "kts",
            "scala", "groovy", "dart", "ex", "exs", "erl", "swift", "cs");

    /** Environment override parsed once per check: off|false|0 disable, on|true|1 force. */
    private static final String ENV_OVERRIDE = "KOMPILE_SCRIPT_ENFORCER";

    private static final long CACHE_TTL_MS = 2_000;

    /** Test seam: when non-null, wins over config and environment. */
    static volatile Boolean testOverride;

    private static volatile long cacheReadAt;
    private static volatile boolean cachedEnabled;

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
        if (BANNED_INTERPRETER_HEADS.contains(normalized)) {
            return "Programming-language execution is banned in shell commands by the script enforcer"
                    + " (`" + normalized + "`). Register the work with the `script_manager` tool"
                    + " (`create_script` or `update_script`) and run it with the `script` tool"
                    + " (do not pass `" + normalized + "` to `build` — `build` is only for build"
                    + " systems like mvn/gradle/make/cargo/npm, and do not bypass with ad-hoc `.sh`"
                    + " wrappers; git and system commands remain available through bash)";
        }
        int dot = normalized.lastIndexOf('.');
        if (dot >= 0 && BANNED_SCRIPT_EXTENSIONS.contains(normalized.substring(dot + 1))) {
            return "Direct execution of a script file is banned by the script enforcer"
                    + " (`" + normalized + "`). Register the work with the `script_manager` tool"
                    + " (`create_script` or `update_script`) and run it with the `script` tool"
                    + " (do not pass direct scripts to `build` — `build` is only for build systems"
                    + " like mvn/gradle/make/cargo/npm; git and system commands remain available"
                    + " through bash)";
        }
        return null;
    }

    /** True when the script enforcer is active (default on; env/config can disable). */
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
        long now = System.currentTimeMillis();
        if (now - cacheReadAt < CACHE_TTL_MS) {
            return cachedEnabled;
        }
        boolean enabled;
        try {
            enabled = HarnessConfig.load().isScriptEnforcerEnabled();
        } catch (RuntimeException e) {
            enabled = true; // fail closed to the default-on posture on config read failure
        }
        cachedEnabled = enabled;
        cacheReadAt = now;
        return enabled;
    }

    /** Drop the config cache so a harness-config edit is observed on the next call. */
    static void resetCache() {
        cacheReadAt = 0;
    }
}
