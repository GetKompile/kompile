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

package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.AgyNativeLogin;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.CredentialMenu;
import ai.kompile.cli.main.auth.NativeCliAuth;
import ai.kompile.cli.main.auth.oauth.ClaudeCodeOAuthFlow;
import ai.kompile.cli.main.auth.oauth.OAuthCredentialManager;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.auth.oauth.OAuthUrlDisplay;
import ai.kompile.cli.main.auth.oauth.TerminalHandoff;
import ai.kompile.cli.main.chat.ResumeAllCommand;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.cli.main.chat.agent.AgentLaunchDefaults;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.tools.ResumeTool;
import ai.kompile.cli.main.chat.workflow.WorkflowModelDefaults;
import ai.kompile.cli.main.chat.workflow.WorkflowTeam;
import ai.kompile.cli.main.chat.workflow.WorkflowTeamSnapshot;
import ai.kompile.cli.main.chat.workflow.WorkflowTeamStore;
import ai.kompile.cli.main.chat.workflow.WorkflowWizard;
import ai.kompile.core.agent.AgentProvider;
import ai.kompile.core.agent.CliAgentRegistry;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;

/**
 * Interactive setup wizard for kompile chat.
 * Presents session mode selection (Standard / Passthrough / Resume / Resume All) FIRST,
 * then only asks for provider/credential details if Standard mode is chosen.
 * Passthrough mode delegates to CLI agents (claude, codex, gemini, etc.)
 * which handle their own authentication — no API key collection needed.
 * Uses numbered input for selection - bulletproof across all terminal types.
 */
public class SetupWizard {

    private static final int RESUME_ALL_ACTIVE_WINDOW_MINUTES = 30;

    /**
     * Activity-window choices offered when the user picks "Resume All" in the
     * wizard. Labels are user-facing; values are minutes passed to
     * {@code resume-all --active-within}. Ordered shortest to longest.
     */
    static final List<String> RESUME_ALL_INTERVAL_LABELS = List.of(
            "30 minutes", "1 hour", "2 hours", "4 hours", "8 hours", "24 hours");
    static final List<Integer> RESUME_ALL_INTERVAL_MINUTES = List.of(30, 60, 120, 240, 480, 1440);

    private static final String RESET = "\033[0m";
    private static final String BOLD = "\033[1m";
    private static final String DIM = "\033[2m";
    private static final String CYAN = "\033[36m";
    private static final String GREEN = "\033[32m";
    private static final String YELLOW = "\033[33m";

    enum StandardRuntime {
        KOMPILE_LOCAL,
        BROWSER_WEBGPU,
        KOMPILE_PEER,
        EXTERNAL_LOCAL,
        DIRECT,
        KOMPILE
    }

    public enum AuthMethod {
        NONE,
        OAUTH,
        API_KEY,
        /** Same credential as API_KEY; selects the provider's metered endpoint. */
        API_KEY_CREDITS,
        /** Authentication is owned by the provider CLI (OAuth/API selection stays native). */
        NATIVE,
        /**
         * The vendor's stored OAuth login, run by Kompile's own loop instead of the vendor CLI
         * that OAUTH passes through to: Gemini's Code Assist route beside agy.
         */
        OAUTH_KOMPILE;

        /**
         * Billing mode is persisted in baseUrl; both key choices use API-key auth. Both OAuth
         * choices persist as oauth: the provider id says which loop runs.
         */
        public String configValue() {
            return this == API_KEY_CREDITS ? "api-key"
                    : this == OAUTH_KOMPILE ? "oauth"
                    : name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
        }
    }

    record ProviderSelection(String vendor, String provider, AuthMethod authMethod) {}

    /** Authentication route selected for a vendor, including a transient API-key input. */
    public record AuthenticationSelection(String provider, AuthMethod authMethod, String apiKey, String credentialName) {
        public AuthenticationSelection(String provider, AuthMethod authMethod, String apiKey) {
            this(provider, authMethod, apiKey, null);
        }
    }

    /**
     * Whether this vendor/method pair is Anthropic's Claude Code route. The chat
     * passes through to Claude Code, which runs on the long-lived setup token the
     * chat selected (a named claude-code credential, set as CLAUDE_CODE_OAUTH_TOKEN
     * on its claude process) or else on its own login.
     */
    public static boolean isClaudeCodeRoute(String vendor, AuthMethod method) {
        return method != null && method != AuthMethod.OAUTH_KOMPILE
                && ChatConfig.isClaudeCliNative(vendor, method.configValue());
    }

    /**
     * Whether this vendor/method pair is Gemini's Antigravity CLI route. The chat
     * passes through to the {@code agy} CLI, on the Gemini credential the chat
     * selected (a stored Gemini API key, {@link ChatConfig#resolveAgyLogin()})
     * or else on agy's own sign-in, exactly as the Claude Code route does.
     */
    public static boolean isAgyCliRoute(String vendor, AuthMethod method) {
        // Kompile's loop persists as oauth too, but it is not the agy route.
        return method != null && method != AuthMethod.OAUTH_KOMPILE
                && ChatConfig.isAgyCliNative(vendor, method.configValue());
    }

    /**
     * A route that passes the chat through to a vendor CLI which runs either on a credential
     * Kompile stores or on the CLI's own login: Claude Code and agy. Its credential page lists
     * the stored credentials and offers the CLI's own login.
     */
    public static boolean isCliLoginRoute(String vendor, AuthMethod method) {
        return isClaudeCodeRoute(vendor, method) || isAgyCliRoute(vendor, method);
    }

    /** Whether this is Gemini's Kompile-loop method: Google Code Assist on a stored Gemini login. */
    public static boolean isCodeAssistRoute(String vendor, AuthMethod method) {
        return method == AuthMethod.OAUTH_KOMPILE && ChatConfig.isAgyCliNativeProvider(vendor);
    }

    /** Select or create a named account without changing the vendor's global selection. */
    public static AuthenticationSelection authenticateSession(LineReader reader, String vendor, AuthMethod method) {
        return authenticateSession(reader, vendor, method, null);
    }

    public static AuthenticationSelection authenticateSession(LineReader reader, String vendor, AuthMethod method,
            BiConsumer<String, List<String>> pageRenderer) {
        return authenticateSession(reader, vendor, method, pageRenderer, null);
    }

    /**
     * {@code preferredCredential} is the credential the session already uses for this
     * route. It is the menu default, so pressing Enter keeps the current choice.
     */
    public static AuthenticationSelection authenticateSession(LineReader reader, String vendor, AuthMethod method,
            BiConsumer<String, List<String>> pageRenderer, String preferredCredential) {
        return interaction(reader, () -> authenticateSessionStep(reader, vendor, method, pageRenderer, preferredCredential));
    }

    private static AuthenticationSelection authenticateSessionStep(LineReader reader, String vendor, AuthMethod method,
            BiConsumer<String, List<String>> pageRenderer, String preferredCredential) {
        final String provider;
        try {
            provider = resolveProviderForAuth(vendor, method);
        } catch (IllegalArgumentException e) {
            System.err.println("  Authentication route unavailable: " + e.getMessage());
            return null;
        }
        if (method == AuthMethod.NONE) return new AuthenticationSelection(provider, method, null);
        if (method == AuthMethod.NATIVE && !isCliLoginRoute(vendor, method)) {
            // Native CLI credentials are owned by the provider CLI and are
            // machine-global; they cannot be pinned per session.
            int choice = CredentialMenu.select(reader, vendorLabel(vendor) + " login:",
                    List.of("Use the existing CLI login", "Sign in again through the CLI"), 0, pageRenderer);
            if (choice < 0) return null;
            return choice == 0 ? new AuthenticationSelection(provider, method, null)
                    : authenticate(reader, vendor, method, pageRenderer);
        }
        return selectNamedCredential(reader, vendor, method, pageRenderer, preferredCredential, false);
    }

    /** Select an existing credential only; never starts login or changes the saved default. */
    public static AuthenticationSelection selectSavedAuthentication(LineReader reader, String vendor, AuthMethod method,
            BiConsumer<String, List<String>> pageRenderer, String preferredCredential) {
        return interaction(reader, () -> {
            final String provider;
            try {
                provider = resolveProviderForAuth(vendor, method);
            } catch (IllegalArgumentException e) {
                System.err.println("  Authentication route unavailable: " + e.getMessage());
                return null;
            }
            if (method == AuthMethod.NONE
                    || method == AuthMethod.NATIVE && !isCliLoginRoute(vendor, method)) {
                return new AuthenticationSelection(provider, method, null);
            }
            return selectNamedCredential(reader, vendor, method, pageRenderer, preferredCredential, false, true);
        });
    }

    /**
     * The named-credential page: the route's stored credentials, then signing in
     * to add one. A session pins the chosen credential by name; {@code global}
     * makes it the provider's active credential instead. The Claude Code route
     * keeps the vendor as its chat provider and lists the {@code claude-code}
     * setup tokens, which its claude process gets as CLAUDE_CODE_OAUTH_TOKEN; it
     * also offers Claude Code's own login, which neither checks nor drives it.
     */
    private static AuthenticationSelection selectNamedCredential(LineReader reader, String vendor, AuthMethod method,
            BiConsumer<String, List<String>> pageRenderer, String preferredCredential, boolean global) {
        return selectNamedCredential(reader, vendor, method, pageRenderer, preferredCredential, global, false);
    }

    private static AuthenticationSelection selectNamedCredential(LineReader reader, String vendor, AuthMethod method,
            BiConsumer<String, List<String>> pageRenderer, String preferredCredential, boolean global, boolean savedOnly) {
        String provider = resolveProviderForAuth(vendor, method);
        boolean claudeCode = isClaudeCodeRoute(vendor, method);
        boolean agy = isAgyCliRoute(vendor, method);
        boolean cliLogin = claudeCode || agy;
        String storeProvider = claudeCode ? ClaudeCodeOAuthFlow.PROVIDER_ID : ChatConfig.credentialStoreFor(provider);
        AuthMethod credentialMethod = cliLogin || method == AuthMethod.OAUTH_KOMPILE ? AuthMethod.OAUTH : method;
        try {
            CredentialStore store = CredentialStore.create();
            List<CredentialStore.CredentialInfo> credentials = CredentialMenu.unexpired(store.list(storeProvider)).stream()
                    .filter(info -> agy
                            // agy takes only a stored Gemini API key (as GEMINI_API_KEY): a Google
                            // account signs in through agy's own login, never one Kompile holds.
                            ? compatibleCredentials(List.of(info), AuthMethod.API_KEY).size() == 1
                            : compatibleCredentials(List.of(info), credentialMethod).size() == 1
                            || credentialMethod == AuthMethod.OAUTH
                            && isLegacyOpenAiCodexCredential(store, storeProvider, info))
                    .toList();
            List<String> labels = new ArrayList<>(credentials.stream()
                    .map(CredentialStore.CredentialInfo::displayLabel).toList());
            if (!savedOnly) labels.add(agy ? "Add a Gemini API key" : "Sign in / add another credential");
            int ownLogin = -1;
            if (cliLogin) {
                ownLogin = labels.size();
                labels.add(claudeCode ? "Use Claude Code's own login (`claude auth login`)"
                        : "Sign in with Google (agy's own login, `kompile auth login agy`)");
            }
            int defaultIndex = CredentialMenu.defaultIndex(store, storeProvider, credentials);
            for (int i = 0; i < credentials.size(); i++) {
                if (credentials.get(i).credentialName().equalsIgnoreCase(preferredCredential)) defaultIndex = i;
            }
            // Enter keeps the CLI's own login rather than starting a sign-in.
            if (cliLogin && (credentials.isEmpty() || method == AuthMethod.NATIVE)) defaultIndex = ownLogin;
            if (agy) {
                // A remembered Google login now means agy's own sign-in, so Enter keeps it.
                String remembered = store.defaultCredentialName(storeProvider);
                boolean keyChosen = credentials.stream().anyMatch(info -> info.active()
                        || info.credentialName().equals(remembered)
                        || info.credentialName().equalsIgnoreCase(preferredCredential));
                if (!keyChosen) defaultIndex = ownLogin;
            }
            if (labels.isEmpty()) {
                if (pageRenderer != null) pageRenderer.accept("Saved authentication", List.of(
                        "No saved credential for " + vendorLabel(vendor) + " · " + authMethodLabel(vendor, method) + ".",
                        "Use /auth to add one, then retry. No settings have changed."));
                return null;
            }
            int choice = !savedOnly && credentials.isEmpty() && credentialMethod != AuthMethod.OAUTH ? 0
                    : CredentialMenu.select(reader, global ? "Default authentication:"
                    : "Authentication for this session:", labels, defaultIndex, pageRenderer);
            if (choice < 0) return null;
            if (choice == ownLogin) {
                // agy's own login: offer to sign in / switch the Google account, with agy's
                // link surfaced here, before returning to the native route. Claude Code keeps
                // its existing behaviour (it drives its own sign-in).
                if (agy) {
                    manageAgyOwnLogin(reader, pageRenderer);
                }
                return new AuthenticationSelection(provider, AuthMethod.NATIVE, null);
            }
            String name;
            if (choice < credentials.size()) {
                name = credentials.get(choice).credentialName();
                if (global && !store.switchCredential(storeProvider, name)) {
                    throw new IOException("Could not switch to credential '" + name + "'");
                }
            } else if (credentialMethod == AuthMethod.OAUTH && !agy) {
                String loginMethod = oauthLoginMethod(reader, storeProvider, pageRenderer);
                if (loginMethod == null) return null;
                ManagedCredential credential = OAuthCredentialManager.create().login(storeProvider,
                        global ? null : "session-" + java.util.UUID.randomUUID(), global,
                        new OAuthProviderFlow.LoginOptions(loginMethod, false, null, null),
                        new WizardOAuthInteraction(reader));
                name = store.credentialName(storeProvider, credential);
            } else {
                name = "session-" + java.util.UUID.randomUUID();
                String key = promptApiKey(reader, provider);
                if (key == null || key.isBlank()) return null;
                store.putApiKey(agy ? storeProvider : provider, name, key, global);
            }
            if (name == null) throw new IOException("Cannot identify selected credential");
            if (!savedOnly) store.recordUsed(storeProvider, name);
            return new AuthenticationSelection(provider, credentialMethod, null, global ? null : name);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException e) {
            System.err.println("Could not select " + (global ? "" : "session ") + "authentication: " + e.getMessage());
            return null;
        }
    }

