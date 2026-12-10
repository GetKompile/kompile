/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.channel.ChannelAuthCommand;
import ai.kompile.cli.main.auth.source.AuthSourceCommand;
import ai.kompile.cli.main.auth.oauth.CopilotClientIdResolver;
import ai.kompile.cli.main.auth.oauth.GeminiClientIdResolver;
import ai.kompile.cli.main.auth.oauth.GeminiCodeAssistOAuthFlow;
import ai.kompile.cli.main.auth.oauth.GitHubCopilotOAuthFlow;
import ai.kompile.cli.main.auth.oauth.OAuthClientSettings;
import ai.kompile.cli.main.auth.oauth.OAuthCredentialManager;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.auth.oauth.OAuthUrlDisplay;
import ai.kompile.cli.main.chat.config.ChatConfig;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;

/**
 * Manage provider credentials used by the Kompile-managed CLI.
 */
@Command(name = "auth",
        mixinStandardHelpOptions = true,
        description = "Manage provider credentials for the Kompile CLI.",
        subcommands = {
                CommandLine.HelpCommand.class,
                ChannelAuthCommand.class,
                AuthSourceCommand.class,
                AuthCommand.LoginCommand.class,
                AuthCommand.SwitchCommand.class,
                AuthCommand.LogoutCommand.class,
                AuthCommand.ListCommand.class,
                AuthCommand.ClientCommand.class
        })
public class AuthCommand implements Callable<Integer> {
    @Option(names = "--web-status", hidden = true,
            description = "Emit structured JSON authentication status for web harness clients.")
    boolean webStatus;

    @Option(names = "--web-action", hidden = true,
            description = "Execute one structured JSON auth mutation from stdin for web harness clients.")
    boolean webAction;

    @Option(names = "--web-login", hidden = true,
            description = "Run an interactive NDJSON login session over stdio for web harness clients.")
    boolean webLogin;

    @Option(names = "--web-worker", hidden = true,
            description = "Run a persistent pre-warmed NDJSON auth worker over stdio for web harness clients.")
    boolean webWorker;

    @Override
    public Integer call() {
        if (webStatus) {
            return WebAuthBridge.runWebStatus();
        }
        if (webAction) {
            return WebAuthBridge.runWebAction();
        }
        if (webLogin) {
            return WebAuthBridge.runWebLogin();
        }
        if (webWorker) {
            return WebAuthBridge.runWebWorker();
        }
        new CommandLine(this).usage(System.out);
        return 0;
    }

    @Command(name = "login", mixinStandardHelpOptions = true,
            description = "Store an API key or complete a provider OAuth login.")
    public static class LoginCommand implements Callable<Integer> {
        @Parameters(index = "0", arity = "0..1", paramLabel = "PROVIDER",
                description = "Provider id, for example openai or anthropic.")
        String providerId;

        @Option(names = {"--name", "--credential"}, paramLabel = "NAME",
                description = "Name for this credential (for example personal or work).")
        String credentialName;

        @Option(names = "--no-switch",
                description = "Store a named credential without making it active or updating open chats.")
        boolean noSwitch;

        @Option(names = "--stdin",
                description = "Read the API key from one line on standard input.")
        boolean stdin;

        @Option(names = "--from-env", paramLabel = "NAME",
                description = "Store a reference to an existing environment variable.")
        String environmentName;

        @Option(names = "--oauth",
                description = "Use the provider's subscription OAuth flow instead of an API key.")
        boolean oauth;

        @Option(names = "--method", paramLabel = "METHOD",
                description = "OAuth method: browser or device; for anthropic, setup-token or manual "
                        + "(provider-dependent).")
        String oauthMethod;

        @Option(names = "--manual",
                description = "Do not wait for a loopback callback; paste the final redirect URL/code.")
        boolean manual;

        @Option(names = "--enterprise", paramLabel = "DOMAIN",
                description = "GitHub Enterprise domain for the Copilot device flow.")
        String enterpriseDomain;

        @Option(names = "--gateway", paramLabel = "URL",
                description = "Radius gateway URL (defaults to the built-in Radius gateway).")
        String gateway;

