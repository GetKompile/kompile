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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main;

import ai.kompile.utils.NativeLibraryResolver;
import ai.kompile.cli.common.util.JavaRuntimeLocator;
import ai.kompile.cli.main.a2a.A2ACommand;
import ai.kompile.cli.main.auth.AuthCommand;
import ai.kompile.cli.main.app.AppCommand;
import ai.kompile.cli.main.chat.ChatCommand;
import ai.kompile.cli.main.chat.CrawlCommand;
import ai.kompile.cli.main.chat.EnforcerCommand;
import ai.kompile.cli.main.chat.LiteChatCommand;
import ai.kompile.cli.main.chat.PassthroughCommand;
import ai.kompile.cli.main.chat.ProcessesCommand;
import ai.kompile.cli.main.chat.ResumeAllCommand;
import ai.kompile.cli.main.chat.ResumeCommand;
import ai.kompile.cli.main.chat.SessionCommand;
import ai.kompile.cli.main.chat.SessionRestartLauncher;
import ai.kompile.cli.main.chat.exec.ExecCommand;
import ai.kompile.cli.main.chat.harness.HarnessCommand;
import ai.kompile.cli.main.chat.harness.eval.EvalCommand;
import ai.kompile.cli.main.chat.skill.SkillsCommand;
import ai.kompile.cli.main.codeindex.CodeIndexCommand;
import ai.kompile.cli.main.coordination.EditCoordinatorCommand;
import ai.kompile.cli.main.mcp.McpCommand;
import ai.kompile.cli.main.mcp.McpStdioCommand;
import ai.kompile.cli.main.extensions.CliExtensionDiscovery;
import ai.kompile.cli.main.extensions.ExtensionCommand;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.build.BuildMain;
import ai.kompile.cli.main.build.DeployCommand;
import ai.kompile.cli.main.build.InitProjectCommand;
import ai.kompile.cli.main.build.KompileApplicationBuilder;
import ai.kompile.cli.main.config.ConfigMain;
import ai.kompile.cli.main.configure.ConfigureCommand;
import ai.kompile.cli.main.graph.GraphCommand;
import ai.kompile.cli.main.install.InstallMain;
import ai.kompile.cli.main.install.ListComponentsCommand;
import ai.kompile.cli.main.install.registry.ComponentRegistry;
import ai.kompile.cli.main.kclaw.KclawCommand;
import ai.kompile.cli.main.knowledge.KnowledgeCommand;
import ai.kompile.cli.main.manage.ManageComponents;
import ai.kompile.cli.main.models.AudioCommand;
import ai.kompile.cli.main.models.LocalModelsCommand;
import ai.kompile.cli.main.onboarding.ExplainCommand;
import ai.kompile.cli.main.onboarding.OnboardCommand;
import ai.kompile.cli.main.sources.SourcesCommand;
import ai.kompile.cli.main.github.GitHubCommand;
import ai.kompile.cli.main.pipeline.PipelineMain;
import ai.kompile.cli.main.project.ProjectCommand;
import ai.kompile.cli.main.run.RunCommand;
import ai.kompile.cli.main.sdk.SdkMain;
import ai.kompile.cli.main.serve.DaemonCommand;
import ai.kompile.cli.main.serve.ServeCommand;
import ai.kompile.cli.main.status.StatusCommand;
import ai.kompile.cli.main.sync.MigrateCommand;
import ai.kompile.cli.main.sync.SyncCommand;
import ai.kompile.cli.main.telemetry.TelemetryCommand;
import ai.kompile.cli.main.usage.UsageCommand;
import ai.kompile.cli.main.uninstall.UnInstallMain;
import ai.kompile.cli.main.cloud.CloudCommand;
import ai.kompile.cli.main.web.WebCommand;
import ai.kompile.cli.common.logs.RetentionSweeper;
import ai.kompile.cli.plugin.api.CliCommandRegistrar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.ServiceLoader;
import java.util.concurrent.Callable;

