/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth;

import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.core.agent.AgentProvider;
import ai.kompile.core.agent.CliAgentRegistry;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Delegates authentication to a CLI agent's native credential manager.
 *
 * <p>Native credentials never enter Kompile's credential store. The agent
 * remains responsible for its provider OAuth/API choices, token storage, and
 * provider catalog.</p>
 */
public final class NativeCliAuth {

    public enum Action {
        LOGIN,
        LIST,
        LOGOUT
    }

    private NativeCliAuth() {
    }

    public static boolean isSupported(String providerId) {
        return resolve(providerId).isPresent();
    }

    public static List<AgentProvider> providers() {
        return CliAgentRegistry.loadAll().stream()
                .filter(provider -> provider.getAuthCommand() != null
                        && !provider.getAuthCommand().isEmpty())
                .toList();
    }

    public static int login(String providerId) {
        return execute(providerId, Action.LOGIN);
    }

    public static int list(String providerId) {
        return execute(providerId, Action.LIST);
    }

    public static int logout(String providerId) {
        return execute(providerId, Action.LOGOUT);
    }

    /**
     * Antigravity's account state: whether the CLI has a usable cached Google
     * Code Assist credential and the active Google account label (never token
     * material). No model turn runs; {@code agy models} is the zero-cost probe.
     */
    public record AgyAccountState(boolean signedIn, String account) {
        /** Display label for the active account. */
        public String summary() {
            return account == null || account.isBlank()
                    ? "an Antigravity profile" : account;
        }
    }

    /** The CLI's current Antigravity account state (see {@link AgyAccountState}). */
    public static AgyAccountState agyState(String providerId) {
        return agySignInState(providerId);
    }

    /**
     * Drive agy's own Google login ({@code agy acp --login}) with the given interaction, so
     * the CLI terminal and the chat wizard share one sign-in that surfaces agy's link and
     * switches the active account. Kompile stores no credential; agy owns the token.
     */
    public static AgyNativeLogin.Result loginAgyOwn(String providerId, OAuthProviderFlow.Interaction interaction) {
        String binary = resolvedCommand(providerId);
        return AgyNativeLogin.login(
                List.of(binary != null ? binary : definitionCommand(providerId), "acp", "--login"), interaction);
    }

    /** agy's known Google accounts (active plus previously used), emails only. */
    public static AgyNativeLogin.Accounts agyAccounts() {
        return AgyNativeLogin.accounts();
    }