        @Override
        public Integer call() throws Exception {
            if (noSwitch && (credentialName == null || credentialName.isBlank())) {
                System.err.println("--no-switch requires --name so an existing active credential is preserved.");
                return 2;
            }
            CredentialStore store = CredentialStore.create();
            OAuthProviderRegistry registry = new OAuthProviderRegistry();
            OAuthCredentialManager manager = new OAuthCredentialManager(store, registry);
            AuthWizard wizard = null;
            OAuthProviderFlow.Interaction interaction = new ConsoleOAuthInteraction();
            String storedValue = null;
            boolean activate = !noSwitch;
            boolean useOAuth;
            boolean nativeAuth;

            if (providerId == null) {
                if (stdin || environmentName != null || oauth || oauthMethod != null
                        || manual || enterpriseDomain != null || gateway != null
                        || credentialName != null || noSwitch) {
                    System.err.println("PROVIDER is required when login options are supplied.");
                    return 2;
                }
                try {
                    wizard = AuthWizard.open();
                    AuthWizard.LoginRequest request = wizard.promptForLogin(registry, store);
                    if (request == null) {
                        System.out.println("Login cancelled.");
                        return 0;
                    }
                    providerId = request.providerId();
                    credentialName = request.credentialName();
                    nativeAuth = request.kind() == AuthWizard.LoginKind.NATIVE;
                    useOAuth = request.kind() == AuthWizard.LoginKind.OAUTH;
                    storedValue = request.storedValue();
                    oauthMethod = request.oauthMethod();
                    activate = request.activate();
                    interaction = wizard.oauthInteraction();
                } catch (IOException e) {
                    System.err.println("Could not start login wizard: " + e.getMessage());
                    return 1;
                }
            } else {
                nativeAuth = NativeCliAuth.isSupported(providerId);
                if (nativeAuth) {
                    if (credentialName != null || noSwitch || stdin || environmentName != null
                            || oauth || oauthMethod != null || manual
                            || enterpriseDomain != null || gateway != null) {
                        System.err.println("Native agent auth owns credential names and OAuth/API selection; "
                                + "run the native login without Kompile credential options.");
                        return 2;
                    }
                    useOAuth = false;
                } else {
                    useOAuth = oauth || registry.isOAuthOnly(providerId);
                }
            }

            // Anthropic OAuth resolves to the claude-code setup-token flow, which
            // stores a long-lived token for the Claude Code route.
            if (useOAuth) {
                providerId = oauthCredentialProviderId(registry, providerId);
                ensureClientRegistration(registry, providerId);
            }

            try {
                if (nativeAuth) {
                    return NativeCliAuth.login(providerId);
                }
                return useOAuth
                        ? loginOAuth(manager, store, interaction, activate)
                        : loginApiKey(store, storedValue, activate);
            } finally {
                if (wizard != null) {
                    wizard.close();
                }
            }
        }

        static String oauthCredentialProviderId(
                OAuthProviderRegistry registry,
                String requestedProviderId) {
            return registry.oauthProviderForVendor(requestedProviderId)
                    .orElse(requestedProviderId);
        }

        /**
         * Interactive, no-environment-variable path for app registrations: when a flow
         * needs a client id/secret and neither the local store nor the environment has
         * one, prompt once on a console (secret masked) and persist to the
         * oauth-clients store so subsequent logins and local crawls resolve silently.
         */
        static void ensureClientRegistration(
                OAuthProviderRegistry registry, String providerId) {
            ensureClientRegistration(registry, providerId, null, OAuthClientSettings.create());
        }