@CommandLine.Command(name = "kompile",
        subcommands = {
                Info.class,
                UpdateCommand.class,
                Bootstrap.class,
                Init.class,
                ExplainCommand.class,
                OnboardCommand.class,
                SourcesCommand.class,
                GitHubCommand.class,
                ConfigureCommand.class,
                ConfigMain.class,
                AuthCommand.class,
                BuildMain.class,
                KompileApplicationBuilder.BuildKompileAppCommand.class,
                InitProjectCommand.class,
                DeployCommand.class,
                ProjectCommand.class,
                InstallMain.class,
                UnInstallMain.class,
                ListComponentsCommand.class,
                ManageComponents.class,
                LocalModelsCommand.class,
                AudioCommand.class,
                SdkMain.class,
                PipelineMain.class,
                // Chat and agent commands
                ChatCommand.class,
                CrawlCommand.class,
                ExecCommand.class,
                LiteChatCommand.class,
                SessionCommand.class,
                ProcessesCommand.class,
                PassthroughCommand.class,
                ResumeCommand.class,
                ResumeAllCommand.class,
                EnforcerCommand.class,
                HarnessCommand.class,
                ComputerCommand.class,
                PhoneCommand.class,
                EvalCommand.class,
                SkillsCommand.class,
                // App interaction commands
                AppCommand.class,
                A2ACommand.class,
                GraphCommand.class,
                KnowledgeCommand.class,
                KclawCommand.class,
                // Infrastructure commands
                McpCommand.class,
                McpStdioCommand.class,
                ExtensionCommand.class,
                ServeCommand.class,
                DaemonCommand.class,
                CodeIndexCommand.class,
                EditCoordinatorCommand.class,
                WebCommand.class,
                RunCommand.class,
                CloudCommand.class,
                StatusCommand.class,
                SyncCommand.class,
                MigrateCommand.class,
                ai.kompile.cli.main.sync.PeerCommand.class,
                BlobStoreCommand.class,
                TelemetryCommand.class,
                UsageCommand.class,
                DoctorCommand.class
        },
        mixinStandardHelpOptions = true,
        versionProvider = VersionProvider.class,
        usageHelpAutoWidth = true,
        description = "Kompile CLI: Streamline AI/ML Application Development and Deployment")
public class MainCommand implements Callable<Integer> {
    private static final Logger log = LoggerFactory.getLogger(MainCommand.class);

    @CommandLine.Option(names = {"-p", "--prompt"}, paramLabel = "PROMPT",
            description = "Run Kompile's agent non-interactively (shorthand for 'kompile exec'; pass '-' to read stdin).")
    String prompt;

    @CommandLine.Option(names = {"--session-id"},
            description = "Session ID for -p/--prompt runs (generated if omitted).")
    String sessionId;

    @CommandLine.Option(names = {"-c", "--continue"}, defaultValue = "false",
            description = "Continue the most recent session (with -p/--prompt).")
    boolean continueLast;

    @CommandLine.Option(names = {"-r", "--resume"}, paramLabel = "SESSION_ID",
            description = "Resume a specific session ID (with -p/--prompt).")
    String resumeSessionId;

    @CommandLine.Option(names = {"--agent"}, defaultValue = "coder",
            description = "Local agent profile for -p/--prompt runs (default: coder).")
    String agentName;

    @CommandLine.Option(names = {"--model"},
            description = "Override the configured model for -p/--prompt runs.")
    String model;

    @CommandLine.Option(names = {"-q", "--quiet"}, defaultValue = "false",
            description = "Print only the final response text (with -p/--prompt).")
    boolean quiet;

    @CommandLine.Option(names = {"--json"}, defaultValue = "false",
            description = "Emit a JSONL event stream to stdout (with -p/--prompt).")
    boolean json;

    @CommandLine.Option(names = {"--output-last-message"}, paramLabel = "FILE",
            description = "Also write the final response text to FILE (with -p/--prompt).")
    String outputLastMessage;

    @CommandLine.Option(names = {"-C", "--cwd"}, paramLabel = "DIR",
            description = "Working directory for -p/--prompt runs.")
    String cwd;

    @CommandLine.Option(names = {"--timeout"}, defaultValue = "0", paramLabel = "SECONDS",
            description = "Max seconds to run -p/--prompt before cancelling (0 = no limit).")
    long timeoutSeconds;


    public MainCommand() {
    }


