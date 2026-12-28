/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.sources.ExternalVendorPathsStore;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.util.NativeCliProcess;
import ai.kompile.core.agent.AgentInstallSpec;
import ai.kompile.core.agent.AgentProvider;
import ai.kompile.core.agent.CliAgentRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.stream.Stream;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Installs, updates, inspects, and uninstalls the third-party agent harnesses Kompile chat
 * shells out to (Claude Code, Codex, Gemini, OpenCode, Antigravity, Pi) using each vendor's
 * official installer declared in {@code cli-agents.json}.
 *
 * <p>Kompile-managed installations are placed under {@code ~/.kompile/harnesses/<name>/}
 * (via {@code NPM_CONFIG_PREFIX}, {@code XDG_BIN_HOME}, {@code XDG_DATA_HOME},
 * {@code OPENCODE_INSTALL_DIR}, and post-install relocation for vendor scripts that hardcode
 * {@code ~/.local/bin}) so Kompile can track their disk footprint, update them in place,
 * and cleanly remove managed copies without touching externally installed user binaries.</p>
 *
 * <p>Backs the {@code /install [agent] [--force|--update|--uninstall]} chat command, the
 * {@code harness_manager} tool, and the web UI sign-in / harness manager.</p>
 */
public final class HarnessInstaller {

    public static final String MANAGED_DIR_NAME = "harnesses";
    public static final String AUTO_INSTALL_PROPERTY = "kompile.harness.autoInstall";
    public static final String DISABLE_AUTO_INSTALL_ENV = "KOMPILE_DISABLE_AUTO_INSTALL";

    static final long INSTALL_TIMEOUT_MINUTES = 15;
    static final String RECEIPT_FILE = ".kompile-managed.json";

    private static final long VERSION_TIMEOUT_SECONDS = 3;
    private static final Map<String, CachedVersion> VERSION_CACHE = new ConcurrentHashMap<>();
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private record CachedVersion(long mtimeMillis, String version) {
    }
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

    /** Structured inspection snapshot of one cataloged 3rd-party harness. */
    public record HarnessStatus(
            String id,
            String name,
            String displayName,
            String command,
            String description,
            boolean installed,
            boolean managedByKompile,
            String installLocation,
            String binaryPath,
            String managedDir,
            long sizeBytes,
            String version,
            String installCommand,
            String updateCommand,
            String loginHint,
            boolean canInstall,
            boolean canUpdate,
            boolean canUninstall,
            String desktopAppPath) {

        public HarnessStatus(
                String id,
                String name,
                String displayName,
                String command,
                String description,
                boolean installed,
                boolean managedByKompile,
                String installLocation,
                String binaryPath,
                String managedDir,
                long sizeBytes,
                String version,
                String installCommand,
                String updateCommand,
                String loginHint,
                boolean canInstall,
                boolean canUpdate,
                boolean canUninstall) {
            this(id, name, displayName, command, description, installed, managedByKompile,
                    installLocation, binaryPath, managedDir, sizeBytes, version, installCommand,
                    updateCommand, loginHint, canInstall, canUpdate, canUninstall, null);
        }

        public boolean desktopInstalled() {
            return desktopAppPath != null && !desktopAppPath.isBlank();
        }
    }

    /** Structured outcome of an install, update, or uninstall operation. */
    public record OperationResult(
            boolean ok,
            String action,
            String harness,
            String displayName,
            boolean installed,
            boolean alreadyInstalled,
            boolean updated,
            boolean managedByKompile,
            String binaryPath,
            String managedDir,
            String previousVersion,
            String version,
            long sizeBytes,
            String loginHint,
            String message,
            List<String> output) {
    }

    /** Root directory under {@code ~/.kompile} holding Kompile-managed 3rd-party harnesses. */
    public static Path managedHarnessesRoot() {
        return KompileHome.homeDirectory().toPath().resolve(MANAGED_DIR_NAME);
    }

    /** Managed installation directory for one harness under {@code ~/.kompile/harnesses/<name>}. */
    public static Path managedHarnessDir(AgentProvider agent) {
        return managedHarnessDir(managedHarnessesRoot(), agent);
    }

    static Path managedHarnessDir(Path harnessesRoot, AgentProvider agent) {
        String key = sanitizeHarnessDirName(agent);
        return harnessesRoot.toAbsolutePath().normalize().resolve(key);
    }

