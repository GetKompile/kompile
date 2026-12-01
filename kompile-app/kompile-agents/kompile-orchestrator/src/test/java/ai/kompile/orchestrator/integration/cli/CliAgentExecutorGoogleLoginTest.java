/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.orchestrator.integration.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Orchestrated runs are unattended work: a Google CLI may not run them on a personal Google login. */
class CliAgentExecutorGoogleLoginTest {

    @TempDir
    Path geminiHome;

    /** No inherited key, ADC switch or Vertex project decides the login; agy's records are empty. */
    private Map<String, String> personal() {
        Map<String, String> env = new HashMap<>(Map.of("GEMINI_API_KEY", "", "GOOGLE_API_KEY", "",
                "AGY_ADC_AUTH", "", "GOOGLE_GENAI_USE_VERTEXAI", "", "GOOGLE_CLOUD_PROJECT", ""));
        env.put("GEMINI_HOME", geminiHome.toString());
        return env;
    }

    @Test
    void agyAndGeminiCliAreRefusedOnAPersonalLoginAndAllowedOnAKey() {
        CliAgentConfig agy = CliAgentConfig.builder().name("agy-cli").command("agy").environment(personal()).build();
        String refusal = CliAgentExecutor.googleLoginRefusal(agy);
        assertNotNull(refusal);
        assertTrue(refusal.startsWith(CliAgentExecutor.ORCHESTRATED_LANE), refusal);

        CliAgentConfig gemini = CliAgentConfig.builder().name("gemini-cli").command("gemini")
                .environment(personal()).build();
        assertNotNull(CliAgentExecutor.googleLoginRefusal(gemini));

        Map<String, String> keyed = personal();
        keyed.put("GEMINI_API_KEY", "AIza-orchestrated");
        assertNull(CliAgentExecutor.googleLoginRefusal(
                CliAgentConfig.builder().name("agy-cli").command("agy").environment(keyed).build()));
        assertNull(CliAgentExecutor.googleLoginRefusal(
                CliAgentConfig.builder().name("gemini-cli").command("gemini").environment(keyed).build()));
    }

    @Test
    void otherAgentsAreNotGoogleLogins() {
        assertNull(CliAgentExecutor.googleLoginRefusal(
                CliAgentConfig.builder().name("codex-cli").command("codex").environment(personal()).build()));
    }
}
