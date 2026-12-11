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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitHubCredentialsTest {

    @TempDir
    Path tempDir;

    private CredentialStore store;

    @BeforeEach
    void setUp() {
        store = new CredentialStore(tempDir.resolve("auth.json"));
    }

    private static Function<String, String> env(Map<String, String> values) {
        return values::get;
    }

    @Test
    void environmentIsTheLastTierGithubTokenBeforeGhToken() throws IOException {
        assertTrue(GitHubCredentials.resolve(store, null, env(Map.of())).isEmpty());

        GitHubCredentials.Token both = GitHubCredentials.resolve(store, null,
                env(Map.of("GITHUB_TOKEN", "env-a", "GH_TOKEN", "env-b"))).orElseThrow();
        assertEquals("env-a", both.value());
        assertEquals("env:GITHUB_TOKEN", both.source());

        GitHubCredentials.Token gh = GitHubCredentials.resolve(store, null,
                env(Map.of("GH_TOKEN", "env-b"))).orElseThrow();
        assertEquals("env-b", gh.value());
        assertEquals("env:GH_TOKEN", gh.source());
    }

    @Test
    void activeStoredCredentialWinsOverTheEnvironment() throws IOException {
        store.putApiKey(GitHubCredentials.PROVIDER_ID, "personal", "ghp_personal", true);

        GitHubCredentials.Token token = GitHubCredentials.resolve(store, null,
                env(Map.of("GITHUB_TOKEN", "env-a"))).orElseThrow();
        assertEquals("ghp_personal", token.value());
        assertEquals("stored:personal", token.source());
    }

    @Test
    void namedCredentialIsUsedEvenWhenAnotherIsActive() throws IOException {
        store.putApiKey(GitHubCredentials.PROVIDER_ID, "personal", "ghp_personal", true);
        store.putApiKey(GitHubCredentials.PROVIDER_ID, "work", "ghp_work", false);

        GitHubCredentials.Token token = GitHubCredentials.resolve(store, "work", env(Map.of())).orElseThrow();
        assertEquals("ghp_work", token.value());
        assertEquals("stored:work", token.source());
    }

    @Test
    void missingNamedCredentialFailsClosedWithoutFallingBack() throws IOException {
        store.putApiKey(GitHubCredentials.PROVIDER_ID, "personal", "ghp_personal", true);

        IOException failure = assertThrows(IOException.class, () -> GitHubCredentials.resolve(
                store, "gone", env(Map.of("GITHUB_TOKEN", "env-a"))));
        assertTrue(failure.getMessage().contains("'gone'"), failure.getMessage());
        assertTrue(failure.getMessage().contains("kompile auth login github --stdin"), failure.getMessage());
    }

    @Test
    void storedEnvironmentReferenceIsResolvedThroughTheSuppliedLookup() throws IOException {
        store.putApiKey(GitHubCredentials.PROVIDER_ID, "ci", "$CI_GITHUB_TOKEN", true);

        GitHubCredentials.Token token = GitHubCredentials.resolve(store, null,
                env(Map.of("CI_GITHUB_TOKEN", "ghp_from_ci"))).orElseThrow();
        assertEquals("ghp_from_ci", token.value());
        assertEquals("stored:ci", token.source());
    }

    @Test
    void copilotLoginIsNeverUsedAsTheRepositoryToken() throws IOException {
        store.putApiKey("github-copilot", "copilot", "gho_copilot_secret", true);

        assertTrue(GitHubCredentials.resolve(store, null, env(Map.of())).isEmpty());
        GitHubCredentials.Token token = GitHubCredentials.resolve(store, null,
                env(Map.of("GH_TOKEN", "env-b"))).orElseThrow();
        assertEquals("env-b", token.value());
    }

    @Test
    void requireFailsClosedAndTokenToStringHidesTheSecret() throws IOException {
        IOException failure = assertThrows(IOException.class,
                () -> GitHubCredentials.require(store, null, env(Map.of())));
        assertTrue(failure.getMessage().contains(GitHubCredentials.LOGIN_HINT), failure.getMessage());

        store.putApiKey(GitHubCredentials.PROVIDER_ID, "personal", "ghp_very_secret", true);
        GitHubCredentials.Token token = GitHubCredentials.require(store, null, env(Map.of()));
        assertFalse(token.toString().contains("ghp_very_secret"), token.toString());
    }
}