    @Override
    public Integer call() throws Exception {
        if (prompt != null) {
            return ExecCommand.run(
                    java.util.List.of(prompt),
                    sessionId,
                    continueLast,
                    resumeSessionId,
                    agentName,
                    model,
                    quiet,
                    json,
                    outputLastMessage,
                    cwd,
                    timeoutSeconds);
        }
        File kompileDir = Info.homeDirectory();
        if(!kompileDir.exists()) {
            System.err.println("Kompile directory not initialized. Please run 'kompile configure init' first.");
            return 1;
        }
        System.err.println("No command specified. Showing help:\n");
        new CommandLine(new MainCommand()).usage(System.err);
        return 0;
    }



    public static void main(String...args) {
        // Resolve OS mount symlinks in user.home (e.g. Bazzite /home -> /var/home) before
        // any subsystem reads System.getProperty("user.home") or initializes log paths.
        ai.kompile.cli.common.KompileHome.normalizeUserHomeProperty();
        // Native-provider PreToolUse hooks need only the deterministic policy, not CLI/JNI startup.
        if (args.length == 1 && ai.kompile.cli.main.chat.enforcer.ShellMandateHook.ARGUMENT.equals(args[0])) {
            System.exit(ai.kompile.cli.main.chat.enforcer.ShellMandateHook.run(System.in, System.err));
            return;
        }
        // Claude Code Stop hook: hold the turn open until the agent has called memory.
        if (args.length == 1 && ai.kompile.cli.main.chat.enforcer.MemoryResponseHook.ARGUMENT.equals(args[0])) {
            System.exit(ai.kompile.cli.main.chat.enforcer.MemoryResponseHook.run(System.in, System.err));
            return;
        }
        // Must run before any org.jline.utils.AttributedString use anywhere in the
        // process (JLine reads this property once, in a static initializer) —
        // see configureJLineRendering() for why.
        configureJLineRendering();

        String[] effectiveArgs;
        try {
            // Same-terminal replacements start after command cleanup. Peer
            // replacements still wait for the old owner to finish shutdown.
            effectiveArgs = SessionRestartLauncher.prepareStartupArguments(args);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Session restart interrupted while waiting for the previous process to exit.");
            System.exit(1);
            return;
        } catch (IllegalArgumentException | IllegalStateException e) {
            System.err.println("Session restart failed: " + e.getMessage());
            System.exit(1);
            return;
        }

        configureStartupLogging();

        // The native CLI owns folder-local model subprocesses. Route the embedding child before
        // normal CLI bootstrap so re-executing this binary cannot accidentally enter picocli or
        // contact a model-staging service.
        if (isEmbeddingSubprocessRequest(effectiveArgs)) {
            dispatchEmbeddingSubprocess(Arrays.copyOfRange(effectiveArgs, 1, effectiveArgs.length));
            return;
        }

        // Native payloads are deliberately excluded from every Graal image and from the
        // slim JVM cli-harness. In native images, side-loaded libraries live in lib/ and
        // load quickly up front. On the JVM, eagerly extracting multi-GB native payloads
        // from fat JARs under .extract.lock stalls interactive chat, mcp-stdio, and doctor
        // for minutes after every redeploy even though those commands rarely (or never)
        // touch in-process ND4J; they bootstrap lazily on first local-runtime use instead.
        boolean nativeImage = ai.kompile.utils.NativeImageInfo.isRunningInNativeImage();
        if (shouldBootstrapNativeLibraries(effectiveArgs, nativeImage)
                && (nativeImage || InstalledCliExtensions.isLocalRuntimePresent())) {
            NativeLibraryResolver.bootstrapCoreOrThrow();
        }

        // Automatic log retention and session-tmp sweeps are best-effort and rate-limited
        // by 12h stamp files, but when a stamp expires walking a large ~/.kompile/conversations
        // tree synchronously stalls chat startup for tens of seconds. Run them off the main
        // thread, and skip them entirely on protocol/metadata invocations (mcp-stdio, --version).
        if (shouldRunStartupMaintenance(effectiveArgs)) {
            startStartupMaintenanceAsync();
        }

        // Non-blocking, cached startup update check for interactive CLI commands.
        // Skips non-TTY, JSON/protocol modes, and commands that handle notices in their own TUI.
        UpdateCheckNotifier.runForCliCommand(effectiveArgs, System.console() != null);

        CommandLine commandLine = new CommandLine(new MainCommand());

        // Discover and register plugin commands via ServiceLoader
        ServiceLoader<CliCommandRegistrar> registrars = ServiceLoader.load(CliCommandRegistrar.class);
        for (CliCommandRegistrar registrar : registrars) {
            try {
                registrar.registerCommands(commandLine);
            } catch (Exception e) {
                log.warn("Failed to register plugin commands from {}: {}", registrar.getClass().getName(), e.getMessage());
            }
        }

        // Process packages contribute metadata/proxies only; they never load Java code
        // into a native host. Keep management usable to remove a broken selected package.
        CliExtensionDiscovery.registerCommands(commandLine,
                isExtensionManagementRequest(effectiveArgs) ? CliExtensionDiscovery.discover()
                        : InstalledCliExtensions.discover());

        int exitCode;
        try {
            exitCode = commandLine.execute(effectiveArgs);
        } catch (NoClassDefFoundError e) {
            // Shade plugin classloader can lose picocli inner classes during shutdown
            exitCode = 0;
        }
        // Release the parsed command graph before any fallback restart supervisor blocks.
        commandLine = null;
        // A requested reset starts a fresh process on the inherited terminal only
        // after execute() has returned through normal chat/session cleanup.
        exitCode = SessionRestartLauncher.finishRestart(exitCode);
        // Always terminate the JVM explicitly — do NOT fall through to a bare return
        // on exit code 0. Long-running commands (mcp-stdio, chat) start non-daemon
        // background threads (file watcher, ambient gardener, semantic memory, async
        // tool executor). When such a command finishes cleanly and main() merely
        // returns, those threads keep the process — and its ~200 MB heap — alive
        // forever. A day of agent sessions then leaves dozens of orphaned JVMs that
        // drive the box into swap, so even a trivial local tool call (e.g. grep)
        // stalls long enough for the MCP client to time out and "disconnect".
        // System.exit() still runs the registered shutdown hooks (which persist
        // session/coordination state) before reaping the process.
        System.exit(exitCode);
    }

