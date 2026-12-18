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
package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.enforcer.BuildEnforcerPolicy;
import ai.kompile.cli.main.chat.enforcer.CommandEnforcerConfig;
import ai.kompile.cli.main.chat.enforcer.ProcessEnforcerPolicy;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.UserInterruptException;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.function.BiConsumer;

/**
 * Model-free settings commands and interactive TUI wizard for {@code /build-enforcer}
 * and {@code /process-enforcer}, mirroring {@link SubagentConfigCommands}.
 */
public final class CommandEnforcerCommands {

    public enum Kind {
        BUILD(
                "/build-enforcer",
                "Build Enforcer",
                "KOMPILE_BUILD_ENFORCER",
                "Usage: /build-enforcer [status|on|off|ban <regex>|unban <regex>|clear-bans|help]\n"
                        + "Bare /build-enforcer opens the interactive settings wizard.\n"
                        + "on/off: enable or disable the build enforcer (raw-shell build-tool redirect + custom build bans).\n"
                        + "ban <regex>: block build commands matching a case-insensitive regex (enforced in both `build` and shell tools),\n"
                        + "  e.g. `mvn.*deploy`, `cargo\\s+publish`, or `-DskipTests`.\n"
                        + "unban <regex>: remove an exact saved ban pattern (or pass its 1-based index).\n"
                        + "clear-bans: remove all saved build command ban patterns.\n"
                        + "Applies immediately to subsequent tool calls without restarting."
        ),
        PROCESS(
                "/process-enforcer",
                "Process Enforcer",
                "KOMPILE_PROCESS_ENFORCER",
                "Usage: /process-enforcer [status|on|off|ban <regex>|unban <regex>|clear-bans|help]\n"
                        + "Bare /process-enforcer opens the interactive settings wizard.\n"
                        + "on/off: enable or disable the process enforcer without deleting saved patterns.\n"
                        + "ban <regex>: block process/shell commands matching a case-insensitive regex (enforced across `process` and `bash`),\n"
                        + "  e.g. `pkill\\s+-9`, `docker\\s+system\\s+prune`, or `rm\\s+-[rf]+`.\n"
                        + "unban <regex>: remove an exact saved ban pattern (or pass its 1-based index).\n"
                        + "clear-bans: remove all saved process ban patterns.\n"
                        + "Applies immediately to subsequent tool calls without restarting."
        );

        private final String slashCommand;
        private final String label;
        private final String envVar;
        private final String help;

        Kind(String slashCommand, String label, String envVar, String help) {
            this.slashCommand = slashCommand;
            this.label = label;
            this.envVar = envVar;
            this.help = help;
        }

        public String slashCommand() { return slashCommand; }
        public String label() { return label; }
        public String envVar() { return envVar; }
        public String help() { return help; }

        public Path defaultPath() {
            return this == BUILD ? CommandEnforcerConfig.buildPath() : CommandEnforcerConfig.processPath();
        }
    }

    private CommandEnforcerCommands() { }

    public static CommandEnforcerConfig load(Kind kind, Path path) throws IOException {
        if (kind == Kind.BUILD && path.equals(CommandEnforcerConfig.buildPath())) {
            return BuildEnforcerPolicy.loadConfig();
        }
        return CommandEnforcerConfig.load(path, true);
    }

    public static void save(Kind kind, Path path, CommandEnforcerConfig config) throws IOException {
        config.save(path);
        if (kind == Kind.BUILD) {
            if (path.equals(CommandEnforcerConfig.buildPath())) {
                try {
                    HarnessConfig harness = HarnessConfig.load();
                    if (harness.isBuildEnforcerEnabled() != config.enabled()) {
                        harness.setBuildEnforcerEnabled(config.enabled());
                        harness.save();
                    }
                } catch (RuntimeException ignored) {
                    // Best-effort sync with legacy harness-config.json toggle.
                }
            }
            BuildEnforcerPolicy.resetCache();
        } else {
            ProcessEnforcerPolicy.resetCache();
        }
    }

