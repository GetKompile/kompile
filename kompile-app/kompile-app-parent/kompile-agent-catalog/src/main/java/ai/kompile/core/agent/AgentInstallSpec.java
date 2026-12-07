/*
 * Copyright 2025 Kompile Inc.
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

package ai.kompile.core.agent;

import java.util.List;
import java.util.Map;

/**
 * How a CLI agent harness is installed: the vendor's own installer one-liner and where
 * that installer puts the binary. Loaded from the {@code install} block of
 * {@code cli-agents.json}; an agent without one has no managed installer.
 *
 * @param command        POSIX shell command (run through {@code bash -c})
 * @param windowsCommand PowerShell command (run through {@code powershell -Command})
 * @param binDirs        directories the POSIX installer writes the binary to; {@code ~/}
 *                       and {@code ${VAR}} are expanded. A freshly installed binary is
 *                       found here even before the shell's PATH picks the directory up.
 * @param windowsBinDirs the same for the Windows installer
 * @param environment          extra environment for the installer (e.g. non-interactive flags)
 * @param loginHint            the command that signs the harness in after installation
 * @param updateCommand        optional POSIX command that updates an existing installation
 *                             (defaults to re-running {@code command} when null/blank)
 * @param windowsUpdateCommand optional PowerShell command that updates an existing Windows
 *                             installation (defaults to re-running {@code windowsCommand})
 */
public record AgentInstallSpec(String command, String windowsCommand,
                               List<String> binDirs, List<String> windowsBinDirs,
                               Map<String, String> environment, String loginHint,
                               String updateCommand, String windowsUpdateCommand) {

    public AgentInstallSpec(String command, String windowsCommand,
                            List<String> binDirs, List<String> windowsBinDirs,
                            Map<String, String> environment, String loginHint) {
        this(command, windowsCommand, binDirs, windowsBinDirs, environment, loginHint, null, null);
    }

    public AgentInstallSpec {
        binDirs = binDirs == null ? List.of() : List.copyOf(binDirs);
        windowsBinDirs = windowsBinDirs == null ? List.of() : List.copyOf(windowsBinDirs);
        environment = environment == null ? Map.of() : Map.copyOf(environment);
    }

    /** The installer command for this platform, or null when it has none. */
    public String commandFor(boolean windows) {
        String chosen = windows ? windowsCommand : command;
        return chosen == null || chosen.isBlank() ? null : chosen;
    }

    /**
     * The update command for this platform, falling back to the installer command when no
     * dedicated update command is declared.
     */
    public String updateCommandFor(boolean windows) {
        String chosen = windows ? windowsUpdateCommand : updateCommand;
        if (chosen != null && !chosen.isBlank()) {
            return chosen;
        }
        return commandFor(windows);
    }

    /** The installer's binary directories for this platform (unexpanded). */
    public List<String> binDirsFor(boolean windows) {
        return windows ? windowsBinDirs : binDirs;
    }
}