    /**
     * When the user takes agy's own login, offer to keep the active Google account, or to sign
     * in / switch — which runs agy's own login ({@code agy acp --login}) and surfaces the Google
     * link here (clickable, copied to the clipboard). agy owns the token; nothing is stored in
     * Kompile. Completing the browser sign-in switches agy's active account.
     */
    private static void manageAgyOwnLogin(LineReader reader,
            BiConsumer<String, List<String>> pageRenderer) {
        AgyNativeLogin.Accounts accounts = NativeCliAuth.agyAccounts();
        List<String> others = accounts.all().stream()
                .filter(account -> !account.equalsIgnoreCase(accounts.active()))
                .toList();
        List<String> options = new ArrayList<>();
        int keepIndex = -1;
        if (accounts.active() != null) {
            keepIndex = 0;
            options.add("Keep the active account (" + accounts.active() + ")");
        }
        options.add(accounts.isEmpty()
                ? "Sign in to agy (shows the Google link)"
                : "Sign in / switch agy account (shows the Google link)");
        int signInIndex = options.size() - 1;
        if (!others.isEmpty()) {
            System.out.println("  Also signed in to agy: " + String.join(", ", others));
        }
        int choice = CredentialMenu.select(reader, "agy account:", options,
                keepIndex >= 0 ? keepIndex : 0, pageRenderer);
        if (choice < 0 || choice == keepIndex) {
            return;
        }
        if (choice == signInIndex) {
            AgyNativeLogin.Result result = NativeCliAuth.loginAgyOwn("agy", new WizardOAuthInteraction(reader));
            System.out.println("  " + result.message());
        }
    }

    /**
     * How to sign in when adding an OAuth credential, asked only when the
     * provider's flow offers more than one way, with its default preselected.
     * Blank means the flow's default; null means the user cancelled.
     */
    private static String oauthLoginMethod(LineReader reader, String provider,
            BiConsumer<String, List<String>> pageRenderer) {
        OAuthProviderFlow flow = new OAuthProviderRegistry().find(provider).orElse(null);
        List<OAuthProviderFlow.LoginMethod> methods = flow == null ? List.of() : flow.loginMethods();
        if (methods.size() < 2) return "";
        int defaultIndex = 0;
        for (int i = 0; i < methods.size(); i++) {
            if (methods.get(i).id().equals(flow.defaultLoginMethod())) defaultIndex = i;
        }
        int choice = CredentialMenu.select(reader, "Sign-in method:",
                methods.stream().map(OAuthProviderFlow.LoginMethod::label).toList(), defaultIndex, pageRenderer);
        return choice < 0 ? null : methods.get(choice).id();
    }

    /** Exact provider wire value plus the label shown in the setup wizard. */
    public record ThinkingOption(String value, String label) {}

    record ModelSelection(String model, ModelDiscovery.Result discovery) {}

    private static final List<String> STANDARD_RUNTIME_OPTIONS = List.of(
            "Kompile local model — start the packaged first-party serving subprocess (no full Kompile instance)",
            "Browser WebGPU — run a local model directly in your web browser (no backend serving process)",
            "Kompile peer model — run local models, remote subscription providers, or subagents hosted on a paired TLS peer",
            "External local endpoint — OpenAI-compatible (no Kompile instance)",
            "Direct model provider — cloud API (no Kompile instance)",
            "Kompile instance — connect to one or start the installed kompile-chat service"
    );

    private static final List<String> CHAT_MODE_OPTIONS = List.of(
            "Standard Chat — REPL with RAG, memory, and tools",
            "Passthrough — delegate to Claude Code, Codex, Gemini, etc.",
            "Workflow — multi-model team (designer → workers → reviewer)",
            "Resume Previous Conversation",
            "Resume All — launch recently active sessions in new terminals"
    );

    private static final List<String> CHAT_MODE_VALUES = List.of(
            "standard", "passthrough", "workflow", "resume", "resume-all");

    /** Workflow lead menu; values are {@link #WORKFLOW_LEAD_VALUES} in the same order. */
    private static final List<String> WORKFLOW_LEAD_OPTIONS = List.of(
            "A model in Kompile chat (standard)",
            "A CLI agent — Claude Code, Codex, Gemini… (Kompile managed)");

    private static final List<String> WORKFLOW_LEAD_VALUES = List.of("standard", "passthrough");

    /** Passthrough style menu: index 0 is Kompile managed, index 1 is direct. */
    private static final List<String> PASSTHROUGH_STYLE_OPTIONS = List.of(
            "Kompile managed — kompile REPL with tools, memory, skills (recommended)",
            "Direct — agent owns the terminal (raw native experience, no kompile features)");


    /**
     * Run the interactive setup wizard.
     * Returns a chat configuration, a completed resume-action sentinel, or null on cancellation.
     */
    public static ChatConfig run() {
        return run(ChatConfig.Scope.GLOBAL, ChatConfig.defaultProjectRoot());
    }

    public static ChatConfig runGlobal() {
        return run(ChatConfig.Scope.GLOBAL, null);
    }

    public static ChatConfig run(ChatConfig.Scope scope) {
        return run(scope, ChatConfig.defaultProjectRoot());
    }

    public static ChatConfig run(ChatConfig.Scope scope, Path projectRoot) {
        SetupResult result = run(scope, projectRoot, false, false);
        return result == null ? null : result.config();
    }

    /**
     * Web handoff requires a persisted standard config, never an in-memory fallback/action.
     * The result carries the workflow team picked here, which new web sessions start with.
     */
    public static SetupResult runForWeb(ChatConfig.Scope scope, Path projectRoot) {
        return runForWeb(scope, projectRoot, null);
    }

    public static SetupResult runForWeb(ChatConfig.Scope scope, Path projectRoot, Integer webPort) {
        return run(scope, projectRoot, true, false, webPort);
    }

    public enum Destination { TERMINAL, BROWSER }

    /**
     * Invocation-only routing plus the workflow team chosen during setup; never
     * part of a profile, credential, or persisted session config. {@code workflow}
     * is null when the user did not choose Workflow mode. {@code webPort}
     * is the launch-only browser port; null or 0 retains automatic selection.
     */
    public record SetupResult(ChatConfig config, Destination destination,
                              WorkflowTeamSnapshot workflow, Integer webPort) {
        public SetupResult(ChatConfig config, Destination destination) {
            this(config, destination, null, null);
        }

        public SetupResult(ChatConfig config, Destination destination, WorkflowTeamSnapshot workflow) {
            this(config, destination, workflow, null);
        }
    }

    public static SetupResult runWithDestination(ChatConfig.Scope scope, Path projectRoot) {
        return runWithDestination(scope, projectRoot, null);
    }

    public static SetupResult runWithDestination(ChatConfig.Scope scope, Path projectRoot, Integer webPort) {
        return run(scope, projectRoot, false, true, webPort);
    }

    /** Launch-only port: 0 selects automatically; null means the picker was cancelled. */
    static Integer selectWebPort(LineReader reader, Destination destination, Integer explicitPort) {
        return interaction(reader, () -> webPortPage(reader, destination, explicitPort));
    }

    private static Integer webPortPage(LineReader reader, Destination destination, Integer explicitPort) {
        if (destination != Destination.BROWSER) return 0;
        if (explicitPort != null) return validateWebPort(explicitPort);
        while (true) {
            String input;
            try {
                input = reader.readLine("  Web UI port (1-65535 for a stable URL, Enter/0 = automatic, cancel to quit): ");
            } catch (UserInterruptException | EndOfFileException e) {
                return null;
            }
            String value = input == null ? "cancel" : input.trim();
            if (List.of("q", "quit", "cancel").contains(value.toLowerCase(java.util.Locale.ROOT))) return null;
            if (value.isEmpty()) return 0;
            try {
                return validateWebPort(Integer.parseInt(value));
            } catch (IllegalArgumentException e) {
                System.out.println("  Enter a port from 1 to 65535, or 0 for automatic selection.");
            }
        }
    }

    public static int validateWebPort(int port) {
        if (port < 0 || port > 65535) throw new IllegalArgumentException("Web UI port must be between 0 and 65535 (0 = automatic).");
        return port;
    }

    static Destination selectDestination(LineReader reader, ChatConfig config,
                                         boolean explicitWeb, boolean offerChoice) {
        boolean supported = supportsWeb(config);
        if (explicitWeb) return supported ? Destination.BROWSER : null;
        if (!offerChoice || !supported) return Destination.TERMINAL;
        int choice = selectNumbered(reader, "Where would you like to continue?",
                List.of("Continue in terminal", "Start web UI (print localhost URL)"));
        return choice < 0 ? null : choice == 0 ? Destination.TERMINAL : Destination.BROWSER;
    }

    /** Browser passthrough uses the managed per-message adapter, never a native terminal UI. */
    public static boolean supportsWeb(ChatConfig config) {
        if (config == null) return false;
        if ("passthrough".equalsIgnoreCase(config.getChatMode())) {
            return config.isPassthroughManaged()
                    && ai.kompile.cli.main.chat.agent.SubprocessAgentRunner.supportsHeadless(config.getPassthroughAgent());
        }
        return "standard".equalsIgnoreCase(config.getChatMode())
                && !config.isKompileServer() && config.isValid();
    }

    static boolean saveConfiguration(ChatConfig config, Destination destination,
                                     ChatConfig.Scope scope, Path projectRoot) throws IOException {
        try {
            config.save(scope, projectRoot);
            return true;
        } catch (IOException e) {
            System.err.println("Warning: Could not save config: " + e.getMessage());
            if (destination == Destination.BROWSER) throw e;
            System.err.println("Proceeding with in-memory configuration.");
            return false;
        }
    }

    private static SetupResult run(ChatConfig.Scope scope, Path projectRoot,
                                   boolean webHandoff, boolean offerDestination) {
        return run(scope, projectRoot, webHandoff, offerDestination, null);
    }