    public static String command(Kind kind, Path path, String arguments) throws IOException {
        String input = arguments == null ? "" : arguments.strip();
        String[] parts = input.split("\\s+", 2);
        String action = parts[0].toLowerCase(Locale.ROOT);
        String value = parts.length == 2 ? parts[1].strip() : "";
        if (action.equals("help")) {
            return kind.help();
        }
        CommandEnforcerConfig config = load(kind, path);
        if (input.isEmpty() || action.equals("status")) {
            return status(kind, path, config);
        }
        var bans = new ArrayList<>(config.bannedPatterns());
        switch (action) {
            case "on", "enable" -> {
                if (!value.isEmpty()) throw new IllegalArgumentException(kind.help());
                config = new CommandEnforcerConfig(true, bans);
            }
            case "off", "disable" -> {
                if (!value.isEmpty()) throw new IllegalArgumentException(kind.help());
                config = new CommandEnforcerConfig(false, bans);
            }
            case "ban", "add" -> {
                if (value.isBlank()) {
                    throw new IllegalArgumentException("Usage: " + kind.slashCommand() + " ban <regex>");
                }
                bans.add(value);
                config = new CommandEnforcerConfig(config.enabled(), bans);
            }
            case "unban", "remove" -> {
                if (value.isBlank()) {
                    throw new IllegalArgumentException("Usage: " + kind.slashCommand() + " unban <regex>");
                }
                if (!bans.remove(value)) {
                    Integer idx = parseIndex(value, bans.size());
                    if (idx == null) {
                        throw new IllegalArgumentException("No ban pattern found: " + value);
                    }
                    bans.remove(idx.intValue());
                }
                config = new CommandEnforcerConfig(config.enabled(), bans);
            }
            case "clear-bans", "clear" -> {
                if (!value.isEmpty()) throw new IllegalArgumentException(kind.help());
                config = new CommandEnforcerConfig(config.enabled(), List.of());
            }
            default -> throw new IllegalArgumentException(kind.help());
        }
        save(kind, path, config);
        return kind.label() + " settings saved.\n" + status(kind, path, config);
    }

    public static String status(Kind kind, Path path, CommandEnforcerConfig config) {
        StringBuilder sb = new StringBuilder();
        sb.append(kind.label()).append(": ").append(config.enabled() ? "enabled" : "disabled");
        String env = System.getenv(kind.envVar());
        if (env != null && !env.isBlank()) {
            sb.append(" (env ").append(kind.envVar()).append("=").append(env.trim()).append(" overrides)");
        }
        sb.append("\nConfig file: ").append(path);
        sb.append("\nBanned patterns (").append(config.bannedPatterns().size()).append("):");
        if (config.bannedPatterns().isEmpty()) {
            sb.append(" none");
        } else {
            for (int i = 0; i < config.bannedPatterns().size(); i++) {
                sb.append("\n  ").append(i + 1).append(". ").append(config.bannedPatterns().get(i));
            }
        }
        if (kind == Kind.BUILD) {
            sb.append("\nBuilt-in shell-redirected build tools: ")
                    .append(String.join(", ", new TreeSet<>(BuildEnforcerPolicy.BUILD_TOOL_HEADS)));
        }
        return sb.toString();
    }

