/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth;

import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives the agy login driver against a fake {@code agy acp --login} (a bash script that
 * prints a Google link, reads the pasted code, and exits), so the URL relay, the code
 * hand-back, and the failure/cancel paths are exercised without a real Google sign-in.
 */
class AgyNativeLoginTest {

    @TempDir
    Path tempDir;

    /** Captures the surfaced link and returns a fixed code, the two things the driver needs. */
    private static final class FakeInteraction implements OAuthProviderFlow.Interaction {
        final AtomicReference<URI> url = new AtomicReference<>();
        private final String code;

        FakeInteraction(String code) {
            this.code = code;
        }

        @Override
        public void info(String message) {
        }

        @Override
        public void authorizationUrl(URI url, String instructions) {
            this.url.set(url);
        }

        @Override
        public void deviceCode(String userCode, URI verificationUri,
                Integer intervalSeconds, Integer expiresInSeconds) {
        }

        @Override
        public String prompt(String message) {
            return code;
        }
    }

    private static List<String> script(String body) {
        return List.of("/bin/bash", "-c", body);
    }

    @Test
    void itSurfacesTheLinkAgyPrintsAndHandsBackThePastedCode() throws Exception {
        Path received = tempDir.resolve("received.txt");
        String body = "echo 'Open this link in a browser to log in with Google:'\n"
                + "echo\n"
                + "echo '  https://accounts.google.com/o/oauth2/auth?client_id=FAKE&scope=openid'\n"
                + "echo\n"
                + "read -r code\n"
                + "printf '%s' \"$code\" > '" + received + "'\n"
                + "echo 'Login complete.'\n"
                + "exit 0\n";
        FakeInteraction interaction = new FakeInteraction("THE-CODE-123");

        AgyNativeLogin.Result result = AgyNativeLogin.login(script(body), interaction);

        assertTrue(result.succeeded(), result.message());
        assertEquals(0, result.exitCode());
        assertNotNull(interaction.url.get(), "agy's Google link must be surfaced");
        assertEquals("https://accounts.google.com/o/oauth2/auth?client_id=FAKE&scope=openid",
                interaction.url.get().toString());
        assertEquals("THE-CODE-123", Files.readString(received),
                "the pasted code is handed to agy's stdin");
    }

    @Test
    void aCancelledPromptDoesNotCompleteSignIn() {
        String body = "echo '  https://accounts.google.com/o/oauth2/auth?x=1'\nread -r code\nexit 0\n";

        AgyNativeLogin.Result result = AgyNativeLogin.login(script(body), new FakeInteraction("   "));

        assertFalse(result.succeeded());
        assertEquals(130, result.exitCode());
        assertTrue(result.message().toLowerCase().contains("cancel"), result.message());
    }

    @Test
    void aFailingAgyExitIsReportedWithItsOutput() {
        String body = "echo '  https://accounts.google.com/o/oauth2/auth?x=1'\nread -r code\n"
                + "echo 'boom: invalid authorization code' >&2\nexit 7\n";

        AgyNativeLogin.Result result = AgyNativeLogin.login(script(body), new FakeInteraction("bad-code"));

        assertFalse(result.succeeded());
        assertEquals(7, result.exitCode());
        assertTrue(result.message().contains("boom"), result.message());
    }

    @Test
    void anEmptyCommandIsRejected() {
        AgyNativeLogin.Result result = AgyNativeLogin.login(List.of(), new FakeInteraction("x"));
        assertEquals(2, result.exitCode());
        assertFalse(result.succeeded());
    }

    @Test
    void accountsReadsActiveAndOldEmailsOnly() throws Exception {
        Path file = tempDir.resolve("google_accounts.json");
        Files.writeString(file, "{\"active\":\"a@x.com\",\"old\":[\"b@y.com\",\"c@z.com\"]}");

        AgyNativeLogin.Accounts accounts = AgyNativeLogin.accounts(file);

        assertEquals("a@x.com", accounts.active());
        assertEquals(List.of("b@y.com", "c@z.com"), accounts.others());
        assertEquals(List.of("a@x.com", "b@y.com", "c@z.com"), accounts.all());
        assertFalse(accounts.isEmpty());
    }

    @Test
    void accountsIsEmptyWhenAgyHasNeverSignedIn() {
        AgyNativeLogin.Accounts accounts = AgyNativeLogin.accounts(tempDir.resolve("missing.json"));

        assertTrue(accounts.isEmpty());
        assertNull(accounts.active());
        assertTrue(accounts.others().isEmpty());
    }

    @Test
    void theResultAccountComesFromAgysLoginLogNotAStaleFile() throws Exception {
        Path gemini = tempDir.resolve("gemini");
        Path logDir = gemini.resolve("antigravity-cli").resolve("log");
        Files.createDirectories(gemini);
        // The stale account file says the OLD account; agy's login log says the NEW one.
        Files.writeString(gemini.resolve("google_accounts.json"), "{\"active\":\"old@example.test\",\"old\":[]}");
        String body = "mkdir -p '" + logDir + "'\n"
                + "echo '  https://accounts.google.com/o/oauth2/auth?x=1'\n"
                + "read -r code\n"
                + "echo 'server_oauth.go:226] OAuth: authenticated successfully as new@example.test'"
                + " > '" + logDir + "/acp-login-20261123_054910-'$$'.log'\n"
                + "exit 0\n";
        String previous = System.getProperty("kompile.agy.geminiDir");
        System.setProperty("kompile.agy.geminiDir", gemini.toString());
        try {
            AgyNativeLogin.Result result = AgyNativeLogin.login(script(body), new FakeInteraction("code"));
            assertTrue(result.succeeded(), result.message());
            assertEquals("new@example.test", result.account());
            assertTrue(result.message().contains("new@example.test"), result.message());
        } finally {
            if (previous == null) {
                System.clearProperty("kompile.agy.geminiDir");
            } else {
                System.setProperty("kompile.agy.geminiDir", previous);
            }
        }
    }

    @Test
    void activeAccountPrefersTheNewestLoginLogOverTheStaleFile() throws Exception {
        Path gemini = tempDir.resolve("g2");
        Path logDir = gemini.resolve("antigravity-cli").resolve("log");
        Files.createDirectories(logDir);
        Files.writeString(gemini.resolve("google_accounts.json"), "{\"active\":\"stale@example.test\",\"old\":[]}");
        Files.writeString(logDir.resolve("acp-login-20261101_000000-111.log"),
                "applyAuthResult: email=older@example.test, authMethod=consumer\n");
        Path newer = logDir.resolve("acp-login-20261123_000000-222.log");
        Files.writeString(newer, "authenticated successfully as newest@example.test\n");
        Files.setLastModifiedTime(newer,
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000));

        assertEquals("newest@example.test", AgyNativeLogin.activeAccount(gemini));
    }

    @Test
    void activeAccountFallsBackToTheAccountFileWhenThereAreNoLogs() throws Exception {
        Path gemini = tempDir.resolve("g3");
        Files.createDirectories(gemini);
        Files.writeString(gemini.resolve("google_accounts.json"), "{\"active\":\"only@example.test\",\"old\":[]}");

        assertEquals("only@example.test", AgyNativeLogin.activeAccount(gemini));
    }
}
