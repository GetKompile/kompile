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

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Deterministic process enforcer: blocks shell and background process commands matching
 * user-configured regex ban patterns ({@code ~/.kompile/config/process-enforcer-config.json},
 * configured via {@code /process-enforcer} or the web harness UI).
 *
 * <p>Evaluated inside {@link ShellMandatePolicy} (covering {@code process}, {@code bash},
 * MCP tool-call guard, inline judge/keyword lanes, and provider hooks) as well as directly
 * inside {@code BackgroundProcessManager} on launch.</p>
 *
 * <p>Default on with an empty ban list. Disable persistently with {@code /process-enforcer off}
 * or per-process with {@code KOMPILE_PROCESS_ENFORCER=off|false|0} ({@code on|true|1} forces).</p>
 */
public final class ProcessEnforcerPolicy {

    private ProcessEnforcerPolicy() { }

    /** Environment override parsed once per check: off|false|0 disable, on|true|1 force. */
    private static final String ENV_OVERRIDE = "KOMPILE_PROCESS_ENFORCER";

    private static final long CACHE_TTL_MS = 2_000;

    /** Test seam: when non-null, wins over config and environment for enabled state. */
    static volatile Boolean testOverride;

    private record Snapshot(Path path, long readAt, boolean enabled,
                            List<CommandEnforcerConfig.CompiledBan> bans) { }

    private static volatile Snapshot cache;

    /**
     * Violation message for a process/shell command when a user-configured ban pattern matches,
     * or {@code null} when compliant (or the enforcer is disabled).
     */
    public static String commandViolation(String command) {
        if (command == null || command.isBlank() || !isEnabled()) {
            return null;
        }
        String matched = CommandEnforcerConfig.matchingBan(snapshot().bans(), command);
        if (matched != null) {
            return "Process command blocked by the process enforcer (matched ban pattern `"
                    + matched + "`). Ask the user or adjust patterns with `/process-enforcer`";
        }
        return null;
    }

    /** True when the process enforcer is active (default on; env/config can disable). */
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
        Path path = CommandEnforcerConfig.processPath();
        long now = System.currentTimeMillis();
        Snapshot current = cache;
        if (current != null && Objects.equals(current.path(), path) && (now - current.readAt()) < CACHE_TTL_MS) {
            return current;
        }
        Snapshot loaded;
        try {
            CommandEnforcerConfig cfg = CommandEnforcerConfig.load(path, true);
            loaded = new Snapshot(path, now, cfg.enabled(), cfg.compileAll());
        } catch (IOException | RuntimeException e) {
            loaded = new Snapshot(path, now, true, List.of());
        }
        cache = loaded;
        return loaded;
    }

    /** Drop the config cache so an edit is observed on the next call. */
    public static void resetCache() {
        cache = null;
    }
}
