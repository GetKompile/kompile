/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.auth;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * The one place that resolves the GitHub token used for repository, release and pull-request
 * API calls.
 *
 * <p>The token is a plain integration token stored like the other token-only integrations
 * (Discord, Email): provider {@value #PROVIDER_ID} in {@code ~/.kompile/auth.json}, managed with
 * {@code kompile auth login github --stdin}, {@code /integrations token github} or the web
 * harness Integrations tab. Resolution order:</p>
 * <ol>
 *   <li>the explicitly named stored credential — a missing name fails closed and never falls
 *       back to another credential or the environment;</li>
 *   <li>the active stored {@value #PROVIDER_ID} credential;</li>
 *   <li>{@code GITHUB_TOKEN}, then {@code GH_TOKEN}.</li>
 * </ol>
 *
 * <p>The {@code github-copilot} chat login is a different route (scope {@code read:user}) and is
 * never used here.</p>
 */
public final class GitHubCredentials {

    public static final String PROVIDER_ID = "github";

    public static final String LOGIN_HINT = "Run `kompile auth login github --stdin` or add a GitHub token "
            + "in the web harness Integrations tab (GITHUB_TOKEN / GH_TOKEN also work).";

    private static final List<String> ENVIRONMENT_VARIABLES = List.of("GITHUB_TOKEN", "GH_TOKEN");

    /** A resolved token and a non-secret label naming where it came from. */
    public record Token(String value, String source) {
        @Override
        public String toString() {
            return "Token[source=" + source + "]";
        }
    }

    private GitHubCredentials() {
    }

    /** Resolves from {@code ~/.kompile/auth.json} and the process environment. */
    public static Optional<Token> resolve(String credentialName) throws IOException {
        return resolve(CredentialStore.create(), credentialName, System::getenv);
    }

    public static Optional<Token> resolve(
            CredentialStore store,
            String credentialName,
            Function<String, String> environment) throws IOException {
        Function<String, String> env = environment == null ? name -> null : environment;
        if (credentialName != null && !credentialName.isBlank()) {
            String named = credentialName.trim();
            if (store == null) {
                throw new IOException("GitHub credential '" + named + "' cannot be resolved without a credential store.");
            }
            String value;
            try {
                value = store.resolveApiKey(PROVIDER_ID, named, env);
            } catch (IOException missing) {
                throw new IOException("GitHub credential '" + named + "' does not exist. " + LOGIN_HINT, missing);
            }
            if (value == null) {
                throw new IOException("GitHub credential '" + named + "' has no usable token. " + LOGIN_HINT);
            }
            return Optional.of(new Token(value, "stored:" + named.toLowerCase(Locale.ROOT)));
        }
        if (store != null) {
            String active = store.activeCredentialName(PROVIDER_ID);
            if (active != null) {
                String value = store.resolveApiKey(PROVIDER_ID, active, env);
                if (value != null) {
                    return Optional.of(new Token(value, "stored:" + active));
                }
            }
        }
        for (String variable : ENVIRONMENT_VARIABLES) {
            String value = env.apply(variable);
            if (value != null && !value.isBlank()) {
                return Optional.of(new Token(value.trim(), "env:" + variable));
            }
        }
        return Optional.empty();
    }

    /** Like {@link #resolve(CredentialStore, String, Function)} but fails closed when nothing is configured. */
    public static Token require(
            CredentialStore store,
            String credentialName,
            Function<String, String> environment) throws IOException {
        return resolve(store, credentialName, environment)
                .orElseThrow(() -> new IOException("No GitHub credential is configured. " + LOGIN_HINT));
    }
}