    static String sanitizeHarnessDirName(AgentProvider agent) {
        String raw = agent == null ? "" : (agent.getName() != null && !agent.getName().isBlank()
                ? agent.getName() : agent.getCommand());
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        String sanitized = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-");
        sanitized = sanitized.replaceAll("^-+|-+$", "");
        return sanitized.isEmpty() || ".".equals(sanitized) || "..".equals(sanitized) ? "unknown" : sanitized;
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

    /** Any cataloged harness matching a user-typed name (registry name, command or display name). */
    public static Optional<AgentProvider> findCataloged(String name) {
        return matching(CliAgentRegistry.loadAll(), name);
    }

    /** Whether the named agent has a managed installer on this platform. */
    public static boolean canInstall(String agentName) {
        return agentName != null && find(agentName).isPresent();
    }

    /**
     * Inspect every cataloged 3rd-party harness: whether it is installed, whether Kompile
     * manages it under {@code ~/.kompile/harnesses/}, its disk usage, and optionally its version.
     * Probes run concurrently so multiple installed CLIs do not stall status loading serially.
     */
    public static List<HarnessStatus> inspectAll(boolean probeVersion) {
        Path root = managedHarnessesRoot();
        List<AgentProvider> agents = CliAgentRegistry.loadAll();
        if (!probeVersion || agents.size() <= 1) {
            List<HarnessStatus> out = new ArrayList<>(agents.size());
            for (AgentProvider agent : agents) {
                out.add(inspect(agent, root, probeVersion));
            }
            return out;
        }
        int threads = Math.min(agents.size(), 6);
        ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "kompile-harness-inspect");
            t.setDaemon(true);
            return t;
        });
        try {
            List<CompletableFuture<HarnessStatus>> futures = agents.stream()
                    .map(agent -> CompletableFuture.supplyAsync(() -> inspect(agent, root, true), pool))
                    .toList();
            List<HarnessStatus> out = new ArrayList<>(agents.size());
            for (int i = 0; i < agents.size(); i++) {
                try {
                    out.add(futures.get(i).get(4, TimeUnit.SECONDS));
                } catch (Exception timedOut) {
                    out.add(inspect(agents.get(i), root, false));
                }
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    /** Inspect one harness against the default {@code ~/.kompile/harnesses} root. */
    public static HarnessStatus inspect(AgentProvider agent, boolean probeVersion) {
        return inspect(agent, managedHarnessesRoot(), probeVersion);
    }

    static HarnessStatus inspect(AgentProvider agent, Path harnessesRoot, boolean probeVersion) {
        boolean windows = isWindows();
        AgentInstallSpec spec = agent.getInstall();
        String installCmd = spec == null ? null : spec.commandFor(windows);
        String updateCmd = spec == null ? null : spec.updateCommandFor(windows);
        String loginHint = spec == null ? null : spec.loginHint();
        Path managedDir = managedHarnessDir(harnessesRoot, agent);

        String configuredBinary = findConfiguredBinary(agent, windows);
        String managedBinary = findManagedBinary(agent, harnessesRoot, windows);
        String binary = configuredBinary != null
                ? configuredBinary
                : (managedBinary != null ? managedBinary : locateExternal(agent, windows));
        boolean managed = configuredBinary == null && (managedBinary != null
                || (binary != null && isManagedPath(Path.of(binary), managedDir))
                || Files.isRegularFile(managedDir.resolve(RECEIPT_FILE)));
        boolean installed = binary != null;
        if (!installed) {
            managed = false;
        }
        String desktopAppPath = null;
        String cmdLower = agent.getCommand() == null ? "" : agent.getCommand().trim().toLowerCase(Locale.ROOT);
        if ("agy".equals(cmdLower) || "codex".equals(cmdLower) || "claude".equals(cmdLower)) {
            Optional<Path> configuredOverride = ExternalVendorPathsStore.configuredBinaryPath(agent.getName());
            if (configuredOverride.isEmpty()) {
                configuredOverride = ExternalVendorPathsStore.configuredBinaryPath(agent.getCommand());
            }
            desktopAppPath = discoverDesktopInstall(
                    cmdLower, System.getenv(), System.getProperty("user.home"), windows, configuredOverride.orElse(null));
        }
        long sizeBytes = Files.isDirectory(managedDir, LinkOption.NOFOLLOW_LINKS)
                ? directorySize(managedDir) : 0L;
        String version = "";
        if (installed && probeVersion) {
            version = probeVersionRaw(binary);
        } else if (installed && managed) {
            version = readReceiptVersion(managedDir);
        } else if (!installed && desktopAppPath != null) {
            version = readDesktopAppVersion(Path.of(desktopAppPath));
        }
        String installLocation = installed
                ? (configuredBinary != null ? "custom" : (managed ? "kompile-managed" : "external"))
                : (desktopAppPath != null ? "desktop-app" : "not-installed");
        boolean canInstall = installCmd != null && !installCmd.isBlank();
        boolean canUpdate = installed && updateCmd != null && !updateCmd.isBlank();
        boolean canUninstall = Files.isDirectory(managedDir, LinkOption.NOFOLLOW_LINKS);

        return new HarnessStatus(
                agent.getName(),
                agent.getName(),
                displayName(agent),
                agent.getCommand(),
                agent.getDescription() != null ? agent.getDescription() : "",
                installed,
                managed,
                installLocation,
                binary,
                managedDir.toString(),
                sizeBytes,
                version,
                installCmd,
                updateCmd,
                loginHint,
                canInstall,
                canUpdate,
                canUninstall,
                desktopAppPath);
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
                + "') is not installed — downloading in harness (" + managedHarnessDir(agent) + ")...");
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
     * <p>Supports {@code /install}, {@code /install <agent> [--force|--update|--uninstall]},
     * {@code /install update <agent>}, and {@code /install uninstall <agent>}.</p>
     */
    public static String run(String args, Consumer<String> out,
                             BiFunction<List<String>, String, String> prompt) {
        List<String> tokens = new ArrayList<>(Arrays.asList(
                args == null || args.isBlank() ? new String[0] : args.trim().split("\\s+")));
        boolean force = tokens.remove("--force") | tokens.remove("--reinstall");
        boolean doUpdate = tokens.remove("--update") | tokens.remove("--upgrade");
        boolean doUninstall = tokens.remove("--uninstall") | tokens.remove("--remove");
        if (tokens.size() == 2) {
            String first = tokens.get(0).toLowerCase(Locale.ROOT);
            if ("update".equals(first) || "upgrade".equals(first)) {
                doUpdate = true;
                tokens.remove(0);
            } else if ("uninstall".equals(first) || "remove".equals(first)) {
                doUninstall = true;
                tokens.remove(0);
            }
        }
        if (tokens.size() > 1) {
            return usage();
        }
        List<AgentProvider> harnesses = installable();
        if (harnesses.isEmpty()) {
            return "No agent harness installers are registered for this platform.";
        }
        if (!tokens.isEmpty()) {
            Optional<AgentProvider> target = matching(harnesses, tokens.get(0));
            if (target.isEmpty()) {
                return unknown(tokens.get(0), harnesses);
            }
            if (doUninstall) {
                return uninstall(target.get());
            }
            if (doUpdate) {
                return update(target.get(), out);
            }
            return install(target.get(), force, out);
        }

        List<String> lines = statusLines(harnesses);
        if (prompt == null) {
            return String.join("\n", lines)
                    + "\n\nInstall one with: /install <agent> [--force|--update|--uninstall]";
        }
        List<String> menu = new ArrayList<>(lines);
        menu.add("");
        menu.add("Enter a number or name to install (add --force, --update, or --uninstall); blank cancels.");
        String answer = prompt.apply(menu, "install> ");
        if (answer == null || answer.isBlank()) {
            return "Install cancelled.";
        }
        List<String> chosen = new ArrayList<>(Arrays.asList(answer.trim().split("\\s+")));
        force |= chosen.remove("--force") | chosen.remove("--reinstall");
        doUpdate |= chosen.remove("--update") | chosen.remove("--upgrade");
        doUninstall |= chosen.remove("--uninstall") | chosen.remove("--remove");
        if (chosen.size() != 1) {
            return usage();
        }
        Optional<AgentProvider> target = choose(harnesses, chosen.get(0));
        if (target.isEmpty()) {
            return unknown(chosen.get(0), harnesses);
        }
        if (doUninstall) {
            return uninstall(target.get());
        }
        if (doUpdate) {
            return update(target.get(), out);
        }
        return install(target.get(), force, out);
    }

    /**
     * Run the agent's vendor installer, unless it is already installed and {@code force}
     * is off, then verify the binary and report where it is and how to sign in.
     */
    public static String install(AgentProvider agent, boolean force, Consumer<String> out) {
        return installDetailed(agent, force, out).message();
    }

    /** Structured install returning paths, version, managed flag, size, and cleaned output. */
    public static OperationResult installDetailed(AgentProvider agent, boolean force, Consumer<String> out) {
        return installDetailed(agent, force, out, managedHarnessesRoot(), KompileHome.userHomeDirectory());
    }

    static OperationResult installDetailed(AgentProvider agent, boolean force, Consumer<String> out,
                                           Path harnessesRoot, Path userHome) {
        Consumer<String> sink = out != null ? out : ignored -> { };
        List<String> captured = new ArrayList<>();
        Consumer<String> tee = line -> {
            captured.add(line);
            sink.accept(line);
        };

        String name = displayName(agent);
        boolean windows = isWindows();
        Path managedDir = managedHarnessDir(harnessesRoot, agent);
        String existing = locate(agent, harnessesRoot, windows);
        if (existing != null && !force) {
            String ver = probeVersionRaw(existing);
            boolean managed = isManagedPath(Path.of(existing), managedDir);
            long size = Files.isDirectory(managedDir, LinkOption.NOFOLLOW_LINKS) ? directorySize(managedDir) : 0L;
            String msg = name + " is already installed at " + existing + formatVersionSuffix(ver)
                    + ". Run /install " + agent.getCommand() + " --force to run its installer again.";
            return new OperationResult(true, "install", agent.getCommand(), name, true, true, false,
                    managed, existing, managedDir.toString(), ver, ver, size,
                    agent.getInstall() != null ? agent.getInstall().loginHint() : null, msg, captured);
        }

        AgentInstallSpec spec = agent.getInstall();
        String command = spec == null ? null : spec.commandFor(windows);
        if (command == null) {
            String msg = "Kompile has no installer for " + name + " on this platform; install the '"
                    + agent.getCommand() + "' CLI yourself and put it on PATH.";
            return new OperationResult(false, "install", agent.getCommand(), name, existing != null, false, false,
                    false, existing, managedDir.toString(), "", "", 0L, null, msg, captured);
        }

        String previousVersion = existing != null ? probeVersionRaw(existing) : "";
        ensureManagedDirectories(managedDir);
        Map<Path, FileTime> beforeVendorBinaries = snapshotUserHomeVendorBinaries(agent, userHome, windows);
        Map<String, String> env = managedInstallerEnvironment(
                managedDir, spec.environment(), System.getenv("PATH"), windows, null);

        tee.accept("Installing " + name + " into " + managedDir + " with its official installer: " + command);
        InstallerRun run = runInstaller(installerCommand(command, windows), env, tee,
                INSTALL_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        SubprocessAgentRunner.invalidateAgentBinaryCache();
        if (run.failure() != null) {
            cleanupEmptyManagedDir(managedDir);
            String msg = name + " was not installed: " + run.failure() + ". Retry, or run it yourself: " + command;
            return new OperationResult(false, "install", agent.getCommand(), name, existing != null, false, false,
                    false, existing, managedDir.toString(), previousVersion, previousVersion,
                    directorySize(managedDir), spec.loginHint(), msg, captured);
        }

        if (run.succeeded()) {
            relocateFreshUserHomeBinaryIfNeeded(agent, managedDir, beforeVendorBinaries, windows);
        }

        String installed = locate(agent, harnessesRoot, windows);
        if (!run.succeeded() || installed == null) {
            cleanupEmptyManagedDir(managedDir);
            String why = !run.succeeded()
                    ? "its installer exited with code " + run.exitCode()
                    : "its installer finished but no '" + agent.getCommand() + "' binary is on PATH or in "
                            + String.join(", ", spec.binDirsFor(windows));
            String msg = name + " was not installed: " + why + ". Run it yourself to see the full output: " + command;
            return new OperationResult(false, "install", agent.getCommand(), name, false, false, false,
                    false, null, managedDir.toString(), previousVersion, "", 0L, spec.loginHint(), msg, captured);
        }

        String ver = probeVersionRaw(installed);
        boolean managed = isManagedPath(Path.of(installed), managedDir);
        if (managed) {
            writeReceipt(managedDir, agent, installed, ver, command);
        } else {
            cleanupEmptyManagedDir(managedDir);
        }
        long size = Files.isDirectory(managedDir, LinkOption.NOFOLLOW_LINKS) ? directorySize(managedDir) : 0L;

        StringBuilder result = new StringBuilder("Installed ").append(name).append(" at ")
                .append(installed).append(formatVersionSuffix(ver)).append('.');
        Path directory = Path.of(installed).getParent();
        if (directory != null && !onPath(directory)) {
            result.append("\n").append(directory).append(" is not on this session's PATH; Kompile uses the binary")
                    .append(" directly, but add the directory to PATH (or open a new terminal if the installer")
                    .append(" updated your shell profile) so other tools find it too.");
        }
        if (spec.loginHint() != null && !spec.loginHint().isBlank()) {
            result.append("\nSign in before first use: ").append(spec.loginHint());
        }
        return new OperationResult(true, "install", agent.getCommand(), name, true, false, false,
                managed, installed, managedDir.toString(), previousVersion, ver, size,
                spec.loginHint(), result.toString(), captured);
    }

    /** Update an installed 3rd-party harness (or install it into {@code ~/.kompile/harnesses} if absent). */
    public static String update(AgentProvider agent, Consumer<String> out) {
        return updateDetailed(agent, out).message();
    }

    /** Structured update returning before/after versions, managed state, size, and cleaned output. */
    public static OperationResult updateDetailed(AgentProvider agent, Consumer<String> out) {
        return updateDetailed(agent, out, managedHarnessesRoot(), KompileHome.userHomeDirectory());
    }

    static OperationResult updateDetailed(AgentProvider agent, Consumer<String> out,
                                          Path harnessesRoot, Path userHome) {
        Consumer<String> sink = out != null ? out : ignored -> { };
        List<String> captured = new ArrayList<>();
        Consumer<String> tee = line -> {
            captured.add(line);
            sink.accept(line);
        };

        String name = displayName(agent);
        boolean windows = isWindows();
        Path managedDir = managedHarnessDir(harnessesRoot, agent);
        AgentInstallSpec spec = agent.getInstall();
        if (spec == null || spec.updateCommandFor(windows) == null) {
            String msg = "Kompile has no updater for " + name + " on this platform.";
            return new OperationResult(false, "update", agent.getCommand(), name, false, false, false,
                    false, null, managedDir.toString(), "", "", 0L, null, msg, captured);
        }

        String existing = locate(agent, harnessesRoot, windows);
        if (existing == null) {
            OperationResult installed = installDetailed(agent, true, out, harnessesRoot, userHome);
            return new OperationResult(installed.ok(), "update", installed.harness(), installed.displayName(),
                    installed.installed(), false, installed.ok(), installed.managedByKompile(),
                    installed.binaryPath(), installed.managedDir(), "", installed.version(),
                    installed.sizeBytes(), installed.loginHint(), installed.message(), installed.output());
        }

        String previousVersion = probeVersionRaw(existing);
        boolean wasManaged = isManagedPath(Path.of(existing), managedDir);
        if (wasManaged) {
            ensureManagedDirectories(managedDir);
        }
        String updateCmd = spec.updateCommandFor(windows);
        String installCmd = spec.commandFor(windows);
        Path existingParent = Path.of(existing).getParent();
        Map<Path, FileTime> beforeVendorBinaries = snapshotUserHomeVendorBinaries(agent, userHome, windows);
        Map<String, String> env = managedInstallerEnvironment(
                managedDir, spec.environment(), System.getenv("PATH"), windows, existingParent);

        tee.accept("Updating " + name + " with: " + updateCmd);
        InstallerRun run = runInstaller(installerCommand(updateCmd, windows), env, tee,
                INSTALL_TIMEOUT_MINUTES, TimeUnit.MINUTES);

        // If a dedicated self-update command failed, fall back to re-running the official installer.
        if (!run.succeeded() && installCmd != null && !installCmd.equals(updateCmd)) {
            tee.accept("Update command exited with code " + run.exitCode()
                    + "; retrying via official installer: " + installCmd);
            ensureManagedDirectories(managedDir);
            run = runInstaller(installerCommand(installCmd, windows), env, tee,
                    INSTALL_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        }

        SubprocessAgentRunner.invalidateAgentBinaryCache();
        if (!run.succeeded()) {
            String why = run.failure() != null ? run.failure() : "exit code " + run.exitCode();
            String msg = name + " could not be updated (" + why + ").";
            return new OperationResult(false, "update", agent.getCommand(), name, true, true, false,
                    wasManaged, existing, managedDir.toString(), previousVersion, previousVersion,
                    directorySize(managedDir), spec.loginHint(), msg, captured);
        }

        if (wasManaged || Files.isDirectory(managedDir, LinkOption.NOFOLLOW_LINKS)) {
            relocateFreshUserHomeBinaryIfNeeded(agent, managedDir, beforeVendorBinaries, windows);
        }

        String afterBinary = locate(agent, harnessesRoot, windows);
        if (afterBinary == null) {
            afterBinary = existing;
        }
        String afterVersion = probeVersionRaw(afterBinary);
        boolean managed = isManagedPath(Path.of(afterBinary), managedDir);
        if (managed) {
            writeReceipt(managedDir, agent, afterBinary, afterVersion, updateCmd);
        }
        long size = Files.isDirectory(managedDir, LinkOption.NOFOLLOW_LINKS) ? directorySize(managedDir) : 0L;

        StringBuilder msg = new StringBuilder("Updated ").append(name).append(" at ").append(afterBinary);
        if (!previousVersion.isBlank() && !afterVersion.isBlank() && !previousVersion.equals(afterVersion)) {
            msg.append(" (").append(previousVersion).append(" -> ").append(afterVersion).append(").");
        } else if (!afterVersion.isBlank()) {
            msg.append(" (").append(afterVersion).append(").");
        } else {
            msg.append('.');
        }
        return new OperationResult(true, "update", agent.getCommand(), name, true, true, true,
                managed, afterBinary, managedDir.toString(), previousVersion, afterVersion, size,
                spec.loginHint(), msg.toString(), captured);
    }

    /** Uninstall a Kompile-managed harness from {@code ~/.kompile/harnesses/<name>}. */
    public static String uninstall(AgentProvider agent) {
        return uninstallDetailed(agent).message();
    }

    /** Structured uninstall of a Kompile-managed harness. Never deletes external user binaries. */
    public static OperationResult uninstallDetailed(AgentProvider agent) {
        return uninstallDetailed(agent, managedHarnessesRoot(), KompileHome.userHomeDirectory());
    }

    static OperationResult uninstallDetailed(AgentProvider agent, Path harnessesRoot, Path userHome) {
        String name = displayName(agent);
        boolean windows = isWindows();
        Path normalizedRoot = harnessesRoot.toAbsolutePath().normalize();
        Path managedDir = managedHarnessDir(normalizedRoot, agent).toAbsolutePath().normalize();

        if (!Files.exists(managedDir, LinkOption.NOFOLLOW_LINKS)) {
            String external = locateExternal(agent, windows);
            String msg = external != null
                    ? name + " is installed externally at " + external
                            + " (outside " + normalizedRoot + ") and is not managed by Kompile."
                    : name + " is not installed under " + normalizedRoot + ".";
            return new OperationResult(false, "uninstall", agent.getCommand(), name, external != null,
                    false, false, false, external, managedDir.toString(), "", "", 0L,
                    agent.getInstall() != null ? agent.getInstall().loginHint() : null, msg, List.of());
        }
        if (!managedDir.startsWith(normalizedRoot) || managedDir.equals(normalizedRoot)) {
            return new OperationResult(false, "uninstall", agent.getCommand(), name, false,
                    false, false, false, null, managedDir.toString(), "", "", 0L, null,
                    "Refusing to remove invalid managed directory: " + managedDir, List.of());
        }

        long freedBytes = directorySize(managedDir);
        removeManagedVendorSymlinks(agent, managedDir, userHome, windows);
        try {
            deleteRecursively(managedDir);
        } catch (IOException e) {
            return new OperationResult(false, "uninstall", agent.getCommand(), name, true,
                    false, false, true, findManagedBinary(agent, normalizedRoot, windows), managedDir.toString(),
                    "", "", directorySize(managedDir), null,
                    "Failed to remove " + managedDir + ": " + e.getMessage(), List.of());
        }
        SubprocessAgentRunner.invalidateAgentBinaryCache();

        String remainingExternal = locateExternal(agent, windows);
        String msg = remainingExternal != null
                ? "Removed Kompile-managed " + name + " from " + managedDir
                        + " (an external installation remains at " + remainingExternal + ")."
                : "Removed Kompile-managed " + name + " from " + managedDir + ".";
        return new OperationResult(true, "uninstall", agent.getCommand(), name, remainingExternal != null,
                false, false, false, remainingExternal, managedDir.toString(), "", "", freedBytes,
                agent.getInstall() != null ? agent.getInstall().loginHint() : null, msg, List.of());
    }

    /**
     * Find a user-configured CLI binary for {@code agent} from
     * {@code ~/.kompile/config/vendor-paths.json}. Accepts either a direct executable file
     * or an install directory (searching the directory itself and its {@code bin/} child).
     */
    public static String findConfiguredBinary(AgentProvider agent) {
        if (agent == null || agent.getCommand() == null) {
            return null;
        }
        return findConfiguredBinary(agent, isWindows());
    }

    static String findConfiguredBinary(AgentProvider agent, boolean windows) {
        if (agent == null || agent.getCommand() == null) {
            return null;
        }
        Optional<Path> configured = ExternalVendorPathsStore.configuredBinaryPath(agent.getName());
        if (configured.isEmpty()) {
            configured = ExternalVendorPathsStore.configuredBinaryPath(agent.getCommand());
        }
        if (configured.isEmpty()) {
            return null;
        }
        Path p = configured.get();
        File asFile = p.toFile();
        if (asFile.isFile() && isRunnableBinary(asFile, asFile.getName(), windows)) {
            return asFile.getAbsolutePath();
        }
        if (Files.isDirectory(p)) {
            return findBinary(agent.getCommand(), expandConfiguredInstallRoot(p), windows);
        }
        return null;
    }

    /**
     * When the user points at an install root (e.g. {@code C:\Users\you\AppData\Local\Programs\Antigravity},
     * an IDE extension dir, or a macOS {@code .app} bundle), check common nested bin folders too.
     */
    static List<Path> expandConfiguredInstallRoot(Path root) {
        Set<Path> dirs = new LinkedHashSet<>();
        dirs.add(root);
        dirs.add(root.resolve("bin"));
        dirs.add(root.resolve("resources").resolve("app").resolve("bin"));
        dirs.add(root.resolve("Contents").resolve("Resources").resolve("app").resolve("bin"));
        dirs.add(root.resolve("Contents").resolve("Resources"));
        // IDE extension layout: <ext>/bin/<os-arch>/<binary> (e.g. openai.chatgpt-*/bin/windows-x86_64/codex.exe)
        Path bin = root.resolve("bin");
        if (Files.isDirectory(bin)) {
            try (Stream<Path> sub = Files.list(bin)) {
                sub.filter(Files::isDirectory).limit(16).forEach(dirs::add);
            } catch (IOException ignored) {
                // Best effort
            }
        }
        return new ArrayList<>(dirs);
    }

    /**
     * Find a Kompile-managed binary for {@code agent} under {@code ~/.kompile/harnesses/<name>}.
     * Returns {@code null} when no managed copy is installed.
     */
    public static String findManagedBinary(AgentProvider agent) {
        if (agent == null || agent.getCommand() == null) {
            return null;
        }
        return findManagedBinary(agent, managedHarnessesRoot(), isWindows());
    }

    static String findManagedBinary(AgentProvider agent, Path harnessesRoot, boolean windows) {
        if (agent == null || agent.getCommand() == null || harnessesRoot == null) {
            return null;
        }
        Path managedDir = managedHarnessDir(harnessesRoot, agent);
        List<Path> dirs = windows
                ? List.of(managedDir.resolve("bin"), managedDir)
                : List.of(managedDir.resolve("bin"));
        return findBinary(agent.getCommand(), dirs, windows);
    }

    /**
     * The agent's binary in Kompile's managed harness directory or the vendor installer's
     * directories, for when the directory is not (yet) on this process's PATH.
     */
    public static String findInInstallDirs(AgentProvider agent) {
        if (agent == null || agent.getCommand() == null) {
            return null;
        }
        boolean windows = isWindows();
        String managed = findManagedBinary(agent, managedHarnessesRoot(), windows);
        if (managed != null) {
            return managed;
        }
        return findInVendorInstallDirs(agent, windows);
    }

    private static String findInVendorInstallDirs(AgentProvider agent, boolean windows) {
        if (agent == null || agent.getCommand() == null) {
            return null;
        }
        Map<String, String> env = System.getenv();
        String home = System.getProperty("user.home");
        List<Path> dirs = new ArrayList<>();
        if (agent.getInstall() != null) {
            dirs.addAll(binDirs(agent.getInstall().binDirsFor(windows), env, home));
        }
        dirs.addAll(discoverDynamicInstallDirs(agent.getCommand(), env, home, windows));
        return findBinary(agent.getCommand(), dirs, windows);
    }

    /**
     * Probe real host package-manager and IDE-extension install directories that cannot be expressed
     * as fixed paths (e.g. NVM/FNM versioned node bins and VS Code / Cursor / Windsurf / Antigravity
     * extension-bundled Codex binaries).
     */
    static List<Path> discoverDynamicInstallDirs(String command, Map<String, String> env, String home, boolean windows) {
        Set<Path> out = new LinkedHashSet<>();
        if (home == null || home.isBlank()) {
            return List.of();
        }
        Path homePath = Path.of(home);
        String cmd = command == null ? "" : command.trim().toLowerCase(Locale.ROOT);

        // 1. Versioned Node managers (nvm / fnm) — common for codex, gemini, pi, opencode, claude.
        Path nvmVersions = homePath.resolve(".nvm").resolve("versions").resolve("node");
        addVersionedSubdirs(nvmVersions, "bin", out);
        String appData = env == null ? null : env.get("APPDATA");
        if (windows && appData != null && !appData.isBlank()) {
            addVersionedSubdirs(Path.of(appData, "nvm"), null, out);
        }
        String localAppData = env == null ? null : env.get("LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            addVersionedSubdirs(Path.of(localAppData, "fnm_multishells"), windows ? null : "bin", out);
        }
        addVersionedSubdirs(homePath.resolve(".fnm").resolve("node-versions"),
                windows ? "installation" : "installation/bin", out);

        // 2. IDE extension-bundled OpenAI Codex binary (VS Code / Cursor / Windsurf / Antigravity).
        if ("codex".equals(cmd)) {
            List<Path> extensionRoots = List.of(
                    homePath.resolve(".vscode").resolve("extensions"),
                    homePath.resolve(".vscode-insiders").resolve("extensions"),
                    homePath.resolve(".cursor").resolve("extensions"),
                    homePath.resolve(".windsurf").resolve("extensions"),
                    homePath.resolve(".antigravity").resolve("extensions"));
            for (Path extRoot : extensionRoots) {
                if (!Files.isDirectory(extRoot)) {
                    continue;
                }
                try (Stream<Path> exts = Files.list(extRoot)) {
                    exts.filter(Files::isDirectory)
                            .filter(d -> {
                                String n = d.getFileName().toString().toLowerCase(Locale.ROOT);
                                return n.startsWith("openai.chatgpt") || n.contains("codex");
                            })
                            .sorted(Comparator.reverseOrder())
                            .limit(4)
                            .forEach(ext -> {
                                Path bin = ext.resolve("bin");
                                if (Files.isDirectory(bin)) {
                                    out.add(bin);
                                    try (Stream<Path> archDirs = Files.list(bin)) {
                                        archDirs.filter(Files::isDirectory).limit(8).forEach(out::add);
                                    } catch (IOException ignored) {
                                        // Best effort
                                    }
                                }
                            });
                } catch (IOException ignored) {
                    // Best effort
                }
            }
        }

        // 3. Antigravity app / IDE install locations on Windows/macOS/Linux.
        if ("agy".equals(cmd)) {
            if (windows) {
                Path effectiveLocalAppData = resolveWindowsLocalAppData(env, homePath);
                if (effectiveLocalAppData != null) {
                    addAntigravityBinCandidates(effectiveLocalAppData.resolve("Programs").resolve("Antigravity"), out);
                    addAntigravityBinCandidates(effectiveLocalAppData.resolve("Programs").resolve("Google").resolve("Antigravity"), out);
                    addAntigravityBinCandidates(effectiveLocalAppData.resolve("Antigravity"), out);
                    addVersionedSubdirs(effectiveLocalAppData.resolve("Antigravity"), "resources/app/bin", out);
                    addVersionedSubdirs(effectiveLocalAppData.resolve("Antigravity"), "bin", out);
                    out.add(effectiveLocalAppData.resolve("Microsoft").resolve("WinGet").resolve("Links"));
                    addMatchingSubdirs(effectiveLocalAppData.resolve("Microsoft").resolve("WinGet").resolve("Packages"),
                            "antigravity", out, true);
                }
                for (String pfKey : List.of("ProgramFiles", "PROGRAMFILES", "ProgramW6432", "ProgramFiles(x86)")) {
                    String pf = envIgnoreCase(env, pfKey);
                    if (pf != null && !pf.isBlank()) {
                        addAntigravityBinCandidates(Path.of(pf, "Antigravity"), out);
                        addAntigravityBinCandidates(Path.of(pf, "Google", "Antigravity"), out);
                    }
                }
                addAntigravityBinCandidates(homePath.resolve("scoop").resolve("apps").resolve("antigravity").resolve("current"), out);
                out.add(homePath.resolve("scoop").resolve("shims"));
            } else {
                out.add(homePath.resolve("Applications").resolve("Antigravity.app")
                        .resolve("Contents").resolve("Resources").resolve("app").resolve("bin"));
                out.add(homePath.resolve("Applications").resolve("Google Antigravity.app")
                        .resolve("Contents").resolve("Resources").resolve("app").resolve("bin"));
                out.add(Path.of("/Applications/Antigravity.app/Contents/Resources/app/bin"));
                out.add(Path.of("/Applications/Google Antigravity.app/Contents/Resources/app/bin"));
                addAntigravityBinCandidates(Path.of("/usr/share/antigravity"), out);
                addAntigravityBinCandidates(Path.of("/opt/Antigravity"), out);
                addAntigravityBinCandidates(Path.of("/opt/antigravity"), out);
                addAntigravityBinCandidates(Path.of("/opt/google/antigravity"), out);
                addAntigravityBinCandidates(homePath.resolve(".local").resolve("share").resolve("antigravity"), out);
                addAntigravityBinCandidates(homePath.resolve("Antigravity"), out);
                addAntigravityBinCandidates(homePath.resolve("Applications").resolve("Antigravity"), out);
            }
            out.add(homePath.resolve(".antigravity").resolve("bin"));
            out.add(homePath.resolve(".gemini").resolve("antigravity-cli").resolve("bin"));
            out.add(homePath.resolve(".gemini").resolve("antigravity").resolve("bin"));
        }
        return new ArrayList<>(out);
    }

    private static void addAntigravityBinCandidates(Path appRoot, Set<Path> out) {
        if (appRoot == null) {
            return;
        }
        out.add(appRoot.resolve("resources").resolve("app").resolve("bin"));
        out.add(appRoot.resolve("bin"));
        out.add(appRoot);
    }

    /**
     * Discover an installed Desktop App / IDE binary or macOS {@code .app} bundle for supported
     * harnesses ({@code agy}, {@code codex}, {@code claude}) across Windows, macOS, and Linux.
     * Kept distinct from {@link #locate(AgentProvider)} so GUI desktop executables are never
     * accidentally invoked as headless CLIs.
     */
    static String discoverDesktopInstall(String command, Map<String, String> env, String home,
                                         boolean windows, Path configuredPath) {
        if (command == null || command.isBlank()) {
            return null;
        }
        String cmd = command.trim().toLowerCase(Locale.ROOT);
        if ("agy".equals(cmd)) {
            return discoverAntigravityDesktopInstall(env, home, windows, configuredPath);
        }
        if ("codex".equals(cmd)) {
            return discoverCodexDesktopInstall(env, home, windows, configuredPath);
        }
        if ("claude".equals(cmd)) {
            return discoverClaudeDesktopInstall(env, home, windows, configuredPath);
        }
        return null;
    }

    private static String discoverCodexDesktopInstall(Map<String, String> env, String home,
                                                      boolean windows, Path configuredPath) {
        List<Path> candidates = new ArrayList<>();
        if (configuredPath != null) {
            candidates.add(configuredPath);
        }
        Path homePath = (home == null || home.isBlank()) ? null : Path.of(home);
        if (windows) {
            String localAppData = env == null ? null : env.get("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                candidates.add(Path.of(localAppData, "Programs", "OpenAI", "Codex"));
                candidates.add(Path.of(localAppData, "Programs", "Codex"));
                addSquirrelAppDirs(Path.of(localAppData, "Codex"), candidates);
            }
            for (String pfKey : List.of("ProgramFiles", "PROGRAMFILES", "ProgramFiles(x86)")) {
                String pf = env == null ? null : env.get(pfKey);
                if (pf != null && !pf.isBlank()) {
                    candidates.add(Path.of(pf, "OpenAI", "Codex"));
                    candidates.add(Path.of(pf, "Codex"));
                }
            }
        } else {
            if (homePath != null) {
                candidates.add(homePath.resolve("Applications").resolve("Codex.app"));
                candidates.add(homePath.resolve("Codex"));
            }
            candidates.add(Path.of("/Applications/Codex.app"));
            candidates.add(Path.of("/opt/Codex"));
        }
        for (Path root : candidates) {
            String found = findNamedDesktopExecutableAt(root, "Codex", "codex", windows);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static String discoverClaudeDesktopInstall(Map<String, String> env, String home,
                                                       boolean windows, Path configuredPath) {
        List<Path> candidates = new ArrayList<>();
        if (configuredPath != null) {
            candidates.add(configuredPath);
        }
        Path homePath = (home == null || home.isBlank()) ? null : Path.of(home);
        if (windows) {
            String localAppData = env == null ? null : env.get("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                addSquirrelAppDirs(Path.of(localAppData, "AnthropicClaude"), candidates);
                candidates.add(Path.of(localAppData, "Programs", "Claude"));
                candidates.add(Path.of(localAppData, "Programs", "Anthropic", "Claude"));
            }
            for (String pfKey : List.of("ProgramFiles", "PROGRAMFILES", "ProgramFiles(x86)")) {
                String pf = env == null ? null : env.get(pfKey);
                if (pf != null && !pf.isBlank()) {
                    candidates.add(Path.of(pf, "Claude"));
                    candidates.add(Path.of(pf, "Anthropic", "Claude"));
                }
            }
        } else {
            if (homePath != null) {
                candidates.add(homePath.resolve("Applications").resolve("Claude.app"));
            }
            candidates.add(Path.of("/Applications/Claude.app"));
            candidates.add(Path.of("/opt/Claude"));
            candidates.add(Path.of("/usr/share/claude-desktop"));
        }
        for (Path root : candidates) {
            String found = findNamedDesktopExecutableAt(root, "Claude", "claude", windows);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static void addSquirrelAppDirs(Path squirrelRoot, List<Path> candidates) {
        if (squirrelRoot == null || !Files.isDirectory(squirrelRoot)) {
            return;
        }
        try (Stream<Path> entries = Files.list(squirrelRoot)) {
            entries.filter(Files::isDirectory)
                    .filter(d -> d.getFileName().toString().toLowerCase(Locale.ROOT).startsWith("app-"))
                    .sorted(Comparator.reverseOrder())
                    .limit(4)
                    .forEach(candidates::add);
        } catch (IOException ignored) {
            // Best effort
        }
        candidates.add(squirrelRoot);
    }

    private static String findNamedDesktopExecutableAt(Path candidate, String properName, String lowerName, boolean windows) {
        if (candidate == null || !Files.exists(candidate)) {
            return null;
        }
        if (Files.isRegularFile(candidate)) {
            String fileLower = candidate.getFileName().toString().toLowerCase(Locale.ROOT);
            if ((fileLower.equals(lowerName + ".exe") || fileLower.equals(lowerName) || fileLower.equals(lowerName + "-desktop"))
                    && isRunnableBinary(candidate.toFile(), candidate.getFileName().toString(), windows)) {
                return candidate.toAbsolutePath().normalize().toString();
            }
            return null;
        }
        if (!Files.isDirectory(candidate)) {
            return null;
        }
        String dirName = candidate.getFileName() == null ? "" : candidate.getFileName().toString().toLowerCase(Locale.ROOT);
        if (dirName.endsWith(".app")
                && (Files.isRegularFile(candidate.resolve("Contents").resolve("MacOS").resolve(properName))
                || Files.isDirectory(candidate.resolve("Contents").resolve("Resources")))) {
            return candidate.toAbsolutePath().normalize().toString();
        }
        List<Path> probes = windows
                ? List.of(
                        candidate.resolve(properName + ".exe"),
                        candidate.resolve(lowerName + ".exe"))
                : List.of(
                        candidate.resolve(properName),
                        candidate.resolve(lowerName + "-desktop"),
                        candidate.resolve("Contents").resolve("MacOS").resolve(properName));
        for (Path probe : probes) {
            File f = probe.toFile();
            if (f.isFile() && isRunnableBinary(f, f.getName(), windows)) {
                return f.getAbsolutePath();
            }
        }
        return null;
    }

    /**
     * Discover an installed Antigravity Desktop App / Antigravity IDE binary or macOS {@code .app}
     * bundle across Windows, macOS, and Linux. Kept distinct from {@link #locate(AgentProvider)} so
     * GUI desktop executables are never accidentally invoked as the headless {@code agy} CLI.
     */
    public static String discoverAntigravityDesktopInstall() {
        Optional<Path> configured = ExternalVendorPathsStore.configuredBinaryPath("agy");
        return discoverAntigravityDesktopInstall(
                System.getenv(), System.getProperty("user.home"), isWindows(), configured.orElse(null));
    }

    static String discoverAntigravityDesktopInstall(Map<String, String> env, String home,
                                                    boolean windows, Path configuredPath) {
        if (configuredPath != null) {
            String fromConfigured = findDesktopExecutableAt(configuredPath, windows);
            if (fromConfigured != null) {
                return fromConfigured;
            }
        }
        Path homePath = (home == null || home.isBlank()) ? null : Path.of(home);
        List<Path> candidateRoots = new ArrayList<>();
        if (windows) {
            Path effectiveLocalAppData = resolveWindowsLocalAppData(env, homePath);
            if (effectiveLocalAppData != null) {
                candidateRoots.add(effectiveLocalAppData.resolve("Programs").resolve("Antigravity"));
                candidateRoots.add(effectiveLocalAppData.resolve("Programs").resolve("Google").resolve("Antigravity"));
                Path squirrelRoot = effectiveLocalAppData.resolve("Antigravity");
                if (Files.isDirectory(squirrelRoot)) {
                    try (Stream<Path> entries = Files.list(squirrelRoot)) {
                        entries.filter(Files::isDirectory)
                                .filter(d -> d.getFileName().toString().toLowerCase(Locale.ROOT).startsWith("app-"))
                                .sorted(Comparator.reverseOrder())
                                .limit(4)
                                .forEach(candidateRoots::add);
                    } catch (IOException ignored) {
                        // Best effort
                    }
                    candidateRoots.add(squirrelRoot);
                }
                candidateRoots.add(effectiveLocalAppData.resolve("Microsoft").resolve("WinGet").resolve("Links"));
                Set<Path> wingetPackages = new LinkedHashSet<>();
                addMatchingSubdirs(effectiveLocalAppData.resolve("Microsoft").resolve("WinGet").resolve("Packages"),
                        "antigravity", wingetPackages, false);
                candidateRoots.addAll(wingetPackages);
            }
            for (String pfKey : List.of("ProgramFiles", "PROGRAMFILES", "ProgramW6432", "ProgramFiles(x86)")) {
                String pf = envIgnoreCase(env, pfKey);
                if (pf != null && !pf.isBlank()) {
                    candidateRoots.add(Path.of(pf, "Antigravity"));
                    candidateRoots.add(Path.of(pf, "Google", "Antigravity"));
                }
            }
            if (homePath != null) {
                candidateRoots.add(homePath.resolve("scoop").resolve("apps").resolve("antigravity").resolve("current"));
                candidateRoots.add(homePath.resolve("scoop").resolve("shims"));
            }
            // Also inspect Windows PATH entries (Antigravity's installer adds ...\Antigravity\bin with antigravity.cmd).
            String pathEnv = envIgnoreCase(env, "PATH");
            if (pathEnv != null && !pathEnv.isBlank()) {
                for (String rawEntry : pathEnv.split(";")) {
                    String trimmed = rawEntry.trim();
                    if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                        trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
                    }
                    if (trimmed.isEmpty()) continue;
                    try {
                        Path dir = Path.of(trimmed);
                        if (!Files.isDirectory(dir)) continue;
                        String lowerDir = dir.toString().toLowerCase(Locale.ROOT);
                        if (lowerDir.contains("antigravity")) {
                            Path parent = dir.getParent();
                            if (parent != null) {
                                candidateRoots.add(parent);
                            }
                            candidateRoots.add(dir);
                        } else if (Files.isRegularFile(dir.resolve("Antigravity.exe"))
                                || Files.isRegularFile(dir.resolve("antigravity.exe"))
                                || Files.isRegularFile(dir.resolve("antigravity.cmd"))) {
                            candidateRoots.add(dir);
                        }
                    } catch (RuntimeException ignored) {
                        // Malformed PATH entry
                    }
                }
            }
        } else {
            // macOS .app bundles (user and system Applications)
            if (homePath != null) {
                candidateRoots.add(homePath.resolve("Applications").resolve("Antigravity.app"));
                candidateRoots.add(homePath.resolve("Applications").resolve("Google Antigravity.app"));
            }
            candidateRoots.add(Path.of("/Applications/Antigravity.app"));
            candidateRoots.add(Path.of("/Applications/Google Antigravity.app"));
            // Linux system packages, tarballs, and user installs
            candidateRoots.add(Path.of("/usr/share/antigravity"));
            candidateRoots.add(Path.of("/opt/Antigravity"));
            candidateRoots.add(Path.of("/opt/antigravity"));
            candidateRoots.add(Path.of("/opt/google/antigravity"));
            if (homePath != null) {
                candidateRoots.add(homePath.resolve(".local").resolve("share").resolve("antigravity"));
                candidateRoots.add(homePath.resolve("Antigravity"));
                candidateRoots.add(homePath.resolve("Applications").resolve("Antigravity"));
                candidateRoots.add(homePath.resolve(".local").resolve("bin"));
                candidateRoots.add(homePath.resolve(".antigravity").resolve("bin"));
                candidateRoots.add(homePath.resolve(".local").resolve("share").resolve("flatpak").resolve("exports").resolve("bin"));
            }
            candidateRoots.add(Path.of("/usr/bin"));
            candidateRoots.add(Path.of("/usr/local/bin"));
            candidateRoots.add(Path.of("/var/lib/flatpak/exports/bin"));
            candidateRoots.add(Path.of("/snap/bin"));
        }

        for (Path root : candidateRoots) {
            String found = findDesktopExecutableAt(root, windows);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static String findDesktopExecutableAt(Path candidate, boolean windows) {
        if (candidate == null || !Files.exists(candidate)) {
            return null;
        }
        if (Files.isRegularFile(candidate)) {
            String lower = candidate.getFileName().toString().toLowerCase(Locale.ROOT);
            if (lower.startsWith("antigravity") && isRunnableBinary(candidate.toFile(), candidate.getFileName().toString(), windows)) {
                return candidate.toAbsolutePath().normalize().toString();
            }
            return null;
        }
        if (!Files.isDirectory(candidate)) {
            return null;
        }
        // macOS .app bundle
        String dirName = candidate.getFileName() == null ? "" : candidate.getFileName().toString().toLowerCase(Locale.ROOT);
        if (dirName.endsWith(".app") && (Files.isRegularFile(candidate.resolve("Contents").resolve("MacOS").resolve("Antigravity"))
                || Files.isDirectory(candidate.resolve("Contents").resolve("Resources")))) {
            return candidate.toAbsolutePath().normalize().toString();
        }
        List<Path> probes = windows
                ? List.of(
                        candidate.resolve("Antigravity.exe"),
                        candidate.resolve("antigravity.exe"),
                        candidate.resolve("bin").resolve("antigravity.cmd"),
                        candidate.resolve("bin").resolve("antigravity.exe"),
                        candidate.resolve("antigravity.cmd"),
                        candidate.resolve("resources").resolve("app").resolve("bin").resolve("antigravity.exe"),
                        candidate.resolve("resources").resolve("app").resolve("bin").resolve("antigravity.cmd"))
                : List.of(
                        candidate.resolve("Antigravity"),
                        candidate.resolve("antigravity"),
                        candidate.resolve("bin").resolve("antigravity"),
                        candidate.resolve("Contents").resolve("MacOS").resolve("Antigravity"),
                        candidate.resolve("Contents").resolve("Resources").resolve("app").resolve("bin").resolve("antigravity"),
                        candidate.resolve("resources").resolve("app").resolve("bin").resolve("antigravity"));
        for (Path probe : probes) {
            File f = probe.toFile();
            if (f.isFile() && isRunnableBinary(f, f.getName(), windows)) {
                return f.getAbsolutePath();
            }
        }
        return null;
    }

    /** Passively read Antigravity Desktop version from package.json without launching a GUI process. */
    static String readDesktopAppVersion(Path desktopPath) {
        if (desktopPath == null) {
            return "";
        }
        Path base = Files.isDirectory(desktopPath) ? desktopPath : desktopPath.getParent();
        if (base == null) {
            return "";
        }
        List<Path> manifests = List.of(
                base.resolve("resources").resolve("app").resolve("package.json"),
                base.resolve("Contents").resolve("Resources").resolve("app").resolve("package.json"),
                base.resolve("package.json"));
        for (Path manifest : manifests) {
            if (!Files.isRegularFile(manifest)) {
                continue;
            }
            try {
                JsonNode node = MAPPER.readTree(manifest.toFile());
                String ver = node.path("version").asText("").trim();
                if (!ver.isEmpty()) {
                    return "desktop " + ver;
                }
            } catch (Exception ignored) {
                // Best effort
            }
        }
        return "";
    }

    private static Path resolveWindowsLocalAppData(Map<String, String> env, Path homePath) {
        String localAppData = envIgnoreCase(env, "LOCALAPPDATA");
        if (localAppData != null && !localAppData.isBlank()) {
            try {
                return Path.of(localAppData);
            } catch (RuntimeException ignored) {
            }
        }
        return homePath == null ? null : homePath.resolve("AppData").resolve("Local");
    }

    private static String envIgnoreCase(Map<String, String> env, String key) {
        if (env == null || key == null) {
            return null;
        }
        String direct = env.get(key);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static void addMatchingSubdirs(Path parent, String nameSubstringLower, Set<Path> out, boolean includeBinSubdirs) {
        if (parent == null || !Files.isDirectory(parent)) {
            return;
        }
        try (Stream<Path> entries = Files.list(parent)) {
            entries.filter(Files::isDirectory)
                    .filter(d -> d.getFileName() != null
                            && d.getFileName().toString().toLowerCase(Locale.ROOT).contains(nameSubstringLower))
                    .sorted(Comparator.reverseOrder())
                    .limit(4)
                    .forEach(dir -> {
                        if (includeBinSubdirs) {
                            addAntigravityBinCandidates(dir, out);
                        } else {
                            out.add(dir);
                        }
                    });
        } catch (IOException ignored) {
            // Best effort
        }
    }

    private static void addVersionedSubdirs(Path parent, String childRelative, Set<Path> out) {
        if (parent == null || !Files.isDirectory(parent)) {
            return;
        }
        try (Stream<Path> entries = Files.list(parent)) {
            entries.filter(Files::isDirectory)
                    .sorted(Comparator.reverseOrder())
                    .limit(6)
                    .forEach(dir -> {
                        Path target = (childRelative == null || childRelative.isBlank())
                                ? dir : dir.resolve(childRelative);
                        if (Files.isDirectory(target)) {
                            out.add(target);
                        }
                    });
        } catch (IOException ignored) {
            // Best effort
        }
    }

    /** Whether {@code binaryPath} (or its resolved symlink target) resides inside {@code managedRoot}. */
    public static boolean isManagedPath(Path binaryPath, Path managedRoot) {
        if (binaryPath == null || managedRoot == null) {
            return false;
        }
        Path normBinary = binaryPath.toAbsolutePath().normalize();
        Path normRoot = managedRoot.toAbsolutePath().normalize();
        if (normBinary.startsWith(normRoot)) {
            return true;
        }
        try {
            if (Files.exists(normRoot)) {
                Path realRoot = normRoot.toRealPath();
                if (Files.exists(normBinary)) {
                    Path realBinary = normBinary.toRealPath();
                    return realBinary.startsWith(realRoot);
                }
            }
        } catch (IOException ignored) {
            // Fall through to false when symlink cannot be resolved.
        }
        return false;
    }

    /** Build the environment passed to vendor installers so Kompile-managed tools live under {@code harnessDir}. */
    static Map<String, String> managedInstallerEnvironment(Path harnessDir,
                                                           Map<String, String> specEnv,
                                                           String currentPath,
                                                           boolean windows,
                                                           Path extraPathDir) {
        Path normDir = harnessDir.toAbsolutePath().normalize();
        Path binDir = normDir.resolve("bin");
        Path dataDir = normDir.resolve("data");
        Path cacheDir = normDir.resolve("cache");

        Map<String, String> env = new LinkedHashMap<>();
        env.put("KOMPILE_HARNESS_DIR", normDir.toString());
        env.put("KOMPILE_HARNESS_BIN", binDir.toString());
        env.put("NPM_CONFIG_PREFIX", normDir.toString());
        env.put("XDG_BIN_HOME", binDir.toString());
        env.put("XDG_DATA_HOME", dataDir.toString());
        env.put("XDG_CACHE_HOME", cacheDir.toString());
        env.put("INSTALL_DIR", binDir.toString());
        env.put("BIN_DIR", binDir.toString());

        List<String> pathPrefix = new ArrayList<>();
        pathPrefix.add(binDir.toString());
        if (windows) {
            pathPrefix.add(normDir.toString());
        }
        if (extraPathDir != null) {
            String extra = extraPathDir.toAbsolutePath().normalize().toString();
            if (!pathPrefix.contains(extra)) {
                pathPrefix.add(extra);
            }
        }
        if (currentPath != null && !currentPath.isBlank()) {
            pathPrefix.add(currentPath);
        }
        env.put("PATH", String.join(File.pathSeparator, pathPrefix));

        if (specEnv != null) {
            for (Map.Entry<String, String> entry : specEnv.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                env.put(entry.getKey(), expandManagedVars(entry.getValue(), env));
            }
        }
        return env;
    }

    private static String expandManagedVars(String value, Map<String, String> managedEnv) {
        Matcher matcher = ENV_VAR.matcher(value);
        StringBuilder resolved = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            String replacement = managedEnv.get(key);
            if (replacement == null) {
                replacement = System.getenv(key);
            }
            if (replacement == null) {
                matcher.appendReplacement(resolved, Matcher.quoteReplacement(matcher.group(0)));
            } else {
                matcher.appendReplacement(resolved, Matcher.quoteReplacement(replacement));
            }
        }
        matcher.appendTail(resolved);
        return resolved.toString();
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
        List<String> names = binaryFileNames(command, windows);
        for (Path directory : directories) {
            for (String name : names) {
                File candidate = directory.resolve(name).toFile();
                if (isRunnableBinary(candidate, name, windows)) {
                    return candidate.getAbsolutePath();
                }
            }
        }
        return null;
    }

    private static boolean isRunnableBinary(File candidate, String name, boolean windows) {
        if (candidate == null || !candidate.isFile()) {
            return false;
        }
        if (candidate.canExecute()) {
            return true;
        }
        if (!windows || name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return (lower.endsWith(".exe") || lower.endsWith(".cmd") || lower.endsWith(".bat") || lower.endsWith(".ps1"))
                && candidate.canRead();
    }

    private static List<String> binaryFileNames(String command, boolean windows) {
        return windows
                ? List.of(command + ".exe", command + ".cmd", command + ".bat", command + ".ps1", command)
                : List.of(command);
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
        Path root = managedHarnessesRoot();
        boolean windows = isWindows();
        List<String> lines = new ArrayList<>();
        lines.add("Agent harnesses (Kompile-managed root: " + root + "):");
        for (int i = 0; i < harnesses.size(); i++) {
            AgentProvider agent = harnesses.get(i);
            String location = locate(agent, root, windows);
            String state;
            if (location == null) {
                state = "not installed";
            } else {
                boolean managed = isManagedPath(Path.of(location), managedHarnessDir(root, agent));
                state = (managed ? "installed [kompile]: " : "installed [system]: ") + location;
            }
            lines.add(String.format(Locale.ROOT, "  %d. %-12s %-10s %s", i + 1, displayName(agent),
                    agent.getCommand(), state));
        }
        return lines;
    }

    /** Recursive disk size of a directory (regular files only, never following symlinks). */
    public static long directorySize(Path dir) {
        if (dir == null || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return 0L;
        }
        long[] total = {0L};
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        total[0] += attrs.size();
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Best effort
        }
        return total[0];
    }

    private static Map<Path, FileTime> snapshotUserHomeVendorBinaries(AgentProvider agent, Path userHome, boolean windows) {
        Map<Path, FileTime> snapshot = new LinkedHashMap<>();
        if (agent == null || agent.getInstall() == null || userHome == null) {
            return snapshot;
        }
        Path normUserHome = userHome.toAbsolutePath().normalize();
        List<Path> vendorDirs = binDirs(agent.getInstall().binDirsFor(windows), System.getenv(), normUserHome.toString());
        for (Path dir : vendorDirs) {
            Path normDir = dir.toAbsolutePath().normalize();
            if (!normDir.startsWith(normUserHome)) {
                continue;
            }
            for (String fileName : binaryFileNames(agent.getCommand(), windows)) {
                Path candidate = normDir.resolve(fileName);
                try {
                    if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                        snapshot.put(candidate, Files.getLastModifiedTime(candidate, LinkOption.NOFOLLOW_LINKS));
                    } else {
                        snapshot.put(candidate, null);
                    }
                } catch (IOException ignored) {
                    snapshot.put(candidate, null);
                }
            }
        }
        return snapshot;
    }

    /**
     * When a vendor shell script ignores {@code XDG_BIN_HOME}/{@code INSTALL_DIR} and writes
     * directly into {@code ~/.local/bin/<cmd>}, relocate a newly written standalone binary into
     * {@code ~/.kompile/harnesses/<name>/bin/<cmd>} (leaving a POSIX symlink at the vendor path
     * so shell PATH keeps working) or mirror a symlink that already targets {@code managedDir}.
     */
    private static void relocateFreshUserHomeBinaryIfNeeded(AgentProvider agent, Path managedDir,
                                                            Map<Path, FileTime> beforeSnapshot, boolean windows) {
        if (findBinary(agent.getCommand(),
                windows ? List.of(managedDir.resolve("bin"), managedDir) : List.of(managedDir.resolve("bin")),
                windows) != null) {
            return;
        }
        Path managedBinDir = managedDir.resolve("bin");
        for (Map.Entry<Path, FileTime> entry : beforeSnapshot.entrySet()) {
            Path vendorPath = entry.getKey();
            if (!Files.exists(vendorPath, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            FileTime before = entry.getValue();
            FileTime after;
            try {
                after = Files.getLastModifiedTime(vendorPath, LinkOption.NOFOLLOW_LINKS);
            } catch (IOException e) {
                continue;
            }
            boolean changed = before == null || !before.equals(after);
            if (!changed) {
                continue;
            }
            try {
                Files.createDirectories(managedBinDir);
                Path managedTarget = managedBinDir.resolve(vendorPath.getFileName());
                if (Files.isSymbolicLink(vendorPath)) {
                    Path linkTarget = Files.readSymbolicLink(vendorPath);
                    Path resolved = vendorPath.getParent().resolve(linkTarget).normalize();
                    if (isManagedPath(resolved, managedDir)) {
                        Files.deleteIfExists(managedTarget);
                        Files.createSymbolicLink(managedTarget, resolved);
                        return;
                    }
                } else if (Files.isRegularFile(vendorPath, LinkOption.NOFOLLOW_LINKS) && !windows) {
                    Files.move(vendorPath, managedTarget, StandardCopyOption.REPLACE_EXISTING);
                    managedTarget.toFile().setExecutable(true, false);
                    try {
                        Files.createSymbolicLink(vendorPath, managedTarget);
                    } catch (IOException ignored) {
                        // Convenience symlink in ~/.local/bin is best-effort; managed binary is authoritative.
                    }
                    return;
                }
            } catch (IOException ignored) {
                // Leave the vendor binary in place if relocation is not permitted.
            }
        }
    }

    private static void removeManagedVendorSymlinks(AgentProvider agent, Path managedDir, Path userHome, boolean windows) {
        if (agent == null || agent.getInstall() == null || userHome == null || windows) {
            return;
        }
        Path normUserHome = userHome.toAbsolutePath().normalize();
        List<Path> vendorDirs = binDirs(agent.getInstall().binDirsFor(false), System.getenv(), normUserHome.toString());
        for (Path dir : vendorDirs) {
            Path normDir = dir.toAbsolutePath().normalize();
            if (!normDir.startsWith(normUserHome)) {
                continue;
            }
            Path candidate = normDir.resolve(agent.getCommand());
            try {
                if (Files.isSymbolicLink(candidate)) {
                    Path target = Files.readSymbolicLink(candidate);
                    Path resolved = candidate.getParent().resolve(target).toAbsolutePath().normalize();
                    if (isManagedPath(resolved, managedDir)) {
                        Files.deleteIfExists(candidate);
                    }
                }
            } catch (IOException ignored) {
                // Best effort cleanup of convenience symlinks
            }
        }
    }

    private static void ensureManagedDirectories(Path managedDir) {
        try {
            Files.createDirectories(managedDir.resolve("bin"));
            Files.createDirectories(managedDir.resolve("data"));
            Files.createDirectories(managedDir.resolve("cache"));
        } catch (IOException ignored) {
            // Installer will report any permission error cleanly
        }
    }

    private static void cleanupEmptyManagedDir(Path managedDir) {
        if (managedDir == null || !Files.isDirectory(managedDir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.exists(managedDir.resolve(RECEIPT_FILE), LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (directorySize(managedDir) == 0L) {
            try {
                deleteRecursively(managedDir);
            } catch (IOException ignored) {
                // Best effort
            }
        }
    }

    private static void writeReceipt(Path managedDir, AgentProvider agent, String binaryPath,
                                     String version, String command) {
        try {
            Files.createDirectories(managedDir);
            Path receipt = managedDir.resolve(RECEIPT_FILE);
            String now = Instant.now().toString();
            String installedAt = now;
            if (Files.isRegularFile(receipt)) {
                try {
                    ObjectNode existing = (ObjectNode) MAPPER.readTree(receipt.toFile());
                    String prev = existing.path("installedAt").asText("");
                    if (!prev.isBlank()) {
                        installedAt = prev;
                    }
                } catch (Exception ignored) {
                    // Rewrite receipt cleanly
                }
            }
            ObjectNode node = MAPPER.createObjectNode();
            node.put("name", agent.getName());
            node.put("displayName", displayName(agent));
            node.put("command", agent.getCommand());
            node.put("managed", true);
            node.put("binaryPath", binaryPath);
            if (version != null && !version.isBlank()) {
                node.put("version", version);
            }
            node.put("installedAt", installedAt);
            node.put("updatedAt", now);
            if (command != null && !command.isBlank()) {
                node.put("installCommand", command);
            }
            Files.writeString(receipt, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node),
                    StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // Receipt is metadata only; never fail a successful install on receipt write
        }
    }

    private static String readReceiptVersion(Path managedDir) {
        Path receipt = managedDir.resolve(RECEIPT_FILE);
        if (!Files.isRegularFile(receipt)) {
            return "";
        }
        try {
            return MAPPER.readTree(receipt.toFile()).path("version").asText("").trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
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
        return locate(agent, managedHarnessesRoot(), isWindows());
    }

    private static String locate(AgentProvider agent, Path harnessesRoot, boolean windows) {
        // Explicit user-configured path in vendor-paths.json takes highest precedence.
        String configured = findConfiguredBinary(agent, windows);
        if (configured != null) {
            return configured;
        }
        // Managed copy under ~/.kompile/harnesses/<name>/bin takes precedence over system PATH.
        String managed = findManagedBinary(agent, harnessesRoot, windows);
        if (managed != null) {
            return managed;
        }
        return locateExternal(agent, windows);
    }

    private static String locateExternal(AgentProvider agent, boolean windows) {
        // Vendor install dirs first: right after an install the PATH resolution cache can still
        // hold the pre-install miss for its TTL.
        String installed = findInVendorInstallDirs(agent, windows);
        if (installed != null) {
            return installed;
        }
        return SubprocessAgentRunner.resolveAgentBinary(agent.getCommand());
    }

    static String probeVersionRaw(String binary) {
        if (binary == null || binary.isBlank()) {
            return "";
        }
        long mtime = binaryLastModifiedMillis(binary);
        if (mtime > 0L) {
            CachedVersion cached = VERSION_CACHE.get(binary);
            if (cached != null && cached.mtimeMillis() == mtime) {
                return cached.version();
            }
        }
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
            String resolved = process.exitValue() == 0 && !first.isBlank() ? first.strip() : "";
            if (mtime > 0L) {
                VERSION_CACHE.put(binary, new CachedVersion(mtime, resolved));
            }
            return resolved;
        } catch (IOException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    private static long binaryLastModifiedMillis(String binary) {
        try {
            Path p = Path.of(binary);
            return Files.isRegularFile(p) ? Files.getLastModifiedTime(p).toMillis() : -1L;
        } catch (Exception ignored) {
            return -1L;
        }
    }

    private static String formatVersionSuffix(String ver) {
        return ver == null || ver.isBlank() ? "" : " (" + ver + ")";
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
                + "] [--force|--update|--uninstall]";
    }

    private static String displayName(AgentProvider agent) {
        return agent.getDisplayName() == null || agent.getDisplayName().isBlank()
                ? agent.getCommand() : agent.getDisplayName();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
