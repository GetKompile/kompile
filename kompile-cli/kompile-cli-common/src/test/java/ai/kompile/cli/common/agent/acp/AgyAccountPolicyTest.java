/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unattended Kompile work runs on agy or Gemini CLI only on a login Google allows it on. */
class AgyAccountPolicyTest {

    @TempDir
    Path gemini;

    private Path log(String name, String body, long modifiedMillis) throws Exception {
        Path dir = AgyAccountPolicy.logDir(gemini);
        Files.createDirectories(dir);
        Path file = dir.resolve(name);
        Files.writeString(file, body);
        Files.setLastModifiedTime(file, FileTime.fromMillis(modifiedMillis));
        return file;
    }

    private static String signIn(String method) {
        return "I1127 06:52:48.347913 1 server_oauth.go:221] applyAuthResult: email=person@example.com, authMethod="
                + method + ", quotaProject=\n";
    }

    @Test
    void agysOwnPersonalSignInIsRefusedForUnattendedWork() throws Exception {
        log("cli-20261127_065248.log", "I1127 starting\n" + signIn("consumer"), 2_000);
        assertEquals(AgyAccountPolicy.SignInKind.CONSUMER, AgyAccountPolicy.ownSignInKind(gemini));
        String refusal = AgyAccountPolicy.automationRefusal(AgyAccountPolicy.Login.OWN_SIGN_IN, null, gemini,
                "A Kompile subagent");
        assertNotNull(refusal);
        assertTrue(refusal.startsWith("A Kompile subagent cannot run on agy's personal Google sign-in"), refusal);
        assertTrue(refusal.contains("Gemini API key"), refusal);
        assertFalse(refusal.contains("person@example.com"), "the account is never echoed");
        assertTrue(AgyAccountPolicy.personalLogin(AgyAccountPolicy.Login.OWN_SIGN_IN, null, gemini));
    }

    @Test
    void theNewestSignInRecordDecidesAndABusinessSignInIsAllowed() throws Exception {
        log("acp-login-20261123_054910-1.log", signIn("consumer"), 1_000);
        log("cli-20261127_065248.log", signIn("business"), 3_000);
        log("cli-20261127_070000.log", "I1127 no sign-in in this one\n", 4_000);
        assertEquals(AgyAccountPolicy.SignInKind.BUSINESS, AgyAccountPolicy.ownSignInKind(gemini));
        assertNull(AgyAccountPolicy.automationRefusal(AgyAccountPolicy.Login.OWN_SIGN_IN, null, gemini, "lane"));
        assertFalse(AgyAccountPolicy.personalLogin(AgyAccountPolicy.Login.OWN_SIGN_IN, null, gemini));
    }

    @Test
    void aKeyOrAgentPlatformRecordIsNotASignInAndNeverMakesAPersonalAccountLookEnterprise() throws Exception {
        // agy logs a key launch as a sign-in record too (empty email, authMethod=gemini_api_key).
        log("cli-1.log", signIn("consumer"), 1_000);
        log("acp-server-2.log", "I1127 07:53:44 85 server_oauth.go:221] applyAuthResult: email=,"
                + " authMethod=gemini_api_key, quotaProject=\n", 2_000);
        log("acp-server-3.log", "I1127 07:54:00 85 server_oauth.go:221] applyAuthResult: email=adc@example.com,"
                + " authMethod=adc, quotaProject=p\n", 3_000);
        assertEquals(AgyAccountPolicy.SignInKind.CONSUMER, AgyAccountPolicy.ownSignInKind(gemini));
        assertNotNull(AgyAccountPolicy.automationRefusal(AgyAccountPolicy.Login.OWN_SIGN_IN, null, gemini, "lane"),
                "the personal account stays refused for unattended work after a key launch");

        log("acp-server-4.log", signIn("gcp"), 4_000);
        assertEquals(AgyAccountPolicy.SignInKind.BUSINESS, AgyAccountPolicy.ownSignInKind(gemini),
                "agy runs a Gemini Enterprise sign-in as gcp");
    }