    /** Interactive TUI wizard shown when running bare {@code /build-enforcer} or {@code /process-enforcer}. */
    public static void wizard(Kind kind, LineReader reader, Path path,
                              BiConsumer<String, List<String>> showPage,
                              Runnable closePage) {
        String notice = null;
        try {
            while (true) {
                CommandEnforcerConfig config;
                try {
                    config = load(kind, path);
                } catch (IOException e) {
                    notice = "Could not load config: " + e.getMessage();
                    config = CommandEnforcerConfig.defaults();
                }
                showPage.accept(kind.label(), renderWizardLines(kind, path, config, notice));
                String raw;
                try {
                    raw = reader.readLine("Choice [0-4, Enter to close]: ");
                } catch (UserInterruptException | EndOfFileException done) {
                    return;
                }
                if (raw == null) {
                    return;
                }
                String choice = raw.trim().toLowerCase(Locale.ROOT);
                if (choice.isEmpty() || "0".equals(choice) || "q".equals(choice) || "done".equals(choice)) {
                    return;
                }
                try {
                    switch (choice) {
                        case "1" -> {
                            CommandEnforcerConfig updated = new CommandEnforcerConfig(!config.enabled(), config.bannedPatterns());
                            save(kind, path, updated);
                            notice = kind.label() + " " + (updated.enabled() ? "enabled" : "disabled") + ".";
                        }
                        case "2" -> {
                            String pattern = prompt(reader, "Regex pattern to ban (blank to cancel): ");
                            if (pattern == null || pattern.isBlank()) {
                                notice = "Cancelled.";
                            } else {
                                var bans = new ArrayList<>(config.bannedPatterns());
                                bans.add(pattern);
                                save(kind, path, new CommandEnforcerConfig(config.enabled(), bans));
                                notice = "Added ban pattern: " + pattern.strip();
                            }
                        }
                        case "3" -> {
                            if (config.bannedPatterns().isEmpty()) {
                                notice = "No ban patterns to remove.";
                            } else {
                                String target = prompt(reader, "Pattern or 1-based index to remove (blank to cancel): ");
                                if (target == null || target.isBlank()) {
                                    notice = "Cancelled.";
                                } else {
                                    var bans = new ArrayList<>(config.bannedPatterns());
                                    String removed;
                                    if (bans.remove(target.strip())) {
                                        removed = target.strip();
                                    } else {
                                        Integer idx = parseIndex(target.strip(), bans.size());
                                        if (idx == null) {
                                            notice = "No ban pattern found: " + target.strip();
                                            continue;
                                        }
                                        removed = bans.remove(idx.intValue());
                                    }
                                    save(kind, path, new CommandEnforcerConfig(config.enabled(), bans));
                                    notice = "Removed ban pattern: " + removed;
                                }
                            }
                        }
                        case "4" -> {
                            save(kind, path, new CommandEnforcerConfig(config.enabled(), List.of()));
                            notice = "Cleared all ban patterns.";
                        }
                        default -> notice = "Enter a number from 0 to 4.";
                    }
                } catch (IllegalArgumentException | IOException e) {
                    notice = "Error: " + e.getMessage();
                }
            }
        } finally {
            closePage.run();
        }
    }

    static List<String> renderWizardLines(Kind kind, Path path, CommandEnforcerConfig config, String notice) {
        List<String> lines = new ArrayList<>();
        lines.add("Status:  " + (config.enabled() ? "ENABLED" : "DISABLED"));
        lines.add("Config:  " + path);
        lines.add("Bans:    " + (config.bannedPatterns().isEmpty() ? "none" : config.bannedPatterns().size() + " regex pattern(s)"));
        for (int i = 0; i < config.bannedPatterns().size(); i++) {
            lines.add("  " + (i + 1) + ". " + config.bannedPatterns().get(i));
        }
        if (kind == Kind.BUILD) {
            lines.add("Built-in shell redirect: " + BuildEnforcerPolicy.BUILD_TOOL_HEADS.size() + " build tool heads -> `build` tool");
        }
        if (notice != null && !notice.isBlank()) {
            lines.add("-> " + notice);
        }
        lines.add("");
        lines.add("  1) Toggle " + kind.label() + " [currently " + (config.enabled() ? "ON" : "OFF") + "]");
        lines.add("  2) Add regex ban pattern");
        lines.add("  3) Remove ban pattern");
        lines.add("  4) Clear all ban patterns");
        lines.add("  0) Done");
        return lines;
    }

    private static String prompt(LineReader reader, String label) {
        try {
            return reader.readLine(label);
        } catch (UserInterruptException | EndOfFileException done) {
            return null;
        }
    }

    private static Integer parseIndex(String text, int size) {
        try {
            int oneBased = Integer.parseInt(text);
            if (oneBased >= 1 && oneBased <= size) {
                return oneBased - 1;
            }
        } catch (NumberFormatException ignored) {
            // Not an index; caller handles literal mismatch.
        }
        return null;
    }
}