    private static SetupResult run(ChatConfig.Scope scope, Path projectRoot,
                                   boolean webHandoff, boolean offerDestination, Integer explicitWebPort) {
        ChatConfig.Scope targetScope = ChatConfig.Scope.GLOBAL;
        Path targetPath = ChatConfig.globalConfigPath().toAbsolutePath().normalize();
        Terminal terminal = null;
        try {
            terminal = TerminalBuilder.builder().system(true).build();
            SetupReader reader = new SetupReader(terminal);

            System.out.println();
            System.out.println(BOLD + CYAN + "  ╭──────────────────────────────────────╮" + RESET);
            System.out.println(BOLD + CYAN + "  │       Kompile Chat Setup             │" + RESET);
            System.out.println(BOLD + CYAN + "  ╰──────────────────────────────────────╯" + RESET);
            System.out.println();
            System.out.println("  " + DIM + "(Config will be saved to " + targetPath + ")" + RESET);
            System.out.println();

            return runInteractive(reader, targetScope, projectRoot, webHandoff, offerDestination, explicitWebPort);
        } catch (Exception e) {
            System.err.println("Setup wizard error: " + e.getMessage());
            return null;
        } finally {
            if (terminal != null) {
                try {
                    terminal.close();
                } catch (Exception e) {
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** Package-visible so scripted tests exercise the same flow as the real TTY. */
    static SetupResult runInteractive(SetupReader reader, ChatConfig.Scope scope, Path projectRoot,
                                      boolean webHandoff, boolean offerDestination, Integer explicitWebPort)
            throws IOException {
        while (true) {
            reader.restart();
            try {
                return runSteps(reader, scope, projectRoot, webHandoff, offerDestination, explicitWebPort);
            } catch (BackRequested e) {
                reader.back();
            } catch (Cancelled e) {
                return null;
            }
        }
    }

    private static SetupResult runSteps(SetupReader reader, ChatConfig.Scope targetScope, Path projectRoot,
                                        boolean webHandoff, boolean offerDestination, Integer explicitWebPort)
            throws IOException {
        Path targetPath = ChatConfig.globalConfigPath().toAbsolutePath().normalize();
        ChatConfig existingConfig = ChatConfig.loadEffective(projectRoot);
        Terminal terminal = reader.getTerminal();

            // Step 1: Select chat mode — ALWAYS first
            String chatMode = selectChatMode(reader);
            if (chatMode == null) return null;
            if (webHandoff && ("resume".equals(chatMode) || "resume-all".equals(chatMode))) {
                System.err.println("Select Standard Chat or managed Passthrough for the web UI; no terminal resume action was started.");
                return null;
            }

            // Handle resume actions - close our terminal first so the selected
            // resume surface (or newly launched terminals) owns the TTY.
            if ("resume".equals(chatMode) || "resume-all".equals(chatMode)) {
                // Pick the activity window while our terminal still owns stdin —
                // it closes right after so the launched surfaces own the TTY.
                Integer activeWindow = null;
                if ("resume-all".equals(chatMode)) {
                    activeWindow = selectResumeAllWindow(reader);
                    if (activeWindow == null) {
                        try {
                            terminal.close();
                        } catch (Exception e) {
                            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                        }
                        return null;
                    }
                }
                try {
                    terminal.close();
                } catch (Exception e) {
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                }
                terminal = null;

                if ("resume-all".equals(chatMode)) {
                    System.out.println();
                    System.out.println(GREEN + "  Resuming sessions active in the last "
                            + describeResumeAllWindow(activeWindow) + "..." + RESET);
                    System.out.println();
                    if (ResumeAllCommand.executeInline(resumeAllArguments(activeWindow)) != 0) {
                        return null;
                    }
                } else {
                    System.out.println();
                    System.out.println(GREEN + "  Launching Resume Tool..." + RESET);
                    System.out.println();
                    try {
                        ResumeTool resumeTool = new ResumeTool();
                        resumeTool.runInteractiveBrowser();
                    } catch (IOException e) {
                        System.err.println("Error launching resume tool: " + e.getMessage());
                        return null;
                    }
                }

                ChatConfig completedAction = new ChatConfig(null, null, null, null);
                completedAction.setChatMode("resume");
                return new SetupResult(completedAction, Destination.TERMINAL);
            }

            // Workflow mode: a multi-model team session. The lead is a chat — the
            // project's own configuration when it can lead, otherwise one set up
            // here — and the team's participants get their models from it and the
            // project's saved profiles. The kept configuration is launched as-is,
            // never rewritten.
            boolean workflowRequested = "workflow".equals(chatMode);
            if (workflowRequested) {
                ChatConfig lead = workflowLead(existingConfig);
                if (lead != null) {
                    System.out.println("  Lead: " + BOLD + leadLabel(lead) + RESET
                            + DIM + " (this project's chat configuration)" + RESET);
                    Boolean other = profileYesNo(reader, "Set up a different lead?");
                    if (other == null) return null;
                    if (!other) {
                        WorkflowSelection workflow = chooseWorkflow(reader, projectRoot, lead);
                        if (workflow.cancelled() || workflow.snapshot() == null) return null;
                        System.out.println();
                        System.out.println(GREEN + "  Launching workflow team: "
                                + workflow.snapshot().workflowName() + RESET);
                        System.out.println();
                        return new SetupResult(lead, Destination.TERMINAL, workflow.snapshot());
                    }
                }
                int leadKind = selectNumbered(reader, "Who leads the team?", WORKFLOW_LEAD_OPTIONS);
                if (leadKind < 0) return null;
                chatMode = WORKFLOW_LEAD_VALUES.get(leadKind);
            }

            ProfileSelection profile = selectProjectProfile(reader, projectRoot, chatMode);
            if (profile.cancelled()) return null;
            if (profile.config() != null) {
                ChatConfig selected = profile.config();
                if (workflowRequested && selected.isKompileServer()) {
                    System.err.println("  A Kompile instance runs its own tools, so it cannot lead a workflow team.");
                    return null;
                }
                if (workflowRequested && "passthrough".equals(selected.getChatMode())
                        && !selected.isPassthroughManaged()) {
                    selected.setPassthroughManaged(true);
                    System.out.println("  The lead runs Kompile managed so /workflow commands stay available.");
                }
                // Saved profiles select a team only in the explicit Workflow chat mode.
                WorkflowSelection workflow = workflowStep(reader, projectRoot, selected, workflowRequested);
                if (workflow.cancelled()) return null;
                boolean nativeTeam = workflow.snapshot() != null && "passthrough".equalsIgnoreCase(selected.getChatMode());
                if (nativeTeam && webHandoff) {
                    System.err.println("  Native workflow teams require the terminal; browser passthrough supports individual chats.");
                    return null;
                }
                Destination destination = workflowRequested || nativeTeam ? Destination.TERMINAL
                        : selectDestination(reader, selected, webHandoff, offerDestination);
                if (destination == null) return null;
                Integer webPort = selectWebPort(reader, destination, explicitWebPort);
                if (webPort == null) return null;
                configureJudges(reader, targetScope, projectRoot, selected);
                selected.save(targetScope, projectRoot);
                return new SetupResult(selected, destination, workflow.snapshot(), webPort);
            }

            // Step 2: Select the passthrough style and agent when no profile was chosen.
            String passthroughAgent = null;
            boolean passthroughManaged = true;
            if ("passthrough".equals(chatMode)) {
                // Ask managed vs direct first. A workflow lead is always managed: a
                // direct agent has no Kompile REPL to manage the team or approve gates.
                if (!workflowRequested && !webHandoff) {
                    int styleIdx = selectNumbered(reader, "Select Passthrough Style:", PASSTHROUGH_STYLE_OPTIONS);
                    if (styleIdx < 0) return null;
                    passthroughManaged = (styleIdx == 0);
                }

                System.out.println();
                passthroughAgent = selectPassthroughAgent(reader);
                if (passthroughAgent == null) return null;
            }

            // Step 3: For standard mode, select the runtime before provider details.
            // This keeps instance connectivity separate from model/provider selection and
            // makes the no-instance paths explicit in the normal wizard.
            String provider = null;
            String apiKey = null;
            String model = null;
            String thinking = null;
            String baseUrl = null;
            ModelDiscovery.Result selectedDiscovery = null;
            ProviderSelection providerSelection = null;
            AuthMethod authMethod = null;
            String credentialName = null;
            String authScope = existingConfig == null ? "session" : existingConfig.getAuthenticationScope();

            if ("standard".equals(chatMode)) {
                providerSelection = selectStandardProvider(reader);
                if (providerSelection == null) return null;
                if (workflowRequested && "kompile".equals(providerSelection.provider())) {
                    System.err.println("  A Kompile instance runs its own tools, so it cannot lead a workflow team;"
                            + " choose a model runtime.");
                    return null;
                }
                // A native CLI login (opencode, and every other registry agent with an
                // authCommand) is machine-global, so the session page asks whether to keep
                // the existing CLI login instead of re-running the CLI's interactive
                // sign-in on every new session. The Claude Code route still walks the
                // stored-credential page, where global scope sets the vendor default.
                boolean nativeCliLogin = providerSelection.authMethod() == AuthMethod.NATIVE
                        && !isCliLoginRoute(providerSelection.vendor(), providerSelection.authMethod());
                AuthenticationSelection authentication = "global".equals(authScope) && !nativeCliLogin
                        ? authenticate(reader, providerSelection.vendor(), providerSelection.authMethod())
                        : authenticateSession(reader, providerSelection.vendor(), providerSelection.authMethod());
                if (authentication == null) return null;
                provider = authentication.provider();
                apiKey = authentication.apiKey();
                // The credential page may change the route, e.g. to Claude Code's own login.
                authMethod = authentication.authMethod();
                credentialName = authentication.credentialName();
                baseUrl = baseUrlForAuth(provider, authMethod);
                if (baseUrl == null) baseUrl = promptBaseUrl(reader, provider);
                if (existingConfig != null
                        && provider.equalsIgnoreCase(existingConfig.getProvider())
                        && (baseUrl == null || baseUrl.isBlank())) {
                    // A provider switch must not inherit another provider's endpoint, but
                    // re-running setup for the same provider should retain its custom URL.
                    baseUrl = existingConfig.getBaseUrl();
                }
                if (requiresBaseUrl(provider)
                        && (baseUrl == null || baseUrl.isBlank())) {
                    System.err.println("  Custom OpenAI-compatible endpoints require a base URL.");
                    return null;
                }

                boolean claudeCliRoute = isClaudeCodeRoute(provider, authMethod);
                if (claudeCliRoute) {
                    // Flow: auth status → not logged in = indicator + stop;
                    // logged in → Claude Code's own catalog → pick one → pick
                    // its effort level → saved and passed to claude -p as
                    // --model/--effort. Rows are exactly Claude Code's (Kompile
                    // adds no pseudo-entry); the first is pre-selected. No
                    // catalog → take an id or alias as typed; claude resolves it.
                    // Listing runs on the credential just chosen, as the chat will.
                    ChatConfig claudeRoute = new ChatConfig(provider, null, null, baseUrl);
                    claudeRoute.setAuthenticationScope(authScope);
                    claudeRoute.setAuthenticationMethod(authMethod.configValue());
                    claudeRoute.setCredentialName(credentialName);
                    String setupToken;
                    try {
                        setupToken = claudeRoute.resolveClaudeCodeToken();
                    } catch (ChatConfig.AuthenticationException e) {
                        System.err.println("  " + e.getMessage());
                        return null;
                    }
                    List<LiveModelDiscovery.Model> claudeModels =
                            interaction(reader, () -> LiveModelDiscovery.discoverClaudeCliModels(setupToken, notice -> {
                                if (notice != null && !notice.isBlank()) {
                                    System.out.println("  → " + YELLOW + "Not logged in: "
                                            + notice + RESET);
                                    System.out.println("  Run `claude auth login` in a terminal, or sign in"
                                            + " with a setup token on the authentication page, then retry.");
                                }
                            }, error -> {
                                if (error != null && !error.isBlank()) {
                                    System.out.println("  → " + YELLOW
                                            + "Could not read the Claude model list: " + error + RESET);
                                }
                            }));
                    if (claudeModels == null) {
                        return null; // not logged in — indicator already shown
                    }
                    if (claudeModels.isEmpty()) {
                        String manual = promptManual(reader,
                                "  Enter a model id or alias for `claude --model` (blank to cancel): ");
                        model = manual == null ? null
                                : ModelCatalogSelection.resolvePickerInput(manual, List.of());
                        if (model == null) return null;
                    } else {
                        List<String> options = claudeModels.stream()
                                .map(LiveModelDiscovery.Model::id)
                                .toList();
                        String defaultModel = options.get(0);
                        int selected = selectNumberedWithDefault(
                                reader, "Select Model:", options, defaultModel);
                        if (selected < 0) return null;
                        model = options.get(selected);
                    }
                    System.out.println("  → " + GREEN + model + RESET);
                    System.out.println();

                    // Effort levels are the ones the listing reported for this
                    // model; a model without them keeps Claude Code's default.
                    selectedDiscovery = ModelDiscoveryHttp.claudeCliResult(claudeModels);
                    if (supportsThinkingSelection(
                            provider, model, apiKey, null, selectedDiscovery)) {
                        thinking = selectThinking(
                                reader, provider, model, apiKey, null, selectedDiscovery);
                        if (thinking == null) return null;
                    }
                } else if (!"kompile".equals(provider)) {
                    boolean sameProvider = existingConfig != null
                            && provider.equalsIgnoreCase(existingConfig.getProvider());
                    ChatConfig discoveryConfig = new ChatConfig(
                            provider,
                            apiKey,
                            sameProvider ? existingConfig.getModel() : null,
                            baseUrl);
                    discoveryConfig.setAuthenticationScope(authScope);
                    if (credentialName != null) discoveryConfig.setCredentialName(credentialName);
                    // The Antigravity OAuth route discovers through `agy models`,
                    // which only runs when the discovery config carries the auth
                    // method; without it the route silently degrades to the
                    // Gemini HTTP catalog and reports a token-denied 403.
                    if (isAgyCliRoute(provider, authMethod)) {
                        discoveryConfig.setAuthenticationMethod(authMethod.configValue());
                    }
                    if (sameProvider && (baseUrl == null || baseUrl.isBlank())) {
                        discoveryConfig.setBaseUrl(existingConfig.getBaseUrl());
                    }

                    ModelSelection selection = selectModel(reader, provider, apiKey, discoveryConfig);
                    if (selection == null || selection.model() == null) return null;
                    model = selection.model();
                    selectedDiscovery = selection.discovery();

                    if (supportsThinkingSelection(
                            provider, model, apiKey, discoveryConfig, selectedDiscovery)) {
                        thinking = selectThinking(
                                reader, provider, model, apiKey, discoveryConfig, selection.discovery());
                        if (thinking == null) return null;
                    }
                }
            }

            // Build and save config
            String selectedModel = model == null || model.isBlank() ? null : model;
            ChatConfig config = new ChatConfig(provider, apiKey, selectedModel, baseUrl);
            config.setAuthenticationScope(authScope);
            // The route first: credential names are kept per route's credential provider.
            if (authMethod != null) config.setAuthenticationMethod(authMethod.configValue());
            if (credentialName != null) config.setCredentialName(credentialName);
            config.setThinking(thinking == null || thinking.isBlank() ? null : thinking);
            if ("standard".equals(chatMode) && config.supportsFastMode()) {
                System.out.println(YELLOW + "  " + config.fastModeCapabilities().notice() + RESET);
                int fast = selectNumbered(reader, "Fast mode (higher cost; default off):",
                        fastModeOptions(provider, selectedModel));
                if (fast < 0) return null;
                config.setFastMode(fast == 1);
            }
            if ("standard".equals(chatMode) && config.supportsUltracode()
                    && !ultracodeOptions(provider, selectedModel, selectedDiscovery).isEmpty()) {
                System.out.println(YELLOW + "  " + config.ultracodeCapabilities().notice() + RESET);
                int ultracode = selectNumbered(reader, "Ultracode (Claude Code workflows; default off):",
                        ultracodeOptions(provider, selectedModel, selectedDiscovery));
                if (ultracode < 0) return null;
                config.setUltracode(ultracode == 1);
            }
            config.setChatMode(chatMode);
            if (passthroughAgent != null) {
                config.setPassthroughAgent(passthroughAgent);
            }
            config.setPassthroughManaged(passthroughManaged);
            if ("passthrough".equals(chatMode) && !configurePassthroughModel(reader, config)) return null;
            // Fresh configurations select a team only in the explicit Workflow chat mode.
            WorkflowSelection workflow = workflowStep(reader, projectRoot, config, workflowRequested);
            if (workflow.cancelled()) return null;
            boolean nativeTeam = workflow.snapshot() != null && "passthrough".equalsIgnoreCase(config.getChatMode());
            if (nativeTeam && webHandoff) {
                System.err.println("  Native workflow teams require the terminal; browser passthrough supports individual chats.");
                return null;
            }
            Destination destination = workflowRequested || nativeTeam ? Destination.TERMINAL
                    : selectDestination(reader, config, webHandoff, offerDestination);
            if (destination == null) return null;
            Integer webPort = selectWebPort(reader, destination, explicitWebPort);
            if (webPort == null) return null;
            if (!saveProjectProfile(reader, projectRoot, config)) return null;
            configureJudges(reader, targetScope, projectRoot, config);
            if (reader.pendingProfile != null) {
                if (ChatProfiles.save(projectRoot, reader.pendingProfile, reader.replaceProfile)) {
                    System.out.println("  Profile saved to " + ChatProfiles.path(projectRoot));
                } else {
                    System.err.println("  Profile was created by another session; not replacing it.");
                }
            }

            SetupResult result = new SetupResult(config, destination, workflow.snapshot(), webPort);
            if (saveConfiguration(config, destination, targetScope, projectRoot)) {
                System.out.println();
                System.out.println(GREEN + "  ✓ Configuration saved!" + RESET);
                System.out.println();
                System.out.println("  Config:   " + BOLD + targetPath + RESET);
                System.out.println("  Chat Mode: " + BOLD + chatMode + RESET);
                if ("passthrough".equals(chatMode)) {
                    System.out.println("  Agent:     " + BOLD + passthroughAgent + RESET);
                    System.out.println("  Style:     " + BOLD
                            + (passthroughManaged ? "Kompile managed" : "Direct") + RESET);
                } else {
                    String displayedProvider = providerSelection == null
                            ? provider
                            : vendorLabel(providerSelection.vendor());
                    System.out.println("  Provider: " + BOLD + displayedProvider + RESET);
                    if (providerSelection != null
                            && providerSelection.authMethod() != AuthMethod.NONE) {
                        System.out.println("  Auth:     " + BOLD
                                + authMethodLabel(providerSelection.vendor(), providerSelection.authMethod()) + RESET);
                    }
                    if (model != null) {
                        System.out.println("  Model:    " + BOLD + model + RESET);
                    }
                    if (supportsThinkingSelection(
                            provider, model, apiKey, config, selectedDiscovery)) {
                        System.out.println("  Thinking: " + BOLD
                                + (config.getThinking() == null ? "provider/model default" : config.getThinking())
                                + RESET);
                    }
                    if (config.useUltracode()) {
                        System.out.println("  Ultracode: " + BOLD + "on (replaces thinking)" + RESET);
                    }
                    if (baseUrl != null) {
                        System.out.println("  Base URL: " + BOLD + baseUrl + RESET);
                    }
                }
                System.out.println();
                System.out.println(DIM + "  You can reconfigure anytime with: /setup" + RESET);
                System.out.println();
            }

            return result;
    }

    /** A skipped picker is distinct from cancellation and from a selected launch configuration. */
    public record ProfileSelection(ChatConfig config, boolean cancelled) {}

    public static ProfileSelection selectProjectProfile(Path projectRoot, String chatMode) {
        try (Terminal terminal = TerminalBuilder.builder().system(true).build()) {
            LineReader reader = LineReaderBuilder.builder().terminal(terminal).build();
            return selectProjectProfile(reader, projectRoot, chatMode);
        } catch (IOException e) {
            System.err.println("Could not open profile picker: " + e.getMessage());
            return new ProfileSelection(null, true);
        }
    }

    static ProfileSelection selectProjectProfile(LineReader reader, Path projectRoot, String chatMode) {
        try {
            List<ChatProfiles.Profile> profiles = ChatProfiles.list(projectRoot, chatMode);
            if (profiles.isEmpty()) return new ProfileSelection(null, false);
            Boolean use = profileYesNo(reader, "Use a saved project profile for " + chatMode + "?");
            if (use == null) return new ProfileSelection(null, true);
            if (!use) return new ProfileSelection(null, false);
            List<String> vendors = profiles.stream().map(ChatProfiles.Profile::vendor).distinct().toList();
            int vendor = selectNumbered(reader, "Select Profile Vendor:", vendors);
            if (vendor < 0) return new ProfileSelection(null, true);
            List<ChatProfiles.Profile> choices = profiles.stream()
                    .filter(profile -> profile.vendor().equals(vendors.get(vendor))).toList();
            int selected = selectNumbered(reader, "Select Project Profile:", choices.stream()
                    .map(profile -> profile.name() + " — " + profile.mode() + " / "
                            + (profile.model() == null ? "native/server default" : profile.model())
                            + " / thinking: " + (profile.thinking() == null ? "default" : profile.thinking()))
                    .toList());
            if (selected < 0) return new ProfileSelection(null, true);
            ChatProfiles.Profile profile = choices.get(selected);
            System.out.println("  Using project profile: " + profile.vendor() + " / " + profile.name());
            return new ProfileSelection(profile.toConfig(), false);
        } catch (IOException e) {
            System.err.println("Could not read project profiles: " + e.getMessage());
            return new ProfileSelection(null, true);
        }
    }

    static boolean saveProjectProfile(LineReader reader, Path projectRoot, ChatConfig config) {
        Boolean save = profileYesNo(reader, "Save these choices as a named project profile?");
        if (save == null) return false;
        if (!save) return true;
        try {
            String name = reader.readLine("  Profile name (blank to skip): ");
            if (name == null) return false;
            if (name.isBlank()) return true;
            ChatProfiles.Profile profile = ChatProfiles.capture(name, config);
            if (!saveOrStageProfile(reader, projectRoot, profile, false)) {
                Boolean replace = profileYesNo(reader,
                        "Replace existing " + profile.vendor() + " / " + profile.mode() + " / " + name + "?");
                if (replace == null) return false;
                if (!replace) return true;
                saveOrStageProfile(reader, projectRoot, profile, true);
            }
            if (!(reader instanceof SetupReader)) {
                System.out.println("  Profile saved to " + ChatProfiles.path(projectRoot));
            }
        } catch (org.jline.reader.UserInterruptException | org.jline.reader.EndOfFileException e) {
            return false;
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("Could not save project profile: " + e.getMessage());
        }
        return true;
    }

    /** Do not persist a profile for choices the user can still undo. */
    private static boolean saveOrStageProfile(LineReader reader, Path root, ChatProfiles.Profile profile,
                                               boolean replace) throws IOException {
        if (!(reader instanceof SetupReader setup)) return ChatProfiles.save(root, profile, replace);
        if (!replace && ChatProfiles.list(root, profile.mode()).stream().anyMatch(existing ->
                existing.vendor().equals(profile.vendor()) && existing.name().equals(profile.name()))) return false;
        setup.pendingProfile = profile;
        setup.replaceProfile = replace;
        return true;
    }

    private static void configureJudges(LineReader reader, ChatConfig.Scope scope, Path root, ChatConfig config)
            throws IOException {
        try {
            interaction(reader, () -> {
                try {
                    JudgeDefaultsWizard.configure(reader, scope, root, config);
                    return true;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Strict yes/no with an explicit cancellation result; EOF must never mean consent. */
    private static Boolean profileYesNo(LineReader reader, String question) {
        if (reader instanceof SetupReader) {
            int choice = selectNumberedWithDefault(reader, question, List.of("Yes", "No"), "No");
            return choice < 0 ? null : choice == 0;
        }
        while (true) {
            String input;
            try {
                input = reader.readLine("  " + question + " [y/N]: ");
            } catch (org.jline.reader.UserInterruptException | org.jline.reader.EndOfFileException e) {
                return null;
            }
            if (input == null) return null;
            switch (input.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "y", "yes" -> { return true; }
                case "", "n", "no" -> { return false; }
                case "q", "quit", "cancel" -> { return null; }
                default -> System.out.println("  Please enter yes or no.");
            }
        }
    }

    /** Whether {@code agent} takes a thinking/effort value on its command line in that launch mode. */
    public static boolean supportsPassthroughThinking(String agent, boolean managed) {
        return !AgentLaunchDefaults.commandArguments(agent, null, "probe",
                managed ? AgentLaunchDefaults.LaunchMode.MANAGED
                        : AgentLaunchDefaults.LaunchMode.INTERACTIVE).isEmpty();
    }

    // ── Workflow team selection ─────────────────────────────────────────────

    /** Select a team only when Workflow was explicitly chosen as the chat mode. */
    static WorkflowSelection workflowStep(LineReader reader, Path projectRoot,
                                           ChatConfig config, boolean workflowRequested) {
        if (workflowRequested) return chooseWorkflow(reader, projectRoot, config);
        return new WorkflowSelection(null, false);
    }

    public static WorkflowSelection chooseWorkflow(LineReader reader, Path projectRoot) {
        return chooseWorkflow(reader, projectRoot, null);
    }

    /**
     * The picker shown when Workflow is chosen as a chat mode:
     * saved teams first, then the zero-config templates,
     * then the full creation wizard. Every path ends at the participant-model
     * step, whose defaults come from {@code lead} (the chat leading the team,
     * null when unknown) and the project's saved chat profiles.
     */
    public static WorkflowSelection chooseWorkflow(LineReader reader, Path projectRoot, ChatConfig lead) {
        return interaction(reader, () -> chooseWorkflowStep(reader, projectRoot, lead));
    }

    private static WorkflowSelection chooseWorkflowStep(LineReader reader, Path projectRoot, ChatConfig lead) {
        try {
            if (reader == null) {
                try (Terminal terminal = TerminalBuilder.builder().system(true).build()) {
                    return chooseWorkflow(LineReaderBuilder.builder().terminal(terminal).build(),
                            projectRoot, lead);
                }
            }
            List<WorkflowTeam> workflows = WorkflowTeamStore.list(projectRoot);
            List<String> options = new ArrayList<>();
            workflows.forEach(team -> options.add(team.name() + " — " + team.participants().size()
                    + " participants" + (team.routing().isEmpty() ? "" : ", purposes: " + team.routing().keySet())));
            int designerWorkers = options.size();
            options.add("Designer + workers (start from a template)");
            int designerWorkersReviewer = options.size();
            options.add("Designer + workers + reviewer (start from a template)");
            int createOption = options.size();
            options.add("Create a new workflow (full wizard)");

            int selected = selectNumbered(reader, "Select Workflow:", options);
            if (selected < 0) return new WorkflowSelection(null, true);

            WorkflowTeam team;
            if (selected == designerWorkers || selected == designerWorkersReviewer) {
                boolean withReviewer = selected == designerWorkersReviewer;
                team = WorkflowWizard.createFromTemplate(reader, projectRoot,
                        withReviewer ? WorkflowWizard.designerWorkersReviewerTeam()
                                : WorkflowWizard.designerWorkersTeam(),
                        withReviewer ? WorkflowWizard.designerWorkerReviewerRoles()
                                : WorkflowWizard.designerWorkerRoles(),
                        lead);
            } else if (selected == createOption) {
                team = WorkflowWizard.create(reader, projectRoot, lead);
            } else {
                team = WorkflowWizard.reviewModels(reader, projectRoot, workflows.get(selected), lead);
            }
            if (team == null) return new WorkflowSelection(null, true);
            return activateWorkflow(projectRoot, team);
        } catch (IOException e) {
            System.err.println("Could not read project workflows: " + e.getMessage());
            return new WorkflowSelection(null, true);
        } catch (UncheckedIOException e) {
            System.err.println("Could not read project workflows: " + e.getCause().getMessage());
            return new WorkflowSelection(null, true);
        } catch (IllegalStateException e) {
            // A saved workflow that no longer parses; the store names it.
            System.err.println("Could not read project workflows: " + e.getMessage());
            return new WorkflowSelection(null, true);
        }
    }

    /** Resolves a team into an activation-ready snapshot, aborting on unresolvable roles. */
    private static WorkflowSelection activateWorkflow(Path projectRoot, WorkflowTeam team) {
        try {
            WorkflowTeamSnapshot snapshot = WorkflowTeamSnapshot.resolve(team, new RoleManager(projectRoot));
            System.out.println("  Using workflow team: " + team.name());
            return new WorkflowSelection(snapshot, false);
        } catch (IllegalArgumentException e) {
            System.err.println("  Workflow '" + team.name() + "' cannot be activated: " + e.getMessage());
            return new WorkflowSelection(null, true);
        }
    }

    /** Workflow choice from the wizard; null snapshot means no workflow (or cancelled). */
    public record WorkflowSelection(WorkflowTeamSnapshot snapshot, boolean cancelled) {}

    /**
     * Whether {@code config} can lead a workflow team: an in-process model chat,
     * or a Kompile managed CLI agent. A Kompile instance runs its own tools, and
     * a direct CLI agent has no Kompile REPL to manage the team or approve its
     * gates in.
     */
    public static boolean canLeadWorkflow(ChatConfig config) {
        if (config == null) return false;
        String mode = config.getChatMode();
        if ("passthrough".equals(mode)) return config.isPassthroughManaged();
        // "workflow" is the chat mode earlier releases saved for a team's lead chat.
        boolean inProcess = "standard".equals(mode) || "workflow".equals(mode);
        return inProcess && !config.isKompileServer() && config.isValid();
    }

    /**
     * The configuration a team's lead chat runs when {@code config} leads it,
     * or null when it cannot lead. A configuration saved in the retired
     * "workflow" chat mode leads as the standard chat it describes.
     */
    private static ChatConfig workflowLead(ChatConfig config) {
        if (!canLeadWorkflow(config)) return null;
        if (!"workflow".equals(config.getChatMode())) return config;
        ChatConfig standard = config.copy();
        standard.setChatMode("standard");
        return standard;
    }

    private static String leadLabel(ChatConfig lead) {
        WorkflowTeam.ModelBinding binding = WorkflowModelDefaults.bindingOf(lead);
        if (binding != null) return binding.label();
        return "passthrough".equals(lead.getChatMode())
                ? lead.getPassthroughAgent() + " with the agent's default model"
                : lead.getProvider();
    }

    /** A model picked for a workflow participant; a null thinking value keeps the model's default. */
    public record ModelPick(String model, String thinking) {}

    /**
     * Picks a model from {@code route}'s live catalog, then the thinking variant
     * that model supports, using the route's own credentials. Null on cancel.
     */
    public static ModelPick pickModel(LineReader reader, ChatConfig route) {
        String provider = route.getProvider();
        ModelSelection selection = selectModel(reader, provider, null, route);
        if (selection == null || selection.model() == null) return null;
        String thinking = selectThinking(reader, provider, selection.model(), null, route, selection.discovery());
        if (thinking == null) return null;
        return new ModelPick(selection.model(), thinking.isBlank() ? null : thinking);
    }

    /** Modal variant of the model/thinking picker, using the same discovery and capability rules. */
    public static ModelPick pickModel(LineReader reader, ChatConfig route,
            BiConsumer<String, List<String>> pageRenderer) {
        if (pageRenderer == null) return pickModel(reader, route);
        String provider = route.getProvider();
        ModelDiscovery.Result discovery = modelDiscovery(provider, null, route);
        if (ModelCatalogSelection.transientFailure(discovery)) discovery = refreshModelDiscovery(provider, null, route);
        return pickModel(reader, route, pageRenderer, discovery);
    }

    static ModelPick pickModel(LineReader reader, ChatConfig route,
            BiConsumer<String, List<String>> pageRenderer, ModelDiscovery.Result discovery) {
        String provider = route.getProvider();
        if (ModelCatalogSelection.authenticationBlocked(discovery)) {
            throw new IllegalArgumentException("Saved authentication is unavailable. Use /auth, then retry.");
        }
        List<String> models = modelOptions(discovery, route.getModel());
        if (models.isEmpty()) models = ModelCatalogSelection.listForPicker(discovery, provider).models();
        String model;
        if (models.isEmpty()) {
            pageRenderer.accept("Fallback model", List.of("No catalog is available. Enter an exact model id, or cancel."));
            model = reader.readLine("Model id (blank cancels): ");
            if (model == null || model.isBlank() || model.equalsIgnoreCase("cancel")) return null;
            model = ModelCatalogSelection.resolvePickerInput(model.strip(), List.of());
            if (model == null) throw new IllegalArgumentException("Enter a model id, not a menu number.");
        } else {
            int selected = CredentialMenu.select(reader, "Fallback model", models, models.indexOf(route.getModel()), pageRenderer);
            if (selected < 0) return null;
            model = models.get(selected);
        }
        List<ThinkingOption> options = thinkingOptions(provider, model, null, route, discovery);
        String thinking = null;
        if (options.size() > 1) {
            int selected = CredentialMenu.select(reader, "Fallback thinking", options.stream().map(ThinkingOption::label).toList(), pageRenderer);
            if (selected < 0) return null;
            thinking = options.get(selected).value();
        }
        return new ModelPick(model, thinking == null || thinking.isBlank() ? null : thinking);
    }

    /** The model ids a CLI agent's own catalog lists; empty when it has none. */
    public static List<String> agentModelIds(String agent) {
        return LiveModelDiscovery.discoverNative(agent).stream().map(LiveModelDiscovery.Model::id).toList();
    }

    static boolean configurePassthroughModel(LineReader reader, ChatConfig config) {
        Boolean customize = profileYesNo(reader, "Choose model/thinking for this CLI agent?");
        if (customize == null) return false;
        if (!customize) return true;
        String agent = config.getPassthroughAgent();
        List<LiveModelDiscovery.Model> models = interaction(reader, () -> LiveModelDiscovery.discoverNative(agent));
        if (!models.isEmpty()) {
            List<String> options = new ArrayList<>();
            options.add("Keep agent defaults");
            models.forEach(model -> options.add(model.id()));
            int selected = selectNumbered(reader, "Select Agent Model:", options);
            if (selected < 0) return false;
            config.setModel(selected == 0 ? null : models.get(selected - 1).id());
        } else {
            // Native CLIs without a catalog own their model IDs; do not substitute an API catalog.
            String model = reader.readLine("  Native CLI model id (blank keeps agent defaults): ");
            if (model == null) return false;
            config.setModel(model.isBlank() ? null : model.trim());
        }
        if (supportsPassthroughThinking(agent, config.isPassthroughManaged())) {
            String thinking = reader.readLine("  Native CLI thinking/effort value (blank keeps agent defaults): ");
            if (thinking == null) return false;
            config.setThinking(thinking.isBlank() ? null : thinking.trim());
        } else {
            System.out.println("  This CLI/style owns thinking settings; no supported launch override.");
        }
        // Validate CLI argument safety before persisting user input.
        AgentLaunchDefaults.commandArguments(agent, config.getModel(), config.getThinking(),
                config.isPassthroughManaged() ? AgentLaunchDefaults.LaunchMode.MANAGED
                        : AgentLaunchDefaults.LaunchMode.INTERACTIVE);
        return true;
    }

    /** Only full setup owns a history; /model, /auth and other shared pickers keep their contracts. */
    static class SetupReader extends org.jline.reader.impl.LineReaderImpl {
        private record Choice(Object value, boolean prompted) {}
        private final List<Choice> choices = new ArrayList<>();
        private int cursor;
        private int nesting;
        private int reads;
        private NavigationRequested requested;
        private ChatProfiles.Profile pendingProfile;
        private boolean replaceProfile;

        SetupReader(Terminal terminal) throws IOException {
            super(terminal);
        }

        void restart() {
            cursor = 0;
            requested = null;
            pendingProfile = null;
        }

        boolean canBack() {
            return choices.stream().anyMatch(Choice::prompted);
        }

        void back() {
            int previous = choices.size() - 1;
            while (previous >= 0 && !choices.get(previous).prompted()) previous--;
            choices.subList(Math.max(0, previous), choices.size()).clear();
        }

        // Retain completed results, not just keystrokes: rewinding a later page must
        // not repeat authentication, downloads, or other completed external actions.
        // A changed answer discards the entire dependent suffix before it runs again.
        @SuppressWarnings("unchecked")
        <T> T interaction(java.util.function.Supplier<T> action) {
            if (nesting > 0) return action.get();
            if (cursor < choices.size()) return (T) choices.get(cursor++).value();
            int before = reads;
            nesting++;
            try {
                T value = action.get();
                // Some shared credential prompts catch RuntimeException as cancel.
                // Preserve navigation even when such a prompt consumed the signal.
                if (requested != null) throw requested;
                choices.add(new Choice(value, reads > before));
                cursor++;
                return value;
            } finally {
                nesting--;
            }
        }

        @Override public String readLine(String prompt) {
            return navigableRead(prompt, this::readInput);
        }

        /** Masked secrets (a pasted setup token) keep back/cancel navigation. */
        @Override public String readLine(String prompt, Character mask) {
            return mask == null ? readLine(prompt) : navigableRead(prompt, p -> super.readLine(p, mask));
        }

        private String navigableRead(String prompt, java.util.function.UnaryOperator<String> read) {
            return interaction(() -> {
                String input;
                // The shared paged credential picker uses a bare > prompt rather
                // than numberedPage; its normal choices start at one as well.
                boolean credentialBack = canBack() && prompt.startsWith(">");
                if (credentialBack) System.out.println("   0  Back");
                try {
                    input = read.apply(prompt + (canBack() ? "(back to go back) " : ""));
                } catch (UserInterruptException | EndOfFileException e) {
                    throw request(new Cancelled());
                }
                reads++;
                if (input == null) throw request(new Cancelled());
                String command = input.trim().toLowerCase(java.util.Locale.ROOT);
                if (command.equals("back") || (credentialBack && command.equals("0"))) {
                    if (canBack()) throw request(new BackRequested());
                    throw request(new Cancelled());
                }
                if (List.of("q", "quit", "cancel").contains(command)) throw request(new Cancelled());
                return input;
            });
        }

        private NavigationRequested request(NavigationRequested navigation) {
            requested = navigation;
            return navigation;
        }

        /** Test seam below the actual navigation logic, not a mock of the wizard. */
        protected String readInput(String prompt) {
            return super.readLine(prompt);
        }
    }

    private abstract static class NavigationRequested extends RuntimeException {}
    private static final class BackRequested extends NavigationRequested {}
    private static final class Cancelled extends NavigationRequested {}

    private static <T> T interaction(LineReader reader, java.util.function.Supplier<T> action) {
        return reader instanceof SetupReader setup ? setup.interaction(action) : action.get();
    }

    // ── Selection helpers ───────────────────────────────────────────────────

    /**
     * Show a numbered menu and read the user's choice.
     * Accepts either a number (1-N) or a partial name match.
     * Returns the selected index (0-based), or -1 on cancel.
     */
    static int selectNumbered(LineReader reader, String title, List<String> items) {
        return selectNumberedWithDefault(reader, title, items, null);
    }

    /**
     * Show a numbered menu and read the user's choice. When {@code defaultItem}
     * is non-null and present in the list, that row is labeled "(default)" and
     * a blank Enter accepts it.
     * Returns the selected index (0-based), or -1 on cancel.
     */
    static int selectNumberedWithDefault(
            LineReader reader, String title, List<String> items, String defaultItem) {
        return interaction(reader, () -> numberedPage(reader, title, items, defaultItem));
    }

    private static int numberedPage(LineReader reader, String title, List<String> items, String defaultItem) {
        boolean canBack = reader instanceof SetupReader setup && setup.canBack();
        int defaultIndex = defaultItem == null ? -1 : items.indexOf(defaultItem);
        System.out.println(BOLD + "  " + title + RESET);
        System.out.println();
        for (int i = 0; i < items.size(); i++) {
            String marker = i == defaultIndex ? YELLOW + "  (default)" + RESET : "";
            System.out.printf("  " + CYAN + "%2d" + RESET + "  %s%s%n", i + 1, items.get(i), marker);
        }
        if (canBack) System.out.println("  " + CYAN + " 0" + RESET + "  Back");
        if (reader instanceof SetupReader) {
            System.out.printf("  " + CYAN + "%2d" + RESET + "  Cancel%n", items.size() + 1);
        }
        System.out.println();

        while (true) {
            String input;
            try {
                input = reader.readLine("  Choice (1-" + items.size()
                        + (defaultIndex >= 0 ? ", Enter = default" : "")
                        + (canBack ? ", 0 = Back" : "")
                        + ", or Ctrl+C to cancel): ");
            } catch (NavigationRequested e) {
                throw e;
            } catch (Exception e) {
                return -1;
            }
            if (input == null) return -1;
            String trimmed = input.trim();
            if (canBack && trimmed.equals("0")) throw new BackRequested();
            if (reader instanceof SetupReader && trimmed.equals(Integer.toString(items.size() + 1))) {
                throw new Cancelled();
            }
            if (trimmed.isEmpty() && defaultIndex >= 0) {
                return defaultIndex;
            }
            if (trimmed.equalsIgnoreCase("q") || trimmed.equalsIgnoreCase("quit") || trimmed.equalsIgnoreCase("cancel")) {
                return -1;
            }

            // Try number
            try {
                int n = Integer.parseInt(trimmed);
                if (n >= 1 && n <= items.size()) {
                    return n - 1;
                }
            } catch (NumberFormatException ignored) {}

            // Try partial name match
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).toLowerCase().contains(trimmed.toLowerCase())) {
                    return i;
                }
            }

            System.out.println("  " + YELLOW + "Please enter a number 1-" + items.size() + " or type part of the name" + RESET);
        }
    }

    // ── Chat mode selection ─────────────────────────────────────────────────

    static List<String> chatModeOptions() {
        return CHAT_MODE_OPTIONS;
    }

    static List<String> chatModeValues() {
        return CHAT_MODE_VALUES;
    }

    static List<String> workflowLeadOptions() {
        return WORKFLOW_LEAD_OPTIONS;
    }

    static List<String> workflowLeadValues() {
        return WORKFLOW_LEAD_VALUES;
    }

    static List<String> passthroughStyleOptions() {
        return PASSTHROUGH_STYLE_OPTIONS;
    }

    static String resumeAllArguments() {
        return resumeAllArguments(RESUME_ALL_ACTIVE_WINDOW_MINUTES);
    }

    static String resumeAllArguments(int activeWindowMinutes) {
        return "--active-within " + activeWindowMinutes;
    }

    /**
     * Ask the user how far back "recently active" should reach before the
     * Resume All batch launches. Returns the chosen window in minutes, or null
     * on cancellation.
     */
    static Integer selectResumeAllWindow(LineReader reader) {
        int selected = selectNumbered(reader, "Resume sessions last active within:",
                RESUME_ALL_INTERVAL_LABELS);
        return selected < 0 ? null : RESUME_ALL_INTERVAL_MINUTES.get(selected);
    }

    /** Human-readable form of an activity window for status lines and tests. */
    static String describeResumeAllWindow(int activeWindowMinutes) {
        return activeWindowMinutes >= 60 && activeWindowMinutes % 60 == 0
                ? (activeWindowMinutes / 60) + " hours"
                : activeWindowMinutes + " minutes";
    }

    private static String selectChatMode(LineReader reader) {
        List<String> modes = chatModeOptions();

        System.out.println();
        int selected = selectNumbered(reader, "Select Chat Mode:", modes);
        if (selected < 0) return null;

        String value = chatModeValues().get(selected);
        System.out.println("  → " + GREEN + Character.toUpperCase(value.charAt(0))
                + value.substring(1) + RESET);
        System.out.println();
        return value;
    }

    // ── Passthrough agent selection ─────────────────────────────────────────

    /**
     * Check if an agent binary exists on PATH — delegates to SubprocessAgentRunner.
     */
    private static boolean agentExists(String name) {
        return SubprocessAgentRunner.resolveAgentBinary(name) != null;
    }

    private static String selectPassthroughAgent(LineReader reader) {
        // Only show agents that actually exist on the system
        List<String> availableAgents = new ArrayList<>();
        List<String> agentKeys = new ArrayList<>();

        for (String key : ChatConfig.getPassthroughAgentOrder()) {
            if (agentExists(key)) {
                String desc = ChatConfig.getPassthroughAgents().get(key);
                availableAgents.add(desc);
                agentKeys.add(key);
            }
        }

        if (availableAgents.isEmpty()) {
            System.out.println(YELLOW + "  Warning: No registered CLI agents found on PATH." + RESET);
            System.out.println("  Install one of the agents listed in the CLI agent registry.");
            return null;
        }

        int selected = selectNumbered(reader, "Select CLI Agent:", availableAgents);
        if (selected < 0) return null;

        String selectedKey = agentKeys.get(selected);
        System.out.println("  → " + GREEN + availableAgents.get(selected) + RESET);
        System.out.println();
        return selectedKey;
    }

    private static AgentProvider registryDefinition(String agentKey) {
        if (agentKey == null || agentKey.isBlank()) {
            return null;
        }
        return CliAgentRegistry.loadAll().stream()
                .filter(agent -> agentKey.equalsIgnoreCase(agent.getCommand())
                        || agentKey.equalsIgnoreCase(agent.getName()))
                .findFirst()
                .orElse(null);
    }

    // ── Provider selection ──────────────────────────────────────────────────

    static List<String> standardRuntimeOptions() {
        return STANDARD_RUNTIME_OPTIONS;
    }

    static List<String> externalLocalOptions() {
        List<String> options = new ArrayList<>(ChatProviderRegistry.localProviders().stream()
                .map(ChatProvider::displayName)
                .toList());
        options.add("OpenAI-compatible endpoint");
        return List.copyOf(options);
    }

    public static List<String> directVendorOrder() {
        OAuthProviderRegistry oauthRegistry = new OAuthProviderRegistry();
        return java.util.stream.Stream.concat(
                        ChatProviderRegistry.directProviders().stream().map(ChatProvider::id),
                        oauthRegistry.flows().stream()
                                .map(OAuthProviderFlow::userFacingProviderId)
                                // OAuth-only integration vendors (Google, Microsoft, Notion,
                                // Reddit, Atlassian) own no chat provider. They authenticate
                                // crawl/data sources and are NOT LLM vendors, so they must
                                // never surface in the chat vendor menus.
                                .filter(vendor -> vendor != null && !vendor.isBlank()
                                        && ChatProviderRegistry.find(vendor) != null))
                .filter(provider -> provider != null && !provider.isBlank())
                .distinct()
                .toList();
    }

    public static List<String> authOptions(String vendor) {
        List<String> options = new ArrayList<>();
        for (AuthMethod method : authMethods(vendor)) {
            options.add(authMethodLabel(vendor, method));
        }
        return List.copyOf(options);
    }

    public static String resolveProviderForAuth(String vendor, AuthMethod authMethod) {
        if (vendor == null || vendor.isBlank()) {
            throw new IllegalArgumentException("Vendor is required");
        }
        if (isCliLoginRoute(vendor, authMethod)) {
            // Vendor-CLI routes (Claude Code for anthropic, agy for gemini): the config
            // keeps the vendor for both stored-credential and CLI-own-login (native) runs.
            return vendor;
        }
        return switch (authMethod) {
            case NONE -> vendor;
            case NATIVE -> {
                if (!NativeCliAuth.isSupported(vendor)) {
                    throw new IllegalArgumentException(vendor + " does not support native CLI authentication");
                }
                yield vendor;
            }
            case OAUTH -> {
                String oauthProvider = oauthProviderForVendor(vendor);
                if (oauthProvider == null) {
                    throw new IllegalArgumentException(vendor + " does not support OAuth");
                }
                yield oauthProvider;
            }
            case OAUTH_KOMPILE -> {
                // Gemini's Code Assist route; its logins are the Gemini vendor's.
                if (!isCodeAssistRoute(vendor, authMethod)) {
                    throw new IllegalArgumentException(vendor + " has no Kompile-loop OAuth route");
                }
                yield ChatConfig.GEMINI_CODE_ASSIST;
            }
            case API_KEY, API_KEY_CREDITS -> {
                if (authMethod == AuthMethod.API_KEY_CREDITS && !"zai".equalsIgnoreCase(vendor)) {
                    throw new IllegalArgumentException(vendor + " does not offer a credits endpoint choice");
                }
                if (!supportsApiKey(vendor)) {
                    throw new IllegalArgumentException(vendor + " does not support API-key authentication");
                }
                yield vendor;
            }
        };
    }

    /**
     * Provider choices shared by setup and the in-session picker. These are
     * user-facing vendor keys, never route keys such as OpenAI's ChatGPT-login store id.
     */
    public static List<String> providerPickerOrder() {
        List<String> providers = new ArrayList<>(directVendorOrder());
        if (!providers.contains("custom")) {
            providers.add("custom");
        }
        return List.copyOf(providers);
    }

    /** Authentication methods for a provider shown in the picker. */
    public static List<AuthMethod> authMethodsForPicker(String vendor) {
        return authMethods(vendor);
    }

    /** Resolve a wire provider back to the vendor shown to users. */
    public static String vendorForProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            return provider;
        }
        OAuthProviderFlow flow = new OAuthProviderRegistry().find(provider).orElse(null);
        if (flow != null) {
            return flow.userFacingProviderId();
        }
        ChatProvider chatProvider = ChatProviderRegistry.find(provider);
        return chatProvider == null ? provider : chatProvider.vendorId();
    }

    /** Reuse a vendor's session pin or saved default without opening a login/credential menu. */
    public static ChatConfig modelPickerConfigForVendor(ChatConfig current, String vendor) throws IOException {
        if (vendor.equalsIgnoreCase(vendorForProvider(current.getProvider()))) return current.copy();
        List<AuthMethod> methods = authMethodsForPicker(vendor);
        if (methods.isEmpty()) throw new IOException("No authentication route for " + vendor);
        ChatConfig primary = modelPickerVendorRoute(current, vendor, methods.get(0));
        if (methods.get(0) == AuthMethod.NONE || methods.get(0) == AuthMethod.NATIVE
                || isCliLoginRoute(vendor, methods.get(0))) return primary;

        CredentialStore store = CredentialStore.create();
        // A session's explicit account wins over a provider's saved default,
        // including vendors whose API-key and OAuth routes use different wire ids.
        for (boolean pinned : new boolean[]{true, false}) {
            ChatConfig pinnedFallback = null;
            for (AuthMethod method : methods) {
                ChatConfig candidate = modelPickerVendorRoute(current, vendor, method);
                // The credential store the route bills (OpenAI's ChatGPT login has its own).
                String provider = candidate.credentialProvider();
                String name = candidate.getCredentialName();
                if (pinned && name == null) continue;
                if (pinned && pinnedFallback == null) pinnedFallback = candidate;
                if (!pinned) name = "global".equals(current.getAuthenticationScope())
                        ? store.activeCredentialName(provider) : store.defaultCredentialName(provider);
                if (name == null) continue;
                String selectedName = name;
                var credential = store.list(provider).stream()
                        .filter(info -> selectedName.equalsIgnoreCase(info.credentialName()))
                        .findFirst().orElse(null);
                if (credential != null && (!compatibleCredentials(List.of(credential), method).isEmpty()
                        || method == AuthMethod.OAUTH && isLegacyOpenAiCodexCredential(store, provider, credential))) {
                    if ("session".equals(current.getAuthenticationScope())) candidate.setCredentialName(name);
                    return candidate;
                }
            }
            // A deleted/expired session pin must fail closed, not switch accounts.
            if (pinnedFallback != null) return pinnedFallback;
        }
        for (AuthMethod method : methods) {
            if (method != AuthMethod.API_KEY) continue;
            ChatConfig candidate = modelPickerVendorRoute(current, vendor, method);
            String variable = ChatProviderRegistry.environmentVariable(candidate.getProvider());
            String key = variable == null ? null : System.getenv(variable);
            if (key != null && !key.isBlank()) return candidate;
        }
        // Missing auth remains an explicit discovery failure. Only the user can
        // request the credential flow; vendor selection never initiates sign-in.
        return primary;
    }

    private static ChatConfig modelPickerVendorRoute(ChatConfig current, String vendor, AuthMethod method) {
        ChatConfig config = current.copy();
        config.setProvider(resolveProviderForAuth(vendor, method));
        config.setApiKey(null); // A secret must never cross vendors.
        config.setAuthenticationMethod(method.configValue());
        config.setBaseUrl(baseUrlForAuth(config.getProvider(), method));
        config.setModel(null);
        config.setThinking(null);
        config.setFastMode(false);
        config.setUltracode(false);
        return config;
    }

    /** Fetch the provider's current model ids and discovery status. */
    public static ModelDiscovery.Result modelDiscovery(String provider) {
        return ModelDiscoveryHttp.refreshResult(provider, null, null);
    }

    /** Fetch live models with the transient credential and current endpoint. */
    public static ModelDiscovery.Result modelDiscovery(
            String provider, String transientApiKey, ChatConfig config) {
        return modelDiscovery(provider, transientApiKey, config, true);
    }

    /**
     * Fetch models with the transient credential and current endpoint; when {@code forceRefresh}
     * is false, reuses a recently verified cache entry for the exact route and credential before
     * contacting the provider or spawning a vendor CLI probe.
     */
    public static ModelDiscovery.Result modelDiscovery(
            String provider, String transientApiKey, ChatConfig config, boolean forceRefresh) {
        boolean sameProvider = config != null
                && provider != null
                && (provider.equalsIgnoreCase(config.getProvider())
                || provider.equalsIgnoreCase(config.routeProvider()));
        // The configured route decides the catalog: OpenAI's ChatGPT login lists its own models.
        if (sameProvider) provider = config.routeProvider();
        String baseUrl = sameProvider ? config.getBaseUrl() : null;
        if (transientApiKey != null && !transientApiKey.isBlank()) {
            ModelDiscovery.Result result = forceRefresh
                    ? ModelDiscoveryHttp.refreshResult(provider, transientApiKey, baseUrl)
                    : ModelDiscoveryHttp.discoverResult(provider, transientApiKey, baseUrl);
            return shouldEnrichLocal(forceRefresh, result)
                    ? LocalRunnerMetadataProber.enrichIfLocal(provider, baseUrl, result) : result;
        }
        if (sameProvider && config.isClaudeCliNative()) {
            return ModelDiscoveryHttp.discoverClaudeCliResult(config, forceRefresh);
        }
        if (sameProvider && config.isAgyCliNative()) {
            return ModelDiscoveryHttp.discoverAgyCliResult(config, forceRefresh);
        }
        if (sameProvider) {
            try {
                var auth = config.resolveRequestAuth();
                if (auth == null && "api-key".equalsIgnoreCase(config.getAuthenticationMethod())) {
                    return ModelDiscovery.Result.failure(ModelDiscovery.Status.AUTH_REQUIRED,
                            "No API key is available for the selected authentication route.", List.of());
                }
                ModelDiscovery.Result result = forceRefresh
                        ? ModelDiscoveryHttp.refreshResultWithAuth(provider, auth, baseUrl)
                        : ModelDiscoveryHttp.discoverResultWithAuth(provider, auth, baseUrl);
                return shouldEnrichLocal(forceRefresh, result)
                        ? LocalRunnerMetadataProber.enrichIfLocal(provider, baseUrl, result) : result;
            } catch (ChatConfig.AuthenticationException error) {
                return ModelDiscovery.Result.failure(ModelDiscoveryHttp.credentialStatus(error.failure()),
                        error.failure().message(), List.of());
            }
        }
        ModelDiscovery.Result result = forceRefresh
                ? ModelDiscoveryHttp.refreshResult(provider, transientApiKey, baseUrl)
                : ModelDiscoveryHttp.discoverResult(provider, transientApiKey, baseUrl);
        return shouldEnrichLocal(forceRefresh, result)
                ? LocalRunnerMetadataProber.enrichIfLocal(provider, baseUrl, result) : result;
    }

    private static boolean shouldEnrichLocal(boolean forceRefresh, ModelDiscovery.Result result) {
        if (forceRefresh || result == null) return true;
        String message = result.message();
        return message == null || !message.startsWith("Using a recently verified provider catalog cache");
    }

    /** Force a live provider request, bypassing and refreshing the model cache. */
    public static ModelDiscovery.Result refreshModelDiscovery(String provider) {
        return ModelDiscoveryHttp.refreshResult(provider, null, null);
    }

    /** Force a live request with the transient credential and configured endpoint. */
    public static ModelDiscovery.Result refreshModelDiscovery(
            String provider, String transientApiKey, ChatConfig config) {
        return modelDiscovery(provider, transientApiKey, config);
    }

    public static List<String> modelOptions(String provider) {
        return modelIds(provider, modelDiscovery(provider));
    }

    /** Fetch live model ids with the transient credential and current endpoint. */
    public static List<String> modelOptions(String provider, String transientApiKey, ChatConfig config) {
        ModelDiscovery.Result discovery = modelDiscovery(provider, transientApiKey, config);
        return modelIds(provider, discovery);
    }

    public static List<String> modelOptions(String provider, ChatConfig config) {
        return modelOptions(provider, null, config);
    }

    /** Convert one live discovery result to selectable provider model ids. */
    public static List<String> modelOptions(ModelDiscovery.Result discovery, String currentModel) {
        return modelIds(discovery);
    }

    static List<String> modelOptions(
            String provider, ModelDiscovery.Result discovery, String currentModel) {
        return modelIds(provider, discovery);
    }

    private static List<String> modelIds(ModelDiscovery.Result discovery) {
        return modelIds(null, discovery);
    }

    private static List<String> modelIds(String provider, ModelDiscovery.Result discovery) {
        // Live provider catalogs are authoritative. A compiled-in
        // "documented models" prefix used to be prepended here; it went stale
        // exactly when a new provider model shipped (day-one releases never
        // appear in it) and leaked those ids into the persisted last-known-good
        // store via the interactive record point. Model ids now come only from
        // the provider's live response; the provider argument is kept for
        // signature stability with callers and future provider-scoped rules.
        if (discovery == null || !discovery.isUsable()) {
            return List.of();
        }
        return discovery.models().stream()
                .map(LiveModelDiscovery.Model::id)
                .filter(id -> id != null && !id.isBlank())
                .toList();
    }

    /** Resolve the active wire provider's current authentication route. */
    public static AuthMethod authMethodForProvider(String provider) {
        String vendor = vendorForProvider(provider);
        List<AuthMethod> methods = authMethodsForPicker(vendor);
        for (AuthMethod method : methods) {
            try {
                if (resolveProviderForAuth(vendor, method).equalsIgnoreCase(provider)) {
                    return method;
                }
            } catch (IllegalArgumentException ignored) {
                // Keep checking the configured methods.
            }
        }
        return methods.isEmpty() ? AuthMethod.NONE : methods.get(0);
    }

    /** Distinguish billing routes that share a provider and managed API key. */
    public static AuthMethod authMethodForProvider(String provider, ChatConfig config) {
        if ("zai".equalsIgnoreCase(provider) && config != null
                && provider.equalsIgnoreCase(config.getProvider())
                && config.getBaseUrl() != null
                && ZaiChatProvider.CREDITS_BASE_URL.equals(config.getBaseUrl().strip().replaceAll("/+$", ""))) {
            return AuthMethod.API_KEY_CREDITS;
        }
        // Anthropic's and Gemini's two routes share one provider id; the saved method says which is active.
        if (ChatConfig.isClaudeCliNativeProvider(provider) && config != null
                && provider.equalsIgnoreCase(config.getProvider())) {
            return config.isClaudeCliNative() ? AuthMethod.OAUTH : AuthMethod.API_KEY;
        }
        if (ChatConfig.isAgyCliNativeProvider(provider) && config != null
                && provider.equalsIgnoreCase(config.getProvider())) {
            return config.isAgyCliNative() ? AuthMethod.OAUTH : AuthMethod.API_KEY;
        }
        if (config != null && provider != null && provider.equalsIgnoreCase(config.getProvider())) {
            // Two methods can persist the same value (Gemini's two OAuth loops); the provider decides.
            String vendor = vendorForProvider(provider);
            for (AuthMethod method : authMethodsForPicker(vendor)) {
                if (method.configValue().equalsIgnoreCase(config.getAuthenticationMethod())
                        && provider.equalsIgnoreCase(resolvedProviderOrNull(vendor, method))) return method;
            }
        }
        return authMethodForProvider(provider);
    }

    private static String resolvedProviderOrNull(String vendor, AuthMethod method) {
        try {
            return resolveProviderForAuth(vendor, method);
        } catch (IllegalArgumentException unavailable) {
            return null;
        }
    }

    /** An explicit billing choice overrides a previous URL before discovery and saving. */
    public static String baseUrlForAuth(String provider, AuthMethod method) {
        if (!"zai".equalsIgnoreCase(provider)) return null;
        return switch (method) {
            case API_KEY -> ZaiChatProvider.SUBSCRIPTION_BASE_URL;
            case API_KEY_CREDITS -> ZaiChatProvider.CREDITS_BASE_URL;
            default -> null;
        };
    }

    /**
     * Reuse the startup authentication flow for any provider/model selector.
     * This selects an existing managed credential, performs subscription OAuth
     * when needed, or saves a new API key in managed credential storage.
     */
    public static AuthenticationSelection authenticate(
            LineReader reader, String vendor, AuthMethod authMethod) {
        return authenticate(reader, vendor, authMethod, null);
    }

    public static AuthenticationSelection authenticate(
            LineReader reader, String vendor, AuthMethod authMethod,
            BiConsumer<String, List<String>> pageRenderer) {
        return interaction(reader, () -> authenticateStep(reader, vendor, authMethod, pageRenderer));
    }

    private static AuthenticationSelection authenticateStep(LineReader reader, String vendor, AuthMethod authMethod,
            BiConsumer<String, List<String>> pageRenderer) {
        if (vendor == null || vendor.isBlank() || authMethod == null) {
            return null;
        }
        final String provider;
        try {
            provider = resolveProviderForAuth(vendor, authMethod);
        } catch (IllegalArgumentException e) {
            System.err.println("  Authentication route unavailable: " + e.getMessage());
            return null;
        }
        if (authMethod == AuthMethod.NONE) {
            return new AuthenticationSelection(provider, authMethod, null);
        }
        // Code Assist's credentials are the Gemini logins; the named page signs into that store.
        if (isCliLoginRoute(vendor, authMethod) || isCodeAssistRoute(vendor, authMethod)) {
            return selectNamedCredential(reader, vendor, authMethod, pageRenderer, null, true);
        }
        if (authMethod == AuthMethod.NATIVE) {
            int exitCode = NativeCliAuth.login(provider);
            if (exitCode != 0) {
                System.err.println("  Native authentication failed for " + vendorLabel(vendor)
                        + " (exit code " + exitCode + ").");
                return null;
            }
            return new AuthenticationSelection(provider, authMethod, null);
        }
        StoredCredentialChoice stored = selectManagedCredential(reader, provider, authMethod, pageRenderer);
        if (stored == StoredCredentialChoice.CANCELLED) {
            return null;
        }

        // Adding another credential signs in anew instead of reusing the active one.
        OAuthProviderFlow.RequestAuth existing = stored == StoredCredentialChoice.ADD
                ? null : resolveExistingCredential(provider, authMethod);
        if (authMethod == AuthMethod.OAUTH) {
            if (existing != null && existing.oauth()) {
                System.out.println(GREEN + "  ✓ Using existing OAuth credential for "
                        + vendorLabel(vendor) + RESET);
                return new AuthenticationSelection(provider, authMethod, null);
            }
            return loginWithOAuth(reader, provider, pageRenderer)
                    ? new AuthenticationSelection(provider, authMethod, null)
                    : null;
        }

        if (existing != null && !existing.oauth()) {
            System.out.println(GREEN + "  ✓ Using existing managed/environment API key for "
                    + vendorLabel(vendor) + RESET);
            return new AuthenticationSelection(provider, authMethod, null);
        }
        String apiKey = promptApiKey(reader, provider);
        if (apiKey == null || apiKey.isBlank()) return null;
        try {
            // Authentication is reusable independently of which model is chosen
            // next (or whether model discovery/setup is subsequently cancelled).
            // A new API key must not overwrite an OAuth account for this provider.
            CredentialStore.create().putApiKey(provider, "api-key-" + java.util.UUID.randomUUID(), apiKey, true);
            return new AuthenticationSelection(provider, authMethod, null);
        } catch (IOException e) {
            System.err.println("  Could not save API key to managed credential storage: " + e.getMessage());
            return null;
        }
    }

    private static ProviderSelection selectStandardProvider(LineReader reader) {
        int selected = selectNumbered(reader, "Select Standard Chat Runtime:", standardRuntimeOptions());
        if (selected < 0) return null;

        StandardRuntime runtime = StandardRuntime.values()[selected];
        return switch (runtime) {
            case KOMPILE_LOCAL -> {
                System.out.println("  → " + GREEN
                        + "Kompile local model — first-party serving subprocess" + RESET);
                System.out.println();
                yield new ProviderSelection("kompile-local", "kompile-local", AuthMethod.NONE);
            }
            case BROWSER_WEBGPU -> {
                System.out.println("  → " + GREEN
                        + "Browser WebGPU — run local model directly in your web browser" + RESET);
                System.out.println();
                yield new ProviderSelection("browser-webgpu", "browser-webgpu", AuthMethod.NONE);
            }
            case KOMPILE_PEER -> {
                System.out.println("  → " + GREEN
                        + "Kompile peer model — local model hosted on a paired TLS peer" + RESET);
                System.out.println();
                yield new ProviderSelection("kompile-peer", "kompile-peer", AuthMethod.NONE);
            }
            case EXTERNAL_LOCAL -> selectExternalLocalProvider(reader);
            case DIRECT -> selectProvider(reader, directVendorOrder());
            case KOMPILE -> {
                System.out.println("  → " + GREEN + "Kompile instance" + RESET);
                System.out.println();
                yield new ProviderSelection("kompile", "kompile", AuthMethod.NONE);
            }
        };
    }

    private static ProviderSelection selectExternalLocalProvider(LineReader reader) {
        List<ChatProvider> localProviders = ChatProviderRegistry.localProviders();
        int selected = selectNumbered(reader, "Select External Local Endpoint:",
                externalLocalOptions());
        if (selected < 0) return null;
        if (selected < localProviders.size()) {
            ChatProvider provider = localProviders.get(selected);
            System.out.println("  → " + GREEN + provider.displayName() + RESET);
            System.out.println();
            return new ProviderSelection(provider.id(), provider.id(), AuthMethod.NONE);
        }
        System.out.println("  → " + GREEN + "OpenAI-compatible endpoint" + RESET);
        System.out.println();
        AuthMethod authMethod = selectAuthMethod(reader, "custom");
        return authMethod == null ? null
                : new ProviderSelection("custom", "custom", authMethod);
    }

    private static ProviderSelection selectProvider(LineReader reader, List<String> vendorKeys) {
        List<String> vendors = new ArrayList<>();
        for (String key : vendorKeys) {
            vendors.add(vendorLabel(key));
        }

        int selected = selectNumbered(reader, "Select LLM Vendor:", vendors);
        if (selected < 0) return null;

        String vendor = vendorKeys.get(selected);
        System.out.println("  → " + GREEN + vendorLabel(vendor) + RESET);
        System.out.println();

        AuthMethod authMethod = selectAuthMethod(reader, vendor);
        if (authMethod == null) return null;
        return new ProviderSelection(vendor, resolveProviderForAuth(vendor, authMethod), authMethod);
    }

    static AuthMethod selectAuthMethod(LineReader reader, String vendor) {
        List<AuthMethod> methods = authMethods(vendor);
        if (methods.isEmpty()) {
            throw new IllegalArgumentException("No authentication method is configured for " + vendor);
        }

        AuthMethod authMethod;
        if (methods.size() == 1) {
            authMethod = methods.get(0);
            System.out.println("  Authentication: " + GREEN
                    + authMethodLabel(vendor, authMethod) + RESET);
            System.out.println();
        } else {
            int selected = selectNumbered(reader, "Select Authentication:", authOptions(vendor));
            if (selected < 0) return null;
            authMethod = methods.get(selected);
            System.out.println("  → " + GREEN + authMethodLabel(vendor, authMethod) + RESET);
            System.out.println();
        }
        return authMethod;
    }

    private static List<AuthMethod> authMethods(String vendor) {
        if ("zai".equalsIgnoreCase(vendor)) {
            return List.of(AuthMethod.API_KEY, AuthMethod.API_KEY_CREDITS);
        }
        if ("custom".equalsIgnoreCase(vendor)) {
            return List.of(AuthMethod.NONE, AuthMethod.API_KEY);
        }
        if (ChatConfig.isClaudeCliNativeProvider(vendor)) {
            // One vendor, two auth routes (mirrors the OpenAI pattern):
            // OAuth / subscription through Claude Code and direct API-key HTTP.
            // The OAuth route passes the chat through to Claude Code, on a stored
            // setup token or Claude Code's own login.
            return List.of(AuthMethod.OAUTH, AuthMethod.API_KEY);
        }
        if (ChatConfig.isAgyCliNativeProvider(vendor)) {
            // One vendor, every route under it (mirrors the Anthropic pattern):
            // OAuth through the Antigravity CLI, on a stored Gemini credential or
            // agy's own login (its credential page offers both); the stored Google
            // login on Kompile's own loop (Code Assist); and direct API-key HTTP.
            return List.of(AuthMethod.OAUTH, AuthMethod.OAUTH_KOMPILE, AuthMethod.API_KEY);
        }
        if (NativeCliAuth.isSupported(vendor)) {
            // A native CLI agent (opencode) can also accept a Kompile-managed API
            // key: its turn transport can inject provider options per launch, and
            // a stored key survives new sessions without re-running the CLI's
            // interactive sign-in. A key Kompile already holds for OpenCode comes first
            // (its usage can be read per message); otherwise the CLI's own login does.
            List<AuthMethod> methods = new ArrayList<>(List.of(AuthMethod.NATIVE));
            if (supportsApiKey(vendor)) {
                boolean storedKeyFirst = "opencode".equalsIgnoreCase(vendor)
                        && ChatConfig.activeOpenCodeKeyName() != null;
                methods.add(storedKeyFirst ? 0 : methods.size(), AuthMethod.API_KEY);
            }
            return List.copyOf(methods);
        }
        List<AuthMethod> methods = new ArrayList<>();
        if (oauthProviderForVendor(vendor) != null) {
            methods.add(AuthMethod.OAUTH);
        }
        if (supportsApiKey(vendor)) {
            methods.add(AuthMethod.API_KEY);
        }
        if (methods.isEmpty() && ChatProviderRegistry.find(vendor) != null) {
            methods.add(AuthMethod.NONE);
        }
        return List.copyOf(methods);
    }

    private static String oauthProviderForVendor(String vendor) {
        if (vendor == null || vendor.isBlank()) {
            return null;
        }
        OAuthProviderRegistry registry = new OAuthProviderRegistry();
        return registry.oauthProviderForVendor(vendor).orElse(null);
    }

    private static boolean supportsApiKey(String vendor) {
        if ("custom".equalsIgnoreCase(vendor)) return true;
        return new OAuthProviderRegistry().supportsApiKey(vendor);
    }

    public static String vendorLabel(String vendor) {
        ChatProvider provider = ChatProviderRegistry.find(vendor);
        String label = provider != null
                ? provider.displayName()
                : new OAuthProviderRegistry().find(vendor)
                .map(OAuthProviderFlow::displayName)
                .orElseGet(() -> ChatProviderRegistry.label(vendor));
        AgentProvider agent = registryDefinition(vendor);
        if (agent != null && agent.getModelListCommand() != null
                && !agent.getModelListCommand().isEmpty()) {
            return label + " (requires installed '" + agent.getCommand() + "' CLI)";
        }
        return label;
    }

    public static String authMethodLabel(String vendor, AuthMethod authMethod) {
        if (authMethod == AuthMethod.OAUTH && ChatConfig.isAgyCliNativeProvider(vendor)) {
            // Gemini has two OAuth loops; say which one this is.
            return "OAuth / subscription sign-in via agy (Antigravity CLI)";
        }
        if (authMethod == AuthMethod.API_KEY) {
            ChatProvider provider = ChatProviderRegistry.find(vendor);
            String label = provider == null ? null : provider.apiKeyAuthLabel();
            if (label != null && !label.isBlank()) {
                return label;
            }
        }
        return authMethodLabel(authMethod);
    }

    public static String authMethodLabel(AuthMethod authMethod) {
        return switch (authMethod) {
            case OAUTH -> "OAuth / subscription sign-in";
            case API_KEY -> "API key";
            case API_KEY_CREDITS -> "API key (credits)";
            case NATIVE -> "Native CLI authentication (requires installed provider CLI)";
            case OAUTH_KOMPILE -> "OAuth / subscription sign-in, Kompile's own loop (Code Assist)";
            case NONE -> "None";
        };
    }

    // ── Model selection ─────────────────────────────────────────────────────

    /** No paid speed control is offered for an unsupported provider/model. */
    public static List<String> fastModeOptions(String provider, String model) {
        return ProviderFastModeCapabilities.forProvider(provider).supports(model)
                ? List.of("off", "on") : List.of();
    }

    /**
     * Ultracode is offered only where the provider documents it and the model's
     * effort options (live discovery first) include the level ultracode runs at.
     */
    public static List<String> ultracodeOptions(
            String provider, String model, ModelDiscovery.Result discovery) {
        ProviderUltracodeCapabilities capabilities = ProviderUltracodeCapabilities.forProvider(provider);
        if (!capabilities.declared()) return List.of();
        List<String> efforts = thinkingOptionsFromDiscovery(provider, model, discovery).stream()
                .map(ThinkingOption::value)
                .toList();
        return capabilities.supportsEffortOptions(efforts) ? List.of("off", "on") : List.of();
    }

    public static List<ThinkingOption> thinkingOptions(String provider, String model) {
        return thinkingOptionsFromDiscovery(provider, model, null);
    }

    public static List<ThinkingOption> thinkingOptions(
            String provider, String model, String transientApiKey, ChatConfig config) {
        return thinkingOptionsFromDiscovery(
                thinkingRoute(provider, config), model, modelDiscovery(provider, transientApiKey, config));
    }

    /** The configured route's capability key when {@code provider} is that config's provider. */
    private static String thinkingRoute(String provider, ChatConfig config) {
        return config != null && provider != null && provider.equalsIgnoreCase(config.getProvider())
                ? config.routeProvider() : provider;
    }

    /**
     * Resolve thinking choices from an already-fetched discovery result.
     * This overload is used by setup and the picker so metadata never causes a
     * second network request.
     */
    public static List<ThinkingOption> thinkingOptions(
            String provider,
            String model,
            String transientApiKey,
            ChatConfig config,
            ModelDiscovery.Result discovery) {
        return thinkingOptionsFromDiscovery(thinkingRoute(provider, config), model, discovery);
    }

    private static List<ThinkingOption> thinkingOptionsFromDiscovery(
            String provider, String model, ModelDiscovery.Result discovery) {
        return thinkingOptions(resolveThinkingCapabilities(provider, model, discovery));
    }

    private static ThinkingCapabilityProvider.ThinkingCapabilities resolveThinkingCapabilities(
            String provider, String model, ModelDiscovery.Result discovery) {
        if (provider == null || model == null || model.isBlank()) {
            return ThinkingCapabilityProvider.ThinkingCapabilities.none();
        }

        ChatProvider providerDescriptor = ChatProviderRegistry.find(provider);

        LiveModelDiscovery.Model liveModel = discovery == null ? null
                : discovery.models().stream()
                .filter(candidate -> candidate.id().equalsIgnoreCase(model.trim()))
                .findFirst()
                .orElse(null);
        if (liveModel == null) {
            liveModel = new LiveModelDiscovery.Model(model.trim(), List.of());
        }
        if (providerDescriptor == null) {
            // External local endpoints (custom, ollama, LM Studio, llama.cpp, vLLM, staging /v1)
            // have no static ServiceLoader ChatProvider, yet still carry live probed capabilities.
            return ProviderThinkingCapabilities.forProvider(provider).resolve(liveModel);
        }
        return providerDescriptor.thinkingCapabilityProvider().resolve(liveModel);
    }

    private static List<ThinkingOption> thinkingOptions(
            ThinkingCapabilityProvider.ThinkingCapabilities capabilities) {
        if (!capabilities.supported()) {
            return List.of();
        }

        List<ThinkingOption> options = new ArrayList<>();
        String defaultValue = capabilities.defaultValue();
        String defaultLabel = defaultValue == null || defaultValue.isBlank()
                ? "provider/model default (recommended)"
                : "provider/model default (" + defaultValue + ", recommended)";
        if (capabilities.documentedFallback()) {
            defaultLabel += " — " + capabilities.sourceIndicator();
        }
        options.add(new ThinkingOption("", defaultLabel));
        capabilities.options().forEach(option ->
                options.add(new ThinkingOption(option.value(), option.label())));
        return List.copyOf(options);
    }

    public static boolean supportsThinkingSelection(String provider, String model) {
        return thinkingOptions(provider, model).size() > 1;
    }

    public static boolean supportsThinkingSelection(
            String provider, String model, String transientApiKey, ChatConfig config) {
        return thinkingOptions(provider, model, transientApiKey, config).size() > 1;
    }

    public static boolean supportsThinkingSelection(
            String provider,
            String model,
            String transientApiKey,
            ChatConfig config,
            ModelDiscovery.Result discovery) {
        return thinkingOptions(provider, model, transientApiKey, config, discovery).size() > 1;
    }

    /**
     * Keep a previous wire value only when it is valid for the selected model.
     */
    public static String compatibleThinking(
            String provider,
            String model,
            String currentThinking,
            ModelDiscovery.Result discovery) {
        if (currentThinking == null || currentThinking.isBlank()) {
            return null;
        }
        return thinkingOptionsFromDiscovery(provider, model, discovery).stream()
                .map(ThinkingOption::value)
                .anyMatch(currentThinking::equals)
                ? currentThinking : null;
    }

    private static String selectThinking(
            LineReader reader,
            String provider,
            String model,
            String transientApiKey,
            ChatConfig config,
            ModelDiscovery.Result discovery) {
        List<ThinkingOption> options = thinkingOptions(
                provider, model, transientApiKey, config, discovery);
        if (options.size() <= 1) {
            return "";
        }
        ThinkingCapabilityProvider.ThinkingCapabilities capabilities =
                resolveThinkingCapabilities(provider, model, discovery);
        if (capabilities.documentedFallback()) {
            System.out.println("  " + YELLOW + capabilities.sourceIndicator() + RESET);
        }
        List<String> labels = options.stream().map(ThinkingOption::label).toList();
        int selected = selectNumbered(reader,
                "Select " + vendorLabel(provider) + " Thinking Variant:", labels);
        if (selected < 0) return null;

        String effort = options.get(selected).value();
        System.out.println("  → " + GREEN
                + (effort.isBlank() ? options.get(selected).label() : effort) + RESET);
        System.out.println();
        return effort;
    }

    private static ModelSelection selectModel(LineReader reader, String provider) {
        return selectModel(reader, provider, null, null);
    }

    static ModelSelection selectModel(
            LineReader reader, String provider, String transientApiKey, ChatConfig config) {
        return interaction(reader, () -> selectModelStep(reader, provider, transientApiKey, config));
    }

    private static ModelSelection selectModelStep(
            LineReader reader, String provider, String transientApiKey, ChatConfig config) {
        ModelDiscovery.Result discovery = modelDiscovery(provider, transientApiKey, config);
        if (ModelCatalogSelection.authenticationBlocked(discovery)) {
            System.err.println("  " + ModelCatalogSelection.authenticationNotice(discovery, provider));
            return null;
        }
        List<String> models = modelIds(provider, discovery);
        // With no models the line below carries the message; printing it here too doubled it.
        if (!models.isEmpty() && !discovery.message().isBlank()) {
            System.err.println("  " + discovery.message());
        }
        if (models.isEmpty()) {
            System.err.println("  Model discovery for " + vendorLabel(provider)
                    + " returned " + discovery.status().name().toLowerCase().replace('_', ' ')
                    + (discovery.message().isBlank() ? "." : ": " + discovery.message()));

            // A transport failure must not collapse setup into a blind manual
            // id prompt when a last known good catalog exists.
            ModelCatalogSelection.CatalogList fallback =
                    ModelCatalogSelection.listForPicker(discovery, provider);
            if (!fallback.models().isEmpty()) {
                System.out.println(YELLOW + "  " + fallback.banner() + RESET);
                int selected = selectNumbered(
                        reader, "Select Model (last known good):", fallback.models());
                if (selected >= 0) {
                    String model = fallback.models().get(selected);
                    System.out.println("  → " + GREEN + model + RESET);
                    System.out.println();
                    return new ModelSelection(model, discovery);
                }
            }

            if ("kompile-local".equals(provider)) {
                return selectKompileLocalModelAction(reader, discovery);
            }

            String manual = promptManual(reader, "  Enter model id manually (blank to cancel): ");
            if (manual != null) {
                manual = ModelCatalogSelection.resolvePickerInput(manual, List.of());
                if (manual == null) {
                    System.err.println("  No numbered models are available. Enter a model ID after resolving discovery.");
                    return null;
                }
            }
            if (manual != null) {
                System.out.println("  → " + GREEN + manual + RESET);
                System.out.println();
            }
            return new ModelSelection(manual, discovery);
        }

        if ("kompile-local".equals(provider)) {
            return selectKompileLocalModel(reader, discovery, models);
        }

        int selected = selectNumbered(reader, "Select Model:", models);
        if (selected < 0) return null;

        String model = models.get(selected);
        System.out.println("  → " + GREEN + model + RESET);
        System.out.println();
        return new ModelSelection(model, discovery);
    }

    /**
     * kompile-local picker: the installed inventory plus the same acquisition
     * options the kompile-chat-local clients expose — download from HuggingFace
     * or point at a local model file/directory.
     */
    private static ModelSelection selectKompileLocalModel(
            LineReader reader, ModelDiscovery.Result discovery, List<String> models) {
        List<String> options = new java.util.ArrayList<>(models);
        options.add(KompileLocalModels.DOWNLOAD_ACTION);
        options.add(KompileLocalModels.LOCAL_PATH_ACTION);
        int selected = selectNumbered(reader, "Select Model:", options);
        if (selected < 0) return null;
        if (selected >= models.size()) {
            return selected == models.size()
                    ? downloadKompileLocalModel(reader, discovery)
                    : localPathKompileLocalModel(reader, discovery);
        }
        String model = models.get(selected);
        System.out.println("  → " + GREEN + model + RESET);
        System.out.println();
        return new ModelSelection(model, discovery);
    }

    /** Empty-inventory path: same two acquisition options, no installed list. */
    private static ModelSelection selectKompileLocalModelAction(
            LineReader reader, ModelDiscovery.Result discovery) {
        List<String> options = List.of(
                KompileLocalModels.DOWNLOAD_ACTION,
                KompileLocalModels.LOCAL_PATH_ACTION);
        int selected = selectNumbered(reader, "Select Model:", options);
        if (selected < 0) return null;
        return selected == 0
                ? downloadKompileLocalModel(reader, discovery)
                : localPathKompileLocalModel(reader, discovery);
    }

    private static ModelSelection downloadKompileLocalModel(
            LineReader reader, ModelDiscovery.Result discovery) {
        String repository = promptManual(reader,
                "  HuggingFace repository (owner/model, blank to cancel): ");
        if (repository == null) return null;
        if (!KompileLocalModels.isHuggingFaceRepoId(repository)) {
            System.err.println("  Not a HuggingFace repository id: " + repository);
            return null;
        }
        String revision = promptManual(reader, "  Revision (Enter for main): ");
        try {
            KompileLocalModels.downloadFromHuggingFace(repository, revision, null,
                    message -> System.err.println("  " + message));
        } catch (Exception e) {
            System.err.println("  Download failed: " + e.getMessage());
            return null;
        }
        System.out.println("  → " + GREEN + repository + RESET);
        System.out.println();
        return new ModelSelection(repository, discovery);
    }

    private static ModelSelection localPathKompileLocalModel(
            LineReader reader, ModelDiscovery.Result discovery) {
        String path = promptManual(reader,
                "  Model file or directory (blank to cancel): ");
        if (path == null) return null;
        java.nio.file.Path expanded = java.nio.file.Path.of(
                path.startsWith("~")
                        ? System.getProperty("user.home") + path.substring(1)
                        : path).toAbsolutePath().normalize();
        if (!java.nio.file.Files.exists(expanded)) {
            System.err.println("  Model path does not exist: " + expanded);
            return null;
        }
        // The absolute path is the selection: resolveModel treats values
        // containing a separator as filesystem paths and stages GGUF sources.
        System.out.println("  → " + GREEN + expanded + RESET);
        System.out.println();
        return new ModelSelection(expanded.toString(), discovery);
    }

    // ── Manual text prompt ──────────────────────────────────────────────────

    private static String promptManual(LineReader reader, String promptText) {
        try {
            String input = reader.readLine(promptText);
            if (input == null || input.trim().isEmpty()) return null;
            return input.trim();
        } catch (NavigationRequested e) {
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Yes/No prompt. Returns {@code defaultYes} when the user just presses Enter.
     */
    private static boolean promptYesNo(LineReader reader, String question, boolean defaultYes) {
        String suffix = defaultYes ? " [Y/n]: " : " [y/N]: ";
        String input = promptManual(reader, "  " + question + suffix);
        if (input == null || input.isBlank()) return defaultYes;
        return input.trim().toLowerCase().startsWith("y");
    }

    // ── API key prompt ──────────────────────────────────────────────────────

    private enum StoredCredentialChoice { CANCELLED, USE_EXISTING, ADD }

    private static StoredCredentialChoice selectManagedCredential(
            LineReader reader,
            String provider,
            AuthMethod authMethod,
            BiConsumer<String, List<String>> pageRenderer) {
        try {
            CredentialStore store = CredentialStore.create();
            List<CredentialStore.CredentialInfo> allCredentials = CredentialMenu.unexpired(store.list(provider));
            List<CredentialStore.CredentialInfo> credentials = new ArrayList<>(
                    compatibleCredentials(allCredentials, authMethod));
            if (authMethod == AuthMethod.OAUTH
                    && "openai-codex".equalsIgnoreCase(provider)) {
                allCredentials.stream()
                        .filter(info -> ManagedCredential.API_KEY.equals(info.type()))
                        .filter(info -> isLegacyOpenAiCodexCredential(store, provider, info))
                        .forEach(credentials::add);
            }
            if (credentials.isEmpty()) {
                // Nothing stored to choose: an API-key route asks for the key (offering an
                // environment key) as the session flow does, never reusing one unasked.
                return authMethod == AuthMethod.OAUTH
                        ? StoredCredentialChoice.USE_EXISTING : StoredCredentialChoice.ADD;
            }
            List<String> labels = new ArrayList<>(credentials.stream()
                    .map(info -> info.credentialName() + " — "
                            + (isLegacyOpenAiCodexCredential(store, provider, info)
                            ? ManagedCredential.OAUTH
                            : info.type())
                            + (info.identity() == null ? "" : " — " + info.identity())
                            + " (" + info.status() + ")")
                    .toList());
            labels.add("Sign in / add another credential");
            String prompt = authMethod == AuthMethod.OAUTH
                    ? "Select Subscription:"
                    : "Select Stored Credential:";
            int selected = CredentialMenu.select(reader, prompt, labels,
                    CredentialMenu.defaultIndex(store, provider, credentials), pageRenderer);
            if (selected < 0) {
                return StoredCredentialChoice.CANCELLED;
            }
            if (selected == credentials.size()) {
                return StoredCredentialChoice.ADD;
            }
            CredentialStore.CredentialInfo selectedCredential = credentials.get(selected);
            String credentialName = selectedCredential.credentialName();
            if (selectedCredential.active()) {
                store.recordUsed(provider, credentialName);
                return StoredCredentialChoice.USE_EXISTING;
            }
            if (!store.switchCredential(provider, credentialName)) {
                System.err.println("  Could not switch to credential '" + credentialName + "'.");
                return StoredCredentialChoice.CANCELLED;
            }
            System.out.println(GREEN + "  ✓ Using credential '" + credentialName
                    + "' for " + provider + RESET);
            return StoredCredentialChoice.USE_EXISTING;
        } catch (IOException e) {
            System.err.println("  Could not read managed credentials: " + e.getMessage());
            return StoredCredentialChoice.CANCELLED;
        }
    }

    private static boolean isLegacyOpenAiCodexCredential(
            CredentialStore store,
            String provider,
            CredentialStore.CredentialInfo info) {
        if (!"openai-codex".equalsIgnoreCase(provider)
                || !ManagedCredential.API_KEY.equals(info.type())) {
            return false;
        }
        try {
            return OAuthCredentialManager.isLegacyOpenAiCodexApiKey(
                    provider,
                    store.read(provider, info.credentialName()));
        } catch (IOException e) {
            return false;
        }
    }

    static List<CredentialStore.CredentialInfo> compatibleCredentials(
            List<CredentialStore.CredentialInfo> credentials,
            AuthMethod authMethod) {
        String requiredType = authMethod == AuthMethod.OAUTH
                ? ManagedCredential.OAUTH
                : ManagedCredential.API_KEY;
        return credentials.stream()
                .filter(info -> requiredType.equals(info.type()))
                .toList();
    }

    private static OAuthProviderFlow.RequestAuth resolveExistingCredential(String provider, AuthMethod method) {
        ChatConfig probe = new ChatConfig(provider, null, "credential-probe", null);
        probe.setAuthenticationScope("global");
        probe.setAuthenticationMethod(method.configValue());
        try {
            return probe.resolveRequestAuth();
        } catch (ChatConfig.AuthenticationException e) {
            System.err.println("  " + e.getMessage());
            return null; // Setup can recover through an explicit new login.
        }
    }

    private static boolean loginWithOAuth(LineReader reader, String provider,
            BiConsumer<String, List<String>> pageRenderer) {
        try {
            String loginMethod = oauthLoginMethod(reader, provider, pageRenderer);
            if (loginMethod == null) return false;
            OAuthCredentialManager.create().login(
                    provider,
                    new OAuthProviderFlow.LoginOptions(loginMethod, false, null, null),
                    new WizardOAuthInteraction(reader));
            System.out.println(GREEN + "  ✓ OAuth credential saved for " + provider + RESET);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("  OAuth login was interrupted.");
            return false;
        } catch (Exception e) {
            System.err.println("  OAuth login failed: " + e.getMessage());
            return false;
        }
    }

    private static String promptApiKey(LineReader reader, String provider) {
        return promptApiKey(reader, provider, System::getenv);
    }

    static String promptApiKey(LineReader reader, String provider,
                               java.util.function.Function<String, String> environment) {
        String envVar = getEnvVarName(provider);
        String envValue = envVar != null ? environment.apply(envVar) : null;

        if (envValue != null && !envValue.isBlank()) {
            String masked = maskKey(envValue);
            System.out.println("  Found " + envVar + " in environment: " + DIM + masked + RESET);
            String use;
            try {
                // Unlike a free-text value, blank input here means yes, not cancel.
                use = reader.readLine("  Use this key? [Y/n]: ");
            } catch (org.jline.reader.UserInterruptException | org.jline.reader.EndOfFileException e) {
                return null;
            }
            if (use == null) return null;
            if (use.isBlank() || use.trim().toLowerCase(java.util.Locale.ROOT).startsWith("y")) {
                return envValue;
            }
        }

        System.out.println(BOLD + "  Enter API Key:" + RESET);
        if (envVar != null) {
            System.out.println("  " + DIM + "(or set " + envVar + " environment variable)" + RESET);
        }
        if ("opencode".equalsIgnoreCase(provider)) {
            // OpenCode's two gateway routes share one key but two wallets: the
            // key proves nothing about which plan pays an `opencode/` model.
            System.out.println("  " + DIM
                    + "Note: an OpenCode Go subscription pays only for `opencode-go/<model>` models;"
                    + " `opencode/<model>` models bill the Console credit balance." + RESET);
        }

        return promptManual(reader, "  API key: ");
    }

    // ── Base URL prompt ─────────────────────────────────────────────────────

    static String valueOrDefault(String value, String defaultValue) {
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }

    private static String promptWithDefault(LineReader reader, String promptText, String defaultValue) {
        try {
            return valueOrDefault(reader.readLine(promptText), defaultValue);
        } catch (NavigationRequested e) {
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    /** Providers with no endpoint of their own: the user supplies the OpenAI-compatible URL. */
    static boolean requiresBaseUrl(String provider) {
        return "custom".equalsIgnoreCase(provider);
    }

    /**
     * Providers whose transport carries an API key as per-launch provider options
     * rather than a request header. The key resolves from Kompile's credential
     * store exactly like a header provider's; the transport decides how it rides.
     */
    static boolean supportsApiKeyThroughOptions(String provider) {
        return "opencode".equalsIgnoreCase(provider);
    }

    public static String promptBaseUrl(LineReader reader, String provider) {
        String defaultUrl = ChatConfig.getDefaultBaseUrl(provider);

        if ("kompile-local".equals(provider) || "kompile-peer".equals(provider)
                || ai.kompile.cli.main.sync.PeerModelClient.isPeerScopedProvider(provider)) {
            // Local serving binds a private loopback endpoint; peer serving tunnels over pinned mTLS.
            return null;
        }

        if ("kompile".equals(provider)) {
            System.out.println();
            System.out.println(BOLD + "  Kompile App URL:" + RESET);
            System.out.println("  Default: " + DIM + defaultUrl + RESET);
            System.out.println("  " + DIM + "(The CLI will connect via MCP SSE to this instance)" + RESET);
            return promptWithDefault(reader, "  URL (Enter to use default): ", defaultUrl);
        }

        if ("custom".equals(provider)) {
            System.out.println(BOLD + "  Enter Base URL:" + RESET);
            System.out.println("  " + DIM + "(OpenAI-compatible Chat Completions endpoint)" + RESET);
            String url = promptManual(reader, "  Base URL: ");
            if (url == null || url.isBlank()) return null;
            return url.trim();
        }

        return null;
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private static String getEnvVarName(String provider) {
        return ChatProviderRegistry.environmentVariable(provider);
    }

    private static String maskKey(String key) {
        if (key == null || key.length() <= 8) return "****";
        return key.substring(0, 4) + "..." + key.substring(key.length() - 4);
    }

    private static final class WizardOAuthInteraction implements OAuthProviderFlow.Interaction {
        private final LineReader reader;

        private WizardOAuthInteraction(LineReader reader) {
            this.reader = reader;
        }

        @Override
        public void info(String message) {
            System.out.println("  " + message);
        }

        @Override
        public void authorizationUrl(URI url, String instructions) {
            System.out.println("  " + instructions);
            OAuthUrlDisplay.print(url, null, reader.getTerminal());
        }

        @Override
        public void deviceCode(
                String userCode,
                URI verificationUri,
                Integer intervalSeconds,
                Integer expiresInSeconds) {
            System.out.println("  Open " + verificationUri);
            System.out.println("  Enter device code: " + userCode);
        }

        @Override
        public String prompt(String message) throws IOException {
            try {
                return reader.readLine("  " + message + " ");
            } catch (NavigationRequested e) {
                throw e;
            } catch (RuntimeException e) {
                throw new IOException("Could not read OAuth input", e);
            }
        }

        @Override
        public String secret(String message) throws IOException {
            try {
                return reader.readLine("  " + message + " ", '*');
            } catch (NavigationRequested e) {
                throw e;
            } catch (RuntimeException e) {
                throw new IOException("Could not read OAuth input", e);
            }
        }

        @Override
        public <T> T withTerminal(OAuthProviderFlow.TerminalTask<T> task) throws IOException, InterruptedException {
            return TerminalHandoff.run(reader.getTerminal(), task);
        }
    }
}