    static boolean isExtensionManagementRequest(String[] args) {
        return args != null && args.length > 0 && "extension".equals(args[0]);
    }

    static boolean isMetadataOnlyRequest(String[] args) {
        if (args == null || args.length == 0) return false;
        String first = args[0];
        if ("--version".equals(first) || "-V".equals(first)
                || "--help".equals(first) || "-h".equals(first)
                || "help".equals(first)) {
            return true;
        }
        // Subcommand help/version (e.g. "kompile gc --help"); stop at "--" and don't swallow
        // trailing flags meant for wrapped binaries under passthrough/exec.
        if ("passthrough".equals(first) || "exec".equals(first)) {
            return args.length >= 2 && isHelpOrVersionFlag(args[1]);
        }
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            if ("--".equals(arg)) break;
            if (isHelpOrVersionFlag(arg)) return true;
        }
        return false;
    }

    private static boolean isHelpOrVersionFlag(String arg) {
        return "--help".equals(arg) || "-h".equals(arg)
                || "--version".equals(arg) || "-V".equals(arg);
    }

    static boolean shouldBootstrapNativeLibraries(String[] args) {
        return shouldBootstrapNativeLibraries(args, ai.kompile.utils.NativeImageInfo.isRunningInNativeImage());
    }

    static boolean shouldBootstrapNativeLibraries(String[] args, boolean nativeImage) {
        if (isMetadataOnlyRequest(args)) return false;
        if (args != null && args.length > 0) {
            String first = args[0];
            if ("gc".equals(first)) return false;
            if (!nativeImage && ("chat".equals(first)
                    || "mcp-stdio".equals(first)
                    || "doctor".equals(first)
                    || "passthrough".equals(first)
                    || "resume".equals(first)
                    || "resume-all".equals(first))) {
                return false;
            }
        }
        return true;
    }

    static boolean shouldRunStartupMaintenance(String[] args) {
        if (isMetadataOnlyRequest(args)) return false;
        if (args != null && args.length > 0) {
            String first = args[0];
            if ("mcp-stdio".equals(first) || "serve".equals(first)
                    || "daemon".equals(first) || "gc".equals(first)) {
                return false;
            }
        }
        return true;
    }

    private static void startStartupMaintenanceAsync() {
        Thread sweepThread = new Thread(() -> {
            RetentionSweeper.runAtStartup();
            ai.kompile.cli.common.gc.SessionTmpGcTarget.sweepAtStartup();
        }, "kompile-startup-maintenance");
        sweepThread.setDaemon(true);
        sweepThread.setPriority(Thread.MIN_PRIORITY);
        sweepThread.start();
    }

    static boolean isEmbeddingSubprocessRequest(String[] args) {
        return args != null && args.length > 0 && "--subprocess=embedding".equals(args[0]);
    }

    private static void dispatchEmbeddingSubprocess(String[] subArgs) {
        try {
            Class<?> mainClass = Class.forName(
                    "ai.kompile.embedding.anserini.subprocess.EmbeddingSubprocessMain");
            mainClass.getMethod("main", String[].class).invoke(null, (Object) subArgs);
        } catch (ClassNotFoundException e) {
            System.err.println("Local embedding subprocess requires kompile-local-runtime. "
                    + "Install it with: kompile install local-runtime");
            System.exit(1);
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            cause.printStackTrace(System.err);
            System.exit(1);
        }
    }

    /**
     * JLine's {@code AttributedString.toAnsi(Terminal)} substitutes real Unicode
     * box-drawing characters (e.g. {@code ─}, {@code │}, {@code ╭}) with legacy VT100
     * "alternate character set" mnemonic bytes (e.g. {@code q}, {@code x}) wrapped in
     * smacs/rmacs — or, for a "screen"-family TERM, Shift-Out/Shift-In — framing,
     * whenever a live terminal is attached. Under tmux that framing does not always
     * survive redraws intact, so the mnemonic bytes render as literal letters instead
     * of line-drawing glyphs (seen in the /stats panel, /judge status, and the judge
     * chat activity-view header). Every terminal this CLI targets renders UTF-8
     * box-drawing directly, so the legacy substitution buys nothing and only risks
     * this corruption. Disable it via JLine's own opt-out property.
     */
    private static void configureJLineRendering() {
        System.setProperty("org.jline.utils.disableAlternateCharset", "true");
    }

    /**
     * Keep routine dependency/bootstrap chatter out of the CLI's user-facing startup
     * while leaving warnings and errors visible. Set the opt-in property when diagnosing
     * native loading or other startup behavior.
     */
    private static void configureStartupLogging() {
        if (Boolean.getBoolean("kompile.cli.verbose-startup")) {
            return;
        }
        java.util.logging.Logger rootLogger = java.util.logging.Logger.getLogger("");
        rootLogger.setLevel(java.util.logging.Level.WARNING);
        for (java.util.logging.Handler handler : rootLogger.getHandlers()) {
            handler.setLevel(java.util.logging.Level.WARNING);
        }
    }

    /**
     * Built-in command registrar loaded through the same ServiceLoader SPI used by
     * external CLI plugins.
     */
    public static class BuiltInCommandRegistrar implements CliCommandRegistrar {
        @Override
        public void registerCommands(CommandLine mainAppCommandLine) {
            mainAppCommandLine.addSubcommand("model", new DelegatingCommand("kompile-model",
                    "Model lifecycle management (list, download, convert, export, import)."));
            mainAppCommandLine.addSubcommand("agent", new DelegatingCommand("kompile-agent",
                    "Agent and workflow management (workflow, task, channel, session, chat)."));
            mainAppCommandLine.addSubcommand("component", new DelegatingCommand("kompile-component",
                    "Component inventory, status, and configuration queries."));
            mainAppCommandLine.addSubcommand("lite", new DelegatingCommand("kompile-lite",
                    "Kompile Lite self-contained chat + RAG + Graph RAG application."));
        }
    }

    /**
     * A command that delegates to an external CLI binary found on PATH.
     * For example, "kompile app start" finds and execs "kompile-app start".
     */
    @CommandLine.Command(mixinStandardHelpOptions = true)
    static class DelegatingCommand implements Callable<Integer> {
        private final String binaryName;

        @CommandLine.Unmatched
        private String[] remainingArgs;

        DelegatingCommand(String binaryName, String description) {
            this.binaryName = binaryName;
        }

        @Override
        public Integer call() throws Exception {
            // Distribution-local binaries win. ComponentRegistry resolves custom
            // install roots and the running native image's sibling bin/ directory,
            // while user state remains under ~/.kompile.
            ComponentRegistry registry = new ComponentRegistry();
            File distributionBinary = registry.getDistributionBinaryPath(binaryName);
            if (distributionBinary != null) {
                return execBinary(distributionBinary);
            }

            // JVM-only distributions keep the same component names in lib/. Prefer
            // those jars before falling back to a separately installed executable.
            File distributionJar = registry.getDistributionJarPath(binaryName);
            if (distributionJar != null) {
                return execJar(distributionJar);
            }

            // Search for the binary on PATH
            String path = System.getenv("PATH");
            if (path != null) {
                for (String dir : path.split(File.pathSeparator)) {
                    File candidate = new File(dir, binaryName);
                    if (candidate.canExecute()) {
                        return execBinary(candidate);
                    }
                    // On Windows, try with .exe
                    File candidateExe = new File(dir, binaryName + ".exe");
                    if (candidateExe.canExecute()) {
                        return execBinary(candidateExe);
                    }
                }
            }

            // Also check ~/.kompile/bin/
            File kompileBin = new File(Info.homeDirectory(), "bin/" + binaryName);
            if (kompileBin.canExecute()) {
                return execBinary(kompileBin);
            }

            System.err.println("'" + binaryName + "' not found on PATH or in ~/.kompile/bin/.");
            System.err.println("Install it with: kompile install " + binaryName.replace("kompile-", ""));
            return 1;
        }

        private int execJar(File jar) throws IOException, InterruptedException {
            String[] childArgs = remainingArgs != null && remainingArgs.length > 0
                    ? remainingArgs
                    : new String[]{"--help"};
            File distributionHome = ComponentRegistry.inferDistributionHome(jar.toPath());
            int commandPrefixLength = distributionHome == null ? 3 : 4;
            String[] cmd = new String[childArgs.length + commandPrefixLength];
            int index = 0;
            cmd[index++] = JavaRuntimeLocator.javaExecutable();
            if (distributionHome != null) {
                cmd[index++] = "-Dkompile.dist.home=" + distributionHome.getAbsolutePath();
            }
            cmd[index++] = "-jar";
            cmd[index++] = jar.getAbsolutePath();
            System.arraycopy(childArgs, 0, cmd, index, childArgs.length);

            ProcessBuilder pb = new ProcessBuilder(cmd).inheritIO();
            if (distributionHome != null) {
                pb.environment().put("KOMPILE_INSTALL_DIR", distributionHome.getAbsolutePath());
            }

            Process process = pb.start();
            try {
                return process.waitFor();
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                return 1;
            }
        }

        private int execBinary(File binary) throws IOException, InterruptedException {
            String[] cmd;
            if (remainingArgs != null && remainingArgs.length > 0) {
                cmd = new String[remainingArgs.length + 1];
                cmd[0] = binary.getAbsolutePath();
                System.arraycopy(remainingArgs, 0, cmd, 1, remainingArgs.length);
            } else {
                cmd = new String[]{binary.getAbsolutePath(), "--help"};
            }

            ProcessBuilder pb = new ProcessBuilder(cmd)
                    .inheritIO();

            // A delegated native CLI is a fresh process and cannot inherit Java
            // system properties or this process's resolved ComponentRegistry. When
            // the binary belongs to a distribution, carry that concrete root across
            // the process boundary so the companion cannot silently fall back to
            // stale artifacts under ~/.kompile.
            File distributionHome = ComponentRegistry.inferDistributionHome(binary.toPath());
            if (distributionHome != null) {
                pb.environment().put("KOMPILE_INSTALL_DIR", distributionHome.getAbsolutePath());
            }

            Process process = pb.start();
            try {
                return process.waitFor();
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                return 1;
            }
        }
    }
}
