/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.util.NativeCliProcess;
import ai.kompile.core.agent.AgentInstallSpec;
import ai.kompile.core.agent.AgentProvider;
import ai.kompile.core.agent.CliAgentRegistry;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Installs the agent harnesses Kompile chat shells out to (Claude Code, Codex, OpenCode,
 * Antigravity) with each vendor's own installer, as declared in the {@code install} block of
 * {@code cli-agents.json}. Kompile does not repackage the CLIs: it runs the official one-liner,
 * streams its output into the chat, then verifies the binary and says how to sign in.
 *
 * <p>Backs the {@code /install [agent] [--force]} chat command in both standard and
 * passthrough chat. Bare {@code /install} lists every harness with its install state and
 * prompts for one to install.</p>
 */
public final class HarnessInstaller {

    static final long INSTALL_TIMEOUT_MINUTES = 15;
    public static final String AUTO_INSTALL_PROPERTY = "kompile.harness.autoInstall";
    public static final String DISABLE_AUTO_INSTALL_ENV = "KOMPILE_DISABLE_AUTO_INSTALL";
    private static final long VERSION_TIMEOUT_SECONDS = 15;
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]|\u001B[()][A-Z0-9]");
    private static final Pattern ENV_VAR = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    private HarnessInstaller() {
    }

    /** What an installer run produced: its exit code, or why it never finished. */
    record InstallerRun(int exitCode, String failure) {
        boolean succeeded() {
            return failure == null && exitCode == 0;
        }
    }

    /** Registry harnesses that declare a vendor installer for this platform. */
    public static List<AgentProvider> installable() {
        boolean windows = isWindows();
        return CliAgentRegistry.loadAll().stream()
                .filter(agent -> agent.getInstall() != null && agent.getInstall().commandFor(windows) != null)
                .toList();
    }

    /** The installable harness a user-typed name refers to (registry name, command or display name). */
    public static Optional<AgentProvider> find(String name) {
        return matching(installable(), name);
    }

    /** Whether the named agent has a managed installer on this platform. */
    public static boolean canInstall(String agentName) {
        return agentName != null && find(agentName).isPresent();
    }

    /**
     * Whether on-demand in-harness agent download is enabled when a user tries to use
     * an uninstalled agent. Enabled by default; disable with
     * {@code -Dkompile.harness.autoInstall=false} or {@code KOMPILE_DISABLE_AUTO_INSTALL=1}
     * to require manual {@code /install <agent>}.
     */
    public static boolean isAutoInstallEnabled() {
        String prop = System.getProperty(AUTO_INSTALL_PROPERTY);
        if (prop != null && !prop.isBlank()) {
            return !"false".equalsIgnoreCase(prop.trim()) && !"0".equals(prop.trim());
        }
        String env = System.getenv(DISABLE_AUTO_INSTALL_ENV);
        if (env != null && !env.isBlank()) {
            String normalized = env.trim().toLowerCase(Locale.ROOT);
            return !("1".equals(normalized) || "true".equals(normalized) || "yes".equals(normalized));
        }
        return true;
    }

    /**
     * Ensure the requested agent CLI is available, downloading it in-harness on first use
     * when it is not yet installed and declares a managed vendor installer.
     *
     * <p>Manual {@code /install <agent>} remains available at any time. If the agent is
     * already installed, returns its path immediately without running the installer.
     * Returns {@code null} when auto-install is disabled, no installer exists, or installation
     * fails.</p>
     */
    public static String ensureInstalled(String agentName, Consumer<String> out) {
        if (agentName == null || agentName.isBlank()) {
            return null;
        }
        String existing = SubprocessAgentRunner.resolveAgentBinary(agentName);
        if (existing != null) {
            return existing;
        }
        Optional<AgentProvider> harness = find(agentName);
        if (harness.isEmpty()) {
            return null;
        }
        return ensureInstalled(harness.get(), out);
    }

    static String ensureInstalled(AgentProvider agent, Consumer<String> out) {
        if (agent == null) {
            return null;
        }
        String existing = locate(agent);
        if (existing != null) {
            return existing;
        }
        if (!isAutoInstallEnabled()) {
            return null;
        }
        Consumer<String> sink = out != null ? out : ignored -> { };
        sink.accept(displayName(agent) + " ('" + agent.getCommand()
                + "') is not installed — downloading in harness...");
        String outcome = install(agent, false, sink);
        for (String line : outcome.split("\n")) {
            if (!line.isBlank()) {
                sink.accept(line);
            }
        }
        return locate(agent);
    }

    /**
     * The {@code /install} command.
     *
     * @param args   the command's arguments: an optional harness name and {@code --force}
     * @param out    receives installer progress lines as they are produced
     * @param prompt shows the given lines and reads one answer; null when the chat cannot
     *               prompt, in which case bare {@code /install} only lists the harnesses
     * @return the outcome to show the user
     */
    public static String run(String args, Consumer<String> out,
                             BiFunction<List<String>, String, String> prompt) {
        List<String> tokens = new ArrayList<>(Arrays.asList(
                args == null || args.isBlank() ? new String[0] : args.trim().split("\\s+")));
        boolean force = tokens.remove("--force") | tokens.remove("--reinstall");
        if (tokens.size() > 1) {
            return usage();
        }
        List<AgentProvider> harnesses = installable();
        if (harnesses.isEmpty()) {
            return "No agent harness installers are registered for this platform.";
        }
        if (!tokens.isEmpty()) {
            Optional<AgentProvider> target = matching(harnesses, tokens.get(0));
            return target.isPresent() ? install(target.get(), force, out) : unknown(tokens.get(0), harnesses);
        }

        List<String> lines = statusLines(harnesses);
        if (prompt == null) {
            return String.join("\n", lines) + "\n\nInstall one with: /install <agent> [--force]";
        }
        List<String> menu = new ArrayList<>(lines);
        menu.add("");
        menu.add("Enter a number or name to install (add --force to rerun an installed one); blank cancels.");
        String answer = prompt.apply(menu, "install> ");
        if (answer == null || answer.isBlank()) {
            return "Install cancelled.";
        }
        List<String> chosen = new ArrayList<>(Arrays.asList(answer.trim().split("\\s+")));
        force |= chosen.remove("--force") | chosen.remove("--reinstall");
        if (chosen.size() != 1) {
            return usage();
        }
        Optional<AgentProvider> target = choose(harnesses, chosen.get(0));
        return target.isPresent() ? install(target.get(), force, out) : unknown(chosen.get(0), harnesses);
    }

    /**
     * Run the agent's vendor installer, unless it is already installed and {@code force}
     * is off, then verify the binary and report where it is and how to sign in.
     */
    public static String install(AgentProvider agent, boolean force, Consumer<String> out) {
        String name = displayName(agent);
        String existing = locate(agent);
        if (existing != null && !force) {
            return name + " is already installed at " + existing + version(existing)
                    + ". Run /install " + agent.getCommand() + " --force to run its installer again.";
        }
        boolean windows = isWindows();
        AgentInstallSpec spec = agent.getInstall();
        String command = spec == null ? null : spec.commandFor(windows);
        if (command == null) {
            return "Kompile has no installer for " + name + " on this platform; install the '"
                    + agent.getCommand() + "' CLI yourself and put it on PATH.";
        }

        out.accept("Installing " + name + " with its official installer: " + command);
        InstallerRun run = runInstaller(installerCommand(command, windows), spec.environment(), out,
                INSTALL_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        // The PATH cache would keep answering "not installed" for its TTL. (Model discovery
        // caches only usable catalogs, so the next picker discovers the new CLI's models live.)
        SubprocessAgentRunner.invalidateAgentBinaryCache();
        if (run.failure() != null) {
            return name + " was not installed: " + run.failure() + ". Retry, or run it yourself: " + command;
        }

        String installed = locate(agent);
        if (!run.succeeded() || installed == null) {
            String why = !run.succeeded()
                    ? "its installer exited with code " + run.exitCode()
                    : "its installer finished but no '" + agent.getCommand() + "' binary is on PATH or in "
                            + String.join(", ", spec.binDirsFor(windows));
            return name + " was not installed: " + why + ". Run it yourself to see the full output: " + command;
        }

        StringBuilder result = new StringBuilder("Installed ").append(name).append(" at ")
                .append(installed).append(version(installed)).append('.');
        Path directory = Path.of(installed).getParent();
        if (directory != null && !onPath(directory)) {
            result.append("\n").append(directory).append(" is not on this session's PATH; Kompile uses the binary")
                    .append(" directly, but add the directory to PATH (or open a new terminal if the installer")
                    .append(" updated your shell profile) so other tools find it too.");
        }
        if (spec.loginHint() != null && !spec.loginHint().isBlank()) {
            result.append("\nSign in before first use: ").append(spec.loginHint());
        }
        return result.toString();
    }

    /**
     * The agent's binary in its installer's directories, for when the installer's directory is
     * not (yet) on this process's PATH. Null when it is not there.
     */
    public static String findInInstallDirs(AgentProvider agent) {
        if (agent == null || agent.getInstall() == null || agent.getCommand() == null) {
            return null;
        }
        boolean windows = isWindows();
        return findBinary(agent.getCommand(),
                binDirs(agent.getInstall().binDirsFor(windows), System.getenv(),
                        System.getProperty("user.home")),
                windows);
    }

    /** Expand {@code ~/} and {@code ${VAR}} in installer directories; a directory naming an unset variable is dropped. */
    static List<Path> binDirs(List<String> raw, Map<String, String> environment, String home) {
        List<Path> directories = new ArrayList<>();
        for (String entry : raw) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            String expanded = entry.trim();
            if (home != null && (expanded.equals("~") || expanded.startsWith("~/") || expanded.startsWith("~\\"))) {
                expanded = home + expanded.substring(1);
            }
            Matcher matcher = ENV_VAR.matcher(expanded);
            StringBuilder resolved = new StringBuilder();
            boolean complete = true;
            while (matcher.find()) {
                String value = environment.get(matcher.group(1));
                if (value == null || value.isBlank()) {
                    complete = false;
                    break;
                }
                matcher.appendReplacement(resolved, Matcher.quoteReplacement(value));
            }
            if (!complete) {
                continue;
            }
            matcher.appendTail(resolved);
            directories.add(Path.of(resolved.toString()));
        }
        return directories;
    }

    static String findBinary(String command, List<Path> directories, boolean windows) {
        List<String> names = windows
                ? List.of(command + ".exe", command + ".cmd", command + ".bat", command)
                : List.of(command);
        for (Path directory : directories) {
            for (String name : names) {
                File candidate = directory.resolve(name).toFile();
                if (candidate.isFile() && candidate.canExecute()) {
                    return candidate.getAbsolutePath();
                }
            }
        }
        return null;
    }

    static List<String> installerCommand(String command, boolean windows) {
        return windows
                ? List.of("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", command)
                : List.of("bash", "-c", command);
    }

    /**
     * Run an installer with stdin closed (installers must not wait on the chat's terminal),
     * forwarding each cleaned output line as it arrives.
     */
    static InstallerRun runInstaller(List<String> command, Map<String, String> environment,
                                     Consumer<String> out, long timeout, TimeUnit unit) {
        ProcessBuilder builder = NativeCliProcess.processBuilder(command, null).redirectErrorStream(true);
        builder.environment().putAll(environment);
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            return new InstallerRun(-1, "could not start '" + command.get(0) + "' (" + e.getMessage() + ")");
        }
        Thread reader = new Thread(() -> {
            try (BufferedReader lines = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) {
                    String cleaned = clean(line);
                    if (!cleaned.isBlank()) {
                        out.accept("  " + cleaned);
                    }
                }
            } catch (IOException ignored) {
                // The stream closes when the installer exits or is destroyed.
            }
        }, "harness-installer-output");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(timeout, unit)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                reader.join(2000);
                return new InstallerRun(-1, "the installer did not finish within " + timeout + " "
                        + unit.name().toLowerCase(Locale.ROOT) + " and was stopped");
            }
            reader.join(2000);
            return new InstallerRun(process.exitValue(), null);
        } catch (InterruptedException e) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return new InstallerRun(-1, "the installation was interrupted");
        }
    }

    /** Strip colour codes and keep only what a carriage-return-redrawn spinner line ends on. */
    static String clean(String line) {
        String plain = ANSI.matcher(line).replaceAll("");
        int carriageReturn = plain.lastIndexOf('\r');
        return (carriageReturn >= 0 ? plain.substring(carriageReturn + 1) : plain).stripTrailing();
    }

    static List<String> statusLines(List<AgentProvider> harnesses) {
        List<String> lines = new ArrayList<>();
        lines.add("Agent harnesses:");
        for (int i = 0; i < harnesses.size(); i++) {
            AgentProvider agent = harnesses.get(i);
            String location = locate(agent);
            lines.add(String.format(Locale.ROOT, "  %d. %-12s %-10s %s", i + 1, displayName(agent),
                    agent.getCommand(), location == null ? "not installed" : "installed: " + location));
        }
        return lines;
    }

    private static Optional<AgentProvider> choose(List<AgentProvider> harnesses, String answer) {
        try {
            int index = Integer.parseInt(answer);
            return index >= 1 && index <= harnesses.size()
                    ? Optional.of(harnesses.get(index - 1)) : Optional.empty();
        } catch (NumberFormatException notANumber) {
            return matching(harnesses, answer);
        }
    }

    private static Optional<AgentProvider> matching(List<AgentProvider> harnesses, String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String wanted = name.trim();
        return harnesses.stream()
                .filter(agent -> wanted.equalsIgnoreCase(agent.getName())
                        || wanted.equalsIgnoreCase(agent.getCommand())
                        || wanted.equalsIgnoreCase(agent.getDisplayName()))
                .findFirst();
    }

    private static String locate(AgentProvider agent) {
        // Install dirs first: right after an install the PATH resolution cache can still
        // hold the pre-install miss for its TTL.
        String installed = findInInstallDirs(agent);
        return installed != null ? installed : SubprocessAgentRunner.resolveAgentBinary(agent.getCommand());
    }

    private static String version(String binary) {
        try {
            Process process = NativeCliProcess.processBuilder(List.of(binary, "--version"), null)
                    .redirectErrorStream(true).start();
            if (!process.waitFor(VERSION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return "";
            }
            String first = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                    .lines().map(HarnessInstaller::clean).filter(line -> !line.isBlank())
                    .findFirst().orElse("");
            return process.exitValue() == 0 && !first.isBlank() ? " (" + first.strip() + ")" : "";
        } catch (IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    private static boolean onPath(Path directory) {
        String path = System.getenv("PATH");
        if (path == null) {
            return false;
        }
        for (String entry : path.split(File.pathSeparator)) {
            if (entry.isBlank()) {
                continue;
            }
            try {
                if (Files.isSameFile(Path.of(entry), directory)) {
                    return true;
                }
            } catch (IOException | RuntimeException ignored) {
                // A missing or malformed PATH entry cannot be the installer's directory.
            }
        }
        return false;
    }

    private static String unknown(String name, List<AgentProvider> harnesses) {
        return "No installer for '" + name + "'. Installable harnesses: "
                + String.join(", ", harnesses.stream().map(AgentProvider::getCommand).toList());
    }

    private static String usage() {
        return "Usage: /install [" + String.join("|", installable().stream().map(AgentProvider::getCommand).toList())
                + "] [--force]";
    }

    private static String displayName(AgentProvider agent) {
        return agent.getDisplayName() == null || agent.getDisplayName().isBlank()
                ? agent.getCommand() : agent.getDisplayName();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
