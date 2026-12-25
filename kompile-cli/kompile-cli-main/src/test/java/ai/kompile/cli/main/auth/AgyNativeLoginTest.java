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
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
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

    @Test
    void probeLoginStatusParsesSignedInSignedOutAndUnsupportedOutputs() throws Exception {
        AgyNativeLogin.LoginStatus signedIn = AgyNativeLogin.probeLoginStatus(
                script("echo 'Signed in as kompile75@gmail.com (Google OAuth).'\nexit 0\n"));
        assertEquals(AgyNativeLogin.LoginStatusState.SIGNED_IN, signedIn.state());
        assertEquals("kompile75@gmail.com", signedIn.email());

        AgyNativeLogin.LoginStatus signedOut = AgyNativeLogin.probeLoginStatus(
                script("echo 'Not signed in.' >&2\nexit 1\n"));
        assertEquals(AgyNativeLogin.LoginStatusState.SIGNED_OUT, signedOut.state());
        assertNull(signedOut.email());

        AgyNativeLogin.LoginStatus unsupported = AgyNativeLogin.probeLoginStatus(
                script("echo 'Error: unknown command \"login\" for \"agy\"' >&2\nexit 1\n"));
        assertEquals(AgyNativeLogin.LoginStatusState.UNAVAILABLE, unsupported.state());
    }

    @Test
    void ownLoginIdentityChangesOnAccountSwitchSameEmailReloginAndInProcessLogin() throws Exception {
        Path gemini = tempDir.resolve("g-identity");
        Path logDir = gemini.resolve("antigravity-cli").resolve("log");
        Files.createDirectories(logDir);

        Path firstLog = logDir.resolve("acp-login-20261211_200119-100.log");
        Files.writeString(firstLog, "applyAuthResult: email=first@example.test, authMethod=consumer\n");
        Files.setLastModifiedTime(firstLog, java.nio.file.attribute.FileTime.fromMillis(1_000_000L));
        String firstId = AgyNativeLogin.ownLoginIdentity(gemini);
        assertEquals(firstId, AgyNativeLogin.ownLoginIdentity(gemini), "stable while login is unchanged");

        Path secondLog = logDir.resolve("acp-login-20261212_090733-200.log");
        Files.writeString(secondLog, "applyAuthResult: email=second@example.test, authMethod=consumer\n");
        Files.setLastModifiedTime(secondLog, java.nio.file.attribute.FileTime.fromMillis(2_000_000L));
        String secondId = AgyNativeLogin.ownLoginIdentity(gemini);
        assertFalse(firstId.equals(secondId), "switching account must change ownLoginIdentity");

        Path reloginSameEmail = logDir.resolve("acp-login-20261212_091500-300.log");
        Files.writeString(reloginSameEmail, "applyAuthResult: email=second@example.test, authMethod=consumer\n");
        Files.setLastModifiedTime(reloginSameEmail, java.nio.file.attribute.FileTime.fromMillis(3_000_000L));
        String reloginId = AgyNativeLogin.ownLoginIdentity(gemini);
        assertFalse(secondId.equals(reloginId), "re-authenticating the same email must change ownLoginIdentity");

        String body = "echo '  https://accounts.google.com/o/oauth2/auth?x=1'\nread -r code\n"
                + "echo 'OAuth: authenticated successfully as second@example.test'\nexit 0\n";
        String previous = System.getProperty("kompile.agy.geminiDir");
        System.setProperty("kompile.agy.geminiDir", gemini.toString());
        try {
            AgyNativeLogin.Result result = AgyNativeLogin.login(script(body), new FakeInteraction("code"));
            assertTrue(result.succeeded(), result.message());
            String afterInProcessLogin = AgyNativeLogin.ownLoginIdentity(gemini);
            assertFalse(reloginId.equals(afterInProcessLogin),
                    "in-process AgyNativeLogin.login must bump identity even without a new log file");
        } finally {
            if (previous == null) {
                System.clearProperty("kompile.agy.geminiDir");
            } else {
                System.setProperty("kompile.agy.geminiDir", previous);
            }
        }
    }

    @Test
    void isRealAgyBinaryAcceptsWindowsShims() {
        assertTrue(AgyNativeLogin.isRealAgyBinary("/usr/local/bin/agy"));
        assertTrue(AgyNativeLogin.isRealAgyBinary("C:\\Users\\adam\\bin\\agy.exe"));
        assertTrue(AgyNativeLogin.isRealAgyBinary("C:\\Users\\adam\\AppData\\Roaming\\npm\\agy.cmd"));
        assertTrue(AgyNativeLogin.isRealAgyBinary("C:\\Users\\adam\\bin\\AGY.BAT"));
        assertFalse(AgyNativeLogin.isRealAgyBinary("C:\\Users\\adam\\AppData\\Local\\Programs\\Antigravity\\Antigravity.exe"));
        assertFalse(AgyNativeLogin.isRealAgyBinary(""));
    }

    @Test
    void accountFromDesktopStateDbReadsEmailOnlyFromSqliteItemTable() throws Exception {
        Path db = tempDir.resolve("state.vscdb");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE ItemTable (key TEXT UNIQUE ON CONFLICT REPLACE, value BLOB)");
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO ItemTable(key, value) VALUES(?, ?)")) {
                ps.setString(1, "antigravityAuthStatus");
                ps.setString(2, "{\"name\":\"Adam\",\"email\":\"winuser@example.com\",\"apiKey\":\"ya29.secret-ignored\"}");
                ps.executeUpdate();
            }
        }
        assertEquals("winuser@example.com", AgyNativeLogin.accountFromDesktopStateDb(db));
        assertNull(AgyNativeLogin.accountFromDesktopStateDb(tempDir.resolve("missing.vscdb")));
    }

    @Test
    void desktopStateDbCandidatesCoversWindowsMacAndLinux() {
        Path home = tempDir.resolve("home");
        List<Path> win = AgyNativeLogin.desktopStateDbCandidates(
                Map.of("AppData", tempDir.resolve("roaming").toString(),
                        "LocalAppData", tempDir.resolve("local").toString()),
                home, true, false);
        assertTrue(win.contains(tempDir.resolve("roaming")
                .resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb")));
        assertTrue(win.contains(home.resolve("AppData").resolve("Roaming")
                .resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb")));
        assertTrue(win.contains(tempDir.resolve("local")
                .resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb")));

        List<Path> mac = AgyNativeLogin.desktopStateDbCandidates(Map.of(), home, false, true);
        assertEquals(List.of(home.resolve("Library").resolve("Application Support")
                .resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb")), mac);

        List<Path> linux = AgyNativeLogin.desktopStateDbCandidates(
                Map.of("XDG_CONFIG_HOME", tempDir.resolve("xdg").toString()), home, false, false);
        assertEquals(List.of(
                tempDir.resolve("xdg").resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb"),
                home.resolve(".config").resolve("Antigravity").resolve("User").resolve("globalStorage").resolve("state.vscdb")),
                linux);
    }

    @Test
    void accountsDiscoversDesktopStateDbAndDesktopLogsWhenCliLogsAbsent() throws Exception {
        Path gemini = Files.createDirectories(tempDir.resolve("g-desktop"));
        Path db = tempDir.resolve("desktop-state.vscdb");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db.toAbsolutePath());
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE ItemTable (key TEXT UNIQUE ON CONFLICT REPLACE, value BLOB)");
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO ItemTable(key, value) VALUES(?, ?)")) {
                ps.setString(1, "antigravityAuthStatus");
                ps.setString(2, "{\"email\":\"desktop@example.test\",\"apiKey\":\"secret\"}");
                ps.executeUpdate();
            }
        }

        String prevGemini = System.getProperty("kompile.agy.geminiDir");
        String prevDb = System.getProperty(AgyNativeLogin.DESKTOP_STATE_DB_PROPERTY);
        System.setProperty("kompile.agy.geminiDir", gemini.toString());
        System.setProperty(AgyNativeLogin.DESKTOP_STATE_DB_PROPERTY, db.toString());
        try {
            AgyNativeLogin.Accounts discovered = AgyNativeLogin.accounts();
            assertEquals("desktop@example.test", discovered.active());
            assertEquals(List.of("desktop@example.test"), discovered.all());
        } finally {
            if (prevGemini == null) {
                System.clearProperty("kompile.agy.geminiDir");
            } else {
                System.setProperty("kompile.agy.geminiDir", prevGemini);
            }
            if (prevDb == null) {
                System.clearProperty(AgyNativeLogin.DESKTOP_STATE_DB_PROPERTY);
            } else {
                System.setProperty(AgyNativeLogin.DESKTOP_STATE_DB_PROPERTY, prevDb);
            }
        }

        // Also verifies desktop app-data log fallback (~/.gemini/antigravity/log/*login*.log)
        Path desktopLogDir = Files.createDirectories(gemini.resolve("antigravity").resolve("log"));
        Files.writeString(desktopLogDir.resolve("desktop-login-1.log"),
                "authenticated successfully as desktop-log@example.test\n");
        assertEquals("desktop-log@example.test", AgyNativeLogin.activeAccount(gemini));
    }
}