    private static int execute(String providerId, Action action) {
        Optional<AgentProvider> definition = resolve(providerId);
        if (definition.isEmpty()) {
            System.err.println("No native CLI authentication is registered for " + providerId + ".");
            return 2;
        }

        // Antigravity has no `auth` subcommand: its login is Kompile's own Google
        // OAuth flow (a login URL + local callback + stored credential), logout
        // points at the stored-credential command, and LIST probes the CLI's
        // cached credential. Route the three actions through that contract
        // instead of appending an action verb.
        String command0 = definition.get().getCommand() == null
                ? "" : definition.get().getCommand().toLowerCase(Locale.ROOT);
        String name0 = definition.get().getName() == null
                ? "" : definition.get().getName().toLowerCase(Locale.ROOT);
        if (command0.contains("agy") || command0.contains("antigravity")
                || name0.contains("agy") || name0.contains("antigravity")) {
            return executeAgy(providerId, action);
        }

        List<String> command = new ArrayList<>(definition.get().getAuthCommand());
        // The registered command is provider-specific (for OpenCode this is
        // `opencode auth`); let the native CLI perform its own provider selection.
        command.add(action.name().toLowerCase(Locale.ROOT));

        try {
            Process process = new ProcessBuilder(command).inheritIO().start();
            return process.waitFor();
        } catch (IOException e) {
            String binary = command.isEmpty() ? providerId : command.get(0);
            System.err.println("Could not start native authentication for " + providerId
                    + ". Install the '" + binary
                    + "' CLI, ensure it is on PATH, and retry. Details: " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("Native authentication was interrupted.");
            return 130;
        }
    }

    /**
     * Antigravity's authentication actions, driven through agy's own login. LOGIN runs
     * {@code agy acp --login} ({@link AgyNativeLogin}): it surfaces the Google link agy
     * emits, takes the pasted code back, and switches the active Google account to whoever
     * completes the browser sign-in — the account a personal Google AI subscription runs on.
     * LIST reports the active account and the others agy knows. LOGOUT points at agy's own
     * {@code /logout}. No credential is stored in Kompile; agy owns the token.
     */
    private static int executeAgy(String providerId, Action action) {
        switch (action) {
            case LOGIN -> {
                printAgyAccounts(AgyNativeLogin.accounts());
                AgyNativeLogin.Result result = loginAgyOwn(providerId, terminalInteraction());
                System.out.println(result.message());
                return result.exitCode();
            }
            case LOGOUT -> {
                AgyNativeLogin.Accounts accounts = AgyNativeLogin.accounts();
                if (accounts.active() != null) {
                    System.out.println("agy is signed in as " + accounts.active() + ".");
                }
                System.out.println("agy's own login signs out inside its TUI: run `agy`, type /logout, quit.");
                return 0;
            }
            case LIST -> {
                AgyAccountState session = agySignInState(providerId);
                if (!session.signedIn()) {
                    System.out.println("agy: not authenticated — run `kompile auth login agy` to sign in"
                            + " (its Google link is shown so you can complete it in any browser).");
                    return 3;
                }
                System.out.println("agy: authenticated (active Google account: " + session.summary() + ")");
                printAgyOtherAccounts(AgyNativeLogin.accounts());
                return 0;
            }
        }
        return 2;
    }

    /** Before a sign-in: the accounts agy already knows, so the user sees what switching changes. */
    private static void printAgyAccounts(AgyNativeLogin.Accounts accounts) {
        if (accounts.isEmpty()) {
            System.out.println("No agy account is signed in yet; completing this sign-in adds one.");
            return;
        }
        System.out.println("agy accounts (completing this sign-in switches the active one):");
        for (String account : accounts.all()) {
            boolean active = account.equalsIgnoreCase(accounts.active());
            System.out.println("  " + (active ? "* " : "  ") + account + (active ? "  (active)" : ""));
        }
    }

    /** After LIST: the other Google accounts agy has, each a candidate to switch to by signing in. */
    private static void printAgyOtherAccounts(AgyNativeLogin.Accounts accounts) {
        List<String> others = accounts.all().stream()
                .filter(account -> !account.equalsIgnoreCase(accounts.active()))
                .toList();
        if (others.isEmpty()) {
            return;
        }
        System.out.println("Other agy accounts (run `kompile auth login agy` to switch): "
                + String.join(", ", others));
    }

    /**
     * Probes Antigravity's sign-in state through {@code agy models} — the CLI's
     * own zero-model-turn listing, which fails only when no usable Google Code
     * Assist credential is cached for this user. The account label comes from
     * agy's {@code google_accounts.json}, read without touching token material.
     */
    private static AgyAccountState agySignInState(String providerId) {
        String binary = resolvedCommand(providerId);
        if (binary == null || binary.isBlank()) {
            return new AgyAccountState(false, null);
        }
        return agySignInState(List.of(binary, "models"), 12_000L, NativeCliAuth::agyActiveAccount);
    }

    static AgyAccountState agySignInState(
            List<String> command,
            long timeoutMs,
            java.util.function.Supplier<String> activeAccountSupplier) {
        if (command == null || command.isEmpty()) {
            return new AgyAccountState(false, null);
        }
        Process process = null;
        try {
            process = new ProcessBuilder(command)
                    .redirectErrorStream(true).start();
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // Best-effort stdin close so the probe never blocks waiting for input.
            }
            StringBuilder output = new StringBuilder();
            Process started = process;
            Thread reader = new Thread(() -> {
                try (BufferedReader in = new BufferedReader(
                        new InputStreamReader(started.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (output.length() < 64 * 1024) {
                            output.append(line).append('\n');
                        }
                    }
                } catch (IOException ignored) {
                    // Process exited or was forcibly terminated.
                }
            }, "kompile-agy-models-probe-reader");
            reader.setDaemon(true);
            reader.start();
            long boundedMs = Math.max(1L, timeoutMs);
            if (!process.waitFor(boundedMs, TimeUnit.MILLISECONDS)) {
                destroyProcessTree(process);
                return new AgyAccountState(false, null);
            }
            reader.join(500L);
            if (process.exitValue() != 0 || output.isEmpty()) {
                return new AgyAccountState(false, null);
            }
            return new AgyAccountState(true, activeAccountSupplier != null ? activeAccountSupplier.get() : null);
        } catch (IOException spawnOrReadFailure) {
            return new AgyAccountState(false, null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            destroyProcessTree(process);
            return new AgyAccountState(false, null);
        }
    }

    private static void destroyProcessTree(Process process) {
        if (process == null || !process.isAlive()) {
            return;
        }
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (RuntimeException ignored) {
        }
        process.destroyForcibly();
    }

    /**
     * The Google account (email) agy's own login is active on, or null; no token is read.
     * The authoritative record is agy's own login log ({@code authenticated successfully as});
     * {@code agy acp --login} writes no readable account file and keeps the token in the OS
     * keyring, so the long-stale {@code google_accounts.json} is only a last-resort fallback.
     */
    public static String agyActiveAccount() {
        return AgyNativeLogin.activeAccount();
    }

    /** Terminal interaction for the Google OAuth flow: prints the URL, opens the browser. */
    private static OAuthProviderFlow.Interaction terminalInteraction() {
        return new OAuthProviderFlow.Interaction() {
            @Override
            public void info(String message) {
                System.out.println(message);
            }

            @Override
            public void authorizationUrl(URI url, String instructions) {
                System.out.println(instructions);
                System.out.println("Google sign-in URL:");
                System.out.println(url);
                try {
                    new ProcessBuilder("xdg-open", url.toString())
                            .redirectErrorStream(true).start();
                } catch (IOException browserFailure) {
                    System.out.println("(Could not open a browser automatically"
                            + " — paste the URL above.)");
                }
            }

            @Override
            public void deviceCode(String userCode, URI verificationUri,
                    Integer intervalSeconds, Integer expiresInSeconds) {
                System.out.println("Visit " + verificationUri + " and enter code " + userCode);
            }

            @Override
            public String prompt(String message) throws IOException {
                System.out.println(message);
                return new java.io.BufferedReader(new java.io.InputStreamReader(
                        System.in, java.nio.charset.StandardCharsets.UTF_8)).readLine();
            }
        };
    }

    private static String resolvedCommand(String providerId) {
        String cmd = definitionCommand(providerId);
        return SubprocessAgentRunner.resolveAgentBinary(cmd);
    }

    private static String definitionCommand(String providerId) {
        return resolve(providerId)
                .map(def -> def.getCommand() == null || def.getCommand().isBlank()
                        ? "agy" : def.getCommand())
                .orElse("agy");
    }

    private static Optional<AgentProvider> resolve(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return Optional.empty();
        }
        return providers().stream()
                .filter(provider -> providerId.equalsIgnoreCase(provider.getCommand())
                        || providerId.equalsIgnoreCase(provider.getName()))
                .findFirst();
    }
}