    @Test
    void theRememberedAcpMethodIsReadFromAgysCache() throws Exception {
        assertNull(AgyAccountPolicy.rememberedAcpMethod(gemini));
        Path cache = gemini.resolve("antigravity-cli").resolve("cache");
        Files.createDirectories(cache);
        Files.writeString(cache.resolve("acp-auth-state.json"), "{\"methodId\":\"gemini-api-key\"}");
        assertEquals("gemini-api-key", AgyAccountPolicy.rememberedAcpMethod(gemini));
    }

    @Test
    void aSignInAgyNeverRecordedIsRefusedBecauseItCannotBeShownAllowed() {
        assertEquals(AgyAccountPolicy.SignInKind.UNKNOWN, AgyAccountPolicy.ownSignInKind(gemini));
        String refusal = AgyAccountPolicy.automationRefusal(AgyAccountPolicy.Login.OWN_SIGN_IN, null, gemini, "lane");
        assertNotNull(refusal);
        assertTrue(refusal.contains("has recorded no sign-in"), refusal);
    }

    @Test
    void anApiKeyAlwaysQualifiesAndApplicationDefaultCredentialsNeedAProject() throws Exception {
        log("cli-1.log", signIn("consumer"), 1_000);
        assertNull(AgyAccountPolicy.automationRefusal(AgyAccountPolicy.Login.API_KEY, null, gemini, "lane"));
        String adc = AgyAccountPolicy.automationRefusal(AgyAccountPolicy.Login.APPLICATION_DEFAULT, " ", gemini, "lane");
        assertNotNull(adc);
        assertTrue(adc.contains("GOOGLE_CLOUD_PROJECT"), adc);
        assertNull(AgyAccountPolicy.automationRefusal(AgyAccountPolicy.Login.APPLICATION_DEFAULT, "my-project",
                gemini, "lane"), "application-default credentials with a project are Agent Platform");
    }

    @Test
    void theLaunchEnvironmentNamesTheLoginAndTheGeminiDir() throws Exception {
        log("cli-1.log", signIn("consumer"), 1_000);
        String home = gemini.toString();
        assertEquals(AgyAccountPolicy.Login.API_KEY, AgyAccountPolicy.launchLogin(Map.of("GEMINI_API_KEY", "k")));
        assertEquals(AgyAccountPolicy.Login.API_KEY, AgyAccountPolicy.launchLogin(Map.of("GOOGLE_API_KEY", "k")));
        assertEquals(AgyAccountPolicy.Login.APPLICATION_DEFAULT,
                AgyAccountPolicy.launchLogin(Map.of("AGY_ADC_AUTH", "TRUE")));
        assertEquals(AgyAccountPolicy.Login.OWN_SIGN_IN, AgyAccountPolicy.launchLogin(Map.of("GEMINI_API_KEY", " ")));
        assertEquals(gemini, AgyAccountPolicy.geminiDir(Map.of("GEMINI_HOME", home)));

        assertNotNull(AgyAccountPolicy.refusalIn(Map.of("GEMINI_HOME", home), "lane"));
        assertNull(AgyAccountPolicy.refusalIn(Map.of("GEMINI_HOME", home, "GEMINI_API_KEY", "k"), "lane"));
        assertNull(AgyAccountPolicy.refusalIn(Map.of("GEMINI_HOME", home, "AGY_ADC_AUTH", "true",
                "GOOGLE_CLOUD_PROJECT", "p"), "lane"));
    }

    @Test
    void geminiCliRunsUnattendedOnlyOnAKeyOrVertex() {
        String refusal = AgyAccountPolicy.geminiCliRefusalIn(Map.of(), "An orchestrated agent run");
        assertNotNull(refusal);
        assertTrue(refusal.startsWith("An orchestrated agent run cannot run Gemini CLI"), refusal);
        assertNull(AgyAccountPolicy.geminiCliRefusalIn(Map.of("GEMINI_API_KEY", "k"), "lane"));
        assertNull(AgyAccountPolicy.geminiCliRefusalIn(Map.of("GOOGLE_GENAI_USE_VERTEXAI", "true",
                "GOOGLE_CLOUD_PROJECT", "p"), "lane"));
        assertNotNull(AgyAccountPolicy.geminiCliRefusalIn(Map.of("GOOGLE_GENAI_USE_VERTEXAI", "true"), "lane"),
                "Vertex AI needs a project");
    }
}