        static void ensureClientRegistration(
                OAuthProviderRegistry registry,
                String providerId,
                OAuthProviderFlow.Interaction interaction,
                OAuthClientSettings settings) {
            OAuthProviderFlow flow = registry.find(providerId).orElse(null);
            if (flow == null) {
                return;
            }
            OAuthClientSettings effectiveSettings = settings != null ? settings : OAuthClientSettings.create();
            ClientRequirement requirement = ClientRequirement.forProvider(providerId);
            if (requirement == ClientRequirement.NONE || requirement.satisfied(providerId, effectiveSettings)) {
                return;
            }
            // GitHub Copilot's client id is resolved at run time (the store, the
            // environment, or GitHub's own published client — see
            // CopilotClientIdResolver): pre-resolve and cache it here so the wizard
            // never prompts for an id the automation can fetch, and only falls back
            // to the prompt when every automatic source is unavailable.
            if ("github-copilot".equals(providerId)
                    && CopilotClientIdResolver.preResolveForCommand(
                            GitHubCopilotOAuthFlow.PROVIDER_ID,
                            GitHubCopilotOAuthFlow.CLIENT_ID_ENV)) {
                return;
            }
            // Gemini's Code Assist registration rides the same fetch pattern as the
            // public clients (the store, the environment, then gemini-cli's own
            // published registration — see GeminiClientIdResolver): pre-resolve and
            // cache it so the wizard never prompts for a pair the resolution can
            // pull, and only falls back to the prompt when no automatic source is
            // reachable.
            if ("gemini".equals(providerId)
                    && GeminiClientIdResolver.preResolveForCommand(
                            GeminiCodeAssistOAuthFlow.PROVIDER_ID,
                            GeminiCodeAssistOAuthFlow.CLIENT_ID_ENV,
                            GeminiCodeAssistOAuthFlow.CLIENT_SECRET_ENV)) {
                return;
            }
            if (interaction != null) {
                try {
                    interaction.info("Provider '" + providerId + "' needs its OAuth application registration once. "
                            + requirement.setupHintFor(providerId));
                    String clientId = requirement.clientId()
                            ? trimToNull(interaction.prompt("OAuth Client ID for " + providerId + ": "))
                            : null;
                    String clientSecret = requirement.clientSecret()
                            ? trimToNull(interaction.secret("OAuth Client Secret for " + providerId + ": "))
                            : null;
                    String tenantId = requirement.tenantId()
                            ? trimToNull(interaction.prompt("Azure Tenant ID for " + providerId + " (leave blank for common): "))
                            : null;
                    if (clientId == null && clientSecret == null) {
                        return;
                    }
                    effectiveSettings.put(providerId, new OAuthClientSettings.ClientCredentials(
                            clientId, clientSecret, tenantId));
                    interaction.info("Saved OAuth client registration for " + providerId + ".");
                } catch (IOException persisted) {
                    if ("Cancelled by user".equals(persisted.getMessage())) {
                        throw new IllegalStateException("Cancelled by user", persisted);
                    }
                    interaction.info("Could not persist the client registration: " + persisted.getMessage());
                }
                return;
            }
            Console console = System.console();
            if (console == null) {
                return; // non-interactive: keep the flow's own actionable error
            }
            try {
                System.out.println("Provider '" + providerId + "' needs its OAuth application "
                        + "registration once. " + requirement.setupHintFor(providerId));
                String clientId = requirement.clientId()
                        ? readLine(console, "Client id: ") : null;
                String clientSecret = requirement.clientSecret()
                        ? new String(console.readPassword("Client secret: ")) : null;
                String tenantId = requirement.tenantId()
                        ? readLine(console, "Tenant id [common]: ") : null;
                if ((clientId == null || clientId.isBlank())
                        && (clientSecret == null || clientSecret.isBlank())) {
                    return; // nothing supplied: the flow will report exactly what is missing
                }
                effectiveSettings.put(providerId, new OAuthClientSettings.ClientCredentials(
                        clientId, clientSecret, tenantId));
                System.out.println("Saved client registration for " + providerId
                        + " to " + effectiveSettings.getSettingsPath());
            } catch (IOException persisted) {
                System.err.println("Could not persist the client registration: "
                        + persisted.getMessage());
            }
        }

        private static String trimToNull(String value) {
            return value == null || value.isBlank() ? null : value.trim();
        }

        private static String readLine(Console console, String prompt) {
            String value = console.readLine(prompt);
            return value == null ? null : value.trim();
        }

        /** Which registration fields each provider needs, plus setup guidance. */
        public enum ClientRequirement {
            NONE,
            CLIENT_ID,
            PUBLIC_CLIENT_ID,
            CLIENT_ID_SECRET,
            CLIENT_ID_SECRET_TENANT;

            public static ClientRequirement forProvider(String providerId) {
                return switch (providerId) {
                    case "google" -> CLIENT_ID_SECRET;
                    case "microsoft" -> CLIENT_ID_SECRET_TENANT;
                    case "notion", "reddit", "atlassian", "slack", "gemini" -> CLIENT_ID_SECRET;
                    case "github-copilot", "xai", "radius" -> PUBLIC_CLIENT_ID;
                    default -> NONE;
                };
            }

