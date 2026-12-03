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
import ai.kompile.project.KompileProjectStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Static lane enforcer: a deterministic ban on hand-rolled cross-session locks and queues
 * in shell tools, so that waiting for shared build/test capacity goes through the harness.
 *
 * <p>Sessions that share a machine used to serialize heavy work with a lock file and a
 * private waiter script. Neither is visible to the harness or to the other sessions: nobody
 * can list the queue, a waiter is never woken, and two waiters that each wait for the other
 * to go quiet hold the lane until a timeout. The harness already owns that lane (a refused
 * launch is queued in arrival order and its session is woken), so this layer blocks the
 * shell forms and names the harness path. Like {@link BuildEnforcerPolicy} it is evaluated
 * per shell segment inside {@code ShellMandatePolicy.analyzeSegment}, with no LLM and no
 * fail-open.</p>
 *
 * <h3>What is banned</h3>
 * <ul>
 *   <li><b>Lock commands in a tool call</b> — any shell segment whose head is a lock
 *       utility (see {@link #LOCK_COMMAND_HEADS}), including behind wrappers and inside
 *       {@code bash -c} bodies.</li>
 *   <li><b>Private scripts that take a lock</b> — {@code bash FILE}, {@code source FILE},
 *       or a path-qualified shell script, when the file lies outside the project and one of
 *       its lines runs a lock utility. That is the lock-and-wait chain script.</li>
 * </ul>
 *
 * <h3>What stays allowed</h3>
 * <ul>
 *   <li><b>Project scripts</b> — a script inside the project (the nearest ancestor of the
 *       working directory holding {@code .git} or a kompile project manifest), or inside
 *       any other repository or kompile project below the home directory, is that
 *       project's own reviewed tooling and may guard itself with a lock.</li>
 *   <li><b>Naming a lock utility</b> without running it: {@code command -v flock},
 *       {@code echo flock}.</li>
 *   <li><b>Scripts the policy cannot read</b> — a path built from a variable, a missing
 *       file, or a file over {@link #MAX_SCRIPT_BYTES}. Only the file named in the call is
 *       read; scripts it runs in turn are not followed.</li>
 * </ul>
 *
 * <h3>Toggle</h3>
 * <p>Default on. Disable persistently with {@code laneEnforcerEnabled: false} in
 * {@code ~/.kompile/harness-config.json}, or per-process with the environment variable
 * {@code KOMPILE_LANE_ENFORCER} ({@code off|false|0} disables, {@code on|true|1} forces).</p>
 */
public final class LaneEnforcerPolicy {

    private LaneEnforcerPolicy() {}

    /** Lock utilities: util-linux, procmail, liblockfile, moreutils, daemontools, chiark. */
    public static final Set<String> LOCK_COMMAND_HEADS = Set.of(
            "flock", "lockfile", "lockfile-create", "lockfile-remove", "lockfile-touch",
            "lockfile-check", "dotlockfile", "lckdo", "setlock", "with-lock-ex");

    /** Scripts above this size are not read. */
    static final long MAX_SCRIPT_BYTES = 512 * 1024;

    private static final Pattern SHELL_SHEBANG = Pattern.compile("#!.*\\b(?:sh|bash|zsh|dash|ksh)\\b.*");

    private static final String WHY = "a lock file with a private waiter is invisible to the harness"
            + " and to every other session";

    private static final String REDIRECT = "The harness owns the shared lane: start the work with"
            + " `process action=launch`. When another session holds the lane the launch is refused"
            + " before anything runs, this session joins the queue in arrival order, and the refusal"
            + " says how it is woken when its turn comes; launch again then."
            + " `edit_coordinator action=query_activities` shows the holder and the queue."
            + " To keep a lane across several steps, hold a coordinator lock instead:"
            + " `edit_coordinator action=acquire_lock lock_name=<name>` takes it or queues this session,"
            + " the first waiter is woken when it is released, and `action=release_lock` gives it up."
            + " A project script that must exclude other runs of itself calls"
            + " `kompile edit-coordinator lock-hold --name <name>`, which holds that same lock until"
            + " the script exits."
            + " Which commands take the lane is the project's resource policy"
            + " (`.kompile/resource-policy.json`, `/resources`): if this work is not classed `high`"
            + " there, ask the user for a rule instead of locking by hand";

    /** Environment override parsed once per check: off|false|0 disable, on|true|1 force. */
    private static final String ENV_OVERRIDE = "KOMPILE_LANE_ENFORCER";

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
        if (!LOCK_COMMAND_HEADS.contains(normalized)) {
            return null;
        }
        return "Hand-rolled locks and queues are banned in shell commands by the lane enforcer"
                + " (`" + normalized + "`) — " + WHY + ". " + REDIRECT;
    }

    /** Violation message for a private script whose {@code line} runs {@code lockCommand}. */
    static String scriptViolation(String script, int line, String lockCommand) {
        return "This call runs a private script that takes its own lock (`" + script + "` line "
                + line + ": `" + lockCommand + "`), which the lane enforcer bans — " + WHY
                + ". Run the project's build and test commands themselves, not a lock-and-wait"
                + " wrapper around them. " + REDIRECT;
    }

    /**
     * Lines of the script a shell segment executes, when that script is the session's own
     * (outside the project) and readable; otherwise an empty list.
     *
     * @param operand            the script path as written in the command
     * @param workingDirectory   directory relative paths resolve against; {@code null} = this process's
     * @param requireShellScript true when the file is executed directly, so only a shell
     *                           shebang makes it a shell script
     */
    static List<String> privateScriptLines(String operand, Path workingDirectory, boolean requireShellScript) {
        if (operand == null || operand.isBlank() || operand.indexOf('$') >= 0 || operand.indexOf('`') >= 0) {
            return List.of();
        }
        try {
            String expanded = operand.startsWith("~/")
                    ? System.getProperty("user.home") + operand.substring(1) : operand;
            Path base = workingDirectory != null ? workingDirectory : Path.of(System.getProperty("user.dir"));
            Path script = base.resolve(expanded).toAbsolutePath().normalize();
            if (!Files.isRegularFile(script) || Files.size(script) > MAX_SCRIPT_BYTES) {
                return List.of();
            }
            Path real = script.toRealPath();
            Path project = projectRoot(base);
            if (project != null && real.startsWith(project)) {
                return List.of();
            }
            // A script kept in another repository or project is that project's own tooling
            // wherever it is called from: a session in one checkout runs the tracked wrappers
            // of its sibling by absolute path. Refusing those left that work no way to run.
            // A repository rooted at the home directory or above covers every private
            // directory, so it vouches for nothing.
            Path scriptProject = real.getParent() == null ? null : projectRoot(real.getParent());
            Path home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
            if (scriptProject != null && !home.startsWith(scriptProject)) {
                return List.of();
            }
            List<String> lines = new String(Files.readAllBytes(script), StandardCharsets.UTF_8).lines().toList();
            if (requireShellScript && (lines.isEmpty() || !SHELL_SHEBANG.matcher(lines.get(0)).matches())) {
                return List.of();
            }
            return lines;
        } catch (IOException | InvalidPathException | SecurityException e) {
            return List.of();
        }
    }

    /** Nearest ancestor of {@code directory} that is a repository or kompile project root. */
    private static Path projectRoot(Path directory) throws IOException {
        Path current = directory.toAbsolutePath().normalize();
        if (Files.exists(current)) {
            current = current.toRealPath();
        }
        for (; current != null; current = current.getParent()) {
            if (Files.exists(current.resolve(".git"))
                    || Files.isRegularFile(current.resolve(KompileProjectStore.MANIFEST_FILE))) {
                return current;
            }
        }
        return null;
    }

    /** True when the lane enforcer is active (default on; env/config can disable). */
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
            enabled = HarnessConfig.load().isLaneEnforcerEnabled();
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