            public boolean clientId() {
                return this != NONE;
            }

            public boolean clientSecret() {
                return this == CLIENT_ID_SECRET
                        || this == CLIENT_ID_SECRET_TENANT;
            }

            public boolean tenantId() {
                return this == CLIENT_ID_SECRET_TENANT;
            }

            public boolean satisfied(String providerId) {
                return satisfied(providerId, OAuthClientSettings.create());
            }

            public boolean satisfied(String providerId, OAuthClientSettings settings) {
                return !"none".equals(source(providerId, settings));
            }

            public String source(String providerId, OAuthClientSettings settings) {
                if (this == NONE) {
                    return "none";
                }
                try {
                    OAuthClientSettings effective = settings != null ? settings : OAuthClientSettings.create();
                    OAuthClientSettings.ClientCredentials stored = effective.read(providerId);
                    if (stored != null
                            && ((clientId() && stored.clientId() != null)
                            || (clientSecret() && stored.clientSecret() != null))) {
                        return "store";
                    }
                } catch (IOException unreadable) {
                    // fall through to environment check
                }
                String envVar = envVarForClientId(providerId);
                return envVar != null && envSet(envVar) ? "env" : "none";
            }

            public static String envVarForClientId(String providerId) {
                return switch (providerId) {
                    case "google" -> "KOMPILE_GOOGLE_CLIENT_ID";
                    case "microsoft" -> "KOMPILE_MICROSOFT_CLIENT_ID";
                    case "notion" -> "KOMPILE_NOTION_CLIENT_ID";
                    case "reddit" -> "KOMPILE_REDDIT_CLIENT_ID";
                    case "atlassian" -> "KOMPILE_ATLASSIAN_CLIENT_ID";
                    case "slack" -> "KOMPILE_SLACK_CLIENT_ID";
                    case "gemini" -> "KOMPILE_GEMINI_CLIENT_ID";
                    case "github-copilot" -> "KOMPILE_GITHUB_COPILOT_CLIENT_ID";
                    case "openai-codex" -> "KOMPILE_OPENAI_CODEX_CLIENT_ID";
                    case "xai" -> "KOMPILE_XAI_CLIENT_ID";
                    case "radius" -> "KOMPILE_RADIUS_CLIENT_ID";
                    default -> null;
                };
            }

            public static String redirectUriFor(String providerId) {
                if (providerId == null) {
                    return null;
                }
                return switch (providerId) {
                    case "notion" -> envOrDefault("KOMPILE_NOTION_REDIRECT_URI", "http://127.0.0.1:1456/oauth/callback");
                    case "reddit" -> envOrDefault("KOMPILE_REDDIT_REDIRECT_URI", "http://127.0.0.1:1456/oauth/callback");
                    case "atlassian" -> envOrDefault("KOMPILE_ATLASSIAN_REDIRECT_URI", "http://127.0.0.1:1456/oauth/callback");
                    case "slack" -> envOrDefault("KOMPILE_SLACK_REDIRECT_URI", "http://127.0.0.1:1456/oauth/callback");
                    case "google", "microsoft" -> "http://127.0.0.1 (loopback)";
                    default -> null;
                };
            }

            public String setupHintFor(String providerId) {
                if ("google".equalsIgnoreCase(providerId)) {
                    return "Create a Google Cloud 'Desktop app' OAuth client (Client ID + Client Secret)."
                            + " Loopback redirect http://127.0.0.1 is allowed automatically."
                            + " Docs: https://developers.google.com/identity/protocols/oauth2";
                }
                return setupHint();
            }

            public String setupHint() {
                return switch (this) {
                    case CLIENT_ID -> "Create a Google Cloud 'Desktop app' OAuth client."
                            + " Docs: https://developers.google.com/identity/protocols/oauth2";
                    case PUBLIC_CLIENT_ID -> "Enter the OAuth client id this provider issues for"
                            + " its CLI/device login (no secret).";
                    case CLIENT_ID_SECRET -> "Create the provider's OAuth app/integration"
                            + " with redirect URI http://127.0.0.1:1456/oauth/callback.";
                    case CLIENT_ID_SECRET_TENANT -> "Register an Azure 'Public client/native'"
                            + " app; enable 'Allow public client flows'.";
                    default -> "";
                };
            }

            private static String envOrDefault(String envVar, String fallback) {
                String value = System.getenv(envVar);
                return value == null || value.isBlank() ? fallback : value.trim();
            }

            private static boolean envSet(String name) {
                String value = System.getenv(name);
                return value != null && !value.isBlank();
            }
        }

        private Integer loginOAuth(
                OAuthCredentialManager manager,
                CredentialStore store,
                OAuthProviderFlow.Interaction interaction,
                boolean activate) {
            if (stdin || environmentName != null) {
                System.err.println("--stdin and --from-env apply only to API-key login.");
                return 2;
            }
            try {
                OAuthProviderFlow.LoginOptions options = new OAuthProviderFlow.LoginOptions(
                        oauthMethod,
                        manual,
                        enterpriseDomain,
                        gateway);
                ManagedCredential credential = manager.login(
                        providerId,
                        credentialName,
                        activate,
                        options,
                        interaction);
                String savedName = store.credentialName(providerId, credential);
                if (activate) store.switchCredential(providerId, savedName, true);
                boolean active = savedName.equals(store.activeCredentialName(providerId));
                System.out.println("Saved " + credential.getType() + " credential for "
                        + providerId + " as '" + savedName + "'"
                        + (active ? " (active)" : "") + " to " + store.getAuthPath());
                return 0;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                System.err.println("OAuth login was interrupted.");
                return 130;
            } catch (Exception e) {
                System.err.println("OAuth login failed: " + e.getMessage());
                return 1;
            }
        }

        private Integer loginApiKey(
                CredentialStore store,
                String wizardStoredValue,
                boolean activate) throws Exception {
            if (oauthMethod != null || manual || enterpriseDomain != null || gateway != null) {
                System.err.println("OAuth options require --oauth for provider " + providerId + ".");
                return 2;
            }
            if (stdin && environmentName != null) {
                System.err.println("Use only one of --stdin or --from-env.");
                return 2;
            }

            String storedValue = wizardStoredValue;
            if (storedValue != null && storedValue.startsWith("$")
                    && storedValue.length() > 1) {
                String wizardEnvironmentName = storedValue.substring(1);
                String current = System.getenv(wizardEnvironmentName);
                if (current == null || current.isBlank()) {
                    System.err.println("Environment variable is not set: " + wizardEnvironmentName);
                    return 1;
                }
            } else if (storedValue != null) {
                // The wizard already collected a masked API-key entry.
            } else if (environmentName != null) {
                if (!environmentName.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                    System.err.println("Invalid environment variable name: " + environmentName);
                    return 2;
                }
                String current = System.getenv(environmentName);
                if (current == null || current.isBlank()) {
                    System.err.println("Environment variable is not set: " + environmentName);
                    return 1;
                }
                storedValue = "$" + environmentName;
            } else if (stdin) {
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(System.in, StandardCharsets.UTF_8));
                storedValue = reader.readLine();
            } else {
                Console console = System.console();
                if (console == null) {
                    System.err.println("No interactive console. Use --stdin or --from-env.");
                    return 1;
                }
                char[] secret = console.readPassword("API key for %s: ", providerId);
                storedValue = secret == null ? null : new String(secret);
                if (secret != null) {
                    java.util.Arrays.fill(secret, '\0');
                }
            }

            if (storedValue == null || storedValue.isBlank()) {
                System.err.println("API key must not be blank.");
                return 1;
            }

            if (credentialName == null || credentialName.isBlank()) {
                store.putApiKey(providerId, storedValue);
            } else {
                store.putApiKey(providerId, credentialName, storedValue, activate);
            }
            String savedName = credentialName == null || credentialName.isBlank()
                    ? store.activeCredentialName(providerId)
                    : credentialName.trim().toLowerCase(java.util.Locale.ROOT);
            if (activate) store.switchCredential(providerId, savedName, true);
            boolean active = savedName.equals(store.activeCredentialName(providerId));
            System.out.println("Saved API key for " + providerId + " as '" + savedName + "'"
                    + (active ? " (active)" : "") + " to " + store.getAuthPath());
            return 0;
        }
    }

    @Command(name = "client", mixinStandardHelpOptions = true,
            description = "Manage stored OAuth application registrations (client id/secret) so logins need no environment variables.")
    static class ClientCommand implements Callable<Integer> {

        @Override
        public Integer call() {
            new CommandLine(this).usage(System.out);
            return 0;
        }

        @Command(name = "set", mixinStandardHelpOptions = true,
                description = "Store a provider's client registration. Values prompt on a console when omitted.")
        static class SetCommand implements Callable<Integer> {
            @Parameters(index = "0", paramLabel = "PROVIDER")
            String providerId;

            @Option(names = "--client-id", paramLabel = "ID")
            String clientId;

            @Option(names = "--client-secret-stdin", description = "Read the client secret from stdin.")
            boolean secretStdin;

            @Option(names = "--tenant-id", paramLabel = "TENANT",
                    description = "Azure tenant id or domain (microsoft only; default common).")
            String tenantId;

            @Override
            public Integer call() throws Exception {
                Console console = System.console();
                if (clientId == null || clientId.isBlank()) {
                    if (console == null) {
                        System.err.println("No interactive console. Use --client-id.");
                        return 1;
                    }
                    clientId = console.readLine("Client id: ").trim();
                }
                String clientSecret = null;
                if (secretStdin) {
                    clientSecret = new BufferedReader(
                            new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
                } else if (console != null
                        && ("microsoft".equalsIgnoreCase(providerId)
                        || "notion".equalsIgnoreCase(providerId)
                        || "reddit".equalsIgnoreCase(providerId)
                        || "atlassian".equalsIgnoreCase(providerId)
                        || "slack".equalsIgnoreCase(providerId)
                        || "gemini".equalsIgnoreCase(providerId))) {
                    char[] secret = console.readPassword("Client secret: ");
                    clientSecret = secret == null ? null : new String(secret);
                    if (secret != null) {
                        java.util.Arrays.fill(secret, '\0');
                    }
                }
                OAuthClientSettings settings = OAuthClientSettings.create();
                settings.put(providerId, new OAuthClientSettings.ClientCredentials(
                        clientId, clientSecret, tenantId));
                System.out.println("Saved client registration for " + providerId
                        + " to " + settings.getSettingsPath());
                return 0;
            }
        }

        @Command(name = "list", mixinStandardHelpOptions = true,
                description = "List stored client registrations without exposing secrets.")
        static class ListCommand implements Callable<Integer> {
            @Override
            public Integer call() throws Exception {
                OAuthClientSettings settings = OAuthClientSettings.create();
                var providers = settings.listProviders();
                if (providers.isEmpty()) {
                    System.out.println("No stored client registrations.");
                    return 0;
                }
                System.out.printf("%-14s %-12s %-14s %s%n",
                        "PROVIDER", "CLIENT ID", "SECRET", "TENANT");
                for (String provider : providers) {
                    OAuthClientSettings.ClientCredentials credentials = settings.read(provider);
                    System.out.printf("%-14s %-12s %-14s %s%n",
                            provider,
                            mask(credentials.clientId(), 6),
                            credentials.clientSecret() == null ? "-" : "********",
                            credentials.tenantId() == null ? "-" : credentials.tenantId());
                }
                return 0;
            }

            private static String mask(String value, int keep) {
                if (value == null) return "-";
                return value.length() <= keep ? value
                        : value.substring(0, keep) + "…";
            }
        }

        @Command(name = "remove", mixinStandardHelpOptions = true,
                description = "Remove a provider's stored client registration.")
        static class RemoveCommand implements Callable<Integer> {
            @Parameters(index = "0", paramLabel = "PROVIDER")
            String providerId;

            @Override
            public Integer call() throws Exception {
                boolean removed = OAuthClientSettings.create().remove(providerId);
                System.out.println(removed
                        ? "Removed client registration for " + providerId + "."
                        : "No client registration stored for " + providerId + ".");
                return removed ? 0 : 1;
            }
        }
    }

    private static final class ConsoleOAuthInteraction implements OAuthProviderFlow.Interaction {
        private final BufferedReader input = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8));

        @Override
        public void info(String message) {
            System.out.println(message);
        }

        @Override
        public void authorizationUrl(URI url, String instructions) {
            System.out.println(instructions);
            OAuthUrlDisplay.print(url, null, null);
        }

        @Override
        public void deviceCode(
                String userCode,
                URI verificationUri,
                Integer intervalSeconds,
                Integer expiresInSeconds) {
            System.out.println("Open " + verificationUri);
            System.out.println("Enter device code: " + userCode);
        }

        @Override
        public String prompt(String message) throws java.io.IOException {
            System.out.print(message + " ");
            System.out.flush();
            return input.readLine();
        }

        @Override
        public String secret(String message) throws java.io.IOException {
            Console console = System.console();
            if (console == null) {
                return prompt(message); // piped input: nothing is echoed to mask
            }
            char[] value = console.readPassword("%s ", message);
            return value == null ? null : new String(value);
        }
    }

    @Command(name = "switch", aliases = "use", mixinStandardHelpOptions = true,
            description = "Select a provider credential, including for currently open chats.")
    static class SwitchCommand implements Callable<Integer> {
        @Parameters(index = "0", arity = "0..1", paramLabel = "PROVIDER")
        String providerId;

        @Parameters(index = "1", arity = "0..1", paramLabel = "CREDENTIAL")
        String credentialName;

        @Override
        public Integer call() throws Exception {
            CredentialStore store = CredentialStore.create();
            if ((providerId == null) != (credentialName == null)) {
                System.err.println("Provide both PROVIDER and CREDENTIAL, or neither to use the wizard.");
                return 2;
            }
            if (providerId == null) {
                try (AuthWizard wizard = AuthWizard.open()) {
                    AuthWizard.SwitchRequest request = wizard.promptForSwitch(store);
                    if (request == null) {
                        return 0;
                    }
                    providerId = request.providerId();
                    credentialName = request.credentialName();
                } catch (IOException e) {
                    System.err.println("Could not start credential switch wizard: " + e.getMessage());
                    return 1;
                }
            }
            // Open chats would be pinned to a credential they can never send.
            String unusable = ChatConfig.unusableCredentialReason(providerId, credentialName);
            if (unusable != null) {
                System.err.println(unusable);
                return 2;
            }
            if (!store.switchCredential(providerId, credentialName, true)) {
                System.err.println("No credential named '" + credentialName
                        + "' exists for provider " + providerId + ".");
                return 1;
            }
            System.out.println("Using credential '" + credentialName + "' for " + providerId
                    + "; open chats use it on their next request.");
            return 0;
        }
    }

    @Command(name = "logout", mixinStandardHelpOptions = true,
            description = "Revoke and remove a named credential, provider, or all providers.")
    static class LogoutCommand implements Callable<Integer> {
        @Parameters(index = "0", arity = "0..1", paramLabel = "PROVIDER",
                description = "Provider id to remove.")
        String providerId;

        @Parameters(index = "1", arity = "0..1", paramLabel = "CREDENTIAL",
                description = "Named credential to remove; omit to remove the provider.")
        String positionalCredentialName;

        @Option(names = {"--credential", "--name"}, paramLabel = "NAME",
                description = "Named credential to remove.")
        String credentialName;

        @Option(names = "--all",
                description = "Remove all providers, or all credentials for PROVIDER when supplied.")
        boolean all;

        @Override
        public Integer call() throws Exception {
            if (positionalCredentialName != null && credentialName != null) {
                System.err.println("Specify the credential either positionally or with --credential, not both.");
                return 2;
            }
            if (credentialName == null) {
                credentialName = positionalCredentialName;
            }
            if (all && credentialName != null) {
                System.err.println("--all cannot be combined with a named credential.");
                return 2;
            }
            if (providerId == null && credentialName != null) {
                System.err.println("PROVIDER is required for a named credential.");
                return 2;
            }
            if (providerId != null && NativeCliAuth.isSupported(providerId)) {
                if (credentialName != null || all) {
                    System.err.println("Native agent auth does not expose Kompile credential or --all logout options.");
                    return 2;
                }
                return NativeCliAuth.logout(providerId);
            }

            CredentialStore store = CredentialStore.create();
            OAuthCredentialManager manager = new OAuthCredentialManager(
                    store,
                    new OAuthProviderRegistry());
            AuthWizard.LogoutRequest request;
            if (providerId == null && !all) {
                try (AuthWizard wizard = AuthWizard.open()) {
                    request = wizard.promptForLogout(store);
                } catch (IOException e) {
                    System.err.println("Could not start logout wizard: " + e.getMessage());
                    return 1;
                }
                if (request == null) {
                    return 0;
                }
            } else if (providerId == null) {
                request = new AuthWizard.LogoutRequest(AuthWizard.LogoutScope.ALL, null, null);
            } else if (credentialName != null) {
                request = new AuthWizard.LogoutRequest(
                        AuthWizard.LogoutScope.CREDENTIAL,
                        providerId,
                        credentialName);
            } else {
                request = new AuthWizard.LogoutRequest(
                        AuthWizard.LogoutScope.PROVIDER,
                        providerId,
                        null);
            }

            if (request.scope() == AuthWizard.LogoutScope.ALL) {
                int removed = manager.logoutAll();
                System.out.println(removed == 0
                        ? "No stored credentials."
                        : "Removed " + removed + " credential(s) from all providers.");
                return 0;
            }
            if (request.scope() == AuthWizard.LogoutScope.CREDENTIAL) {
                boolean removed = manager.logout(request.providerId(), request.credentialName());
                if (removed) {
                    System.out.println("Removed credential '" + request.credentialName()
                            + "' for " + request.providerId() + ".");
                } else {
                    System.out.println("No credential named '" + request.credentialName()
                            + "' for " + request.providerId() + ".");
                }
                return 0;
            }
            int count = store.list(request.providerId()).size();
            boolean removed = manager.logout(request.providerId());
            System.out.println(removed
                    ? "Removed " + count + " credential(s) for " + request.providerId() + "."
                    : "No stored credentials for " + request.providerId() + ".");
            return 0;
        }
    }

    @Command(name = "list", aliases = "status", mixinStandardHelpOptions = true,
            description = "List stored credential metadata without exposing secrets.")
    static class ListCommand implements Callable<Integer> {
        @Parameters(index = "0", arity = "0..1", paramLabel = "PROVIDER",
                description = "Optional provider filter.")
        String providerId;

        @Option(names = "--available",
                description = "List built-in OAuth providers and their supported login methods.")
        boolean available;

        @Override
        public Integer call() throws Exception {
            if (available) {
                OAuthProviderRegistry registry = new OAuthProviderRegistry();
                registry.flows().stream()
                        .sorted(java.util.Comparator.comparing(OAuthProviderFlow::providerId))
                        .forEach(flow -> System.out.printf(
                                "%-24s %s%n",
                                flow.providerId(),
                                flow.loginMethods().stream()
                                        .map(OAuthProviderFlow.LoginMethod::id)
                                        .collect(java.util.stream.Collectors.joining(","))));
                NativeCliAuth.providers().forEach(agent -> System.out.printf(
                        "%-24s native (OAuth/API)%n", agent.getCommand()));
                return 0;
            }
            if (providerId != null && NativeCliAuth.isSupported(providerId)) {
                return NativeCliAuth.list(providerId);
            }
            CredentialStore store = CredentialStore.create();
            var credentials = providerId == null ? store.list() : store.list(providerId);
            if (credentials.isEmpty()) {
                System.out.println(providerId == null
                        ? "No stored credentials."
                        : "No stored credentials for " + providerId + ".");
                return 0;
            }
            System.out.printf("%-22s %-20s %-10s %s%n",
                    "PROVIDER", "CREDENTIAL", "TYPE", "IDENTITY / STATUS");
            for (CredentialStore.CredentialInfo credential : credentials) {
                System.out.printf("%-22s %-20s %-10s %s%n",
                        credential.providerId(),
                        credential.credentialName(),
                        credential.type(),
                        (credential.identity() == null ? "" : credential.identity() + " / ")
                                + credential.status()
                                + (ChatConfig.isAnthropicOAuthSignIn(credential.providerId(), credential.type())
                                ? " (never sent: Claude Code owns Anthropic OAuth)" : ""));
            }
            return 0;
        }
    }
}
